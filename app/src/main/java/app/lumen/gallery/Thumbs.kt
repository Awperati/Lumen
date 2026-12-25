package app.lumen.gallery

import android.content.ContentResolver
import android.content.Context
import android.graphics.*
import android.os.Bundle
import android.os.Process
import android.provider.DocumentsContract
import android.util.LruCache
import android.view.View
import java.io.File
import java.io.RandomAccessFile
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * Thumbnails, in three layers:
 *  1. a small LRU of GPU bitmaps decoded at the size actually shown,
 *  2. a memory-mapped file of 32 px previews, so a fast fling shows blurred photos instead of grey,
 *  3. the thumbnails Android's media index already keeps on disk.
 */
object Thumbs {
    const val S = 0; const val M = 1; const val L = 2; const val XL = 3
    const val FIT = 4
    private val px = intArrayOf(128, 256, 384, 1080)

    private lateinit var cr: ContentResolver
    private lateinit var micro: Micro
    private val cache = object : LruCache<Long, Bitmap>(40 shl 20) {
        override fun sizeOf(key: Long, b: Bitmap) = b.width * b.height * 4
    }
    private val tiny = LruCache<Long, Bitmap>(1200)
    private val queues = ArrayList<Queue>()
    private val busy = HashSet<Long>()
    private val failed = HashSet<Long>()
    private var workers = 0
    private const val MAX = 4
    private val pool = ThreadPoolExecutor(MAX, MAX, 3, TimeUnit.SECONDS, LinkedBlockingQueue()).apply { allowCoreThreadTimeOut(true) }

    fun init(c: Context) {
        if (::cr.isInitialized) return
        cr = c.applicationContext.contentResolver
        micro = Micro(c.applicationContext.cacheDir)
    }

    fun key(id: Long, mod: Int, tier: Int) = (id shl 23) or ((mod.toLong() and 0xFFFFF) shl 3) or tier.toLong()
    fun tierFor(cell: Float) = when { cell <= 150 -> S; cell <= 270 -> M; cell <= 520 -> L; else -> XL }

    fun get(key: Long): Bitmap? = cache.get(key)

    /** Counts the previews unpacked so far, so that a view can limit how many it asks for in one frame. */
    var made = 0; private set

    /** Best picture available right now: the wanted size, any other size, or the 32 px preview. */
    fun any(key: Long, unpack: Boolean = true): Bitmap? {
        cache.get(key)?.let { return it }
        val base = key and 3L.inv()
        for (t in XL downTo S) cache.get(base or t.toLong())?.let { return it }
        if (key and FIT.toLong() != 0L) return null
        val mk = key shr 3
        tiny.get(mk)?.let { return it }
        if (!unpack) return null
        return micro.get(mk)?.also { tiny.put(mk, it); made++ }
    }

    fun trim(all: Boolean) { if (all) { cache.evictAll(); tiny.evictAll() } else cache.trimToSize(10 shl 20) }
    fun bytes() = cache.size()

    /** One per view. The view replaces the whole list on every draw, so scrolled-away work is dropped at once. */
    class Queue(val view: View) {
        internal var keys = LongArray(64); internal var video = BooleanArray(64); internal var n = 0
        private var nk = LongArray(64); private var nv = BooleanArray(64); private var nn = 0
        fun begin() { nn = 0 }
        fun want(key: Long, isVideo: Boolean) {
            if (nn == nk.size) { nk = nk.copyOf(nn * 2); nv = nv.copyOf(nn * 2) }
            nk[nn] = key; nv[nn++] = isVideo
        }
        fun commit() = synchronized(busy) {
            val a = keys; val b = video
            keys = nk; video = nv; n = nn; nk = a; nv = b
            if (n > 0) { if (this !in queues) queues.add(this); wake() } else queues.remove(this)
        }
        fun clear() { synchronized(busy) { n = 0; queues.remove(this) } }
    }

    private fun wake() { while (workers < MAX && workers < queues.sumOf { it.n }) { workers++; pool.execute(::work) } }

