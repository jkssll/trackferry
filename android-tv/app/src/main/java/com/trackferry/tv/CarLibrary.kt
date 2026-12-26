package com.trackferry.tv

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.annotation.WorkerThread
import java.io.File

internal data class KeepKey(val type: String, val id: String) {
    companion object {
        fun of(item: Collection): KeepKey {
            require(item.source in setOf("playlist", "favorites", "album", "artist"))
            return KeepKey(item.source, if (item.source == "artist") item.name else item.id)
        }
        fun song(id: Long) = KeepKey("song", id.toString())
    }
}

internal data class KeptList(
    val key: KeepKey, val name: String, val cover: String, val ordered: Boolean, val playlist: String,
    val resumeIndex: Int, val resumePosition: Long, val synced: Long, val skipped: Int, val ids: List<Long>,
)

internal enum class KeepPhase { Pending, Saving, Stored, Missing, Failed }
internal data class KeepTask(
    val song: NasTrack, val kbps: Int, val phase: KeepPhase = KeepPhase.Pending, val attempts: Int = 0,
    val next: Long = 0, val reason: String = "", val bytes: Long = 0, val total: Long = 0, val dressed: Boolean = false,
)

/**
 * 只在 IO 线程上开库。页面读快照，播放器和淘汰只查内存。
 * 改勾选时和 CarStore 共用一把锁，提交和更新保护名单之间不能发生淘汰。
 */
internal object CarLibrary {
    private var database: SQLiteDatabase? = null
    private val db get() = checkNotNull(database)
    @Volatile private var owners = emptyMap<String, String>()
    @Volatile private var protected = emptyMap<String, Set<Long>>()

    fun owner(link: TvLink) = owners[link.server.pin] ?: carOwner(link.server.pin, link.token)
    fun kept(owner: String) = protected[owner].orEmpty()
    fun hasSelections() = protected.isNotEmpty()
    fun selectedOwners() = protected.keys

    private inline fun transaction(work: () -> Unit) {
        db.beginTransaction()
        try { work(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    @WorkerThread @Synchronized fun open(context: Context, link: TvLink?) {
        check(CarMode.on.value)
        if (database == null) {
            database = SQLiteDatabase.openOrCreateDatabase(File(context.noBackupFilesDir, "car_library.db"), null)
            try {
                if (db.version == 0) transaction {
                    db.execSQL("CREATE TABLE owner(pin TEXT PRIMARY KEY, owner TEXT UNIQUE NOT NULL)")
                    db.execSQL("""CREATE TABLE keep_list(owner TEXT, type TEXT, id TEXT, name TEXT, cover TEXT,
                        ordered INTEGER, playlist TEXT, resume_index INTEGER, resume_ms INTEGER, synced INTEGER,
                        skipped INTEGER, PRIMARY KEY(owner,type,id))""")
                    db.execSQL("""CREATE TABLE keep_item(owner TEXT, type TEXT, id TEXT, pos INTEGER, track INTEGER,
                        PRIMARY KEY(owner,type,id,pos))""")
                    db.execSQL("CREATE INDEX membership ON keep_item(owner,track)")
                    db.execSQL("""CREATE TABLE song(owner TEXT, track INTEGER, title TEXT, artist TEXT, album TEXT,
                        album_id TEXT, duration INTEGER, cover TEXT, PRIMARY KEY(owner,track))""")
                    db.execSQL("""CREATE TABLE task(owner TEXT, track INTEGER, kbps INTEGER, phase TEXT DEFAULT 'Pending',
                        attempts INTEGER DEFAULT 0, next INTEGER DEFAULT 0, reason TEXT DEFAULT '', bytes INTEGER DEFAULT 0,
                        total INTEGER DEFAULT 0, dressed INTEGER DEFAULT 0, PRIMARY KEY(owner,track))""")
                    db.version = 1
                }
                owners = db.rawQuery("SELECT pin,owner FROM owner", null).use { c ->
                    buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
                }
                index()
            } catch (e: Exception) { close(); throw e }
        }
        if (link != null && link.server.pin !in owners) {
            // 首次沿用旧版音频键的前缀。以后只按 pin 找，换凭据不改键。
            val id = owner(link)
            db.execSQL("INSERT INTO owner VALUES(?,?)", arrayOf(link.server.pin, id))
            owners = owners + (link.server.pin to id)
        }
    }

    @Synchronized fun isOpen() = database != null

    @Synchronized fun close() {
        database?.close()
        database = null
        owners = emptyMap()
        protected = emptyMap()
    }

    private fun index() {
        val byOwner = mutableMapOf<String, MutableSet<Long>>()
        db.rawQuery("SELECT DISTINCT owner,track FROM keep_item", null).use { c ->
            while (c.moveToNext()) byOwner.getOrPut(c.getString(0)) { HashSet() }.add(c.getLong(1))
        }
        protected = byOwner
    }

    @Synchronized fun lists(owner: String): List<KeptList> {
        val items = mutableMapOf<KeepKey, MutableList<Long>>()
        db.rawQuery("SELECT type,id,track FROM keep_item WHERE owner=? ORDER BY type,id,pos", arrayOf(owner)).use { c ->
            while (c.moveToNext()) items.getOrPut(KeepKey(c.getString(0), c.getString(1))) { ArrayList() }.add(c.getLong(2))
        }
        return db.rawQuery("SELECT * FROM keep_list WHERE owner=? ORDER BY synced DESC", arrayOf(owner)).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val key = KeepKey(c.getString(1), c.getString(2))
                    add(KeptList(key, c.getString(3), c.getString(4), c.getInt(5) != 0, c.getString(6),
                        c.getInt(7), c.getLong(8), c.getLong(9), c.getInt(10), items[key].orEmpty()))
                }
            }
        }
    }

