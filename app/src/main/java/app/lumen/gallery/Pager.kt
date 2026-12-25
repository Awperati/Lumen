package app.lumen.gallery

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.net.Uri
import android.view.*
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot

/** Maps stored pixels to upright pixels for an EXIF orientation. [w] and [h] are the stored size. */
fun exifMatrix(o: Int, w: Float, h: Float) = Matrix().apply {
    when (o) {
        2 -> setValues(floatArrayOf(-1f, 0f, w, 0f, 1f, 0f, 0f, 0f, 1f))
        3 -> setValues(floatArrayOf(-1f, 0f, w, 0f, -1f, h, 0f, 0f, 1f))
        4 -> setValues(floatArrayOf(1f, 0f, 0f, 0f, -1f, h, 0f, 0f, 1f))
        5 -> setValues(floatArrayOf(0f, 1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f))
        6 -> setValues(floatArrayOf(0f, -1f, h, 1f, 0f, 0f, 0f, 0f, 1f))
        7 -> setValues(floatArrayOf(0f, -1f, h, -1f, 0f, w, 0f, 0f, 1f))
        8 -> setValues(floatArrayOf(0f, 1f, 0f, -1f, 0f, w, 0f, 0f, 1f))
    }
}

/** Reads any rectangle of a photo at any scale without decoding the rest of it. */
class Regions(c: Context, uri: Uri) : AutoCloseable {
    private val pfd = c.contentResolver.openFileDescriptor(uri, "r")!!
    private val dec: BitmapRegionDecoder
    val toUpright: Matrix
    private val toRaw = Matrix()
    val w: Int; val h: Int
    private val rawW: Int; private val rawH: Int

    init {
        val mime = c.contentResolver.getType(uri) ?: ""
        // HEIF decoders apply rotation themselves; for everything else it is up to us.
        val o = if (mime.contains("hei") || mime.contains("avif")) 1 else runCatching { ExifInterface(pfd.fileDescriptor).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }.getOrDefault(1)
        android.system.Os.lseek(pfd.fileDescriptor, 0, android.system.OsConstants.SEEK_SET)
        dec = try { BitmapRegionDecoder.newInstance(pfd) } catch (e: Exception) { pfd.close(); throw e }
        rawW = dec.width; rawH = dec.height
        toUpright = exifMatrix(o, rawW.toFloat(), rawH.toFloat())
        toUpright.invert(toRaw)
        w = if (o >= 5) rawH else rawW; h = if (o >= 5) rawW else rawH
    }

    class Patch(val bmp: Bitmap, val toImage: Matrix)

    /** [r] is in upright image pixels. The result knows how to place itself back there. */
    fun read(r: RectF, sample: Int, hardware: Boolean): Patch? {
        val f = RectF(); toRaw.mapRect(f, r)
        val b = Rect(); f.roundOut(b)
        if (!b.intersect(0, 0, rawW, rawH)) return null
        val bmp = dec.decodeRegion(b, BitmapFactory.Options().apply { inSampleSize = sample; if (hardware) inPreferredConfig = Bitmap.Config.HARDWARE }) ?: return null
        val m = Matrix().apply { setScale(b.width() / bmp.width.toFloat(), b.height() / bmp.height.toFloat()); postTranslate(b.left.toFloat(), b.top.toFloat()); postConcat(toUpright) }
        return Patch(bmp, m)
    }

    override fun close() { dec.recycle(); runCatching { pfd.close() } }
}

/**
 * Full-screen photo pager with zoom. It keeps at most three screen-sized pictures plus one sharp patch
 * for the part of the photo that is zoomed into, whatever the photo's real resolution is.
 */
class Pager(c: Context, private val host: GlassHost) : View(c) {
    private class Page(val id: Long, val uri: Uri, val video: Boolean, val w: Int, val h: Int, val thumbKey: Long) {
        var bmp: Bitmap? = null; var anim: Drawable? = null; var asked = false; var dead = false
    }