    private fun work() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND + 4)
        while (true) {
            var q: Queue? = null; var key = 0L; var vid = false
            synchronized(busy) {
                outer@ for (i in queues.indices.reversed()) {
                    val c = queues[i]
                    while (c.n > 0) {
                        c.n--
                        val k = c.keys[c.n]
                        if (k in busy || k in failed || cache.get(k) != null) continue
                        key = k; vid = c.video[c.n]; q = c; busy.add(k); break@outer
                    }
                }
                if (q == null) { workers--; return }
            }
            val b = try { load(key, vid) } catch (e: Throwable) { null }
            synchronized(busy) { busy.remove(key); if (b == null) { if (failed.size > 500) failed.clear(); failed.add(key) } }
            if (b != null) { cache.put(key, b); q!!.view.postInvalidateOnAnimation() }
        }
    }

    fun retryFailed() = synchronized(busy) { failed.clear() }

    private fun load(key: Long, video: Boolean): Bitmap? {
        val id = key shr 23; val tier = (key and 3).toInt(); val fit = key and FIT.toLong() != 0L
        val needMicro = !fit && !micro.has(key shr 3)
        val size = px[tier]
        val uri = Media.uri(id, video)
        val b = if (tier == XL && !video) decode(ImageDecoder.createSource(cr, uri), size, !fit, needMicro) { 0 }
        else small(uri, size, !fit, needMicro)
        if (!needMicro) return b
        micro.put(key shr 3, b)
        return b.copy(Bitmap.Config.HARDWARE, false) ?: b
    }

    fun small(uri: android.net.Uri, size: Int, crop: Boolean, soft: Boolean): Bitmap {
        val opts = Bundle().apply { putParcelable(ContentResolver.EXTRA_SIZE, Point(512, 384)) }
        var turn = 0
        val src = ImageDecoder.createSource(Callable {
            cr.openTypedAssetFile(uri, "image/*", opts, null)!!.also { turn = it.extras?.getInt(DocumentsContract.EXTRA_ORIENTATION, 0) ?: 0 }
        })
        return decode(src, size, crop, soft) { turn }
    }

    private inline fun decode(src: ImageDecoder.Source, size: Int, crop: Boolean, soft: Boolean, crossinline turn: () -> Int): Bitmap {
        val b = ImageDecoder.decodeBitmap(src) { d, info, _ ->
            val w = info.size.width; val h = info.size.height
            val s = if (crop) size / minOf(w, h).toFloat() else size / maxOf(w, h).toFloat()
            var tw = w; var th = h
            // Leave small mismatches to the GPU; only shrink when it saves real memory.
            if (s < .8f) { tw = maxOf(1, ceil(w * s).toInt()); th = maxOf(1, ceil(h * s).toInt()); d.setTargetSize(tw, th) }
            if (crop) { val m = minOf(tw, th); val l = (tw - m) / 2; val t = (th - m) / 2; d.crop = Rect(l, t, l + m, t + m) }
            d.allocator = if (soft) ImageDecoder.ALLOCATOR_SOFTWARE else ImageDecoder.ALLOCATOR_HARDWARE
        }
        val r = turn()
        if (r == 0) return b
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { setRotate(r.toFloat()) }, true)
    }

    /** Fixed-size 32x32 RGB565 records in one mapped file. The pages belong to the OS cache, not to the app's heap. */
    private class Micro(dir: File) {
        private val rec = 32 * 32 * 2
        private val chunk = 512
        private val data = RandomAccessFile(File(dir, "micro.bin"), "rw")
        private val index = RandomAccessFile(File(dir, "micro.idx"), "rw")
        private val slots = HashMap<Long, Int>()
        private val maps = ArrayList<MappedByteBuffer>()
        private var count = 0

        init {
            val n = minOf(index.length() / 8, data.length() / rec).toInt()
            if (n > 0) {
                val b = java.nio.ByteBuffer.allocate(n * 8)
                index.seek(0); index.readFully(b.array())
                for (i in 0 until n) slots[b.long] = i
            }
            count = n
            // Edited or deleted photos leave dead records behind. Start over if the file gets silly.
            if (count > 120_000) { slots.clear(); count = 0; index.setLength(0); data.setLength(0) }
        }

        private fun map(slot: Int): MappedByteBuffer {
            val c = slot / chunk
            while (maps.size <= c) maps.add(data.channel.map(FileChannel.MapMode.READ_WRITE, maps.size.toLong() * chunk * rec, (chunk * rec).toLong()))
            return maps[c]
        }

        @Synchronized fun has(k: Long) = k in slots

        @Synchronized fun get(k: Long): Bitmap? {
            val s = slots[k] ?: return null
            val b = map(s).duplicate(); b.position(s % chunk * rec); b.limit(b.position() + rec)
            return Bitmap.createBitmap(32, 32, Bitmap.Config.RGB_565).apply { copyPixelsFromBuffer(b) }
        }

        fun put(k: Long, src: Bitmap) {
            val m = Bitmap.createBitmap(32, 32, Bitmap.Config.RGB_565)
            var s = src
            while (s.width > 128) s = Bitmap.createScaledBitmap(s, s.width / 2, s.height / 2, true)
            Canvas(m).drawBitmap(s, null, Rect(0, 0, 32, 32), Paint(Paint.FILTER_BITMAP_FLAG))
            synchronized(this) {
                if (k in slots) return
                val b = map(count).duplicate(); b.position(count % chunk * rec)
                m.copyPixelsToBuffer(b)
                index.seek(count * 8L); index.writeLong(k)
                slots[k] = count++
            }
        }
    }
}
