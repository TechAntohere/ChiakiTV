// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.dualsense

import android.annotation.SuppressLint
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import androidx.annotation.RequiresApi
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Method
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RequiresApi(Build.VERSION_CODES.P)
class DualSenseBtHidBridge(context: Context)
{
    companion object
    {
        private const val TAG = "DualSenseBtHidBridge"
        private const val TAG_DIRECT = "DSBtDirectSend"
        private const val LOG_LIMIT = 400
        private const val REPORT_TYPE_INPUT_FALLBACK: Byte = 1
        private const val REPORT_TYPE_OUTPUT_FALLBACK: Byte = 2
        private const val REPORT_TYPE_FEATURE_FALLBACK: Byte = 3
        private const val HID_HOST_PROFILE = 4
        private const val ACTION_HANDSHAKE_FALLBACK = "android.bluetooth.input.profile.action.HANDSHAKE"
        private const val ACTION_REPORT_FALLBACK = "android.bluetooth.input.profile.action.REPORT"
        private const val EXTRA_REPORT_FALLBACK = "android.bluetooth.BluetoothHidHost.extra.REPORT"
        private const val EXTRA_REPORT_ID_FALLBACK = "android.bluetooth.BluetoothHidHost.extra.REPORT_ID"
        private const val EXTRA_REPORT_TYPE_FALLBACK = "android.bluetooth.BluetoothHidHost.extra.REPORT_TYPE"
        private const val EXTRA_STATUS_FALLBACK = "android.bluetooth.BluetoothHidHost.extra.STATUS"
        private const val EXTRA_REPORT_LEGACY = "android.bluetooth.BluetoothInputDevice.extra.REPORT"
        private const val EXTRA_REPORT_ID_LEGACY = "android.bluetooth.BluetoothInputDevice.extra.REPORT_ID"
        private const val EXTRA_REPORT_TYPE_LEGACY = "android.bluetooth.BluetoothInputDevice.extra.REPORT_TYPE"
        private val HEX_DIGITS = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'A', 'B', 'C', 'D', 'E', 'F')
        private val INPUT_DEVICE_BLUETOOTH_ADDRESS_REGEX = Regex("bluetoothAddress=([0-9A-Fa-f:]{17})")
    }

    enum class OutputTransportMode(val transportName: String)
    {
        AUTO("auto"),
        SEND_DATA_RAW("sendData(raw)"),
        SEND_DATA_HEX("sendData"),
        SET_REPORT_RAW("setReport(raw)"),
        SET_REPORT_HEX("setReport");

        fun isAuto(): Boolean = this == AUTO
    }

    data class Status(
        val hiddenApiReady: Boolean,
        val proxyReady: Boolean,
        val permissionGranted: Boolean,
        val connectedDeviceName: String?,
        val connectedDeviceCount: Int,
        val setReportReady: Boolean,
        val sendDataReady: Boolean,
        val getReportReady: Boolean,
        val featureReportReady: Boolean,
        val lastSendStatus: String?,
        val lastError: String?,
        val logText: String,
    )

    data class TransportDiagnostics(
        val selectedDeviceName: String?,
        val selectedDeviceAddress: String?,
        val connectedDeviceCount: Int,
        val cachedTransportMode: String?,
        val sendDataRawReady: Boolean,
        val sendDataHexReady: Boolean,
        val setReportRawReady: Boolean,
        val setReportHexReady: Boolean,
        val getReportReady: Boolean,
        val sendDataRawSignature: String?,
        val sendDataHexSignature: String?,
        val setReportRawSignature: String?,
        val setReportHexSignature: String?,
        val getReportSignature: String?,
    )

    data class SendResult(
        val success: Boolean,
        val transport: String,
        val message: String,
    )

    data class ReportResult(
        val success: Boolean,
        val reportId: Int,
        val reportType: Int,
        val report: ByteArray?,
        val message: String,
    )

    private data class AttemptResult(
        val mode: OutputTransportMode,
        val transport: String,
        val success: Boolean,
        val message: String,
    )

    private data class PendingReport(
        val reportType: Int,
        val reportId: Int,
        val latch: CountDownLatch,
        val result: AtomicReference<ByteArray?>,
        /** controller the request went to: every bridge in the app receives every pad's report broadcast */
        val address: String? = null,
    )

    private data class PendingHandshake(
        val latch: CountDownLatch,
        val status: AtomicReference<Int?>,
    )

    fun interface ReportListener
    {
        fun onReport(reportType: Int, reportId: Int, report: ByteArray)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var hidDispatchThread: android.os.HandlerThread? = null
    private var hidHandler: Handler? = null

    private fun getHidHandler(): Handler {
        var handler = hidHandler
        if (handler == null) {
            val thread = android.os.HandlerThread("DualSenseHidDispatch").apply { start() }
            hidDispatchThread = thread
            handler = Handler(thread.looper)
            hidHandler = handler
        }
        return handler
    }
    private val logLines = ArrayDeque<String>()
    private val fullLogBuilder = StringBuilder()
    private val logStartMs = SystemClock.elapsedRealtime()
    private val hexCharBuffer = ThreadLocal<CharArray>()
    private var statusListener: (() -> Unit)? = null
    private var profileProxy: BluetoothProfile? = null
    private var proxyRequested = false
    private var connectedDevices: List<BluetoothDevice> = emptyList()
    private var selectedDevice: BluetoothDevice? = null
    /** A DualSense is connected and selected: a failed request means it didn't answer, not that there is none. */
    val hasSelectedDevice: Boolean get() = selectedDevice != null && profileProxy != null
    private var hiddenApiReady = false
    private var hidHostClass: Class<*>? = null
    private var setReportMethod: Method? = null
    private var sendDataMethod: Method? = null
    private var setReportBytesMethod: Method? = null
    private var sendDataBytesMethod: Method? = null
    private var getReportMethod: Method? = null
    private var reportTypeInput: Byte = REPORT_TYPE_INPUT_FALLBACK
    private var reportTypeOutput: Byte = REPORT_TYPE_OUTPUT_FALLBACK
    private var reportTypeFeature: Byte = REPORT_TYPE_FEATURE_FALLBACK
    private var actionHandshake: String = ACTION_HANDSHAKE_FALLBACK
    private var actionReport: String = ACTION_REPORT_FALLBACK
    private var extraReport: String = EXTRA_REPORT_FALLBACK
    private var extraReportId: String = EXTRA_REPORT_ID_FALLBACK
    private var extraReportType: String = EXTRA_REPORT_TYPE_FALLBACK
    private var extraStatus: String = EXTRA_STATUS_FALLBACK
    private var reportReceiverRegistered = false
    private var cachedTransportMode: OutputTransportMode? = null
    private var lastSendStatus: String? = null
    private var lastError: String? = null
    @Volatile private var isClosed = false
    private val pendingReports = ArrayList<PendingReport>()
    private val pendingHandshakes = ArrayList<PendingHandshake>()
    private val reportListeners = ArrayList<ReportListener>()

    private val bluetoothAdapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()

    private val reportReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?)
        {
            if(intent == null)
                return
            if(intent.action == actionHandshake)
            {
                val status = intent.hiddenIntExtra(extraStatus, -1)
                    .takeIf { it >= 0 }
                    ?: intent.hiddenIntExtra(EXTRA_STATUS_FALLBACK, -1)
                handleIncomingHandshake(status)
                return
            }
            if(intent.action != actionReport)
                return
            val reportBytes = intent.getByteArrayExtra(extraReport)
                ?: intent.getByteArrayExtra(EXTRA_REPORT_FALLBACK)
                ?: intent.getByteArrayExtra(EXTRA_REPORT_LEGACY)
                ?: return
            val reportId = intent.hiddenIntExtra(extraReportId, -1)
                .takeIf { it >= 0 }
                ?: intent.hiddenIntExtra(EXTRA_REPORT_ID_FALLBACK, -1).takeIf { it >= 0 }
                ?: intent.hiddenIntExtra(EXTRA_REPORT_ID_LEGACY, -1)
            val reportType = intent.hiddenIntExtra(extraReportType, -1)
                .takeIf { it >= 0 }
                ?: intent.hiddenIntExtra(EXTRA_REPORT_TYPE_FALLBACK, -1).takeIf { it >= 0 }
                ?: intent.hiddenIntExtra(EXTRA_REPORT_TYPE_LEGACY, -1)
            @Suppress("DEPRECATION")
            val fromAddress = runCatching {
                intent.getParcelableExtra<android.bluetooth.BluetoothDevice>(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)?.address
            }.getOrNull()
            handleIncomingReport(reportType, reportId, reportBytes, fromAddress)
        }
    }

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile)
        {
            if(profile != HID_HOST_PROFILE)
                return
            profileProxy = proxy
            proxyRequested = false
            appendLog("HID_HOST proxy ready: ${proxy.javaClass.name}")
            resolveHiddenMembers(proxy)
            refreshConnectedDevices()
            notifyStatusChanged()
        }

        override fun onServiceDisconnected(profile: Int)
        {
            if(profile != HID_HOST_PROFILE)
                return
            appendLog("HID_HOST proxy disconnected")
            resetProxyState()
            notifyStatusChanged()
        }
    }

    fun setStatusListener(listener: (() -> Unit)?)
    {
        statusListener = listener
    }

    fun start()
    {
        refresh()
    }

    fun close()
    {
        isClosed = true
        unregisterReportReceiver()
        val proxy = profileProxy
        if(proxy != null)
            bluetoothAdapter?.closeProfileProxy(HID_HOST_PROFILE, proxy)
        resetProxyState()
        hidDispatchThread?.quitSafely()
        hidDispatchThread = null
        hidHandler = null
    }

    fun appendDebugLog(message: String, notify: Boolean = true)
    {
        appendLog(message)
        if(notify)
            notifyStatusChanged()
    }

    fun getStatus(permissionGranted: Boolean): Status
    {
        val previewLog = snapshotPreviewLog()
        return Status(
            hiddenApiReady = hiddenApiReady,
            proxyReady = profileProxy != null,
            permissionGranted = permissionGranted,
            connectedDeviceName = selectedDevice?.displayName(),
            connectedDeviceCount = connectedDevices.size,
            setReportReady = setReportMethod != null || setReportBytesMethod != null,
            sendDataReady = sendDataMethod != null || sendDataBytesMethod != null,
            getReportReady = getReportMethod != null,
            featureReportReady = getReportMethod != null && (setReportMethod != null || setReportBytesMethod != null),
            lastSendStatus = lastSendStatus,
            lastError = lastError,
            logText = previewLog,
        )
    }

    fun getFullLogText(): String = snapshotFullLog()

    fun getSelectedDevice(): BluetoothDevice? = selectedDevice

    fun addReportListener(listener: ReportListener): Closeable
    {
        registerReportReceiver()
        synchronized(reportListeners) {
            reportListeners += listener
        }
        return Closeable {
            synchronized(reportListeners) {
                reportListeners.remove(listener)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun getTransportDiagnostics(): TransportDiagnostics
    {
        val device = selectedDevice
        return TransportDiagnostics(
            selectedDeviceName = device?.displayName(),
            selectedDeviceAddress = runCatching { device?.address }.getOrNull(),
            connectedDeviceCount = connectedDevices.size,
            cachedTransportMode = cachedTransportMode?.transportName,
            sendDataRawReady = sendDataBytesMethod != null,
            sendDataHexReady = sendDataMethod != null,
            setReportRawReady = setReportBytesMethod != null,
            setReportHexReady = setReportMethod != null,
            getReportReady = getReportMethod != null,
            sendDataRawSignature = sendDataBytesMethod?.let { methodSignature(it) },
            sendDataHexSignature = sendDataMethod?.let { methodSignature(it) },
            setReportRawSignature = setReportBytesMethod?.let { methodSignature(it) },
            setReportHexSignature = setReportMethod?.let { methodSignature(it) },
            getReportSignature = getReportMethod?.let { methodSignature(it) },
        )
    }

    fun requestFeatureReport(reportId: Int, bufferSize: Int = 63, timeoutMs: Long = 900L): ReportResult
    {
        return requestReport(reportTypeFeature, reportId, bufferSize, timeoutMs)
    }

    fun requestInputReport(reportId: Int = 0x31, bufferSize: Int = 77, timeoutMs: Long = 500L): ReportResult
    {
        return requestReport(reportTypeInput, reportId, bufferSize, timeoutMs)
    }

    @SuppressLint("MissingPermission")
    fun sendFeatureReport(reportBytes: ByteArray): SendResult
    {
        if(isClosed) return failedResult("Bridge is closed")
        refreshConnectedDevices(logChanges = false)
        val proxy = profileProxy ?: return failedResult("HID host proxy is not ready")
        val device = selectedDevice ?: return failedResult("No connected DualSense-like HID device found")
        val reportId = reportBytes.firstOrNull()?.toInt()?.and(0xFF) ?: -1
        registerReportReceiver()
        appendLog("Prepared ${reportBytes.size} feature bytes for report 0x${"%02X".format(reportId)}: ${reportBytes.previewHex(12)}")

        setReportMethod?.let { method ->
            sendFeatureReportAttempt("setReport(feature)") {
                method.invoke(proxy, device, reportTypeArgument(method, reportTypeFeature), reportBytes.toAsciiHex()) as? Boolean ?: false
            }?.let { return it }
        }

        setReportBytesMethod?.let { method ->
            sendFeatureReportAttempt("setReport(feature raw)") {
                method.invoke(proxy, device, reportTypeArgument(method, reportTypeFeature), reportBytes) as? Boolean ?: false
            }?.let { return it }
        }

        return failedResult(lastError ?: "No working HID feature setReport method was available")
    }

    private fun sendFeatureReportAttempt(name: String, action: () -> Boolean): SendResult?
    {
        val pending = PendingHandshake(CountDownLatch(1), AtomicReference(null))
        synchronized(pendingHandshakes) {
            pendingHandshakes += pending
        }
        val attempt = runTransportAttempt(name) { action() }
        if(!attempt.success)
        {
            synchronized(pendingHandshakes) {
                pendingHandshakes.remove(pending)
            }
            return null
        }

        val observedHandshake = pending.latch.await(120L, TimeUnit.MILLISECONDS)
        synchronized(pendingHandshakes) {
            pendingHandshakes.remove(pending)
        }
        val status = pending.status.get()
        if(observedHandshake && status != null)
        {
            appendLog("$name handshake status=$status")
            if(status != 0)
            {
                lastError = "$name rejected by HID handshake status=$status"
                appendLog(lastError!!)
                return null
            }
        }
        else
        {
            appendLog("$name accepted; no HID handshake observed")
        }
        return SendResult(true, attempt.transport, attempt.message)
    }

    fun hasTransportMode(mode: OutputTransportMode): Boolean
    {
        return when(mode)
        {
            OutputTransportMode.AUTO -> true
            OutputTransportMode.SEND_DATA_RAW -> sendDataBytesMethod != null
            OutputTransportMode.SEND_DATA_HEX -> sendDataMethod != null
            OutputTransportMode.SET_REPORT_RAW -> setReportBytesMethod != null
            OutputTransportMode.SET_REPORT_HEX -> setReportMethod != null
        }
    }

    fun resolveBestAvailableTransport(vararg preferredModes: OutputTransportMode): OutputTransportMode
    {
        cachedTransportMode?.takeIf { preferredModes.contains(it) && hasTransportMode(it) }?.let { return it }
        preferredModes.firstOrNull { hasTransportMode(it) }?.let { return it }
        return OutputTransportMode.AUTO
    }

    @SuppressLint("MissingPermission")
    fun refresh()
    {
        if(Build.VERSION.SDK_INT < Build.VERSION_CODES.P)
        {
            lastError = "Android 9 or newer is required for this experimental path"
            appendLog(lastError!!)
            notifyStatusChanged()
            return
        }

        val adapter = bluetoothAdapter
        if(adapter == null)
        {
            lastError = "Bluetooth adapter unavailable"
            appendLog(lastError!!)
            notifyStatusChanged()
            return
        }

        hiddenApiReady = initHiddenApiBypass()
        if(profileProxy == null)
        {
            if(proxyRequested)
            {
                appendLog("Still waiting for HID_HOST proxy")
                notifyStatusChanged()
                return
            }
            proxyRequested = true
            val ok = runCatching {
                adapter.getProfileProxy(appContext, serviceListener, HID_HOST_PROFILE)
            }.getOrElse { throwable ->
                proxyRequested = false
                lastError = throwable.rootMessage()
                appendLog("getProfileProxy(HID_HOST) failed: ${lastError}")
                false
            }
            if(ok)
            {
                appendLog("Requested HID_HOST proxy")
            }
            else if(lastError == null)
            {
                proxyRequested = false
                lastError = "getProfileProxy(HID_HOST) returned false"
                appendLog(lastError!!)
            }
            notifyStatusChanged()
            return
        }

        resolveHiddenMembers(profileProxy!!)
        refreshConnectedDevices()
        notifyStatusChanged()
    }

    @SuppressLint("MissingPermission")
    private fun requestReport(reportType: Byte, reportId: Int, bufferSize: Int, timeoutMs: Long): ReportResult
    {
        if(isClosed)
            return ReportResult(false, reportId, reportType.toInt() and 0xFF, null, "Bridge is closed")
        refreshConnectedDevices(logChanges = false)
        val proxy = profileProxy ?: return ReportResult(false, reportId, reportType.toInt() and 0xFF, null, "HID host proxy is not ready")
        val device = selectedDevice ?: return ReportResult(false, reportId, reportType.toInt() and 0xFF, null, "No connected DualSense-like HID device found")
        val method = getReportMethod ?: return ReportResult(false, reportId, reportType.toInt() and 0xFF, null, "BluetoothHidHost.getReport unavailable")
        registerReportReceiver()

        val pending = PendingReport(reportType.toInt() and 0xFF, reportId and 0xFF, CountDownLatch(1), AtomicReference(null),
            runCatching { device.address }.getOrNull())
        synchronized(pendingReports) {
            pendingReports += pending
        }

        val accepted = runCatching {
            method.invoke(proxy, device, reportTypeArgument(method, reportType), reportIdArgument(method, reportId), bufferSize) as? Boolean ?: false
        }.getOrElse { throwable ->
            synchronized(pendingReports) {
                pendingReports.remove(pending)
            }
            lastError = throwable.rootMessage()
            appendLog("getReport(0x${"%02X".format(reportId)}) failed: $lastError")
            return ReportResult(false, reportId, reportType.toInt() and 0xFF, null, lastError ?: "getReport failed")
        }

        if(!accepted)
        {
            synchronized(pendingReports) {
                pendingReports.remove(pending)
            }
            appendLog("getReport(0x${"%02X".format(reportId)}) returned false")
            return ReportResult(false, reportId, reportType.toInt() and 0xFF, null, "getReport returned false")
        }

        val delivered = pending.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        synchronized(pendingReports) {
            pendingReports.remove(pending)
        }
        val report = pending.result.get()
        return if(delivered && report != null)
        {
            appendLog("Received report 0x${"%02X".format(reportId)}: ${report.previewHex(16)}")
            ReportResult(true, reportId, reportType.toInt() and 0xFF, report, "received ${report.size} bytes")
        }
        else
        {
            appendLog("Timed out waiting for report 0x${"%02X".format(reportId)}")
            ReportResult(false, reportId, reportType.toInt() and 0xFF, null, "Timed out waiting for report")
        }
    }

    @SuppressLint("MissingPermission")
    fun sendOutputReport(
        reportBytes: ByteArray,
        streaming: Boolean = false,
        preferInterrupt: Boolean? = null,
        transportMode: OutputTransportMode = OutputTransportMode.AUTO,
    ): SendResult
    {
        if(isClosed) return failedResult("Bridge is closed", notify = false)
        @Suppress("NAME_SHADOWING") val reportBytes = DualSenseBtReportBuilder.forSending(reportBytes)
        if(!streaming || selectedDevice == null)
            refreshConnectedDevices(logChanges = !streaming)
        val proxy = profileProxy ?: return failedResult("HID host proxy is not ready", notify = !streaming)
        val device = selectedDevice ?: return failedResult("No connected DualSense-like HID device found", notify = !streaming)
        val reportId = reportBytes.firstOrNull()?.toInt()?.and(0xFF) ?: -1

        if(!streaming)
            appendLog("Prepared ${reportBytes.size} report bytes for report 0x${"%02X".format(reportId)}: ${reportBytes.previewHex(12)}")

        var payload: String? = null
        val payloadProvider = {
            payload ?: reportBytes.toAsciiHex().also { payload = it }
        }

        val attempts = mutableListOf<AttemptResult>()
        val orderedAttempts = resolveOrderedAttempts(
            proxy = proxy,
            device = device,
            reportBytes = reportBytes,
            payloadProvider = payloadProvider,
            streaming = streaming,
            reportId = reportId,
            preferInterrupt = preferInterrupt,
            transportMode = transportMode,
        )

        for(resolveAttempt in orderedAttempts)
        {
            val attempt = resolveAttempt()
            if(attempt != null)
            {
                attempts += attempt
                successfulResult(device, attempt, streaming)?.let { result ->
                    for(other in mirrorTargets(device))
                        runCatching { runFastTransportAttempt(proxy, other, reportBytes, attempt.mode) }
                    return result
                }
            }
        }

        if(attempts.isEmpty())
            return failedResult("No working HID output method was available", notify = !streaming)

        if(!streaming)
            notifyStatusChanged()
        return failedResult(lastError ?: attempts.last().message, notify = !streaming)
    }

    @SuppressLint("MissingPermission")
    fun sendOutputReportFast(
        reportBytes: ByteArray,
        transportMode: OutputTransportMode,
    ): Boolean
    {
        if(isClosed)
            return false
        @Suppress("NAME_SHADOWING") val reportBytes = DualSenseBtReportBuilder.forSending(reportBytes)

        val mode = if(transportMode.isAuto()) {
            cachedTransportMode?.takeIf { hasTransportMode(it) } ?: resolveBestAvailableTransport(
                OutputTransportMode.SEND_DATA_RAW,
                OutputTransportMode.SET_REPORT_RAW,
                OutputTransportMode.SEND_DATA_HEX,
                OutputTransportMode.SET_REPORT_HEX,
            )
        } else {
            transportMode
        }

        val proxy = profileProxy ?: return false
        val device = selectedDevice ?: run {
            refreshConnectedDevices(logChanges = false)
            selectedDevice
        } ?: return false

        val ok = runFastTransportAttempt(proxy, device, reportBytes, mode)
        for(other in mirrorTargets(device))
            runCatching { runFastTransportAttempt(proxy, other, reportBytes, mode) }
        return ok
    }

    private fun resolveOrderedAttempts(
        proxy: BluetoothProfile,
        device: BluetoothDevice,
        reportBytes: ByteArray,
        payloadProvider: () -> String,
        streaming: Boolean,
        reportId: Int,
        preferInterrupt: Boolean?,
        transportMode: OutputTransportMode,
    ): List<() -> AttemptResult?>
    {
        if(!transportMode.isAuto())
            return listOfNotNull(buildAttempt(proxy, device, reportBytes, payloadProvider, streaming, transportMode))

        val interruptFirst = preferInterrupt ?: (reportId != 0x31)
        val preferredOrder = if(interruptFirst)
            listOf(
                OutputTransportMode.SEND_DATA_RAW,
                OutputTransportMode.SEND_DATA_HEX,
                OutputTransportMode.SET_REPORT_RAW,
                OutputTransportMode.SET_REPORT_HEX,
            )
        else
            listOf(
                OutputTransportMode.SET_REPORT_RAW,
                OutputTransportMode.SET_REPORT_HEX,
                OutputTransportMode.SEND_DATA_RAW,
                OutputTransportMode.SEND_DATA_HEX,
            )
        val orderedModes = buildList {
            cachedTransportMode?.takeIf { hasTransportMode(it) }?.let { add(it) }
            preferredOrder.forEach { mode ->
                if(mode !in this)
                    add(mode)
            }
        }
        return orderedModes.mapNotNull { mode ->
            buildAttempt(proxy, device, reportBytes, payloadProvider, streaming, mode)
        }
    }

    private fun buildAttempt(
        proxy: BluetoothProfile,
        device: BluetoothDevice,
        reportBytes: ByteArray,
        payloadProvider: () -> String,
        streaming: Boolean,
        transportMode: OutputTransportMode,
    ): (() -> AttemptResult?)?
    {
        return when(transportMode)
        {
            OutputTransportMode.AUTO -> null
            OutputTransportMode.SEND_DATA_RAW -> sendDataBytesMethod?.let { method ->
                {
                    runTransportAttempt(transportMode.transportName, logResult = !streaming) {
                        method.invoke(proxy, device, reportBytes) as? Boolean ?: false
                    }.copy(mode = transportMode)
                }
            }
            OutputTransportMode.SEND_DATA_HEX -> sendDataMethod?.let { method ->
                {
                    runTransportAttempt(transportMode.transportName, logResult = !streaming) {
                        if(streaming && sendDataDirect(proxy, device, payloadProvider())) true
                        else method.invoke(proxy, device, payloadProvider()) as? Boolean ?: false
                    }.copy(mode = transportMode)
                }
            }
            OutputTransportMode.SET_REPORT_RAW -> setReportBytesMethod?.let { method ->
                {
                    runTransportAttempt(transportMode.transportName, logResult = !streaming) {
                        method.invoke(proxy, device, reportTypeArgument(method, reportTypeOutput), reportBytes) as? Boolean ?: false
                    }.copy(mode = transportMode)
                }
            }
            OutputTransportMode.SET_REPORT_HEX -> setReportMethod?.let { method ->
                {
                    runTransportAttempt(transportMode.transportName, logResult = !streaming) {
                        method.invoke(proxy, device, reportTypeArgument(method, reportTypeOutput), payloadProvider()) as? Boolean ?: false
                    }.copy(mode = transportMode)
                }
            }
        }
    }

    private fun runFastTransportAttempt(
        proxy: BluetoothProfile,
        device: BluetoothDevice,
        reportBytes: ByteArray,
        transportMode: OutputTransportMode,
    ): Boolean
    {
        return when(transportMode)
        {
            OutputTransportMode.AUTO -> false
            OutputTransportMode.SEND_DATA_RAW -> sendDataBytesMethod?.let { method ->
                runCatching {
                    method.invoke(proxy, device, reportBytes) as? Boolean ?: false
                }.getOrElse { throwable ->
                    lastError = throwable.rootMessage()
                    false
                }
            } ?: false
            OutputTransportMode.SEND_DATA_HEX -> sendDataMethod?.let { method ->
                runCatching {
                    val hex = reportBytes.toAsciiHex()
                    if(sendDataDirect(proxy, device, hex)) true
                    else method.invoke(proxy, device, hex) as? Boolean ?: false
                }.getOrElse { throwable ->
                    lastError = throwable.rootMessage()
                    false
                }
            } ?: false
            OutputTransportMode.SET_REPORT_RAW -> setReportBytesMethod?.let { method ->
                runCatching {
                    method.invoke(proxy, device, reportTypeArgument(method, reportTypeOutput), reportBytes) as? Boolean ?: false
                }.getOrElse { throwable ->
                    lastError = throwable.rootMessage()
                    false
                }
            } ?: false
            OutputTransportMode.SET_REPORT_HEX -> setReportMethod?.let { method ->
                runCatching {
                    method.invoke(proxy, device, reportTypeArgument(method, reportTypeOutput), reportBytes.toAsciiHex()) as? Boolean ?: false
                }.getOrElse { throwable ->
                    lastError = throwable.rootMessage()
                    false
                }
            } ?: false
        }
    }

    /**
     * Stream feedback: send every output report (controller audio, HD haptics, triggers, lightbar) to EVERY connected
     * DualSense, not just the selected one. One engine builds one report stream (one audio mix), so each controller
     * gets an identical, continuous sequence. Off for the status monitor / tester.
     */
    @Volatile var mirrorOutputToAllDualSenses = false

    /** Mirroring to other DualSenses is gone for good: every report goes to its own pad only. */
    @Suppress("UNUSED_PARAMETER")
    private fun mirrorTargets(primary: BluetoothDevice): List<BluetoothDevice> = emptyList()

    /** Addresses of the connected HID devices (status monitor reads each DualSense in turn). */
    fun connectedAddresses(): List<String> = connectedDevices.mapNotNull { runCatching { it.address }.getOrNull() }

    /** Pinned by [selectAddress]; refreshConnectedDevices (run before every get/set report) must keep it. */
    @Volatile private var pinnedAddress: String? = null

    /** Points reads at one connected controller (null = the usual "most likely DualSense"). The choice is PINNED:
     *  every report call refreshes the device list first, which used to silently re-pick the first DualSense. */
    fun selectAddress(address: String?): Boolean
    {
        pinnedAddress = address
        val target = if(address == null) pickLikelyDualSense(connectedDevices) ?: connectedDevices.firstOrNull()
            else connectedDevices.firstOrNull { runCatching { it.address }.getOrNull().equals(address, ignoreCase = true) }
        selectedDevice = target ?: return false
        return true
    }

    /** Engine for one specific controller: always talk to [address] (kept across refreshes / reconnects). */
    fun pin(address: String)
    {
        pinnedAddress = address
        connectedDevices.firstOrNull { runCatching { it.address }.getOrNull().equals(address, ignoreCase = true) }?.let { selectedDevice = it }
    }

    @SuppressLint("MissingPermission")
    private fun refreshConnectedDevices(logChanges: Boolean = true)
    {
        val proxy = profileProxy ?: return
        val devices = runCatching { proxy.connectedDevices }
            .getOrElse { throwable ->
                lastError = throwable.rootMessage()
                if(logChanges)
                    appendLog("connectedDevices failed: ${lastError}")
                emptyList()
            }
        connectedDevices = devices
        selectedDevice = pinnedAddress?.let { pin -> devices.firstOrNull { runCatching { it.address }.getOrNull().equals(pin, ignoreCase = true) } }
            ?: pickLikelyDualSense(devices) ?: devices.firstOrNull()
        if(logChanges)
        {
            if(devices.isNotEmpty())
                appendLog("Connected HID devices: ${devices.joinToString("; ") { it.displayName() }}")
            appendLog(
                if(selectedDevice != null)
                    "Selected HID device: ${selectedDevice!!.displayName()} (${devices.size} connected)"
                else
                    "No connected HID devices visible"
            )
        }
    }

    /*
     * Direct, non-waiting send. Android 13/14's BluetoothHidHost.sendData() logs the whole report, hands it to the
     * Bluetooth service as a one-way call with a reply receiver, then WAITS on that receiver. Whenever the service is
     * busy (a feature-report read, other Bluetooth work) the caller blocks: on the Mi TV ~1 in 5 audio carriers took
     * >12 ms and some up to 260 ms, which is the pad-speaker / haptics stutter. Here the service's own
     * sendData(device, report, attributionSource, receiver) is called and the receiver is not waited on, so the
     * writer keeps its 10.667 ms clock. Used for streaming sends only; any failure falls back to the public method.
     * Only the 4-argument (receiver) form is used: on a build with a blocking 3-argument form nothing would be gained.
     */
    @Volatile var directSendEnabled = true
    private var directSendResolved = false
    private var directService: Any? = null
    private var directSendMethod: Method? = null
    private var directAttribution: Any? = null
    private var directReceiverFactory: Method? = null

    private fun resolveDirectSend(proxy: BluetoothProfile): Boolean
    {
        if(directSendResolved) return directSendMethod != null
        directSendResolved = true
        // every way out says why, at W (release keeps it), so a silent fallback can't hide again
        fun unavailable(why: String): Boolean {
            android.util.Log.w(TAG_DIRECT, "direct sendData unavailable: $why")
            return false
        }
        return runCatching {
            val cls = proxy.javaClass
            val getService = generateSequence<Class<*>>(cls) { it.superclass }
                .mapNotNull { c -> runCatching { c.getDeclaredMethod("getService") }.getOrNull() }
                .firstOrNull() ?: return@runCatching unavailable("no getService() on ${cls.name}")
            getService.isAccessible = true
            val service = getService.invoke(proxy) ?: return@runCatching unavailable("proxy not attached to service")
            val attrField = generateSequence<Class<*>>(cls) { it.superclass }
                .mapNotNull { c -> runCatching { c.getDeclaredField("mAttributionSource") }.getOrNull() }
                .firstOrNull() ?: return@runCatching unavailable("no mAttributionSource on ${cls.name}")
            attrField.isAccessible = true
            val attribution = attrField.get(proxy) ?: return@runCatching unavailable("mAttributionSource is null")
            val method = service.javaClass.methods.firstOrNull { m ->
                m.name == "sendData" && m.parameterTypes.size == 4 &&
                    BluetoothDevice::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                    m.parameterTypes[1] == String::class.java
            } ?: return@runCatching unavailable("no 4-argument sendData on ${service.javaClass.name}: " +
                service.javaClass.methods.filter { it.name == "sendData" }.joinToString { methodSignature(it) })
            val factory = method.parameterTypes[3].getMethod("get")
            DirectSendFlow.await = runCatching {
                method.parameterTypes[3].getMethod("awaitResultNoInterrupt", java.time.Duration::class.java)
            }.getOrNull()
            directService = service
            directAttribution = attribution
            directReceiverFactory = factory
            directSendMethod = method
            appendLog("Direct non-waiting sendData ready: ${methodSignature(method)}")
            android.util.Log.w(TAG_DIRECT, "direct non-waiting sendData ready: ${methodSignature(method)}")
            true
        }.getOrElse { t ->
            unavailable("${t.javaClass.simpleName}: ${t.rootMessage()}")
        }
    }

    private fun sendDataDirect(proxy: BluetoothProfile, device: BluetoothDevice, report: String): Boolean
    {
        if(!directSendEnabled || !resolveDirectSend(proxy)) return false
        val method = directSendMethod ?: return false
        // too many reports not yet handled by the Bluetooth process: skip this one (a 10.7 ms gap) rather than
        // overflow its binder buffer and fall back to the blocking call (measured: 2.1 s stalls with two pads)
        if(!DirectSendFlow.acquire()) return true
        return runCatching {
            val receiver = directReceiverFactory!!.invoke(null)
            method.invoke(directService, device, report, directAttribution, receiver)
            DirectSendFlow.sent(receiver!!)
            true
        }.getOrElse { t ->
            DirectSendFlow.release()
            // a full binder buffer throws the same DeadObjectException as a dead service: if the service is
            // still alive, it was the buffer -> drop this report and keep the direct path
            val alive = runCatching { (directService as android.os.IInterface).asBinder().isBinderAlive }.getOrDefault(false)
            if(alive)
            {
                DirectSendFlow.failedFull()
                return true
            }
            // e.g. the service restarted: drop the cached binder, re-resolve on the next send, use the public call now
            android.util.Log.w(TAG_DIRECT, "direct sendData failed, falling back: ${t.rootMessage()}")
            directSendResolved = false
            directSendMethod = null
            false
        }
    }

    private fun initHiddenApiBypass(): Boolean
    {
        val success = runCatching {
            HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/bluetooth/BluetoothHidHost;",
                "Landroid/bluetooth/BluetoothAdapter;",
                "Landroid/bluetooth/BluetoothDevice;",
                // direct, non-waiting sendData (see sendDataDirect)
                "Landroid/bluetooth/IBluetoothHidHost",
                "Lcom/android/modules/utils/SynchronousResultReceiver",
                // the Bluetooth mainline module (Android 13+) ships it jarjar-renamed under com.android.bluetooth.x
                "Lcom/android/bluetooth/x/com/android/modules/utils/SynchronousResultReceiver",
            )
        }.getOrElse { throwable ->
            lastError = throwable.rootMessage()
            appendLog("HiddenApiBypass init failed: ${lastError}")
            false
        }

        if(success)
            appendLog("HiddenApiBypass ready")
        return success
    }

    private fun resolveHiddenMembers(proxy: BluetoothProfile)
    {
        val candidateClasses = LinkedHashSet<Class<*>>()
        candidateClasses += proxy.javaClass
        runCatching { Class.forName("android.bluetooth.BluetoothHidHost") }
            .getOrNull()
            ?.let(candidateClasses::add)
        hidHostClass = candidateClasses.lastOrNull() ?: proxy.javaClass
        appendLog("Resolving HID host members on ${candidateClasses.joinToString(" -> ") { it.name }}")

        if(setReportMethod == null)
        {
            setReportMethod = findCompatibleMethod(candidateClasses, "setReport") { parameterTypes ->
                parameterTypes.size == 3 &&
                    BluetoothDevice::class.java.isAssignableFrom(parameterTypes[0]) &&
                    isReportTypeParameter(parameterTypes[1]) &&
                    parameterTypes[2] == String::class.java
            }
            appendLog(
                if(setReportMethod != null)
                    "Found BluetoothHidHost.setReport: ${methodSignature(setReportMethod!!)}"
                else
                    "BluetoothHidHost.setReport unavailable"
            )
        }

        if(sendDataMethod == null)
        {
            sendDataMethod = findCompatibleMethod(candidateClasses, "sendData") { parameterTypes ->
                parameterTypes.size == 2 &&
                    BluetoothDevice::class.java.isAssignableFrom(parameterTypes[0]) &&
                    parameterTypes[1] == String::class.java
            }
            appendLog(
                if(sendDataMethod != null)
                    "Found BluetoothHidHost.sendData: ${methodSignature(sendDataMethod!!)}"
                else
                    "BluetoothHidHost.sendData unavailable"
            )
        }

        if(setReportBytesMethod == null)
        {
            setReportBytesMethod = findCompatibleMethod(candidateClasses, "setReport") { parameterTypes ->
                parameterTypes.size == 3 &&
                    BluetoothDevice::class.java.isAssignableFrom(parameterTypes[0]) &&
                    isReportTypeParameter(parameterTypes[1]) &&
                    parameterTypes[2] == ByteArray::class.java
            }
            appendLog(
                if(setReportBytesMethod != null)
                    "Found BluetoothHidHost.setReport(raw): ${methodSignature(setReportBytesMethod!!)}"
                else
                    "BluetoothHidHost.setReport(raw) unavailable"
            )
        }

        if(sendDataBytesMethod == null)
        {
            sendDataBytesMethod = findCompatibleMethod(candidateClasses, "sendData") { parameterTypes ->
                parameterTypes.size == 2 &&
                    BluetoothDevice::class.java.isAssignableFrom(parameterTypes[0]) &&
                    parameterTypes[1] == ByteArray::class.java
            }
            appendLog(
                if(sendDataBytesMethod != null)
                    "Found BluetoothHidHost.sendData(raw): ${methodSignature(sendDataBytesMethod!!)}"
                else
                    "BluetoothHidHost.sendData(raw) unavailable"
            )
        }

        if(getReportMethod == null)
        {
            getReportMethod = findCompatibleMethod(candidateClasses, "getReport") { parameterTypes ->
                parameterTypes.size == 4 &&
                    BluetoothDevice::class.java.isAssignableFrom(parameterTypes[0]) &&
                    isReportTypeParameter(parameterTypes[1]) &&
                    isReportTypeParameter(parameterTypes[2]) &&
                    (parameterTypes[3] == Int::class.javaPrimitiveType || parameterTypes[3] == Int::class.javaObjectType)
            }
            appendLog(
                if(getReportMethod != null)
                    "Found BluetoothHidHost.getReport: ${methodSignature(getReportMethod!!)}"
                else
                    "BluetoothHidHost.getReport unavailable"
            )
        }

        reportTypeInput = findReportType(candidateClasses, "REPORT_TYPE_INPUT", REPORT_TYPE_INPUT_FALLBACK)
        reportTypeOutput = findReportType(candidateClasses, "REPORT_TYPE_OUTPUT", REPORT_TYPE_OUTPUT_FALLBACK)
        reportTypeFeature = findReportType(candidateClasses, "REPORT_TYPE_FEATURE", REPORT_TYPE_FEATURE_FALLBACK)
        actionHandshake = findStaticString(candidateClasses, "ACTION_HANDSHAKE", ACTION_HANDSHAKE_FALLBACK)
        actionReport = findStaticString(candidateClasses, "ACTION_REPORT", ACTION_REPORT_FALLBACK)
        extraReport = findStaticString(candidateClasses, "EXTRA_REPORT", EXTRA_REPORT_FALLBACK)
        extraReportId = findStaticString(candidateClasses, "EXTRA_REPORT_ID", EXTRA_REPORT_ID_FALLBACK)
        extraReportType = findStaticString(candidateClasses, "EXTRA_REPORT_TYPE", EXTRA_REPORT_TYPE_FALLBACK)
        extraStatus = findStaticString(candidateClasses, "EXTRA_STATUS", EXTRA_STATUS_FALLBACK)
        appendLog("REPORT_TYPE_INPUT=$reportTypeInput OUTPUT=$reportTypeOutput FEATURE=$reportTypeFeature")
    }

    private fun findCompatibleMethod(classes: Iterable<Class<*>>, name: String, matcher: (Array<Class<*>>) -> Boolean): Method?
    {
        for(clazz in classes)
        {
            var current: Class<*>? = clazz
            while(current != null)
            {
                val currentClass = current
                val match = runCatching {
                    currentClass.declaredMethods.firstOrNull { method ->
                        method.name == name && matcher(method.parameterTypes)
                    }?.apply {
                        isAccessible = true
                    }
                }.onFailure { throwable ->
                    lastError = throwable.rootMessage()
                }.getOrNull()
                if(match != null)
                    return match
                current = currentClass.superclass
            }
        }
        return null
    }

    private fun isReportTypeParameter(parameterType: Class<*>): Boolean
    {
        return parameterType == Byte::class.javaPrimitiveType ||
            parameterType == Byte::class.javaObjectType ||
            parameterType == Int::class.javaPrimitiveType ||
            parameterType == Int::class.javaObjectType
    }

    private fun reportTypeArgument(method: Method, reportType: Byte): Any
    {
        return when(method.parameterTypes[1])
        {
            Byte::class.javaPrimitiveType, Byte::class.javaObjectType -> reportType
            else -> reportType.toInt() and 0xFF
        }
    }

    private fun reportIdArgument(method: Method, reportId: Int): Any
    {
        return when(method.parameterTypes[2])
        {
            Byte::class.javaPrimitiveType, Byte::class.javaObjectType -> reportId.toByte()
            else -> reportId and 0xFF
        }
    }

    private fun methodSignature(method: Method): String
    {
        val parameters = method.parameterTypes.joinToString(", ") { parameterType ->
            parameterType.simpleName.ifEmpty { parameterType.name }
        }
        return "${method.declaringClass.simpleName}.${method.name}($parameters)"
    }

    private fun findReportType(classes: Iterable<Class<*>>, fieldName: String, fallback: Byte): Byte
    {
        for(clazz in classes)
        {
            val fromHiddenApi = runCatching {
                HiddenApiBypass.getStaticFields(clazz)
                    .firstOrNull { it.name == fieldName }
                    ?.let { field ->
                        field.isAccessible = true
                        (field.get(null) as Number).toByte()
                    }
            }.getOrNull()
            if(fromHiddenApi != null)
                return fromHiddenApi

            val fromReflection = runCatching {
                clazz.getDeclaredField(fieldName).let { field ->
                    field.isAccessible = true
                    (field.get(null) as Number).toByte()
                }
            }.getOrNull()
            if(fromReflection != null)
                return fromReflection
        }
        return fallback
    }

    private fun findStaticString(classes: Iterable<Class<*>>, fieldName: String, fallback: String): String
    {
        for(clazz in classes)
        {
            val fromHiddenApi = runCatching {
                HiddenApiBypass.getStaticFields(clazz)
                    .firstOrNull { it.name == fieldName }
                    ?.let { field ->
                        field.isAccessible = true
                        field.get(null) as? String
                    }
            }.getOrNull()
            if(fromHiddenApi != null)
                return fromHiddenApi

            val fromReflection = runCatching {
                clazz.getDeclaredField(fieldName).let { field ->
                    field.isAccessible = true
                    field.get(null) as? String
                }
            }.getOrNull()
            if(fromReflection != null)
                return fromReflection
        }
        return fallback
    }

    private fun registerReportReceiver()
    {
        if(reportReceiverRegistered)
            return
        val filter = IntentFilter(actionReport).apply {
            addAction(actionHandshake)
        }
        runCatching {
            val handler = getHidHandler()
            // the sender's permission: BLUETOOTH_CONNECT doesn't exist before Android 12, so no report would ever arrive
            val senderPermission = if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_CONNECT else Manifest.permission.BLUETOOTH
            if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                appContext.registerReceiver(reportReceiver, filter, senderPermission, handler, Context.RECEIVER_EXPORTED)
            else
                appContext.registerReceiver(reportReceiver, filter, senderPermission, handler)
            reportReceiverRegistered = true
            appendLog("Registered HID report receiver: $actionReport / $actionHandshake on background thread")
        }.onFailure { throwable ->
            lastError = throwable.rootMessage()
            appendLog("Failed to register HID report receiver: $lastError")
        }
    }

    private fun unregisterReportReceiver()
    {
        if(!reportReceiverRegistered)
            return
        runCatching {
            appContext.unregisterReceiver(reportReceiver)
        }
        reportReceiverRegistered = false
    }

    private fun handleIncomingReport(reportTypeExtra: Int, reportIdExtra: Int, reportBytes: ByteArray, fromAddress: String? = null)
    {
        val inferredReportId = when
        {
            reportIdExtra >= 0 -> reportIdExtra and 0xFF
            reportBytes.isNotEmpty() -> reportBytes[0].toInt() and 0xFF
            else -> -1
        }
        val rawId = reportBytes.firstOrNull()?.toInt()?.and(0xFF) ?: -1
        val normalizedType = if(reportTypeExtra >= 0) reportTypeExtra and 0xFF else -1
        val pending = synchronized(pendingReports) {
            pendingReports.firstOrNull { candidate ->
                // another pad's answer (or one requested by another bridge) must not satisfy this request
                if(fromAddress != null && candidate.address != null && !candidate.address.equals(fromAddress, ignoreCase = true))
                    return@firstOrNull false
                val typeMatches = normalizedType < 0 || candidate.reportType == normalizedType
                val idMatches = reportIdExtra < 0 && pendingReports.size == 1 ||
                    candidate.reportId == inferredReportId ||
                    candidate.reportId == rawId
                typeMatches && idMatches
            }?.also { pendingReports.remove(it) }
        }
        if(pending != null)
        {
            val normalized = normalizeIncomingReport(pending.reportId, reportBytes)
            pending.result.set(normalized)
            pending.latch.countDown()
        }

		val listenerReportId = when
		{
			inferredReportId >= 0 -> inferredReportId
			rawId >= 0 -> rawId
			else -> -1
		}
        val normalizedForListeners = if(listenerReportId >= 0)
            normalizeIncomingReport(listenerReportId, reportBytes)
        else
            reportBytes
        val listeners = synchronized(reportListeners) { reportListeners.toList() }
        if(listeners.isNotEmpty())
        {
            for(listener in listeners)
            {
                runCatching {
                    listener.onReport(normalizedType, listenerReportId, normalizedForListeners.copyOf())
                }.onFailure { throwable ->
                    appendLog("HID report listener failed: ${throwable.rootMessage()}")
                }
            }
        }
    }

    private fun handleIncomingHandshake(status: Int)
    {
        appendLog("Received HID handshake status=$status")
        val pending = synchronized(pendingHandshakes) {
            pendingHandshakes.firstOrNull()?.also { pendingHandshakes.remove(it) }
        }
        if(pending != null)
        {
            pending.status.set(status)
            pending.latch.countDown()
        }
    }

    private fun normalizeIncomingReport(reportId: Int, reportBytes: ByteArray): ByteArray
    {
        if(reportBytes.isNotEmpty() && (reportBytes[0].toInt() and 0xFF) == (reportId and 0xFF))
            return reportBytes
        if(reportId !in 0..0xFF)
            return reportBytes
        val normalized = ByteArray(reportBytes.size + 1)
        normalized[0] = reportId.toByte()
        System.arraycopy(reportBytes, 0, normalized, 1, reportBytes.size)
        return normalized
    }

    private fun pickLikelyDualSense(devices: List<BluetoothDevice>): BluetoothDevice?
    {
        val activeInputAddresses = activeDualSenseInputBluetoothAddresses()
        return devices.maxByOrNull { device ->
            var score = 0
            val name = device.safeName()
            if(device.address?.uppercase(Locale.US) in activeInputAddresses)
                score += 1000
            if(name.contains("dualsense", ignoreCase = true))
                score += 100
            if(name.contains("wireless controller", ignoreCase = true))
                score += 90
            if(name.contains("playstation", ignoreCase = true))
                score += 50
            score
        }
    }

    private fun activeDualSenseInputBluetoothAddresses(): Set<String>
    {
        val addresses = LinkedHashSet<String>()
        runCatching {
            for(deviceId in InputDevice.getDeviceIds())
            {
                val inputDevice = InputDevice.getDevice(deviceId) ?: continue
                val name = inputDevice.name ?: ""
                val sources = inputDevice.sources
                val isController =
                    sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
                        sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK
                val isLikelyDualSense =
                    name.contains("dualsense", ignoreCase = true) ||
                        name.contains("wireless controller", ignoreCase = true)
                if(!isController && !isLikelyDualSense)
                    continue

                val match = INPUT_DEVICE_BLUETOOTH_ADDRESS_REGEX.find(inputDevice.toString()) ?: continue
                addresses += match.groupValues[1].uppercase(Locale.US)
            }
        }
        return addresses
    }

    private fun failedResult(message: String, notify: Boolean = true): SendResult
    {
        lastSendStatus = null
        lastError = message
        appendLog(message)
        if(notify)
            notifyStatusChanged()
        return SendResult(false, "none", message)
    }

    private fun successfulResult(device: BluetoothDevice, attempt: AttemptResult, streaming: Boolean): SendResult?
    {
        if(!attempt.success)
            return null
        val message = "HID output accepted by ${attempt.transport} for ${device.displayName()}"
        cachedTransportMode = attempt.mode
        lastSendStatus = message
        lastError = null
        if(!streaming)
        {
            appendLog(message)
            notifyStatusChanged()
        }
        return SendResult(true, attempt.transport, message)
    }

    private fun runTransportAttempt(name: String, logResult: Boolean = true, action: () -> Boolean): AttemptResult
    {
        val result = runCatching(action)
        if(result.isSuccess && result.getOrDefault(false))
        {
            if(logResult)
                appendLog("$name returned true")
            return AttemptResult(OutputTransportMode.AUTO, name, true, "$name returned true")
        }

        val throwable = result.exceptionOrNull()
        if(throwable != null)
        {
            lastError = throwable.rootMessage()
            if(logResult)
                appendLog("$name failed: ${lastError}")
            return AttemptResult(OutputTransportMode.AUTO, name, false, lastError ?: "$name failed")
        }

        if(logResult)
            appendLog("$name returned false")
        return AttemptResult(OutputTransportMode.AUTO, name, false, "$name returned false")
    }

    private fun appendLog(message: String)
    {
        val line = message.trim()
        if(line.isEmpty())
            return
        val elapsedMs = SystemClock.elapsedRealtime() - logStartMs
        val prefixedLine = String.format("[%7.3fs] %s", elapsedMs / 1000.0, line)
        synchronized(logLines) {
            if(logLines.lastOrNull() == prefixedLine)
                return
            if(logLines.size >= LOG_LIMIT)
                logLines.removeFirst()
            logLines.addLast(prefixedLine)
            if(fullLogBuilder.isNotEmpty())
                fullLogBuilder.append('\n')
            fullLogBuilder.append(prefixedLine)
        }
        Log.d(TAG, prefixedLine)
    }

    private fun snapshotPreviewLog(): String = synchronized(logLines) {
        if(logLines.isEmpty()) "" else logLines.joinToString("\n")
    }

    private fun snapshotFullLog(): String = synchronized(logLines) {
        fullLogBuilder.toString()
    }

    private fun notifyStatusChanged()
    {
        mainHandler.post {
            statusListener?.invoke()
        }
    }

    private fun resetProxyState()
    {
        profileProxy = null
        proxyRequested = false
        connectedDevices = emptyList()
        selectedDevice = null
        hidHostClass = null
        setReportMethod = null
        sendDataMethod = null
        setReportBytesMethod = null
        sendDataBytesMethod = null
        getReportMethod = null
        cachedTransportMode = null
        synchronized(pendingReports) {
            pendingReports.clear()
        }
        synchronized(pendingHandshakes) {
            pendingHandshakes.clear()
        }
        synchronized(reportListeners) {
            reportListeners.clear()
        }
    }

    @SuppressLint("MissingPermission")
    private fun BluetoothDevice.safeName(): String
    {
        return runCatching { name ?: address ?: "Unknown device" }
            .getOrDefault(address ?: "Unknown device")
    }

    @SuppressLint("MissingPermission")
    private fun BluetoothDevice.displayName(): String
    {
        return runCatching {
            val deviceName = name ?: "Unknown device"
            val deviceAddress = address ?: "unknown"
            "$deviceName ($deviceAddress)"
        }.getOrDefault("Unknown device")
    }

    private fun Throwable.rootMessage(): String
    {
        var current: Throwable = this
        while(current.cause != null)
            current = current.cause!!
        return current.message ?: current.javaClass.simpleName
    }

    private fun ByteArray.previewHex(maxBytes: Int): String
    {
        if(isEmpty())
            return ""
        val byteCount = minOf(size, maxBytes)
        val chars = CharArray(byteCount * 3 - 1)
        var charIndex = 0
        for(i in 0 until byteCount)
        {
            val value = this[i].toInt() and 0xFF
            chars[charIndex++] = HEX_DIGITS[(value ushr 4) and 0x0F]
            chars[charIndex++] = HEX_DIGITS[value and 0x0F]
            if(i + 1 < byteCount)
                chars[charIndex++] = ' '
        }
        return buildString {
            append(chars, 0, chars.size)
            if(size > maxBytes)
                append(" ...")
        }
    }

    private fun ByteArray.toAsciiHex(): String
    {
        val requiredChars = size * 2
        var chars = hexCharBuffer.get()
        if(chars == null || chars.size < requiredChars)
        {
            chars = CharArray(requiredChars)
            hexCharBuffer.set(chars)
        }
        var index = 0
        for(byte in this)
        {
            chars[index++] = HEX_DIGITS[(byte.toInt() ushr 4) and 0x0F]
            chars[index++] = HEX_DIGITS[byte.toInt() and 0x0F]
        }
        return String(chars, 0, requiredChars)
    }

    private fun Intent.hiddenIntExtra(name: String, defaultValue: Int): Int
    {
        val value = extras?.get(name) ?: return defaultValue
        return when(value)
        {
            is Byte -> value.toInt() and 0xFF
            is Short -> value.toInt() and 0xFFFF
            is Int -> value
            is Long -> value.toInt()
            else -> defaultValue
        }
    }
}



/**
 * Flow control for the direct, non-waiting sendData (shared by every DualSense: they all send to the same Bluetooth
 * process, whose one-way binder buffer is what overflows). Each send's reply receiver is awaited in order on one
 * small thread; at most [MAX_IN_FLIGHT] reports may be unanswered. Logs once every 5 s when anything was skipped.
 */
internal object DirectSendFlow
{
    private const val TAG = "DSBtDirectSend"
    private const val MAX_IN_FLIGHT = 12          // ~64 ms of reports with two pads
    private const val ACQUIRE_WAIT_MS = 8L        // less than one 10.7 ms carrier slot
    @Volatile var await: java.lang.reflect.Method? = null
    private val lock = Object()
    private var inFlight = 0
    private val acks = java.util.concurrent.LinkedBlockingQueue<Any>()
    private var started = false
    // stats, logged by the ack thread
    @Volatile private var skips = 0
    @Volatile private var fullFailures = 0
    @Volatile private var peak = 0
    @Volatile private var maxAckMs = 0L
    /** Reports dropped here (flow skip or full binder buffer) since start: the sender still reports success for them
     *  (a fallback would block), so the haptics diagnostics read this to count them as lost, not played. */
    val droppedTotal = java.util.concurrent.atomic.AtomicLong()

    fun acquire(): Boolean
    {
        synchronized(lock) {
            if(!started) { started = true; Thread(::ackLoop, "DSBtDirectAck").apply { isDaemon = true; priority = Thread.MAX_PRIORITY; start() } }
            val deadline = SystemClock.uptimeMillis() + ACQUIRE_WAIT_MS
            while(inFlight >= MAX_IN_FLIGHT)
            {
                val left = deadline - SystemClock.uptimeMillis()
                if(left <= 0) { skips++; droppedTotal.incrementAndGet(); return false }
                lock.wait(left)
            }
            inFlight++
            if(inFlight > peak) peak = inFlight
            return true
        }
    }

    fun sent(receiver: Any) { acks.put(receiver) }

    fun release() { synchronized(lock) { inFlight--; lock.notifyAll() } }

    fun failedFull() { fullFailures++; droppedTotal.incrementAndGet() }

    private fun ackLoop()
    {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        var lastLog = SystemClock.uptimeMillis()
        while(true)
        {
            val r = acks.poll(1, java.util.concurrent.TimeUnit.SECONDS)
            if(r != null)
            {
                val t0 = SystemClock.uptimeMillis()
                // without the await method there is no flow control: just count it as answered
                if(Build.VERSION.SDK_INT >= 26) await?.let { m -> runCatching { m.invoke(r, java.time.Duration.ofSeconds(2)) } }
                val ms = SystemClock.uptimeMillis() - t0
                if(ms > maxAckMs) maxAckMs = ms
                release()
            }
            val now = SystemClock.uptimeMillis()
            if(now - lastLog >= 5000)
            {
                if(skips > 0 || fullFailures > 0 || maxAckMs > 20)
                    Log.w(TAG, "flow: peakInFlight=$peak skipped=$skips bufferFull=$fullFailures maxAckMs=$maxAckMs")
                skips = 0; fullFailures = 0; peak = 0; maxAckMs = 0
                lastLog = now
            }
        }
    }
}
