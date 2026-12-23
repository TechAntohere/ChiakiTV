// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.common

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Secure storage for PSN tokens using EncryptedSharedPreferences
 */
class SecureTokenManager(context: Context)
{
	companion object
	{
		private const val TAG = "SecureTokenManager"
		private const val ENCRYPTED_PREFS_FILE = "secure_tokens"
		private const val KEY_NPSSO_TOKEN = "npsso_token"

		/* One encrypted store per process. Opening it goes through the Android Keystore (~0.5 s a call on the Mi TV,
		 * up to three per opening), and every Preferences(context) made a new one: the side menu, the stream menu and
		 * the widgets each froze the UI for 1-2 s. Now only the first opening pays, and warm() does that off the UI. */
		@Volatile private var shared: SharedPreferences? = null

		private val keyLock = Any()
		private var key: MasterKey? = null
		/** The Keystore key of both encrypted stores (this one and Accounts), made or looked up once: they open at the
		 *  same time, and on a new install two lookups at once could each create the key, one replacing the other. */
		fun masterKey(context: Context): MasterKey = synchronized(keyLock) {
			key ?: MasterKey.Builder(context.applicationContext)
				.setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
				.build().also { key = it }
		}

		private fun open(context: Context): SharedPreferences
		{
			shared?.let { return it }
			synchronized(this) {
				shared?.let { return it }
				try
				{
					val app = context.applicationContext
					val masterKey = masterKey(app)
					val prefs = EncryptedSharedPreferences.create(
						app,
						ENCRYPTED_PREFS_FILE,
						masterKey,
						EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
						EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
					)
					shared = prefs
					Log.i(TAG, "Secure token storage initialized successfully")
					return prefs
				}
				catch (e: Exception)
				{
					Log.e(TAG, "Failed to initialize secure token storage", e)
					throw e
				}
			}
		}

		/** Opens the store on a background thread at app start, so the first menu doesn't pay for it. */
		fun warm(context: Context)
		{
			if (shared != null) return
			val app = context.applicationContext
			Thread({ runCatching { open(app) } }, "SecureTokenWarm").start()
		}
	}

	private val encryptedPrefs: SharedPreferences = open(context)
	
	/**
	 * Save NPSSO token securely
	 */
	fun saveNpssoToken(token: String)
	{
		try
		{
			encryptedPrefs.edit()
				.putString(KEY_NPSSO_TOKEN, token)
				.apply()
			Log.i(TAG, "NPSSO token saved securely")
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Failed to save NPSSO token", e)
		}
	}
	
	/**
	 * Retrieve NPSSO token
	 */
	fun getNpssoToken(): String
	{
		return try
		{
			encryptedPrefs.getString(KEY_NPSSO_TOKEN, "") ?: ""
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Failed to retrieve NPSSO token", e)
			""
		}
	}
	
	/**
	 * Check if NPSSO token exists
	 */
	fun hasNpssoToken(): Boolean
	{
		return getNpssoToken().isNotEmpty()
	}
	
	/**
	 * Clear NPSSO token (logout)
	 */
	fun clearNpssoToken()
	{
		try
		{
			encryptedPrefs.edit()
				.remove(KEY_NPSSO_TOKEN)
				.apply()
			Log.i(TAG, "NPSSO token cleared")
		}
		catch (e: Exception)
		{
			Log.e(TAG, "Failed to clear NPSSO token", e)
		}
	}
}
