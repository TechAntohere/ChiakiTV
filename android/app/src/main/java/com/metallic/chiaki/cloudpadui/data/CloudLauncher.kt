package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import com.metallic.chiaki.cloudplay.CloudConnectInfoBuilder
import com.metallic.chiaki.cloudplay.api.AccountPrivacySettingsException
import com.metallic.chiaki.cloudplay.api.AuthorizationFailedException
import com.metallic.chiaki.cloudplay.api.CloudStreamingBackend
import com.metallic.chiaki.cloudplay.api.GameNotStreamableException
import com.metallic.chiaki.cloudplay.api.PingTimeoutException
import com.metallic.chiaki.cloudplay.api.PsCloudOwnership
import com.metallic.chiaki.cloudplay.api.PsPlusClaim
import com.metallic.chiaki.cloudplay.api.PsPlusSubscriptionException
import com.metallic.chiaki.cloudplay.api.StoreRegionException
import com.metallic.chiaki.cloudplay.model.CloudGame
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.lib.ConnectInfo

/**
 * Cloud launch for the new UI: the same allocation the legacy Cloud screen ran (sign-in, Gaikai/Kamaji allocation,
 * queue, ping check) via [CloudStreamingBackend], but driven from the launch scene: progress (queue position) is
 * reported as text for the scene's status line, and failures come back as one short sentence instead of a dialog.
 */
object CloudLauncher {
    class Failure(val userMessage: String, cause: Throwable? = null) : Exception(userMessage, cause)

    suspend fun allocate(
        context: Context,
        game: CloudGame,
        onProgress: (String) -> Unit,
        isCancelled: () -> Boolean,
    // all of it off the UI thread: reading the NPSSO token decrypts through the Android keystore (hundreds of ms),
    // which froze the launch scene's animation right as it started
    ): Result<ConnectInfo> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        allocateBlocking(context, game, onProgress, isCancelled)
    }

    private suspend fun allocateBlocking(
        context: Context,
        game: CloudGame,
        onProgress: (String) -> Unit,
        isCancelled: () -> Boolean,
    ): Result<ConnectInfo> {
        val prefs = Preferences(context)
        if (com.pylux.stream.BuildConfig.CLOUD_LOCK_URL.isBlank())
            return Result.failure(Failure("Chiaki TV cloud launch server is not configured in this build"))
        if (!prefs.hasNpssoToken())
            return Result.failure(Failure("Sign in to PSN to stream from the cloud"))
        // A PS Plus / free game that isn't in the library yet: add it first, like the PlayStation Portal does (Gaikai
        // refuses an unclaimed game with noGameForEntitlement). Free only: PsPlusClaim stops unless Sony's cart
        // preview totals exactly 0. Whatever the outcome the launch is still tried; if Sony then refuses for lack of the
        // game, the failure message tells the user to add it in the PS App.
        if (needsClaim(game) && !isCancelled()) {
            onProgress("Adding to your library…")
            val outcome = runCatching { PsPlusClaim.claim(prefs, game, PremiumAccess.planIds) }
                .getOrElse { PsPlusClaim.Outcome.Failed(it.message ?: "error") }
            android.util.Log.w("PsPlusClaim", "'${game.name}': " + when (outcome) {
                is PsPlusClaim.Outcome.AlreadyOwned -> "already in the library"
                is PsPlusClaim.Outcome.Claimed -> "claimed"
                is PsPlusClaim.Outcome.NotFree -> "not free (${outcome.detail})"
                is PsPlusClaim.Outcome.Failed -> "failed (${outcome.detail})"
            })
        }
        val backend = CloudStreamingBackend(context, prefs)
        val identifier = PsCloudOwnership.streamIdentifier(game)
        val result = runCatching {
            backend.startCompleteCloudSession(
                serviceType = PsCloudOwnership.streamServiceType(game),
                gameIdentifier = identifier,
                gameName = game.name,
                npssoToken = prefs.getNpssoToken(),
                ownedEntitlementId = game.entitlementId,
                ownedPlatform = PsCloudOwnership.streamPlatform(game),
                onProgress = onProgress,
                isCancelled = isCancelled,
            ).getOrThrow()
        }
        return result.fold(
            onSuccess = { session ->
                if (game.serviceType == "pscloud") prefs.setConfirmedStreamable(game.productId, true)
                Result.success(CloudConnectInfoBuilder.build(session, prefs, identifier, game.productId))
            },
            onFailure = { e ->
                // "not in the library" also arrives as 002.2001: that isn't "this game doesn't stream"
                if ((e is PsPlusSubscriptionException || e is GameNotStreamableException) && game.serviceType == "pscloud" &&
                    !notInLibrary(e))
                    prefs.setConfirmedStreamable(game.productId, false)
                Result.failure(Failure(messageFor(e, game), e))
            },
        )
    }

    /** Not in the library yet, but free to add: a PS Plus catalog or free-to-play PS5 cloud game. A lapsed PS Plus claim
     *  (plusLocked) is already on the account and needs the subscription, not a claim. */
    private fun needsClaim(game: CloudGame): Boolean =
        !game.isOwned && !game.plusLocked &&
            (game.plusCatalog || game.psCatalog || game.freeToPlay) &&
            PsCloudOwnership.streamServiceType(game) == "pscloud"

    /** Sony refused because the game isn't on the account: noGameForEntitlement, or 002.2001 with
     *  "Entitlement ID is not authorized for specific PSN User" (reason no-streaming-entitlement). */
    private fun notInLibrary(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.any { t ->
            val m = t.message.orEmpty()
            m.contains("noGameForEntitlement", ignoreCase = true) ||
                m.contains("not authorized for specific PSN User", ignoreCase = true) ||
                m.contains("no-streaming-entitlement", ignoreCase = true)
        }

    /** One line on the waiting screen: a short reason for the known cases, else just the error's code. */
    private fun messageFor(e: Throwable, game: CloudGame): String = if (notInLibrary(e))
        // a PS4 (PS Now) game: its streaming right (PSRSVD) is granted before the launch; this is that grant not taking
        (if (PsCloudOwnership.streamServiceType(game) == "psnow") "PS Plus didn't grant streaming for this game" else "Add this game to your library first")
    else when (e) {
        is StoreRegionException -> "Not sold in your PlayStation Store region"
        is PsPlusSubscriptionException -> "Needs PlayStation Plus Premium"
        is GameNotStreamableException -> "Can't be streamed from the cloud right now"
        is AccountPrivacySettingsException -> "PSN account settings need updating"
        is PingTimeoutException -> "Connection to the cloud is too slow"
        is AuthorizationFailedException -> "PSN sign-in expired, sign in again"
        else -> errorCode(e)
    }

    /** "Error 002.0011" (Sony's event code), else "Error 401" (the HTTP status), else the message's first line. */
    private fun errorCode(e: Throwable): String {
        val all = generateSequence(e) { it.cause }.mapNotNull { it.message }.joinToString("\n")
        Regex("""\b\d{3}\.\d{4}\b""").find(all)?.let { return "Error ${it.value}" }
        Regex("""status:?\s*(\d{3})\b""", RegexOption.IGNORE_CASE).find(all)?.let { return "Error ${it.groupValues[1]}" }
        return all.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(60) ?: "Error"
    }
}
