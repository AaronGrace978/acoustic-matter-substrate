package ams.substrate.android

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import ams.substrate.dsp.Resampler
import ams.substrate.modem.ModemConfig
import ams.substrate.modem.Profile
import ams.substrate.modem.ReceivedPacket
import ams.substrate.transfer.Link
import ams.substrate.transfer.Outgoing
import ams.substrate.transfer.Progress
import ams.substrate.transfer.Received
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Process-wide engine: one sender queue (speaker) and one listener (microphone). Survives activity
 * recreation. All callbacks are posted to the main thread.
 */
object Hub {
    interface Ui {
        fun onReceived(item: SavedItem)
        fun onIncoming(p: Progress)
        fun onPacket(p: ReceivedPacket)
        fun onLevel(rms: Float)
        fun onSend(item: Outgoing?, sent: Int, total: Int, round: Int, queued: Int)
        fun onError(msg: String)
    }

    class SavedItem(val name: String, val mime: String, val uri: Uri?, val text: String?, val size: Int, val isMessage: Boolean)

    private val main = Handler(Looper.getMainLooper())
    var ui: Ui? = null
    private lateinit var app: Context

    val history = ArrayList<SavedItem>()
    val incoming = LinkedHashMap<Int, Progress>()

    private class Job(val item: Outgoing, val profile: Profile, val rounds: Int)
    private val queue = LinkedBlockingQueue<Job>()
    private val cancel = AtomicBoolean(false)
    private val lock = Any()
    private val listener = Link.Listener(
        onComplete = { r -> handleReceived(r) },
        onProgress = { p -> main.post { incoming[p.tid] = p; ui?.onIncoming(p) } },
        onPacket = { p -> main.post { ui?.onPacket(p) } },
    )
    @Volatile private var recording = false
    @Volatile private var generation = 0
    private var recThread: Thread? = null
    private var started = false

    fun init(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        thread(name = "sender", isDaemon = true) { senderLoop() }
    }

    // ---------------- sending ----------------

    fun enqueue(item: Outgoing, profile: Profile, rounds: Int) {
        synchronized(lock) { listener.assembler.ignore(item.tid) }
        queue.put(Job(item, profile, rounds))
        post { ui?.onSend(null, 0, 0, 0, queue.size) }
    }

    fun stopSending() { queue.clear(); cancel.set(true) }

    private fun newTrack(): AudioTrack {
        val rate = ModemConfig.SAMPLE_RATE
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(min, rate / 4 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun senderLoop() {
        while (true) {
            val job = queue.take()
            cancel.set(false)
            var track: AudioTrack? = null
            try {
                track = newTrack()
                track.play()
                val t = track
                Link.render(job.item, job.profile, job.rounds, { cancel.get() },
                    { s, total, r -> post { ui?.onSend(job.item, s, total, r, queue.size) } }) { pcm ->
                    val sh = ShortArray(pcm.size) { (pcm[it].coerceIn(-1f, 1f) * 32767).toInt().toShort() }
                    var off = 0
                    while (off < sh.size && !cancel.get()) {
                        val n = t.write(sh, off, sh.size - off)
                        if (n < 0) throw IllegalStateException("AudioTrack write error $n")
                        off += n
                    }
                }
                if (!cancel.get()) {
                    // let the buffered tail play out
                    Thread.sleep(400)
                }
            } catch (e: Exception) {
                post { ui?.onError("Speaker: ${e.message}") }
            } finally {
                try { track?.stop(); track?.release() } catch (_: Exception) {}
                post { ui?.onSend(null, 0, 0, 0, queue.size) }
            }
        }
    }

    fun volumeLow(): Boolean {
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val v = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return v < am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * 0.6
    }

    // ---------------- listening ----------------

    val isListening get() = recording

    @SuppressLint("MissingPermission")
    fun startListening(): Boolean {
        if (recording) return true
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        // UNPROCESSED bypasses noise suppression / AGC, which otherwise eat our tones.
        val sources = buildList {
            if (am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true") add(MediaRecorder.AudioSource.UNPROCESSED)
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            add(MediaRecorder.AudioSource.MIC)
        }
        var rec: AudioRecord? = null
        var rate = 0
        outer@ for (src in sources) for (r in intArrayOf(ModemConfig.SAMPLE_RATE, 44_100)) {
            try {
                val min = AudioRecord.getMinBufferSize(r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) continue
                val a = AudioRecord(src, r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, r * 2))
                if (a.state == AudioRecord.STATE_INITIALIZED) { rec = a; rate = r; break@outer }
                a.release()
            } catch (_: Exception) {}
        }
        val record = rec ?: run { post { ui?.onError("Couldn't open the microphone") }; return false }
        recording = true
        val gen = ++generation
        record.startRecording()
        recThread = thread(name = "mic", isDaemon = true) {
            val resampler = Resampler(rate, ModemConfig.SAMPLE_RATE)
            val buf = ShortArray(rate / 25)
            var lastLevel = 0L
            try {
                while (recording && gen == generation) {
                    val n = record.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val f = FloatArray(n) { buf[it] / 32768f }
                    val s = if (rate == ModemConfig.SAMPLE_RATE) f else resampler.process(f)
                    synchronized(lock) { listener.feed(s) }
                    val now = System.currentTimeMillis()
                    if (now - lastLevel > 80) {
                        lastLevel = now
                        var e = 0.0
                        for (v in f) e += v * v
                        val rms = sqrt(e / n).toFloat()
                        post { ui?.onLevel(rms) }
                    }
                }
            } finally {
                try { record.stop() } catch (_: Exception) {}
                record.release()
            }
        }
        return true
    }

    fun stopListening() {
        recording = false
        recThread = null
        post { ui?.onLevel(0f) }
    }

    // ---------------- receiving ----------------

    private fun handleReceived(r: Received) {
        val item = if (r.isText && r.name == "message") {
            SavedItem("message", "text/plain", null, r.text, r.data.size, true)
        } else {
            val uri = try { saveToDownloads(r) } catch (e: Exception) { null }
            SavedItem(r.name, r.mime, uri, if (r.isText) r.text else null, r.data.size, false)
        }
        main.post {
            incoming.remove(r.tid)
            history.add(0, item)
            ui?.onReceived(item)
        }
    }

    /** Saves into Download/Substrate, visible in the Files app. */
    private fun saveToDownloads(r: Received): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, r.name)
            put(MediaStore.MediaColumns.MIME_TYPE, r.mime.ifBlank { "application/octet-stream" })
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Substrate")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val cr = app.contentResolver
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        cr.openOutputStream(uri)?.use { it.write(r.data) }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        cr.update(uri, values, null, null)
        return uri
    }

    private fun post(f: () -> Unit) { main.post(f) }
}
