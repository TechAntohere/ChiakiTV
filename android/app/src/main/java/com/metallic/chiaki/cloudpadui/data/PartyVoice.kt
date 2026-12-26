package com.metallic.chiaki.cloudpadui.data

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * PSN party voice chat, rebuilt from what the PS App does (PS_APP_PARTY_VOICE_RESEARCH.md): a party session on PSN's
 * session manager, a voice bridge on rtcBridge (Sony's media server, an SFU), and one WebRTC connection to it, audio only.
 * The bridge makes the offer and we answer; our mic goes out on our own m-line, every other member's voice comes in on
 * theirs. The open-source WebRTC library (io.github.webrtc-sdk), no Sony code. Signed in as the PS App, with this
 * install's device id.
 *
 * The requests are the PS App's own (25.10: its JavaScript bundle for the lists, invitations and asking to join,
 * libsession-manager.so for the session, libMirandaParty.so for the bridge):
 *  - lists come back as "v2PartySessions" (never "partySessions"), sessions are read with the ids in a header and a view;
 *  - an invitation in the list names its sender by account id only, so names are looked up;
 *  - the parties you can join are sys/gameBase/parties/bulkGet, fed with the parties open in your group chats;
 *  - sending invitations needs an invitationType.
 * Logged by name and status only (tag PartyVoice): no tokens, ids or names.
 */
object PartyVoice {
    private const val TAG = "PartyVoice"
    private const val SM = "https://m.np.playstation.com/api/sessionManager"
    private const val GROUPS = "https://m.np.playstation.com/api/gamingLoungeGroups"
    // versioned like sessionManager's /v2: the PS App's party core (WebApiClient.decideSeverity) matches its rtcBridge
    // paths as /v1/bridges/.../peers. Unversioned, Akamai answered every call with a 403 "Access Denied" page
    private const val BRIDGE = "https://m.np.playstation.com/api/rtcBridge/v1"
    private const val STUN = "stun:stn.np.community.playstation.net"
    private const val SESSION_IDS = "X-PSN-SESSION-MANAGER-SESSION-IDS"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    enum class Status { Idle, Starting, Connecting, Connected, Failed }

    /** [micOn]: the member's voiceChatActivated (off = they muted themselves) */
    data class Member(val accountId: String, val onlineId: String, val me: Boolean = false, val micOn: Boolean = true)

    /** How loud each member is right now (0..1, by accountId; yours under your own id): who's talking */
    var levels by mutableStateOf<Map<String, Float>>(emptyMap())
        private set
    @Volatile private var micLevel = 0f

    var status by mutableStateOf(Status.Idle)
        private set
    var members by mutableStateOf<List<Member>>(emptyList())
        private set
    var muted by mutableStateOf(false)
        private set
    /** The last thing that went wrong, for the toast */
    var error by mutableStateOf<String?>(null)
        private set
    val inParty get() = status == Status.Connecting || status == Status.Connected || status == Status.Starting

    /** A party someone invited you to, or one open in a group chat of yours. */
    data class Invite(val fromAccountId: String, val fromName: String, val sessionId: String, val at: Long = 0L)
    /** Invitations waiting, newest first: the side menu lists them with Join */
    var invites by mutableStateOf<List<Invite>>(emptyList())
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

    // the party we're in. Changed only by the flow that holds [flow] (start, join, leave, the party ending)
    private val flow = Mutex()
    @Volatile private var sessionId: String? = null
    @Volatile private var bridgeId: String? = null
    @Volatile private var bridgeToken: String? = null
    @Volatile private var peerId: String? = null
    private var createdBridge = false
    /** Counts parties: anything still running for an earlier one stops when it notices. */
    @Volatile private var partyNo = 0
    /** The party the flow holding [flow] is about: left meanwhile, it shows nothing more. */
    @Volatile private var flowNo = 0
    private fun show(s: Status) { if (flowNo == partyNo) status = s }

    // WebRTC
    private val negotiation = Mutex()
    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    private var pc: PeerConnection? = null
    private var micSource: AudioSource? = null
    private var micTrack: AudioTrack? = null
    private var dataChannel: DataChannel? = null
    private var gathering: CompletableDeferred<Unit>? = null
    private var connected: CompletableDeferred<Boolean>? = null
    private var commDeviceSet = false
    @Volatile private var appCtx: Context? = null
    private var reconnect: Job? = null

    // direct voice: one WebRTC connection per member (see "voice, direct" below); the bridge only when a member asks
    private class Direct(val accountId: String, val platform: String, val pc: PeerConnection, val offerer: Boolean) {
        @Volatile var control: DataChannel? = null
        @Volatile var closed = false
        @Volatile var heard = false
        val gathered = CompletableDeferred<Unit>()
    }
    private val direct = java.util.concurrent.ConcurrentHashMap<String, Direct>()
    /** members whose SDP carried Opus as opus/16000/2 (a PS5): our SDP to them says 16000 back */
    private val opus16k = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val OPUS_16K = Regex("""(a=rtpmap:\d+ opus/)16000/2""")
    private val OPUS_48K = Regex("""(a=rtpmap:\d+ opus/)48000/2""")
    private val directLock = Mutex()
    /** voice is on in the party (voiceChatActivated sent) */
    @Volatile private var directOn = false
    /** a member asked for the bridge (bridge_fallback): direct connections are closed, the bridge carries voice */
    @Volatile private var onBridge = false
    /** completes on the first member connected directly, or on the switch to the bridge */
    @Volatile private var directReady: CompletableDeferred<Unit>? = null
    private val signalSeq = java.util.concurrent.atomic.AtomicInteger(0)

    // ---------------------------------------------------------------- what the UI calls

    /** A new party with you in it, voice on; [inviteAccountId] gets an invitation. */
    fun start(context: Context, inviteAccountId: String?, done: (String) -> Unit) = launchFlow(context, done) {
        // as the PS App's party (read off a live one a console stays in): an empty sessionName, invite-only
        fun body(named: Boolean) = JSONObject().put("v2PartySessions", JSONArray().put(JSONObject()
            .put("sessionType", "ROOM")
            .put("maxMembers", 16)
            .apply { if (named) put("sessionName", "") }
            .put("joinableUserType", "INVITE_ONLY")
            .put("visibilityType", "INVITE_ONLY")
            .put("members", JSONArray().put(myMember()))))
        val created = (sm("POST", "/v2/partySessions", body(true))
            ?: if (lastCode == 400) sm("POST", "/v2/partySessions", body(false)) else null)
            ?: return@launchFlow fail(said("Couldn't start a party"))
        val session = sessionsIn(created).firstOrNull()
        val sid = session?.str("sessionId") ?: return@launchFlow fail("PSN didn't return the party")
        sessionId = sid
        showMembers(session)
        // no bridge up front: voice goes straight to each member (as the PS App does); one makes the bridge only if a
        // member asks for it (bridge_fallback). A bridge made for a new party restarted every console's voice
        val invited = inviteAccountId == null || sendInvite(sid, inviteAccountId)
        startDirectVoice() ?: return@launchFlow fail(said("Couldn't turn party voice on"))
        "Party started" + when { inviteAccountId == null -> ""; invited -> ", invite sent"; else -> ", but the invite wasn't sent" }
    }

    /** Join the party [accountId] is in (a friend's), or one they invited you to. Asks to join when it isn't open to you. */
    fun joinFriend(context: Context, accountId: String, done: (String) -> Unit) = launchFlow(context, done) {
        val p = openParties().firstOrNull { o -> o.members().any { it.str("accountId") == accountId } || o.str("inviterId") == accountId }
            ?: userParty(accountId)
            ?: return@launchFlow fail("They're not in a party you can join")
        val sid = p.str("sessionId") ?: return@launchFlow fail("They're not in a party you can join")
        // partyJoinable / partyRequestToJoinable: what PSN says you may do (both missing: it didn't say, so try)
        if (p.has("partyJoinable") && !p.optBoolean("partyJoinable", true) && p.str("inviterId") == null)
            return@launchFlow askToJoin(sid, p.optBoolean("partyRequestToJoinable", false))
        join(sid, "Joined the party")
    }

    /** Join a party you were invited to (from the side menu's invitation row). */
    fun joinInvite(context: Context, inv: Invite, done: (String) -> Unit) = launchFlow(context, done) {
        val sid = inv.sessionId
        val msg = join(sid, "Joined ${inv.fromName}'s party")
        // joined, or gone from PSN: either way it isn't waiting any more. Anything else stays, to try again
        if (status == Status.Connected || msg == ENDED)
            withContext(Dispatchers.Main) { invites = invites.filter { it.sessionId != sid } }
        msg
    }
    private const val ENDED = "The party has ended"

    /** Dismisses an invitation in the app (PSN keeps it until it expires or the party ends). */
    fun dismissInvite(inv: Invite) {
        dismissed += inv.sessionId to inv.at
        invites = invites.filter { it.sessionId != inv.sessionId }
    }
    private val dismissed = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String, Long>>()

    /** An invitation to the party you're in. */
    fun invite(accountId: String, done: (String) -> Unit) {
        val sid = sessionId ?: run { done("You're not in a party"); return }
        scope.launch {
            val ok = sendInvite(sid, accountId)
            withContext(Dispatchers.Main) { done(if (ok) "Invite sent" else said("Couldn't send the invite")) }
        }
    }

    fun toggleMute() {
        muted = !muted
        val on = !muted
        scope.launch { negotiation.withLock { runCatching { micTrack?.setEnabled(on) } } }
    }

    fun leave(done: ((String) -> Unit)? = null) {
        // shown as left at once; PSN is told in the background
        status = Status.Idle; members = emptyList(); muted = false
        val no = ++partyNo
        // still connecting: the wait for the media ends now
        connected?.complete(false); directReady?.complete(Unit)
        scope.launch {
            flow.withLock { if (no == partyNo) tearDown(tellPsn = true) }
            done?.let { withContext(Dispatchers.Main) { it("Left the party") } }
        }
    }

    /**
     * Another profile (or signed out): out of the party as the account that is in it, then nothing of that account's is
     * kept, its invitations included.
     */
    internal fun resetProfile() {
        val was = token
        status = Status.Idle; members = emptyList(); muted = false; invites = emptyList(); error = null
        names.clear(); dismissed.clear()
        partyNo++
        connected?.complete(false); directReady?.complete(Unit)
        partyAccess = null; partyOwner = null
        scope.launch {
            flow.withLock {
                // with the sign-in of the account that is in the party, not the new one's
                if (sessionId != null) tearDown(tellPsn = true, bearer = was)
            }
        }
    }

    // ---------------------------------------------------------------- invitations and parties you can join

    private val inviteReads = Mutex()
    @Volatile private var inviteReadAt = 0L
    @Volatile private var announceNext = false

    /**
     * PSN's invitation list, and the parties open in your group chats. Read when the push connection reports something
     * that may be one, when it connects (sent while the app was closed), and when the side menu opens: never on a timer. A
     * new one gets a notice. [announce] = false: no notice (catching up, where several at once would be noise).
     */
    internal fun refreshInvites(context: Context, announce: Boolean) {
        appCtx = context.applicationContext
        if (announce) announceNext = true
        scope.launch {
            inviteReads.withLock {
                // several pushes come at once for one invitation: the read that ran meanwhile already has it
                val now = android.os.SystemClock.elapsedRealtime()
                val wait = 1_500L - (now - inviteReadAt)
                if (inviteReadAt != 0L && wait > 0) {
                    if (!announceNext && !announce) return@withLock
                    delay(wait)
                }
                inviteReadAt = android.os.SystemClock.elapsedRealtime()
                val tell = announceNext.also { announceNext = false }
                val epoch = Accounts.epoch
                val direct = sm("GET", "/v2/users/me/partySessionsInvitations", null) ?: return@withLock
                val all = (invitationsIn(direct) + groupParties())
                    .filter { it.sessionId != sessionId && (it.sessionId to it.at) !in dismissed }
                    .distinctBy { it.sessionId }
                // parties that have ended stay in PSN's list for a while: only those that still exist. Not knowing keeps them
                val alive = if (all.isEmpty()) emptySet() else readSessions(all.map { it.sessionId })
                    ?.filter { it.members().isNotEmpty() || !it.has("members") }?.mapNotNull { it.str("sessionId") }?.toSet()
                val open = all.filter { alive == null || it.sessionId in alive }
                    .map { it.copy(fromName = nameOf(it.fromAccountId)) }.sortedByDescending { it.at }
                withContext(Dispatchers.Main) {
                    if (epoch != Accounts.epoch) return@withContext
                    val fresh = open.filter { n -> invites.none { it.sessionId == n.sessionId } }
                    invites = open
                    if (tell) fresh.firstOrNull()?.let {
                        Notices.info("${it.fromName} invited you to a party", "Open the side menu to join", com.metallic.chiaki.cloudpadui.ui.Ic.friends,
                            key = "party:${it.sessionId}")
                    }
                }
            }
        }
    }

