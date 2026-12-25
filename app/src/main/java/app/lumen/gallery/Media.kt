package app.lumen.gallery

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.MediaStore.Files.FileColumns as F
import java.io.File
import java.nio.ByteBuffer
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

class Folder(val id: Int, val name: String)

/**
 * The whole library as parallel primitive arrays, oldest first.
 * 20,000 items take well under 1 MB, and the grid can find any item by arithmetic alone.
 */
class Media(val size: Int, val folders: List<Folder>) {
    val ids = LongArray(size)
    val taken = IntArray(size)
    val mod = IntArray(size)
    val dur = IntArray(size)
    val w = ShortArray(size)
    val h = ShortArray(size)
    val kb = IntArray(size)
    val folder = ShortArray(size)
    val flags = ByteArray(size)
    var external: Uri? = null
    val all: Set by lazy { Set(this, IntArray(size) { it }) }

    /** An ordered selection of library positions. Albums, search results and the library itself are all sets. */
    class Set(val m: Media, val at: IntArray) {
        val size get() = at.size
        fun id(i: Int) = m.ids[at[i]]
        fun taken(i: Int) = m.taken[at[i]]
        fun flag(i: Int, f: Int) = m.flags[at[i]].toInt() and f != 0
        fun video(i: Int) = flag(i, VIDEO)
        fun fav(i: Int) = flag(i, FAV)
        fun dur(i: Int) = m.dur[at[i]]
        fun w(i: Int) = m.w[at[i]].toInt() and 0xFFFF
        fun h(i: Int) = m.h[at[i]].toInt() and 0xFFFF
        fun uri(i: Int): Uri = m.external ?: uri(id(i), video(i))
        fun key(i: Int, tier: Int) = Thumbs.key(id(i), m.mod[at[i]], tier)
        fun indexOf(id: Long): Int { for (i in at.indices) if (m.ids[at[i]] == id) return i; return -1 }
        inline fun filter(p: (Int) -> Boolean): Set {
            val out = IntArray(at.size); var n = 0
            for (x in at) if (p(x)) out[n++] = x
            return Set(m, out.copyOf(n))
        }
    }

    fun byIds(ids2: Collection<Long>): Set { val s = if (ids2 is HashSet) ids2 else HashSet(ids2); return all.filter { ids[it] in s } }
    fun byFlag(f: Int) = all.filter { flags[it].toInt() and f != 0 }
    fun byFolder(i: Int) = all.filter { folder[it].toInt() == i }

