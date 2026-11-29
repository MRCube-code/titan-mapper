package com.titanmapper.service.tier

import com.titanmapper.core.model.CaptureTier
import com.titanmapper.core.model.DeviceClass
import com.titanmapper.core.model.DeviceFingerprint
import com.titanmapper.core.model.KeyAction
import com.titanmapper.core.model.MouseButton
import com.titanmapper.core.model.RawInputEvent
import com.titanmapper.core.model.ScrollDirection
import com.titanmapper.service.input.InputDeviceMonitor
import com.titanmapper.service.input.InputEventBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.BufferedInputStream
import java.io.DataInputStream

/**
 * Sees a mouse's Back/Forward (M4/M5) side buttons system-wide, without root, through Shizuku.
 *
 * Why this exists: Android hands a mouse's Back/Forward to the app on screen directly and never
 * shows them to an Accessibility service's key filter, so outside Titan Mapper's own window those
 * two buttons were invisible and a binding on them never fired. Shizuku runs commands as the
 * `shell` user, which (like `adb shell getevent`) may read `/dev/input/event*`; this streams the
 * kernel's raw evdev records for every mouse node and turns ONLY the side-button presses into
 * [RawInputEvent.Button] events. Nothing else is published (movement, other buttons, keyboard
 * keys), so it can't double up with the other capture paths; the bus also drops a Back/Forward
 * event repeated by two paths within a few milliseconds.
 *
 * Finding the mouse: first `/proc/bus/input/devices`; some ROMs (seen on a Redmi Note 13) deny the
 * shell user that file, so it falls back to `getevent -p`, which reads the event nodes directly.
 *
 * Default mode only READS, so Android also performs Back/Forward in the foreground app.
 *
 * Exclusive mode ([exclusive], Settings -> "Exclusive mouse"): [MouseGrabHelper] runs as the shell
 * user, grabs the node with EVIOCGRAB so Android stops receiving that mouse, and streams its raw
 * events here. Then ALL buttons, motion and wheel are published (and nothing else sees them), at the
 * price that the mouse no longer works as a normal pointer. Nothing is re-injected; the touch-control
 * mapper is meant to consume it. The grab ends when the helper process ends (stop(), app death,
 * unplug), never persists.
 */
