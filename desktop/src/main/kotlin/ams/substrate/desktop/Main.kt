package ams.substrate.desktop

import ams.substrate.modem.Profile
import ams.substrate.transfer.Link
import ams.substrate.transfer.Outgoing
import ams.substrate.transfer.Wav
import java.io.File
import java.net.URLConnection
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private const val USAGE = """Substrate - internet without the internet. Files and messages over sound.

  substrate                          open the app
  substrate FILE...                  open the app and broadcast these files
  substrate send [-p robust|normal|fast] [-n passes] FILE...|-m "text"
  substrate receive [DIR]            listen and save everything heard into DIR
  substrate encode [-p profile] FILE|-m "text" OUT.wav   render a transmission to a WAV file
  substrate decode IN.wav [DIR]      decode a recording
  substrate install-sendto           add to Windows Explorer's "Send to" menu
"""

fun main(args: Array<String>) {
    val a = args.toMutableList()
    when (a.firstOrNull()) {
        "-h", "--help", "help" -> println(USAGE)
        "send" -> cliSend(a.drop(1))
        "receive" -> cliReceive(a.getOrNull(1)?.let(::File) ?: Platform.receiveDir)
        "encode" -> cliEncode(a.drop(1))
        "decode" -> cliDecode(a.drop(1))
        "install-sendto" -> println("Installed: ${Platform.installSendTo()}")
        else -> {
            val files = a.map(::File).filter { it.isFile }
            if (SingleInstance.forward(files.map { it.absolutePath })) return
            SwingUtilities.invokeLater { MainWindow(files).show() }
        }
    }
}

private class Opts(val profile: Profile, val passes: Int, val message: String?, val rest: List<String>)

private fun parse(a: List<String>): Opts {
    var profile = Profile.NORMAL
    var passes = 2
    var msg: String? = null
    val rest = ArrayList<String>()
    var i = 0
    while (i < a.size) {
        when (a[i]) {
            "-p" -> profile = Profile.valueOf(a[++i].uppercase())
            "-n" -> passes = a[++i].toInt()
            "-m" -> msg = a[++i]
            else -> rest.add(a[i])
        }
        i++
    }
    return Opts(profile, passes, msg, rest)
}

fun outgoingFor(f: File): Outgoing =
    Outgoing.file(f.name, URLConnection.guessContentTypeFromName(f.name) ?: "application/octet-stream", f.readBytes())

private fun cliSend(a: List<String>) {
    val o = parse(a)
    val items = (o.message?.let { listOf(Outgoing.message(it)) } ?: emptyList()) + o.rest.map { outgoingFor(File(it)) }
    if (items.isEmpty()) { println(USAGE); exitProcess(2) }
    Speaker().use { sp ->
        for (item in items) {
            println("Sending ${item.name} (${item.size} bytes, ${"%.0f".format(item.secondsPerPass(o.profile))} s per pass) x${o.passes}")
            Link.render(item, o.profile, o.passes, onProgress = { s, t, r -> print("\r  pass $r: $s/$t packets   ") }) { sp.play(it) }
            println()
        }
    }
}

private fun cliReceive(dir: File) {
    println("Listening... saving to $dir (Ctrl+C to stop)")
    val listener = Link.Listener(
        onComplete = { r ->
            if (r.isText && r.name == "message") println("\n[message] ${r.text}")
            else println("\nSaved ${Platform.saveUnique(dir, r.name, r.data)}")
        },
        onProgress = { p -> print("\r  ${p.name}: ${p.have}/${p.total} chunks   ") },
    )
    Microphone { s, _ -> listener.feed(s) }
    Thread.currentThread().join()
}

private fun cliEncode(a: List<String>) {
    val o = parse(a)
    val out = File(o.rest.last())
    val item = o.message?.let { Outgoing.message(it) } ?: outgoingFor(File(o.rest.first()))
    val parts = ArrayList<FloatArray>()
    parts.add(FloatArray(4800))
    Link.render(item, o.profile, 1) { parts.add(it) }
    parts.add(FloatArray(4800))
    val all = FloatArray(parts.sumOf { it.size })
    var p = 0
    for (x in parts) { System.arraycopy(x, 0, all, p, x.size); p += x.size }
    out.writeBytes(Wav.write(all))
    println("Wrote $out (${"%.1f".format(all.size / 48_000.0)} s)")
}

private fun cliDecode(a: List<String>) {
    val (pcm, rate) = Wav.read(File(a[0]).readBytes())
    val dir = a.getOrNull(1)?.let(::File) ?: File(".")
    val samples = if (rate == 48_000) pcm else ams.substrate.dsp.Resampler(rate, 48_000).process(pcm)
    var n = 0
    val l = Link.Listener({ r ->
        n++
        if (r.isText && r.name == "message") println("[message] ${r.text}")
        else println("Saved ${Platform.saveUnique(dir, r.name, r.data)}")
    }, onPacket = { println("  packet ${it.payload.size} B, ${it.profile}, ~${"%.0f".format(it.snrDb)} dB") })
    l.feed(samples)
    l.feed(FloatArray(48_000))
    if (n == 0) { println("Nothing complete decoded."); exitProcess(1) }
}
