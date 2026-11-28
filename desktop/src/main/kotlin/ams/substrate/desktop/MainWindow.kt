package ams.substrate.desktop

import ams.substrate.modem.Profile
import ams.substrate.transfer.Outgoing
import ams.substrate.transfer.Progress
import ams.substrate.transfer.Received
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Desktop
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridLayout
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JMenu
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.TransferHandler
import javax.swing.UIManager
import javax.swing.WindowConstants

class MainWindow(initialFiles: List<File>) {
    private val frame = JFrame("Substrate — internet without the internet")
    private val accent = Color(0x2E7D6B)

    private val profileBox = JComboBox(Profile.entries.map { it.label }.toTypedArray()).apply { selectedIndex = 1 }
    private val passesBox = JComboBox(arrayOf("1 pass", "2 passes", "3 passes", "5 passes", "Loop until stopped")).apply { selectedIndex = 1 }
    private val sendStatus = JLabel("Idle")
    private val sendBar = JProgressBar(0, 100)
    private val messageField = JTextField()

    private val listenToggle = JToggleButton("Listening")
    private val level = JProgressBar(0, 100)
    private val rxStatus = JLabel("Not listening")
    private val incomingModel = DefaultListModel<String>()
    private val incoming = HashMap<Int, Progress>()
    private val receivedModel = DefaultListModel<ReceivedEntry>()
    private val chat = JTextArea(8, 30).apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
    private val time = SimpleDateFormat("HH:mm")

    private class ReceivedEntry(val file: File, val label: String) { override fun toString() = label }

    private val engine = Engine(
        onReceived = { r -> SwingUtilities.invokeLater { received(r) } },
        onIncomingProgress = { p -> SwingUtilities.invokeLater { incoming[p.tid] = p; refreshIncoming() } },
        onPacket = { p -> SwingUtilities.invokeLater { rxStatus.text = "Hearing ${p.profile.label} signal, quality ~${"%.0f".format(p.snrDb)} dB" } },
        onLevel = { v -> SwingUtilities.invokeLater { level.value = (v * 400).toInt().coerceIn(0, 100) } },
        onSendProgress = { item, s, t, r, q -> SwingUtilities.invokeLater { sendProgress(item, s, t, r, q) } },
        onError = { msg -> SwingUtilities.invokeLater { JOptionPane.showMessageDialog(frame, msg, "Audio problem", JOptionPane.WARNING_MESSAGE) } },
    )

