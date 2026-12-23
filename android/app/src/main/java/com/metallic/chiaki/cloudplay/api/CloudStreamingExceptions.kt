// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.cloudplay.api

/**
 * Custom exceptions for cloud streaming errors
 * Mirrors error handling in gui/src/cloudstreaming/psgaikaistreaming.cpp
 */

/** PS Plus subscription required error (eventCode 002.2001) */
open class PsPlusSubscriptionException(message: String) : Exception(message)

/** The game (this edition) is from another PlayStation Store region than the account's: Sony won't add it (checkout
 *  0x0113 "Against Eligibility Rule"). A [PsPlusSubscriptionException] so it travels the same paths, but its own message. */
class StoreRegionException(message: String) : PsPlusSubscriptionException(message)

/** Account privacy settings need to be updated */
class AccountPrivacySettingsException(val upgradeUrl: String, message: String) : Exception(message)

/** Ping timeout error */
class PingTimeoutException(message: String) : Exception(message)

/** Authorization failed */
class AuthorizationFailedException(message: String) : Exception(message)

/** General Gaikai allocation error */
class GaikaiAllocationException(message: String) : Exception(message)

/** Gaikai rejected the entitlement outright — the title isn't cloud-streamable for this account */
class GameNotStreamableException(message: String) : Exception(message)

/** Kamaji session error */
class KamajiSessionException(message: String) : Exception(message)

