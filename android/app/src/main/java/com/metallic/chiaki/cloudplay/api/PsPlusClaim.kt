package com.metallic.chiaki.cloudplay.api

import com.metallic.chiaki.common.LogRedact
import android.util.Log
import com.metallic.chiaki.cloudplay.CloudLocale
import com.metallic.chiaki.cloudplay.model.CloudGame
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.trophy.PsnTrophyTokenManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Adds a PS Plus cloud game to the account's library before streaming it, following the PlayStation Portal app's
 * prepareToStream / purchase() flow (Qmaster, see PSPLUS_CLAIM_BEFORE_STREAM.md):
 *
 *  1. the cloud product for the user's plan (cloudgame?productId=&benefitPlanIds=): only a game Sony lists for the plan
 *     is claimed; it also gives the title's own entitlement id;
 *  2. owned already? `entitlements/{id}` with activeFlag -> nothing to do (error 3161955 = not on the account);
 *  3. the product's SKUs with a streamable content collection that list exactly that entitlement id
 *     (parseCatalogInfoWithSkus); chargeImmediatelyFlag SKUs and SKUs with no offer that aren't PS Plus branded are skipped;
 *  4. cart `buyNowPreview` must total exactly 0, then `buyNow` (no purchase e-mail); then the entitlement is re-read;
 *  5. failing that, the strictly free SKUs (price 0, PS5 cloud entitlement UNIFIED/PSGD/streaming, FULL_GAME).
 *
 * It can never charge: anything that isn't free stops at the preview. Every step is logged at W as "PsPlusClaim".
 */
object PsPlusClaim {
    private const val TAG = "PsPlusClaim"
    private const val CATALOG_API = "https://m.np.playstation.com/api/catalog/v2/products"
    // ps5.np.playstation.net presents Sony's private PS5 CA (SCEI DNAS Root 05), which Android doesn't trust: use m.np
    private const val ENTITLEMENT_API = "https://m.np.playstation.com/api/entitlement/v2/users/me/internal/entitlements"
    private const val PREMIUM_PLAN_ID = "SUB001-SUBC00001_00-CMS9ADD4PT9IXKZ6"
    private const val ERR_ENTITLEMENT_NOT_FOUND = 3161955
    // the Portal's own cart base is https://{platform}.np.playstation.net/api/cart/v2 (ps5. = Sony's private CA, unusable
    // here); its .com table lists /api/cart/v1. Measured: m.np.playstation.com/api/cart/v1 answers the preview (total 0
    // with the PS Plus offer) but its buyNow refused [PS5] with 400 invalid_parameter -> the Portal's DWC first.
    private val CART_BASES = listOf(
        "https://m.np.playstation.com/api/cart/v1",
        "https://m.np.playstation.com/api/cart/v2",
        "https://m.np.playstation.net/api/cart/v2",
    )
    private val PLATFORMS = listOf("DWC", "PS5")

    @Volatile private var workingCart: Pair<String, String>? = null

    sealed class Outcome {
        object AlreadyOwned : Outcome()
        object Claimed : Outcome()
        /** Not claimable for free: not in the user's plan, a paid game, charge-immediately, or no offer. */
        class NotFree(val detail: String) : Outcome()
        class Failed(val detail: String) : Outcome()
    }

    private class Sku(val skuId: String, val offerId: String, val chargeImmediately: Boolean, val plusBranded: Boolean)