class ShizukuEvdevReader(
    private val bus: InputEventBus,
    /** Path of this app's APK; the exclusive-mouse helper process loads [MouseGrabHelper] from it. */
    private val apkPath: () -> String,
    private val log: (String) -> Unit
) {
    /**
     * When true (read when a node starts streaming), the mouse is taken exclusively through
     * [MouseGrabHelper] and ALL its buttons, motion and wheel are published; otherwise it's the
     * read-only side-button reader. Change it, then stop()/start() to apply.
     */
    @Volatile var exclusive = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val processes = java.util.Collections.synchronizedSet(HashSet<Process>())
    private var job: Job? = null

    /** True while at least one node is still being streamed. */
    val isRunning: Boolean get() = job?.isActive == true

    /**
     * @param quiet suppress the failure messages (used by the periodic retry so an unplugged mouse
     * doesn't fill the event log).
     * @return true if at least one mouse node is being streamed.
     */
    suspend fun start(quiet: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (job?.isActive == true) return@withContext true
        val nodes = try {
            listMouseNodes(quiet)
        } catch (t: Throwable) {
            if (!quiet) log("Couldn't list input devices through Shizuku: ${t.javaClass.simpleName}: ${t.message}")
            return@withContext false
        }
        if (nodes.isEmpty()) {
            if (!quiet) log("No mouse input node found. M4/M5 are only seen while Titan Mapper is open.")
            return@withContext false
        }
        job = scope.launch { nodes.map { node -> launch { stream(node) } }.joinAll() }
        log("Watching ${nodes.size} mouse node(s) for M4/M5 through Shizuku: ${nodes.joinToString { it.path }}")
        true
    }

    fun stop() {
        job?.cancel()
        job = null
        // A blocked readFully() only returns once the process dies, so destroy them directly.
        val running = synchronized(processes) { ArrayList(processes) }
        running.forEach { it.destroy() }
    }

    private fun shell(command: String): Process {
        // Shizuku.newProcess is private/deprecated in API 13.x but still present; call it reflectively.
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
        )
        method.isAccessible = true
        return method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
    }

    /** Runs a short command and returns (stdout, stderr). */
    private fun run(command: String): Pair<String, String> {
        val process = shell(command)
        try {
            val out = process.inputStream.bufferedReader().readText()
            val err = process.errorStream.bufferedReader().readText().trim()
            return out to err
        } finally {
            process.destroy()
        }
    }

    private fun listMouseNodes(quiet: Boolean = false): List<Node> {
        val (procOut, procErr) = run("cat /proc/bus/input/devices")
        var seen = emptyList<String>()
        if (procOut.isNotBlank()) {
            val (nodes, all) = parseProcDevices(procOut)
            if (nodes.isNotEmpty()) return nodes
            seen = all
        }
        // /proc/bus/input/devices unreadable (or no pointer in it): ask getevent, which opens the
        // event nodes itself. 2>&1 so a permission error shows up in the text we log.
        val (getOut, _) = run("getevent -p 2>&1")
        val (nodes, all) = parseGetevent(getOut)
        if (nodes.isNotEmpty()) return nodes
        if (all.isNotEmpty()) seen = all
        if (!quiet) log(
            "Couldn't find the mouse. /proc/bus/input/devices: " +
                (if (procOut.isBlank()) "unreadable (${procErr.ifEmpty { "empty" }})" else "no pointing device") +
                "; getevent -p: " +
                (if (all.isNotEmpty()) "saw ${all.joinToString()}" else getOut.trim().take(300).ifEmpty { "no output" })
        )
        return emptyList()
    }

    /** @return (pointing devices, every device seen for diagnostics) from /proc/bus/input/devices text. */
    private fun parseProcDevices(text: String): Pair<List<Node>, List<String>> {
        val nodes = mutableListOf<Node>()
        val seen = mutableListOf<String>()
        var name = ""; var vendor = 0; var product = 0; var handlers = ""; var rel = 0L
        for (line in (text + "\n\n").lines()) {
            when {
                line.startsWith("N: Name=") -> name = line.substringAfter("=").trim('"')
                line.startsWith("I: ") -> {
                    Regex("Vendor=([0-9a-fA-F]+)").find(line)?.let { vendor = it.groupValues[1].toInt(16) }
                    Regex("Product=([0-9a-fA-F]+)").find(line)?.let { product = it.groupValues[1].toInt(16) }
                }
                line.startsWith("H: Handlers=") -> handlers = line.substringAfter("=")
                // B: REL=<hex words, most significant first>; the last word holds REL_X (bit 0) and REL_Y (bit 1).
                line.startsWith("B: REL=") ->
                    rel = line.substringAfter("=").trim().split(' ').lastOrNull()?.toLongOrNull(16) ?: 0L
                line.isBlank() -> {
                    val event = Regex("event\\d+").find(handlers)?.value
                    if (event != null && name.isNotBlank()) {
                        seen += "$name($event${if (rel != 0L) ",REL" else ""})"
                        // Many Android kernels never print a "mouse" handler (no mousedev), so don't rely
                        // on it: a pointing device is one that reports relative X and Y movement.
                        if (handlers.contains("mouse") || (rel and 3L) == 3L) {
                            nodes += Node("/dev/input/$event", name, vendor, product)
                        }
                    }
                    name = ""; vendor = 0; product = 0; handlers = ""; rel = 0L
                }
            }
        }
        return nodes to seen
    }

    /**
     * Parses `getevent -p`:
     *   add device 2: /dev/input/event5
     *     bus:      0003
     *     vendor    1ea7
     *     product   0066
     *     name:     "2.4G Mouse"
     *     events:
     *       KEY (0001): 0110 0111 ...
     *       REL (0002): 0000 0001 0008      (or names: REL_X REL_Y REL_WHEEL with -l)
     */
    private fun parseGetevent(text: String): Pair<List<Node>, List<String>> {
        val nodes = mutableListOf<Node>()
        val seen = mutableListOf<String>()
        var path = ""; var name = ""; var vendor = 0; var product = 0; var pointer = false
        fun flush() {
            if (path.isNotEmpty()) {
                seen += "${name.ifEmpty { "?" }}(${path.substringAfterLast('/')}${if (pointer) ",REL" else ""})"
                if (pointer) nodes += Node(path, name.ifEmpty { path }, vendor, product)
            }
            path = ""; name = ""; vendor = 0; product = 0; pointer = false
        }
        for (raw in text.lines()) {
            val line = raw.trim()
            when {
                line.startsWith("add device") -> {
                    flush()
                    path = line.substringAfter(": ", "").trim()
                    if (!path.startsWith("/dev/input/event")) path = ""
                }
                line.startsWith("name:") -> name = line.substringAfter(":").trim().trim('"')
                line.startsWith("vendor") -> vendor = line.substringAfter("vendor").trim().split(' ').firstOrNull()?.toIntOrNull(16) ?: 0
                line.startsWith("product") -> product = line.substringAfter("product").trim().split(' ').firstOrNull()?.toIntOrNull(16) ?: 0
                line.startsWith("REL") -> {
                    val codes = line.substringAfter(":").trim().split(Regex("\\s+"))
                    val hasX = "0000" in codes || "REL_X" in codes
                    val hasY = "0001" in codes || "REL_Y" in codes
                    if (hasX && hasY) pointer = true
                }
            }
        }
        flush()
        return nodes to seen
    }

    private suspend fun stream(node: Node) {
        val fingerprint = DeviceFingerprint(
            stableId = InputDeviceMonitor.stableId(node.vendor, node.product, node.name),
            vendorId = node.vendor,
            productId = node.product,
            deviceName = node.name,
            deviceClass = DeviceClass.MOUSE
        )
        var process: Process? = null
        try {
            val wantGrab = exclusive
            process = shell(
                if (wantGrab) "CLASSPATH='${apkPath()}' exec app_process /system/bin ${MouseGrabHelper::class.java.name} '${node.path}'"
                else "cat '${node.path}'"
            )
            processes += process
            // struct input_event is 24 bytes for a 64-bit reader, 16 for a 32-bit one; plain `cat` runs
            // with the same bitness as this app. The helper reports its own size in its status line.
            var size = if (android.os.Process.is64Bit()) 24 else 16
            val raw = BufferedInputStream(process.inputStream, 24 * 64)
            var grabbed = false
            if (wantGrab) {
                val status = readStatusLine(raw)
                val parts = status.split(' ', limit = 3)
                parts.getOrNull(1)?.toIntOrNull()?.let { size = it }
                grabbed = parts[0] == "GRABBED"
                log(
                    if (grabbed) "Exclusive mouse ON for ${node.name} (${node.path}): Android no longer sees this mouse until the mapper stops."
                    else "Couldn't take exclusive control of ${node.name}: ${parts.getOrNull(2) ?: status}. Reading only (Android still sees the mouse)."
                )
            }
            val base = size - 8 // type @ base, code @ base+2, value @ base+4
            val input = DataInputStream(raw)
            val record = ByteArray(size)
            var dx = 0
            var dy = 0
            while (currentCoroutineContext().isActive) {
                input.readFully(record)
                val type = u16(record, base)
                val code = u16(record, base + 2)
                val value = s32(record, base + 4)
                when (type) {
                    EV_KEY -> {
                        if (value == 2) continue // kernel auto-repeat
                        // Side buttons are always published. Left/right/middle only when we own the mouse:
                        // otherwise the app window / Accessibility already report them and they'd double up.
                        val button = sideButtonFor(code) ?: (if (grabbed) pointerButtonFor(code) else null) ?: continue
                        bus.publish(
                            RawInputEvent.Button(
                                fingerprint, System.nanoTime(), CaptureTier.SHIZUKU, button,
                                if (value == 1) KeyAction.DOWN else KeyAction.UP
                            )
                        )
                    }
                    EV_REL -> if (grabbed) {
                        when (code) {
                            REL_X -> dx += value
                            REL_Y -> dy += value
                            REL_WHEEL -> if (value != 0) bus.publish(
                                RawInputEvent.Scroll(
                                    fingerprint, System.nanoTime(), CaptureTier.SHIZUKU,
                                    if (value > 0) ScrollDirection.UP else ScrollDirection.DOWN,
                                    kotlin.math.abs(value).toFloat()
                                )
                            )
                            REL_HWHEEL -> if (value != 0) bus.publish(
                                RawInputEvent.Scroll(
                                    fingerprint, System.nanoTime(), CaptureTier.SHIZUKU,
                                    if (value > 0) ScrollDirection.RIGHT else ScrollDirection.LEFT,
                                    kotlin.math.abs(value).toFloat()
                                )
                            )
                        }
                    }
                    EV_SYN -> if (grabbed && code == SYN_REPORT && (dx != 0 || dy != 0)) {
                        bus.publish(
                            RawInputEvent.Motion(fingerprint, System.nanoTime(), CaptureTier.SHIZUKU, dx.toFloat(), dy.toFloat())
                        )
                        dx = 0
                        dy = 0
                    }
                }
            }
        } catch (e: Exception) {
            // One unreadable/disconnected node must not stop the others (or the app). Say why in the
            // log (e.g. "Permission denied") unless this is just our own stop().
            if (currentCoroutineContext().isActive) {
                val reason = try {
                    process?.errorStream?.bufferedReader()?.readText()?.trim().orEmpty()
                } catch (_: Exception) {
                    ""
                }
                log("Stopped reading ${node.path}: ${e.javaClass.simpleName}${if (reason.isNotEmpty()) " ($reason)" else ""}")
            }
        } finally {
            process?.let { processes -= it; it.destroy() }
        }
    }

    /** Reads the helper's first stdout line ("GRABBED 24" / "READONLY 24 reason"); EOF means it died. */
    private fun readStatusLine(input: java.io.InputStream): String {
        val text = StringBuilder()
        while (text.length < 400) {
            val b = input.read()
            if (b < 0) throw java.io.EOFException("helper exited before reporting status")
            if (b == '\n'.code) break
            text.append(b.toChar())
        }
        return text.toString().trim()
    }

    private fun pointerButtonFor(code: Int): MouseButton? = when (code) {
        BTN_LEFT -> MouseButton.LEFT
        BTN_RIGHT -> MouseButton.RIGHT
        BTN_MIDDLE -> MouseButton.MIDDLE
        else -> null
    }

    private fun sideButtonFor(code: Int): MouseButton? = when (code) {
        BTN_SIDE, BTN_BACK -> MouseButton.BACK
        BTN_EXTRA, BTN_FORWARD -> MouseButton.FORWARD
        else -> null
    }

    private fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun s32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private data class Node(val path: String, val name: String, val vendor: Int, val product: Int)

    private companion object {
        const val EV_SYN = 0x00
        const val EV_KEY = 0x01
        const val EV_REL = 0x02
        const val SYN_REPORT = 0
        const val REL_X = 0x00
        const val REL_Y = 0x01
        const val REL_HWHEEL = 0x06
        const val REL_WHEEL = 0x08
        // linux/input-event-codes.h
        const val BTN_LEFT = 0x110
        const val BTN_RIGHT = 0x111
        const val BTN_MIDDLE = 0x112
        const val BTN_FORWARD = 0x115
        const val BTN_BACK = 0x116
        const val BTN_SIDE = 0x113
        const val BTN_EXTRA = 0x114
    }
}
