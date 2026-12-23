// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.metallic.chiaki.cloudplay.api

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory
import com.pylux.stream.BuildConfig
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Selected once per allocation, including its polling attempts. Runs on the allocation IO dispatcher. */
internal class CloudLaunchClient(
    private val endpoint: String,
    private val attestation: () -> String,
    private val execute: (Request) -> HttpClient.Response = ::post
) {
    fun prepare(profile: String, virtType: String, cloud: Boolean, payload: JSONObject): JSONObject =
        exchange("prepare", JSONObject().put("profile", profile).put("virtType", virtType)
            .put("cloud", cloud).put("payload", payload))

    fun lock(launchId: String, codes: JSONObject?): JSONObject =
        exchange("lock", JSONObject().put("launchId", launchId).apply {
            codes?.let { put("codes", it) }
        })

    fun connect(launchId: String, allocation: JSONObject?, pingResults: org.json.JSONArray?): JSONObject =
        exchange("connect", JSONObject().put("launchId", launchId).apply {
            allocation?.let { put("allocation", it) }
            pingResults?.let { put("pingResults", it) }
        })

    private fun exchange(operation: String, contents: JSONObject): JSONObject {
        if (endpoint.isBlank()) throw GaikaiAllocationException("Chiaki TV cloud launch server is not configured in this build.")
        if (contents.has("homeShare") || contents.optJSONObject("payload")?.optJSONObject("requestGameSpecification")?.has("homeShare") == true) {
            throw GaikaiAllocationException("Chiaki TV cloud launch does not support shared account IDs.")
        }
        try {
            val url = endpoint.toHttpUrl()
            require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
                url.query == null && url.fragment == null)
            require(!privateField.containsMatchIn(contents.toString()))
            val envelope = contents.put("operation", operation)
            val token = attestation()
            require(token.isNotBlank())
            val request = Request.Builder().url(url.newBuilder().addPathSegment("launch").build()).header("X-Firebase-AppCheck", token)
                .header("Cache-Control", "no-store")
                .post(envelope.toString().toRequestBody("application/json".toMediaType())).build()
            val response = execute(request)
            if (response.statusCode != 200) throw GaikaiAllocationException(
                "Chiaki TV cloud launch failed (HTTP ${response.statusCode}). Check the server and App Check."
            )
            return JSONObject(response.body).also {
                if (it.optBoolean("subscriptionRequired")) throw PsPlusSubscriptionException("PS Plus subscription required")
            }
        } catch (e: GaikaiAllocationException) {
            throw e
        } catch (e: PsPlusSubscriptionException) {
            throw e
        } catch (_: Exception) {
            throw GaikaiAllocationException("Chiaki TV cloud launch unavailable. Check App Check and the server.")
        }
    }

    companion object {
        private val privateField = Regex(""""[^"]*(npsso|cookie|password|access_token|refresh_token|accountId|authorization)[^"]*"\s*:""", RegexOption.IGNORE_CASE)
        private val client by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).callTimeout(45, TimeUnit.SECONDS).build()
        }

        private fun post(request: Request) = client.newCall(request).execute().use {
            HttpClient.Response(it.code, if (it.code == 200) it.peekBody(1048576L).string() else "", emptyMap())
        }

        fun forSession(context: Context) = CloudLaunchClient(
            BuildConfig.CLOUD_LOCK_URL,
            { Tasks.await(appCheck(context).getAppCheckToken(false), 20, TimeUnit.SECONDS).token }
        )

        private var provider: FirebaseAppCheck? = null

        @Synchronized private fun appCheck(context: Context): FirebaseAppCheck {
            provider?.let { return it }
            val options = FirebaseOptions.Builder().setProjectId(BuildConfig.LOCK_PROJECT)
                .setGcmSenderId(BuildConfig.LOCK_PROJECT_NUMBER)
                .setApplicationId(BuildConfig.LOCK_APP_ID).setApiKey(BuildConfig.LOCK_API_KEY).build()
            val app = FirebaseApp.initializeApp(context.applicationContext, options, "cloud-lock")
            return FirebaseAppCheck.getInstance(app).also {
                it.installAppCheckProviderFactory(PlayIntegrityAppCheckProviderFactory.getInstance())
                provider = it
            }
        }
    }
}