    companion object {
        const val VIDEO = 1; const val FAV = 2; const val GIF = 4; const val RAW = 8; const val SHOT = 16; const val PANO = 32
        val EMPTY = Media(0, emptyList())
        private const val MAGIC = 0x4C554D33

        fun uri(id: Long, video: Boolean): Uri = ContentUris.withAppendedId(
            if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

        /** Reads the library from the system index. Returns null when the query itself fails. */
        fun query(c: Context, trashed: Boolean = false, hidden: Boolean = false, where: String? = null, args: Array<String>? = null): Media? {
            val cols = arrayOf(F._ID, F.MEDIA_TYPE, F.DATE_TAKEN, F.DATE_MODIFIED, F.WIDTH, F.HEIGHT, F.ORIENTATION, F.DURATION,
                F.BUCKET_ID, F.BUCKET_DISPLAY_NAME, F.IS_FAVORITE, F.MIME_TYPE, F.SIZE, F.DATE_ADDED)
            val base = "${F.MEDIA_TYPE} IN (${F.MEDIA_TYPE_IMAGE},${F.MEDIA_TYPE_VIDEO})"
            val q = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, if (where == null) base else "$base AND ($where)")
                args?.let { putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, it) }
                if (trashed) putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
            }
            val cur = try { c.contentResolver.query(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), cols, q, null) } catch (e: Exception) { null } ?: return null
            cur.use {
                val folders = ArrayList<Folder>(); val folderAt = HashMap<Int, Int>()
                val m = Media(it.count, folders)
                var n = 0
                while (it.moveToNext() && n < m.size) {
                    val id = it.getLong(0)
                    if (!trashed && (id in Store.hidden) != hidden) continue
                    m.ids[n] = id
                    val mod = it.getLong(3)
                    var t = it.getLong(2) / 1000
                    if (t <= 0) {
                        val known = if (it.getInt(1) == F.MEDIA_TYPE_IMAGE && !trashed) RealDates.lookup(id, mod.toInt()) else 0
                        t = if (known > 0) known.toLong() else if (mod > 0) mod else it.getLong(13)
                    }
                    m.taken[n] = t.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                    m.mod[n] = mod.toInt()
                    val turned = it.getInt(6) % 180 != 0
                    var w = it.getInt(4); var h = it.getInt(5)
                    if (turned) { val x = w; w = h; h = x }
                    m.w[n] = w.coerceAtMost(65535).toShort(); m.h[n] = h.coerceAtMost(65535).toShort()
                    m.dur[n] = it.getInt(7)
                    val b = it.getInt(8)
                    val fi = folderAt.getOrPut(b) { folders.add(Folder(b, it.getString(9) ?: "Internal storage")); folders.size - 1 }
                    m.folder[n] = fi.toShort()
                    val mime = it.getString(11) ?: ""
                    var f = 0
                    if (it.getInt(1) == F.MEDIA_TYPE_VIDEO) f = VIDEO
                    if (it.getInt(10) != 0) f = f or FAV
                    if (mime == "image/gif") f = f or GIF
                    if (mime.endsWith("dng") || mime.contains("raw")) f = f or RAW
                    if (folders[fi].name.contains("screenshot", true)) f = f or SHOT
                    if (f and VIDEO == 0 && w > 0 && h > 0 && maxOf(w, h) > 2.4f * minOf(w, h) && maxOf(w, h) > 3000) f = f or PANO
                    m.flags[n] = f.toByte()
                    m.kb[n] = (it.getLong(12) / 1024).toInt()
                    n++
                }
                return m.sorted(n)
            }
        }

        private fun read(f: File): Media? = runCatching {
            val b = ByteBuffer.wrap(f.readBytes())
            if (b.int != MAGIC) return null
            val n = b.int
            val folders = List(b.int) { Folder(b.int, String(ByteArray(b.short.toInt()).also { a -> b.get(a) })) }
            Media(n, folders).apply {
                b.asLongBuffer().get(ids); b.position(b.position() + 8 * n)
                for (a in arrayOf(taken, mod, dur, kb)) { b.asIntBuffer().get(a); b.position(b.position() + 4 * n) }
                for (a in arrayOf(w, h, folder)) { b.asShortBuffer().get(a); b.position(b.position() + 2 * n) }
                b.get(flags)
            }
        }.getOrNull()

        /** The last known library, so the first frame has photos before the system query returns. */
        fun cached(c: Context) = read(File(c.cacheDir, "index"))
    }

    fun save(c: Context) = runCatching {
        val names = folders.map { it.name.toByteArray().let { a -> if (a.size > 999) a.copyOf(999) else a } }
        val b = ByteBuffer.allocate(12 + names.sumOf { it.size + 6 } + size * 31)
        b.putInt(MAGIC).putInt(size).putInt(folders.size)
        folders.forEachIndexed { i, f -> b.putInt(f.id).putShort(names[i].size.toShort()).put(names[i]) }
        b.asLongBuffer().put(ids); b.position(b.position() + 8 * size)
        for (a in arrayOf(taken, mod, dur, kb)) { b.asIntBuffer().put(a); b.position(b.position() + 4 * size) }
        for (a in arrayOf(w, h, folder)) { b.asShortBuffer().put(a); b.position(b.position() + 2 * size) }
        b.put(flags)
        val t = File(c.cacheDir, "index.tmp"); t.writeBytes(b.array()); t.renameTo(File(c.cacheDir, "index"))
    }

    /** First [n] rows ordered by capture time, using one packed long per row instead of boxed comparisons. */
    private fun sorted(n: Int): Media {
        val k = LongArray(n) { (taken[it].toLong() shl 24) or it.toLong() }
        k.sort()
        val o = Media(n, folders)
        for (i in 0 until n) {
            val j = (k[i] and 0xFFFFFF).toInt()
            o.ids[i] = ids[j]; o.taken[i] = taken[j]; o.mod[i] = mod[j]; o.dur[i] = dur[j]; o.w[i] = w[j]; o.h[i] = h[j]
            o.kb[i] = kb[j]; o.folder[i] = folder[j]; o.flags[i] = flags[j]
        }
        return o
    }

    fun same(o: Media) = size == o.size && ids.contentEquals(o.ids) && mod.contentEquals(o.mod) && flags.contentEquals(o.flags) && taken.contentEquals(o.taken) && folder.contentEquals(o.folder) && folders.map { it.name } == o.folders.map { it.name }
}

