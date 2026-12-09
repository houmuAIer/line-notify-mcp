package io.github.houmuaier.linenotify

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** [dedupKey] is the key stored with the row: rows queued by earlier versions carry a content hash. */
data class QueuedMessage(val rowId: Long, val message: Captured, val dedupKey: String)

/** A chat seen in notifications. [key] is LINE's chat id, or "name:<name>" when there is none. */
data class Chat(val key: String, val chatId: String?, val name: String, val excluded: Boolean, val isGroup: Boolean)

data class ExclusionEntry(val chat: String, val chatId: String?)

data class RecentEntry(val chat: String, val sender: String, val body: String, val sentAt: Long)

/** An image waiting to be uploaded: a file on this phone, or a sticker to fetch from [sourceUrl]. */
data class QueuedMedia(
    val rowId: Long,
    val dedupKey: String,
    val kind: String,
    val chat: String,
    val chatId: String?,
    val lineMessageId: String?,
    val filePath: String?,
    val sourceUrl: String?,
    val mime: String?,
    val width: Int?,
    val height: Int?,
    val sentAt: Long,
)

/** A history waiting to be uploaded, a slice at a time. */
data class HistoryImport(
    val importId: String,
    val chat: String,
    val chatId: String?,
    val isGroup: Boolean,
    val coveredUntil: Long?,
    /** "export" for LINE's history file, "screen" for what was read off the chat screen. */
    val source: String = "export",
    val coveredFrom: Long? = null,
)

data class HistoryBatch(val import: HistoryImport, val rowIds: List<Long>, val entries: List<HistoryEntry>)

/** Local state: the upload queues, the chats seen so far, and what was already captured. */
class Store private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "capture.db", null, 5) {

