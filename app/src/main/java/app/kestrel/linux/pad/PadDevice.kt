package app.kestrel.linux.pad

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.concurrent.thread

/**
 * Virtual controller [n], served to Linux from [dir] (bound into it by [Pads.binds]): `input/event<n>` is a socket that every
 * program opening /dev/input/event<n> is connected to, `info/event<n>` what the device's ioctls answer. [rumble] drives the
 * controller's motors, null when it has none. `input/js<n>` is a second socket, the same controller as a joystick device.
 */
class PadDevice(private val dir: File, val n: Int, private val rumble: ((Rumble) -> Unit)? = null) {
    val state = PadState()
    private val sock = File(dir, "input/event$n")
    private val info: ByteBuffer
    private val bound = LocalSocket()
    private val server: LocalServerSocket
    private val jsSock = File(dir, "input/js$n")
    private val jsBound = LocalSocket()
    private val jsServer: LocalServerSocket

    private class Client(val socket: LocalSocket, val js: Boolean) { val fd: FileDescriptor = socket.fileDescriptor; var missed = false }
    private val clients = ArrayList<Client>()
    private var closed = false

    init {
        try {
            removeFiles()
            for ((p, t) in PadFormat.files(n, rumble != null)) File(dir, p).apply { parentFile!!.mkdirs() }.writeText(t)
            for ((p, t) in PadFormat.links(n)) File(dir, p).apply { parentFile!!.mkdirs() }.let { Os.symlink(t, it.path) }
            val f = File(dir, "info/event$n")
            f.writeBytes(PadFormat.info(n, rumble != null))
            info = RandomAccessFile(f, "rw").use { it.channel.map(FileChannel.MapMode.READ_WRITE, 0, PadFormat.INFO_SIZE.toLong()) }.order(ByteOrder.LITTLE_ENDIAN)
            // last, as programs look when it appears; the change of its mode tells those that were faster than listen()
            bound.bind(LocalSocketAddress(sock.path, LocalSocketAddress.Namespace.FILESYSTEM))
            server = LocalServerSocket(bound.fileDescriptor)
            Os.chmod(sock.path, 432) // 0660
            jsBound.bind(LocalSocketAddress(jsSock.path, LocalSocketAddress.Namespace.FILESYSTEM))
            jsServer = LocalServerSocket(jsBound.fileDescriptor)
            Os.chmod(jsSock.path, 432)
        } catch (e: Exception) {
            // no half of a controller: neither its files, which games would list, nor the socket
            try { bound.close() } catch (_: Exception) {}
            try { jsBound.close() } catch (_: Exception) {}
            removeFiles()
            throw e
        }
        thread(name = "kestrel-pad$n", isDaemon = true) { accept(server, false) }
        thread(name = "kestrel-pad$n-js", isDaemon = true) { accept(jsServer, true) }
    }

    private fun accept(server: LocalServerSocket, js: Boolean) {
        while (true) {
            val c = try { server.accept() } catch (_: Exception) { break }
            val client = Client(c, js)
            val taken = synchronized(clients) {
                // the joystick device says how everything stands before anything changes
                (!closed && clients.size < MAX_CLIENTS && (!js || write(client, PadFormat.jsInit(info, SystemClock.uptimeMillis())))).also { if (it) clients += client }
            }
            if (taken) thread(name = "kestrel-pad$n-in", isDaemon = true) { listen(client) } else shut(client)
        }
    }

    /** Reads what the program writes (vibration) until it closes the device. */
    private fun listen(c: Client) {
        val r = RumbleReader()
        val b = ByteArray(24)
        val buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        try {
            val s = java.io.DataInputStream(c.socket.inputStream)
            while (true) {
                s.readFully(b)
                r.event(buf.getLong(0), buf.getShort(16).toInt() and 0xffff, buf.getShort(18).toInt() and 0xffff, buf.getInt(20))?.let {
                    rumble?.invoke(it)
                    // a program that floods the motors waits for them; nothing is dropped, so a stop always arrives
                    if (rumble != null) Thread.sleep(RUMBLE_GAP_MS)
                }
            }
        } catch (_: java.io.IOException) {}
        r.end()?.let { rumble?.invoke(it) }
        synchronized(clients) { clients.remove(c) }
        shut(c)
    }

    // shutdown first: it wakes the reader, a close alone would not
    private fun shut(c: Client) {
        try { c.socket.shutdownInput() } catch (_: Exception) {}
        try { c.socket.close() } catch (_: Exception) {}
    }

    /** Sends [events] as one frame. Never blocks: a program that does not read misses events, and is told so with the next ones. */
    fun send(events: List<PadEvent>) {
        if (events.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(clients) {
            if (closed) return
            for (e in events) PadFormat.update(info, e)
            val it = clients.iterator()
            while (it.hasNext()) {
                val c = it.next()
                // one that missed events is told: the joystick device by everything as it now stands
                val b = when {
                    !c.js -> PadFormat.frame(events, now / 1000, now % 1000 * 1000, c.missed)
                    c.missed -> PadFormat.jsInit(info, SystemClock.uptimeMillis())
                    else -> PadFormat.jsFrame(events, SystemClock.uptimeMillis())
                }
                if (!write(c, b)) { shut(c); it.remove() }
            }
        }
    }

    /** Sends [b] without blocking; a full queue is remembered in [Client.missed]. False when the program is gone. */
    private fun write(c: Client, b: ByteArray): Boolean = try {
        Os.sendto(c.fd, b, 0, b.size, MSG_DONTWAIT or MSG_NOSIGNAL, null, 0)
        c.missed = false
        true
    } catch (e: ErrnoException) {
        (e.errno == OsConstants.EAGAIN).also { if (it) c.missed = true }
    }

    /**
     * Unplugs it. Programs see its file go first and close it themselves; only then ([LINGER_MS]) do their connections end, as an
     * ended one is always readable and would keep a program busy that has not noticed yet.
     */
    fun close(now: Boolean = false) {
        send(state.neutral())
        removeFiles()
        try { Os.shutdown(bound.fileDescriptor, OsConstants.SHUT_RDWR) } catch (_: ErrnoException) {}
        try { bound.close() } catch (_: Exception) {}
        try { Os.shutdown(jsBound.fileDescriptor, OsConstants.SHUT_RDWR) } catch (_: ErrnoException) {}
        try { jsBound.close() } catch (_: Exception) {}
        val end = {
            synchronized(clients) { closed = true; clients.forEach { shut(it) }; clients.clear() }
        }
        if (now) end() else thread(name = "kestrel-pad$n-end", isDaemon = true) { Thread.sleep(LINGER_MS); end() }
        Log.i(Pads.TAG, "controller $n removed")
    }

    private fun removeFiles() {
        sock.delete()
        jsSock.delete()
        File(dir, "info/event$n").delete()
        for (p in PadFormat.links(n).keys + PadFormat.files(n).keys) File(dir, p).delete()
        // deepest first; File.delete takes only empty folders and never follows a link
        for (p in listOf("event$n", "js$n", "id", "capabilities", "")) File(dir, "devs/input$n/$p").delete()
    }

    private companion object {
        const val MAX_CLIENTS = 32
        const val LINGER_MS = 1000L
        const val RUMBLE_GAP_MS = 4L
        const val MSG_DONTWAIT = 0x40
        const val MSG_NOSIGNAL = 0x4000
    }
}