    /** {"invitations":[{"from":{"accountId"},"sessionId","receivedTimestamp"}]}: the PS App's own reading of it. */
    private fun invitationsIn(o: JSONObject): List<Invite> = o.optJSONArray("invitations").objects().mapNotNull {
        val sid = it.str("sessionId") ?: it.optJSONObject("partySession")?.str("sessionId") ?: return@mapNotNull null
        Invite(it.optJSONObject("from")?.str("accountId").orEmpty(), "A friend", sid, it.optString("receivedTimestamp").toLongOrNull() ?: 0L)
    }

    /** Parties open in the group chats you're in: how a party started for a group (or a direct message) reaches you. */
    private fun groupParties(): List<Invite> =
        call("GET", "$GROUPS/v1/members/me/groups/openPartySessions", null, emptyMap())?.optJSONArray("openPartySessions").objects().mapNotNull {
            val sid = it.str("sessionId") ?: return@mapNotNull null
            val from = it.optJSONObject("inviter")?.str("accountId") ?: it.optJSONObject("from")?.str("accountId") ?: it.str("inviterAccountId")
            Invite(from.orEmpty(), "A friend", sid, it.optString("invitedTimestamp").toLongOrNull() ?: 0L)
        }

    /** The parties you can see (the PS App's list): friends' parties, invitations, group chats. [inviterId] is added. */
    private fun openParties(): List<JSONObject> {
        val direct = sm("GET", "/v2/users/me/partySessionsInvitations", null)?.let { invitationsIn(it) }.orEmpty()
        val groups = groupParties()
        val invited = (direct + groups).distinctBy { it.sessionId }
        val body = JSONObject().put("groupInvitedPartySessions", JSONArray().also { a ->
            groups.take(100).forEach { a.put(JSONObject().put("sessionId", it.sessionId).put("invitedTimestamp", it.at)) }
        })
        val list = (sm("POST", "/v2/sys/gameBase/parties/bulkGet?limit=50", body)
            ?: sm("POST", "/v2/sys/gameBase/parties/bulkGet", body))?.optJSONArray("parties").objects().toMutableList()
        // friends' parties by the plain list as well, and any invitation the first one left out
        list += sessionsIn(sm("GET", "/v2/friends/partySessions", null)).filter { o -> list.none { it.str("sessionId") == o.str("sessionId") } }
        invited.forEach { inv ->
            val p = list.firstOrNull { it.str("sessionId") == inv.sessionId }
                ?: JSONObject().put("sessionId", inv.sessionId).also { list += it }
            if (inv.fromAccountId.isNotBlank()) p.put("inviterId", inv.fromAccountId)
        }
        list.forEach { p -> p.optJSONObject("inviter")?.str("accountId")?.let { if (!p.has("inviterId")) p.put("inviterId", it) } }
        // a list that names no members: read them
        val bare = list.filter { !it.has("members") }.mapNotNull { it.str("sessionId") }
        if (bare.isNotEmpty()) readSessions(bare)?.forEach { full ->
            list.firstOrNull { it.str("sessionId") == full.str("sessionId") }?.let { p ->
                for (k in full.keys()) if (!p.has(k)) p.put(k, full.get(k))
            }
        }
        return list
    }

    /** A friend's own party, asked for by name (null: none, or not shown to you). */
    private fun userParty(accountId: String): JSONObject? = sessionsIn(sm("GET", "/v2/users/$accountId/partySessions", null)).firstOrNull()

    /** Not open to you: ask its owner, who sends an invitation if they accept (the PS App's request to join). */
    private suspend fun askToJoin(sid: String, allowed: Boolean): String {
        if (!allowed) return fail("That party is invite only")
        val ok = sm("POST", "/v2/partySessions/$sid/requestToJoin", JSONObject().put("requestedTarget", "OWNER")) != null
        if (!ok) return fail(said("Couldn't ask to join"))
        show(Status.Idle)
        return "Asked to join. You'll get an invitation if they accept"
    }

    private fun sendInvite(sid: String, accountId: String): Boolean =
        sm("POST", "/v2/partySessions/$sid/invitations", JSONObject()
            .put("invitations", JSONArray().put(JSONObject().put("to", JSONObject().put("accountId", accountId))))
            .put("invitationType", "NORMAL")) != null

    /** Account id -> name: from your friends, else asked of PSN once. */
    private val names = java.util.concurrent.ConcurrentHashMap<String, String>()
    private suspend fun nameOf(accountId: String): String {
        if (accountId.isBlank()) return "A friend"
        names[accountId]?.let { return it }
        com.metallic.chiaki.cloudpadui.ui.HomeWidgetData.friends?.firstOrNull { it.accountId == accountId }?.onlineId?.takeIf { it.isNotBlank() }?.let { return it }
        val t = bearer() ?: return "A friend"
        val n = runCatching { com.metallic.chiaki.friends.FriendsService.fetchProfile(t, accountId)?.first }.getOrNull()?.takeIf { it.isNotBlank() } ?: return "A friend"
        names[accountId] = n
        return n
    }

    // ---------------------------------------------------------------- pushes (PsnPush)

    /** The party's member list changed: re-read who's in it, and whose voice comes in. */
    internal fun onMembersChanged() = partyPush { sid ->
        readSession(sid)
        if (!onBridge) {
            // someone new: a moment for their own offer to us first (both offering at once is a collision), then ours
            if (directOn) { delay(1_500); connectMembers() }
            return@partyPush
        }
        // the bridge says so too (offerUpdated), but not always in time: ask it for its offer either way
        delay(1_200)
        renegotiate()
    }

    /** A bridge was put in the party, or replaced: connect to it if we have none. */
    internal fun onBridgesChanged() = partyPush { sid ->
        val before = bridgeId
        readSession(sid)
        // talking directly, a bridge in the party changes nothing: a member that wants it says so (bridge_fallback)
        if (onBridge && bridgeId != null && bridgeId != before) scheduleReconnect("the party's bridge changed")
    }

    /** A party ended on PSN: if it was ours, we're out of it. */
    internal fun onPartyDeleted() {
        if (!inParty) return
        val no = partyNo
        scope.launch {
            val sid = sessionId ?: return@launch
            val still = readSessions(listOf(sid)) ?: return@launch   // no answer: not proof that it ended
            if (no == partyNo && still.none { it.str("sessionId") == sid }) ended("The party ended")
        }
    }

    private fun partyPush(work: suspend (String) -> Unit) {
        val sid = sessionId ?: return
        if (!inParty) return
        val no = partyNo
        scope.launch { if (no == partyNo) runCatching { work(sid) }.onFailure { Log.w(TAG, "push: ${it.javaClass.simpleName}") } }
    }

    private suspend fun ended(why: String) {
        val no = partyNo
        flow.withLock {
            if (no != partyNo) return
            partyNo++
            tearDown(tellPsn = false)
        }
        withContext(Dispatchers.Main) {
            status = Status.Idle; members = emptyList(); muted = false; error = why
            Notices.info(why, "Voice chat is off", com.metallic.chiaki.cloudpadui.ui.Ic.friends, key = "party-ended")
        }
    }

    /** The sign-in the push connection uses: the party's own (this install's device id), as the PS App's push does. */
    internal suspend fun pushToken(context: Context): String? = withContext(Dispatchers.IO) { appCtx = context.applicationContext; bearer() }

    // ---------------------------------------------------------------- party session

    private fun myMember() = JSONObject()
        .put("accountId", "me").put("platform", "me")
        // off on joining and turned on right after (PATCH members/me), as the PS App does: a console answers a voice
        // offer only from a member it has seen turn voice on
        .put("voiceChatActivated", false)
        // the push connection's context, so PSN sends this party's events (members joining / leaving) to it; a fresh
        // random one each time had nothing listening on it
        .put("pushContexts", JSONArray().put(JSONObject().put("contextId", PsnPush.contextId)))
        // the party engine's record of this member. A console reads it from everyone in the party and left within a
        // second of joining ours, which had none
        .put("isOnShareScreen", false)
        .put("customData4", voiceRecord(""))

    /**
     * What the PS App's party engine (libMirandaParty, PartySessionChannelMemberCustomData::Encode) puts in its
     * customData4: base64 of a JSON array of ten strings. 2: always "1"; 3: "1" when peer-to-peer is restricted; 4: the
     * engine version, "6." + MirandaCommon (2) + "." + SceWebRtc (0); 5..7: flags the PS App sends as "0" unless a
     * setting is on; 8: which bridge peer is this member's (empty until it has one); 9: empty.
     * 8 is the room-party channel member property 4 (RequestUpdateChannelMemberProperty, Bind 0x9e01dc: CustomDataSlot
     * 11 = customData4[8]), value bridgeId + "\n" + peerId (ChannelMemberBridgeInfoPropertyValue::Format).
     */
    private fun voiceRecord(bridgePeer: String): String = android.util.Base64.encodeToString(
        JSONArray(listOf("", "", "1", "0", "6.2.0", "0", "0", "0", bridgePeer, "")).toString().toByteArray(), android.util.Base64.NO_WRAP)

    /**
     * Which bridge peer is ours, as the PS App's engine publishes it once it is on the bridge (BridgeInfoAccessor::
     * SetBridgePeerId -> member property 4 -> customData4[8], "bridgeId\npeerId"): the whole record again with it filled
     * in. A console looks up each member's peer on the bridge with it. (Not customData2: that slot is the block-list
     * state, getBlockStateStoredCustomDataSlot.)
     */
    private fun publishBridgePeer(bid: String, pid: String) {
        val sid = sessionId ?: return
        val body = JSONObject().put("customData4", voiceRecord("$bid\n$pid"))
        if (sm("PATCH", "/v2/partySessions/$sid/members/me", body) != null) return
        val me = Accounts.mainId.ifBlank { return }
        sm("PATCH", "/v2/partySessions/$sid/members/$me", body)
    }

    /** A request on the bridge's API channel: {"category":"request","type","id","payload"}, as text. */
    private fun bridgeRequest(dc: DataChannel, type: String, payload: JSONObject) {
        val msg = JSONObject().put("category", "request").put("type", type).put("id", ++bridgeRequestId).put("payload", payload)
        val ok = runCatching { dc.send(DataChannel.Buffer(ByteBuffer.wrap(msg.toString().toByteArray()), false)) }.getOrDefault(false)
        Log.i(TAG, "bridge: $type ${if (ok) "sent" else "not sent"}")
    }