    companion object {
        private const val SEEN_KEEP_MS = 14L * 24 * 60 * 60 * 1000
        private const val RECENT_KEEP = 30
        private const val SCREEN_KEYS_KEEP_MS = 120L * 24 * 60 * 60 * 1000

        @Volatile
        private var instance: Store? = null
        fun get(context: Context): Store =
            instance ?: synchronized(this) { instance ?: Store(context).also { instance = it } }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE outbox (
                 id INTEGER PRIMARY KEY AUTOINCREMENT, dedup_key TEXT NOT NULL UNIQUE,
                 chat TEXT NOT NULL, sender TEXT NOT NULL, body TEXT NOT NULL,
                 is_group INTEGER NOT NULL, sent_at INTEGER NOT NULL,
                 chat_id TEXT, line_message_id TEXT, sticker_id TEXT, from_me INTEGER NOT NULL DEFAULT 0)"""
        )
        db.execSQL("CREATE TABLE seen (dedup_key TEXT PRIMARY KEY, at INTEGER NOT NULL)")
        createChats(db)
        db.execSQL(
            """CREATE TABLE recent (
                 id INTEGER PRIMARY KEY AUTOINCREMENT, chat TEXT NOT NULL, sender TEXT NOT NULL,
                 body TEXT NOT NULL, sent_at INTEGER NOT NULL)"""
        )
        createDiagnostics(db)
        createMediaOutbox(db)
        createHistoryOutbox(db)
        createScreenKeys(db)
    }

    /** Messages already queued from the screen, so seeing them again sends nothing. */
    private fun createScreenKeys(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS screen_keys (key TEXT PRIMARY KEY, at INTEGER NOT NULL)")
    }

    private fun createHistoryOutbox(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS history_outbox (
                 id INTEGER PRIMARY KEY AUTOINCREMENT, import_id TEXT NOT NULL,
                 chat TEXT NOT NULL, chat_id TEXT, is_group INTEGER NOT NULL, covered_until INTEGER,
                 key TEXT NOT NULL, minute INTEGER NOT NULL, sender TEXT NOT NULL,
                 from_me INTEGER NOT NULL, system INTEGER NOT NULL, body TEXT NOT NULL,
                 source TEXT NOT NULL DEFAULT 'export', covered_from INTEGER)"""
        )
    }

    private fun createChats(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE chats (
                 key TEXT PRIMARY KEY, chat_id TEXT, name TEXT NOT NULL,
                 excluded INTEGER NOT NULL DEFAULT 0, is_group INTEGER NOT NULL DEFAULT 0,
                 last_seen INTEGER NOT NULL DEFAULT 0)"""
        )
    }

    private fun createDiagnostics(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS diagnostics (id INTEGER PRIMARY KEY AUTOINCREMENT, report TEXT NOT NULL)")
    }

    private fun createMediaOutbox(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS media_outbox (
                 id INTEGER PRIMARY KEY AUTOINCREMENT, dedup_key TEXT NOT NULL UNIQUE, kind TEXT NOT NULL,
                 chat TEXT NOT NULL, chat_id TEXT, line_message_id TEXT,
                 file_path TEXT, source_url TEXT, mime TEXT, width INTEGER, height INTEGER,
                 sent_at INTEGER NOT NULL)"""
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createDiagnostics(db)
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE outbox ADD COLUMN chat_id TEXT")
            db.execSQL("ALTER TABLE outbox ADD COLUMN line_message_id TEXT")
            db.execSQL("ALTER TABLE outbox ADD COLUMN sticker_id TEXT")
            // Chats were keyed by name; they become keyed by LINE's chat id once one is seen.
            db.execSQL("ALTER TABLE chats RENAME TO chats_v2")
            createChats(db)
            db.execSQL(
                """INSERT INTO chats (key, chat_id, name, excluded, is_group, last_seen)
                   SELECT 'name:' || name, NULL, name, excluded, is_group, last_seen FROM chats_v2"""
            )
            db.execSQL("DROP TABLE chats_v2")
            createMediaOutbox(db)
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE outbox ADD COLUMN from_me INTEGER NOT NULL DEFAULT 0")
            createHistoryOutbox(db)
        }
        if (oldVersion < 5) {
            if (oldVersion == 4) {
                db.execSQL("ALTER TABLE history_outbox ADD COLUMN source TEXT NOT NULL DEFAULT 'export'")
                db.execSQL("ALTER TABLE history_outbox ADD COLUMN covered_from INTEGER")
            }
            createScreenKeys(db)
        }
    }

    // ------------------------------------------------------------ diagnostics

    @Synchronized
    fun addDiagnostic(report: String) {
        val db = writableDatabase
        db.insert("diagnostics", null, ContentValues().apply { put("report", report) })
        db.execSQL("DELETE FROM diagnostics WHERE id <= (SELECT MAX(id) FROM diagnostics) - 20")
    }

    /** Newest first. */
    @Synchronized
    fun diagnostics(): List<String> =
        readableDatabase.rawQuery("SELECT report FROM diagnostics ORDER BY id DESC", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    @Synchronized
    fun clearDiagnostics() {
        writableDatabase.execSQL("DELETE FROM diagnostics")
    }

    // ------------------------------------------------------------------ chats

    /**
     * Records that a chat was seen. A chat first seen by name (before ids were
     * read, or added by hand) is taken over by its id, keeping its exclusion.
     */
    private fun touchChat(db: SQLiteDatabase, name: String, chatId: String?, isGroup: Boolean, now: Long) {
        val group = if (isGroup) 1 else 0
        val key = chatKeyOf(chatId, name)
        if (chatId != null) {
            val byId = db.rawQuery("SELECT 1 FROM chats WHERE key = ?", arrayOf(key)).use { it.moveToFirst() }
            if (!byId) {
                val adopted = db.compileStatement("UPDATE chats SET key = ?, chat_id = ? WHERE key = ?").apply {
                    bindString(1, key)
                    bindString(2, chatId)
                    bindString(3, "name:$name")
                }.executeUpdateDelete()
                if (adopted == 0) db.execSQL("INSERT INTO chats (key, chat_id, name) VALUES (?, ?, ?)", arrayOf(key, chatId, name))
            }
        } else {
            db.execSQL("INSERT OR IGNORE INTO chats (key, chat_id, name) VALUES (?, NULL, ?)", arrayOf(key, name))
        }
        db.execSQL(
            "UPDATE chats SET name = ?, last_seen = ?, is_group = MAX(is_group, ?) WHERE key = ?",
            arrayOf<Any>(name, now, group, key)
        )
    }

    private fun isExcluded(db: SQLiteDatabase, name: String, chatId: String?): Boolean =
        db.rawQuery(
            "SELECT 1 FROM chats WHERE excluded = 1 AND (key = ? OR key = ? OR (chat_id IS NULL AND name = ?))",
            arrayOf(chatKeyOf(chatId, name), "name:$name", name)
        ).use { it.moveToFirst() }

    @Synchronized
    fun isExcluded(name: String, chatId: String?): Boolean = isExcluded(readableDatabase, name, chatId)

    private fun Cursor.toChat() = Chat(getString(0), getString(1), getString(2), getInt(3) == 1, getInt(4) == 1)

    /** Excluded chats first, then the most recently seen. */
    @Synchronized
    fun chats(): List<Chat> =
        readableDatabase.rawQuery(
            "SELECT key, chat_id, name, excluded, is_group FROM chats ORDER BY excluded DESC, last_seen DESC, name",
            null
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toChat()) } }

    /** Chats that are captured, most recently seen first. */
    @Synchronized
    fun includedChats(limit: Int): List<Chat> =
        readableDatabase.rawQuery(
            "SELECT key, chat_id, name, excluded, is_group FROM chats WHERE excluded = 0 ORDER BY last_seen DESC, name LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toChat()) } }

    @Synchronized
    fun excludedEntries(): List<ExclusionEntry> =
        chats().filter { it.excluded }.map { ExclusionEntry(it.name, it.chatId) }

    /** Turns capture of a chat on or off. Turning it off also drops what is still waiting to be sent. */
    @Synchronized
    fun setExcluded(key: String, excluded: Boolean) {
        val db = writableDatabase
        db.execSQL("UPDATE chats SET excluded = ? WHERE key = ?", arrayOf<Any>(if (excluded) 1 else 0, key))
        if (!excluded) return
        val chat = db.rawQuery("SELECT chat_id, name FROM chats WHERE key = ?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) to it.getString(1) else null
        } ?: return
        val (chatId, name) = chat
        db.execSQL("DELETE FROM outbox WHERE chat = ? OR (chat_id IS NOT NULL AND chat_id = ?)", arrayOf(name, chatId ?: ""))
        db.execSQL("DELETE FROM media_outbox WHERE chat = ? OR (chat_id IS NOT NULL AND chat_id = ?)", arrayOf(name, chatId ?: ""))
        db.execSQL("DELETE FROM history_outbox WHERE chat = ? OR (chat_id IS NOT NULL AND chat_id = ?)", arrayOf(name, chatId ?: ""))
    }

    /** Excludes a chat by name before it has been seen. */
    @Synchronized
    fun excludeByName(name: String) {
        val db = writableDatabase
        val existing = db.rawQuery("SELECT key FROM chats WHERE name = ?", arrayOf(name)).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        if (existing.isEmpty()) {
            db.execSQL("INSERT OR IGNORE INTO chats (key, chat_id, name) VALUES (?, NULL, ?)", arrayOf("name:$name", name))
            setExcluded("name:$name", true)
        } else {
            existing.forEach { setExcluded(it, true) }
        }
    }

    /** Applies the exclusions a newly paired phone receives from the server. */
    @Synchronized
    fun applyExclusions(entries: List<ExclusionEntry>) {
        val db = writableDatabase
        for (entry in entries) {
            val key = chatKeyOf(entry.chatId, entry.chat)
            db.insertWithOnConflict("chats", null, ContentValues().apply {
                put("key", key)
                put("chat_id", entry.chatId)
                put("name", entry.chat)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            setExcluded(key, true)
        }
    }

    // --------------------------------------------------------------- messages

    /**
     * Records a captured message. Returns true when something was queued for
     * upload: false for one seen before, or one from an excluded chat. A sticker
     * also queues its image.
     */
    @Synchronized
    fun capture(message: Captured, now: Long = System.currentTimeMillis()): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val seen = ContentValues().apply {
                put("dedup_key", message.dedupKey)
                put("at", now)
            }
            if (db.insertWithOnConflict("seen", null, seen, SQLiteDatabase.CONFLICT_IGNORE) == -1L) {
                db.setTransactionSuccessful()
                return false
            }

            touchChat(db, message.chat, message.chatId, message.isGroup, now)
            if (isExcluded(db, message.chat, message.chatId)) {
                db.setTransactionSuccessful()
                return false
            }

            db.insertWithOnConflict("outbox", null, ContentValues().apply {
                put("dedup_key", message.dedupKey)
                put("chat", message.chat)
                put("chat_id", message.chatId)
                put("line_message_id", message.messageId)
                put("sticker_id", message.stickerId)
                put("sender", message.sender)
                put("body", message.body)
                put("is_group", if (message.isGroup) 1 else 0)
                put("sent_at", message.sentAt)
                put("from_me", if (message.fromMe) 1 else 0)
            }, SQLiteDatabase.CONFLICT_IGNORE)
            if (message.stickerUrl != null) {
                db.insertWithOnConflict("media_outbox", null, ContentValues().apply {
                    put("dedup_key", "sticker:${message.dedupKey}")
                    put("kind", "sticker")
                    put("chat", message.chat)
                    put("chat_id", message.chatId)
                    put("line_message_id", message.messageId)
                    put("source_url", message.stickerUrl)
                    put("sent_at", message.sentAt)
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.insert("recent", null, ContentValues().apply {
                put("chat", message.chat)
                put("sender", message.sender)
                put("body", message.body.take(200))
                put("sent_at", message.sentAt)
            })
            db.execSQL("DELETE FROM recent WHERE id <= (SELECT MAX(id) FROM recent) - $RECENT_KEEP")
            db.execSQL("DELETE FROM seen WHERE at < ?", arrayOf<Any>(now - SEEN_KEEP_MS))
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    private fun Cursor.stringOrNull(index: Int): String? = if (isNull(index)) null else getString(index)
    private fun Cursor.intOrNull(index: Int): Int? = if (isNull(index)) null else getInt(index)

    @Synchronized
    fun nextBatch(limit: Int): List<QueuedMessage> =
        readableDatabase.rawQuery(
            """SELECT id, chat, sender, body, is_group, sent_at, chat_id, line_message_id, sticker_id, dedup_key, from_me
               FROM outbox ORDER BY id LIMIT ?""",
            arrayOf(limit.toString())
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val message = Captured(
                        chat = cursor.getString(1),
                        sender = cursor.getString(2),
                        body = cursor.getString(3),
                        isGroup = cursor.getInt(4) == 1,
                        sentAt = cursor.getLong(5),
                        chatId = cursor.stringOrNull(6),
                        messageId = cursor.stringOrNull(7),
                        stickerId = cursor.stringOrNull(8),
                        fromMe = cursor.getInt(10) == 1,
                    )
                    add(QueuedMessage(cursor.getLong(0), message, cursor.getString(9)))
                }
            }
        }

    @Synchronized
    fun removeFromQueue(rowIds: List<Long>) {
        if (rowIds.isEmpty()) return
        writableDatabase.execSQL("DELETE FROM outbox WHERE id IN (${rowIds.joinToString(",")})")
    }

    @Synchronized
    fun queueSize(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM outbox", null).use { it.moveToFirst(); it.getInt(0) }

    // ------------------------------------------------------------------ media

    /** Queues a photo saved at [filePath]. Returns false if the same photo was already queued. */
    @Synchronized
    fun queuePhoto(
        dedupKey: String, chat: Chat, filePath: String, mime: String, width: Int, height: Int, sentAt: Long,
    ): Boolean =
        writableDatabase.insertWithOnConflict("media_outbox", null, ContentValues().apply {
            put("dedup_key", dedupKey)
            put("kind", "photo")
            put("chat", chat.name)
            put("chat_id", chat.chatId)
            put("file_path", filePath)
            put("mime", mime)
            put("width", width)
            put("height", height)
            put("sent_at", sentAt)
        }, SQLiteDatabase.CONFLICT_IGNORE) != -1L

    @Synchronized
    fun nextMedia(limit: Int): List<QueuedMedia> =
        readableDatabase.rawQuery(
            """SELECT id, dedup_key, kind, chat, chat_id, line_message_id, file_path, source_url, mime, width, height, sent_at
               FROM media_outbox ORDER BY id LIMIT ?""",
            arrayOf(limit.toString())
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        QueuedMedia(
                            c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.stringOrNull(4),
                            c.stringOrNull(5), c.stringOrNull(6), c.stringOrNull(7), c.stringOrNull(8),
                            c.intOrNull(9), c.intOrNull(10), c.getLong(11),
                        )
                    )
                }
            }
        }

    @Synchronized
    fun removeMedia(rowId: Long) {
        writableDatabase.execSQL("DELETE FROM media_outbox WHERE id = ?", arrayOf<Any>(rowId))
    }

    @Synchronized
    fun mediaQueueSize(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM media_outbox", null).use { it.moveToFirst(); it.getInt(0) }

    // ---------------------------------------------------------------- history

    /** Queues a whole history in one transaction, so a half-queued history is never sent. */
    @Synchronized
    fun queueHistory(import: HistoryImport, entries: List<HistoryEntry>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            insertHistory(db, import, entries)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Queues the entries read off the screen that were not queued before.
     * Returns how many were new.
     */
    @Synchronized
    fun queueScreen(import: HistoryImport, entries: List<HistoryEntry>, now: Long = System.currentTimeMillis()): Int {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val mark = db.compileStatement("INSERT OR IGNORE INTO screen_keys (key, at) VALUES (?, ?)")
            val fresh = entries.filter { e ->
                mark.clearBindings()
                mark.bindString(1, e.key)
                mark.bindLong(2, now)
                mark.executeInsert() != -1L
            }
            if (fresh.isNotEmpty()) insertHistory(db, import, fresh)
            db.execSQL("DELETE FROM screen_keys WHERE at < ?", arrayOf<Any>(now - SCREEN_KEYS_KEEP_MS))
            db.setTransactionSuccessful()
            return fresh.size
        } finally {
            db.endTransaction()
        }
    }

    /** LINE's id of the only known chat called [name], if there is exactly one. */
    @Synchronized
    fun chatIdForName(name: String): String? =
        readableDatabase.rawQuery("SELECT chat_id FROM chats WHERE name = ?", arrayOf(name)).use { c ->
            if (c.count == 1 && c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }

    private fun insertHistory(db: SQLiteDatabase, import: HistoryImport, entries: List<HistoryEntry>) {
            val statement = db.compileStatement(
                """INSERT INTO history_outbox
                     (import_id, chat, chat_id, is_group, covered_until, key, minute, sender, from_me, system, body,
                      source, covered_from)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
            )
            for (e in entries) {
                statement.clearBindings()
                statement.bindString(1, import.importId)
                statement.bindString(2, import.chat)
                if (import.chatId != null) statement.bindString(3, import.chatId) else statement.bindNull(3)
                statement.bindLong(4, if (import.isGroup) 1 else 0)
                if (import.coveredUntil != null) statement.bindLong(5, import.coveredUntil) else statement.bindNull(5)
                statement.bindString(6, e.key)
                statement.bindLong(7, e.minute)
                statement.bindString(8, e.sender)
                statement.bindLong(9, if (e.fromMe) 1 else 0)
                statement.bindLong(10, if (e.system) 1 else 0)
                statement.bindString(11, e.body)
                statement.bindString(12, import.source)
                if (import.coveredFrom != null) statement.bindLong(13, import.coveredFrom) else statement.bindNull(13)
                statement.executeInsert()
            }
    }

    /**
     * The next slice of the oldest queued history: at most [maxEntries] entries
     * and about [maxChars] characters, cut between minutes so the server sees
     * every entry of a minute together.
     */
    @Synchronized
    fun nextHistoryBatch(maxEntries: Int, maxChars: Int): HistoryBatch? {
        val db = readableDatabase
        val importId = db.rawQuery("SELECT import_id FROM history_outbox ORDER BY id LIMIT 1", null).use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: return null
        val remaining = db.rawQuery("SELECT COUNT(*) FROM history_outbox WHERE import_id = ?", arrayOf(importId)).use {
            it.moveToFirst(); it.getInt(0)
        }
        var import: HistoryImport? = null
        val rowIds = ArrayList<Long>()
        val entries = ArrayList<HistoryEntry>()
        var chars = 0
        db.rawQuery(
            """SELECT id, chat, chat_id, is_group, covered_until, key, minute, sender, from_me, system, body,
                      source, covered_from
               FROM history_outbox WHERE import_id = ? ORDER BY id LIMIT ?""",
            arrayOf(importId, maxEntries.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val body = c.getString(10)
                val size = body.length + c.getString(7).length + 150
                if (entries.isNotEmpty() && chars + size > maxChars) break
                chars += size
                if (import == null) {
                    import = HistoryImport(
                        importId, c.getString(1), c.stringOrNull(2), c.getInt(3) == 1, if (c.isNull(4)) null else c.getLong(4),
                        c.getString(11), if (c.isNull(12)) null else c.getLong(12),
                    )
                }
                rowIds += c.getLong(0)
                entries += HistoryEntry(c.getString(5), c.getLong(6), c.getString(7), c.getInt(8) == 1, c.getInt(9) == 1, body)
            }
        }
        if (entries.size < remaining) {
            val lastMinute = entries.last().minute
            val cut = entries.indexOfFirst { it.minute == lastMinute }
            if (cut > 0) {
                while (entries.size > cut) {
                    entries.removeAt(entries.lastIndex)
                    rowIds.removeAt(rowIds.lastIndex)
                }
            }
        }
        return HistoryBatch(import!!, rowIds, entries)
    }

    @Synchronized
    fun removeHistory(rowIds: List<Long>) {
        if (rowIds.isEmpty()) return
        writableDatabase.execSQL("DELETE FROM history_outbox WHERE id IN (${rowIds.joinToString(",")})")
    }

    @Synchronized
    fun dropHistory(importId: String) {
        writableDatabase.execSQL("DELETE FROM history_outbox WHERE import_id = ?", arrayOf(importId))
    }

    @Synchronized
    fun historyQueueSize(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM history_outbox", null).use { it.moveToFirst(); it.getInt(0) }

    // ----------------------------------------------------------------- recent

    @Synchronized
    fun recent(): List<RecentEntry> =
        readableDatabase.rawQuery("SELECT chat, sender, body, sent_at FROM recent ORDER BY id DESC LIMIT 10", null)
            .use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(RecentEntry(cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getLong(3)))
                    }
                }
            }
}
