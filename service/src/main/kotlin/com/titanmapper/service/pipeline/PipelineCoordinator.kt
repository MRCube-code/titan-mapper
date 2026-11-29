package com.titanmapper.service.pipeline

import com.titanmapper.core.common.ApplicationScope
import com.titanmapper.core.data.repository.EventLogRepository
import com.titanmapper.core.data.repository.ProfileRepository
import com.titanmapper.core.data.settings.SettingsRepository
import com.titanmapper.core.model.CaptureTier
import com.titanmapper.core.model.LogLevel
import com.titanmapper.core.model.MappingProfile
import com.titanmapper.core.model.PermissionTier
import com.titanmapper.core.model.RawInputEvent
import com.titanmapper.service.api.ServiceController
import com.titanmapper.service.api.ServiceState
import com.titanmapper.service.engine.MappingEngine
import com.titanmapper.service.engine.PointerTransform
import com.titanmapper.service.input.InputEventBus
import com.titanmapper.service.tier.AccessibilityTier
import com.titanmapper.service.tier.FallbackSink
import com.titanmapper.service.tier.RootTier
import com.titanmapper.service.tier.ShizukuTier
import com.titanmapper.service.tier.StandardTier
import com.titanmapper.service.tier.TierBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The single place that wires capture -> [InputEventBus] -> [MappingEngine] -> dispatch sink,
 * as described in Architecture §4.6 and §8. Owns tier lifecycle, profile resolution/switching,
 * the pointer pipeline, idle teardown, and automatic (never automatic-upgrade) tier downgrade.
 *
 * Concurrency: [MappingEngine] and [activeBackend] are mutable, non-thread-safe state. Every
 * mutation of them happens on exactly one coroutine — the "actor" launched by [start] inside
 * [runActor] — which is the single consumer of a [merge]d stream of input events, profile
 * updates, health-check ticks and idle-teardown ticks. Nothing outside that actor coroutine
 * (health-check/idle-tick producers, [start], [stop]) ever touches [engine] or [activeBackend]
 * directly; they only ever push a tick/event into a flow the actor reads. [start] and [stop]
 * themselves are additionally serialized by [lifecycleMutex] so they can never interleave.
 */