/**
 * Android leaves the capture date empty when a photo's EXIF data has no time zone and the file was copied later,
 * which is typical for imported libraries. This reads those dates once, in the background, and remembers them.
 */
object RealDates {
    private val known = HashMap<Long, Int>()
    private val missing = LinkedHashSet<Long>()
    private var file: File? = null
    private fun key(id: Long, mod: Int) = (id shl 23) or (mod.toLong() and 0x7FFFFF)

    @Synchronized fun init(c: Context) {
        if (file != null) return
        file = File(c.filesDir, "dates")
        runCatching { val b = ByteBuffer.wrap(file!!.readBytes()); while (b.remaining() >= 12) known[b.long] = b.int }
    }

    @Synchronized fun lookup(id: Long, mod: Int): Int { val k = key(id, mod); return known[k] ?: 0.also { missing.add(k) } }

    /** Returns true when at least one date was found and the library should be sorted again. */
    fun fill(c: Context): Boolean {
        val todo = synchronized(this) { missing.toList().also { missing.clear() } }
        if (todo.isEmpty()) return false
        val out = ByteBuffer.allocate(todo.size * 12); var found = false
        val f = java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
        for (k in todo) {
            val t = runCatching {
                c.contentResolver.openFileDescriptor(Media.uri(k shr 23, false), "r")!!.use { p ->
                    android.media.ExifInterface(p.fileDescriptor).let { it.getAttribute(android.media.ExifInterface.TAG_DATETIME_ORIGINAL) ?: it.getAttribute(android.media.ExifInterface.TAG_DATETIME) }?.let { f.parse(it) }?.let { (it.time / 1000).toInt() } ?: 0
                }
            }.getOrDefault(0)
            if (t > 0) found = true
            synchronized(this) { known[k] = t }
            out.putLong(k).putInt(t)
        }
        runCatching { file!!.appendBytes(out.array()) }
        return found
    }
}

object Dates {
    private val zone get() = ZoneId.systemDefault()
    private fun f(p: String) = DateTimeFormatter.ofPattern(p, Locale.getDefault())
    private val month = f("LLLL yyyy"); private val dayY = f("d MMM yyyy"); private val day = f("d MMM"); private val full = f("EEEE, d MMMM yyyy"); private val time = f("HH:mm")
    fun at(s: Int): ZonedDateTime = Instant.ofEpochSecond(s.toLong()).atZone(zone)
    fun month(s: Int): String = month.format(at(s))
    fun full(s: Int): String = full.format(at(s))
    fun time(s: Int): String = time.format(at(s))
    fun day(s: Int): String {
        val d = at(s).toLocalDate(); val now = java.time.LocalDate.now()
        return when { d == now -> "Today"; d == now.minusDays(1) -> "Yesterday"; d.year == now.year -> day.format(d); else -> dayY.format(d) }
    }
    fun range(a: Int, b: Int): String {
        val x = day(a); val y = day(b)
        return if (x == y) x else if (at(a).year == at(b).year && !y.contains("day")) "${day.format(at(a))} – $y" else "$x – $y"
    }
    fun dur(ms: Int): String { val s = (ms + 500) / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

    class Span(val start: Int, val end: Int, val year: Int, val month: Int)

    /** Groups a date-ordered set by month or year. Jumps between boundaries with binary search. */
    fun spans(s: Media.Set, byMonth: Boolean): List<Span> {
        val out = ArrayList<Span>(); var i = 0
        while (i < s.size) {
            val z = at(s.taken(i)).toLocalDate()
            val next = if (byMonth) z.withDayOfMonth(1).plusMonths(1) else z.withDayOfYear(1).plusYears(1)
            val lim = next.atStartOfDay(zone).toEpochSecond()
            var lo = i + 1; var hi = s.size
            while (lo < hi) { val mid = (lo + hi) ushr 1; if (s.taken(mid) < lim) lo = mid + 1 else hi = mid }
            out.add(Span(i, lo, z.year, z.monthValue)); i = lo
        }
        return out
    }
}
