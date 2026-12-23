package com.metallic.chiaki.cloudplay.api

import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CloudLaunchClientTest {
    private val url = "https://example.invalid/"
    private val ok = HttpClient.Response(200, "{}", emptyMap())

    @Test fun missingEndpointStopsBeforeAttestation() {
        val route = CloudLaunchClient("", { error("attested") }) { error("network") }
        val error = assertThrows(GaikaiAllocationException::class.java) {
            route.prepare("pc", "kratos", false, JSONObject())
        }
        assertTrue(error.message!!.contains("not configured"))
    }

    @Test fun threeOperationsUseOnlyTheLaunchHandle() {
        val operations = mutableListOf<String>()
        val route = CloudLaunchClient(url, { "proof" }) { req ->
            assertEquals("/launch", req.url.encodedPath)
            assertEquals("proof", req.header("X-Firebase-AppCheck"))
            assertNull(req.header("Cookie"))
            val body = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
            assertFalse(body.has("sessionId"))
            assertFalse(body.has("sessionKey"))
            val operation = body.getString("operation")
            operations.add(operation)
            if (operation != "prepare") assertEquals("launch-handle", body.getString("launchId"))
            ok.copy(body = """{"status":200,"launchId":"launch-handle"}""")
        }
        val handle = route.prepare("pc", "kratos", false, JSONObject()).getString("launchId")
        route.lock(handle, JSONObject().put("gkCloudAuthCode", "sample"))
        route.connect(handle, JSONObject().put("dataCenter", "sample"), JSONArray())
        route.connect(handle, null, null)
        assertEquals(listOf("prepare", "lock", "connect", "connect"), operations)
    }

    @Test fun blockedFieldsDoNotReachWorker() {
        for (field in listOf("npsso", "access_token", "accountId", "homeShare")) {
            val route = CloudLaunchClient(url, { error("attested") }) { error("network") }
            val payload = JSONObject().put("requestGameSpecification", JSONObject().put(field, "secret"))
            assertThrows(GaikaiAllocationException::class.java) { route.prepare("pc", "kratos", false, payload) }
        }
    }

    @Test fun errorsAndSubscriptionRejectionDoNotReplay() {
        var count = 0
        val route = CloudLaunchClient(url, { "proof" }) { count++; ok.copy(body = """{"status":403,"subscriptionRequired":true}""") }
        assertThrows(PsPlusSubscriptionException::class.java) { route.lock("launch-handle", null) }
        assertEquals(1, count)
    }
}
