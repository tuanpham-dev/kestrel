package app.kestrel.linux.pad

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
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
 * program opening /dev/input/event<n> is connected to, `info/event<n>` what the device's ioctls answer.
 */
class PadDevice(private val dir: File, val n: Int) {
    val state = PadState()
    private val sock = File(dir, "input/event$n")
    private val info: ByteBuffer
    private val bound = LocalSocket()
    private val server: LocalServerSocket

    private class Client(val socket: LocalSocket) { val fd: FileDescriptor = socket.fileDescriptor; var missed = false }
    private val clients = ArrayList<Client>()
    private var closed = false

    init {
        removeFiles()
        for ((p, t) in PadFormat.files(n)) File(dir, p).apply { parentFile!!.mkdirs() }.writeText(t)
        for ((p, t) in PadFormat.links(n)) File(dir, p).apply { parentFile!!.mkdirs() }.let { Os.symlink(t, it.path) }
        val f = File(dir, "info/event$n")
        f.writeBytes(PadFormat.info(n))
        info = RandomAccessFile(f, "rw").use { it.channel.map(FileChannel.MapMode.READ_WRITE, 0, PadFormat.INFO_SIZE.toLong()) }.order(ByteOrder.LITTLE_ENDIAN)
        // last, as programs look when it appears; the change of its mode tells those that were faster than listen()
        bound.bind(LocalSocketAddress(sock.path, LocalSocketAddress.Namespace.FILESYSTEM))
        server = LocalServerSocket(bound.fileDescriptor)
        Os.chmod(sock.path, 432) // 0660
        thread(name = "kestrel-pad$n", isDaemon = true) { accept() }
    }

    private fun accept() {
        while (true) {
            val c = try { server.accept() } catch (_: Exception) { break }
            synchronized(clients) {
                clients.removeAll { gone(it).also { g -> if (g) shut(it) } }
                if (closed || clients.size >= MAX_CLIENTS) shut(Client(c)) else clients += Client(c)
            }
        }
    }

    private fun gone(c: Client): Boolean = try {
        val p = StructPollfd().apply { fd = c.fd; events = 0 }
        Os.poll(arrayOf(p), 0) > 0 && p.revents.toInt() and (OsConstants.POLLHUP or OsConstants.POLLERR) != 0
    } catch (_: ErrnoException) { true }

    private fun shut(c: Client) { try { c.socket.close() } catch (_: Exception) {} }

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
                val b = PadFormat.frame(events, now / 1000, now % 1000 * 1000, c.missed)
                try {
                    Os.sendto(c.fd, b, 0, b.size, MSG_DONTWAIT or MSG_NOSIGNAL, null, 0)
                    c.missed = false
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EAGAIN) c.missed = true else { shut(c); it.remove() }
                }
            }
        }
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
        val end = {
            synchronized(clients) { closed = true; clients.forEach { shut(it) }; clients.clear() }
        }
        if (now) end() else thread(name = "kestrel-pad$n-end", isDaemon = true) { Thread.sleep(LINGER_MS); end() }
        Log.i(Pads.TAG, "controller $n removed")
    }

    private fun removeFiles() {
        sock.delete()
        File(dir, "info/event$n").delete()
        for (p in PadFormat.links(n).keys + PadFormat.files(n).keys) File(dir, p).delete()
        // deepest first; File.delete takes only empty folders and never follows a link
        for (p in listOf("event$n", "id", "capabilities", "")) File(dir, "devs/input$n/$p").delete()
    }

    private companion object {
        const val MAX_CLIENTS = 32
        const val LINGER_MS = 1000L
        const val MSG_DONTWAIT = 0x40
        const val MSG_NOSIGNAL = 0x4000
    }
}
