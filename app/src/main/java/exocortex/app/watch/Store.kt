package exocortex.app.watch

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * The app's own database (private to the app, excluded from backups: it holds the
 * pairing key and session keys).
 *
 *  sessions, packets  every BLE notification the watch sends, saved as it arrives and
 *                     before anything is decoded, with the session key
 *  batches            each decoded sync, marked unsent until the phone's watch.ingest
 *                     accepts it
 *  kv                 settings: the pairing key, the watch's address, the goals last sent
 */
class Store(ctx: Context) : SQLiteOpenHelper(ctx, "watch.db", null, 1) {

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""create table batches (id integer primary key, created integer not null, trigger text not null,
                      payload text not null, pushed_at integer)""")
        db.execSQL("""create table sessions (id integer primary key, started_at real not null, trigger text not null,
                      key blob, batch integer references batches)""")
        db.execSQL("""create table packets (id integer primary key, session integer not null references sessions,
                      received_at real not null, uuid text not null, raw blob not null)""")
        db.execSQL("create index packets_session on packets (session, id)")
        db.execSQL("create table kv (k text primary key, v text not null)")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}

    // ---- recording

    fun newSession(trigger: String, key: ByteArray?): Long = writableDatabase.insertOrThrow("sessions", null,
        ContentValues().apply { put("started_at", now()); put("trigger", trigger); put("key", key) })

    fun setSessionKey(session: Long, key: ByteArray) {
        writableDatabase.update("sessions", ContentValues().apply { put("key", key) }, "id = ?", arrayOf("$session"))
    }

    fun packet(session: Long, uuid: String, raw: ByteArray, t: Double) {
        writableDatabase.insertOrThrow("packets", null, ContentValues().apply {
            put("session", session); put("received_at", t); put("uuid", uuid); put("raw", raw)
        })
    }

    class Recorded(val id: Long, val trigger: String, val startedAt: Double, val key: ByteArray?,
                   val packets: List<Triple<String, ByteArray, Double>>)

    fun sessionIds(): List<Long> = readableDatabase.rawQuery("select id from sessions order by id", null).use { c ->
        buildList { while (c.moveToNext()) add(c.getLong(0)) }
    }

    fun recorded(id: Long): Recorded? {
        val db = readableDatabase
        val head = db.rawQuery("select trigger, started_at, key from sessions where id = ?", arrayOf("$id")).use { c ->
            if (c.moveToFirst()) Triple(c.getString(0), c.getDouble(1), if (c.isNull(2)) null else c.getBlob(2)) else null
        } ?: return null
        val pk = db.rawQuery("select uuid, raw, received_at from packets where session = ? order by id", arrayOf("$id")).use { c ->
            buildList { while (c.moveToNext()) add(Triple(c.getString(0), c.getBlob(1), c.getDouble(2))) }
        }
        return Recorded(id, head.first, head.second, head.third, pk)
    }

    /** Deletes every recorded session and the syncs already delivered; keeps undelivered ones
     *  and the settings (the pairing key). Returns how many sessions went. */
    fun clearRecordings(): Int {
        val db = writableDatabase
        val n: Int
        db.beginTransaction()
        try {
            db.delete("packets", null, null)
            n = db.delete("sessions", null, null)
            db.delete("batches", "pushed_at is not null", null)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        db.execSQL("vacuum")
        return n
    }

    // ---- outbox

    fun addBatch(trigger: String, payload: String, session: Long? = null): Long {
        val db = writableDatabase
        val id = db.insertOrThrow("batches", null, ContentValues().apply {
            put("created", now().toLong()); put("trigger", trigger); put("payload", payload)
        })
        if (session != null) db.update("sessions", ContentValues().apply { put("batch", id) }, "id = ?", arrayOf("$session"))
        return id
    }

    fun unsent(): List<Pair<Long, String>> =
        readableDatabase.rawQuery("select id, payload from batches where pushed_at is null order by id", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0) to c.getString(1)) }
        }

    fun markPushed(id: Long) {
        writableDatabase.update("batches", ContentValues().apply { put("pushed_at", now().toLong()) }, "id = ?", arrayOf("$id"))
    }

    fun pendingCount(): Int = readableDatabase.rawQuery("select count(*) from batches where pushed_at is null", null)
        .use { c -> c.moveToFirst(); c.getInt(0) }

    // ---- settings

    operator fun get(k: String): String? =
        readableDatabase.rawQuery("select v from kv where k = ?", arrayOf(k)).use { c -> if (c.moveToFirst()) c.getString(0) else null }

    operator fun set(k: String, v: String?) {
        if (v == null) writableDatabase.delete("kv", "k = ?", arrayOf(k))
        else writableDatabase.insertWithOnConflict("kv", null, ContentValues().apply { put("k", k); put("v", v) },
            SQLiteDatabase.CONFLICT_REPLACE)
    }

    companion object {
        fun now() = System.currentTimeMillis() / 1000.0
    }
}
