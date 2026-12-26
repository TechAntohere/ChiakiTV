package com.metallic.chiaki.cloudpadui

import androidx.compose.ui.input.key.onPreviewKeyEvent
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Surface
import androidx.tv.material3.SurfaceDefaults
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.livedata.observeAsState
import com.metallic.chiaki.cloudpadui.data.Console
import com.metallic.chiaki.cloudpadui.data.ConsoleGamesRepository
import com.metallic.chiaki.cloudpadui.data.ControllerDevices
import com.metallic.chiaki.cloudpadui.data.ControllerUi
import com.metallic.chiaki.cloudpadui.data.Game
import com.metallic.chiaki.cloudpadui.data.Settings
import com.metallic.chiaki.cloudpadui.data.CloudLastPlayedRepository
import com.metallic.chiaki.cloudpadui.ui.HomeScreen
import com.metallic.chiaki.cloudpadui.ui.theme.CloudPadTheme
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import com.metallic.chiaki.common.DiscoveredDisplayHost
import com.metallic.chiaki.common.DisplayHost
import com.metallic.chiaki.common.ManualDisplayHost
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.common.PsnDisplayHost
import com.metallic.chiaki.common.RegisteredDisplayHost
import com.metallic.chiaki.common.getDatabase
import com.metallic.chiaki.common.ext.viewModelFactory
import com.metallic.chiaki.lib.ConnectInfo
import com.metallic.chiaki.lib.DiscoveryHost
import com.metallic.chiaki.cloudpadui.data.CloudPlayViewModel
import com.metallic.chiaki.cloudpadui.data.HostTransitionState
import com.metallic.chiaki.cloudpadui.data.MainViewModel
import com.metallic.chiaki.cloudpadui.data.DualSenseControllerStatusMonitor
import com.metallic.chiaki.stream.StreamActivity
import com.metallic.chiaki.stream.StreamBackgroundService
import com.metallic.chiaki.trophy.PsnTrophyTokenManager
import com.metallic.chiaki.trophy.TrophyService

