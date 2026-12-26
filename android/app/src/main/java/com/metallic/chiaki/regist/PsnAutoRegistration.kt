// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.regist

import android.content.Context
import android.util.Log
import com.metallic.chiaki.common.*
import com.metallic.chiaki.lib.*
import com.pylux.stream.R
import io.reactivex.android.schedulers.AndroidSchedulers
import io.reactivex.schedulers.Schedulers

/**
 * Performs PSN auto-registration via holepunch.
 * Runs on a background thread, reports progress via [onStatus] and result via [onSuccess]/[onError].
 * All callbacks are invoked on the main thread.
 *
 * Mimics the Qt app's autoRegister() flow.
 */
class PsnAutoRegistration(
	private val context: Context,
	private val duid: String,
	private val hostName: String,
	private val isPS5: Boolean,
	private val onStatus: (String) -> Unit,
	private val onSuccess: (String) -> Unit,  // nickname
	private val onError: (String) -> Unit
)
{
	companion object
	{
		private const val TAG = "PsnAutoRegistration"
		private const val CHIAKI_SESSION_AUTH_SIZE = 0x10
		private const val CHIAKI_KEY_SIZE = 0x10
	}

	/** Guards the two below. Whoever takes one out of here is the one who closes it: Cancel and the linking thread both did,
	 *  at once, which froze the screen for seconds and then crashed the app. */
	private val lock = Any()
	private var session: Session? = null
	private var holepunchSession: HolepunchSession? = null
	@Volatile private var cancelled = false
	@Volatile private var registered = false

	fun start()
	{
		Thread {
			try
			{
				val prefs = Preferences(context)
				if(!prefs.hasPsnRemotePlayTokens)
				{
					postError(context.getString(R.string.remote_play_auto_regist_no_tokens))
					return@Thread
				}

				// the console's registration request carries it: without one it can only refuse
				if(prefs.psnAccountId.isBlank())
				{
					postError(context.getString(R.string.remote_play_auto_regist_no_account_id))
					return@Thread
				}

				Log.i(TAG, "Starting PSN registration for $hostName (duid=${com.metallic.chiaki.common.LogRedact.id(duid)})")

				val tokenManager = PsnTokenManager(prefs)
				val token = tokenManager.getValidToken()
				if(token == null)
				{
					postError(context.getString(R.string.remote_play_auto_regist_invalid_token))
					return@Thread
				}
				if(cancelled) return@Thread

				// Step 1: Initialize holepunch session
				postStatus(context.getString(R.string.remote_play_auto_regist_initializing))
				val hpSession = HolepunchSession(token)
				synchronized(lock) { holepunchSession = hpSession }
				if(cancelled) { cleanup(); return@Thread }

				// Step 2: UPnP (non-fatal)
				postStatus(context.getString(R.string.remote_play_auto_regist_discovering_network))
				val upnpErr = hpSession.upnpDiscover()
				if(!upnpErr.isSuccess)
					Log.w(TAG, "UPnP discover failed (non-fatal): $upnpErr")
				if(cancelled) { cleanup(); return@Thread }

				// Step 3: Create session
				postStatus(context.getString(R.string.remote_play_auto_regist_connecting_psn))
				val createErr = hpSession.create()
				if(!createErr.isSuccess)
				{
					val message = failure(R.string.remote_play_auto_regist_create_session_failed, hpSession, createErr)
					cleanup()
					postError(message)
					return@Thread
				}
				if(cancelled) { cleanup(); return@Thread }

				// Step 4: Create offer
				postStatus(context.getString(R.string.remote_play_auto_regist_setting_up_connection))
				val offerErr = hpSession.createOffer()
				if(!offerErr.isSuccess)
				{
					val message = failure(R.string.remote_play_auto_regist_create_offer_failed, hpSession, offerErr)
					cleanup()
					postError(message)
					return@Thread
				}
				if(cancelled) { cleanup(); return@Thread }

				// Step 5: Start for console
				postStatus(context.getString(R.string.remote_play_auto_regist_contacting_host, hostName))
				val duidBytes = hexStringToBytes(duid)
				val consoleType = if(isPS5) HolepunchConsoleType.PS5 else HolepunchConsoleType.PS4
				val startErr = hpSession.start(duidBytes, consoleType)
				if(!startErr.isSuccess)
				{
					val message = failure(R.string.remote_play_auto_regist_console_not_responding, hpSession, startErr)
					cleanup()
					postError(message)
					return@Thread
				}
				if(cancelled) { cleanup(); return@Thread }

				// Step 6: Punch hole
				postStatus(context.getString(R.string.remote_play_auto_regist_establishing_connection))
				val punchErr = hpSession.punchHole(HolepunchPortType.CTRL)
				if(!punchErr.isSuccess)
				{
					val message = failure(R.string.remote_play_auto_regist_establish_connection_failed, hpSession, punchErr)
					cleanup()
					postError(message)
					return@Thread
				}
				if(cancelled) { cleanup(); return@Thread }

				// Step 7: Create native session with auto_regist
				postStatus(context.getString(R.string.remote_play_auto_regist_registering_status, hostName))
				val connectInfo = ConnectInfo(
					ps5 = isPS5,
					host = "",
					registKey = ByteArray(CHIAKI_SESSION_AUTH_SIZE),
					morning = ByteArray(CHIAKI_KEY_SIZE),
					videoProfile = prefs.videoProfile,
					adaptiveFramePacingEnabled = prefs.adaptiveFramePacingEnabled,
					duid = duid,
					psnToken = token,
					psnAccountId = prefs.psnAccountId,
					holepunchSessionPtr = hpSession.getPtr(),
					autoRegist = true
				)

				// the session owns the connection from here, and frees it too if it can't be made
				synchronized(lock) { holepunchSession = null }
				if(cancelled) { hpSession.fini(); return@Thread }
				val nativeSession = Session(connectInfo, LogManager(context).createNewFile().file.absolutePath, prefs.logVerbose)
				nativeSession.eventCallback = { event ->
					Log.i(TAG, "Session event: ${event.javaClass.simpleName}")
					when(event)
					{
						is AutoRegistEvent -> if(!cancelled)
						{
							Log.i(TAG, "Registration succeeded for ${event.host.serverNickname}")
							registered = true
							val registeredHost = RegisteredHost(event.host)
							Preferences(context).setPsnDuid(registeredHost.serverMac.value, duid)
							// saved to the end even if the screen closes meanwhile: the console has linked this device already
							getDatabase(context).saveLinked(registeredHost)
								.subscribeOn(Schedulers.io())
								.observeOn(AndroidSchedulers.mainThread())
								.subscribe({
									Log.i(TAG, "Registered host saved to database")
									postSuccess(event.host.serverNickname)
								}, { error ->
									Log.e(TAG, "Failed to save registered host", error)
									postError(context.getString(R.string.remote_play_auto_regist_save_failed))
								})
						}
						is QuitEvent ->
						{
							// it ended without registering, whatever the reason says: never leave the screen waiting
							if(!registered)
								postError(context.getString(R.string.remote_play_auto_regist_failed_format, event.reasonString ?: event.reason.toString()))
						}
						else -> {}
					}
				}
				val kept = synchronized(lock) {
					if(cancelled) false
					else { session = nativeSession; nativeSession.start(); true }
				}
				// cancelled while it was made: told to stop first, its thread ends at once and can be joined as usual
				if(!kept) { nativeSession.stop(); nativeSession.start(); nativeSession.dispose() }
			}
			catch(e: CreateError)
			{
				Log.e(TAG, "Failed to create session", e)
				cleanup()
				postError(context.getString(R.string.remote_play_auto_regist_create_session_exception))
			}
			catch(e: Exception)
			{
				Log.e(TAG, "Registration failed", e)
				cleanup()
				postError(context.getString(R.string.remote_play_auto_regist_failed_format, e.message ?: "null"))
			}
		}.start()
	}

	/** Ends it, whatever step it is at, and returns at once: closing the connection takes PSN a few seconds. While the steps
	 *  run they are only told to stop, and their own thread closes it. Main thread; nothing is reported afterwards. */
	fun cancel()
	{
		val running = synchronized(lock) {
			cancelled = true
			holepunchSession?.cancel(true)
			session.also { session = null }
		} ?: return
		Thread({ running.stop(); running.dispose() }, "PsnRegistClose").start()
	}

	/** The linking thread's: closes the connection, unless a session has it by now. */
	private fun cleanup()
	{
		val connection = synchronized(lock) { holepunchSession.also { holepunchSession = null } }
		connection?.fini()
	}

	/** On the main thread, unless it was cancelled meanwhile: a late message landed on the next console's linking. */
	private fun post(report: () -> Unit)
	{
		android.os.Handler(android.os.Looper.getMainLooper()).post { if(!cancelled) report() }
	}

	private fun postStatus(msg: String) = post { onStatus(msg) }

	private fun postSuccess(nickname: String) = post { onSuccess(nickname) }

	/** The step's message plus the real reason: read before cleanup(), which frees the session holding it. */
	private fun failure(message: Int, session: HolepunchSession, error: ErrorCode): String =
		"${context.getString(message)} (${session.lastError.ifBlank { error.toString() }})"

	private fun postError(msg: String) = post { onError(msg) }

	private fun hexStringToBytes(hex: String): ByteArray
	{
		val len = hex.length / 2
		val result = ByteArray(len)
		for(i in 0 until len)
			result[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
		return result
	}
}


/**
 * Debug: only the part of PSN registration that needs no console: signed in, the push connection (its certificate) and a
 * session on PSN, which is removed again. Works on any account, whatever consoles it has.
 */
object PsnConnectionTest
{
	fun run(context: Context, onResult: (Boolean, String) -> Unit)
	{
		Thread {
			val (ok, detail) = runCatching {
				val prefs = Preferences(context)
				val token = if(prefs.hasPsnRemotePlayTokens) PsnTokenManager(prefs).getValidToken() else null
				if(token == null) false to "Not signed in to PSN for Remote Play"
				else
				{
					val session = HolepunchSession(token)
					try
					{
						val err = session.create()
						err.isSuccess to (if(err.isSuccess) "Push connection and session created" else err.toString())
					}
					finally { session.fini() }
				}
			}.getOrElse { false to (it.message ?: it.toString()) }
			Log.w("PsnConnectionTest", "ok=$ok $detail")
			onResult(ok, detail)
		}.start()
	}
}
