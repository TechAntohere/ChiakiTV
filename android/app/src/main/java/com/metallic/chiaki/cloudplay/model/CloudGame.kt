// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.cloudplay.model

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * Best-known streamability for a Library game's tile badge.
 * STREAMABLE/NOT_STREAMABLE can come either from a catalog-derived guess (STREAMABLE only, when
 * Sony's public catalog confirms streamingSupported=true) or from a real launch attempt, which
 * always wins over the catalog guess and persists until another real attempt changes it.
 */
enum class StreamableStatus { STREAMABLE, NOT_STREAMABLE, UNKNOWN }

/**
 * How a game came onto the account, from the entitlement's rewardMembershipType (what the PS5's own library goes by).
 * Strongest first: a game bought and also claimed counts as bought. NONE = not on the account, or not known.
 */
enum class GameLicense {
	PURCHASED, PLUS, OTHER, FREE, NONE;

	fun orStronger(other: GameLicense): GameLicense = if (other < this) other else this
}

/**
 * Represents a game in the cloud catalog (PSNow or PSCloud). Parcelable: a cloud launch hands it to the stream screen,
 * which allocates the server itself.
 */
@Parcelize
data class CloudGame(
	val productId: String,
	val name: String,
	val imageUrl: String,  // Cover/box art (type 10) - for game cards
	val landscapeImageUrl: String = imageUrl,  // Landscape (type 12/13) - for loading dialog
	val thumbnailUrl: String = imageUrl,
	val platform: String = "ps4", // "ps4", "ps3", or "ps5"
	val serviceType: String = "psnow", // "psnow" or "pscloud"
	val conceptUrl: String = "", // URL to add game to library (PS5 games)
	val conceptId: String = "", // Imagic conceptId for catalog dedupe (PS5 cloud)
	val isOwned: Boolean = false, // Whether user owns this game (PS5 games)
	val entitlementId: String = "", // PSCloud: entitlement id from cross-reference (Qt gameData.id)
	val storeProductId: String = "", // PSCloud: product_id from entitlements API (stream this, not entitlementId)
	val plusCatalog: Boolean = false, // In the PS Plus subscription catalog (vs full streamable universe)
	val psCatalog: Boolean = false, // Present in Sony's PS Plus catalog lists (stable edition/SKU match)
	val freeToPlay: Boolean = false, // Present in Sony's free-to-play list
	val featureType: Int = 0, // PSN entitlement feature_type: 3=full game, 1=trial/free, 0=add-on/DLC
	val plusLocked: Boolean = false, // claimed through PS Plus but the subscription lapsed: on the account, not streamable until resubscribed (isOwned stays false)
	val genres: List<String> = emptyList(), // Public catalog genre metadata used by the new TV/tablet frontend
	val devices: List<String> = emptyList(), // Public catalog device/platform labels (PS5/PS4/etc.)
	val streamableStatus: StreamableStatus = StreamableStatus.UNKNOWN, // Library tile badge state
	val license: GameLicense = GameLicense.NONE // bought, claimed with PS Plus or free. For showing only: a PS4 game has it without isOwned
) : Parcelable

/**
 * Internal session state for PSN authentication
 */
internal data class PsnSession(
	val oauthCode: String,
	val jsessionId: String,
	val baseUrl: String
)

/**
 * Result wrapper for API operations
 */
sealed class PsnResult<out T>
{
	data class Success<T>(val data: T) : PsnResult<T>()
	data class Error(val message: String, val exception: Exception? = null) : PsnResult<Nothing>()
}