class CloudPadHomeActivity : ComponentActivity() {
    // only player 1 (or the controller "Who's playing?" is asking about) drives the UI — see InputGate
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val sent = com.metallic.chiaki.cloudpadui.data.PadInput.normalize(event)
        // ✕ a screen didn't take goes on as OK: the Mi TV has no system fallback for it (ConfirmKey)
        val claimed = com.metallic.chiaki.cloudpadui.data.ConfirmKey.dispatch(sent) { dispatchHomeKeyEvent(it) }
        com.metallic.chiaki.cloudpadui.data.PadInput.logKey("home", event, sent, claimed)
        return claimed
    }

    private fun dispatchHomeKeyEvent(event: android.view.KeyEvent): Boolean {
        if (!com.metallic.chiaki.cloudpadui.data.InputGate.allows(event.device)) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                com.metallic.chiaki.cloudpadui.data.InputGate.noteBlockedPress()
            return true
        }
        com.metallic.chiaki.cloudpadui.ui.PhoneUi.leaveTouchMode(window, event)
        // nothing in the window holds focus (e.g. Sony's sign-in WebView had it and was removed): keys reached no one
        // and every controller looked dead. Give it back to the Compose root first.
        if (currentFocus == null) {
            android.util.Log.i("WhoIsPlaying", "no focused view on a key: refocusing the content")
            (findViewById<android.view.ViewGroup>(android.R.id.content)?.getChildAt(0))?.requestFocus()
        }
        if (super.dispatchKeyEvent(event)) return true
        // L1 / R1 / triangle nobody consumed (nothing on Home focused): Home's tab switch / search, not dropped
        if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
            com.metallic.chiaki.cloudpadui.ui.HomeKeyFallback.onHomeKey?.invoke(event.keyCode) == true) return true
        // PS button nobody consumed (nothing focused, e.g. right after a stream closed): unhandled, Android's fallback
        // key for it can leave the app. Keep it: open / close the side menu and put focus back.
        if (event.keyCode == android.view.KeyEvent.KEYCODE_BUTTON_MODE) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                com.metallic.chiaki.cloudpadui.ui.HomeKeyFallback.onPsButton?.invoke()
            return true
        }
        return false
    }

    // Our own per-controller D-pad synthesis (Android's shared SyntheticJoystickHandler double-fired with 2 pads).
    private val padNavigator = com.metallic.chiaki.cloudpadui.data.PadNavigator { key -> dispatchKeyEvent(key) }

    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean {
        com.metallic.chiaki.cloudpadui.data.PadInput.logMotion("home window", event)
        if (!com.metallic.chiaki.cloudpadui.data.InputGate.allows(event.device, press = false)) return true
        // every joystick move is consumed here, so the framework's synthetic D-pad never runs
        if (com.metallic.chiaki.cloudpadui.data.DebugFlags.perControllerNavigation && padNavigator.onMotion(event)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onPause() {
        padNavigator.reset()
        letGoOfWiredPad()
        super.onPause()
    }

    private lateinit var preferences: Preferences
    private lateinit var viewModel: MainViewModel
    private lateinit var cloudViewModel: CloudPlayViewModel
    private lateinit var controllerStatusMonitor: DualSenseControllerStatusMonitor
    private val controllerStatus = androidx.lifecycle.MutableLiveData(DualSenseControllerStatusMonitor.State.disconnected())

    private val settingsDisposable = io.reactivex.disposables.CompositeDisposable()
    // Settings -> Backup -> Import: system file picker, then the same importer the legacy settings use
    private val importSettingsLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) com.metallic.chiaki.common.importSettingsFromUri(this, uri, settingsDisposable)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.metallic.chiaki.cloudpadui.ui.SystemBlur.init(this)
        com.metallic.chiaki.cloudpadui.data.DebugFlags.init(this)
        // a phone: its own layout, both ways up; a TV and a tablet stay sideways
        com.metallic.chiaki.cloudpadui.ui.PhoneUi.init(this)
        com.metallic.chiaki.cloudpadui.ui.PhoneUi.orient(this)
        if (com.metallic.chiaki.cloudpadui.ui.PhoneUi.active && android.os.Build.VERSION.SDK_INT >= 30)
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        // the screen's highest refresh rate for Home (the Tab S9's 120 Hz): Samsung's adaptive mode let it drop to 60 Hz
        // while nothing was touched, and the wave's motion showed it. Same resolution only; never on a TV, where a mode
        // change blanks the screen for a moment (and they run at 60 anyway)
        if (!com.metallic.chiaki.cloudpadui.data.Device.isTv(this)) runCatching {
            @Suppress("DEPRECATION")
            val d = if (android.os.Build.VERSION.SDK_INT >= 30) display ?: windowManager.defaultDisplay else windowManager.defaultDisplay
            val cur = d.mode
            val best = d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                .maxByOrNull { it.refreshRate }
            if (best != null && best.refreshRate > 61f)
                window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
        } else runCatching {
            // a TV: 60 Hz (the streams' rate) from the moment the app opens, so starting or closing a stream doesn't
            // switch the TV's mode (an HDMI re-sync, a moment of black and a sluggish close each time); the TV goes back
            // to its own mode when the app closes
            @Suppress("DEPRECATION")
            val d = if (android.os.Build.VERSION.SDK_INT >= 30) display ?: windowManager.defaultDisplay else windowManager.defaultDisplay
            // EXACTLY 60.000 Hz, the mode the stream asks for (StreamActivity.matchDisplayRefreshRate): the Mi TV sits at
            // 59.94 Hz by default, which "within 0.5 Hz of 60" let through here, so the stream still switched it to 60.000
            // at stream start (the re-sync this was meant to avoid). Same rule as the stream: within 0.01 Hz
            val cur = d.mode
            if (kotlin.math.abs(cur.refreshRate - 60f) >= 0.01f) {
                val sixty = d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                    .filter { kotlin.math.abs(it.refreshRate - 60f) < 0.01f }
                    .firstOrNull()
                if (sixty != null) {
                    window.attributes = window.attributes.apply { preferredDisplayModeId = sixty.modeId }
                    android.util.Log.w("HomeDisplayMode", "display ${cur.refreshRate}Hz (mode ${cur.modeId}) -> ${sixty.refreshRate}Hz (mode ${sixty.modeId}), as the stream will ask")
                }
            }
        }
        // app opening animation: counts the app's started activities, so it replays each time the app is opened
        com.metallic.chiaki.cloudpadui.ui.AppOpen.register(application)
        // Bluetooth headphones and microphones, for voice chat and the side menu's Audio input
        com.metallic.chiaki.cloudpadui.data.AudioDevices.init(this)
        com.metallic.chiaki.cloudpadui.data.VoiceOnPad.init(this)
        if (StreamBackgroundService.isRunning) {
            startActivity(Intent(this, StreamActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            noStreamWindowAnimation()
            finish()
            return
        }
        com.metallic.chiaki.cloudpadui.ui.ShineProgram.warm()
        preferences = Preferences(this)
        Settings.bind(preferences)
        Settings.bindActions(
            this, preferences,
            importSettings = { importSettingsLauncher.launch(arrayOf("application/json")) },
            exportSettings = { settingsDisposable.add(com.metallic.chiaki.common.exportAndShareAllSettings(this)) },
            onAccountChanged = {
                Settings.setAccount("", 0)
                // nothing of the account that signed out stays on screen (its widgets, friends and party used to)
                com.metallic.chiaki.cloudpadui.data.Accounts.signedOut(this)
                recreate()
            }
        )
        // controller tips: About -> Tips (Settings.bindPopups), and once on the very first launch (after Home has drawn)
        window.decorView.postDelayed({
            if (!isFinishing && !isDestroyed) {
                // nobody signed in (new user): the QR sign-in follows the tips (or comes straight away once they've
                // been seen) - Remote Play and the cloud both need a PSN account
                val promptSignIn = { if (!isFinishing && !preferences.hasNpssoToken()) Settings.item("acc", 1).action?.invoke() }
                // getting started: tips -> Bluetooth permission (DualSense audio / haptics / lights; it used to be asked
                // only once a stream started) -> sign-in. Granting restarts Home, which then goes on to the sign-in.
                val needsBluetooth = android.os.Build.VERSION.SDK_INT >= 31 &&
                    androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.BLUETOOTH_CONNECT) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                val afterTips = {
                    if (needsBluetooth && !bluetoothAsked && !isFinishing) {
                        bluetoothAsked = true
                        afterBluetoothDenied = promptSignIn
                        bluetoothPermission.launch(android.Manifest.permission.BLUETOOTH_CONNECT)
                    } else promptSignIn()
                }
                // signed out: the sign-in comes first. The tips end with the cloud connection test, which needs an
                // account, and the first sign-in restarts Home, which then shows the tips (and the Bluetooth ask)
                if (!preferences.hasNpssoToken()) promptSignIn()
                else if (!com.metallic.chiaki.cloudpadui.ui.ControllerTips.showOnce(this, includeBluetooth = needsBluetooth, onClosed = { afterTips() })) promptSignIn()
            }
        }, 1200)
        com.metallic.chiaki.cloudpadui.data.Accounts.load(this, preferences)
        viewModel = ViewModelProvider(this, viewModelFactory {
            MainViewModel(getDatabase(this), preferences)
        })[MainViewModel::class.java]
        cloudViewModel = ViewModelProvider(this, viewModelFactory {
            CloudPlayViewModel(applicationContext, preferences)
        })[CloudPlayViewModel::class.java]
        controllerStatusMonitor = DualSenseControllerStatusMonitor(this) {
            controllerStatus.value = it
            if (it.connected) {
                ControllerDevices.lastDualSense = it
                ControllerDevices.lastDualSenseAt = android.os.SystemClock.elapsedRealtime()   // after it: never newer than the reading
            }
        }
        viewModel.resumeDiscovery()
        if (preferences.hasNpssoToken())
            cloudViewModel.fetchCombinedCloudCatalog()
        goImmersive()
        // The Compose page is opaque and full-screen: once it has drawn, the theme's window background under it is
        // a wasted full-screen pass every frame (measurable on the TV's GPU). Keep it only for the first frame.
        window.decorView.post { window.decorView.post { window.setBackgroundDrawable(null) } }
        // a new Home has no popup over it: one left open on the Home before would keep the selector to itself
        com.metallic.chiaki.cloudpadui.ui.ActiveGlide.popup = null
        setContent {
            // Debug "Phone layout" switches live
            LaunchedEffect(com.metallic.chiaki.cloudpadui.data.DebugFlags.phoneLayout) {
                com.metallic.chiaki.cloudpadui.ui.PhoneUi.init(this@CloudPadHomeActivity)
                com.metallic.chiaki.cloudpadui.ui.PhoneUi.orient(this@CloudPadHomeActivity)
            }
            val hosts by viewModel.displayHosts.observeAsState(emptyList())
            // Home lists this profile's consoles only (registered in its database, or added by hand): consoles merely
            // seen on the network / the PSN account are offered in Add a console, else every profile showed the same PS5
            val ownHosts = remember(hosts) { hosts.filter { it.registeredHost != null || it is com.metallic.chiaki.common.ManualDisplayHost } }
            val transitions by viewModel.hostTransitions.observeAsState(emptyMap())
            LaunchedEffect(hosts) { com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.addable = com.metallic.chiaki.cloudpadui.data.addableConsoles(hosts) }
            val cloudGames by cloudViewModel.games.observeAsState(emptyList())
            val dualSenseStatus by controllerStatus.observeAsState(DualSenseControllerStatusMonitor.State.disconnected())
            val psnAvatarUrl by produceState(initialValue = preferences.psnAvatarUrl) {
                if (value.isBlank() && preferences.hasNpssoToken()) {
                    // token refresh does network I/O: never on the main thread
                    val token = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { PsnTrophyTokenManager(preferences).getValidToken() }.getOrNull()
                    }
                    if (token != null) {
                        val fetched = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { TrophyService.fetchAvatarUrl(token) }.getOrDefault("") }
                        if (fetched.isNotBlank()) {
                            preferences.psnAvatarUrl = fetched
                            value = fetched
                        }
                    }
                }
            }
            // real values for Settings -> Account and consoles (was hardcoded "Antonio" / "3")
            val psnOnlineId by produceState(initialValue = preferences.psnOnlineId) {
                if (value.isBlank() && preferences.hasNpssoToken()) {
                    val token = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { PsnTrophyTokenManager(preferences).getValidToken() }.getOrNull()
                    }
                    if (token != null) {
                        val fetched = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching {
                            TrophyService.resolveMyAccountId(token)
                                ?.let { id -> com.metallic.chiaki.friends.FriendsService.fetchProfile(token, id)?.first }
                        }.getOrNull().orEmpty() }
                        if (fetched.isNotBlank()) {
                            preferences.psnOnlineId = fetched
                            value = fetched
                        }
                    }
                }
            }
            val registeredCount = hosts.mapNotNull { it.registeredHost?.id }.distinct().size
            LaunchedEffect(psnOnlineId, registeredCount, psnAvatarUrl) {
                Settings.setAccount(psnOnlineId, registeredCount)
                com.metallic.chiaki.cloudpadui.data.Accounts.ensureMain(this@CloudPadHomeActivity, preferences, psnOnlineId, psnAvatarUrl)
            }
            val lastPlayedRepository = remember { CloudLastPlayedRepository(this@CloudPadHomeActivity, preferences) }
            // reloaded on each return to the app (a session just ended), and again 90 s later for PSN to catch up
            val homeReturns = com.metallic.chiaki.cloudpadui.ui.HomeWidgetData.returns
            val cloudLastPlayed by produceState(initialValue = emptyMap<String, Long>(), cloudGames, homeReturns) {
                // cached times first (disk, off the UI thread) so the row is sorted right from its first frame;
                // the PSN refresh (a multi-page crawl) only adjusts it afterwards instead of reshuffling it
                val local = preferences.getGamePlaytimeStats()
                val cachedPsn = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { lastPlayedRepository.cached(cloudGames) }.getOrDefault(emptyMap())
                }
                value = cloudGames.associate { game ->
                    game.productId to maxOf(cachedPsn[game.productId] ?: 0L, local[game.productId]?.lastPlayedMs ?: 0L)
                }
                if (cloudGames.isEmpty()) return@produceState
                // the cached order shows at once; the PSN reload waits out a closing stream's dissolve (its result
                // rebuilt Home mid-animation)
                if (homeReturns > 0) com.metallic.chiaki.cloudpadui.ui.CloseDissolve.awaitIdle()
                val psn = lastPlayedRepository.refresh(cloudGames)
                // read again: the session just ended may have been written while PSN answered
                val localAfter = preferences.getGamePlaytimeStats()
                value = cloudGames.associate { game ->
                    game.productId to maxOf(psn[game.productId] ?: 0L, localAfter[game.productId]?.lastPlayedMs ?: 0L)
                }
                if (homeReturns > 0) {
                    kotlinx.coroutines.delay(90_000L)
                    val later = lastPlayedRepository.refresh(cloudGames)
                    val localNow = preferences.getGamePlaytimeStats()
                    value = cloudGames.associate { game ->
                        game.productId to maxOf(later[game.productId] ?: 0L, localNow[game.productId]?.lastPlayedMs ?: 0L)
                    }
                }
            }
            val controllers by produceState(initialValue = ControllerDevices.connected(this@CloudPadHomeActivity, dualSenseStatus), dualSenseStatus) {
                // enumerating devices + battery state are binder calls: keep them off the UI thread (was a
                // once-a-second main-thread hitch); unchanged lists don't recompose (data-class equality)
                while (true) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { ControllerDevices.connected(this@CloudPadHomeActivity, dualSenseStatus) }.getOrDefault(value)
                    }
                    kotlinx.coroutines.delay(1500)
                }
            }
            // A console's UI id depends on how it is seen right now (LAN discovery host id, PSN duid, or registered
            // MAC when offline), and discovery flips between those. Keying the games on that id emptied the row
            // whenever it changed (cache miss until the network fetch returned). Key them on the registered MAC,
            // which never changes, reload only when the set of consoles changes, and map back to the current UI id.
            // The profile's own PS5s (the installed-games list itself comes from PSN for the signed-in account)
            val gamePs5 = ownHosts.filter { it.isPS5 }
            val consoleKeys = gamePs5.map { it.gamesKey() }.distinct()
            val consoleTargets = remember(consoleKeys) {
                gamePs5.distinctBy { it.gamesKey() }.map { host ->
                    ConsoleGamesRepository.Target(
                        id = host.gamesKey(),
                        nickname = host.registeredHost?.serverNickname ?: host.name.orEmpty(),
                        duid = host.consoleDuid()
                    )
                }
            }
            val consoleGamesRepository = remember { ConsoleGamesRepository(this@CloudPadHomeActivity, preferences) }
            val consoleGamesByMac by produceState(initialValue = emptyMap<String, List<Game>>(), consoleTargets, homeReturns) {
                // never replace games already shown with an empty list (cache miss / failed fetch): merge, so a
                // fetch that returns nothing for a console (or nothing at all) keeps what is on screen.
                // The cache is read once, off the UI thread (it was re-read on every recomposition).
                fun keepKnown(next: Map<String, List<Game>>) = value + next.filterValues { it.isNotEmpty() }
                value = keepKnown(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    consoleGamesRepository.loadCached(consoleTargets)
                })
                // the cached games show at once; the PSN fetch waits out a closing stream's dissolve
                if (homeReturns > 0) com.metallic.chiaki.cloudpadui.ui.CloseDissolve.awaitIdle()
                value = keepKnown(runCatching { consoleGamesRepository.fetch(consoleTargets) }.getOrDefault(emptyMap()))
                // back from a Remote Play session: PSN's last-played time for it lands a little later
                if (homeReturns > 0) {
                    kotlinx.coroutines.delay(90_000L)
                    value = keepKnown(runCatching { consoleGamesRepository.fetch(consoleTargets) }.getOrDefault(emptyMap()))
                }
            }
            val consoleGames = gamePs5.associate { host ->
                host.stableUiId() to consoleGamesByMac[host.gamesKey()].orEmpty()
            }
            App(
                consoles = ownHosts.toUiConsoles(transitions),
                consoleGames = consoleGames,
                cloudGames = cloudGames,
                cloudLastPlayed = cloudLastPlayed,
                controllers = controllers,
                psnAvatarUrl = psnAvatarUrl,
                onConsoleConnect = { id -> connectOrWake(hosts.firstOrNull { it.stableUiId() == id }) },
                onConsoleWake = { id -> wakeOnly(hosts.firstOrNull { it.stableUiId() == id }) },
                onConsoleRemove = { id -> confirmRemove(hosts.firstOrNull { it.stableUiId() == id }) },
                onCloudLaunch = { game, target -> startCloudLaunch(game, target) }
            )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goImmersive()
    }

    private fun goImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        // a phone keeps its status and navigation bars
        com.metallic.chiaki.cloudpadui.ui.PhoneUi.homeFront = true
        com.metallic.chiaki.cloudpadui.ui.PhoneUi.bars(window)
    }

    // Android 12+: DualSense lights / battery / jack / haptics need BLUETOOTH_CONNECT. The stream used to be the only
    // place that asked, so on a fresh install Home's controller card and notices stayed empty until the first stream.
    private val bluetoothPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        val next = afterBluetoothDenied
        afterBluetoothDenied = null
        if (granted) recreate() else next?.invoke()
    }
    private var bluetoothAsked = false
    /** Getting started: what follows the Bluetooth permission when it is denied (granting restarts Home instead). */
    private var afterBluetoothDenied: (() -> Unit)? = null

    private fun askBluetoothIfDualSense() {
        if (bluetoothAsked || android.os.Build.VERSION.SDK_INT < 31) return
        // a new user still in the tips (left to connect the pad, say): the tips ask for this themselves when they close.
        // Asked here, it came up over them, and allowing it restarted Home and closed them
        if (com.metallic.chiaki.cloudpadui.ui.ControllerTips.pending(this)) return
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.BLUETOOTH_CONNECT) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val dualSense = android.view.InputDevice.getDeviceIds().toList()
            .mapNotNull { android.view.InputDevice.getDevice(it) }
            .any { it.vendorId == 0x054c || it.name.contains("DualSense", ignoreCase = true) }
        if (!dualSense) return
        bluetoothAsked = true
        bluetoothPermission.launch(android.Manifest.permission.BLUETOOTH_CONNECT)
    }

    /**
     * The consoles on the PSN account (Remote Play over PSN, linking without a PIN). Only the legacy Remote Play
     * screen ever asked for them, so on this UI PSN returned nothing: a console on the network never got its PSN id
     * and Add a console could only offer the PIN. Signed in but without Remote Play tokens yet: set them up first.
     */
    private fun refreshPsnConsoles() {
        if (!this::viewModel.isInitialized) return
        if (preferences.hasPsnRemotePlayTokens) { viewModel.refreshPsnHosts(); return }
        if (!preferences.hasNpssoToken()) return
        Thread {
            val ok = runCatching {
                com.metallic.chiaki.common.PsnTokenManager(preferences).exchangeNpssoForTokens(preferences.getNpssoToken())
            }.getOrDefault(false)
            if (ok) runOnUiThread { if (!isFinishing) viewModel.refreshPsnHosts() }
        }.start()
    }

    /** false until the first start: later starts are returns (from a stream, or the app coming back to the screen) */
    private var startedOnce = false

    override fun onStart() {
        super.onStart()
        // back from a session: Home reloads its last played / play time / trophies / console games
        if (startedOnce) com.metallic.chiaki.cloudpadui.ui.HomeWidgetData.returned() else startedOnce = true
        askBluetoothIfDualSense()
        refreshPsnConsoles()
        com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.refreshPsn = { refreshPsnConsoles() }
        if (this::controllerStatusMonitor.isInitialized) controllerStatusMonitor.start()
        com.metallic.chiaki.cloudpadui.data.ControllerEventWatcher.start(this, jackFromStatusMonitor = true)
        // PS Plus Premium (cloud streaming) access: saved answer at once, background re-check if older than 30 min
        com.metallic.chiaki.cloudpadui.data.PremiumAccess.refresh(this)
        // PSN's push connection (party invitations, party events), as the PS App keeps one open; stays up through a
        // stream (Home only stops, it isn't destroyed), closed when the app closes
        com.metallic.chiaki.cloudpadui.data.PsnPush.start(this)
    }

    override fun onStop() {
        if (this::controllerStatusMonitor.isInitialized) controllerStatusMonitor.stop()
        com.metallic.chiaki.cloudpadui.data.ControllerEventWatcher.stop(this)
        // a "Lightbar on Home" rainbow runs only while Home is on screen (back on Home, the watcher starts it again)
        com.metallic.chiaki.stream.HomeLightbar.stopAll()
        // Debug test engines must not outlive the app being on screen: left running (idle-stop is 30 s) they kept
        // stale route / audio state, and coming back fed audio into a pad that had dropped out of that mode.
        Thread { com.metallic.chiaki.stream.ControllerTests.stopAll() }.start()
        super.onStop()
    }

    override fun onDestroy() {
        com.metallic.chiaki.cloudpadui.ui.ControllerTips.abandon(this)
        if (usbWatched) { usbWatched = false; runCatching { unregisterReceiver(usbPlugged) } }
        if (this::controllerStatusMonitor.isInitialized) controllerStatusMonitor.close()
        // only if this is still the screen that opened it: after a profile switch the new Home has started by now, and the
        // old one closing took its push connection down (no invitations until the app was reopened)
        if (isFinishing) com.metallic.chiaki.cloudpadui.data.PsnPush.stop(this)
        super.onDestroy()
    }

    /** A cloud launch is opening the stream screen (ignores a second press until Home is back). */
    private var cloudLaunchOpening = false

    override fun onResume() {
        super.onResume()
        cloudLaunchOpening = false
        // a stream's menu had them open over the stream
        Settings.bindPopups(this)
        com.metallic.chiaki.dualsense.DualSenseUsb.askPermission(this)
        holdWiredPad()
        if (!usbWatched) {
            usbWatched = true
            androidx.core.content.ContextCompat.registerReceiver(this, usbPlugged,
                android.content.IntentFilter(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED), androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        }
    }

    /** A DualSense on the cable is the app's while Home is on screen, as in a stream: lights, triggers, its battery. */
    private var wiredHold: kotlinx.coroutines.Job? = null
    private val wiredLights: () -> Unit = {
        com.metallic.chiaki.dualsense.DualSenseUsb.address?.let { com.metallic.chiaki.stream.HomeLightbar.show(this, it, 1, resend = false) }
    }

    private fun holdWiredPad() {
        val usb = com.metallic.chiaki.dualsense.DualSenseUsb
        usb.listeners += wiredLights
        usb.homeShown()
        val tv = com.metallic.chiaki.cloudpadui.data.Device.isTv(this)
        wiredHold?.cancel()
        wiredHold = lifecycleScope.launch {
            while (true) {
                val typing = tv && android.view.inspector.WindowInspector.getGlobalWindowViews().lastOrNull { it.hasWindowFocus() }
                    ?.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true
                // Android doesn't see this pad's presses: the screen stays on while they come, then its own timeout runs
                stayOn(usb.holds && android.os.SystemClock.elapsedRealtime() - usb.pressedAt < 60_000L)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { usb.homeTick(applicationContext, typing) } }
                kotlinx.coroutines.delay(1000)
            }
        }
    }

    private var stayingOn = false
    private fun stayOn(on: Boolean) {
        if (on == stayingOn) return
        stayingOn = on
        val flag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (on) window.addFlags(flag) else window.clearFlags(flag)
    }

    private fun letGoOfWiredPad() {
        wiredHold?.cancel(); wiredHold = null
        stayOn(false)
        com.metallic.chiaki.dualsense.DualSenseUsb.listeners -= wiredLights
        com.metallic.chiaki.dualsense.DualSenseUsb.release(com.metallic.chiaki.dualsense.DualSenseUsb.HOME)
    }

    /** A DualSense plugged in while Home is open: Android asks whether the app may use all of it. */
    private var usbWatched = false
    private val usbPlugged = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: Intent) {
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) com.metallic.chiaki.dualsense.DualSenseUsb.askPermission(this@CloudPadHomeActivity)
        }
    }

    /**
     * Play on a cloud game: the stream screen opens straight away and allocates the server itself, behind the same
     * waiting scene (one screen, like Remote Play) - Home used to allocate here and then hand the half-played scene
     * over, which needed the bar / frame hand-off tricks. Home only waits for the scene's art (normally already
     * decoded by the focus warm-up; at most 1.2 s), so the stream screen's first frame is the finished scene: with
     * Home's cover (imageKey) it starts on the very frame Home was showing.
     */
    private fun startCloudLaunch(game: com.metallic.chiaki.cloudplay.model.CloudGame, target: com.metallic.chiaki.cloudpadui.ui.LaunchTarget) {
        if (cloudLaunchOpening) return
        cloudLaunchOpening = true
        lifecycleScope.launch {
            // the PS5 launch transition: Home's frame as it is now and the game tile's centre, for the stream screen
            // to reveal the launch scene out of (Android 13+, the TV too; older ones fade the scene in over the frame)
            // a phone held upright: the stream opens sideways, so Home's frame can't carry over; it fades in
            val upright = com.metallic.chiaki.cloudpadui.ui.PhoneUi.upright(this@CloudPadHomeActivity)
            val from = if (upright) null else captureLaunchFrom(ripple = com.metallic.chiaki.cloudpadui.ui.Ps5LaunchRipple.supported ||
                com.metallic.chiaki.cloudpadui.data.DebugFlags.glLaunchRipple)
            com.metallic.chiaki.cloudpadui.ui.LaunchOrigin.put(from)
            kotlinx.coroutines.withTimeoutOrNull(1_200) {
                runCatching { com.metallic.chiaki.cloudpadui.ui.preloadLaunchAssets(this@CloudPadHomeActivity, target) }
            }
            startActivity(Intent(this@CloudPadHomeActivity, StreamActivity::class.java).apply {
                putExtra(StreamActivity.EXTRA_CONNECT_INFO, com.metallic.chiaki.cloudplay.CloudConnectInfoBuilder.pending(game, preferences))
                putExtra(StreamActivity.EXTRA_CLOUDPAD_CLOUD_GAME, game)
                putExtra(StreamActivity.EXTRA_GAME_IMAGE_URL, target.imageUrl.orEmpty())
                putExtra(StreamActivity.EXTRA_CLOUDPAD_WAIT_OVERLAY, true)
                putExtra(StreamActivity.EXTRA_CLOUDPAD_CONSOLE_NAME, target.title)
                putExtra(StreamActivity.EXTRA_CLOUDPAD_LAUNCH_MODE, "cloud")
                putExtra(StreamActivity.EXTRA_CLOUDPAD_META, target.meta)
                // PS Now: the concept looked up for the store product (none in the PS Now catalog)
                (target.conceptId ?: target.productId?.let { com.metallic.chiaki.cloudpadui.data.CloudScrape.cachedConceptForProduct(this@CloudPadHomeActivity, it) })
                    ?.let { putExtra(StreamActivity.EXTRA_CLOUDPAD_CONCEPT_ID, it) }
                target.imageUrl?.let { putExtra(StreamActivity.EXTRA_CLOUDPAD_IMAGE_URL, it) }
                target.imageKey?.let { putExtra(StreamActivity.EXTRA_CLOUDPAD_IMAGE_KEY, it) }
            })
            // From Home's hero the scene starts on Home's own frame: no window animation. Anywhere else (the library)
            // there is no matching frame, so the finished scene fades in over it (opened instantly, it came out of black)
            // a TV: no window animation at all (see noStreamWindowAnimation)
            // the launch transition starts on Home's own frame: no window animation either
            @Suppress("DEPRECATION") overridePendingTransition(
                if (from != null || (target.imageKey != null && !upright) || com.metallic.chiaki.cloudpadui.data.Device.isTv(this@CloudPadHomeActivity)) 0
                else com.pylux.stream.R.anim.cloud_launch_fade_in, 0)
        }
    }

    /** Home's current frame (half size: it is covered within a few hundred ms) and where the launch starts, 0..1 of the
     *  screen: the game tile focused last, else the middle */
    private suspend fun captureLaunchFrom(ripple: Boolean): com.metallic.chiaki.cloudpadui.ui.LaunchOrigin.From? {
        // started from a popup's button: its window fades out first (it was still on screen as the transition began)
        val wait = com.metallic.chiaki.cloudpadui.ui.LaunchOrigin.popupGoneAt - android.os.SystemClock.uptimeMillis()
        if (wait > 0) kotlinx.coroutines.delay(wait)
        val v = window.decorView
        if (v.width <= 0 || v.height <= 0) return null
        // the selector settled on the tile in its pressed look, drawn (two frames) before the still is taken
        com.metallic.chiaki.cloudpadui.ui.ActiveGlide.current?.let {
            it.settleForLaunch()
            repeat(2) { kotlinx.coroutines.suspendCancellableCoroutine<Unit> { c ->
                android.view.Choreographer.getInstance().postFrameCallback { if (c.isActive) c.resumeWith(Result.success(Unit)) } } }
        }
        val bmp = android.graphics.Bitmap.createBitmap(maxOf(1, v.width / 2), maxOf(1, v.height / 2), android.graphics.Bitmap.Config.ARGB_8888)
        val ok = kotlinx.coroutines.withTimeoutOrNull(300) {
            kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { cont ->
                android.view.PixelCopy.request(window, bmp, { r -> if (cont.isActive) cont.resumeWith(Result.success(r == android.view.PixelCopy.SUCCESS)) },
                    android.os.Handler(android.os.Looper.getMainLooper()))
            }
        } ?: false
        if (!ok) return null
        val c = com.metallic.chiaki.cloudpadui.ui.LaunchOrigin.focusCenter
        val center = if (c != null) androidx.compose.ui.geometry.Offset((c.x / v.width).coerceIn(0f, 1f), (c.y / v.height).coerceIn(0f, 1f))
            else androidx.compose.ui.geometry.Offset(0.5f, 0.5f)
        return com.metallic.chiaki.cloudpadui.ui.LaunchOrigin.From(bmp, center, ripple)
    }

    /** A console card's menu > Wake from rest mode: the wake packet only, no stream. The card shows it waking. */
    private fun wakeOnly(host: DisplayHost?) {
        val registered = host?.registeredHost
        val name = host?.name ?: "The console"
        if (host !is DiscoveredDisplayHost || host.discoveredHost.state != DiscoveryHost.State.STANDBY) {
            Toast.makeText(this, "$name isn't in rest mode on this network", Toast.LENGTH_SHORT).show()
            return
        }
        // waking needs the pairing key: the menu only offers it on a linked console, this is in case that changed
        if (registered == null) {
            Toast.makeText(this, "$name isn't linked to this device", Toast.LENGTH_SHORT).show()
            return
        }
        viewModel.discoveryManager.sendWakeup(host.host, registered.rpRegistKey, registered.target.isPS5)
        // sent: the selector on its card plays the waking colours
        com.metallic.chiaki.cloudpadui.ui.ConsoleWake.start(host.stableUiId())
        viewModel.markWaking(host)
    }

    /** A console card's menu > Remove console: asks first, then this device forgets its link (and a console added by
     *  its address, that entry too). One on your PSN account or on the network still shows, unlinked. */
    private fun confirmRemove(host: DisplayHost?) {
        val registered = host?.registeredHost ?: return
        val name = host.name ?: if (host.isPS5) "PlayStation 5" else "PlayStation 4"
        com.metallic.chiaki.cloudpadui.ui.showCloudPadDialog(
            this, title = "Remove $name?",
            message = "This device forgets the console. You can add it again with Add console.",
            primary = com.metallic.chiaki.cloudpadui.ui.DialogAction("Remove") {
                if (host is ManualDisplayHost) viewModel.deleteManualHost(host.manualHost)
                viewModel.deleteRegisteredHost(registered)
                Toast.makeText(this, "$name removed", Toast.LENGTH_SHORT).show()
            },
            secondary = com.metallic.chiaki.cloudpadui.ui.DialogAction("Cancel") {}
        )
    }

    private fun connectOrWake(host: DisplayHost?) {
        if (host == null) return
        if (host is RegisteredDisplayHost) {
            Toast.makeText(this, "${host.name ?: "Console"} is currently offline", Toast.LENGTH_SHORT).show()
            return
        }
        val registered = host.registeredHost
        if (registered == null) {
            // not registered on this device (e.g. the TV): link it with the new Add-a-console popup, not the legacy app
            com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.requestAddConsole = true
            return
        }
        val wasStandby = host is DiscoveredDisplayHost && host.discoveredHost.state == DiscoveryHost.State.STANDBY
        if (wasStandby) {
            viewModel.discoveryManager.sendWakeup(host.host, registered.rpRegistKey, registered.target.isPS5)
            viewModel.markWaking(host)
        }

        val connectInfo = if (host is PsnDisplayHost) {
            if (!preferences.hasPsnRemotePlayTokens) {
                // Signed in already (cloud / QR sign-in) but the Remote Play tokens aren't set up yet: set them up and
                // connect. Not signed in: the QR sign-in popup (it sets them up too). Both used to open the legacy
                // CloudPad main screen.
                if (preferences.hasNpssoToken()) Thread {
                    val ok = runCatching {
                        com.metallic.chiaki.common.PsnTokenManager(preferences).exchangeNpssoForTokens(preferences.getNpssoToken())
                    }.getOrDefault(false)
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        if (ok && preferences.hasPsnRemotePlayTokens) connectOrWake(host)
                        else com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.requestSignIn = true
                    }
                }.start()
                else com.metallic.chiaki.cloudpadui.data.ConsoleDiscovery.requestSignIn = true
                return
            }
            ConnectInfo(
                ps5 = host.isPS5,
                host = "",
                registKey = registered.rpRegistKey,
                morning = registered.rpKey,
                videoProfile = preferences.videoProfile,
                adaptiveFramePacingEnabled = preferences.adaptiveFramePacingEnabled && !preferences.remotePlayLowLatency,
                lowLatency = preferences.remotePlayLowLatency,
                duid = host.duid,
                psnToken = preferences.psnAuthToken,
                psnAccountId = preferences.psnAccountId,
                psnAccountIdPlayer2 = preferences.psnAccountIdPlayer2.takeIf { it.isNotBlank() }
            )
        } else {
            ConnectInfo(
                ps5 = host.isPS5,
                host = host.host,
                registKey = registered.rpRegistKey,
                morning = registered.rpKey,
                videoProfile = preferences.videoProfile,
                adaptiveFramePacingEnabled = preferences.adaptiveFramePacingEnabled && !preferences.remotePlayLowLatency,
                lowLatency = preferences.remotePlayLowLatency,
                psnAccountId = preferences.psnAccountId.takeIf { it.isNotBlank() },
                psnAccountIdPlayer2 = preferences.psnAccountIdPlayer2.takeIf { it.isNotBlank() }
            )
        }
        val intent = Intent(this, StreamActivity::class.java).apply {
            putExtra(StreamActivity.EXTRA_CONNECT_INFO, connectInfo)
            putExtra(StreamActivity.EXTRA_CLOUDPAD_WAIT_OVERLAY, true)
            putExtra(StreamActivity.EXTRA_CLOUDPAD_CONSOLE_NAME, host.name ?: if (host.isPS5) "PlayStation 5" else "PlayStation 4")
            putExtra(StreamActivity.EXTRA_CLOUDPAD_CONSOLE_KIND, if (host.isPS5) "ps5" else "ps4")
            putExtra(StreamActivity.EXTRA_CLOUDPAD_CONSOLE_STANDBY, wasStandby)
        }
        // a quick launch (a game picked: its art is the connect scene's backdrop) plays the PS5 launch transition out of
        // the game's tile, as a cloud launch does. A plain console connect (and Android 12 and older) fades the scene in
        // over Home's frame (it popped in). The TV too (Android 14: the shader runs there)
        val quick = com.metallic.chiaki.cloudpadui.ui.QuickLaunchStage.game != null
        if (cloudLaunchOpening) return
        cloudLaunchOpening = true
        lifecycleScope.launch {
            val upright = com.metallic.chiaki.cloudpadui.ui.PhoneUi.upright(this@CloudPadHomeActivity)
            com.metallic.chiaki.cloudpadui.ui.LaunchOrigin.put(
                if (upright) null else captureLaunchFrom(ripple = quick && (com.metallic.chiaki.cloudpadui.ui.Ps5LaunchRipple.supported ||
                    com.metallic.chiaki.cloudpadui.data.DebugFlags.glLaunchRipple)))
            startActivity(intent)
            @Suppress("DEPRECATION")
            if (upright) overridePendingTransition(com.pylux.stream.R.anim.cloud_launch_fade_in, 0) else noStreamWindowAnimation()
        }
    }

    /**
     * The stream screen opens with no window animation: the connect scene is the app's own drawing, so nothing shows of
     * it anyway, and while a window animates Android ignores its display-mode request (animations run at the display's
     * default rate). On the Mi TV that dropped it to 59.94 Hz for the ~0.85 s animation between Home's 60.000 Hz and the
     * stream's, a re-sync each way.
     */
    private fun noStreamWindowAnimation() {
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }
}