    /** Blocking (network): call off the main thread. */
    fun claim(prefs: Preferences, game: CloudGame, planIds: List<String> = emptyList()): Outcome {
        val token = PsnTrophyTokenManager(prefs).getValidToken()
            ?: return Outcome.Failed("no PSN token")
        val auth = mapOf("Authorization" to "Bearer $token", "Accept" to "application/json")
        // the account's own store, else the one the list came from; the cloud list's product id first (the store edition
        // of the list can be another product than the account's: Cyberpunk 2077 is PPSA04027 in GB, PPSA04029 in DE)
        PsnTrophyTokenManager(prefs).ensureCountry()
        val stores = listOf(CloudLocale.homeStore(prefs.accountCountry()), CloudLocale.parseStorePath(prefs.getCloudStoreLocale())).distinct()
        val productId = game.storeProductId.ifBlank { game.productId }
        if (productId.isBlank()) return Outcome.Failed("no productId")

        // 1. listed for the plan? (and the cloud title's entitlement id)
        val plans = planIds.ifEmpty { listOf(PREMIUM_PLAN_ID) }.joinToString(",")
        var lookupError: String? = null
        val (store, cloudEntitlement) = stores.firstNotNullOfOrNull { s ->
            runCatching { cloudEntitlementId(auth, productId, s.first, s.second, plans) }
                .onFailure { lookupError = it.message }.getOrNull()?.let { s to it }
        } ?: return if (lookupError != null) Outcome.Failed("cloudgame lookup: $lookupError") else Outcome.NotFree("not in the PS Plus cloud catalog for this plan")
        val (country, language) = store
        val entitlementId = game.entitlementId.ifBlank { cloudEntitlement }
        Log.w(TAG, "claim '${game.name}' productId=$productId entitlementId=$entitlementId")

        // 2. owned already?
        if (isOwned(auth, entitlementId) == true) return Outcome.AlreadyOwned

        // 3. the product's SKUs for exactly this entitlement
        val product = runCatching { product(auth, productId, country, language) }
            .getOrElse { return Outcome.Failed("product lookup: ${it.message}") }
        val (streamable, free) = skusFor(product, entitlementId)

        var last: Outcome = Outcome.NotFree("no streamable SKU for $entitlementId")
        for (sku in streamable) {
            if (sku.chargeImmediately) { last = Outcome.NotFree("charge-immediately SKU ${sku.skuId}"); continue }
            if (sku.offerId.isBlank() && !sku.plusBranded) { last = Outcome.NotFree("no offer on ${sku.skuId}"); continue }
            last = buyFree(token, sku)
            if (last is Outcome.Claimed) return confirm(auth, entitlementId)
        }
        // 5. the strictly free SKUs (price 0)
        for (sku in free) {
            last = buyFree(token, sku)
            if (last is Outcome.Claimed) return confirm(auth, entitlementId)
        }
        return last
    }

