package com.metallic.chiaki.cloudpadui.ui

import android.app.Activity
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Text
import com.metallic.chiaki.cloudpadui.data.PadInput
import com.metallic.chiaki.cloudpadui.ui.theme.CloudPadTheme
import com.metallic.chiaki.cloudpadui.ui.theme.Palette
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.session.ControllerAction
import com.metallic.chiaki.session.PhysicalInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

private const val TAG = "PadTest"
private const val PROMPT_SECONDS = 8
private const val HOLD_STILL_MS = 1200L
/** After the first sign of a press: a trigger or D-pad can report as a button and as an axis, so both get recorded. */
private const val COLLECT_MS = 200L
private const val RELEASE_WAIT_MS = 1500L
private const val AXIS_PRESSED = 0.5f
private const val AXIS_RELEASED = 0.25f
/** An axis moving this much while the controller is held still is noise (gyro or tilt reported as an axis): ignored. */
private const val AXIS_NOISY = 0.12f

private enum class Accept { KEY, KEY_OR_AXIS, AXIS }

private class TestStep(
    val prompt: String,
    val action: ControllerAction?,
    val accept: Accept = Accept.KEY,
    /** Stick prompts ask for one direction: the other is the same axis, reversed. */
    val opposite: ControllerAction? = null,
    val edgeOnly: Boolean = false,
)

private val STEPS = listOf(
    TestStep("Press ✕", ControllerAction.CROSS),
    TestStep("Press ○", ControllerAction.CIRCLE),
    TestStep("Press □", ControllerAction.SQUARE),
    TestStep("Press △", ControllerAction.TRIANGLE),
    TestStep("Press L1", ControllerAction.L1),
    TestStep("Press R1", ControllerAction.R1),
    TestStep("Pull L2", ControllerAction.L2, Accept.KEY_OR_AXIS),
    TestStep("Pull R2", ControllerAction.R2, Accept.KEY_OR_AXIS),
    TestStep("Click the left stick (L3)", ControllerAction.L3),
    TestStep("Click the right stick (R3)", ControllerAction.R3),
    TestStep("Press Create", ControllerAction.SELECT),
    TestStep("Press Options", ControllerAction.START),
    TestStep("Press the PS button", ControllerAction.HOME),
    TestStep("Press D-pad up", ControllerAction.DPAD_UP, Accept.KEY_OR_AXIS),
    TestStep("Press D-pad down", ControllerAction.DPAD_DOWN, Accept.KEY_OR_AXIS),
    TestStep("Press D-pad left", ControllerAction.DPAD_LEFT, Accept.KEY_OR_AXIS),
    TestStep("Press D-pad right", ControllerAction.DPAD_RIGHT, Accept.KEY_OR_AXIS),
    TestStep("Push the left stick right", ControllerAction.LEFT_STICK_RIGHT, Accept.AXIS, ControllerAction.LEFT_STICK_LEFT),
    TestStep("Push the left stick down", ControllerAction.LEFT_STICK_DOWN, Accept.AXIS, ControllerAction.LEFT_STICK_UP),
    TestStep("Push the right stick right", ControllerAction.RIGHT_STICK_RIGHT, Accept.AXIS, ControllerAction.RIGHT_STICK_LEFT),
    TestStep("Push the right stick down", ControllerAction.RIGHT_STICK_DOWN, Accept.AXIS, ControllerAction.RIGHT_STICK_UP),
    // these only report what arrives: Remap's Edge paddles section says what they do
    TestStep("Press the left Fn button", null, edgeOnly = true),
    TestStep("Press the right Fn button", null, edgeOnly = true),
    TestStep("Press the left paddle", null, edgeOnly = true),
    TestStep("Press the right paddle", null, edgeOnly = true),
)

private class TestResult(
    val step: TestStep,
    val rawKey: Int?,
    val scanCode: Int?,
    val sentKey: Int?,
    val axis: Int?,
    val positive: Boolean,
    val rest: Float,
) {
    val answered get() = sentKey != null || axis != null
}

