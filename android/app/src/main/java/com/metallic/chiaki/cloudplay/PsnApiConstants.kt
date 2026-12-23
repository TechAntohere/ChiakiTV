// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.cloudplay

/**
 * PSN Cloud Gaming API Constants
 * Matches KamajiConsts from gui/include/cloudstreaming/pskamajisession.h exactly
 */
object PsnApiConstants
{
	// CloudConfig constants
	const val ACCOUNT_BASE = "https://ca.account.sony.com/api"
	
	// KamajiConsts - PSNow specific
	const val KAMAJI_BASE = "https://psnow.playstation.com/kamaji/api/pcnow/00_09_000"
	const val STORE_BASE = "https://psnow.playstation.com/store/api/pcnow/00_09_000"
	const val COMMERCE_BASE = "https://commerce.api.np.km.playstation.net/commerce/api/v1"
	// the PS Now PC app's client: it lost its authorization_code grant (Dec 2026: 400 unauthorized_client), so Kamaji
	// can't sign in any more; PS4 titles skip Kamaji (docs/CLOUD_SIGN_IN.md). Still used for Gaikai's PS4 sign-in redirect
	const val CLIENT_ID = "bc6b0777-abb5-40da-92ca-e133cf18e989"
	const val REDIRECT_URI = "https://psnow.playstation.com/app/2.2.0/133/5cdcc037d/grc-response.html"
	const val ORIGIN = "https://psnow.playstation.com"
	const val REFERER = "https://psnow.playstation.com/app/2.2.0/133/5cdcc037d/"
	const val USER_AGENT = com.metallic.chiaki.cloudplay.UserAgents.PSN_API
	
	const val PS4_SCOPES = "kamaji:commerce_native kamaji:commerce_container kamaji:lists kamaji:s2s.subscriptionsPremium.get"
	
	const val ROOT_CONTAINER_ID = "STORE-MSF75508-PSNOWALLGAMES"
}