private fun DisplayHost.stableUiId(): String = id ?: "${name.orEmpty()}|$host"
/** Key for a console's installed games: its registered MAC (never changes), else its PSN device id, else the UI id. */
private fun DisplayHost.gamesKey(): String =
    registeredHost?.serverMac?.toString() ?: consoleDuid()?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: stableUiId()
private fun DisplayHost.consoleDuid(): String? = when (this) {
    is PsnDisplayHost -> duid
    is DiscoveredDisplayHost -> psnDuid
    else -> null
}

private fun List<DisplayHost>.toUiConsoles(transitions: Map<String, HostTransitionState>): List<Console> =
    mapIndexed { index, host ->
        val transition = transitions[host.id]
        val (status, label) = when {
            transition == HostTransitionState.WAKING -> "connecting" to "Waking console"
            transition == HostTransitionState.CONFIRMED_ON_WAITING -> "connecting" to "Console on · preparing"
            host is DiscoveredDisplayHost && host.discoveredHost.state == DiscoveryHost.State.STANDBY -> "standby" to "Rest mode"
            // PSN has no power state (libchiaki-core neither): all that's known is it didn't answer on this network
            host is PsnDisplayHost && host.confirmedOffline -> "off" to "Not on this network"
            host is RegisteredDisplayHost -> "off" to "Offline"
            host is PsnDisplayHost -> "connecting" to "Remote console"
            host is ManualDisplayHost -> "ready" to "Manual console"
            else -> "ready" to "Ready"
        }
        Console(
            id = host.stableUiId(),
            kind = if (host.isPS5) "ps5" else "ps4",
            status = status,
            label = label,
            type = if (host.isPS5) "PS5" else "PS4",
            name = host.name ?: if (host.isPS5) "PlayStation 5" else "PlayStation 4",
            go = if (status == "standby") "Wake and connect" else "Connect",
            linked = host.registeredHost != null,
            // one PS blue for every console: the mockup's colour per list position (blue, orange, steel, purple) meant
            // nothing, and Home took the last console's (purple on the 4th)
            amb = 0xFF2A6BFF
        )
    }