/**
 * Asks for each button in turn and records what Android really sends for it, for controllers whose buttons come through
 * wrong (the report says what's going on, and "Use these results" saves it as that controller's own mapping).
 *
 * Nothing but the prompted input can answer a prompt:
 *  - button prompts read button events only: sticks, triggers and gyro are never looked at, and key repeats don't count
 *  - D-pad and L2 / R2 also read an axis, because drivers differ, and only past halfway
 *  - axes are read as the stream reads them, relative to where they rested during a moment held still; one that moved in
 *    that moment (a tilt or gyro reported as an axis) is left out for the whole test
 *  - after an answer, the next prompt waits for everything to be let go
 *  - only the first controller pressed counts, and the window takes all input so no menu behind it reacts
 */
private class ButtonTestRun(private val activity: Activity, private val onFinished: () -> Unit) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    enum class Phase { WAITING, HOLD_STILL, STEPS, DONE }
    var phase by mutableStateOf(Phase.WAITING)
    var index by mutableIntStateOf(0)
    var secondsLeft by mutableIntStateOf(PROMPT_SECONDS)
    var letGo by mutableStateOf(false)
    var saved by mutableStateOf<String?>(null)
    var steps: List<TestStep> = STEPS
    val results = mutableListOf<TestResult>()

    /** The controller tested; the one on the cable, held by the app, is no input device of Android's. */
    private class Tested(val id: Int, val descriptor: String, val name: String, val edge: Boolean, val axes: List<Int>)
    private var device: Tested? = null
    private val axes = mutableListOf<Int>()
    private val rest = HashMap<Int, Float>()
    private val low = HashMap<Int, Float>()
    private val high = HashMap<Int, Float>()
    private val noisy = HashSet<Int>()
    private val latest = HashMap<Int, Float>()
    private val held = HashSet<Int>()

    private var timer: Job? = null
    private var capturing = false
    private var rawKey: Int? = null
    private var scanCode: Int? = null
    private var sentKey: Int? = null
    private var bestAxis: Int? = null
    private var bestDelta = 0f

    private val crossKey get() = results.firstOrNull { it.step.action == ControllerAction.CROSS }?.sentKey
    private val circleKey get() = results.firstOrNull { it.step.action == ControllerAction.CIRCLE }?.sentKey

    /** @return whether the test took the event */
    fun onKey(raw: KeyEvent): Boolean {
        // a TV remote's Back leaves; a controller's goes on being data
        if (raw.keyCode == KeyEvent.KEYCODE_BACK && !isController(raw)) {
            if (raw.action == KeyEvent.ACTION_UP) stop()
            return true
        }
        val sent = PadInput.normalize(raw)
        if (phase == Phase.DONE) {
            if (raw.action == KeyEvent.ACTION_DOWN && raw.repeatCount == 0) {
                // whatever those buttons turned out to be: a controller whose buttons are wrong can't move a selector
                if (sent.keyCode == crossKey) { if (differs && saved == null) apply() else stop(); return true }
                if (sent.keyCode == circleKey) { stop(); return true }
            }
            return false
        }
        if (phase == Phase.WAITING) {
            if (raw.action == KeyEvent.ACTION_DOWN && isController(raw)) tested(raw)?.let { begin(it) }
            if (raw.deviceId == device?.id && raw.action == KeyEvent.ACTION_DOWN) held += raw.keyCode
            return true
        }
        if (raw.deviceId != device?.id) return true
        if (raw.action == KeyEvent.ACTION_UP) { held -= raw.keyCode; return true }
        if (raw.action != KeyEvent.ACTION_DOWN || raw.repeatCount != 0) return true
        held += raw.keyCode
        if (phase != Phase.STEPS || letGo) return true
        val step = steps[index]
        if (step.accept == Accept.AXIS || (capturing && rawKey != null)) return true
        rawKey = raw.keyCode; scanCode = raw.scanCode; sentKey = sent.keyCode
        capture()
        return true
    }

    fun onMotion(event: MotionEvent): Boolean {
        if (event.deviceId != device?.id || event.source and InputDevice.SOURCE_CLASS_JOYSTICK != InputDevice.SOURCE_CLASS_JOYSTICK)
            return true
        for (axis in axes) {
            val value = PadInput.edgeAxis(event, axis) ?: event.getAxisValue(axis)
            latest[axis] = value
            if (phase == Phase.HOLD_STILL) {
                low[axis] = minOf(low[axis] ?: value, value)
                high[axis] = maxOf(high[axis] ?: value, value)
            }
        }
        if (phase != Phase.STEPS || letGo) return true
        val step = steps[index]
        if (step.accept == Accept.KEY) return true
        for (axis in axes) {
            if (axis in noisy) continue
            val delta = (latest[axis] ?: continue) - (rest[axis] ?: 0f)
            if (abs(delta) > AXIS_PRESSED && abs(delta) > abs(bestDelta)) { bestAxis = axis; bestDelta = delta }
        }
        if (bestAxis != null) capture()
        return true
    }

    private fun wired(e: KeyEvent) = com.metallic.chiaki.dualsense.DualSenseUsb.held?.takeIf { it.deviceId == e.deviceId }

    private fun tested(e: KeyEvent): Tested? = wired(e)?.let { Tested(it.deviceId, it.descriptor, it.name, it.edge, emptyList()) }
        ?: e.device?.let { d -> Tested(d.id, d.descriptor, d.name, isEdge(d),
            d.motionRanges.filter { it.source and InputDevice.SOURCE_CLASS_JOYSTICK == InputDevice.SOURCE_CLASS_JOYSTICK }.map { it.axis }.distinct()) }

    private fun isController(e: KeyEvent): Boolean = wired(e) != null || isController(e.device)

    private fun isController(d: InputDevice?): Boolean =
        d != null && (d.sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
            d.sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK)

    private fun isEdge(d: InputDevice) = d.name.contains("Edge", ignoreCase = true) || (d.vendorId == 0x054c && d.productId == 0x0df2)

    private fun begin(d: Tested) {
        device = d
        steps = STEPS.filter { !it.edgeOnly || d.edge }
        axes += d.axes
        // the names the stream reads them by, which an Edge on the wrong key map answers under other axes
        axes += listOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
            MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y).filter { it !in axes }
        Log.w(TAG, "testing '${d.name}' axes=%s".format(
            axes.joinToString(",") { MotionEvent.axisToString(it).removePrefix("AXIS_") }))
        phase = Phase.HOLD_STILL
        scope.launch {
            // a stick left off-centre or a button still down from the press that started the test
            var waited = 0L
            while (held.isNotEmpty() && waited < RELEASE_WAIT_MS) { delay(30); waited += 30 }
            low.clear(); high.clear()
            delay(HOLD_STILL_MS)
            for (axis in axes) {
                rest[axis] = latest[axis] ?: 0f
                if ((high[axis] ?: 0f) - (low[axis] ?: 0f) > AXIS_NOISY) noisy += axis
            }
            Log.w(TAG, "at rest: " + axes.joinToString(" ") { "${MotionEvent.axisToString(it).removePrefix("AXIS_")}=${"%.2f".format(rest[it] ?: 0f)}" } +
                " ignored as moving: " + noisy.joinToString(",") { MotionEvent.axisToString(it).removePrefix("AXIS_") })
            phase = Phase.STEPS
            startPrompt()
        }
    }

    private fun startPrompt() {
        capturing = false; rawKey = null; scanCode = null; sentKey = null; bestAxis = null; bestDelta = 0f
        letGo = false
        secondsLeft = PROMPT_SECONDS
        timer?.cancel()
        timer = scope.launch {
            while (secondsLeft > 0) { delay(1000); secondsLeft-- }
            finishStep()
        }
    }

    private fun capture() {
        if (capturing) return
        capturing = true
        timer?.cancel()
        timer = scope.launch { delay(COLLECT_MS); finishStep() }
    }

    private fun released(): Boolean = held.isEmpty() && axes.all { axis ->
        axis in noisy || abs((latest[axis] ?: rest[axis] ?: 0f) - (rest[axis] ?: 0f)) < AXIS_RELEASED
    }

    private fun finishStep() {
        val step = steps[index]
        val result = TestResult(step, rawKey, scanCode, sentKey, bestAxis, bestDelta > 0f, bestAxis?.let { rest[it] } ?: 0f)
        results += result
        Log.w(TAG, step.prompt + ": " + describe(result))
        letGo = result.answered
        timer = scope.launch {
            var waited = 0L
            while (result.answered && !released() && waited < RELEASE_WAIT_MS) { delay(30); waited += 30 }
            if (index + 1 < steps.size) { index++; startPrompt() } else finish()
        }
    }

    private fun describe(r: TestResult): String {
        if (!r.answered) return "nothing arrived"
        val key = r.rawKey?.let { raw ->
            val sent = r.sentKey ?: raw
            KeyEvent.keyCodeToString(raw) + (if (sent != raw) " -> ${KeyEvent.keyCodeToString(sent)}" else "") + " raw=0x%x".format(r.scanCode ?: 0)
        }
        val axis = r.axis?.let { MotionEvent.axisToString(it) + (if (r.positive) " +" else " -") + " rest=%.2f".format(r.rest) }
        return listOfNotNull(key, axis).joinToString(", ")
    }

    private fun finish() {
        phase = Phase.DONE
        letGo = false
        val answered = results.count { it.answered }
        Log.w(TAG, "done: $answered of ${results.size} answered, differs from the normal mapping: $differs")
    }

    /** The defaults, with what the test found; what it didn't find stays as it was. */
    private fun buildMapping(): Map<ControllerAction, PhysicalInput> {
        val out = PhysicalInput.DEFAULT_MAPPING.toMutableMap()
        val keyMap = HashMap<Int, Int>()
        for (r in results) {
            val action = r.step.action ?: continue
            // the stream reads the PS button by these two whatever the mapping says
            if (action == ControllerAction.HOME && (r.sentKey == KeyEvent.KEYCODE_BUTTON_MODE || r.sentKey == KeyEvent.KEYCODE_BUTTON_C)) continue
            // a trigger resting at -1 only has half its range on the mapping's scale: its button is the better answer
            val useAxis = r.axis != null && (r.step.accept == Accept.AXIS || r.sentKey == null || abs(r.rest) < 0.3f)
            val input: PhysicalInput = when {
                useAxis -> {
                    val axis = when (r.axis) {
                        // the stream takes these two along with the trigger axes
                        MotionEvent.AXIS_BRAKE -> MotionEvent.AXIS_LTRIGGER
                        MotionEvent.AXIS_GAS -> MotionEvent.AXIS_RTRIGGER
                        else -> r.axis!!
                    }
                    PhysicalInput.AxisDirection(axis, r.positive)
                }
                r.sentKey != null -> PhysicalInput.Button(r.sentKey)
                else -> continue
            }
            (PhysicalInput.DEFAULT_MAPPING[action] as? PhysicalInput.Button)?.let { old ->
                if (input is PhysicalInput.Button) keyMap[old.keyCode] = input.keyCode
            }
            out[action] = input
            val opposite = r.step.opposite
            if (opposite != null && input is PhysicalInput.AxisDirection) out[opposite] = PhysicalInput.AxisDirection(input.axis, !input.positive)
        }
        // the touchpad and PS shortcuts are built from these buttons
        for ((action, input) in PhysicalInput.DEFAULT_MAPPING) {
            if (out[action] != input) continue
            when (input) {
                is PhysicalInput.Button -> keyMap[input.keyCode]?.let { out[action] = PhysicalInput.Button(it) }
                is PhysicalInput.Combo -> {
                    val trigger = input.trigger
                    out[action] = PhysicalInput.Combo(
                        keyMap[input.modifierKeyCode] ?: input.modifierKeyCode,
                        if (trigger is PhysicalInput.Button) PhysicalInput.Button(keyMap[trigger.keyCode] ?: trigger.keyCode) else trigger
                    )
                }
                else -> {}
            }
        }
        return out
    }

    val differs: Boolean get() = buildMapping() != PhysicalInput.DEFAULT_MAPPING
    val answered: Int get() = results.count { it.answered }
    val missing: List<String> get() = results.filter { !it.answered }.map { it.step.prompt.removePrefix("Press ").removePrefix("the ") }

    fun apply() {
        val d = device ?: return
        val prefs = Preferences(activity)
        prefs.saveControllerMapping(buildMapping(), d.descriptor)
        RemapHooks.onMappingChanged?.invoke()
        Log.w(TAG, "saved as this controller's own buttons")
        saved = "Saved as this controller's own buttons. Remap buttons can change or undo it."
    }

    fun stop() {
        timer?.cancel()
        scope.cancel()
        onFinished()
    }
}

