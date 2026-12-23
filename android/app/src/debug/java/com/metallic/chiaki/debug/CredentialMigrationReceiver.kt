package com.metallic.chiaki.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.metallic.chiaki.common.SecureTokenManager
import java.io.File

/** Debug-build-only bridge for moving the NPSSO between the user's own devices.
 * The token remains in the app sandbox and is never placed in an intent or log. */
class CredentialMigrationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val file = File(context.cacheDir, FILE_NAME)
        when (intent.action) {
            ACTION_EXPORT -> {
                val token = SecureTokenManager(context).getNpssoToken()
                if (token.isBlank()) {
                    file.delete()
                    Log.w(TAG, "NPSSO export skipped: no stored token")
                } else {
                    file.writeText(token, Charsets.UTF_8)
                    Log.i(TAG, "NPSSO export prepared (${token.length} characters)")
                }
            }
            ACTION_IMPORT -> {
                val token = file.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim().orEmpty()
                if (token.isBlank()) {
                    Log.w(TAG, "NPSSO import skipped: transfer file missing or empty")
                } else {
                    SecureTokenManager(context).saveNpssoToken(token)
                    file.delete()
                    Log.i(TAG, "NPSSO imported into device-local encrypted storage")
                }
            }
        }
    }

    companion object {
        private const val TAG = "CredentialMigration"
        private const val FILE_NAME = "npsso.migrate"
        const val ACTION_EXPORT = "com.chiakitv.app.DEBUG_EXPORT_NPSSO"
        const val ACTION_IMPORT = "com.chiakitv.app.DEBUG_IMPORT_NPSSO"
    }
}
