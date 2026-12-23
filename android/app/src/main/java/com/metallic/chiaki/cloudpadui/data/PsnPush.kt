package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * PSN's push connection while the app is open, as the PS App keeps one (its PushCluster, Va/g.java in the 25.10
 * decompile): PSN pushes party invitations and party events down it, nothing is polled. Same steps and headers:
 *  1. GET https://mobile-pushcl.np.communication.playstation.net/np/serveraddr?version=3.0&fields=keepAliveStatus
 *     &keepAliveStatusType=6  -> {"fqdn", "keepAliveStatus": {clientKeepAliveInterval, ...}}
 *  2. wss://<fqdn>/np/pushNotification, subprotocol np-pushpacket, X-PSN-APP-TYPE MOBILE_APP.PSAPP, protocol 3.0,
 *     keep-alive status type 6 (the PS App's IDLE; 3 is its VOICE_CHAT), pinged at the server's interval.
 * Signed in like party voice (this install's device id), so PSN sees one device. Messages with a "method" (1003, 1007)
 * are the connection's own; the rest are pushes with a "dataType". Every push type is logged by name (tag PsnPush), no
 * contents: the invitation's type name isn't readable in the PS App's compiled JavaScript, so the log says what it is.
 */
object PsnPush {
    private const val TAG = "PsnPush"
    private const val ADDR = "https://mobile-pushcl.np.communication.playstation.net/np/serveraddr" +
        "?version=3.0&fields=keepAliveStatus&keepAliveStatusType=6"

    private const val INVITE_POLL_MS = 20_000L

    /** Stream screens open (StreamActivity counts itself in and out): the invitation poll waits while any is. */
    val streamsOpen = java.util.concurrent.atomic.AtomicInteger(0)

    /** This run's push context: party members carry it, so PSN routes that party's events here. */
    val contextId: String = UUID.randomUUID().toString()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val base = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
    private var appCtx: Context? = null
    private var job: Job? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var running = false

    /** The screen that wants it open: only that one's [stop] closes it (a newer Home may have started by then). */
    private var owner: java.lang.ref.WeakReference<Context>? = null

    /** Opens the connection (idempotent). Reconnects on its own until [stop]. */
    @Synchronized fun start(context: Context) {
        appCtx = context.applicationContext
        owner = java.lang.ref.WeakReference(context)
        if (running) return
        running = true
        job = scope.launch { loop() }
    }

    @Synchronized fun stop(by: Context) {
        val mine = owner?.get()
        if (mine != null && mine !== by) return
        close()
    }

    /** Another sign-in: the connection is that account's, so it opens again as the new one. */
    @Synchronized fun restart(context: Context) {
        appCtx = context.applicationContext
        if (!running) return
        close()
        running = true
        job = scope.launch { loop() }
    }

    private fun close() {
        running = false
        job?.cancel(); job = null
        socket?.close(1000, null); socket = null
    }

    private suspend fun loop() {
        var backoff = 5_000L
        while (running) {
            val ctx = appCtx ?: return
            val closed = kotlinx.coroutines.CompletableDeferred<Unit>()
            val ok = runCatching { connect(ctx, closed) }.getOrElse { Log.w(TAG, "connect failed: ${it.javaClass.simpleName}"); false }
            if (ok) {
                backoff = 5_000L
                // invitations never come down this connection: the PS App hears of them from its phone notifications
                // (Sony's FCM, which only it can receive), and a console's invitation is a message in your group chat
                // with it (type 1201) plus an entry in the invitation list. Read while the app is open, new ones shown
                val poll = scope.launch {
                    while (true) {
                        delay(INVITE_POLL_MS)
                        // not while a stream runs: no extra requests next to it (pushed events still come in)
                        if (streamsOpen.get() == 0) appCtx?.let { PartyVoice.refreshInvites(it, announce = true) }
                    }
                }
                try { closed.await() } finally { poll.cancel() }
            }
            if (!running) return
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(120_000L)
        }
    }

    /** One connection; [closed] completes when it ends. False = it never opened. */
    private suspend fun connect(ctx: Context, closed: kotlinx.coroutines.CompletableDeferred<Unit>): Boolean {
        val token = PartyVoice.pushToken(ctx) ?: run { Log.w(TAG, "not signed in to PSN"); return false }
        val addr = base.newCall(Request.Builder().url(ADDR).header("Authorization", "Bearer $token").build()).execute().use { r ->
            if (!r.isSuccessful) { Log.w(TAG, "serveraddr -> ${r.code}"); return false }
            JSONObject(r.body?.string().orEmpty())
        }
        val fqdn = addr.optString("fqdn").takeIf { it.isNotBlank() } ?: run { Log.w(TAG, "serveraddr: no fqdn"); return false }
        // the server's keep-alive interval (seconds); 30 s if it doesn't say
        val interval = addr.optJSONObject("keepAliveStatus")?.optInt("clientKeepAliveInterval", 30)?.takeIf { it in 5..600 } ?: 30
        val client = base.newBuilder().pingInterval(interval.toLong(), TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
        val req = Request.Builder().url("wss://$fqdn/np/pushNotification")
            .header("Authorization", "Bearer $token")
            .header("Sec-WebSocket-Protocol", "np-pushpacket")
            .header("X-PSN-PROTOCOL-VERSION", "3.0")
            .header("X-PSN-RECONNECTION", "false")
            .header("X-PSN-KEEP-ALIVE-STATUS-TYPE", "6")
            .header("X-PSN-APP-TYPE", "MOBILE_APP.PSAPP")
            .header("X-PSN-APP-VER", "25.10.0")
            .header("X-PSN-OS-VER", Build.VERSION.RELEASE ?: "14")
            .build()
        val opened = kotlinx.coroutines.CompletableDeferred<Boolean>()
        // stopped, or restarted as another account, while the address was being asked for
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        socket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "connected (keep-alive ${interval}s)")
                opened.complete(true)
                // invitations sent while the app was closed: read once, listed without a notice
                appCtx?.let { PartyVoice.refreshInvites(it, announce = false) }
            }
            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = handle(bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "closed ($code)"); opened.complete(false); closed.complete(Unit)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "dropped: ${t.javaClass.simpleName}${response?.let { " (HTTP ${it.code})" } ?: ""}")
                opened.complete(false); closed.complete(Unit)
            }
        })
        return opened.await()
    }

    /** The push's dataType wherever it sits: top level, or inside a nested object / a JSON string (a packet's body). */
    private fun dataTypeIn(o: JSONObject, depth: Int): String? {
        o.optString("dataType").takeIf { it.isNotBlank() }?.let { return it }
        if (depth > 3) return null
        for (k in o.keys()) {
            when (val v = o.opt(k)) {
                is JSONObject -> dataTypeIn(v, depth + 1)?.let { return it }
                is org.json.JSONArray -> for (i in 0 until v.length()) (v.opt(i) as? JSONObject)?.let { x -> dataTypeIn(x, depth + 1)?.let { return it } }
                is String -> if (v.startsWith("{")) runCatching { JSONObject(v) }.getOrNull()?.let { x -> dataTypeIn(x, depth + 1)?.let { return it } }
            }
        }
        return null
    }

    /** The message's field names, nested two levels (values left out). */
    private fun shape(o: JSONObject, depth: Int): String = o.keys().asSequence().toList().joinToString(",") { k ->
        val v = o.opt(k)
        when {
            depth < 2 && v is JSONObject -> "$k{${shape(v, depth + 1)}}"
            depth < 2 && v is String && v.startsWith("{") -> runCatching { JSONObject(v) }.getOrNull()?.let { "$k\"{${shape(it, depth + 1)}}\"" } ?: k
            else -> k
        }
    }

    private fun handle(text: String) {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: run { Log.i(TAG, "push: not JSON (${text.length} chars)"); return }
        // only 1003 and 1007 are the connection's own (the PS App's Va/g.java handles just those two); every other method
        // (3001 here) is a notification and goes on, as the PS App hands it to its JavaScript. Treating 3001 as the
        // connection's dropped every party push: someone joining showed nothing
        val method = o.optInt("method", -1)
        if (method == 1003 || method == 1007) { Log.i(TAG, "connection message $method (return ${o.optInt("returnCode")})"); return }
        val type = dataTypeIn(o, 0).orEmpty()
        // the type's name and the message's shape (field names only): what kind of push it is, nothing personal
        Log.i(TAG, "push${if (method >= 0) " $method" else ""}: ${type.ifBlank { "(no dataType)" }} {${shape(o, 0)}}")
        val ctx = appCtx ?: return
        when {
            // a member's voice offer / answer / request for the bridge (Miranda signalling, "customMessage:noSeq:created")
            type.contains("customMessage") -> PartyVoice.onCustomMessage(o)
            type.contains("nvitation", ignoreCase = true) -> PartyVoice.refreshInvites(ctx, announce = true)
            // the party we're in (the names are libsession-manager.so's): someone joined or left, its voice bridge changed
            type.startsWith("psn:sessionManager:sys:v2:ps:members:") -> PartyVoice.onMembersChanged()
            type.startsWith("psn:sessionManager:sys:v2:ps:bridges:") -> PartyVoice.onBridgesChanged()
            type == "psn:sessionManager:sys:v2:partySession:deleted" -> { PartyVoice.onPartyDeleted(); PartyVoice.refreshInvites(ctx, announce = false) }
            // our party's other events (custom data, owner, ...) need nothing here
            type.startsWith("psn:sessionManager:sys:v2:ps:") -> Unit
            // a group chat's: a party opened in one reaches you that way
            type.contains("gamingLoungeGroups", ignoreCase = true) || type.contains(":group", ignoreCase = true) -> PartyVoice.refreshInvites(ctx, announce = true)
            // anything else party-shaped we haven't seen yet: read the invitation list once, so an invitation pushed under
            // a name we don't know still shows up (the log line above names it, to match it directly next time)
            type.contains("party", ignoreCase = true) -> PartyVoice.refreshInvites(ctx, announce = true)
        }
    }
}
