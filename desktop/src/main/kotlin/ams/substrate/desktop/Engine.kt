package ams.substrate.desktop

import ams.substrate.modem.Profile
import ams.substrate.modem.ReceivedPacket
import ams.substrate.transfer.Link
import ams.substrate.transfer.Outgoing
import ams.substrate.transfer.Progress
import ams.substrate.transfer.Received
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** UI-independent send queue + listener. Callbacks arrive on background threads. */
class Engine(
    private val onReceived: (Received) -> Unit,
    private val onIncomingProgress: (Progress) -> Unit,
    private val onPacket: (ReceivedPacket) -> Unit,
    private val onLevel: (Float) -> Unit,
    private val onSendProgress: (item: Outgoing?, sent: Int, total: Int, round: Int, queued: Int) -> Unit,
    private val onError: (String) -> Unit,
) {
    private class Job(val item: Outgoing, val profile: Profile, val rounds: Int)

    private val queue = LinkedBlockingQueue<Job>()
    private val cancel = AtomicBoolean(false)
    private val listenerLock = Any()
    private val listener = Link.Listener(onReceived, onIncomingProgress, onPacket)
    private var mic: Microphone? = null
    @Volatile var sending: Outgoing? = null; private set

    init {
        thread(name = "sender", isDaemon = true) { senderLoop() }
    }

    val isListening get() = mic != null

    fun startListening(quiet: Boolean = false): Boolean {
        if (mic != null) return true
        return try {
            mic = Microphone { samples, rms ->
                synchronized(listenerLock) { listener.feed(samples) }
                onLevel(rms)
            }
            true
        } catch (e: Exception) {
            if (!quiet) onError("Microphone: ${e.message}")
            false
        }
    }

    fun stopListening() { mic?.close(); mic = null; onLevel(0f) }

    fun enqueue(item: Outgoing, profile: Profile, rounds: Int) {
        synchronized(listenerLock) { listener.assembler.ignore(item.tid) }
        queue.put(Job(item, profile, rounds))
        onSendProgress(sending, 0, 0, 0, queue.size)
    }

    fun stopSending() {
        queue.clear()
        cancel.set(true)
    }

    private fun senderLoop() {
        var speaker: Speaker? = null
        while (true) {
            val job = queue.take()
            cancel.set(false)
            try {
                if (speaker == null) speaker = Speaker()
                sending = job.item
                val sp = speaker
                Link.render(job.item, job.profile, job.rounds, { cancel.get() },
                    { s, t, r -> onSendProgress(job.item, s, t, r, queue.size) }) { sp.play(it) }
                if (cancel.get()) sp.stopNow() else sp.drain()
            } catch (e: Exception) {
                onError("Speaker: ${e.message}")
                speaker?.runCatching { close() }
                speaker = null
            } finally {
                sending = null
                onSendProgress(null, 0, 0, 0, queue.size)
            }
        }
    }
}
