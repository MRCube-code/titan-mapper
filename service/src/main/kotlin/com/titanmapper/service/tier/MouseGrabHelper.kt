package com.titanmapper.service.tier

import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Runs in its OWN process as the Shizuku `shell` user (started by [ShizukuEvdevReader] through
 * `CLASSPATH=<this apk> app_process /system/bin <this class> <evdev node>`). It is not part of the
 * app process and must not touch Android app APIs such as Context.
 *
 * What it does: opens one `/dev/input/eventN`, takes an exclusive grab (`EVIOCGRAB`, so the Android
 * input system stops receiving that device -- no Back/Forward, no cursor, no clicks), prints one status
 * line, then copies the node's raw `input_event` records to stdout for the app to parse.
 *
 * Safety: the grab lives only as long as this process. It exits (grab released by the kernel) when the
 * app closes our stdin, when the app or Shizuku dies, or when the device is unplugged.
 *
 * Status line (first line of stdout): `GRABBED <recordSize>` or `READONLY <recordSize> <reason>`.
 * If the grab fails it still streams events read-only, exactly like plain `cat`.
 */
object MouseGrabHelper {
    /** _IOW('E', 0x90, int). The kernel treats any non-null argument as "grab". */
    private const val EVIOCGRAB = 0x40044590

    @JvmStatic
    fun main(args: Array<String>) {
        val out = FileOutputStream(FileDescriptor.out)
        // Watchdog: the app holds our stdin open; when it closes/dies we get EOF and must let go at once.
        val watchdog = Thread {
            try {
                while (System.`in`.read() != -1) { /* ignore */ }
            } catch (_: Throwable) {
            }
            Runtime.getRuntime().halt(0)
        }
        watchdog.isDaemon = true
        watchdog.start()

        val size = if (android.os.Process.is64Bit()) 24 else 16
        val input = FileInputStream(args[0])
        val failure = grab(input.fd)
        val status = if (failure == null) "GRABBED $size\n" else "READONLY $size $failure\n"
        out.write(status.toByteArray())
        out.flush()

        val buffer = ByteArray(size * 32)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            out.write(buffer, 0, count)
            out.flush()
        }
    }

    /** @return null on success, otherwise a one-line reason. */
    private fun grab(fd: FileDescriptor): String? {
        return try {
            val os = Class.forName("libcore.io.Libcore").getField("os").get(null)
                ?: return "Libcore.os missing"
            var last: Throwable? = null
            for (method in os.javaClass.methods) {
                if (method.name != "ioctlInt") continue
                try {
                    when (method.parameterTypes.size) {
                        // Current Android: ioctlInt(fd, cmd) passes a non-null pointer, which EVIOCGRAB reads as "on".
                        2 -> method.invoke(os, fd, EVIOCGRAB)
                        // Older Android: ioctlInt(fd, cmd, Int32Ref).
                        3 -> {
                            val ref = Class.forName("android.system.Int32Ref")
                                .getConstructor(Int::class.javaPrimitiveType).newInstance(1)
                            method.invoke(os, fd, EVIOCGRAB, ref)
                        }
                        else -> continue
                    }
                    return null
                } catch (t: Throwable) {
                    last = t.cause ?: t
                }
            }
            if (last == null) "no usable ioctlInt" else "ioctl failed: ${last.javaClass.simpleName}: ${last.message}"
        } catch (t: Throwable) {
            "${t.javaClass.simpleName}: ${t.message}"
        }
    }
}
