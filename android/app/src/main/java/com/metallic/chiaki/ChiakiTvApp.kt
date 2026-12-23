// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki

import android.app.Application

class ChiakiTvApp : Application(), coil.ImageLoaderFactory {
    /** Coil's usual loader, plus a count of the images loading (game music waits for the artwork: ArtLoads). */
    override fun newImageLoader(): coil.ImageLoader =
        coil.ImageLoader.Builder(this).eventListener(com.metallic.chiaki.cloudpadui.data.ArtLoads).build()

    override fun onCreate() {
        super.onCreate()
        // first thing: everything after this (crashes included) ends up in problem reports
        com.metallic.chiaki.common.Diagnostics.start(this)
        // the two encrypted stores, side by side from the first moment: Home's start waited ~0.6 s on them, one after
        // the other (TV)
        com.metallic.chiaki.common.SecureTokenManager.warm(this)
        com.metallic.chiaki.cloudpadui.data.Accounts.warm(this)
        // Native curl (mbedTLS) checks Sony's servers against a bundle of the system's CA certificates. Only the legacy
        // MainActivity created it, so on the new UI every native PSN call failed "SSL peer certificate ... not OK":
        // the PSN console list (Add a console's PSN option), PSN linking without a PIN and Remote Play over PSN.
        try {
            com.metallic.chiaki.lib.initNativeSsl(cacheDir.absolutePath)
        } catch (e: Throwable) {
            android.util.Log.e("ChiakiTvApp", "Failed to init native SSL", e)
        }
    }
}