    /** cloudgame catalog for the plan -> the title's entitlement id, or null when the plan doesn't list the product
     *  (Portal: fetchCloudProductByProductId). */
    private fun cloudEntitlementId(auth: Map<String, String>, productId: String, country: String, language: String,
                                   plans: String): String? {
        val url = "$CATALOG_API/cloudgame?productId=$productId&country=$country&language=$language&age=99&limit=1" +
            "&benefitPlanIds=$plans&homeshare=false&storeFront=PS5"
        val response = HttpClient.get(url, auth)
        Log.w(TAG, "cloudgame HTTP ${response.statusCode}")
        if (response.statusCode != 200) throw Exception("HTTP ${response.statusCode}")
        val products = JSONObject(response.body).optJSONArray("productInfo") ?: return null
        for (i in 0 until products.length()) {
            val titles = products.optJSONObject(i)?.optJSONArray("titles") ?: continue
            for (j in 0 until titles.length())
                titles.optJSONObject(j)?.optString("entitlementId")?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    /** Does the account already hold this streaming right? Only asks, never adds it. Null when it couldn't be checked. */
    fun holdsStreaming(prefs: Preferences, streamingEntitlementId: String): Boolean? {
        val token = PsnTrophyTokenManager(prefs).getValidToken() ?: return null
        return isOwned(mapOf("Authorization" to "Bearer $token", "Accept" to "application/json"), streamingEntitlementId)
    }

    /** true / false, or null when it couldn't be checked. 3161955 = not on the account. */
    private fun isOwned(auth: Map<String, String>, entitlementId: String): Boolean? {
        val url = "$ENTITLEMENT_API/$entitlementId?fields=gameMeta,titleMeta,productMeta,conceptMeta,streamingSupported"
        val response = try { HttpClient.get(url, auth) }
            catch (e: Exception) { Log.w(TAG, "entitlement check failed: ${e.message}"); return null }
        val json = runCatching { JSONObject(response.body) }.getOrNull()
        val owned = when {
            response.statusCode == 200 -> json?.optBoolean("activeFlag", false) == true
            json?.optJSONObject("error")?.optInt("code") == ERR_ENTITLEMENT_NOT_FOUND ||
                json?.optInt("errorCode") == ERR_ENTITLEMENT_NOT_FOUND || response.statusCode == 404 -> false
            else -> null
        }
        Log.w(TAG, "entitlement $entitlementId HTTP ${response.statusCode} -> owned=$owned")
        return owned
    }

    private fun product(auth: Map<String, String>, productId: String, country: String, language: String): JSONObject {
        val url = "$CATALOG_API/$productId?includeConcept=true&country=$country&language=$language&age=99"
        val response = HttpClient.get(url, auth)
        Log.w(TAG, "product HTTP ${response.statusCode}")
        if (response.statusCode != 200) throw Exception("HTTP ${response.statusCode}")
        return JSONObject(response.body)
    }

    /** (parseCatalogInfoWithSkus, parseCatalogInfoWithFreeSkus) for one entitlement id. */
    private fun skusFor(product: JSONObject, entitlementId: String): Pair<List<Sku>, List<Sku>> {
        val streamable = mutableListOf<Sku>()
        val free = mutableListOf<Sku>()
        val skus = product.optJSONArray("skus") ?: JSONArray()
        for (i in 0 until skus.length()) {
            val sku = skus.optJSONObject(i) ?: continue
            val skuId = sku.optString("id")
            val collections = sku.optJSONArray("contentCollections") ?: JSONArray()
            var offer: JSONObject? = null
            var plusBranded = false
            for (j in 0 until collections.length()) {
                val c = collections.optJSONObject(j) ?: continue
                if (offer == null && c.optBoolean("isStreamable", false)) offer = c
                val branding = c.optString("branding")
                if (branding == "PS_PLUS_DOWNLOAD" || branding == "PS_PLUS_CLASSICS") plusBranded = true
            }
            val ents = sku.optJSONArray("entitlements") ?: JSONArray()
            var ent: JSONObject? = null
            for (j in 0 until ents.length())
                ents.optJSONObject(j)?.takeIf { it.optString("id") == entitlementId }?.let { ent = it }
            val e = ent
            // isPS5CloudGame(type, packageType, streamingSupported)
            val ps5Cloud = e != null && e.optString("type") == "UNIFIED" && e.optString("packageType") == "PSGD" &&
                e.optBoolean("streamingSupported", false)
            val price = sku.opt("price")
            val isFree = (price as? Number)?.toDouble() == 0.0 || price?.toString() == "0"
            val item = Sku(skuId, offer?.optString("id").orEmpty(), sku.optBoolean("chargeImmediatelyFlag", false),
                ps5Cloud && plusBranded)
            val kind = when {
                skuId.isBlank() || e == null -> "skip (not this entitlement)"
                offer != null -> "streamable"
                isFree && ps5Cloud && e.optString("featureType") == "FULL_GAME" -> "free"
                else -> "skip"
            }
            Log.w(TAG, "sku $skuId price=$price offer=${item.offerId.ifBlank { "-" }} plus=$plusBranded ps5Cloud=$ps5Cloud " +
                "featureType=${e?.optString("featureType")} chargeNow=${item.chargeImmediately} -> $kind")
            when (kind) {
                "streamable" -> streamable += item
                "free" -> free += item
            }
        }
        return streamable to free
    }

    /** Portal purchaseEntitlement: preview must total 0, then buy (no e-mail). Never charges. */
    private fun buyFree(token: String, sku: Sku): Outcome {
        val item = JSONObject().put("skuId", sku.skuId)
        if (sku.offerId.isNotBlank()) item.put("rewardId", sku.offerId)
        val body = JSONObject().put("skuItems", JSONArray().put(item)).toString()
        val combos = workingCart?.let { listOf(it) } ?: CART_BASES.flatMap { base -> PLATFORMS.map { base to it } }
        for ((base, platform) in combos) {
            val headers = mapOf(
                "Authorization" to "Bearer $token",
                "Content-Type" to "application/json",
                "Accept" to "application/json",
                "X-Psn-Platform" to platform,
            )
            val preview = try { HttpClient.post("$base/buyNowPreview", body, headers) }
                catch (e: Exception) { Log.w(TAG, "preview $base [$platform] failed: ${e.message}"); continue }
            Log.w(TAG, "preview $base [$platform] HTTP ${preview.statusCode} ${LogRedact.text(preview.body.take(1500))}")
            if (preview.statusCode !in 200..299) continue
            val total = runCatching { JSONObject(preview.body).opt("totalCartPrice") }.getOrNull()
            val isZero = (total as? Number)?.toDouble() == 0.0 || total?.toString() == "0"
            if (!isZero) return Outcome.NotFree("cart total $total")
            // a refused buyNow (4xx) adds nothing: try the next endpoint / platform, the free preview is re-checked there
            val buy = try { HttpClient.post("$base/buyNow", body, headers + ("X-Send-Purchase-Email" to "NONE")) }
                catch (e: Exception) { Log.w(TAG, "buyNow $base [$platform] failed: ${e.message}"); continue }
            Log.w(TAG, "buyNow $base [$platform] HTTP ${buy.statusCode} ${LogRedact.text(buy.body.take(600))}")
            if (buy.statusCode in 200..299) {
                workingCart = base to platform   // the combination Sony accepts: use it from now on
                return Outcome.Claimed
            }
        }
        return Outcome.Failed("no cart endpoint accepted the claim")
    }

    /** After a successful buyNow: re-read the entitlement (the Portal re-fetches it before streaming). */
    private fun confirm(auth: Map<String, String>, entitlementId: String): Outcome {
        Log.w(TAG, "after claim: owned=${isOwned(auth, entitlementId)}")
        return Outcome.Claimed
    }

    /**
     * A PS4 (PS Now) title's streaming right: the PSRSVD entitlement of its streaming SKU (`…-EC01`, "Streaming"), free
     * with Premium (the plan's reward takes 100 % off). Gaikai refuses a title without it (002.2001 no-streaming-entitlement),
     * owned game or not. The PS Now client bought it through Kamaji on first play; that client is refused since Dec 2026,
     * so grants stopped and only titles granted before streamed. The PS App's cart sells it: cart/v1 with
     * X-Psn-Platform DWC and the reward id (PS4 / PS5 headers: buyNow 400 1073226 "Orders: Request failed").
     * Checked 11 Dec 2026: preview 0.00 RON, buyNow 200, entitlement active until the plan renews (then granted again).
     * A title whose streaming SKU isn't sold in the account's store answers "Pricing: Sku is invalid" (1073202).
     * Never charges: only a cart holding just this SKU at exactly 0 with no payment method is checked out.
     */
    fun grantStreaming(prefs: Preferences, streamingEntitlementId: String, skuId: String): Outcome {
        val token = PsnTrophyTokenManager(prefs).getValidToken()
            ?: return Outcome.Failed("no PSN token")
        val auth = mapOf("Authorization" to "Bearer $token", "Accept" to "application/json")
        if (isOwned(auth, streamingEntitlementId) == true) return Outcome.AlreadyOwned
        val headers = mapOf(
            "Authorization" to "Bearer $token",
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "X-Psn-Platform" to "DWC",
        )
        val previewBody = JSONObject().put("skuItems", JSONArray().put(JSONObject().put("skuId", skuId))).toString()
        val preview = try { HttpClient.post("$STREAMING_CART/buyNowPreview", previewBody, headers) }
            catch (e: Exception) { return Outcome.Failed("preview: ${e.message}") }
        Log.w(TAG, "streaming preview $skuId HTTP ${preview.statusCode} ${LogRedact.text(preview.body.take(600))}")
        if (preview.statusCode !in 200..299) {
            if (preview.body.contains("1073202") || preview.body.contains("Sku is invalid", ignoreCase = true))
                return Outcome.NotFree(NOT_SOLD_HERE)
            return Outcome.Failed("preview HTTP ${preview.statusCode}")
        }
        val json = runCatching { JSONObject(preview.body) }.getOrNull() ?: return Outcome.Failed("preview unreadable")
        val skus = json.optJSONArray("skus") ?: JSONArray()
        val mine = (0 until skus.length()).mapNotNull { skus.optJSONObject(it) }.filter { it.optString("skuId") == skuId }
        val total = json.opt("totalCartPrice")
        val zero = (total as? Number)?.toDouble() == 0.0
        if (skus.length() != 1 || mine.size != 1 || !zero || mine[0].optInt("paymentInstrumentRequired", 1) != 0 ||
            mine[0].optBoolean("chargeImmediatelyFlag") || mine[0].optBoolean("isSubscription"))
            return Outcome.NotFree("cart total $total")
        val item = JSONObject().put("skuId", skuId)
        mine[0].optString("rewardId").takeIf { it.isNotBlank() }?.let { item.put("rewardId", it) }
        val buyBody = JSONObject().put("skuItems", JSONArray().put(item)).toString()
        val buy = try { HttpClient.post("$STREAMING_CART/buyNow", buyBody, headers + ("X-Send-Purchase-Email" to "NONE")) }
            catch (e: Exception) { return Outcome.Failed("buyNow: ${e.message}") }
        Log.w(TAG, "streaming buyNow $skuId HTTP ${buy.statusCode} ${LogRedact.text(buy.body.take(300))}")
        if (buy.statusCode !in 200..299) return Outcome.Failed("buyNow HTTP ${buy.statusCode}")
        return confirm(auth, streamingEntitlementId)
    }

    /**
     * The title's streaming SKU and PSRSVD entitlement as the ACCOUNT's store sells them. The PS Now store lookup answers
     * from GB, and an edition there can be another product than at home: Miles Morales is CUSA20177 in GB but
     * PPSA01417 (PS4 CUSA17776) in RO, so GB's streaming SKU is "Pricing: Sku is invalid" for an RO account and its
     * PSRSVD never authorizes. Public catalog (no sign-in): the product in the account's store, else its concept (asked
     * from [lookupCountry], where the product exists) and the concept's products there; the SKU named Streaming, which
     * entitles a PSRSVD. Null when the account's store has none.
     */
    fun accountStoreStreaming(productId: String, country: String, lookupCountry: String): Pair<String, String>? {
        if (country.isBlank()) return null
        // DE, FR, ES, IT... answer only in their own language: with "en" their stores looked empty
        val language = CloudLocale.homeStore(country).second
        val lookupLanguage = CloudLocale.homeStore(lookupCountry).second
        val base = "https://m.np.playstation.com/api/catalog/v2"
        val h = mapOf("Accept" to "application/json")
        fun json(url: String) = runCatching { HttpClient.get(url, h) }.getOrNull()
            ?.takeIf { it.statusCode in 200..299 }?.let { runCatching { JSONObject(it.body) }.getOrNull() }
        fun streaming(product: String): Pair<String, String>? {
            val skus = json("$base/products/$product?country=$country&language=$language&age=99")?.optJSONArray("skus") ?: return null
            for (i in 0 until skus.length()) {
                val s = skus.optJSONObject(i) ?: continue
                val ents = s.optJSONArray("entitlements") ?: continue
                val eid = (0 until ents.length()).mapNotNull { ents.optJSONObject(it)?.optString("id") }
                    .firstOrNull { it.contains("-PSRSVD") || it.contains("-PSNW") } ?: continue   // PS4 / PS3 streaming
                return eid to s.optString("id")
            }
            return null
        }
        streaming(productId)?.let { return it }
        val concept = json("$base/products/$productId?includeConcept=true&country=$lookupCountry&language=$lookupLanguage&age=99")
            ?.optJSONObject("concept")?.optLong("id")?.takeIf { it > 0 } ?: return null
        val products = json("$base/concepts/$concept/products?country=$country&language=$language&age=99")
            ?.optJSONArray("products") ?: return null
        // the plain game first, editions after (both carry the same streaming right)
        val ids = (0 until products.length()).mapNotNull { products.optJSONObject(it) }
            .filter { it.optString("type").startsWith("GAME") }
            .sortedBy { if (it.optString("type") == "GAME.FULL_GAME" && !it.optString("name").contains("Edition")) 0 else 1 }
            .map { it.optString("id") }.filter { it.isNotBlank() && it != productId }
        for (id in ids.take(6)) streaming(id)?.let { return it }
        return null
    }

    /** [grantStreaming]'s answer for a streaming SKU the account's store doesn't sell */
    const val NOT_SOLD_HERE = "streaming SKU not sold in this store"
    private const val STREAMING_CART = "https://m.np.playstation.com/api/cart/v1"
}
