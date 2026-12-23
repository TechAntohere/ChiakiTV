package com.metallic.chiaki.cloudpadui.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log

/**
 * Imports a Backup -> Export file sent over adb, for devices with no document picker (Android TV), e.g. to move a
 * console registration from another device without registering again:
 *
 *   adb shell am broadcast -a com.chiakitv.app.ADB_IMPORT_SETTINGS -n com.chiakitv.app/com.metallic.chiaki.cloudpadui.data.AdbImportReceiver --es json_b64 <base64 of the JSON>
 *
 * Declared with android.permission.DUMP, so only the adb shell can send it. Result logged as "AdbImport".
 */
class AdbImportReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val b64 = intent.getStringExtra("json_b64") ?: run { Log.w(TAG, "no json_b64 extra"); return }
        val pending = goAsync()
        val app = context.applicationContext
        Thread({
            runCatching {
                val json = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                com.metallic.chiaki.common.importSettingsJson(app, json)
            }.onSuccess { Log.w(TAG, "imported consoles: ${it.joinToString().ifEmpty { "-" }}") }
                .onFailure { Log.w(TAG, "import failed: ${it.message}") }
            pending.finish()
        }, "AdbImport").start()
    }

    private companion object { const val TAG = "AdbImport" }
}
