package com.titanmapper.service.tier

import com.titanmapper.core.model.CaptureTier
import com.titanmapper.core.model.DeviceClass
import com.titanmapper.core.model.DeviceFingerprint
import com.titanmapper.core.model.KeyAction
import com.titanmapper.core.model.MouseButton
import com.titanmapper.core.model.RawInputEvent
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
 * Limitation (honest): this only READS. It cannot stop Android also performing Back/Forward in
 * the foreground app. Suppressing the original needs an exclusive grab (EVIOCGRAB) plus re-injecting
 * everything else, which is a separate, riskier piece of work.
 */
class ShizukuEvdevReader(
    private val bus: InputEventBus,
    private val log: (String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val processes = java.util.Collections.synchronizedSet(HashSet<Process>())
    private var job: Job? = null

    /** @return true if at least one mouse node is being streamed. */
    suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        if (job?.isActive == true) return@withContext true
        val nodes = try {
            listMouseNodes()
        } catch (t: Throwable) {
            log("Couldn't list input devices through Shizuku: ${t.javaClass.simpleName}: ${t.message}")
            return@withContext false
        }
        if (nodes.isEmpty()) {
            log("No mouse input node found (is the mouse connected?). M4/M5 are only seen while Titan Mapper is open.")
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

    private fun listMouseNodes(): List<Node> {
        val process = shell("cat /proc/bus/input/devices")
        val text = try {
            process.inputStream.bufferedReader().readText()
        } finally {
            process.destroy()
        }
        val nodes = mutableListOf<Node>()
        var name = ""; var vendor = 0; var product = 0; var handlers = ""
        for (line in (text + "\n\n").lines()) {
            when {
                line.startsWith("N: Name=") -> name = line.substringAfter("=").trim('"')
                line.startsWith("I: ") -> {
                    Regex("Vendor=([0-9a-fA-F]+)").find(line)?.let { vendor = it.groupValues[1].toInt(16) }
                    Regex("Product=([0-9a-fA-F]+)").find(line)?.let { product = it.groupValues[1].toInt(16) }
                }
                line.startsWith("H: Handlers=") -> handlers = line.substringAfter("=")
                line.isBlank() -> {
                    val event = Regex("event\\d+").find(handlers)?.value
                    if (event != null && name.isNotBlank() && handlers.contains("mouse")) {
                        nodes += Node("/dev/input/$event", name, vendor, product)
                    }
                    name = ""; vendor = 0; product = 0; handlers = ""
                }
            }
        }
        return nodes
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
            process = shell("cat '${node.path}'")
            processes += process
            // struct input_event is 24 bytes for a 64-bit reader, 16 for a 32-bit one; the `cat`
            // process runs with the same bitness as this app.
            val size = if (android.os.Process.is64Bit()) 24 else 16
            val base = size - 8 // type @ base, code @ base+2, value @ base+4
            val input = DataInputStream(BufferedInputStream(process.inputStream, size * 64))
            val record = ByteArray(size)
            while (currentCoroutineContext().isActive) {
                input.readFully(record)
                val type = u16(record, base)
                if (type != EV_KEY) continue
                val code = u16(record, base + 2)
                val value = s32(record, base + 4)
                if (value == 2) continue // kernel auto-repeat
                val button = sideButtonFor(code) ?: continue
                bus.publish(
                    RawInputEvent.Button(
                        fingerprint, System.nanoTime(), CaptureTier.SHIZUKU, button,
                        if (value == 1) KeyAction.DOWN else KeyAction.UP
                    )
                )
            }
        } catch (_: Exception) {
            // One unreadable/disconnected node must not stop the others (or the app).
        } finally {
            process?.let { processes -= it; it.destroy() }
        }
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
        const val EV_KEY = 0x01
        // linux/input-event-codes.h
        const val BTN_FORWARD = 0x115
        const val BTN_BACK = 0x116
        const val BTN_SIDE = 0x113
        const val BTN_EXTRA = 0x114
    }
}