@Singleton
class PipelineCoordinator @Inject constructor(
    private val bus: InputEventBus,
    private val profiles: ProfileRepository,
    private val settings: SettingsRepository,
    private val eventLog: EventLogRepository,
    private val foregroundAppTracker: ForegroundAppTracker,
    private val latencyMonitor: LatencyMonitorImpl,
    private val performanceMonitor: PerformanceMonitorImpl,
    private val standardTier: StandardTier,
    private val accessibilityTier: AccessibilityTier,
    private val shizukuTier: ShizukuTier,
    private val rootTier: RootTier,
    @ApplicationScope private val scope: CoroutineScope
) : ServiceController {

    private val _state = MutableStateFlow(ServiceState())
    override val state: StateFlow<ServiceState> get() = _state

    /** Guards start()/stop() so they can never run concurrently with each other. */
    private val lifecycleMutex = Mutex()

    private var runLoopJob: Job? = null
    private var healthCheckJob: Job? = null
    private var idleCheckJob: Job? = null

    // --- actor-confined state: mutated ONLY from inside runActor()'s collect lambda, or from
    // start()/stop() while lifecycleMutex is held and the actor is not yet running / has been
    // joined. Never read or written from healthCheckJob/idleCheckJob directly. ---
    private var activeBackend: TierBackend? = null
    // @Volatile: mutated only by the actor (see class doc), but isKeyBound() below is read from
    // whatever thread a capture tier's synchronous callback runs on, so the reference itself
    // needs a safe publication guarantee even though nothing outside the actor ever writes it.
    @Volatile private var engine: MappingEngine? = null
    /** Sees M4/M5 system-wide through Shizuku (read-only); see [ShizukuEvdevReader]. */
    private val evdevReader = com.titanmapper.service.tier.ShizukuEvdevReader(bus, { shizukuTier.apkPath }) { message ->
        eventLog.log(LogLevel.INFO, "Shizuku evdev", message)
    }
    private val pointerTransform = PointerTransform(com.titanmapper.core.model.SensitivityPreset.DEFAULT)
    private val pointerDelta = FloatArray(2)
    private var lastEventAtNanos = System.nanoTime()
    private var currentProfile: MappingProfile? = null
    /** Last [InputEventBus.droppedCount] seen by [handleEvent]; actor-confined, like everything else here. */
    private var lastKnownDroppedCount = 0L

    /** Pure signal flows: producers never touch pipeline state, they only tick the actor. */
    private val healthTicks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val idleTicks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private sealed interface PipelineCommand {
        data class Event(val event: RawInputEvent) : PipelineCommand
        data class ApplyProfile(val profile: MappingProfile?) : PipelineCommand
        data class SetExclusiveMouse(val enabled: Boolean) : PipelineCommand
        data object HealthCheck : PipelineCommand
        data object IdleCheck : PipelineCommand
    }

    override fun start() {
        scope.launch {
            lifecycleMutex.withLock {
                if (runLoopJob?.isActive == true) return@withLock // already running; idempotent

                val requestedTier = settings.settings.first().preferredTier
                _state.value = _state.value.copy(running = true, requestedTier = requestedTier, message = null)
                performanceMonitor.start(scope)

                val started = switchTierInternal(requestedTier)
                if (!started) {
                    performanceMonitor.stop()
                    _state.value = _state.value.copy(
                        running = false,
                        message = "Couldn't start ${requestedTier.name.lowercase()} mode. Check its permission and try again."
                    )
                    return@withLock
                }

                runLoopJob = scope.launch {
                    try {
                        runActor()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The actor crashed outside of a requested stop(): tear ourselves down so
                        // the UI doesn't keep showing "running" with a dead pipeline, and so a
                        // later start() isn't blocked by a stale non-null runLoopJob.
                        eventLog.log(LogLevel.ERROR, "Pipeline", "Stopped unexpectedly: ${e.message}")
                        engine?.releaseAll()
                        activeBackend?.stop()
                        engine = null
                        activeBackend = null
                        performanceMonitor.stop()
                        _state.value = _state.value.copy(running = false, message = "Stopped unexpectedly: ${e.message}")
                    }
                }
                healthCheckJob = scope.launch { healthCheckLoop() }
                idleCheckJob = scope.launch { idleTickLoop() }
            }
        }
    }

    override fun stop() {
        scope.launch {
            lifecycleMutex.withLock {
                val actor = runLoopJob
                runLoopJob = null
                healthCheckJob?.cancel(); healthCheckJob = null
                idleCheckJob?.cancel(); idleCheckJob = null
                // Wait for the actor to actually finish before touching engine/backend below, so
                // a release-all can never race the last in-flight event it was processing.
                actor?.cancelAndJoin()
                engine?.releaseAll()
                activeBackend?.stop()
                shizukuTier.stop()
                evdevReader.stop()
                engine = null
                activeBackend = null
                performanceMonitor.stop()
                _state.value = _state.value.copy(running = false, activeProfileName = null)
                eventLog.log(LogLevel.INFO, "Pipeline", "Stopped")
            }
        }
    }

    /**
     * The single consumer of every source that can touch pipeline state. Cancelling this job
     * (from [stop]) is what cancels the upstream flows it [merge]s — including the profile
     * resolution pipeline, which has no job of its own and therefore cannot leak or duplicate
     * across a stop()/start() cycle.
     */
    private suspend fun runActor() {
        merge(
            bus.events.map<RawInputEvent, PipelineCommand> { PipelineCommand.Event(it) },
            profileUpdates().map<MappingProfile?, PipelineCommand> { PipelineCommand.ApplyProfile(it) },
            settings.settings.map { it.exclusiveMouse }.distinctUntilChanged()
                .map<Boolean, PipelineCommand> { PipelineCommand.SetExclusiveMouse(it) },
            healthTicks.map<Unit, PipelineCommand> { PipelineCommand.HealthCheck },
            idleTicks.map<Unit, PipelineCommand> { PipelineCommand.IdleCheck }
        ).collect { command ->
            when (command) {
                is PipelineCommand.Event -> handleEvent(command.event)
                is PipelineCommand.ApplyProfile -> applyProfile(command.profile)
                is PipelineCommand.SetExclusiveMouse -> applyExclusiveMouse(command.enabled)
                PipelineCommand.HealthCheck -> handleHealthCheck()
                PipelineCommand.IdleCheck -> handleIdleCheck()
            }
        }
    }

    private fun profileUpdates(): Flow<MappingProfile?> =
        combine(
            settings.settings.distinctUntilChanged { a, b -> a.autoProfileSwitch == b.autoProfileSwitch },
            foregroundAppTracker.foregroundPackage
        ) { s, pkg -> s.autoProfileSwitch to pkg }
            .combine(profiles.observeProfiles()) { (autoSwitch, pkg), all -> Triple(autoSwitch, pkg, all) }
            .map { (autoSwitch, pkg, all) ->
                if (autoSwitch) com.titanmapper.core.model.ProfileResolver.resolve(all, null, pkg)
                else all.firstOrNull { it.isActive }
            }
            // Compare the whole profile, not just its id: comparing ids dropped every edit to the
            // ACTIVE profile (a binding added/changed/toggled keeps the same id), so the engine kept
            // its old BindingIndex and new bindings were never "bound" until the mapper restarted.
            .distinctUntilChanged { a, b -> a == b }

    private fun handleEvent(event: RawInputEvent) {
        bus.noteConsumed()
        val droppedNow = bus.droppedCount
        if (droppedNow != lastKnownDroppedCount) {
            // DROP_OLDEST just silently evicted one or more events between the last event we saw
            // and this one. We have no way to know which keys/buttons they belonged to -- it could
            // easily have been the UP that was supposed to release something the engine still
            // thinks is held -- so the only safe response is to release everything now, rather than
            // risk a key or mouse button stuck "down" forever.
            eventLog.log(
                LogLevel.WARN, "Pipeline",
                "Recovered from ${droppedNow - lastKnownDroppedCount} dropped input event(s): released all active outputs"
            )
            engine?.releaseAll()
            lastKnownDroppedCount = droppedNow
        }
        lastEventAtNanos = System.nanoTime()
        val backend = activeBackend ?: return
        val currentEngine = engine ?: return
        if (event is RawInputEvent.Motion && event.sourceTier == CaptureTier.SHIZUKU) {
            // Raw motion from the exclusively-grabbed mouse. Android no longer sees that mouse, so
            // injecting it back as relative-pointer events would only flood the binder; it is
            // reserved for the touch-control mapper (mouse look). Dropped for now.
            return
        }
        if (event is RawInputEvent.Motion) {
            pointerTransform.transform(event.deltaX, event.deltaY, pointerDelta)
            // Pointer deltas bypass binding resolution entirely -> straight to the sink as
            // a MouseInjection.Move, since there's no discrete "trigger" for motion.
            backend.sink.dispatch(
                com.titanmapper.core.model.MappedAction.MouseInjection.Move(pointerDelta[0], pointerDelta[1]),
                com.titanmapper.service.engine.DispatchPhase.ONCE
            )
        } else {
            currentEngine.handle(event)
        }
    }

    private fun applyProfile(profile: MappingProfile?) {
        // Release under the OLD profile's bindings before the index swaps, so nothing held under
        // a binding that no longer exists (or no longer means the same thing) is left stuck.
        engine?.releaseAll()
        engine?.setProfile(profile)
        pointerTransform.updatePreset(profile?.sensitivity ?: com.titanmapper.core.model.SensitivityPreset.DEFAULT)
        currentProfile = profile
        _state.value = _state.value.copy(activeProfileName = profile?.name)
        eventLog.log(LogLevel.INFO, "Profile", "Active profile: ${profile?.name ?: "none"}")
    }

    private var lastEvdevAttemptNanos = 0L

    /** Applies the "Exclusive mouse" setting: restart the evdev reader so it (un)grabs the mouse. */
    private suspend fun applyExclusiveMouse(enabled: Boolean) {
        if (evdevReader.exclusive == enabled) return
        evdevReader.exclusive = enabled
        if (activeBackend == null) return
        engine?.releaseAll() // a button held across the hand-over would otherwise never see its UP
        evdevReader.stop() // kills the helper process, which releases the grab
        eventLog.log(LogLevel.INFO, "Pipeline", if (enabled) "Exclusive mouse requested" else "Exclusive mouse turned off")
        if (shizukuTier.isReady()) evdevReader.start() // otherwise the periodic retry starts it
    }

    /**
     * Keeps M4/M5 capture alive: the evdev reader is only started once when the mapper starts, so
     * if Shizuku wasn't running yet then, or the reader's node later died (a 2.4G mouse sleeping /
     * reconnecting, or replugging it into the OTG port), M4/M5 silently stopped working until the
     * mapper was restarted. Retry every 5 s (one health tick), quietly.
     */
    private suspend fun maintainEvdevReader(backend: TierBackend) {
        if (evdevReader.isRunning) return
        val now = System.nanoTime()
        if (now - lastEvdevAttemptNanos < 5_000_000_000L) return
        lastEvdevAttemptNanos = now
        val shizukuOk = shizukuTier.isReady() ||
            (backend.tier != CaptureTier.SHIZUKU && shizukuTier.startIfPermitted())
        if (shizukuOk) evdevReader.start(quiet = true)
    }

    private suspend fun handleHealthCheck() {
        val backend = activeBackend ?: return
        maintainEvdevReader(backend)
        if (backend.isHealthy()) return
        val requested = _state.value.requestedTier
        val lower = PermissionTier.entries.filter { it.level < requested.level }.maxByOrNull { it.level }
            ?: PermissionTier.STANDARD
        eventLog.log(LogLevel.WARN, "Pipeline", "${requested.name} tier became unavailable; falling back to ${lower.name}")
        val ok = switchTierInternal(lower)
        // Note: requestedTier is intentionally left untouched here — it stays the tier the user
        // actually asked for, so the "Downgraded from X" chip and a later manual restart both
        // keep working. Only activeTier reflects the automatic fallback.
        _state.value = _state.value.copy(
            activeTier = if (ok) lower else _state.value.activeTier,
            message = "Switched down to ${lower.name.lowercase()} mode because the previous tier stopped working."
        )
    }

    private fun handleIdleCheck() {
        val backend = activeBackend ?: return
        if (backend.tier == CaptureTier.STANDARD) return // nothing expensive to release
        val minutes = cachedIdleTeardownMinutes
        val idleNanos = System.nanoTime() - lastEventAtNanos
        if (idleNanos > minutes * 60_000_000_000L) {
            // Release first: a key/button still logically "held" when we tear down the backend
            // that was going to send its UP event would otherwise be stuck forever.
            engine?.releaseAll()
            backend.stop()
            activeBackend = null
            engine = null
            eventLog.log(LogLevel.INFO, "Pipeline", "Idle teardown: released ${backend.tier.name} session after ${minutes}m of inactivity")
        }
    }

    /** Actor-confined: swaps the active backend/engine. @return true if the tier started. */
    private suspend fun switchTierInternal(tier: PermissionTier): Boolean {
        engine?.releaseAll()
        activeBackend?.stop()
        shizukuTier.stop() // also releases it if it was only borrowed for key output
        evdevReader.stop()
        activeBackend = null
        engine = null

        val backend = backendFor(tier)
        val started = backend.start()
        if (!started) return false // fields stay null: no stale backend/engine left behind

        activeBackend = backend
        // Accessibility/Standard/Root can't all type keys system-wide. If Shizuku is already
        // running AND already permitted, borrow it for key output only (never prompts here).
        val borrowShizuku = backend.tier != CaptureTier.SHIZUKU && shizukuTier.startIfPermitted()
        val sink = if (backend.tier == CaptureTier.SHIZUKU) backend.sink
        else FallbackSink(backend.sink, shizukuTier.sink) { shizukuTier.isReady() }
        eventLog.log(
            LogLevel.INFO, "Pipeline",
            if (borrowShizuku) "Key output for ${tier.name} will be sent through Shizuku"
            else if (backend.tier == CaptureTier.SHIZUKU) "Key output via Shizuku"
            else "Shizuku not running/permitted: key output (remap to a key) is NOT available on ${tier.name}"
        )
        val newEngine = MappingEngine(sink, scope) { resolved ->
            latencyMonitor.record(resolved.latencyNanos)
            if (!resolved.accepted) {
                eventLog.log(
                    LogLevel.WARN, "Dispatch",
                    "${tier.name} tier couldn't perform: ${resolved.binding.action::class.simpleName}"
                )
            }
        }
        newEngine.setProfile(currentProfile)
        engine = newEngine
        // With Shizuku available, also read the mouse's raw side-button presses so M4/M5 work in
        // every app, not just while Titan Mapper is open. Read-only: Android still also performs
        // Back/Forward itself.
        if (backend.tier == CaptureTier.SHIZUKU || borrowShizuku) {
            evdevReader.exclusive = settings.settings.first().exclusiveMouse
            evdevReader.start()
        }
        _state.value = _state.value.copy(activeTier = tier, message = null)
        eventLog.log(LogLevel.INFO, "Pipeline", "Started on ${tier.name} tier")
        return true
    }

    override fun isKeyBound(key: com.titanmapper.core.model.KeyCode): Boolean = engine?.isKeyBound(key) ?: false

    override fun isButtonBound(button: com.titanmapper.core.model.MouseButton): Boolean = engine?.isButtonBound(button) ?: false

    private fun backendFor(tier: PermissionTier): TierBackend = when (tier) {
        PermissionTier.STANDARD -> standardTier
        PermissionTier.ACCESSIBILITY -> accessibilityTier
        PermissionTier.SHIZUKU -> shizukuTier
        PermissionTier.ROOT -> rootTier
    }

    /** Mirrors the current idleTeardownMinutes setting so [handleIdleCheck] (actor-confined, and
     *  therefore not suspend) doesn't need to re-read DataStore; refreshed by [idleTickLoop]. */
    @Volatile private var cachedIdleTeardownMinutes: Int = 10

    private suspend fun healthCheckLoop() {
        while (true) {
            delay(HEALTH_CHECK_INTERVAL_MS)
            healthTicks.emit(Unit)
        }
    }

    /** Tears down expensive idle tiers (Shizuku binder, root shell) after sustained inactivity (Architecture §11). */
    private suspend fun idleTickLoop() {
        while (true) {
            val minutes = settings.settings.first().idleTeardownMinutes
            cachedIdleTeardownMinutes = minutes
            delay(minutes * 60_000L)
            idleTicks.emit(Unit)
        }
    }

    private companion object {
        const val HEALTH_CHECK_INTERVAL_MS = 5_000L
    }
}
