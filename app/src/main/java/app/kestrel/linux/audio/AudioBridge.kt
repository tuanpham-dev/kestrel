package app.kestrel.linux.audio

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import app.kestrel.linux.session.Paths
import java.io.File
import java.io.FileDescriptor
import kotlin.concurrent.thread

/**
 * Linux audio through Android. PipeWire's pipe-tunnel sink writes 48 kHz stereo
 * S16LE into the FIFO `run/audio-out`; this plays it with a low-latency [AudioTrack]. While a
 * Linux app records, PipeWire's source reads 48 kHz mono from `run/audio-in`, fed here from an
 * [AudioRecord] that runs only then.
 *
 * Delay is bounded by dropping output queued beyond four PipeWire cycles in the FIFO and by using
 * only one cycle plus two hardware bursts of the AudioTrack's buffer (more after underruns). Android audio focus: losing it (a call) stops output and asks
 * Linux media players to pause (MPRIS, through kestrel-launchd); they resume when it returns.
 */
class AudioBridge(private val ctx: Context, private val paths: Paths) {
    @Volatile private var running = false
    private var out: Thread? = null
    private var mic: Thread? = null
    private val am = ctx.getSystemService(AudioManager::class.java)
    @Volatile private var focused = false
    /** Focus was lost while playing: players were asked to pause and get "play" on regain. */
    @Volatile private var pausedForFocus = false

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
        .build()

    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attrs)
        .setOnAudioFocusChangeListener { change ->
            // while a tap is set (the sound goes to the tap instead of the speaker): `focused` stays current, but Linux players are left alone (no media calls)
            val tapped = tap != null
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    focused = false
                    if (!tapped && !pausedForFocus) { pausedForFocus = true; media("pause") }
                }
                // for good (another player took over): players pause and stay paused, and
                // nothing waits for a GAIN that will not come
                AudioManager.AUDIOFOCUS_LOSS -> {
                    focused = false
                    if (!tapped) media("pause")
                    pausedForFocus = false
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    focused = true
                    if (pausedForFocus) { pausedForFocus = false; if (!tapped) media("play") }
                }
                // ducking: Linux keeps playing at its own volume
            }
        }
        .build()

    fun start() {
        if (running) return
        running = true
        out = thread(name = "kestrel-audio-out") { runOutput() }
        mic = thread(name = "kestrel-audio-in") { runInput() }
    }

    fun stop() {
        running = false
        out?.interrupt(); mic?.interrupt()
        out = null; mic = null
        if (focused) { am.abandonAudioFocusRequest(focusRequest); focused = false }
        pausedForFocus = false
    }

    /** Opens a FIFO PipeWire created (waiting for it while the session starts); null when stopped. */
    private fun openFifo(name: String, flags: Int, size: Int): FileDescriptor? {
        val f = File(paths.run, name)
        while (running) {
            if (f.exists()) {
                try {
                    // the directory is the guest's too: never through a symlink, and only a FIFO
                    val fd = Os.open(f.path, flags or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 0)
                    if (!OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)) {
                        Os.close(fd)
                        Log.w(TAG, "$name is not a FIFO")
                        try { Thread.sleep(2000) } catch (e: InterruptedException) { return null }
                        continue
                    }
                    try { Os.fcntlInt(fd, F_SETPIPE_SZ, size) } catch (e: ErrnoException) {}
                    return fd
                } catch (e: ErrnoException) {
                    Log.w(TAG, "open $name: $e")
                }
            }
            try { Thread.sleep(500) } catch (e: InterruptedException) { return null }
        }
        return null
    }

    // ---- output ------------------------------------------------------------------------------

    /** Output sessions, one per FIFO (a new one when PipeWire makes a new FIFO). */
    private fun runOutput() { while (running && outputSession()) {} }

    /** Plays from the FIFO until stopped (false) or until PipeWire replaced it (true). */
    private fun outputSession(): Boolean {
        // O_RDWR: never blocks on open, and never sees end-of-file when PipeWire restarts
        val fd = openFifo("audio-out", OsConstants.O_RDWR, PIPE_BYTES) ?: return false
        val buf = ByteArray(PIPE_BYTES) // a read takes everything queued: its size is the backlog
        var track: AudioTrack? = null
        var silentSince = 0L
        var wasTapped = false
        try {
            while (running) {
                // while a tap is set (the sound goes to the tap instead of the speaker): on the transition the track goes, focus is given up (the request leaves
                // Android's stack, also after a transient loss) and players paused for a loss are resumed
                if (tap != null) {
                    if (!wasTapped) {
                        wasTapped = true
                        if (track != null) track = release(track)
                        if (focused || pausedForFocus) { am.abandonAudioFocusRequest(focusRequest); focused = false }
                        if (pausedForFocus) { pausedForFocus = false; media("play") }
                    }
                } else wasTapped = false
                // wait up to 200 ms for Linux audio; idle output stops the track
                if (!readable(fd, 200)) {
                    if (track != null && System.nanoTime() - silentSince > IDLE_NS) { track = release(track) }
                    // PipeWire made a new FIFO (it restarted): follow it
                    if (replaced(fd, "audio-out")) return true
                    continue
                }
                var n = try { Os.read(fd, buf, 0, buf.size) } catch (e: ErrnoException) { if (e.errno == OsConstants.EAGAIN) 0 else throw e }
                if (n <= 0) continue
                // more queued than MAX_BACKLOG (clock drift built it up): keep only the newest
                var off = 0
                if (n > MAX_BACKLOG) { off = (n - KEEP_BACKLOG) and 3.inv(); n -= off; dropped += off }
                // tapped: the PCM goes to the tap and the speaker stays silent; no focus, no track
                val tapped = tap
                if (tapped != null) {
                    tapped(buf, off, n)
                    continue
                }
                val silent = isSilent(buf, off, n)
                val now = System.nanoTime()
                if (!silent) silentSince = now
                if (track == null) {
                    if (silent) continue // nothing to hear: do not wake the speaker
                    if (!focused) focused = am.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                    track = newTrack()
                    silentSince = now
                } else if (silent && now - silentSince > IDLE_NS) {
                    track = release(track)
                    continue
                }
                // audible Linux audio without focus (refused during a call, or lost for good):
                // ask again now and then; until granted the audio is dropped
                if (!focused && !silent && !pausedForFocus && now - lastFocusAsk > 2_000_000_000L) {
                    lastFocusAsk = now
                    focused = am.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                }
                if (focused) { track.write(buf, off, n, AudioTrack.WRITE_BLOCKING); tune(track) }
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "output stopped: $e")
        } finally {
            track?.let { release(it) }
            try { Os.close(fd) } catch (e: ErrnoException) {}
        }
        return false
    }

    private fun newTrack(): AudioTrack {
        val fmt = AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(fmt)
            .setBufferSizeInBytes(min)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        // the allocated buffer is large; the part in use starts at one PipeWire cycle (Linux
        // delivers a cycle at a time) plus two hardware bursts, and grows by a burst whenever the
        // track underruns (see tune())
        burst = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull()?.takeIf { it > 0 } ?: 192
        t.setBufferSizeInFrames(CYCLE_FRAMES + burst * 2)
        underruns = t.underrunCount
        lastTune = System.nanoTime()
        t.play()
        Log.i(TAG, "output on: ${t.bufferSizeInFrames} of ${t.bufferCapacityInFrames} frames in use (burst $burst), low latency ${t.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY}")
        return t
    }

    /** Bytes of Linux audio dropped to bound the delay (logged when the output goes idle). */
    private var dropped = 0L
    private var lastFocusAsk = 0L
    private var burst = 192
    private var underruns = 0
    private var lastTune = 0L

    /** Once a second: underruns since the last check grow the buffer in use by a burst (up to two cycles more). */
    private fun tune(t: AudioTrack) {
        val now = System.nanoTime()
        if (now - lastTune < 1_000_000_000L) return
        lastTune = now
        val u = t.underrunCount
        if (u > underruns && t.bufferSizeInFrames < CYCLE_FRAMES * 3 + burst * 2) {
            val size = t.setBufferSizeInFrames(t.bufferSizeInFrames + burst)
            Log.i(TAG, "underruns ${u - underruns}: buffer in use now $size frames")
        }
        underruns = u
    }

    private fun release(t: AudioTrack): AudioTrack? {
        try { t.pause(); t.flush(); t.release() } catch (e: Exception) {}
        Log.i(TAG, "output idle (dropped ${dropped / 4} frames to bound the delay)")
        dropped = 0
        if (focused && !pausedForFocus) { am.abandonAudioFocusRequest(focusRequest); focused = false }
        return null
    }

    // ---- microphone --------------------------------------------------------------------------

    /**
     * The source reads the FIFO only while a Linux app records. The FIFO is kept full of silence;
     * when a page of it is free (POLLOUT: PipeWire read some), the rest of the silence is taken
     * back out and recording starts; when writes stall for a second (nobody reads), recording
     * stops and the FIFO is filled again. The source keeps some data queued for its own rate
     * matching, so the FIFO must be several pages for POLLOUT to ever fire.
     */
    private fun runInput() { while (running && inputSession()) {} }

    /** Feeds the microphone FIFO until stopped (false) or until PipeWire replaced it (true). */
    private fun inputSession(): Boolean {
        val fd = openFifo("audio-in", OsConstants.O_RDWR or OsConstants.O_NONBLOCK, MIC_PIPE_BYTES) ?: return false
        val silence = ByteArray(MIC_PIPE_BYTES)
        try {
            while (running) {
                fill(fd, silence)
                // wait for a reader
                if (!writable(fd, 1000)) {
                    if (replaced(fd, "audio-in")) return true
                    continue
                }
                if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    Log.w(TAG, "a Linux app records but the microphone permission is not granted: sending silence")
                    MicPermission.ask(ctx)
                    while (running && writable(fd, 200)) fill(fd, silence)
                    continue
                }
                // a reader: the silence still queued would delay the microphone, take it back out
                // (this end is open read-write too)
                drain(fd)
                record(fd)
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "input stopped: $e")
        } finally {
            try { Os.close(fd) } catch (e: ErrnoException) {}
        }
        return false
    }

    private fun record(fd: FileDescriptor) {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION) // unprocessed where offered
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(min, 4096))
                .build()
        } catch (e: SecurityException) { return } catch (e: Exception) { Log.e(TAG, "microphone: $e"); return }
        val buf = ByteArray(960) // 10 ms
        var stalledSince = 0L
        try {
            rec.startRecording()
            Log.i(TAG, "microphone on")
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) break
                val w = try { Os.write(fd, buf, 0, n) } catch (e: ErrnoException) { if (e.errno == OsConstants.EAGAIN) 0 else throw e }
                if (w > 0) { stalledSince = 0; continue }
                // nobody reads: Linux stopped recording
                val now = System.nanoTime()
                if (stalledSince == 0L) stalledSince = now
                else if (now - stalledSince > 1_000_000_000L) break
            }
        } finally {
            try { rec.stop() } catch (e: Exception) {}
            rec.release()
            Log.i(TAG, "microphone off")
        }
    }

    /** Whether the FIFO at [name] is no longer the one [fd] has open (PipeWire made a new one). */
    private fun replaced(fd: FileDescriptor, name: String): Boolean = try {
        val open = Os.fstat(fd)
        val now = Os.lstat(File(paths.run, name).path)
        open.st_ino != now.st_ino || open.st_dev != now.st_dev
    } catch (e: ErrnoException) { true }

    private fun drain(fd: FileDescriptor) {
        val b = ByteArray(MIC_PIPE_BYTES)
        try { while (Os.read(fd, b, 0, b.size) > 0) {} } catch (e: ErrnoException) {}
    }

    private fun fill(fd: FileDescriptor, silence: ByteArray) {
        try { while (Os.write(fd, silence, 0, silence.size) > 0) {} } catch (e: ErrnoException) {}
    }

    // ---- helpers -----------------------------------------------------------------------------

    private fun readable(fd: FileDescriptor, ms: Int) = poll(fd, OsConstants.POLLIN.toShort(), ms)
    private fun writable(fd: FileDescriptor, ms: Int) = poll(fd, OsConstants.POLLOUT.toShort(), ms)

    private fun poll(fd: FileDescriptor, events: Short, ms: Int): Boolean {
        val p = StructPollfd().apply { this.fd = fd; this.events = events }
        return try { Os.poll(arrayOf(p), ms) > 0 && (p.revents.toInt() and events.toInt()) != 0 } catch (e: ErrnoException) { false }
    }

    private fun isSilent(b: ByteArray, off: Int, n: Int): Boolean {
        for (i in off until off + n) if (b[i].toInt() != 0) return false
        return true
    }

    /** Asks Linux media players to pause or play (MPRIS through kestrel-launchd). */
    private fun media(verb: String) {
        thread(name = "kestrel-media") {
            app.kestrel.linux.window.GuestApps(paths).media(verb == "play")
        }
    }

    companion object {
        /** Receives the 48 kHz stereo S16LE bytes (array, offset, length) while a tap is set (the sound goes to the tap instead of the speaker). */
        @Volatile var tap: ((ByteArray, Int, Int) -> Unit)? = null

        private const val TAG = "kestrel-audio"
        private const val RATE = 48000
        private const val F_SETPIPE_SZ = 1031
        /** FIFO size: several 512-frame cycles, so late PipeWire wakeups lose nothing. */
        private const val PIPE_BYTES = 16384
        /** PipeWire's cycle (default.clock.quantum in kestrel-android.conf). */
        private const val CYCLE_FRAMES = 512
        /** Backlog in the FIFO beyond which old output is dropped (4 cycles), and what is kept (2). */
        private const val MAX_BACKLOG = CYCLE_FRAMES * 4 * 4
        private const val KEEP_BACKLOG = CYCLE_FRAMES * 4 * 2
        /** Microphone FIFO (≈ 170 ms of 48 kHz mono), kept full of silence while idle. */
        private const val MIC_PIPE_BYTES = 16384
        /** Silence this long stops the output (the speaker amplifier sleeps). */
        private const val IDLE_NS = 2_000_000_000L
    }
}
