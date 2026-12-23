// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.cloudplay.model

/**
 * Sealed class representing different types of cloud streaming errors
 */
sealed class CloudError(val message: String, val exception: Exception? = null) {
	/**
	 * Authentication/authorization errors (expired token, invalid credentials, etc.)
	 */
	class AuthenticationError(message: String, exception: Exception? = null) : CloudError(message, exception)
	
	/**
	 * Network connectivity errors
	 */
	class NetworkError(message: String, exception: Exception? = null) : CloudError(message, exception)
	
	/**
	 * General/unknown errors
	 */
	class GeneralError(message: String, exception: Exception? = null) : CloudError(message, exception)
	
	companion object {
		/**
		 * Parse an error message and classify it
		 */
		fun fromMessage(message: String, exception: Exception? = null): CloudError {
			return when {
				isAuthenticationError(message) -> AuthenticationError(message, exception)
				isNetworkError(message) -> NetworkError(message, exception)
				else -> GeneralError(message, exception)
			}
		}
		
		private fun isAuthenticationError(message: String): Boolean {
			/*
			 * Classifying an error as an AuthenticationError DESTROYS the user's
			 * session -- handleAuthenticationError() calls clearNpssoToken() and
			 * forces a re-login. So this must only match errors that genuinely
			 * mean "your credentials are no longer valid".
			 *
			 * It previously matched the bare words "failed" and "login", which
			 * made almost every error in the app look like an auth failure. The
			 * PSNOW catalog returns "Failed to fetch stores" when the storefront
			 * does not exist for the account's country (RO returns HTTP 404
			 * "Storefront not found!"), and that logged the user out on a
			 * perfectly valid token, every single time, with a message blaming
			 * the session.
			 *
			 * Keywords are now specific enough that a generic failure cannot
			 * match, and "expired"/"invalid" only count alongside a credential
			 * noun rather than on their own.
			 */
			val lowerMessage = message.lowercase()

			val hardAuthKeywords = listOf(
				"npsso",
				"unauthorized",
				"http 401",
				"401 ",
				"http 403",
				"403 ",
				"oauth",
				"authentication failed",
				"authorization failed",
				"invalid_grant",
				"invalid grant",
				"refresh token"
			)
			if(hardAuthKeywords.any { lowerMessage.contains(it) })
			{
				android.util.Log.d("CloudError", "Auth error (hard match): '$message'")
				return true
			}

			// "expired"/"invalid" alone are far too generic -- a stream, a
			// session slot or a cache entry can expire without the login being
			// affected. Only treat them as auth when paired with a credential.
			val credentialNouns = listOf("token", "session", "credential", "sign-in", "signin")
			val staleWords = listOf("expired", "invalid", "revoked")
			val isStaleCredential = staleWords.any { lowerMessage.contains(it) } &&
				credentialNouns.any { lowerMessage.contains(it) }

			android.util.Log.d("CloudError",
				"Checking auth error: '$message' -> staleCredential=$isStaleCredential")

			return isStaleCredential
		}
		
		private fun isNetworkError(message: String): Boolean {
			val networkKeywords = listOf(
				"network",
				"connection",
				"timeout",
				"unreachable",
				"no internet"
			)
			
			val lowerMessage = message.lowercase()
			return networkKeywords.any { lowerMessage.contains(it) }
		}
	}
}
