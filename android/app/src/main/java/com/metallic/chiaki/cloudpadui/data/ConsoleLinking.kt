package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.metallic.chiaki.common.DiscoveredDisplayHost
import com.metallic.chiaki.common.DisplayHost
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.common.PsnDisplayHost
import com.metallic.chiaki.common.RegisteredHost
import com.metallic.chiaki.common.getDatabase
import com.metallic.chiaki.common.saveLinked
import com.metallic.chiaki.lib.ChiakiLog
import com.metallic.chiaki.lib.Regist
import com.metallic.chiaki.lib.RegistEvent
import com.metallic.chiaki.lib.RegistEventCanceled
import com.metallic.chiaki.lib.RegistEventFailed
import com.metallic.chiaki.lib.RegistEventSuccess
import com.metallic.chiaki.lib.RegistInfo
import com.metallic.chiaki.lib.Target
import com.metallic.chiaki.regist.PsnAutoRegistration
import io.reactivex.android.schedulers.AndroidSchedulers
import io.reactivex.schedulers.Schedulers

/** A console that can be added: found on this network (PIN pairing) and/or on the PSN account (no PIN). */
data class AddableConsole(
    val name: String,
    val isPS5: Boolean,
    val host: String?,      // LAN address, null for PSN-only consoles
    val psnDuid: String?,   // set when the console is linked to the PSN account (one-press registration)
)

/** Unregistered consoles currently found (LAN discovery + PSN), fed by the activity from MainViewModel.displayHosts. */
object ConsoleDiscovery {
    var addable by mutableStateOf<List<AddableConsole>>(emptyList())
    /** Set by Home's activity when a console that isn't registered here is chosen: Home opens its Add-a-console
     *  popup (PSN one-press link or PIN) instead of the legacy CloudPad screens. */
    var requestAddConsole by mutableStateOf(false)
    /** Set by Home's activity when a console over PSN needs a PSN sign-in first: Home opens the QR sign-in popup (it
     *  sets up the Remote Play tokens too) instead of the legacy CloudPad main screen. */
    var requestSignIn by mutableStateOf(false)
    /** Re-asks PSN for the account's consoles (set by Home's activity; Add a console calls it when it opens). */
    var refreshPsn: (() -> Unit)? = null
}

fun addableConsoles(hosts: List<DisplayHost>): List<AddableConsole> = mergeSightings(hosts.mapNotNull { h ->
    when {
        h.registeredHost != null -> null
        h is DiscoveredDisplayHost -> AddableConsole(h.name ?: if (h.isPS5) "PS5" else "PS4", h.isPS5, h.host.ifBlank { null }, h.psnDuid)
        h is PsnDisplayHost -> AddableConsole(h.name ?: if (h.isPS5) "PS5" else "PS4", h.isPS5, null, h.duid)
        else -> null
    }
})

/** The same console seen on the network and on the PSN account is one entry with both ways to link it (before, the
 *  network sighting won and only offered the PIN). Matched by PSN id, address, or name + model across the two sources. */
private fun mergeSightings(raw: List<AddableConsole>): List<AddableConsole> {
    val merged = mutableListOf<AddableConsole>()
    for (c in raw) {
        val i = merged.indexOfFirst { m ->
            (c.psnDuid != null && m.psnDuid == c.psnDuid) || (c.host != null && m.host == c.host) ||
                (m.name.equals(c.name, ignoreCase = true) && m.isPS5 == c.isPS5 && (m.host == null) != (c.host == null))
        }
        if (i < 0) merged += c
        else merged[i] = merged[i].let { m -> m.copy(host = m.host ?: c.host, psnDuid = m.psnDuid ?: c.psnDuid) }
    }
    return merged
}

/** Runs one console registration (same code paths as the legacy RegistExecute / RemotePlay screens). */
class ConsoleLinker(private val context: Context) {
    sealed class State {
        object Idle : State()
        data class Working(val message: String) : State()
        data class Done(val nickname: String) : State()
        data class Failed(val message: String) : State()
    }

    var state by mutableStateOf<State>(State.Idle)
        private set

    private val main = Handler(Looper.getMainLooper())
    private var regist: Regist? = null
    /** Counts attempts: what a cancelled one still reports is not the next one's. Main thread. */
    private var attempt = 0
    private var psn: PsnAutoRegistration? = null
    /** Why the last PIN pairing failed, read from the registration's own log (it reports no reason with the event):
     *  the console's RP-Application-Reason, a connect failure or a timeout. Kinds as libchiaki-core's PairingFailure. */
    @Volatile private var lanFailure: String? = null