    /** 列表可能因某个来源断线变短。按本次顺序补新歌，没返回的仍留在末尾。 */
    @Synchronized fun select(owner: String, key: KeepKey, name: String, cover: String, queue: ListeningQueue, kbps: Int): Int {
        val songs = queue.tracks.filter { it.id > 0 }
        val skipped = queue.tracks.size - songs.size
        val args = arrayOf(owner, key.type, key.id)
        // 来源暂时全都读不到时，连同原来的续播位置、顺序规则一起保留。
        if (songs.isEmpty() && db.rawQuery("SELECT 1 FROM keep_list WHERE owner=? AND type=? AND id=?", args)
                .use { it.moveToFirst() }) return skipped
        val ids = songs.mapTo(ArrayList()) { it.id }
        val returned = ids.toHashSet()
        val resume = queue.tracks.getOrNull(queue.resumeIndex)?.id
        transaction {
            db.rawQuery("SELECT track FROM keep_item WHERE owner=? AND type=? AND id=? ORDER BY pos", args).use { c ->
                while (c.moveToNext()) if (c.getLong(0) !in returned) ids.add(c.getLong(0))
            }
            db.execSQL("DELETE FROM keep_item WHERE owner=? AND type=? AND id=?", args)
            db.execSQL("INSERT OR REPLACE INTO keep_list VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                arrayOf<Any>(owner, key.type, key.id, name, cover, if (queue.ordered) 1 else 0, queue.playlist,
                    ids.indexOfFirst { it == resume }, queue.resumePosition, System.currentTimeMillis(), skipped))
            db.compileStatement("INSERT INTO keep_item VALUES(?,?,?,?,?)").use { insert ->
                insert.bindString(1, owner)
                insert.bindString(2, key.type)
                insert.bindString(3, key.id)
                ids.forEachIndexed { pos, id ->
                    insert.bindLong(4, pos.toLong())
                    insert.bindLong(5, id)
                    insert.executeInsert()
                }
            }
            for (song in songs) {
                db.execSQL("INSERT OR REPLACE INTO song VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf<Any>(owner, song.id, song.title, song.artist, song.album, song.albumId, song.duration, song.cover))
                db.execSQL("INSERT OR IGNORE INTO task(owner,track,kbps) VALUES(?,?,?)", arrayOf<Any>(owner, song.id, kbps))
            }
        }
        index()
        return skipped
    }

    /** 取消最后一个引用才撤任务。音频由 CarStore 降为自动存，显式删除另走删除入口。 */
    @Synchronized fun remove(owner: String, key: KeepKey?) {
        transaction {
            val where = if (key == null) "owner=?" else "owner=? AND type=? AND id=?"
            val args = if (key == null) arrayOf(owner) else arrayOf(owner, key.type, key.id)
            db.delete("keep_item", where, args)
            db.delete("keep_list", where, args)
            for (table in listOf("song", "task")) db.delete(table,
                "owner=? AND track NOT IN (SELECT track FROM keep_item WHERE owner=?)", arrayOf(owner, owner))
        }
        index()
    }

    @Synchronized fun tasks(owner: String): Map<Long, KeepTask> =
        db.rawQuery("""SELECT track,title,artist,album,album_id,duration,cover,kbps,phase,attempts,next,reason,bytes,total,dressed
            FROM task JOIN song USING(owner,track) WHERE owner=? ORDER BY task.rowid""", arrayOf(owner)).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    val song = NasTrack(c.getLong(0), c.getString(1), c.getString(2), c.getString(3),
                        c.getString(4), c.getLong(5), c.getString(6))
                    put(song.id, KeepTask(song, c.getInt(7), KeepPhase.valueOf(c.getString(8)), c.getInt(9),
                        c.getLong(10), c.getString(11), c.getLong(12), c.getLong(13), c.getInt(14) != 0))
                }
            }
        }

    @Synchronized fun save(owner: String, changes: Iterable<KeepTask>) {
        transaction {
            for (t in changes) db.execSQL("""UPDATE task SET phase=?,attempts=?,next=?,reason=?,bytes=?,total=?,dressed=?
                WHERE owner=? AND track=? AND kbps=?""", arrayOf<Any>(t.phase.name, t.attempts, t.next, t.reason,
                t.bytes, t.total, if (t.dressed) 1 else 0, owner, t.song.id, t.kbps))
        }
    }
}