    var set: Media.Set = Media.EMPTY.all; private set
    var pos = 0; private set
    var onPage: (Int) -> Unit = {}
    var onTapped: () -> Unit = {}
    var onDismiss: (Boolean) -> Unit = {}
    var onInfo: () -> Unit = {}
    var onScrub: (Float) -> Unit = {}
    var onHoldChanged: (Boolean) -> Unit = {}
    /** 0 keeps the background clear, 1 fully covers the grid underneath. */
    var shade = 1f; private set
    var bgColor = Ui.bg; set(v) { field = v; redraw() }
    /** Moves the photo up while the info sheet is open. */
    var lift = 0f; set(v) { field = v; redraw() }

    private val pages = HashMap<Int, Page>()
    private var offset = 0f                              // horizontal drag between pages
    private var zoom = 1f; private var px = 0f; private var py = 0f   // zoom and pan of the current page
    private var dragX = 0f; private var dragY = 0f; private var pulling = false
    private var open = 1f; private val from = RectF()    // open/close flight
    private var regions: Regions? = null; private var regionsFor = -1L
    private var patch: Regions.Patch? = null; private var patchId = -1L
    private var anim: ValueAnimator? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val fit = RectF(); private val r = RectF(); private val clip = RectF(); private val tmp = RectF()
    private val gap = dp(22f)
    private val hq = ThreadPoolExecutor(1, 1, 3, TimeUnit.SECONDS, LinkedBlockingDeque()).apply { allowCoreThreadTimeOut(true) }
    private var closed = false

    private fun redraw() { invalidate(); host.touch(); onMove() }
    var onMove: () -> Unit = {}

    /** Keeps the video surface exactly over the page it belongs to. */
    fun place(v: View) {
        val k = if (pulling || shade < 1f && open == 1f) 1f - (abs(dragY) / height).coerceIn(0f, .45f) else 1f
        v.translationX = offset + dragX; v.translationY = dragY - lift; v.scaleX = k; v.scaleY = k
    }

    fun show(s: Media.Set, i: Int) {
        val same = i < s.size && pages[pos]?.id == s.id(i) && pages[pos]?.thumbKey == s.key(i, Thumbs.L or Thumbs.FIT)
        set = s
        val keep = if (same) pages[pos] else null
        pages.clear()
        pos = i.coerceIn(0, maxOf(0, s.size - 1))
        keep?.let { pages[pos] = it }
        if (!same) { resetZoom(); dropPatch() }
        ensure(); redraw()
    }

    private fun page(i: Int): Page? {
        if (i !in 0 until set.size) return null
        return pages.getOrPut(i) { Page(set.id(i), set.uri(i), set.video(i), set.w(i), set.h(i), set.key(i, Thumbs.L or Thumbs.FIT)) }
    }

    private fun ensure() {
        val it = pages.entries.iterator()
        while (it.hasNext()) { val e = it.next(); if (abs(e.key - pos) > 1) { e.value.dead = true; (e.value.anim as? AnimatedImageDrawable)?.stop(); it.remove() } }
        if (width == 0) return
        for (i in intArrayOf(pos, pos + 1, pos - 1)) page(i)?.let { load(it, i == pos) }
        for ((k, p) in pages) (p.anim as? AnimatedImageDrawable)?.let { d -> if (k == pos) d.start() else d.stop() }
    }