object ControllerButtonTest {
    fun show(activity: Activity) {
        var run: ButtonTestRun? = null
        val d = object : ComponentDialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean = run?.onKey(event) == true || super.dispatchKeyEvent(PadInput.normalize(event))
            override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
                val r = run
                if (r != null && r.phase != ButtonTestRun.Phase.DONE) return r.onMotion(ev)
                return super.dispatchGenericMotionEvent(ev)
            }
        }
        val test = ButtonTestRun(activity) { d.dismiss() }
        run = test
        val view = ComposeView(activity).apply {
            setContent {
                CloudPadTheme { DesignScale {
                    CompositionLocalProvider(LocalContentColor provides Palette.Text) {
                        ButtonTestPanel(test)
                    }
                } }
            }
        }
        d.setContentView(view)
        d.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(AndroidColor.TRANSPARENT))
            setDimAmount(0f)
            setWindowAnimations(com.pylux.stream.R.style.PopupFade)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            PhoneUi.bars(this)
        }
        d.setCancelable(false)
        d.show()
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ButtonTestPanel(test: ButtonTestRun) {
    Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
        Column(
            Modifier.popupCard(760.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("Controller button test", fontSize = byPhone(26.sp, 20.sp), fontWeight = FontWeight.W600, color = Palette.Text)
            when (test.phase) {
                ButtonTestRun.Phase.WAITING -> {
                    Text("Press any button on the controller you want to test. Only that controller counts from then on.",
                        fontSize = 16.sp, lineHeight = 23.sp, color = Palette.Text2)
                    Spacer(Modifier.height(10.dp))
                    StopLink(test)
                }
                ButtonTestRun.Phase.HOLD_STILL -> {
                    Spacer(Modifier.height(10.dp))
                    Text("Let go and hold it still", fontSize = 34.sp, fontWeight = FontWeight.W600, color = Palette.Text)
                    Text("One moment. This separates the buttons from gyro and stick movement.", fontSize = 16.sp, color = Palette.Text2)
                }
                ButtonTestRun.Phase.STEPS -> {
                    val step = test.steps[test.index]
                    Text("${test.index + 1} of ${test.steps.size}", fontSize = 15.sp, color = Palette.Text2)
                    Text(if (test.letGo) "Let go" else step.prompt, fontSize = 34.sp, fontWeight = FontWeight.W600, color = Palette.Text)
                    Text(if (test.letGo) "Got it" else "No button here? It moves on in ${test.secondsLeft} s", fontSize = 16.sp, color = Palette.Text2)
                    Spacer(Modifier.height(10.dp))
                    StopLink(test)
                }
                ButtonTestRun.Phase.DONE -> {
                    val differs = test.differs
                    val missing = test.missing
                    Text("${test.answered} of ${test.results.size} answered.", fontSize = 18.sp, color = Palette.Text)
                    if (missing.isNotEmpty())
                        Text("Nothing arrived from: ${missing.joinToString(", ")}", fontSize = 15.sp, lineHeight = 21.sp, color = Palette.Text2)
                    Text(test.saved ?: if (differs) "These differ from what the app expects. You can save them as this controller's own buttons."
                        else "These all match what the app expects.", fontSize = 16.sp, lineHeight = 23.sp, color = Palette.Text2)
                    Text("To send the results: About > Report a problem.", fontSize = 15.sp, color = Palette.Text2)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (differs && test.saved == null) {
                            DialogButton("Use these results", primary = true, modifier = Modifier.weight(1f)) { test.apply() }
                            DialogButton("Close", primary = false, modifier = Modifier.weight(1f)) { test.stop() }
                        } else DialogButton("Close", primary = true, modifier = Modifier.weight(1f)) { test.stop() }
                    }
                    Text(if (differs && test.saved == null) "On the controller: the button you pressed for ✕ saves, the one for ○ closes"
                        else "On the controller: the button you pressed for ✕ or ○ closes", fontSize = 14.sp, color = Palette.Text2)
                }
            }
        }
    }
}

/** Touch only: every controller button is an answer here. A TV remote's Back leaves too. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun StopLink(test: ButtonTestRun) {
    Text("Stop the test", Modifier.tap { test.stop() }, fontSize = 15.sp, color = Palette.Text2)
}
