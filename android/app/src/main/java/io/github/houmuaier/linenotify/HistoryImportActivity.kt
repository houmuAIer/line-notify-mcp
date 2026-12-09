package io.github.houmuaier.linenotify

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Receives a chat history from LINE ("トーク履歴を送信"), asks which chat it is
 * and which writer is the user, and queues it for upload. The history holds
 * the user's own messages, which notifications never show.
 */
class HistoryImportActivity : Activity() {
    private val background = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var history: ChatHistory? = null
    private var chats: List<Chat> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        val settings = Settings(this)
        val status = findViewById<TextView>(R.id.history_status)
        findViewById<Button>(R.id.history_cancel).setOnClickListener { finish() }
        findViewById<View>(R.id.history_form).visibility = View.GONE

        if (!settings.isPaired || settings.revoked) {
            status.setText(R.string.share_not_paired)
            return
        }
        status.setText(R.string.history_reading)
        val intent = intent
        background.execute {
            val text = try {
                readShared(intent)
            } catch (e: Exception) {
                null
            }
            val parsed = text?.let { HistoryParser.parse(it, ZoneId.systemDefault()) }
            val store = Store.get(this)
            val known = store.chats().filter { !it.excluded }
            main.post {
                if (isFinishing || isDestroyed) return@post
                when {
                    text == null -> status.setText(R.string.history_unreadable)
                    parsed == null -> status.setText(R.string.history_not_line)
                    else -> show(parsed, known, settings.selfName)
                }
            }
        }
    }

    /** The shared file (LINE sends a .txt) or, failing that, shared text. At most [MAX_BYTES]. */
    private fun readShared(intent: Intent): String? {
        @Suppress("DEPRECATION")
        val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        if (uri != null) {
            val bytes = contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) return null
                }
                out.toByteArray()
            } ?: return null
            return String(bytes, Charsets.UTF_8)
        }
        return intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
    }

    private fun formatDay(epochMs: Long) = DateFormat.format("yyyy-MM-dd", Date(epochMs)).toString()

    private fun show(parsed: ChatHistory, known: List<Chat>, remembered: String?) {
        history = parsed
        findViewById<TextView>(R.id.history_status).text = getString(
            R.string.history_summary,
            parsed.chatName,
            parsed.lines.size,
            formatDay(parsed.lines.first().minute),
            formatDay(parsed.lines.last().minute),
        )

        // Chats with the history's name first, then the rest seen recently.
        chats = (known.filter { it.name == parsed.chatName } + known.filter { it.name != parsed.chatName }).take(CHAT_CHOICES)
        val chatGroup = findViewById<RadioGroup>(R.id.history_chats)
        chats.forEachIndexed { index, chat -> chatGroup.addView(radio(chat.name, index)) }
        chatGroup.addView(radio(getString(R.string.share_other_chat), OTHER))
        val other = findViewById<EditText>(R.id.history_other_name)
        other.setText(parsed.chatName)
        val sameName = chats.indexOfFirst { it.name == parsed.chatName }
        (chatGroup.getChildAt(if (sameName >= 0) sameName else chats.size) as RadioButton).isChecked = true
        other.visibility = if (sameName >= 0) View.GONE else View.VISIBLE
        chatGroup.setOnCheckedChangeListener { g, checkedId ->
            other.visibility = if (g.findViewById<View>(checkedId)?.tag == OTHER) View.VISIBLE else View.GONE
        }

        val selfGroup = findViewById<RadioGroup>(R.id.history_self)
        val senders = parsed.senders.take(SENDER_CHOICES)
        senders.forEach { selfGroup.addView(radio(it, it)) }
        selfGroup.addView(radio(getString(R.string.history_self_none), NoSelf))
        HistoryParser.guessSelf(parsed, remembered)?.let { guess ->
            (0 until selfGroup.childCount).map { selfGroup.getChildAt(it) as RadioButton }
                .firstOrNull { it.tag == guess }?.isChecked = true
        }

        findViewById<View>(R.id.history_form).visibility = View.VISIBLE
        findViewById<Button>(R.id.history_send).setOnClickListener { submit() }
    }

    private fun radio(label: String, tag: Any) = RadioButton(this).apply {
        id = View.generateViewId()
        this.tag = tag
        text = label
        minHeight = (48 * resources.displayMetrics.density).toInt()
    }

    private fun selectedChat(): Chat? {
        val group = findViewById<RadioGroup>(R.id.history_chats)
        val tag = group.findViewById<View>(group.checkedRadioButtonId)?.tag
        if (tag is Int) return chats[tag]
        val name = findViewById<EditText>(R.id.history_other_name).text.toString().trim()
        if (name.isEmpty()) return null
        return Chat(key = chatKeyOf(null, name), chatId = null, name = name, excluded = false, isGroup = false)
    }

    private fun submit() {
        val parsed = history ?: return
        val status = findViewById<TextView>(R.id.history_status)
        val chat = selectedChat()
        if (chat == null) {
            status.setText(R.string.share_pick_chat)
            return
        }
        val selfGroup = findViewById<RadioGroup>(R.id.history_self)
        val self = selfGroup.findViewById<View>(selfGroup.checkedRadioButtonId)?.tag
        if (self == null) {
            status.setText(R.string.history_pick_self)
            return
        }
        val selfName = if (self === NoSelf) null else self as String
        findViewById<Button>(R.id.history_send).isEnabled = false
        status.setText(R.string.history_queueing)
        background.execute {
            val store = Store.get(this)
            val settings = Settings(this)
            if (store.isExcluded(chat.name, chat.chatId)) {
                main.post { done(getString(R.string.share_excluded)) }
                return@execute
            }
            if (selfName != null) settings.selfName = selfName
            val isGroup = chat.isGroup || !parsed.direct || parsed.senders.size > 2
            val import = HistoryImport(
                importId = UUID.randomUUID().toString(),
                chat = chat.name,
                chatId = chat.chatId,
                isGroup = isGroup,
                coveredUntil = parsed.savedAt,
            )
            store.queueHistory(import, HistoryParser.entries(parsed, chat.key, selfName))
            UploadWorker.enqueue(this)
            main.post { done(getString(R.string.history_queued, parsed.lines.size)) }
        }
    }

    private fun done(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    /** The tag of the choice "I am not in this history" (a sender could be called anything). */
    private object NoSelf

    private companion object {
        const val CHAT_CHOICES = 12
        const val SENDER_CHOICES = 15
        const val OTHER = "other"
        const val MAX_BYTES = 30 * 1024 * 1024
    }
}