    init {
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) } catch (_: Exception) {}
        frame.defaultCloseOperation = WindowConstants.EXIT_ON_CLOSE
        frame.jMenuBar = menu()
        val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, sendPanel(), receivePanel()).apply { resizeWeight = 0.5; border = null }
        frame.contentPane.add(header(), BorderLayout.NORTH)
        frame.contentPane.add(split, BorderLayout.CENTER)
        frame.size = Dimension(980, 640)
        frame.minimumSize = Dimension(720, 480)
        frame.setLocationRelativeTo(null)
        frame.transferHandler = fileDrop()
        SingleInstance.listen { paths -> SwingUtilities.invokeLater { frame.toFront(); sendFiles(paths.map(::File)) } }
        if (engine.startListening(quiet = true)) { listenToggle.isSelected = true; rxStatus.text = "Listening for nearby devices…" }
        else rxStatus.text = "No microphone found — you can still send. Click Listening to retry."
        if (initialFiles.isNotEmpty()) sendFiles(initialFiles)
    }

    fun show() { frame.isVisible = true }

    private fun header() = JPanel(BorderLayout()).apply {
        background = accent
        border = BorderFactory.createEmptyBorder(12, 16, 12, 16)
        add(JLabel("Substrate").apply { foreground = Color.WHITE; font = font.deriveFont(Font.BOLD, 22f) }, BorderLayout.WEST)
        add(JLabel("No Wi-Fi, no cell towers, no servers — just sound.").apply { foreground = Color(0xDDF3EC) }, BorderLayout.EAST)
    }

    private fun menu() = JMenuBar().apply {
        add(JMenu("Tools").apply {
            if (Platform.isWindows) add(JMenuItem("Add to Explorer \"Send to\" menu").apply {
                addActionListener {
                    try {
                        val f = Platform.installSendTo()
                        JOptionPane.showMessageDialog(frame, "Done. Right-click any file → Send to → Substrate.\n($f)")
                    } catch (e: Exception) { JOptionPane.showMessageDialog(frame, e.message) }
                }
            })
            add(JMenuItem("Open received folder").apply { addActionListener { openFile(Platform.receiveDir) } })
            add(JMenuItem("Send clipboard").apply { addActionListener { sendClipboard() } })
        })
        add(JMenu("Help").apply {
            add(JMenuItem("How it works").apply {
                addActionListener {
                    JOptionPane.showMessageDialog(frame, """
                        Substrate turns data into sound. Your speaker plays a burst of tones;
                        every device nearby running Substrate decodes it with its microphone.

                        • Keep devices within a few metres; raise the volume.
                        • Robust works in noisy rooms, Fast in quiet ones.
                        • Senders repeat (passes); listeners fill in what they missed,
                          so anyone can join mid-transfer. Any number can listen.
                        • Files are checked with SHA-256 before they are saved.
                        • Sound is slow (hundreds of bytes per second): perfect for
                          messages, notes, keys, small images and documents.
                    """.trimIndent(), "How it works", JOptionPane.INFORMATION_MESSAGE)
                }
            })
        })
    }

    private fun section(title: String) = BorderFactory.createCompoundBorder(
        BorderFactory.createEmptyBorder(10, 10, 10, 10),
        BorderFactory.createTitledBorder(title),
    )

    private fun sendPanel(): JPanel {
        val drop = JLabel("<html><center><b>Drop files here</b><br>or use the buttons below<br><br>" +
            "<small>Tip: Tools → Add to “Send to” lets you send from any app's files</small></center></html>",
            SwingConstants.CENTER).apply {
            border = BorderFactory.createDashedBorder(accent, 2f, 6f, 4f, true)
            preferredSize = Dimension(300, 170)
            transferHandler = fileDrop()
        }
        val choose = JButton("Choose files…").apply {
            addActionListener {
                val fc = JFileChooser().apply { isMultiSelectionEnabled = true }
                if (fc.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) sendFiles(fc.selectedFiles.toList())
            }
        }
        val clip = JButton("Send clipboard").apply { addActionListener { sendClipboard() } }
        val stop = JButton("Stop").apply { addActionListener { engine.stopSending() } }
        val sendMsg = JButton("Send").apply { addActionListener { sendMessage() } }
        messageField.addActionListener { sendMessage() }

        val options = JPanel(GridLayout(2, 2, 6, 6)).apply {
            add(JLabel("Mode")); add(profileBox)
            add(JLabel("Repeat")); add(passesBox)
        }
        val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply { add(choose); add(clip); add(stop) }
        val msgRow = JPanel(BorderLayout(6, 0)).apply {
            add(JLabel("Message"), BorderLayout.WEST); add(messageField, BorderLayout.CENTER); add(sendMsg, BorderLayout.EAST)
        }
        val body = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            for (c in listOf(drop, buttons, msgRow, options, sendStatus, sendBar)) {
                (c as javax.swing.JComponent).alignmentX = 0f
                add(c); add(Box.createVerticalStrut(10))
            }
            drop.maximumSize = Dimension(Int.MAX_VALUE, 200)
            msgRow.maximumSize = Dimension(Int.MAX_VALUE, 30)
            options.maximumSize = Dimension(Int.MAX_VALUE, 60)
            sendBar.maximumSize = Dimension(Int.MAX_VALUE, 18)
        }
        return JPanel(BorderLayout()).apply { border = section("Send"); add(body, BorderLayout.NORTH) }
    }

    private fun receivePanel(): JPanel {
        listenToggle.addActionListener {
            if (listenToggle.isSelected) {
                listenToggle.isSelected = engine.startListening()
                rxStatus.text = if (listenToggle.isSelected) "Listening for nearby devices…" else "Microphone unavailable"
            } else { engine.stopListening(); rxStatus.text = "Not listening" }
        }
        level.preferredSize = Dimension(160, 14)
        val top = JPanel(BorderLayout(8, 4)).apply {
            add(listenToggle, BorderLayout.WEST)
            add(level, BorderLayout.CENTER)
            add(rxStatus, BorderLayout.SOUTH)
        }
        val inList = JList(incomingModel).apply { visibleRowCount = 3 }
        val rxList = JList(receivedModel).apply {
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2) selectedValue?.let { openFile(it.file) }
                }
            })
        }
        val lists = JPanel(GridLayout(3, 1, 0, 8)).apply {
            add(JScrollPane(inList).apply { border = BorderFactory.createTitledBorder("Incoming") })
            add(JScrollPane(rxList).apply { border = BorderFactory.createTitledBorder("Received files (double-click to open)") })
            add(JScrollPane(chat).apply { border = BorderFactory.createTitledBorder("Messages") })
        }
        val open = JButton("Open folder").apply { addActionListener { openFile(Platform.receiveDir) } }
        return JPanel(BorderLayout(0, 10)).apply {
            border = section("Receive")
            add(top, BorderLayout.NORTH)
            add(lists, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply { add(open) }, BorderLayout.SOUTH)
        }
    }

    private fun fileDrop() = object : TransferHandler() {
        override fun canImport(s: TransferSupport) =
            s.isDataFlavorSupported(DataFlavor.javaFileListFlavor) || s.isDataFlavorSupported(DataFlavor.stringFlavor)

        @Suppress("UNCHECKED_CAST")
        override fun importData(s: TransferSupport): Boolean {
            return try {
                if (s.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    sendFiles(s.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File>)
                } else {
                    queue(Outgoing.message(s.transferable.getTransferData(DataFlavor.stringFlavor) as String))
                }
                true
            } catch (e: Exception) { false }
        }
    }

    private val profile get() = Profile.entries[profileBox.selectedIndex]
    private val passes get() = intArrayOf(1, 2, 3, 5, 0)[passesBox.selectedIndex]

    private fun sendFiles(files: List<File>) {
        for (f in files) {
            if (f.isDirectory) { files(f).let(::sendFiles); continue }
            if (!f.isFile) continue
            if (f.length() > 2 * 1024 * 1024) {
                val ok = JOptionPane.showConfirmDialog(frame,
                    "${f.name} is ${f.length() / 1024} KB. Sound carries a few hundred bytes per second,\n" +
                        "so this would take a long time. Send anyway?", "Large file", JOptionPane.YES_NO_OPTION)
                if (ok != JOptionPane.YES_OPTION) continue
            }
            queue(outgoingFor(f))
        }
    }

    private fun files(dir: File) = dir.listFiles()?.filter { it.isFile } ?: emptyList()

    private fun sendClipboard() {
        val cb = Toolkit.getDefaultToolkit().systemClipboard
        try {
            if (cb.isDataFlavorAvailable(DataFlavor.javaFileListFlavor)) {
                @Suppress("UNCHECKED_CAST")
                sendFiles(cb.getData(DataFlavor.javaFileListFlavor) as List<File>)
            } else if (cb.isDataFlavorAvailable(DataFlavor.stringFlavor)) {
                queue(Outgoing.message(cb.getData(DataFlavor.stringFlavor) as String))
            } else JOptionPane.showMessageDialog(frame, "The clipboard has no text or files.")
        } catch (e: Exception) { JOptionPane.showMessageDialog(frame, "Couldn't read the clipboard: ${e.message}") }
    }

    private fun sendMessage() {
        val t = messageField.text.trim()
        if (t.isEmpty()) return
        messageField.text = ""
        queue(Outgoing.message(t))
        chat.append("[${time.format(Date())}] me: $t\n")
    }

    private fun queue(item: Outgoing) {
        engine.enqueue(item, profile, passes)
        val secs = item.secondsPerPass(profile)
        sendStatus.text = "Queued ${item.name} (~${fmtDuration(secs)} per pass)"
    }

    private fun sendProgress(item: Outgoing?, sent: Int, total: Int, round: Int, queued: Int) {
        if (item == null) {
            sendBar.value = 0
            sendStatus.text = if (queued > 0) "$queued queued" else "Idle"
            return
        }
        sendBar.value = if (total > 0) sent * 100 / total else 0
        val more = if (queued > 0) " · $queued queued" else ""
        sendStatus.text = "Broadcasting ${item.name} — pass $round, $sent/$total packets$more"
    }

    private fun refreshIncoming() {
        incomingModel.clear()
        for (p in incoming.values) incomingModel.addElement("${p.name}  ${p.have}/${p.total} chunks  (${p.size / 1024.0} KB)".replace(Regex("\\.(\\d)\\d* KB"), ".$1 KB"))
    }

    private fun received(r: Received) {
        incoming.remove(r.tid); refreshIncoming()
        if (r.isText && r.name == "message") {
            chat.append("[${time.format(Date())}] nearby: ${r.text}\n")
        } else {
            val f = Platform.saveUnique(Platform.receiveDir, r.name, r.data)
            receivedModel.add(0, ReceivedEntry(f, "${time.format(Date())}  ${f.name}  (${r.data.size} bytes)"))
            if (r.isText) chat.append("[${time.format(Date())}] nearby (long text saved as ${f.name}):\n${r.text.take(2000)}\n")
        }
    }

    private fun openFile(f: File) {
        try { Desktop.getDesktop().open(f) } catch (e: Exception) { JOptionPane.showMessageDialog(frame, "Saved at ${f.absolutePath}") }
    }

    private fun fmtDuration(s: Double) = if (s < 90) "${s.toInt()} s" else "${(s / 60).toInt()} min"
}
