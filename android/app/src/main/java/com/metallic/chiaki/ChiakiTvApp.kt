// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki

import android.app.Application

class ChiakiTvApp : Application(), coil.ImageLoaderFactory {
    /** Coil's usual loader, plus a count of the images loading (game music waits for the artwork: ArtLoads).
     *  Sony's pictures say they're good for a day: after that every one was asked about again before it showed, which was
     *  plain to see each time the app started fresh (an update). They're good for two weeks here, then asked about once. */
    override fun newImageLoader(): coil.ImageLoader =
        coil.ImageLoader.Builder(this).eventListener(com.metallic.chiaki.cloudpadui.data.ArtLoads)
            .okHttpClient {
                okhttp3.OkHttpClient.Builder().addNetworkInterceptor { chain ->
                    val r = chain.proceed(chain.request())
                    if (chain.request().url.host != "image.api.playstation.com" || !(r.isSuccessful || r.code == 304)) r
                    else r.newBuilder().header("Cache-Control", "public, max-age=1209600").removeHeader("Expires").removeHeader("Age").build()
                }.build()
            }
            // Coil's own folder and share of the storage (2%), but up to 512 MB instead of 250
            .diskCache {
                coil.disk.DiskCache.Builder().directory(cacheDir.resolve("image_cache")).maximumMaxSizeBytes(512L * 1024 * 1024).build()
            }.build()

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