/** The whole UI is designed against this logical width (the mockup's), then the app overrides the display
 *  density so that width always fills the screen. Result: identical element sizes on any TV (1080p or 4K),
 *  independent of the device's own dp density. */


@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun App(
    consoles: List<Console>,
    consoleGames: Map<String, List<Game>>,
    cloudGames: List<com.metallic.chiaki.cloudplay.model.CloudGame>,
    cloudLastPlayed: Map<String, Long>,
    controllers: List<ControllerUi>,
    psnAvatarUrl: String,
    onConsoleConnect: (String) -> Unit,
    onConsoleWake: (String) -> Unit,
    onConsoleRemove: (String) -> Unit,
    onCloudLaunch: (com.metallic.chiaki.cloudplay.model.CloudGame, com.metallic.chiaki.cloudpadui.ui.LaunchTarget) -> Unit
) {
    CloudPadTheme {
        Surface(
            modifier = Modifier.fillMaxSize(),
            colors = SurfaceDefaults.colors(containerColor = Palette.Page)
        ) {
            com.metallic.chiaki.cloudpadui.ui.DesignScale {
                // Debug "Release end card": while it's up, any button takes it down (and goes no further)
                androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().onPreviewKeyEvent { e ->
                    if (!com.metallic.chiaki.cloudpadui.ui.ReleaseCard.active) false
                    else { if (e.nativeKeyEvent.action == android.view.KeyEvent.ACTION_UP) com.metallic.chiaki.cloudpadui.ui.ReleaseCard.dismiss(); true }
                }) {
                    HomeScreen(consoles, consoleGames, cloudGames, cloudLastPlayed, controllers, psnAvatarUrl, onConsoleConnect,
                        onConsoleWake = onConsoleWake, onConsoleRemove = onConsoleRemove, onCloudLaunch = onCloudLaunch)
                    // controller connected / headphones / low battery cards, top right
                    com.metallic.chiaki.cloudpadui.ui.NoticeHost(Modifier.align(androidx.compose.ui.Alignment.TopEnd))
                    // a cloud stream just closed (Debug "Preview: cloud close dissolve"): its last frame dissolves into Home
                    com.metallic.chiaki.cloudpadui.ui.PhoneWaveScale { com.metallic.chiaki.cloudpadui.ui.CloseDissolveOverlay() }
                    // Debug "Release end card": the logo and name over the sunk wave
                    com.metallic.chiaki.cloudpadui.ui.ReleaseCardOverlay()
                    // a TV closing the waiting screen: its last frame fades out over Home
                    com.metallic.chiaki.cloudpadui.ui.SceneFadeOverlay()
                }
            }
        }
    }
}
