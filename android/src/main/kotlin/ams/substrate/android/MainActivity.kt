package ams.substrate.android

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import ams.substrate.modem.Profile
import ams.substrate.modem.ReceivedPacket
import ams.substrate.transfer.Outgoing
import ams.substrate.transfer.Progress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity(), Hub.Ui {
    private val accent = Color.parseColor("#2E7D6B")
    private val time = SimpleDateFormat("HH:mm", Locale.getDefault())

    private lateinit var profileSpin: Spinner
    private lateinit var passesSpin: Spinner
    private lateinit var sendStatus: TextView
    private lateinit var sendBar: ProgressBar
    private lateinit var msgField: EditText
    private lateinit var listenSwitch: Switch
    private lateinit var level: ProgressBar
    private lateinit var rxStatus: TextView
    private lateinit var incomingView: TextView
    private lateinit var history: LinearLayout

    private val prefs by lazy { getSharedPreferences("substrate", Context.MODE_PRIVATE) }

    companion object {
        private const val REQ_MIC = 1
        private const val REQ_PICK = 2
        private val PASSES = intArrayOf(1, 2, 3, 5, 0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Hub.init(this)
        setContentView(buildUi())
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        for (item in Hub.history.asReversed()) addHistoryRow(item)
        refreshIncoming()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        Hub.ui = this
        if (prefs.getBoolean("listen", true)) ensureListening()
    }

    override fun onPause() {
        super.onPause()
        if (Hub.ui === this) Hub.ui = null
        // Android forbids background microphone use without a foreground service; stop while hidden.
        Hub.stopListening()
        listenSwitch.isChecked = false
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun card(title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), Color.argb(60, 128, 128, 128))
        }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(12), dp(12), dp(12), 0)
        }
        addView(TextView(context).apply {
            text = title; textSize = 18f; setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        })
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        for (v in views) addView(v)
    }

    private fun weighted(v: View, w: Float = 1f) = v.apply {
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w)
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(24)) }

        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(accent)
            setPadding(dp(20), dp(20), dp(20), dp(18))
            addView(TextView(context).apply { text = "Substrate"; textSize = 26f; setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD) })
            addView(TextView(context).apply { text = "Internet without the internet. Files and messages over sound."; setTextColor(Color.parseColor("#DDF3EC")) })
        })

        // ---- Send
        val send = card("Send")
        msgField = EditText(this).apply {
            hint = "Type a message"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            maxLines = 4
        }
        val sendMsg = Button(this).apply { text = "Send"; setOnClickListener { sendMessage() } }
        send.addView(row(weighted(msgField), sendMsg))

        val pick = Button(this).apply { text = "Pick files"; setOnClickListener { pickFiles() } }
        val clip = Button(this).apply { text = "Clipboard"; setOnClickListener { sendClipboard() } }
        val stop = Button(this).apply { text = "Stop"; setOnClickListener { Hub.stopSending() } }
        send.addView(row(weighted(pick), weighted(clip), weighted(stop)))

        profileSpin = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                Profile.entries.map { it.label + when (it) { Profile.ROBUST -> " (noisy places)"; Profile.NORMAL -> ""; Profile.FAST -> " (quiet, close)" } })
            setSelection(prefs.getInt("profile", 1))
            onItemSelectedListener = saver("profile")
        }
        passesSpin = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                listOf("Repeat 1×", "Repeat 2×", "Repeat 3×", "Repeat 5×", "Loop until stopped"))
            setSelection(prefs.getInt("passes", 1))
            onItemSelectedListener = saver("passes")
        }
        send.addView(row(weighted(profileSpin), weighted(passesSpin)))
        sendStatus = TextView(this).apply { text = "Tip: use Share → Substrate in any app, or select text → Send over sound." }
        sendBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        send.addView(sendStatus)
        send.addView(sendBar)
        root.addView(send)

        // ---- Receive
        val rx = card("Receive")
        listenSwitch = Switch(this).apply {
            text = "Listening  "
            setOnCheckedChangeListener { _, on ->
                if (on == Hub.isListening) return@setOnCheckedChangeListener
                prefs.edit().putBoolean("listen", on).apply()
                if (on) ensureListening() else { Hub.stopListening(); rxStatus.text = "Not listening" }
            }
        }
        level = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        rx.addView(row(listenSwitch, weighted(level)))
        rxStatus = TextView(this).apply { text = "Not listening" }
        incomingView = TextView(this).apply { setPadding(0, dp(6), 0, dp(6)) }
        rx.addView(rxStatus)
        rx.addView(incomingView)
        history = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rx.addView(history)
        root.addView(rx)

        root.addView(TextView(this).apply {
            text = "Keep phones within a few metres and turn the media volume up. Anyone in earshot can " +
                "listen, so treat broadcasts as public. Received files go to Downloads/Substrate."
            textSize = 12f
            alpha = 0.7f
            setPadding(dp(20), dp(16), dp(20), 0)
        })

        return ScrollView(this).apply { addView(root); isFillViewport = true }
    }

    private fun saver(key: String) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { prefs.edit().putInt(key, pos).apply() }
        override fun onNothingSelected(p: AdapterView<*>?) {}
    }

    private fun addHistoryRow(item: Hub.SavedItem) {
        val tv = TextView(this).apply {
            setPadding(dp(4), dp(10), dp(4), dp(10))
            textSize = 15f
            text = if (item.isMessage) "💬 ${time.format(Date())}  ${if (item.text?.startsWith("me: ") == true) item.text else "nearby: " + item.text}"
            else "📄 ${item.name}  ·  ${fmtSize(item.size)}${if (item.uri == null) "  (not saved)" else ""}"
            if (item.isMessage) setTextIsSelectable(true)
            setOnClickListener { open(item) }
            setOnLongClickListener { share(item); true }
        }
        history.addView(tv, 0)
    }

    private fun fmtSize(n: Int) = if (n < 1024) "$n B" else "%.1f KB".format(n / 1024.0)

    private fun refreshIncoming() {
        incomingView.text = Hub.incoming.values.joinToString("\n") { "⬇ ${it.name}: ${it.have}/${it.total} chunks" }
        incomingView.visibility = if (Hub.incoming.isEmpty()) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------------ actions

    private val profile get() = Profile.entries[profileSpin.selectedItemPosition]
    private val passes get() = PASSES[passesSpin.selectedItemPosition]

    private fun queue(item: Outgoing) {
        if (Hub.volumeLow()) Toast.makeText(this, "Turn the media volume up so others can hear", Toast.LENGTH_SHORT).show()
        Hub.enqueue(item, profile, passes)
        val secs = item.secondsPerPass(profile)
        sendStatus.text = "Queued ${item.name} (~${if (secs < 90) "${secs.toInt()} s" else "${(secs / 60).toInt()} min"} per pass)"
    }

    private fun sendMessage() {
        val t = msgField.text.toString().trim()
        if (t.isEmpty()) return
        msgField.setText("")
        queue(Outgoing.message(t))
        val me = Hub.SavedItem("message", "text/plain", null, "me: $t", t.length, true)
        Hub.history.add(0, me)
        addHistoryRow(me)
    }

    private fun sendClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip
        if (clip == null || clip.itemCount == 0) { toast("Clipboard is empty"); return }
        val it = clip.getItemAt(0)
        when {
            it.uri != null -> sendUris(listOf(it.uri))
            else -> it.coerceToText(this)?.toString()?.takeIf { s -> s.isNotBlank() }?.let { s -> queue(Outgoing.message(s)) }
                ?: toast("Clipboard is empty")
        }
    }

    private fun pickFiles() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_PICK)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }
        data.data?.let { if (uris.isEmpty()) uris.add(it) }
        sendUris(uris)
    }

    /** Shares from other apps arrive here. */
    private fun handleIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = streamExtra(intent)
                if (uri != null) sendUris(listOf(uri))
                else {
                    val text = listOfNotNull(intent.getStringExtra(Intent.EXTRA_SUBJECT), intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString())
                        .joinToString("\n").trim()
                    if (text.isNotEmpty()) queue(Outgoing.message(text))
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> sendUris(streamListExtra(intent))
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                ?.takeIf { it.isNotBlank() }?.let { queue(Outgoing.message(it)) }
            else -> return
        }
        // don't resend on rotation / re-delivery
        setIntent(Intent(Intent.ACTION_MAIN))
    }

    @Suppress("DEPRECATION")
    private fun streamExtra(i: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun streamListExtra(i: Intent): List<Uri> =
        (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)) ?: emptyList()

    private fun sendUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        thread {
            for (u in uris) {
                try {
                    val name = displayName(u)
                    val mime = contentResolver.getType(u) ?: "application/octet-stream"
                    val size = contentResolver.openFileDescriptor(u, "r")?.use { it.statSize } ?: -1
                    if (size > 4L * 1024 * 1024) { runOnUiThread { toast("$name is too big to send over sound") }; continue }
                    val bytes = contentResolver.openInputStream(u)?.use { it.readBytes() } ?: continue
                    val item = Outgoing.file(name, mime, bytes)
                    runOnUiThread {
                        if (bytes.size > 256 * 1024) toast("$name is ${fmtSize(bytes.size)} — this will take a while")
                        queue(item)
                    }
                } catch (e: Exception) {
                    runOnUiThread { toast("Couldn't read file: ${e.message}") }
                }
            }
        }
    }

    private fun displayName(u: Uri): String {
        contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return it }
        }
        return u.lastPathSegment?.substringAfterLast('/') ?: "file"
    }

    private fun open(item: Hub.SavedItem) {
        val uri = item.uri ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, item.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) { toast("No app can open ${item.name}; long-press to share it") }
    }

    private fun share(item: Hub.SavedItem) {
        val i = Intent(Intent.ACTION_SEND)
        if (item.uri != null) {
            i.type = item.mime
            i.putExtra(Intent.EXTRA_STREAM, item.uri)
            i.clipData = ClipData.newRawUri(item.name, item.uri)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            i.type = "text/plain"
            i.putExtra(Intent.EXTRA_TEXT, item.text?.removePrefix("me: "))
        }
        startActivity(Intent.createChooser(i, "Share"))
    }

    private fun ensureListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (Hub.startListening()) {
            listenSwitch.isChecked = true
            rxStatus.text = "Listening for nearby devices…"
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) ensureListening()
            else {
                prefs.edit().putBoolean("listen", false).apply()
                rxStatus.text = "Microphone permission is needed to receive. You can still send."
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ------------------------------------------------------------------ Hub.Ui

    override fun onReceived(item: Hub.SavedItem) {
        addHistoryRow(item)
        refreshIncoming()
        if (!item.isMessage) toast("Received ${item.name}")
    }

    override fun onIncoming(p: Progress) = refreshIncoming()

    override fun onPacket(p: ReceivedPacket) {
        rxStatus.text = "Hearing a ${p.profile.label} signal · quality ~${"%.0f".format(p.snrDb)} dB"
    }

    override fun onLevel(rms: Float) { level.progress = (rms * 400).toInt().coerceIn(0, 100) }

    override fun onSend(item: Outgoing?, sent: Int, total: Int, round: Int, queued: Int) {
        if (item == null) {
            sendBar.progress = 0
            sendStatus.text = if (queued > 0) "$queued queued" else "Idle"
            return
        }
        sendBar.progress = if (total > 0) sent * 100 / total else 0
        sendStatus.text = "Broadcasting ${item.name} · pass $round · $sent/$total packets" + if (queued > 0) " · $queued queued" else ""
    }

    override fun onError(msg: String) = toast(msg)
}