    private fun load(p: Page, current: Boolean) {
        if (p.asked) return
        p.asked = true
        val vw = width; val vh = height
        val job = Runnable {
            if (p.dead || closed) return@Runnable
            val quick = if (p.id >= 0 && p.bmp == null) runCatching { Thumbs.small(p.uri, 512, false, false) }.getOrNull() else null
            if (quick != null) post { if (p.bmp == null) { p.bmp = quick; redraw() } }
            if (p.dead || closed) return@Runnable
            val full = runCatching {
                if (p.video) context.contentResolver.loadThumbnail(p.uri, android.util.Size(vw, vh), null)
                else {
                    val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(context.contentResolver, p.uri)) { d, info, _ ->
                        val s = minOf(vw / info.size.width.toFloat(), vh / info.size.height.toFloat())
                        if (s < 1f) d.setTargetSize(maxOf(1, (info.size.width * s).toInt()), maxOf(1, (info.size.height * s).toInt()))
                    }
                    if (d is android.graphics.drawable.BitmapDrawable) d.bitmap else { post { attach(p, d) }; null }
                }
            }.getOrNull()
            if (full != null) post { if (!p.dead) { p.bmp = full; redraw(); if (pages[pos] === p) onSharp() } }
        }
        if (current) (hq.queue as LinkedBlockingDeque<Runnable>).let { q -> if (hq.poolSize > 0 && q.size > 0) { q.addFirst(job); hq.prestartCoreThread() } else hq.execute(job) } else hq.execute(job)
    }

    private fun attach(p: Page, d: Drawable) {
        if (p.dead) return
        p.anim = d; d.callback = this
        if (pages[pos] === p) (d as? AnimatedImageDrawable)?.start()
        redraw()
    }
    override fun verifyDrawable(who: Drawable) = pages.values.any { it.anim === who } || super.verifyDrawable(who)
    override fun invalidateDrawable(d: Drawable) { if (pages.values.any { it.anim === d }) redraw() else super.invalidateDrawable(d) }

    /** True when the picture on screen carries an Ultra HDR gain map. */
    fun hdr() = pages[pos]?.bmp?.hasGainmap() == true
    var onSharp: () -> Unit = {}

    private fun size(p: Page, out: RectF) {
        val d = p.anim; val b = p.bmp
        val iw = if (p.w > 0) p.w.toFloat() else d?.intrinsicWidth?.toFloat() ?: b?.width?.toFloat() ?: 3f
        val ih = if (p.h > 0) p.h.toFloat() else d?.intrinsicHeight?.toFloat() ?: b?.height?.toFloat() ?: 4f
        val s = minOf(width / iw, height / ih); val w = iw * s; val h = ih * s
        out.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    fun currentRect(): RectF { val q = RectF(); page(pos)?.let { size(it, q) }; return q }
    val zoomed get() = zoom > 1.02f
    val isVideo get() = pos < set.size && set.video(pos)

    override fun onDraw(c: Canvas) {
        c.drawColor((bgColor and 0xFFFFFF) or ((shade * 255).toInt() shl 24))
        if (set.size == 0) return
        val step = width + gap
        for (i in intArrayOf(pos - 1, pos + 1, pos)) {
            val x = offset + (i - pos) * step
            if (abs(x) >= width + gap || (i != pos && (open < 1f || pulling))) continue
            val p = page(i) ?: continue
            size(p, fit)
            if (i == pos) {
                r.set(fit)
                scale(r, zoom, width / 2f + px, height / 2f + py)
                r.offset(x + dragX, dragY - lift)
                if (pulling || shade < 1f && open == 1f) { val k = 1f - (abs(dragY) / height).coerceIn(0f, .45f); scale(r, k, r.centerX(), r.centerY()) }
                if (open < 1f) {
                    // Between a square, centre-cropped cell and the whole photo.
                    val k = maxOf(from.width() / fit.width(), from.height() / fit.height())
                    val sw = fit.width() * k / 2; val sh = fit.height() * k / 2
                    tmp.set(from.centerX() - sw, from.centerY() - sh, from.centerX() + sw, from.centerY() + sh)
                    clip.set(lerp(from.left, r.left, open), lerp(from.top, r.top, open), lerp(from.right, r.right, open), lerp(from.bottom, r.bottom, open))
                    r.set(lerp(tmp.left, r.left, open), lerp(tmp.top, r.top, open), lerp(tmp.right, r.right, open), lerp(tmp.bottom, r.bottom, open))
                    c.save(); c.clipRect(clip); paintPage(c, p, r); c.restore()
                } else paintPage(c, p, r)
            } else { fit.offset(x, 0f); paintPage(c, p, fit) }
        }
    }

    private fun scale(q: RectF, k: Float, cx: Float, cy: Float) {
        val w = q.width() * k; val h = q.height() * k
        val nx = cx + (q.centerX() - width / 2f) * k; val ny = cy + (q.centerY() - height / 2f) * k
        if (cx == q.centerX() && cy == q.centerY()) q.set(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2) else q.set(nx - w / 2, ny - h / 2, nx + w / 2, ny + h / 2)
    }

    private fun paintPage(c: Canvas, p: Page, q: RectF) {
        p.anim?.let { d -> d.setBounds(0, 0, d.intrinsicWidth, d.intrinsicHeight); c.save(); c.translate(q.left, q.top); c.scale(q.width() / d.intrinsicWidth, q.height() / d.intrinsicHeight); d.draw(c); c.restore(); return }
        val b = p.bmp
        if (b != null) c.drawBitmap(b, null, q, paint)
        else Thumbs.any(p.thumbKey)?.let { t -> c.drawBitmap(t, null, q, paint) } ?: Thumbs.any(p.thumbKey and Thumbs.FIT.toLong().inv())?.let { t ->
            // The grid's square thumbnail covers the middle of the photo.
            val m = minOf(q.width(), q.height()); tmp.set(q.centerX() - m / 2, q.centerY() - m / 2, q.centerX() + m / 2, q.centerY() + m / 2); c.drawBitmap(t, null, tmp, paint)
        }
        val s = patch
        if (s != null && patchId == p.id && zoomed) {
            val rg = regions ?: return
            c.save(); c.clipRect(q); c.translate(q.left, q.top); c.scale(q.width() / rg.w, q.height() / rg.h); c.concat(s.toImage); c.drawBitmap(s.bmp, 0f, 0f, paint); c.restore()
        }
    }

    // ---- sharp patch ----

    private val sharpen = Runnable {
        val p = pages[pos] ?: return@Runnable
        if (!zoomed || p.video || p.anim != null) return@Runnable
        size(p, fit); r.set(fit); scale(r, zoom, width / 2f + px, height / 2f + py)
        val vis = RectF(r); if (!vis.intersect(-width * .08f, -height * .08f, width * 1.08f, height * 1.08f)) return@Runnable
        val fr = RectF((vis.left - r.left) / r.width(), (vis.top - r.top) / r.height(), (vis.right - r.left) / r.width(), (vis.bottom - r.top) / r.height())
        val shownW = r.width(); val base = p.bmp?.width ?: 0
        if (shownW <= base * 1.1f) return@Runnable
        hq.execute {
            if (closed || p.dead) return@execute
            val got = runCatching {
                if (regionsFor != p.id || regions == null) { regions?.close(); regions = null; regions = Regions(context, p.uri); regionsFor = p.id }
                val g = regions!!
                var s = 1; while (g.w / (s * 2) >= shownW) s *= 2
                g.read(RectF(fr.left * g.w, fr.top * g.h, fr.right * g.w, fr.bottom * g.h), s, true)
            }.getOrNull() ?: return@execute
            post { if (pages[pos] === p) { patch = got; patchId = p.id; redraw() } }
        }
    }
    private fun dropPatch() { patch = null; patchId = -1; removeCallbacks(sharpen) }
    private fun later() { removeCallbacks(sharpen); postDelayed(sharpen, 90) }

    private fun resetZoom() { zoom = 1f; px = 0f; py = 0f }

    // ---- movement ----

    fun flyIn(cell: RectF) { from.set(cell); open = 0f; shade = 0f; run(0f, 1f, 340) { open = it; shade = it } }

    fun flyOut(cell: RectF?, done: () -> Unit) {
        closed = true
        val s0 = shade
        if (cell == null) { run(1f, 0f, 200, { done() }) { shade = s0 * it; alpha = it }; return }
        from.set(cell); pulling = false
        val z = zoom; val x = px; val y = py; val dx = dragX; val dy = dragY; val l = lift
        run(1f, 0f, 300, { done() }) { open = it; shade = s0 * it; zoom = lerp(1f, z, it); px = x * it; py = y * it; dragX = dx * it; dragY = dy * it; lift = l * it }
    }

    private fun run(a: Float, b: Float, ms: Long, end: () -> Unit = {}, f: (Float) -> Unit) {
        anim?.cancel()
        anim = ValueAnimator.ofFloat(a, b).apply {
            duration = ms; interpolator = Ui.ease
            addUpdateListener { f(it.animatedValue as Float); redraw() }
            addListener(object : AnimatorListenerAdapter() { var off = false
                override fun onAnimationCancel(x: Animator) { off = true }
                override fun onAnimationEnd(x: Animator) { if (!off) { anim = null; end() } } })
            start()
        }
    }

    fun jump(i: Int) {
        if (i == pos || i !in 0 until set.size) return
        pos = i; offset = 0f; resetZoom(); dropPatch(); ensure(); onPage(pos); redraw()
    }

    private fun turn(d: Int) {
        val to = -(width + gap) * d
        run(offset, to, 300, {
            if (d != 0) { pos += d; offset = 0f; resetZoom(); dropPatch(); ensure(); onPage(pos); redraw() }
        }) { offset = it; onScrub(-it / (width + gap)) }
    }

    private fun bounds(): FloatArray {
        val p = page(pos) ?: return floatArrayOf(0f, 0f)
        size(p, fit)
        return floatArrayOf(maxOf(0f, (fit.width() * zoom - width) / 2), maxOf(0f, (fit.height() * zoom - height) / 2))
    }

    private fun maxZoom(): Float { val p = page(pos) ?: return 3f; size(p, fit); return maxOf(3.5f, p.w / fit.width() * 2.5f) }

    private fun settleZoom() {
        val z1 = zoom.coerceIn(1f, maxZoom()); val z0 = zoom; val x0 = px; val y0 = py
        zoom = z1; val b = bounds(); zoom = z0
        val x1 = if (z1 <= 1.02f) 0f else (px * z1 / z0).coerceIn(-b[0], b[0]); val y1 = if (z1 <= 1.02f) 0f else (py * z1 / z0).coerceIn(-b[1], b[1])
        if (z0 == z1 && x0 == x1 && y0 == y1) { later(); return }
        run(0f, 1f, 240, { later() }) { zoom = lerp(z0, z1, it); px = lerp(x0, x1, it); py = lerp(y0, y1, it) }
    }

    private fun zoomBy(k: Float, fx: Float, fy: Float) {
        val cx = fx - width / 2f; val cy = fy - height / 2f
        px = cx - (cx - px) * k; py = cy - (cy - py) * k; zoom *= k
    }

    private val scaler = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean { if (isVideo || pulling || closed || abs(offset) > 4f) return false; anim?.cancel(); return true }
        override fun onScale(d: ScaleGestureDetector): Boolean {
            var k = d.scaleFactor
            if (zoom * k < 1f || zoom * k > maxZoom()) k = 1f + (k - 1f) * .4f
            zoomBy(k, d.focusX, d.focusY); redraw(); return true
        }
        override fun onScaleEnd(d: ScaleGestureDetector) = settleZoom()
    }).apply { isQuickScaleEnabled = false }

    private val slop = ViewConfiguration.get(c).scaledTouchSlop
    private var axis = 0                                 // 0 undecided, 1 pages, 2 vertical, 3 pan
    private var lx = 0f; private var ly = 0f; private var dx0 = 0f; private var dy0 = 0f; private var multi = false
    private var tracker: VelocityTracker? = null
    private var lastTap = 0L; private var tapX = 0f; private var tapY = 0f; private var isHeld = false
    private val single = Runnable { onTapped() }
    private val hold = Runnable { isHeld = true; onHoldChanged(true) }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (closed || open < .6f) return true
        scaler.onTouchEvent(e)
        val t = tracker ?: VelocityTracker.obtain().also { tracker = it }
        t.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (anim?.isRunning == true && offset != 0f) { anim?.end() }
                axis = 0; multi = false; isHeld = false; lx = e.x; ly = e.y; dx0 = e.x; dy0 = e.y; t.clear(); t.addMovement(e)
                removeCallbacks(sharpen); postDelayed(hold, 400)
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                multi = true; removeCallbacks(hold)
                val k = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) (if (e.actionIndex == 0) 1 else 0) else 0
                lx = e.getX(k); ly = e.getY(k); t.clear()
            }
            MotionEvent.ACTION_MOVE -> {
                if (isHeld) return true
                if (scaler.isInProgress) {
                    val fx = scaler.focusX; val fy = scaler.focusY
                    if (axis == 9) { px += fx - lx; py += fy - ly; redraw() }
                    axis = 9; lx = fx; ly = fy; return true
                }
                if (e.pointerCount > 1) return true
                if (axis == 9) { axis = if (zoomed) 3 else 8; lx = e.x; ly = e.y }
                val dx = e.x - lx; val dy = e.y - ly
                if (axis == 0) {
                    if (hypot(e.x - dx0, e.y - dy0) < slop) return true
                    removeCallbacks(hold)
                    val side = abs(e.x - dx0) > abs(e.y - dy0)
                    axis = if (zoomed) { val b = bounds(); if (side && ((px >= b[0] - 1 && dx > 0) || (px <= -b[0] + 1 && dx < 0))) 1 else 3 } else if (side) 1 else 2
                    if (axis == 2 && lift > 0f) axis = 4
                    lx = e.x; ly = e.y; return true
                }
                when (axis) {
                    1 -> { val end = (pos == 0 && offset + dx > 0) || (pos == set.size - 1 && offset + dx < 0); offset += if (end) dx * .35f else dx; onScrub(-offset / (width + gap)) }
                    2 -> { if (dragY + dy > 0 || pulling) { pulling = true; dragX += dx; dragY += dy; shade = 1f - (abs(dragY) / (height * .45f)).coerceIn(0f, 1f) } else if (e.y - dy0 < -dp(40f)) { axis = 8; onInfo() } }
                    3 -> { val b = bounds(); px = soft(px + dx, b[0], dx); py = soft(py + dy, b[1], dy) }
                    4 -> if (e.y - dy0 > dp(40f)) { axis = 8; onDismiss(false) }
                }
                lx = e.x; ly = e.y
                if (axis != 8) redraw()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold)
                t.computeCurrentVelocity(1000); val vx = t.xVelocity; val vy = t.yVelocity
                if (isHeld) onHoldChanged(false)
                else when (axis) {
                    0 -> if (!multi && e.actionMasked == MotionEvent.ACTION_UP) taps(e)
                    1 -> { val d = if (offset < 0 && (vx < -dp(300f) || offset < -width * .45f) && pos < set.size - 1) 1 else if (offset > 0 && (vx > dp(300f) || offset > width * .45f) && pos > 0) -1 else 0; turn(d) }
                    2 -> if (pulling) {
                        if (dragY > dp(70f) || vy > dp(700f)) onDismiss(true)
                        else { val x = dragX; val y = dragY; val s = shade; run(1f, 0f, 260, { pulling = false; shade = 1f; redraw() }) { dragX = x * it; dragY = y * it; shade = lerp(1f, s, it) } }
                    }
                    3 -> {
                        val b = bounds(); val x0 = px; val y0 = py
                        val x1 = (px + vx * .18f).coerceIn(-b[0], b[0]); val y1 = (py + vy * .18f).coerceIn(-b[1], b[1])
                        run(0f, 1f, 480, { later() }) { px = lerp(x0, x1, it); py = lerp(y0, y1, it) }
                    }
                    9 -> settleZoom()
                }
                tracker?.recycle(); tracker = null
            }
        }
        return true
    }

    private fun soft(v: Float, lim: Float, d: Float) = if (abs(v) > lim) v - d * .6f else v

    private fun taps(e: MotionEvent) {
        val now = e.eventTime
        if (!isVideo && now - lastTap < 280 && hypot(e.x - tapX, e.y - tapY) < dp(60f)) {
            removeCallbacks(single); lastTap = 0
            val z0 = zoom; val x0 = px; val y0 = py
            if (zoomed) run(1f, 0f, 280, { resetZoom(); dropPatch(); redraw() }) { zoom = lerp(1f, z0, it); px = x0 * it; py = y0 * it }
            else {
                val p = page(pos) ?: return; size(p, fit)
                val z = maxOf(2.4f, maxOf(width / fit.width(), height / fit.height())).coerceAtMost(maxZoom())
                zoomBy(z, e.x, e.y); val b = bounds(); val x1 = px.coerceIn(-b[0], b[0]); val y1 = py.coerceIn(-b[1], b[1])
                zoom = 1f; px = 0f; py = 0f
                run(0f, 1f, 300, { later() }) { zoom = lerp(1f, z, it); px = x1 * it; py = y1 * it }
            }
            return
        }
        lastTap = now; tapX = e.x; tapY = e.y
        removeCallbacks(single); postDelayed(single, if (isVideo) 0 else 240)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { pages.values.forEach { it.asked = false }; resetZoom(); dropPatch(); ensure() }

    fun release() {
        closed = true
        pages.values.forEach { it.dead = true; (it.anim as? AnimatedImageDrawable)?.stop() }
        hq.queue.clear()
        hq.execute { regions?.close(); regions = null }
    }
    /** After an edit the same item has new pixels. */
    fun reloadCurrent() { pages.remove(pos)?.dead = true; dropPatch(); hq.execute { regions?.close(); regions = null; regionsFor = -1 }; ensure(); redraw() }
}