    private fun noteLanLog(text: String) {
        val t = text.lowercase()
        val kind = when {
            "0x80108b09" in t || "invalid pin" in t -> "pin"
            "0x80108b02" in t -> "account"
            "0x80108b10" in t || "already in use" in t -> "in_use"
            "0x80108b11" in t || "rp-version" in t -> "version"
            "0x80108b15" in t -> "crash"
            "timed out" in t -> "timeout"
            "connect failed" in t || "failed to connect" in t || "getaddrinfo" in t || "search failed" in t -> "unreachable"
            else -> null
        }
        // the console's own reason outranks the transport errors that follow it
        if (kind != null && (lanFailure == null || lanFailure in setOf("timeout", "unreachable"))) lanFailure = kind
    }

    private fun lanFailureMessage(name: String): String = when (lanFailure) {
        "pin" -> "Wrong PIN. Enter the 8 digits $name shows right now; it makes a new one each time."
        "account" -> "$name didn't accept this PSN account. Sign in with the account you use on the console."
        "in_use" -> "Remote Play is busy on $name. End the other session, then try again."
        "version" -> "$name's system software doesn't match. Update the console, then try again."
        "crash" -> "Remote Play stopped on $name. Restart the console, then try again."
        "timeout" -> "$name didn't answer in time. Check it's on and on this network, then try again."
        "unreachable" -> "Couldn't reach $name. Check it's on, on this network, and Remote Play is turned on in its settings."
        else -> "That didn't work. Check the PIN and that the console is on, then try again."
    }

    /** PIN pairing on the local network. The PSN account id comes from the signed-in main account. [typed]: [host] was entered
     *  by hand, and is saved with the console. */
    fun startLan(name: String, host: String, isPS5: Boolean, pin: String, typed: Boolean = false) {
        cancel()
        val mine = attempt
        val accountId = runCatching { Base64.decode(Preferences(context).psnAccountId, Base64.DEFAULT) }.getOrNull()
        if (accountId == null || accountId.size != RegistInfo.ACCOUNT_ID_SIZE) {
            state = State.Failed("Sign in to PSN first — the console is linked to your account.")
            return
        }
        val info = RegistInfo(
            target = if (isPS5) Target.PS5_1 else Target.PS4_10,
            host = host, broadcast = false, psnOnlineId = null, psnAccountId = accountId, pin = pin.toInt()
        )
        state = State.Working("Linking $name…")
        try {
            lanFailure = null
            val log = ChiakiLog(ChiakiLog.Level.ALL.value) { _, text -> Log.d("ConsoleLinker", text); noteLanLog(text) }
            regist = Regist(info, log) { event -> main.post { if (attempt == mine) onEvent(event, name, host.takeIf { typed }) } }
        } catch (e: Exception) {
            state = State.Failed("Couldn't start linking. Try again.")
        }
    }

    private fun onEvent(event: RegistEvent, name: String, address: String?) {
        when (event) {
            is RegistEventCanceled -> state = State.Failed("Linking stopped. Try again.")
            is RegistEventFailed -> state = State.Failed(lanFailureMessage(name))
            is RegistEventSuccess -> {
                // replace any older registration of the same console (same MAC), like the legacy duplicate prompt's "yes"
                val registered = RegisteredHost(event.host)
                val mine = attempt
                // (saved to the end even if the pop-up closes meanwhile: the console has linked this device already)
                getDatabase(context).saveLinked(registered, address)
                    .subscribeOn(Schedulers.io())
                    .observeOn(AndroidSchedulers.mainThread())
                    .subscribe({ if (attempt == mine) state = State.Done(event.host.serverNickname ?: name) },
                        { if (attempt == mine) state = State.Failed("Linked, but saving the console failed. Try again.") })
            }
        }
    }

    /** One-press registration for a console on the PSN account (holepunch, no PIN). */
    fun startPsn(name: String, duid: String, isPS5: Boolean) {
        cancel()
        state = State.Working("Linking $name through PSN…")
        psn = PsnAutoRegistration(
            context = context, duid = duid, hostName = name, isPS5 = isPS5,
            onStatus = { msg -> state = State.Working(msg) },
            onSuccess = { nick -> state = State.Done(nick.ifBlank { name }) },
            onError = { msg -> state = State.Failed(msg) }
        ).also { it.start() }
    }

    fun reset() { cancel(); state = State.Idle }

    /** Ends what is running, and returns at once: closing the connections waits for the network, on threads of its own. */
    fun cancel() {
        attempt++
        regist?.let { r -> Thread({ runCatching { r.stop() }; runCatching { r.dispose() } }, "RegistClose").start() }
        regist = null
        psn?.cancel(); psn = null
    }

    fun dispose() = cancel()
}
