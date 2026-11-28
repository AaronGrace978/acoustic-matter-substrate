package ams.substrate.desktop

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

object Platform {
    val isWindows = System.getProperty("os.name").lowercase().contains("win")

    val receiveDir: File by lazy {
        val home = File(System.getProperty("user.home"))
        val downloads = File(home, "Downloads").takeIf { it.isDirectory } ?: home
        File(downloads, "Substrate").apply { mkdirs() }
    }

    /** Writes [data] under [dir] without overwriting an existing file. */
    fun saveUnique(dir: File, name: String, data: ByteArray): File {
        dir.mkdirs()
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        var f = File(dir, name)
        var i = 1
        while (f.exists()) { f = File(dir, "${name.substring(0, dot)} ($i)${name.substring(dot)}"); i++ }
        f.writeBytes(data)
        return f
    }

    /** Command that relaunches this app (the jpackage exe, or java -jar). */
    fun launchCommand(): List<String> {
        System.getProperty("jpackage.app-path")?.let { return listOf(it) }
        val java = File(System.getProperty("java.home"), if (isWindows) "bin/javaw.exe" else "bin/java").path
        val jar = File(Platform::class.java.protectionDomain.codeSource.location.toURI()).path
        return listOf(java, "-jar", jar)
    }

    /**
     * Adds "Substrate (send over sound)" to the Explorer right-click -> Send to menu, so any file in any
     * application's save location can be broadcast. Explorer passes the selected paths as arguments.
     */
    fun installSendTo(): File {
        require(isWindows) { "The Send To menu exists only on Windows" }
        val sendTo = File(System.getenv("APPDATA"), "Microsoft\\Windows\\SendTo")
        val cmd = launchCommand().joinToString(" ") { "\"$it\"" }
        val f = File(sendTo, "Substrate (send over sound).cmd")
        f.writeText("@echo off\r\nstart \"\" $cmd %*\r\n")
        return f
    }

    fun sendToInstalled(): Boolean = isWindows &&
        File(System.getenv("APPDATA") ?: "", "Microsoft\\Windows\\SendTo\\Substrate (send over sound).cmd").exists()
}

/**
 * Keeps one window per user: a second launch (e.g. from Send To) forwards its file arguments to the
 * running instance over a loopback socket and exits.
 */
object SingleInstance {
    private const val PORT = 47_313

    /** Returns true if another instance accepted the arguments. */
    fun forward(args: List<String>): Boolean = try {
        Socket(InetAddress.getLoopbackAddress(), PORT).use { s ->
            s.soTimeout = 2000
            s.getOutputStream().write(("SUBSTRATE\n" + args.joinToString("\n") + "\n\u0000").toByteArray())
            s.getOutputStream().flush()
            s.getInputStream().read() == 'K'.code
        }
    } catch (e: Exception) {
        false
    }

    fun listen(onArgs: (List<String>) -> Unit) {
        val server = try { ServerSocket(PORT, 8, InetAddress.getLoopbackAddress()) } catch (e: Exception) { return }
        thread(name = "single-instance", isDaemon = true) {
            while (true) {
                try {
                    server.accept().use { s ->
                        s.soTimeout = 2000
                        val text = String(s.getInputStream().readNBytesUntilNul(), Charsets.UTF_8)
                        val lines = text.split('\n')
                        if (lines.firstOrNull() == "SUBSTRATE") {
                            s.getOutputStream().write('K'.code)
                            onArgs(lines.drop(1).filter { it.isNotBlank() })
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun java.io.InputStream.readNBytesUntilNul(): ByteArray {
        val o = java.io.ByteArrayOutputStream()
        while (o.size() < 1 shl 20) {
            val b = read()
            if (b <= 0) break
            o.write(b)
        }
        return o.toByteArray()
    }
}
