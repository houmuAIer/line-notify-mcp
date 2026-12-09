package io.github.houmuaier.linenotify

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.SimpleDateFormat
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Reads LINE's screens, never acting on them: no taps, scrolls or typing.
 *
 * - Always: records how the screens are built (view ids, positions, text
 *   lengths, times and dates, never message text or names) to the
 *   diagnostics panel on this phone, so a change in LINE can be spotted.
 * - When "read from the screen" is on in the app: reads the rows of the chat
 *   on screen, the user's own messages included, and queues them for the
 *   server like a chat history. The input box is never read. Excluded chats
 *   are skipped. In a group only the user's own messages are taken.
 */
class ScreenProbeService : AccessibilityService() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var activity: String? = null
    private var pendingSince = 0L
    private var lastProbeAt = 0L
    private val recent = ArrayDeque<String>()

    // Touched on the worker thread only.
    private val sessions = object : LinkedHashMap<String, ScreenSession>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ScreenSession>) = size > 5
    }
    private val queued = HashMap<String, MutableSet<String>>()
    private var strikes = 0

    private val look = Runnable { pendingSince = 0L; lookAtScreen() }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.packageName != Extractor.LINE_PACKAGE) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) activity = event.className?.toString()
        // Look once the screen settles, and at least every few seconds while it keeps moving.
        val now = SystemClock.elapsedRealtime()
        if (pendingSince == 0L) pendingSince = now
        main.removeCallbacks(look)
        if (now - pendingSince >= MAX_WAIT_MS) main.post(look) else main.postDelayed(look, SETTLE_MS)
    }

    private fun lookAtScreen() {
        val root = rootInActiveWindow ?: return
        if (root.packageName != Extractor.LINE_PACKAGE) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastProbeAt >= PROBE_INTERVAL_MS) {
            lastProbeAt = now
            probe(root)
        }
        if (Settings(this).screenCapture) capture(root)
    }

    private fun probe(root: AccessibilityNodeInfo) {
        val shape = ScreenStructure.describe(root, resources.displayMetrics.widthPixels)
        // One report per kind of screen: the same layout seen again adds nothing.
        if (shape.signature in recent) return
        recent.addLast(shape.signature)
        if (recent.size > 10) recent.removeFirst()
        val header = "== screen " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date()) +
            " activity=" + (activity ?: "?") + "\n"
        worker.execute { Store.get(applicationContext).addDiagnostic(header + shape.report) }
    }

    private fun capture(root: AccessibilityNodeInfo) {
        val title = byId(root, ChatScreen.TITLE)?.text?.toString()
        val hasCount = byId(root, ChatScreen.MEMBER_COUNT) != null
        val list = byId(root, ChatScreen.LIST)?.let { toUiNode(it, 0, intArrayOf(0)) }
        val inChat = activity?.contains("ChatHistoryActivity") == true
        val nowMs = System.currentTimeMillis()
        worker.execute { process(title, hasCount, list, inChat, nowMs) }
    }

    private fun process(title: String?, hasCount: Boolean, list: UiNode?, inChat: Boolean, nowMs: Long) {
        val zone = ZoneId.systemDefault()
        val now = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(nowMs), zone)
        val snapshot = ChatScreen.parse(title, hasCount, list, now.toLocalDate())
        // LINE's screen no longer has the parts this reads: stop rather than guess.
        val broken = (inChat && title != null && list == null) ||
            (snapshot != null && snapshot.containers >= 3 && snapshot.timed == 0)
        if (broken) {
            if (++strikes >= MAX_STRIKES) giveUp()
            return
        }
        if (snapshot == null) return
        if (snapshot.rows.isNotEmpty()) strikes = 0

        val store = Store.get(applicationContext)
        val chat = snapshot.chat
        val chatId = store.chatIdForName(chat)
        if (store.isExcluded(chat, chatId)) return
        val sessionKey = "$chat\u0000${snapshot.isGroup}"
        val session = sessions.getOrPut(sessionKey) { ScreenSession(chat, snapshot.isGroup) }
        val stretch = session.add(snapshot, now.toLocalDate(), now.hour * 60 + now.minute, nowMs) ?: return
        val done = queued.getOrPut(sessionKey) { HashSet() }
        val fresh = session.entries(stretch, chatId ?: chat, zone).filter { it.key !in done }
        if (fresh.isEmpty()) return
        val coverage = session.coverage(stretch, zone, nowMs)
        val self = Settings(this).selfName ?: SELF_FALLBACK
        val import = HistoryImport(
            importId = stretch.importId,
            chat = chat,
            chatId = chatId,
            isGroup = snapshot.isGroup,
            coveredUntil = coverage?.second,
            source = "screen",
            coveredFrom = coverage?.first,
        )
        val entries = fresh.map { HistoryEntry(it.key, it.minute, if (it.fromMe) self else chat, it.fromMe, false, it.body) }
        val added = store.queueScreen(import, entries, nowMs)
        done += fresh.map { it.key }
        if (added > 0) UploadWorker.enqueueSoon(applicationContext)
    }

    private fun giveUp() {
        strikes = 0
        val settings = Settings(this)
        if (!settings.screenCapture) return
        settings.screenCapture = false
        settings.lastError = "LINE の画面の形が変わったため、画面からの取り込みを止めました（アプリの更新が必要です）"
        Store.get(applicationContext).addDiagnostic("== screen capture stopped: LINE's chat screen no longer matches")
    }

    private fun byId(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
        root.findAccessibilityNodeInfosByViewId("${Extractor.LINE_PACKAGE}:id/$id")?.firstOrNull()

    /** The message list as plain data. Text of editable fields is never taken. */
    private fun toUiNode(node: AccessibilityNodeInfo, depth: Int, count: IntArray): UiNode {
        count[0]++
        val children = ArrayList<UiNode>()
        if (depth < MAX_DEPTH) {
            for (i in 0 until node.childCount) {
                if (count[0] >= MAX_NODES) break
                val child = node.getChild(i) ?: continue
                children += toUiNode(child, depth + 1, count)
            }
        }
        return UiNode(
            id = node.viewIdResourceName?.substringAfter(":id/"),
            text = if (node.isEditable) null else node.text?.toString(),
            children = children,
        )
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        main.removeCallbacks(look)
        worker.shutdown()
        super.onDestroy()
    }

    private companion object {
        const val SETTLE_MS = 800L
        const val MAX_WAIT_MS = 2_500L
        const val PROBE_INTERVAL_MS = 3_000L
        const val MAX_NODES = 2_000
        const val MAX_DEPTH = 25
        const val MAX_STRIKES = 5
        const val SELF_FALLBACK = "自分"
    }
}