    private fun sendBinary(dc: DataChannel, text: String): Boolean =
        runCatching { dc.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), true)) }.getOrDefault(false)

    /** The others' bridge peers, from their record (customData4[8] = bridgeId \n peerId): the bridge forwards their
     *  voice to us, and ours to them, only once we name them. */
    private fun updatePeers(session: JSONObject) {
        lastSession = session
        val bid = bridgeId ?: return
        val others = session.members().mapNotNull { m -> bridgePeerOf(m)?.takeIf { (b, p) -> b == bid && p != peerId }?.second }.toSet()
        if (others != subscribed) { subscribed = others; sendPubSub() }
        // and a control channel to each of them, as the PS App opens one once it knows the member's bridge peer
        others.forEach { openMemberChannel(it) }
    }

    /** A member's (bridgeId, peerId) from its record's field 8, null when it has none yet. */
    private fun bridgePeerOf(m: JSONObject): Pair<String, String>? {
        val v = m.str("customData4") ?: return null
        val a = runCatching { JSONArray(String(android.util.Base64.decode(v, android.util.Base64.DEFAULT))) }.getOrNull() ?: return null
        val parts = a.optString(8).split('\n')
        return if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) parts[0] to parts[1] else null
    }

    /** The other members' bridge peers last sent to the bridge (setMediaPubSubPeers). */
    @Volatile private var subscribed: Set<String> = emptySet()
    private var bridgeRequestId = 0L

    /**
     * The PS App's BridgeConnectionInternal::SetMediaPubSubPeers over the bridge's data channel
     * (rtc_bridge::DcApi::Request::formatRequestBody / DcSetMediaPubSubPeersApi::Request::Init):
     * {"category":"request","type":"setMediaPubSubPeers","id":n,"payload":{"mediaSubscriptionPeers":[..],
     * "mediaPublishmentPeers":[..]}}. Everyone else's peer both ways: we hear them, they hear us.
     */
    private fun sendPubSub() {
        val dc = dataChannel ?: return
        if (runCatching { dc.state() }.getOrNull() != DataChannel.State.OPEN) return
        val peers = JSONArray(subscribed.toList())
        val msg = JSONObject().put("category", "request").put("type", "setMediaPubSubPeers").put("id", ++bridgeRequestId)
            .put("payload", JSONObject().put("mediaSubscriptionPeers", peers).put("mediaPublishmentPeers", JSONArray(subscribed.toList())))
        val ok = runCatching { dc.send(DataChannel.Buffer(java.nio.ByteBuffer.wrap(msg.toString().toByteArray()), false)) }.getOrDefault(false)
        Log.i(TAG, "bridge: setMediaPubSubPeers with ${subscribed.size} peer(s) ${if (ok) "sent" else "not sent"}")
    }

    /** The voice record of someone else in the party, as text: flags and version only, nothing that identifies them. */
    private fun recordOf(m: JSONObject): String {
        val slots = (1..4).filter { m.has("customData$it") }
        val two = m.str("customData2")?.let { v ->
            runCatching { String(android.util.Base64.decode(v, android.util.Base64.DEFAULT)) }.getOrNull()
                ?.split('\n')?.joinToString("/", " 2=") { "#${it.length}" } ?: " 2=not base64"
        }.orEmpty()
        val four = m.str("customData4")?.let { v ->
            runCatching { String(android.util.Base64.decode(v, android.util.Base64.DEFAULT)) }.getOrNull()
                ?.let { t -> runCatching { JSONArray(t) }.getOrNull() }
                ?.let { a -> (0 until a.length()).joinToString(",", "[", "]") { i -> if (i in 2..7) a.optString(i) else "#${a.optString(i).length}" } }
                ?: "not a record (${v.length} chars)"
        }
        return "customData$slots" + two + (four?.let { " 4=$it" } ?: "")
    }

    private suspend fun join(sid: String, joinedText: String): String {
        sm("POST", "/v2/partySessions/$sid/members", JSONObject().put("members", JSONArray().put(myMember())))
            ?: return fail(when (lastCode) {
                404, 410 -> ENDED
                403 -> said("You can't join this party")
                else -> said("Couldn't join the party")
            })
        sessionId = sid
        // who's in it; voice then goes straight to each of them, the bridge only if one asks for it
        readSession(sid)
        startDirectVoice() ?: return fail(said("Couldn't turn party voice on"))
        return joinedText
    }

    /** Makes the party's voice bridge and puts it in the session. Someone else's that got there first is used instead. */
    private suspend fun openBridge(sid: String): Boolean {
        val b = bridgeCall("POST", "/bridges", JSONObject(), withToken = false)?.optJSONObject("bridge") ?: return false
        val id = b.str("bridgeId") ?: return false
        bridgeId = id; bridgeToken = b.str("bridgeToken")
        if (sm("POST", "/v2/partySessions/$sid/bridges", JSONObject().put("bridges", JSONArray().put(
                JSONObject().put("bridgeId", id).put("bridgeToken", bridgeToken)))) != null) {
            createdBridge = true
            return true
        }
        bridgeCall("DELETE", "/bridges/$id", null)
        bridgeId = null; bridgeToken = null
        return readSession(sid)
    }

    /** "v2PartySessions" in every answer seen from PSN; the older name in case an endpoint still uses it. */
    private fun sessionsIn(o: JSONObject?): List<JSONObject> =
        (o?.optJSONArray("v2PartySessions") ?: o?.optJSONArray("partySessions")).objects()

    /** The views the PS App's session library asks for (v1..v3), the fullest first. */
    private val views = listOf("v3", "v2", "v1")
    @Volatile private var view = 0

    /** Sessions by id (ids in a header, as the PS App sends them). null = PSN didn't answer. */
    private fun readSessions(ids: List<String>): List<JSONObject>? {
        if (ids.isEmpty()) return emptyList()
        val out = mutableListOf<JSONObject>()
        for (part in ids.distinct().chunked(10)) {
            val o = sm("GET", "/v2/partySessions?view=${views[view]}", null, mapOf(SESSION_IDS to part.joinToString(",")))
                // none of them exists any more: an answer, not a failure
                ?: if (lastCode == 404) continue else return null
            out += sessionsIn(o)
        }
        return out
    }

    /** Our party's members and bridge. True = it has a bridge (its id and token are set). */
    private suspend fun readSession(sid: String): Boolean {
        for (i in views.indices) {
            val v = (view + i) % views.size
            val o = sm("GET", "/v2/partySessions?view=${views[v]}", null, mapOf(SESSION_IDS to sid)) ?: continue
            val s = sessionsIn(o).firstOrNull { it.str("sessionId") == sid } ?: continue
            showMembers(s)
            val b = s.optJSONArray("bridges").objects().firstOrNull() ?: continue
            val id = b.str("bridgeId") ?: continue
            val tok = b.str("bridgeToken") ?: continue
            view = v
            bridgeId = id; bridgeToken = tok
            // the members were shown before the bridge was known: their peers on it now
            updatePeers(s)
            return true
        }
        return false
    }

    /**
     * Debug "Party: log current parties": every party this account is in or can see (ours, the PS App's, friends',
     * group chats'), read in full and written to the log: the party's settings and each member's whole record, without
     * ids (who's who only as "this app" / "PS App" / the console). For comparing a party the PS App made, which a
     * console stays in, with ours.
     */
    internal fun logCurrentParties(context: Context, done: (String) -> Unit) {
        appCtx = context.applicationContext
        scope.launch {
            val ids = runCatching { (openParties().mapNotNull { it.str("sessionId") } + groupParties().map { it.sessionId } + listOfNotNull(sessionId)).distinct() }
                .getOrDefault(listOfNotNull(sessionId))
            val sessions = readSessions(ids).orEmpty()
            val duid = deviceId(context.applicationContext)
            Log.i(TAG, "party dump: ${sessions.size} of ${ids.size} session(s), view ${views[view]}")
            sessions.forEachIndexed { i, s ->
                val keep = setOf("sessionType", "maxMembers", "joinableUserType", "visibilityType", "partyRequestToJoinable", "bottiEnabled")
                val vals = keep.filter { s.has(it) }.joinToString(" ") { "$it=${s.opt(it)}" }
                val arrays = listOf("partyJoinableFrom", "partyTransferableTo").filter { s.has(it) }.joinToString(" ") { k ->
                    "$k=" + (s.optJSONArray(k)?.let { a -> (0 until a.length()).joinToString("|", "[", "]") { a.optString(it) } } ?: s.opt(k).toString())
                }
                val name = s.opt("sessionName")?.let { n -> if (n is JSONObject) "sessionName{${n.keys().asSequence().joinToString(",")}}" else "sessionName#${n.toString().length}" } ?: "no sessionName"
                Log.i(TAG, "party #$i ${if (s.str("sessionId") == sessionId) "(ours)" else ""}: $vals $arrays $name bridges=${s.optJSONArray("bridges")?.length() ?: 0} " +
                    "owner=${s.optJSONObject("owner")?.str("platform")} customData=${(1..4).filter { s.has("customData$it") }}")
                Log.i(TAG, "party #$i shape: ${shape(s)}")
                s.members().forEach { m ->
                    val who = when {
                        duid != null && m.str("deviceUniqueId").equals(duid, ignoreCase = true) -> "this app"
                        m.str("accountId") == Accounts.mainId && m.str("platform") == "MOBILE_APP" -> "PS App (your account)"
                        else -> m.str("platform") ?: "?"
                    }
                    val flags = listOf("joinOrder", "voiceChatActivated", "isOnShareScreen", "customFlag1").filter { m.has(it) }.joinToString(" ") { "$it=${m.opt(it)}" }
                    Log.i(TAG, "party #$i member [$who] ${m.str("platform")}: $flags ${fullRecordOf(m)}")
                    Log.i(TAG, "party #$i member [$who] keys: ${shape(m)}")
                    // what customData1..3 and customData4's fields are made of: each part's format (no values) and
                    // which known value it equals, to build ours the same way
                    for (slot in 1..4) partsOf(m, slot)?.forEachIndexed { k, v ->
                        if (v.isNotEmpty()) Log.i(TAG, "party #$i member [$who] $slot.$k: ${maskOf(v)} = ${relationOf(v, s, m)}")
                    }
                }
            }
            withContext(Dispatchers.Main) { done("${sessions.size} part${if (sessions.size == 1) "y" else "ies"} written to the log (PartyVoice)") }
        }
    }

    /** A member's customData[slot] decoded into its parts: an array's fields, text's lines; null when it has none. */
    private fun partsOf(m: JSONObject, slot: Int): List<String>? {
        val raw = m.str("customData$slot") ?: return null
        val text = runCatching { String(android.util.Base64.decode(raw, android.util.Base64.DEFAULT)) }.getOrNull() ?: return listOf(raw)
        return when {
            text.trimStart().startsWith("[") -> runCatching { JSONArray(text) }.getOrNull()?.let { a -> List(a.length()) { a.optString(it) } }
            text.trimStart().startsWith("{") -> null
            else -> text.split('\n')
        }
    }

    /** A value's format without the value: digits 9, hex-only letters x, other letters a / A, the rest as they are,
     *  long runs shortened ("x8-x4-x4-x4-x12" for a UUID). */
    private fun maskOf(v: String): String {
        val kinds = v.map { c -> when { c.isDigit() -> '9'; c in 'a'..'f' || c in 'A'..'F' -> 'x'; c.isLowerCase() -> 'a'; c.isUpperCase() -> 'A'; else -> c } }
        val sb = StringBuilder(); var i = 0
        while (i < kinds.size) { var j = i; while (j < kinds.size && kinds[j] == kinds[i]) j++; sb.append(kinds[i]); if (j - i > 1) sb.append(j - i); i = j }
        return "#${v.length} $sb"
    }

    /** Which known value [v] is (names only, never the value): the party's ids, this member's ids, another member's
     *  same part, a time near now, base64 of something known. */
    private fun relationOf(v: String, s: JSONObject, m: JSONObject): String {
        val known = linkedMapOf(
            "sessionId" to s.str("sessionId"), "this member's accountId" to m.str("accountId"), "this member's onlineId" to m.str("onlineId"),
            "this member's deviceUniqueId" to m.str("deviceUniqueId"), "owner's accountId" to s.optJSONObject("owner")?.str("accountId"),
            "owner's deviceUniqueId" to s.optJSONObject("owner")?.str("deviceUniqueId"),
            "bridgeId" to s.optJSONArray("bridges").objects().firstOrNull()?.str("bridgeId"),
            "this member's joinTimestamp" to m.str("joinTimestamp"), "party createdTimestamp" to s.str("createdTimestamp"))
        val hits = known.filter { (_, k) -> !k.isNullOrEmpty() && (k.equals(v, ignoreCase = true) || v.contains(k, ignoreCase = true)) }
            .map { (n, k) -> if (k.equals(v, ignoreCase = true)) n else "contains $n" }.toMutableList()
        // the same part in another member's record
        s.members().filter { it !== m }.forEachIndexed { oi, o ->
            for (slot in 1..4) partsOf(o, slot)?.forEachIndexed { k, ov -> if (ov == v) hits += "other member ${o.str("platform")}'s $slot.$k" }
            if (o.str("accountId") == v) hits += "other member ${o.str("platform")}'s accountId"
            if (o.str("deviceUniqueId").equals(v, ignoreCase = true)) hits += "other member ${o.str("platform")}'s deviceUniqueId"
        }
        v.toLongOrNull()?.let { n ->
            val now = System.currentTimeMillis()
            listOf(1L to "s", 1000L to "ms", 1_000_000L to "us", 1_000_000_000L to "ns").forEach { (div, u) ->
                val t = if (u == "s") n * 1000 else n / (div / 1000).coerceAtLeast(1)
                if (kotlin.math.abs(t - now) < 30L * 24 * 3600 * 1000) hits += "a time in $u, ${(now - t) / 1000} s ago"
            }
        }
        runCatching { String(android.util.Base64.decode(v, android.util.Base64.DEFAULT)) }.getOrNull()
            ?.takeIf { v.length >= 8 && it.isNotEmpty() && it.all { c -> c.code in 32..126 } }?.let { d -> hits += "base64 of ${maskOf(d)}" }
        return hits.ifEmpty { listOf("nothing known") }.joinToString("; ")
    }

    /** Every customData slot a member has, decoded: arrays field by field (versions and flags as they are, anything
     *  longer as its length and kind), objects by their keys, text by its lines' lengths. */
    private fun fullRecordOf(m: JSONObject): String = (1..4).filter { m.has("customData$it") }.joinToString(" ") { slot ->
        val raw = m.str("customData$slot").orEmpty()
        val text = runCatching { String(android.util.Base64.decode(raw, android.util.Base64.DEFAULT)) }.getOrNull()
        fun part(v: String) = when {
            v.isEmpty() -> "''"
            v.length <= 8 && v.all { it.isDigit() || it == '.' } -> v
            v.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' } -> "#${v.length}hex"
            '\n' in v -> v.split('\n').joinToString("/", "#") { "${it.length}" }
            else -> "#${v.length}"
        }
        val body = when {
            text == null -> "not base64 #${raw.length}"
            text.trimStart().startsWith("[") -> runCatching { JSONArray(text) }.getOrNull()
                ?.let { a -> (0 until a.length()).joinToString(",", "[", "]") { i -> part(a.optString(i)) } } ?: "bad array #${text.length}"
            text.trimStart().startsWith("{") -> runCatching { JSONObject(text) }.getOrNull()?.let { "{${shape(it)}}" } ?: "bad object #${text.length}"
            else -> "text " + part(text)
        }
        "$slot=$body"
    }

    private suspend fun showMembers(session: JSONObject) {
        val arr = session.members().ifEmpty { return }
        val duid = appCtx?.let { deviceId(it) }
        // what a console publishes about itself: the record it expects from us
        arr.forEach { m -> Log.i(TAG, "member ${m.str("platform")}: voice ${m.opt("voiceChatActivated")} ${shape(m)} ${recordOf(m)}") }
        updatePeers(session)
        val list = arr.map { m ->
            val id = m.str("accountId").orEmpty()
            Member(id, m.str("onlineId") ?: nameOf(id), me = duid != null && m.str("deviceUniqueId").equals(duid, ignoreCase = true) || id == Accounts.mainId,
                micOn = m.opt("voiceChatActivated") != false)
        }
        val no = partyNo
        withContext(Dispatchers.Main) { if (no == partyNo && sessionId != null) members = list }
    }

    // ---------------------------------------------------------------- voice (WebRTC to the bridge)

    private val mediaTypes get() = JSONObject()
        .put("audio", JSONObject().put("isRequired", true).put("opus", JSONArray().put(JSONObject()
            // the PS App's own: kbps (64000 was taken as 64000 kbps), 40 ms frames
            .put("codec", "CELT").put("bitrate", 40).put("channels", 1).put("ptime", 40)
            .put("samplingRates", JSONArray().put(48000)))))
        .put("application", JSONObject().put("isRequired", true))

    /** Joins the bridge as a peer: its offer in, our answer out, then waits for the media to connect. null = failed. */
    private suspend fun connectVoice(): Unit? {
        val no = flowNo
        show(Status.Connecting)
        repeat(3) { attempt ->
            if (attempt > 0) {
                closeVoice()
                // not two of us on the bridge
                val bid = bridgeId; val pid = peerId
                if (bid != null && pid != null) bridgeCall("DELETE", "/bridges/$bid/peers/$pid", null)
                peerId = null
                delay(700L * attempt)
            }
            if (no != partyNo) return null
            val ok = tryConnect() != null
            if (no != partyNo) return null
            if (ok) { show(Status.Connected); return Unit }
            Log.w(TAG, "voice: attempt ${attempt + 1} failed")
        }
        return null
    }

    private suspend fun tryConnect(): Unit? {
        val bid = bridgeId ?: return null
        val peer = bridgeCall("POST", "/bridges/$bid/peers?allow_duid_duplication=true", JSONObject().put("mediaTypes", mediaTypes))
            ?.optJSONObject("peer") ?: return null.also { Log.w(TAG, "voice: adding us to the bridge failed") }
        val pid = peer.str("peerId") ?: return null.also { Log.w(TAG, "voice: no peerId") }
        peerId = pid
        publishBridgePeer(bid, pid)
        // the bridge's offer: in the peer answer on some bridges, else asked for (PS App PostBridgePeerOfferUnifiedPlanApi:
        // POST /bridges/{id}/peers/{peer}/offer). The peer came back without one ({peerId, bridgeHostingType} only),
        // and leaving at that point is why the party vanished a second after it started
        var offer = peer.optJSONObject("offer")
        var tries = 0
        while (offer == null && tries < 3) {
            if (tries > 0) delay(400L * tries)
            tries++
            offer = bridgeCall("POST", "/bridges/$bid/peers/$pid/offer", JSONObject().put("mediaTypes", mediaTypes))?.optJSONObject("offer")
        }
        if (offer == null) { Log.w(TAG, "voice: the bridge gave no offer (asked $tries times)"); return null }
        val up = CompletableDeferred<Boolean>()
        negotiation.withLock {
            createPeerConnection(up) ?: return null.also { Log.w(TAG, "voice: WebRTC setup failed") }
            answer(offer) ?: return null.also { Log.w(TAG, "voice: answering the bridge failed") }
        }
        // "connected" only once it is: it was shown as on before any media had got through
        if (withTimeoutOrNull(12_000) { up.await() } != true) { Log.w(TAG, "voice: no media connection"); return null }
        return Unit
    }

    /** Sets the bridge's [offer], sends our mic on our own m-line, answers once the candidates are in the answer. */
    private suspend fun answer(offer: JSONObject): Unit? {
        val conn = pc ?: return null
        val sdp = offer.str("sdp")?.let { fixBridgeSdp(it) } ?: return null
        // which m-line carries whose voice: ours is where upstream is us
        val myMid = offer.optJSONArray("mids").objects().firstOrNull { it.str("peerId") == peerId }?.str("mid")
        if (!setDescription(conn, SessionDescription(SessionDescription.Type.OFFER, sdp), remote = true)) return null
        // our m-line (the first audio one if the offer doesn't say): our mic goes out on it
        val audio = conn.transceivers.filter { it.mediaType == org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO }
        (audio.firstOrNull { myMid != null && it.mid == myMid } ?: audio.firstOrNull())?.let { t ->
            if (t.sender.track()?.id() != micTrack?.id()) t.sender.setTrack(micTrack, false)
            if (t.direction != RtpTransceiver.RtpTransceiverDirection.SEND_ONLY) t.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
        }
        // the bridge's API channel, opened by us as the PS App does (BridgeConnectionInternal::WrappedPeerConnection::
        // CreateBridgeDataChannel: label "bridge", ordered, reliable). The bridge never opens one itself: without it there
        // were no bridge events and nowhere to say whose voice to forward
        if (dataChannel == null) runCatching {
            conn.createDataChannel("bridge", DataChannel.Init().apply { ordered = true })?.let { attachBridgeChannel(it, partyNo) }
        }.onFailure { Log.w(TAG, "bridge channel: ${it.javaClass.simpleName}") }
        val gathered = CompletableDeferred<Unit>().also { gathering = it }
        val local = createAnswer(conn) ?: return null
        if (!setDescription(conn, local, remote = false)) return null
        // no trickle API: the candidates go in the answer. A later answer on the same connection has nothing new to gather
        if (conn.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) withTimeoutOrNull(3000) { gathered.await() }
        val full = conn.localDescription?.description ?: local.description
        bridgeCall("POST", "/bridges/$bridgeId/peers/$peerId/answer", JSONObject().put("answer", JSONObject().put("sdp", full))) ?: return null
        Log.i(TAG, "answered the bridge (${if (myMid == null) "our m-line not named" else "our m-line named"}, ${conn.transceivers.size} m-lines;" +
            " bridge ${candidateKinds(sdp)}, ours ${candidateKinds(full)})")
        return Unit
    }

    /** The bridge writes its c= line with address and family swapped ("c=IN 172.30.10.66 IP4"); WebRTC can't parse
     *  that. Put back in order (CrossParty RtcBridgeClient.FixSdp). */
    private fun fixBridgeSdp(sdp: String): String = sdp.split("\r\n", "\n").joinToString("\r\n") { line ->
        val p = line.split(' ')
        if (line.startsWith("c=IN ") && p.size == 3 && (p[2] == "IP4" || p[2] == "IP6")) "c=IN ${p[2]} ${p[1]}" else line
    }

    /** The kinds of ICE candidates in an SDP ("udp host x2, udp srflx"): which paths there are, no addresses. A voice
     *  connection stuck in CHECKING shows whether one side had nothing the other could reach. */
    private fun candidateKinds(sdp: String): String =
        Regex("""a=candidate:\S+ \d+ (\S+) \d+ \S+ \d+ typ (\S+)""").findAll(sdp)
            .map { "${it.groupValues[1].lowercase()} ${it.groupValues[2]}" }
            .groupingBy { it }.eachCount().entries.joinToString(", ") { (k, n) -> if (n > 1) "$k x$n" else k }
            .ifEmpty { "none" }

    /** The bridge changed the media (someone joined or left): its new offer, our new answer. One at a time. */
    private suspend fun renegotiate() {
        val no = partyNo
        if (status != Status.Connected) return
        negotiation.withLock {
            if (no != partyNo) return
            val bid = bridgeId ?: return; val pid = peerId ?: return
            val offer = bridgeCall("POST", "/bridges/$bid/peers/$pid/offer", JSONObject().put("mediaTypes", mediaTypes))?.optJSONObject("offer") ?: return
            answer(offer) ?: Log.w(TAG, "voice: renegotiating failed")
        }
    }

    /** The voice connection dropped: a new one to the same bridge, a few tries, and only then out of the party. */
    private fun scheduleReconnect(why: String, waitForBridge: Boolean = false) {
        val no = partyNo
        if (!inParty || reconnect?.isActive == true) return
        reconnect = scope.launch {
            Log.w(TAG, "voice: reconnecting ($why)")
            flow.withLock {
                if (no != partyNo) return@withLock
                flowNo = no
                withContext(Dispatchers.Main) { show(Status.Connecting) }
                closeVoice()
                val bid = bridgeId; val pid = peerId
                if (bid != null && pid != null) bridgeCall("DELETE", "/bridges/$bid/peers/$pid", null)
                peerId = null
                sessionId?.let { sid ->
                    // the member that asked for the bridge may put its own in the party just after asking: theirs first
                    var have = readSession(sid)
                    if (waitForBridge) repeat(5) { if (!have && no == partyNo) { delay(500); have = readSession(sid) } }
                    if (!have) openBridge(sid)
                }
                if (connectVoice() == null && no == partyNo) {
                    partyNo++
                    tearDown(tellPsn = true)
                    val now = partyNo
                    withContext(Dispatchers.Main) {
                        if (now != partyNo) return@withContext
                        status = Status.Failed; members = emptyList(); error = "Party voice lost its connection"
                        Notices.info("Party voice lost its connection", "You left the party", com.metallic.chiaki.cloudpadui.ui.Ic.friends, key = "party-ended")
                    }
                }
            }
        }
    }

    private fun createPeerConnection(up: CompletableDeferred<Boolean>): Unit? {
        closePeer()
        val f = ensureMedia() ?: return null
        connected = up
        pc = f.createPeerConnection(rtcConfig(), Observer(partyNo)) ?: return null
        return Unit
    }

    private fun rtcConfig() = PeerConnection.RTCConfiguration(listOf(PeerConnection.IceServer.builder(STUN).createIceServer())).apply {
        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
    }

    /** The audio side, one for every connection of the party (the bridge's or each member's): the audio module, the
     *  factory and our mic's track. Made once, gone with [closePeer]. */
    private fun ensureMedia(): PeerConnectionFactory? {
        factory?.let { return it }
        val ctx = appCtx ?: return null
        // the microphone picked in the side menu (Audio input), as the Remote Play mic does: a Bluetooth headset mic needs
        // the headset in call mode (Android's communication device)
        val picked = AudioDevices.preferredInput()
        val canRecord = MicPermission.granted(ctx)
        if (canRecord && picked != null && AudioDevices.isBluetoothVoice(picked.type) && Build.VERSION.SDK_INT >= 31) {
            val am = ctx.getSystemService(AudioManager::class.java)
            val comm = AudioDevices.communicationDeviceFor(picked)
            if (comm != null && runCatching { am.setCommunicationDevice(comm) }.getOrDefault(false)) commDeviceSet = true
        }
        // voices play as media, mixed with the game wherever it plays: as a call (WebRTC's default) Android sent them to the
        // tablet's earpiece path, not to the headphones the game was on. Only a headset in call mode plays them as a call
        val usage = if (commDeviceSet) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(ctx).createInitializationOptions())
        // WebRTC's own warnings (a dropped packet's payload type or stream id) in logcat
        runCatching { org.webrtc.Logging.enableLogToDebugOutput(org.webrtc.Logging.Severity.LS_WARNING) }
        val module = JavaAudioDeviceModule.builder(ctx)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            // a wired DualSense's microphone, in place of what Android recorded (its own is no Android device in a stream)
            .setAudioBufferCallback { buffer, _, channels, rate, bytes, time -> wiredMic(buffer, channels, rate, bytes); time }
            // your own level, for the talking bars beside the mic switch
            .setSamplesReadyCallback { s -> micLevel = pcmLevel(s.data) }
            .createAudioDeviceModule()
        adm = module
        if (canRecord && picked != null) module.setPreferredInputDevice(picked)
        val f = PeerConnectionFactory.builder().setAudioDeviceModule(module).createPeerConnectionFactory().also { factory = it }
        // without the permission you still hear everyone; the mic's own line stays silent
        val source = f.createAudioSource(MediaConstraints()).also { micSource = it }
        micTrack = f.createAudioTrack("bridge_audio_send_track", source).also { it.setEnabled(canRecord && !muted) }
        pollLevels(f)
        return f
    }

    private var wiredPcm = ShortArray(0)

    private fun wiredMic(buffer: ByteBuffer, channels: Int, rate: Int, bytes: Int) {
        if (!com.metallic.chiaki.dualsense.DualSenseUsb.micInUse() || channels <= 0 || bytes <= 0 || rate <= 0 || 48000 % rate != 0) return
        val step = 48000 / rate
        val frames = bytes / 2 / channels
        if (wiredPcm.size != frames * step) wiredPcm = ShortArray(frames * step)
        val got = com.metallic.chiaki.dualsense.DualSenseUsb.readMic(com.metallic.chiaki.dualsense.DualSenseUsb.MIC_PARTY, wiredPcm, 8)
        if (got < 0) return
        val out = buffer.duplicate().order(ByteOrder.nativeOrder())
        for (f in 0 until frames) {
            var sum = 0
            if (got > 0) for (k in 0 until step) sum += wiredPcm[f * step + k]
            for (c in 0 until channels) out.putShort((f * channels + c) * 2, (sum / step).toShort())
        }
    }

    /** 16-bit PCM's loudness as 0..1 (RMS, scaled so speech sits around 0.3..0.8). */
    private fun pcmLevel(data: ByteArray): Float {
        var sum = 0.0; var n = 0; var i = 0
        while (i + 1 < data.size) { val v = ((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)).toShort().toDouble(); sum += v * v; n++; i += 2 }
        if (n == 0) return 0f
        return (kotlin.math.sqrt(sum / n) / 32768.0 * 6.0).toFloat().coerceIn(0f, 1f)
    }

    /** Everyone's loudness, ~6 times a second while the voice is up: the members' from their connection's incoming
     *  audio, yours from the mic (0 while muted). */
    private fun pollLevels(f: PeerConnectionFactory) = scope.launch {
        while (factory === f) {
            val next = HashMap<String, Float>()
            for (d in direct.values.toList()) {
                if (d.closed) continue
                val got = kotlinx.coroutines.CompletableDeferred<Float>()
                runCatching {
                    d.pc.getStats { r ->
                        val lvl = r.statsMap.values.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "audio" }
                            ?.members?.get("audioLevel")?.toString()?.toFloatOrNull() ?: 0f
                        got.complete(lvl)
                    }
                }.onFailure { got.complete(0f) }
                next[d.accountId] = withTimeoutOrNull(300) { got.await() } ?: 0f
            }
            Accounts.mainId.takeIf { it.isNotBlank() }?.let { next[it] = if (muted) 0f else micLevel }
            withContext(Dispatchers.Main) { if (factory === f) levels = next }
            kotlinx.coroutines.delay(160)
        }
        withContext(Dispatchers.Main) { levels = emptyMap() }
    }

    /** Never from a WebRTC callback (it waits for the thread those run on). */
    private suspend fun closeVoice() = negotiation.withLock { closePeer() }

    private fun closePeer() {
        VoiceOnPad.detachAll()   // before the tracks are disposed with their connections
        direct.values.forEach { closeDirect(it) }; direct.clear()
        dataChannel?.let { d -> runCatching { d.unregisterObserver() }; runCatching { d.close() }; runCatching { d.dispose() } }; dataChannel = null
        memberChannels.values.forEach { d -> runCatching { d.unregisterObserver() }; runCatching { d.close() }; runCatching { d.dispose() } }
        memberChannels.clear()
        pc?.let { p -> runCatching { p.close() }; runCatching { p.dispose() } }; pc = null
        micTrack?.let { t -> runCatching { t.dispose() } }; micTrack = null
        micSource?.let { s -> runCatching { s.dispose() } }; micSource = null
        factory?.let { f -> runCatching { f.dispose() } }; factory = null
        adm?.let { a -> runCatching { a.release() } }; adm = null
        if (commDeviceSet && Build.VERSION.SDK_INT >= 31)
            runCatching { appCtx?.getSystemService(AudioManager::class.java)?.clearCommunicationDevice() }
        commDeviceSet = false
    }

    /** Out of the party: voice closed, and PSN told unless the party is gone anyway. Holds [flow]. */
    private suspend fun tearDown(tellPsn: Boolean, bearer: String? = null) {
        val sid = sessionId; val bid = bridgeId; val pid = peerId; val tok = bridgeToken; val mine = createdBridge
        closeVoice()
        sessionId = null; bridgeId = null; peerId = null; bridgeToken = null; createdBridge = false
        subscribed = emptySet()
        directOn = false; onBridge = false; directReady?.complete(Unit); directReady = null
        if (!tellPsn) return
        val auth = bearer ?: bearer()
        val alone = sid != null && auth != null && mine &&
            (sm("GET", "/v2/partySessions?view=${views[view]}", null, mapOf(SESSION_IDS to sid), auth)?.let { sessionsIn(it).firstOrNull()?.members()?.size } ?: 2) <= 1
        if (bid != null && pid != null) bridgeCall("DELETE", "/bridges/$bid/peers/$pid", null, bridgeTok = tok, bearer = auth)
        // ours and nobody else left: the bridge goes too
        if (alone && bid != null) bridgeCall("DELETE", "/bridges/$bid", null, bridgeTok = tok, bearer = auth)
        if (sid != null) sm("DELETE", "/v2/partySessions/$sid/members/me", null, bearer = auth)
    }

    /** For one party ([no]): callbacks of a connection that was replaced or left are ignored. */
    private class Observer(private val no: Int) : PeerConnection.Observer {
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
            Log.i(TAG, "ice $s")
            if (no != partyNo) return
            when (s) {
                PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> connected?.complete(true)
                PeerConnection.IceConnectionState.FAILED -> {
                    // still setting up: the attempt fails and is tried again; later: reconnect
                    if (connected?.complete(false) != true) scheduleReconnect("ICE failed")
                }
                else -> {}
            }
        }
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {
            if (s == PeerConnection.IceGatheringState.COMPLETE) gathering?.complete(Unit)
        }
        override fun onIceCandidate(c: IceCandidate?) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onDataChannel(dc: DataChannel?) {
            dc ?: return
            val label = runCatching { dc.label() }.getOrNull()
            Log.i(TAG, "data channel from the bridge: ${if (label == "bridge") "bridge" else "another (${label?.length ?: 0} chars)"}")
            // the bridge API's own: kept (unless ours already is); "<n>_<peer>": a member's control channel
            if (label == "bridge") { if (dataChannel == null) attachBridgeChannel(dc, no) }
            else if (label != null && Regex(""".+_\d+""").matches(label)) attachMemberChannel(dc, no)
        }
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {
            Log.i(TAG, "voice track in")
            VoiceOnPad.attach(r?.track() as? org.webrtc.AudioTrack)
        }
    }

    /** Members' control channels by label ("0_<their bridge peer>", ours or theirs). */
    private val memberChannels = java.util.concurrent.ConcurrentHashMap<String, DataChannel>()

    /**
     * Our control channel to a member, as the PS App opens it (BridgeSignalingService::Connection::
     * createControlDataChannel: channel 0, reliable, ordered; label bridge::messaging_api::DataChannelLabel::Format =
     * "0" + "_" + their bridge peer id). The bridge carries it to them.
     */
    private fun openMemberChannel(peer: String) {
        val conn = pc ?: return
        // "<their bridge peer>_<channel>" (PartyBridge parsePeerChannel; "0_<peer>" was the wrong way round), and like
        // the native one: ordered, no retransmits
        val label = "${peer}_0"
        if (memberChannels.containsKey(label)) return
        runCatching { conn.createDataChannel(label, DataChannel.Init().apply { ordered = true; maxRetransmits = 0 }) }
            .onFailure { Log.w(TAG, "member channel: ${it.javaClass.simpleName}") }
            .getOrNull()?.let { attachMemberChannel(it, partyNo) }
    }

    /**
     * A member's control channel (ControlDataChannel): plain-text "hello" heartbeats, one side every 3 s and the other
     * answering each, 10 s without one is a timeout (HeartbeatParameters 0x49fa70); everything else is a SignalingProtocol
     * JSON message ("user_table_updated", "sdp_updated"). We send "hello" every 3 s and answer none: whichever role each
     * side has (strcasecmp of the peer ids), the other then hears from us inside its timeout, with no ping-pong. Other
     * messages are logged by type and field names, to match the user table next.
     */
    private fun attachMemberChannel(dc: DataChannel, no: Int) {
        val label = runCatching { dc.label() }.getOrNull() ?: return
        memberChannels[label] = dc
        val toUs = label.substringBefore('_') == peerId
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(l: Long) {}
            override fun onStateChange() {
                val st = runCatching { dc.state() }.getOrNull()
                Log.i(TAG, "member channel ${if (toUs) "us" else "them"}_${label.substringAfterLast('_')} $st")
                if (st == DataChannel.State.OPEN) scope.launch {
                    // hello first (the side with the lower id answers only an exact "hello"), binary as the native
                    // one sends it; then who we are and what we send (BridgeSignalingService::
                    // SendUserTableUpdatedMessage): without it a member has our audio but no user it belongs to
                    sendBinary(dc, "hello")
                    if (no == partyNo) userTableMessage()?.let { msg -> Log.i(TAG, "user table sent: ${sendBinary(dc, msg)}") }
                    while (no == partyNo && runCatching { dc.state() }.getOrNull() == DataChannel.State.OPEN) {
                        delay(3_000)
                        sendBinary(dc, "hello")
                    }
                }
                if (st == DataChannel.State.CLOSED) memberChannels.remove(label, dc)
            }
            override fun onMessage(buffer: DataChannel.Buffer?) {
                val b = buffer?.data ?: return
                val bytes = ByteArray(b.remaining()).also { b.get(it) }
                val text = String(bytes, Charsets.UTF_8)
                if (text == "hello") return
                val o = runCatching { JSONObject(text) }.getOrNull()
                Log.i(TAG, "member message: ${o?.optString("type")?.ifBlank { null } ?: "(${bytes.size} bytes, not JSON)"} ${o?.let { shape(it) }.orEmpty()}")
                if (o?.optString("type") == "user_table_updated") Log.i(TAG, "user table: ${describeUserTable(o, label.substringBefore('_'))}")
            }
        })
    }

    /** user_table_updated's global_seq_num: counts up per message, as SignalingService numbers its own. */
    private val userTableSeq = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Our user_table_updated (libMirandaParty 25.10: BridgeSignalingService::SendUserTableUpdatedMessage 0x700a6c,
     * UserTableUpdatedMessage::FormatMessage 0x71000c):
     *  {"global_seq_num": n, "peer": {"peer_id": selfPeerId = our member's deviceUniqueId, "bridge_peer_id": our bridge
     *   peer, "miranda_signaling_version": 2, "users": [{"account_id", "platform"}] (local users; 100001 = mobile app),
     *   "medias": [one per local user sending audio: {"user": {...}, "media_records": [{"mid": "", "media_identifier":
     *   "voice_chat"}] (0x705abc builds exactly that), "msids": the records' mids}]}, "type": "user_table_updated"}.
     * Null until we have a bridge peer.
     */
    private fun userTableMessage(): String? {
        val bpid = peerId ?: return null
        val me = Accounts.mainId.ifBlank { return null }
        val duid = appCtx?.let { deviceId(it) } ?: return null
        // the id as the party lists it for us (same device id, the server's spelling)
        val pid = lastSession?.members()?.firstOrNull { it.str("deviceUniqueId").equals(duid, ignoreCase = true) }
            ?.str("deviceUniqueId") ?: duid
        val user = JSONObject().put("account_id", me).put("platform", 100001)
        val media = JSONObject().put("user", JSONObject(user.toString()))
            .put("media_records", JSONArray().put(JSONObject().put("mid", "").put("media_identifier", "voice_chat")))
            .put("msids", JSONArray().put(""))
        val peer = JSONObject().put("peer_id", pid).put("bridge_peer_id", bpid).put("miranda_signaling_version", 2)
            .put("users", JSONArray().put(user)).put("medias", JSONArray().put(media))
        return JSONObject().put("global_seq_num", userTableSeq.incrementAndGet()).put("peer", peer)
            .put("type", "user_table_updated").toString()
    }

    /** The last party read (its members' deviceUniqueIds and records), for matching what members send us. */
    @Volatile private var lastSession: JSONObject? = null

    /**
     * A member's user_table_updated, described without its ids: what its peer_id is (a member's deviceUniqueId? their
     * bridge peer?), id lengths, signaling version, the users' platform numbers (0 none, 1 PS3, 2 Vita, 3 PS4,
     * 5 PS5, 100001 mobile: libMirandaParty 0x667130), and the media records. This is what ours has to look like.
     */
    private fun describeUserTable(o: JSONObject, channelPeer: String): String {
        val p = o.optJSONObject("peer") ?: return "no peer object"
        val pid = p.optString("peer_id"); val bpid = p.optString("bridge_peer_id")
        val members = lastSession?.members().orEmpty()
        val duidOf = members.firstOrNull { it.str("deviceUniqueId").equals(pid, ignoreCase = true) }
        val bridgeOf = members.firstOrNull { bridgePeerOf(it)?.second == pid }
        val users = p.optJSONArray("users").objects().joinToString(",") { it.opt("platform").toString() }
        val medias = p.optJSONArray("medias").objects()
        return "seq=${o.opt("global_seq_num")} version=${p.opt("miranda_signaling_version")} " +
            "peer_id #${pid.length} = ${when { duidOf != null -> "a member's deviceUniqueId (${duidOf.str("platform")})"; bridgeOf != null -> "a member's bridge peer"; pid == bpid -> "its bridge_peer_id"; else -> "neither" }}, " +
            "bridge_peer_id #${bpid.length} ${if (bpid == channelPeer) "= this channel's peer" else if (bpid == peerId) "= ours" else "other"}, " +
            "users platforms [$users], medias ${medias.size}: " +
            medias.joinToString(";") { m -> "records ${m.optJSONArray("media_records").objects().joinToString(",") { r -> "mid #${r.optString("mid").length} id #${r.optString("media_identifier").length}" }} msids ${m.optJSONArray("msids")?.length() ?: 0}" }
    }

    /** The "bridge" data channel: its events in, our requests out (for party [no] only). */
    private fun attachBridgeChannel(dc: DataChannel, no: Int) {
        dataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(l: Long) {}
            override fun onStateChange() {
                val st = runCatching { dc.state() }.getOrNull()
                Log.i(TAG, "bridge channel $st")
                // open: the peers known so far go to the bridge now (they may have been read before it opened), and each
                // gets its control channel (joining a party someone is already in, they were read before we had a
                // connection to open one on)
                if (st == DataChannel.State.OPEN && no == partyNo) scope.launch {
                    if (no != partyNo) return@launch
                    // what the PS App asks first on joining the bridge (OnJoinedToBridge; PartyBridge BridgeSession.begin):
                    // how many voices at once, and the Opus it can take
                    bridgeRequest(dc, "setFloorControlParameters", JSONObject().put("algorithm", "sieVadAudioLevelBased01")
                        .put("parameters", JSONObject().put("maxAudioStreams", 8)))
                    bridgeRequest(dc, "setReceivingCapability", JSONObject().put("receivingCapability", JSONObject()
                        .put("audio", JSONObject().put("opus", JSONArray()
                            .put(JSONObject().put("codec", "CELT").put("bitrate", 24))
                            .put(JSONObject().put("codec", "CELT").put("bitrate", 40))))))
                    sendPubSub()
                    subscribed.forEach { openMemberChannel(it) }
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer?) {
                val b = buffer?.data ?: return
                val bytes = ByteArray(b.remaining()).also { b.get(it) }
                // off WebRTC's own thread: what follows closes or renegotiates the connection, which waits for it
                scope.launch { if (no == partyNo) onBridgeEvent(String(bytes, Charsets.UTF_8)) }
            }
        })
    }

    /** The bridge's own events (category / type / id / payload): someone joined or left, a new offer. */
    private suspend fun onBridgeEvent(text: String) {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return
        val type = o.optString("type")
        // our own requests' answers (category "response", the request's type and id)
        if (o.optString("category") == "response") {
            val p = o.optJSONObject("payload")
            Log.i(TAG, "bridge response: $type id=${o.optLong("id")} ${p?.let { shape(it) }.orEmpty()}" +
                (p?.optJSONObject("error") ?: o.optJSONObject("error"))?.let { " error ${shape(it)}" }.orEmpty())
            return
        }
        Log.i(TAG, "bridge event: ${type.ifBlank { "(no type)" }}")
        when (type) {
            "offerUpdated", "peerCreated", "peerDeleted" -> renegotiate()
            // a member opened a data channel to someone (its labels): ours to them follows from their record
            "dataChannelCreated", "dataChannelDeleted" -> Unit
            // the bridge is gone, not necessarily the party: look for its new one, else the party ended
            "bridgeDeleted" -> scheduleReconnect("the bridge closed")
        }
    }

    // ---------------------------------------------------------------- voice, direct (one connection per member)
    // As the PS App talks to consoles (CrossParty docs/PROTOCOL.md, PartyP2PVoice.cs, tested on a live PS5): voice on in
    // the party (PATCH members/me), then a WebRTC connection to each member, its offer and answer carried as Miranda
    // packets in the party's customMessage (channel miranda:12) and pushed back to us as "customMessage" pushes. The
    // offerer opens a data channel "control"; the answerer sends a binary "hello" on it every 3 s and the offerer answers
    // each one: without it a console closes the connection within a second and asks for the bridge (bridge_fallback).

    private const val MIRANDA_MOBILE = 100001L

    /** Voice on in the party, then an offer to everyone in it. Waits (10 s at most) for the first one to connect. */
    private suspend fun startDirectVoice(): Unit? {
        val sid = sessionId ?: return null
        show(Status.Connecting)
        onBridge = false
        val ready = CompletableDeferred<Unit>().also { directReady = it }
        if (ensureMedia() == null) { Log.w(TAG, "direct: no audio"); return null }
        if (sm("PATCH", "/v2/partySessions/$sid/members/me", JSONObject().put("voiceChatActivated", true)) == null) {
            Log.w(TAG, "direct: voice on refused ($lastCode)"); return null
        }
        directOn = true
        val n = connectMembers()
        if (n > 0 && withTimeoutOrNull(10_000) { ready.await() } == null) Log.w(TAG, "direct: nobody connected within 10 s (of $n)")
        // in the party with voice on: who connects shows in the log, and anyone joining later is called when they do
        show(Status.Connected)
        return Unit
    }

    /** An offer to every other member that has no connection yet; members gone lose theirs. The count of others. */
    private suspend fun connectMembers(): Int {
        val s = lastSession ?: return 0
        val me = Accounts.mainId
        val others = s.members().filter { val id = it.str("accountId"); id != null && id != me }
        val ids = others.mapNotNull { it.str("accountId") }.toSet()
        directLock.withLock { direct.keys.filter { it !in ids }.forEach { id -> direct.remove(id)?.let { closeDirect(it) } } }
        others.forEach { m -> connectTo(m.str("accountId")!!, m.str("platform") ?: "PS5") }
        return others.size
    }

    private suspend fun connectTo(account: String, platform: String) {
        val no = partyNo
        val d = directLock.withLock {
            if (onBridge || !directOn || no != partyNo) return
            direct[account]?.let { if (!it.closed) return }
            newDirect(account, platform, offerer = true) ?: return
        }
        val conn = d.pc
        val offer = createOffer(conn) ?: return
        if (!setDescription(conn, offer, remote = false)) return
        // no trickle: the candidates go in the offer
        if (conn.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) withTimeoutOrNull(3000) { d.gathered.await() }
        if (d.closed || no != partyNo) return
        val sdp = conn.localDescription?.description ?: offer.description
        val ok = sendSignal(d, "offer", sdp)
        Log.i(TAG, "direct: offer to a $platform member ${if (ok) "sent" else "not sent ($lastCode)"} (${describeSdp(sdp)})")
    }

    /** A connection to [account]: our mic on it, and the "control" channel when we make the offer. */
    private fun newDirect(account: String, platform: String, offerer: Boolean): Direct? {
        val f = ensureMedia() ?: return null
        val obs = DirectObserver(partyNo)
        val conn = f.createPeerConnection(rtcConfig(), obs) ?: return null
        val d = Direct(account, platform, conn, offerer)
        obs.peer = d
        // our voice as the PS App announces it: stream "0", the first m-line (mid "0")
        micTrack?.let { t -> runCatching { conn.addTrack(t, listOf("0")) }.onFailure { Log.w(TAG, "direct: mic not added") } }
        if (offerer) runCatching { conn.createDataChannel("control", DataChannel.Init().apply { ordered = true }) }
            .getOrNull()?.let { watchControl(d, it) }
        direct.put(account, d)?.let { if (it !== d) closeDirect(it) }
        return d
    }

    private fun closeDirect(d: Direct) {
        if (d.closed) return
        d.closed = true
        d.control?.let { c -> runCatching { c.unregisterObserver() }; runCatching { c.close() }; runCatching { c.dispose() } }
        d.control = null
        runCatching { d.pc.close() }; runCatching { d.pc.dispose() }
    }

    /** The control channel: the answerer says "hello" every 3 s once it's open, the offerer answers every one. */
    private fun watchControl(d: Direct, dc: DataChannel) {
        if (runCatching { dc.label() }.getOrNull() != "control") return
        d.control = dc
        val no = partyNo
        var looping = false
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(l: Long) {}
            override fun onStateChange() {
                val st = runCatching { dc.state() }.getOrNull()
                Log.i(TAG, "direct: control channel with a ${d.platform} member $st")
                if (st == DataChannel.State.OPEN && !d.offerer && !looping) {
                    looping = true
                    scope.launch {
                        var sent = 0
                        while (no == partyNo && !d.closed && runCatching { dc.state() }.getOrNull() == DataChannel.State.OPEN) {
                            val ok = sendBinary(dc, "hello")
                            if (sent++ < 2 || !ok) Log.i(TAG, "direct: hello to a ${d.platform} member ${if (ok) "sent" else "NOT sent"} (#$sent)")
                            delay(3_000)
                        }
                    }
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer?) {
                val b = buffer?.data ?: return
                val bytes = ByteArray(b.remaining()).also { b.get(it) }
                if (String(bytes, Charsets.UTF_8) != "hello") { Log.i(TAG, "direct: control message (${bytes.size} bytes, ${if (buffer.binary) "binary" else "text"})"); return }
                if (!d.heard) { d.heard = true; Log.i(TAG, "direct: hello from a ${d.platform} member") }
                if (d.offerer) sendBinary(dc, "hello")
            }
        })
    }

    /** A member's connection's events (for party [no]); [peer] set right after it's made. */
    /** What actually flows on a direct voice connection: every 3 s for its first 30 s, the audio RTP both ways (packets,
     *  bytes, loss, the incoming level) and the codec in use. "Connected but silent" is told apart from "nothing arrives" */
    private fun logVoiceStats(d: Direct) = scope.launch {
        repeat(10) {
            kotlinx.coroutines.delay(3000)
            if (d.closed) return@launch
            d.pc.getStats { report ->
                val s = report.statsMap.values
                fun n(m: Map<String, Any>, k: String) = m[k]?.toString() ?: "-"
                val codecs = s.filter { it.type == "codec" }.associate { it.id to n(it.members, "mimeType") + "/" + n(it.members, "clockRate") }
                val inb = s.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "audio" }?.members
                val out = s.firstOrNull { it.type == "outbound-rtp" && it.members["kind"] == "audio" }?.members
                val tr = s.firstOrNull { it.type == "transport" }?.members
                Log.i(TAG, "direct stats ${d.platform}: transport in ${tr?.get("packetsReceived") ?: "-"} pkts ${tr?.get("bytesReceived") ?: "-"} bytes | in " + (inb?.let {
                    "ssrc ${n(it, "ssrc")} discarded ${n(it, "packetsDiscarded")} " +
                    "pkts ${n(it, "packetsReceived")} bytes ${n(it, "bytesReceived")} lost ${n(it, "packetsLost")} " +
                        "level ${n(it, "audioLevel")} samples ${n(it, "totalSamplesReceived")} concealed ${n(it, "concealedSamples")} " +
                        "codec ${codecs[it["codecId"]] ?: "-"}"
                } ?: "none") + " | out " + (out?.let {
                    "pkts ${n(it, "packetsSent")} bytes ${n(it, "bytesSent")} codec ${codecs[it["codecId"]] ?: "-"}"
                } ?: "none"))
            }
        }
    }

    private class DirectObserver(private val no: Int) : PeerConnection.Observer {
        @Volatile var peer: Direct? = null
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
            val d = peer ?: return
            Log.i(TAG, "direct: ice with a ${d.platform} member $s")
            if (no != partyNo || d.closed) return
            when (s) {
                PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                    directReady?.complete(Unit)
                    if (s == PeerConnection.IceConnectionState.CONNECTED) logVoiceStats(d)
                }
                // gone: dropped here (off WebRTC's thread); the member's next offer, or ours when the list changes, makes a new one
                PeerConnection.IceConnectionState.FAILED -> scope.launch {
                    directLock.withLock { if (direct[d.accountId] === d) direct.remove(d.accountId); closeDirect(d) }
                }
                else -> {}
            }
        }
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {
            if (s == PeerConnection.IceGatheringState.COMPLETE) peer?.gathered?.complete(Unit)
        }
        override fun onIceCandidate(c: IceCandidate?) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onDataChannel(dc: DataChannel?) { val d = peer ?: return; if (dc != null && no == partyNo) watchControl(d, dc) }
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {
            Log.i(TAG, "direct: voice in from a ${peer?.platform} member")
            VoiceOnPad.attach(r?.track() as? org.webrtc.AudioTrack)
        }
    }

    /** Miranda platform numbers (PS3 1, PS4 3, PS5 5, the app 100001) to the party's names and back. */
    private fun platformNo(p: String): Long = when (p.uppercase()) { "PS5", "PROSPERO" -> 5L; "PS4" -> 3L; "PS3" -> 1L; else -> MIRANDA_MOBILE }
    private fun platformName(n: Long): String = when (n) { 5L -> "PS5"; 3L -> "PS4"; 1L -> "PS3"; else -> "MOBILE_APP" }

    /**
     * An offer or answer to [d]'s member: the signalling JSON after "1/1/1\n", in a Miranda packet (category 0, type 1),
     * sent with POST customMessage on miranda:12, to that member only (without "to" PSN answers 400).
     */
    private fun sendSignal(d: Direct, type: String, sdp: String): Boolean {
        val sid = sessionId ?: return false
        val me = Accounts.mainId.ifBlank { return false }
        val mine = runCatching { java.lang.Long.parseUnsignedLong(me) }.getOrNull() ?: return false
        fun self() = JSONObject().put("account_id", me).put("platform", MIRANDA_MOBILE)
        val msg = JSONObject()
            .put("from", self())
            .put("global_seq_num", signalSeq.incrementAndGet())
            .put("medias", JSONArray().put(JSONObject()
                .put("media_records", JSONArray().put(JSONObject().put("media_identifier", "voice_chat").put("mid", "0")))
                .put("msids", JSONArray().put("0"))
                .put("user", self())))
            // Opus stays at 48000 both ways. Said back as 16000 (as the console offered it), each side stamped its packets
            // with its own clock (16 kHz there, 48 kHz here) and read the other's as the wrong length: theirs played
            // glitchy here, ours was dropped there. Named 48000 in our SDP, the console sends and reads 48 kHz timing.
            .put("sdp", sdp)
            .put("sdp_sequence_number", "1")
            .put("to", JSONObject().put("account_id", d.accountId).put("platform", platformNo(d.platform)))
            .put("type", type)
            .put("users", JSONArray().put(self()))
        // Android's JSON writes "/" as "\/" (valid, but not what the PS App sends)
        val payload = ("1/1/1\n" + msg.toString().replace("\\/", "/")).toByteArray(Charsets.UTF_8)
        val packet = ByteBuffer.allocate(44 + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(1); putInt(0); putInt(1); putInt(0); putLong(mine); putLong(MIRANDA_MOBILE); putLong(0); putInt(payload.size); put(payload)
        }.array()
        val body = JSONObject()
            .put("channel", "miranda:12")
            .put("payload", "ver=1.0, type=binary, body=" + android.util.Base64.encodeToString(packet, android.util.Base64.NO_WRAP))
            .put("to", JSONArray().put(JSONObject().put("accountId", d.accountId).put("platform", d.platform)))
            .put("withoutSequenceNumber", true)
        return sm("POST", "/v2/partySessions/$sid/customMessage", body) != null
    }

    /** A "customMessage" push (PsnPush): a member's offer, answer, or request for the bridge. */
    internal fun onCustomMessage(push: JSONObject) {
        val sid = sessionId ?: return
        if (!inParty) return
        findString(push, "sessionId", 0)?.let { if (it != sid) return }
        val raw = findString(push, "payload", 0) ?: run { Log.i(TAG, "direct: customMessage without a payload"); return }
        val packet = runCatching { android.util.Base64.decode(raw.substringAfter("body=", raw).trim(), android.util.Base64.DEFAULT) }.getOrNull()
        if (packet == null || packet.size < 44) { Log.i(TAG, "direct: customMessage without a readable packet"); return }
        val bb = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val type = bb.getInt(8)
        val from = java.lang.Long.toUnsignedString(bb.getLong(16))
        val fromPlatform = bb.getLong(24)
        val len = bb.getInt(40)
        if (type != 1 || len < 0 || len > packet.size - 44) { Log.i(TAG, "direct: Miranda packet type $type, $len bytes: not signalling"); return }
        val text = String(packet, 44, len, Charsets.UTF_8)
        val nl = text.indexOf('\n')
        if (nl < 0) { Log.i(TAG, "direct: signalling without its prefix"); return }
        val prefix = text.substring(0, nl)
        val msg = runCatching { JSONObject(text.substring(nl + 1)) }.getOrNull() ?: run { Log.i(TAG, "direct: signalling not JSON"); return }
        val no = partyNo
        scope.launch {
            if (no == partyNo) runCatching { onSignal(from, fromPlatform, prefix, msg) }.onFailure { Log.w(TAG, "direct: ${it.javaClass.simpleName}") }
        }
    }

    private suspend fun onSignal(from: String, fromPlatform: Long, prefix: String, msg: JSONObject) {
        val type = msg.optString("type")
        // a PS5 offers its voice as opus/16000/2; WebRTC only matches Opus at 48000 and dropped it, leaving the answer
        // with comfort noise and DTMF only: connected, but no voice either way. Opus itself is rate-agnostic
        val sdp = msg.str("sdp")?.let { s ->
            if (OPUS_16K.containsMatchIn(s)) { opus16k.add(from); Log.i(TAG, "direct: their Opus is 16000: read as 48000") }
            // its structure (no keys or addresses), to see what it sends and how
            if (msg.optString("type") == "offer") s.lines().filter { l ->
                l.startsWith("m=") || l.startsWith("a=rtpmap") || l.startsWith("a=fmtp") || l.startsWith("a=ssrc") ||
                    l.startsWith("a=extmap") || l.startsWith("a=msid") || l.startsWith("a=mid") || l.startsWith("a=group") ||
                    l in setOf("a=sendrecv", "a=sendonly", "a=recvonly", "a=inactive") || l.startsWith("a=rtcp-fb") || l.startsWith("a=setup")
            }.forEach { Log.i(TAG, "direct: their offer | ${it.take(160)}") }
            withOpus111(withoutRed(s.replace(OPUS_16K) { it.groupValues[1] + "48000/2" }))
        }
        Log.i(TAG, "direct: '$type' ($prefix) from a ${platformName(fromPlatform)} member${sdp?.let { " (${describeSdp(it)})" }.orEmpty()}")
        if (type == "bridge_fallback") {
            Log.i(TAG, "direct: it asks for the bridge (retry ${msg.opt("retry_count")}, error ${msg.opt("p2p_error_code")})")
            fallBackToBridge()
            return
        }
        sdp ?: return
        val no = partyNo
        directLock.withLock {
            if (onBridge || !directOn || no != partyNo) return
            val have = direct[from]?.takeIf { !it.closed }
            when (type) {
                "answer" -> {
                    val conn = have?.pc ?: run { Log.i(TAG, "direct: answer with no offer of ours"); return }
                    // a later answer (they renegotiated) on a connection already set: nothing to apply it to
                    if (conn.signalingState() != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) { Log.i(TAG, "direct: answer ignored (${conn.signalingState()})"); return }
                    setDescription(conn, SessionDescription(SessionDescription.Type.ANSWER, sdp), remote = true)
                }
                "offer" -> {
                    // on a connection already set up: a renegotiation, answered on it. Over an offer of ours still
                    // unanswered (both offered at once), theirs wins: a new connection answers it
                    val d = have?.takeIf { it.pc.signalingState() == PeerConnection.SignalingState.STABLE }
                        ?: newDirect(from, memberPlatform(from) ?: platformName(fromPlatform), offerer = false) ?: return
                    val conn = d.pc
                    if (!setDescription(conn, SessionDescription(SessionDescription.Type.OFFER, sdp), remote = true)) return
                    val answer = createAnswer(conn) ?: return
                    if (!setDescription(conn, answer, remote = false)) return
                    if (conn.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) withTimeoutOrNull(3000) { d.gathered.await() }
                    val full = conn.localDescription?.description ?: answer.description
                    val ok = sendSignal(d, "answer", full)
                    Log.i(TAG, "direct: answer ${if (ok) "sent" else "not sent ($lastCode)"} (${describeSdp(full)})")
                }
                else -> Log.i(TAG, "direct: '$type' not handled")
            }
        }
    }

    /** The member's platform as the party lists it ("PS5"...), for addressing it. */
    private fun memberPlatform(account: String): String? = lastSession?.members()?.firstOrNull { it.str("accountId") == account }?.str("platform")

    /** A member can't keep a direct connection (or won't): everyone moves to the party's bridge. Once per party. */
    private fun fallBackToBridge() {
        if (onBridge || !inParty) return
        onBridge = true
        directReady?.complete(Unit)
        scheduleReconnect("a member asked for the bridge", waitForBridge = true)
    }

    /** The codecs and candidate kinds of an SDP (no addresses), and whether it has a data channel. */
    /** A PS5's offer lists Opus as 96 only (its 16 kHz Opus: Sony's WebRTC writes Opus as "opus/%d/2", any rate),
     *  but its RED line names 111 ("a=fmtp:127 111/111"): its 48 kHz Opus, which the party's CELT 40 kbps voice goes
     *  out on. Not in the offer, our answer lacked it, and WebRTC drops a packet of an unagreed payload type before
     *  counting it: the first 2 packets (96) counted, then ~20 a second reached the connection and none the voice.
     *  Declared here, first (so we send on it too, both sides at 48 kHz timing), with the offer's fmtp. */
    /** RED (redundant audio) out of their offer: accepted, a console wraps its voice in RED packets, which this WebRTC
     *  doesn't unwrap for audio. CrossParty's working answer has plain Opus (96) only. */
    private fun withoutRed(sdp: String): String {
        val red = Regex("""a=rtpmap:(\d+) red/""").findAll(sdp).map { it.groupValues[1] }.toSet()
        if (red.isEmpty()) return sdp
        Log.i(TAG, "direct: their RED ($red) left out")
        return sdp.lines().mapNotNull { l ->
            when {
                l.startsWith("m=audio ") -> l.split(' ').filterIndexed { i, f -> i < 3 || f !in red }.joinToString(" ")
                red.any { l.startsWith("a=rtpmap:$it ") || l.startsWith("a=fmtp:$it ") || l.startsWith("a=rtcp-fb:$it ") } -> null
                else -> l
            }
        }.joinToString("\r\n")
    }

    private fun withOpus111(sdp: String): String {
        if (Regex("""a=rtpmap:111 """).containsMatchIn(sdp)) return sdp
        val lines = sdp.lines().toMutableList()
        val m = lines.indexOfFirst { it.startsWith("m=audio ") }
        if (m < 0) return sdp
        val fmtp = lines.firstOrNull { it.startsWith("a=fmtp:96 ") }?.substringAfter(' ') ?: "minptime=10;useinbandfec=1"
        val f = lines[m].trimEnd().split(' ')
        lines[m] = (f.take(3) + "111" + f.drop(3)).joinToString(" ")
        // after the m-section's last rtpmap/fmtp line
        var at = m + 1
        for (i in m + 1 until lines.size) { if (lines[i].startsWith("m=")) break; if (lines[i].startsWith("a=rtpmap") || lines[i].startsWith("a=fmtp")) at = i + 1 }
        lines.addAll(at, listOf("a=rtpmap:111 opus/48000/2", "a=fmtp:111 $fmtp"))
        Log.i(TAG, "direct: their Opus 111 declared")
        return lines.joinToString("\r\n")
    }

    private fun describeSdp(sdp: String): String =
        Regex("""a=rtpmap:\d+ (\S+)""").findAll(sdp).map { it.groupValues[1] }.distinct().joinToString(",") +
            (if ("m=application" in sdp) ", data" else "") + "; " + candidateKinds(sdp)

    /** The first [key] holding text, anywhere in [o] (objects, arrays, and JSON written as a string). */
    private fun findString(o: JSONObject, key: String, depth: Int): String? {
        if (depth > 8) return null
        (o.opt(key) as? String)?.takeIf { it.isNotBlank() }?.let { return it }
        for (k in o.keys()) {
            when (val v = o.opt(k)) {
                is JSONObject -> findString(v, key, depth + 1)?.let { return it }
                is JSONArray -> for (i in 0 until v.length()) (v.opt(i) as? JSONObject)?.let { x -> findString(x, key, depth + 1)?.let { return it } }
                is String -> if (v.startsWith("{")) runCatching { JSONObject(v) }.getOrNull()?.let { x -> findString(x, key, depth + 1)?.let { return it } }
            }
        }
        return null
    }

    // ---------------------------------------------------------------- WebRTC callbacks as suspend calls

    private suspend fun createOffer(conn: PeerConnection): SessionDescription? = suspendCancellableCoroutine { cont ->
        conn.createOffer(object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription?) { if (cont.isActive) cont.resume(d) }
            override fun onCreateFailure(e: String?) { Log.w(TAG, "offer failed: $e"); if (cont.isActive) cont.resume(null) }
            override fun onSetSuccess() {}
            override fun onSetFailure(p0: String?) {}
        }, MediaConstraints())
    }

    private suspend fun setDescription(conn: PeerConnection, d: SessionDescription, remote: Boolean): Boolean =
        suspendCancellableCoroutine { cont ->
            val o = object : SdpObserver {
                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onCreateFailure(p0: String?) {}
                override fun onSetSuccess() { if (cont.isActive) cont.resume(true) }
                override fun onSetFailure(e: String?) { Log.w(TAG, "set ${if (remote) "remote" else "local"} ${d.type} failed: $e"); if (cont.isActive) cont.resume(false) }
            }
            if (remote) conn.setRemoteDescription(o, d) else conn.setLocalDescription(o, d)
        }

    private suspend fun createAnswer(conn: PeerConnection): SessionDescription? = suspendCancellableCoroutine { cont ->
        conn.createAnswer(object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription?) { if (cont.isActive) cont.resume(d) }
            override fun onCreateFailure(e: String?) { Log.w(TAG, "answer failed: $e"); if (cont.isActive) cont.resume(null) }
            override fun onSetSuccess() {}
            override fun onSetFailure(p0: String?) {}
        }, MediaConstraints())
    }

    // ---------------------------------------------------------------- one start / join at a time

    private fun launchFlow(context: Context, done: (String) -> Unit, work: suspend () -> String) {
        if (inParty) { done("You're already in a party"); return }
        appCtx = context.applicationContext
        error = null
        status = Status.Starting
        val no = ++partyNo
        scope.launch {
            // asked once, when voice is first used; refused, you can still listen
            MicPermission.ask(context)
            val msg = flow.withLock {
                if (no != partyNo) return@withLock null   // left meanwhile
                flowNo = no
                // a party left only a moment ago: fully out of it first
                if (sessionId != null) tearDown(tellPsn = true)
                val m = runCatching { if (bearer() == null) fail("Sign in to PSN first") else work() }
                    .getOrElse { Log.w(TAG, "party: ${it.javaClass.simpleName}"); fail("Party voice failed") }
                if (no != partyNo) {
                    // left while it was still connecting: not half in it
                    tearDown(tellPsn = true)
                    return@withLock null
                }
                if (status != Status.Connected) {
                    tearDown(tellPsn = true)
                    withContext(Dispatchers.Main) { members = emptyList(); if (status != Status.Idle) status = Status.Failed }
                }
                m
            }
            if (msg != null) withContext(Dispatchers.Main) { done(if (status == Status.Connected && !MicPermission.granted(context)) "$msg. Allow the microphone to talk" else msg) }
        }
    }

    private fun fail(msg: String): String { if (flowNo == partyNo) { error = msg; status = Status.Failed }; return msg }

    /** [text], with PSN's own reason when it gave one. */
    private fun said(text: String): String = when (lastCode) {
        0 -> "$text: no answer from PSN"
        429 -> "$text: PSN asks to wait a moment"
        else -> lastReason?.let { "$text: $it" } ?: text
    }

    // ---------------------------------------------------------------- the party token
    // The friends token (same PS App client and scopes) got 401 from the party API: party members are devices
    // (deviceUniqueId), and the PS App signs in with its device's id (duid). So party voice signs in once more from the
    // saved PSN sign-in, with a duid of this install in the PS App's form (0000000d00040080 + 32 hex), kept for good.
    private var partyAccess: String? = null
    private var partyAccessUntil = 0L
    /** which sign-in [partyAccess] came from: another profile's is never used */
    private var partyOwner: String? = null
    private val token: String? get() = partyAccess
    private val authHttp by lazy { http.newBuilder().followRedirects(false).followSslRedirects(false).build() }

    private fun deviceId(ctx: Context): String {
        val p = ctx.getSharedPreferences("party_voice", Context.MODE_PRIVATE)
        p.getString("duid", null)?.let { return it }
        val id = "0000000d00040080" + UUID.randomUUID().toString().replace("-", "").uppercase()
        p.edit().putString("duid", id).apply()
        return id
    }

    /**
     * The party sign-in, renewed before it runs out. It lasts an hour, and was kept past that: every call after it failed
     * with "Expired token", so invitations stopped coming in an hour after the app was opened.
     */
    @Synchronized private fun bearer(renew: Boolean = false): String? {
        val ctx = appCtx ?: return null
        val npsso = com.metallic.chiaki.common.Preferences(ctx).getNpssoToken().takeIf { it.isNotEmpty() } ?: return null
        val owner = com.metallic.chiaki.trophy.PsnTrophyTokenManager.ownerOf(npsso)
        if (!renew && partyOwner == owner && System.currentTimeMillis() < partyAccessUntil) partyAccess?.let { return it }
        val C = com.metallic.chiaki.trophy.PsnTrophyConstants
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        val authUrl = "${C.AUTHORIZE_ENDPOINT}?client_id=${enc(C.CLIENT_ID)}&redirect_uri=${enc(C.REDIRECT_URI)}" +
            "&response_type=code&scope=${enc(C.SCOPES)}&duid=${enc(deviceId(ctx))}"
        val code = runCatching {
            authHttp.newCall(Request.Builder().url(authUrl).header("Cookie", "npsso=$npsso").build()).execute().use { r ->
                val loc = r.header("Location").orEmpty()
                Regex("[?&]code=([^&]+)").find(loc)?.groupValues?.get(1).also {
                    if (it == null) Log.w(TAG, "party sign-in: no code (${r.code})")
                }
            }
        }.getOrNull() ?: return null
        val form = "grant_type=authorization_code&code=${enc(code)}&redirect_uri=${enc(C.REDIRECT_URI)}" +
            "&client_id=${enc(C.CLIENT_ID)}&client_secret=${enc(C.CLIENT_SECRET)}&scope=${enc(C.SCOPES)}" +
            "&token_format=jwt"
        return runCatching {
            http.newCall(Request.Builder().url(C.TOKEN_ENDPOINT)
                .post(form.toRequestBody("application/x-www-form-urlencoded".toMediaType())).build()).execute().use { r ->
                val o = JSONObject(r.body?.string().orEmpty())
                val t = o.str("access_token")
                Log.i(TAG, "party sign-in (with duid): ${r.code}${if (t == null) " no token" else ""}")
                if (t != null) {
                    partyAccess = t; partyOwner = owner
                    partyAccessUntil = System.currentTimeMillis() + (o.optLong("expires_in", 3600) - 120).coerceAtLeast(60) * 1000
                }
                t
            }
        }.getOrNull()
    }

    // ---------------------------------------------------------------- HTTP

    private fun sm(method: String, path: String, body: JSONObject?, extra: Map<String, String> = emptyMap(), bearer: String? = null): JSONObject? =
        call(method, SM + path, body, extra, bearer = bearer)

    /**
     * rtcBridge sits behind Akamai, which answered POST /bridges with a 403 HTML "Access Denied" page:
     * the request's shape is refused, not the sign-in. On a 403 the bridge calls walk these shapes in turn and
     * keep the first that gets through. Names only in the log, never the header values.
     */
    private val bridgeVariants = listOf("plain", "title-id", "auth-ua", "android-ua", "okhttp-ua")
    @Volatile private var bridgeVariant = 0

    private fun bridgeCall(method: String, path: String, body: JSONObject?, withToken: Boolean = true,
                           bridgeTok: String? = bridgeToken, bearer: String? = null): JSONObject? {
        var v = bridgeVariant
        while (true) {
            val headers = buildMap {
                put("charsets", "UTF-8")
                // the PS App's rtc title on Android, on every bridge call (empty, the bridge refused us)
                put("X-PSN-RTC-TITLE-ID", "METROPOL_AND")
                if (withToken) bridgeTok?.let { put("X-PSN-BRIDGE-TOKEN", it) }
            }
            val ua: String? = when (v) {
                2 -> com.metallic.chiaki.cloudplay.UserAgents.PSN_AUTH
                3 -> System.getProperty("http.agent")?.takeIf { it.isNotBlank() }
                4 -> ""   // OkHttp's own
                else -> com.metallic.chiaki.cloudplay.PsnApiConstants.USER_AGENT
            }
            val out = call(method, BRIDGE + path, body, headers, ua, bearer)
            if (out != null) {
                if (v != bridgeVariant) Log.i(TAG, "rtcBridge: '${bridgeVariants[v]}' got through, kept for this party")
                bridgeVariant = v
                return out
            }
            if (lastCode != 403 || v >= bridgeVariants.lastIndex) return null
            v++
            Log.i(TAG, "rtcBridge: 403, retrying as '${bridgeVariants[v]}'")
        }
    }

    /** The last answer's status (0: none came) and PSN's own words for a refusal. Per thread: calls block their thread and
     *  are asked about right after, while the invitation list may be read on another one at the same time. */
    private class Answer { var code = 0; var reason: String? = null }
    private val answers = object : ThreadLocal<Answer>() { override fun initialValue() = Answer() }
    private var lastCode: Int
        get() = answers.get()!!.code
        set(v) { answers.get()!!.code = v }
    private var lastReason: String?
        get() = answers.get()!!.reason
        set(v) { answers.get()!!.reason = v }

    private val ids = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F-]{27}|\\d{12,}")

    /** The answer's field names, two levels deep (no values): what PSN sent, nothing personal. */
    private fun shape(o: JSONObject, depth: Int = 0): String = o.keys().asSequence().joinToString(",") { k ->
        when (val v = o.opt(k)) {
            is JSONObject -> if (depth < 2) "$k{${shape(v, depth + 1)}}" else k
            is JSONArray -> "$k[${v.length()}${(v.opt(0) as? JSONObject)?.takeIf { depth < 2 }?.let { ":" + shape(it, depth + 1) }.orEmpty()}]"
            else -> k
        }
    }

    private fun call(method: String, url: String, body: JSONObject?, extra: Map<String, String>,
                     /** null/default = the PSN API agent; "" = OkHttp's own */
                     ua: String? = com.metallic.chiaki.cloudplay.PsnApiConstants.USER_AGENT,
                     /** a sign-in other than the current one (leaving as the profile that is in the party) */
                     bearer: String? = null): JSONObject? {
        lastCode = 0; lastReason = null
        var t = bearer ?: bearer() ?: return null
        var renewed = bearer != null
        while (true) {
            val rb = when {
                body != null -> body.toString().toRequestBody(JSON)
                method == "POST" || method == "PATCH" -> "{}".toRequestBody(JSON)
                else -> null
            }
            val req = Request.Builder().url(url).method(method, rb)
                .header("Authorization", "Bearer $t")
                .header("Accept", "application/json")
                .apply { if (!ua.isNullOrEmpty()) header("User-Agent", ua) }
                .apply { extra.forEach { (k, v) -> header(k, v) } }
                .build()
            var expired = false
            val out = runCatching {
                http.newCall(req).execute().use { r ->
                    lastCode = r.code
                    val text = r.body?.string().orEmpty()
                    val json = runCatching { JSONObject(text) }.getOrNull()
                    val err = json?.optJSONObject("error")
                    if (!r.isSuccessful) lastReason = err?.str("message")?.replace(ids, "").takeIf { r.code != 401 }
                    expired = r.code == 401
                    // ids out of the path, field names only of the answer
                    Log.i(TAG, "$method ${url.substringAfter("/api/").substringBefore('?').replace(ids, "{id}")} -> ${r.code} " +
                        if (r.isSuccessful) json?.let { "{${shape(it)}}" }.orEmpty() else "${err?.optString("code").orEmpty()} ${lastReason.orEmpty()}")
                    if (!r.isSuccessful) null else json ?: JSONObject()
                }
            }.onFailure { Log.w(TAG, "$method failed: ${it.javaClass.simpleName}") }.getOrNull()
            if (out != null || !expired || renewed) return out
            // the sign-in ran out (or PSN dropped it): a new one, once
            renewed = true
            t = bearer(renew = true) ?: return null
        }
    }

    private fun JSONObject.str(k: String): String? = if (isNull(k)) null else optString(k).takeIf { it.isNotBlank() }
    private fun JSONObject.members(): List<JSONObject> = optJSONArray("members").objects()
    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
}