/** The row of small thumbnails under the photo. Dragging it scrubs through the set. */
class Strip(c: Context, private val host: GlassHost) : View(c) {
    var set: Media.Set = Media.EMPTY.all
    var at = 0f; set(v) { field = v; invalidate() }
    var onScrubTo: (Int) -> Unit = {}
    private val q = Thumbs.Queue(this); private val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val r = RectF(); private val path = Path(); private val s = Rect()
    init { ownEdges() }
    private val cw = dp(27f); private val gap = dp(2.5f)
    private val scroller = android.widget.OverScroller(c); private var tr: VelocityTracker? = null; private var lx = 0f; private var dn = 0f; private var last = -1

    override fun onDraw(c: Canvas) {
        if (scroller.computeScrollOffset()) { move(scroller.currX / 1000f); postInvalidateOnAnimation() }
        if (set.size == 0) return
        val step = cw + gap; val mid = width / 2f; val n = (mid / step).toInt() + 2; val k = Math.round(at)
        q.begin()
        for (d in n downTo -n) {
            val i = k + d; if (i !in 0 until set.size) continue
            val off = i - at; val near = (1f - abs(off)).coerceIn(0f, 1f)
            // The current item is wider and set apart, like the film strip on iOS.
            val push = off.coerceIn(-1f, 1f) * dp(11f); val w = cw + near * dp(9f)
            val cx = mid + off * step + push
            r.set(cx - w / 2, 0f, cx + w / 2, height.toFloat())
            val key = set.key(i, Thumbs.S); var b = Thumbs.get(key)
            if (b == null) { q.want(key, set.video(i)); b = Thumbs.any(key) }
            if (b == null) { p.color = Ui.fill; c.drawRoundRect(r, dp(4f), dp(4f), p) }
            else { val cut = (b.width * (1 - w / height) / 2).toInt().coerceAtLeast(0); s.set(cut, 0, b.width - cut, b.height); c.drawBitmap(b, s, r, p) }
        }
        q.commit()
    }

    private fun move(v: Float) { at = v.coerceIn(0f, maxOf(0f, set.size - 1f)); val i = Math.round(at); if (i != last) { last = i; tap(); onScrubTo(i) } }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val t = tr ?: VelocityTracker.obtain().also { tr = it }
        t.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { scroller.abortAnimation(); lx = e.x; dn = e.x; last = Math.round(at) }
            MotionEvent.ACTION_MOVE -> { move(at - (e.x - lx) / (cw + gap)); lx = e.x }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                t.computeCurrentVelocity(1000)
                val v = -t.xVelocity / (cw + gap)
                if (abs(e.x - dn) < dp(6f)) move(Math.round(at + (e.x - width / 2f) / (cw + gap)).toFloat())
                else { val to = Math.round(at + v * .25f).coerceIn(0, maxOf(0, set.size - 1)); scroller.startScroll((at * 1000).toInt(), 0, ((to - at) * 1000).toInt(), 0, 420); invalidate() }
                tr?.recycle(); tr = null
            }
        }
        return true
    }
    override fun onDetachedFromWindow() { q.clear(); super.onDetachedFromWindow() }
}