object ScreenStructure {
    private const val MAX_NODES = 400
    private const val MAX_DEPTH = 30

    // Text shown as it is because it describes the screen, not the conversation.
    private val SHOWN = listOf(
        Regex("""^(午前|午後|AM |PM )?\d{1,2}:\d{2}( ?(AM|PM))?$"""),
        Regex("""^既読( ?\d+)?$|^Read( ?\d+)?$"""),
        Regex("""^(今日|昨日|Today|Yesterday)$"""),
        Regex("""^\d{1,2}/\d{1,2}( ?\(.\))?$|^\d{4}[./]\d{1,2}[./]\d{1,2}.{0,6}$|^\d{1,2}月\d{1,2}日.{0,6}$"""),
    )

    data class Shape(val report: String, val signature: String)

    fun describe(root: AccessibilityNodeInfo, screenWidth: Int): Shape {
        val out = StringBuilder()
        val ids = sortedSetOf<String>()
        var count = 0
        val bounds = Rect()
        fun percent(x: Int) = if (screenWidth > 0) x * 100 / screenWidth else 0
        fun text(label: String, value: CharSequence?, editable: Boolean) {
            if (value.isNullOrEmpty()) return
            val v = value.toString().trim()
            out.append(' ').append(label).append('=')
            if (!editable && SHOWN.any { it.matches(v) }) out.append('"').append(v).append('"') else out.append("len").append(v.length)
        }
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (count >= MAX_NODES || depth > MAX_DEPTH) return
            count++
            node.getBoundsInScreen(bounds)
            val id = node.viewIdResourceName?.substringAfter(":id/")
            if (id != null) ids += id
            out.append("  ".repeat(depth))
                .append(node.className?.toString()?.substringAfterLast('.') ?: "?")
            if (id != null) out.append('#').append(id)
            out.append(" [").append(percent(bounds.left)).append('-').append(percent(bounds.right)).append("%]")
            text("text", node.text, node.isEditable)
            text("desc", node.contentDescription, node.isEditable)
            if (node.isEditable) out.append(" editable")
            if (node.isScrollable) out.append(" scrollable")
            if (node.isClickable) out.append(" clickable")
            if (node.childCount > 0) out.append(" children=").append(node.childCount)
            out.append('\n')
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        if (count >= MAX_NODES) out.append("(cut at $MAX_NODES nodes)\n")
        return Shape(out.toString(), ids.joinToString(","))
    }
}
