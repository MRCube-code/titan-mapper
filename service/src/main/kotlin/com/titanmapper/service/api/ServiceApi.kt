package com.titanmapper.service.api

import android.view.KeyEvent
import android.view.MotionEvent
import com.titanmapper.core.model.CapabilitySnapshot
import com.titanmapper.core.model.KeyCode
import com.titanmapper.core.model.MacroDefinition
import com.titanmapper.core.model.MacroStep
import com.titanmapper.core.model.MouseButton
import com.titanmapper.core.model.PermissionTier
import com.titanmapper.core.model.RawInputEvent
import com.titanmapper.core.model.SelfTestResult
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/*
 * Public surface of :service consumed by :feature:* and :app. Feature modules depend ONLY on
 * these interfaces; the implementations are Hilt-bound inside :service. Keeping this contract
 * small and stable is what lets the capture/dispatch internals change without touching UI.
 */

/** Runtime state of the remapping pipeline. */
data class ServiceState(
    val running: Boolean = false,
    /** Tier the user asked for. */
    val requestedTier: PermissionTier = PermissionTier.STANDARD,
    /** Tier actually in use; lower than requested after an automatic downgrade. */
    val activeTier: PermissionTier = PermissionTier.STANDARD,
    val activeProfileName: String? = null,
    val foregroundPackage: String? = null,
    /** Human-readable reason when running degraded or failed to start; null when healthy. */
    val message: String? = null
)

interface ServiceController {
    val state: StateFlow<ServiceState>

    /** Starts the foreground service with the tier from settings. Safe to call repeatedly. */
    fun start()
    fun stop()

    /**
     * True if [key] is currently claimed by an enabled binding in the active profile. A capture
     * tier that can swallow input system-wide (Accessibility's onKeyEvent) MUST check this before
     * consuming a key, so normal typing/navigation in other apps isn't eaten just because that
     * tier is turned on. False (never swallow) when the pipeline isn't running at all.
     */
    fun isKeyBound(key: KeyCode): Boolean

    /** Same purpose as [isKeyBound], for a mouse button (M4/M5 included). See [isKeyBound]'s KDoc. */
    fun isButtonBound(button: MouseButton): Boolean
}

/** Which tiers are usable right now (root granted, Shizuku bound, accessibility enabled). */
interface CapabilityMonitor {
    val snapshot: StateFlow<CapabilitySnapshot>

    /** Re-probe now (e.g. when the app returns to the foreground). */
    fun refresh()
}

/** Hot stream of normalized input events for diagnostics, the macro recorder and overlay preview. */
interface InputEventStream {
    val events: SharedFlow<RawInputEvent>

    /**
     * True while the binding editor is waiting for the user to press a key/button to bind. Capture
     * tiers use it to swallow a mouse's Back/Forward side buttons for that moment, so registering
     * them doesn't also navigate the phone back/forward and wreck the editing session.
     */
    val isCapturing: Boolean

    fun setCapturing(armed: Boolean)
}

data class LatencyStats(
    val sampleCount: Long = 0,
    val lastMicros: Long = 0,
    val averageMicros: Long = 0,
    val p95Micros: Long = 0,
    val maxMicros: Long = 0
)

/** Capture-to-dispatch latency, measured only while enabled in settings (zero cost otherwise). */
interface LatencyMonitor {
    val stats: StateFlow<LatencyStats>
    fun reset()
}

data class PerformanceSnapshot(
    val eventsPerSecond: Int = 0,
    val droppedEvents: Long = 0,
    val heapUsedMb: Int = 0,
    val uptimeMillis: Long = 0
)

interface PerformanceMonitor {
    val snapshot: StateFlow<PerformanceSnapshot>
}

data class RecorderState(val recording: Boolean = false, val capturedEvents: Int = 0)

interface MacroRecorder {
    val state: StateFlow<RecorderState>
    fun start()

    /** Stops and returns the recorded steps with human jitter collapsed into clean delays. */
    suspend fun stop(): List<MacroStep>
}

interface MacroRunner {
    /** Ids of macros currently executing. */
    val running: StateFlow<Set<String>>
    fun run(macro: MacroDefinition)
    fun cancel(macroId: String)
    fun cancelAll()
}

/**
 * Standard-tier capture: an Activity forwards events it receives while focused. Returns true if
 * the event was consumed by a binding. Used by MainActivity.dispatchKeyEvent / dispatchGenericMotionEvent.
 */
interface ActivityInputBridge {
    fun onKeyEvent(event: KeyEvent): Boolean
    fun onGenericMotionEvent(event: MotionEvent): Boolean
}

/** A discovered, installed plugin that offers extra actions. */
data class PluginInfo(
    val packageName: String,
    val label: String,
    val enabled: Boolean,
    val actions: List<PluginActionInfo>
)

data class PluginActionInfo(val id: String, val label: String)

interface PluginRegistry {
    val plugins: StateFlow<List<PluginInfo>>
    fun refresh()
    fun setEnabled(packageName: String, enabled: Boolean)
}

/**
 * Runs the diagnostics self-test suite (Architecture: capability repair pass). Every check reads
 * REAL runtime state (Settings.Secure, Shizuku's binder, libsu, the live InputEventBus, the active
 * profile's actual bindings) -- there is no step here that returns a hardcoded verdict. A couple
 * of checks are inherently interactive (they wait a short window for the person to press a real
 * key/button) because that is the only honest way to verify hardware capture without inventing a
 * synthetic event the real pipeline never actually saw.
 */
interface SelfTestRunner {
    /** Runs every check in order and returns all 15 results. Suspends for the full duration of
     * the interactive checks (each bounded by its own timeout), so this can take several seconds. */
    suspend fun runAll(onProgress: (SelfTestResult) -> Unit = {}): List<SelfTestResult>
}
