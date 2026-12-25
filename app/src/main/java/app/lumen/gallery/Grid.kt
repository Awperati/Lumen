package app.lumen.gallery

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.*
import android.widget.OverScroller
import java.util.BitSet
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * The photo grid. One View that draws every visible cell itself: there are no child views, adapters or
 * layout passes, so scrolling a library of any size costs the same few draw calls.
 */
class Grid(c: Context, private val host: GlassHost) : View(c) {
    enum class Mode { YEARS, MONTHS, ALL }

    var set: Media.Set = Media.EMPTY.all; private set
    var mode = Mode.ALL; private set
    var padTop = 0; var padBottom = 0
    var fit = false; set(v) { field = v; invalidate() }
    var selecting = false; private set
    val selected = BitSet()
    /** Item currently flying to or from the viewer; its cell is left empty. */
    var hole = -1; set(v) { if (field != v) { field = v; invalidate() } }

    var onOpen: (Int) -> Unit = {}
    var onHold: (Int, Rect) -> Unit = { _, _ -> }
    var onSelect: (Int) -> Unit = {}
    var onScrolled: (down: Boolean) -> Unit = {}
    var onRange: (Int, Int) -> Unit = { _, _ -> }
    var onMode: (Mode) -> Unit = {}

    // Columns in portrait. Landscape shows twice as many, so cells keep about the same size.
    private val steps = intArrayOf(1, 3, 5, 9, 15)
    private var base = Store.prefs.getInt("cols", 3)
    private fun wide(w: Int, h: Int) = if (w > h) 2 else 1
    private var levels = steps
    private val cols get() = base * wide(width, height)
    private val gap = maxOf(2f, dp(1.4f))
    private var scroll = 0f
    private var atEnd = true
    private var spans: List<Dates.Span> = emptyList()

    private val queue = Thumbs.Queue(this)
    private val bmp = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val fillP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Ui.medium; setShadowLayer(dp(3f), 0f, 0f, 0x99000000.toInt()) }
    private val src = Rect(); private val dst = RectF()
    private val heart = c.getDrawable(R.drawable.i_heart_fill)!!.mutate()
    private val check = c.getDrawable(R.drawable.i_check)!!.mutate()

    private val scroller = OverScroller(c)
    private var tracker: VelocityTracker? = null
    private val slop = ViewConfiguration.get(c).scaledTouchSlop
    private val maxFling = ViewConfiguration.get(c).scaledMaximumFlingVelocity
    private var downX = 0f; private var downY = 0f; private var lastY = 0f
    private var dragging = false; private var held = false; private var sweeping = false; private var stopTap = false
    private var sweepFrom = 0; private var sweepOn = true; private var sweepBase = BitSet()
    private var barAlpha = 0f; private var barGrab = false
    private var velocity = 0f; private var velAt = 0L; private var velPos = 0f

    // Pinch state: the cell size under the fingers, and the item they are anchored to. The anchor is stored as
    // the point between the fingers plus an offset in cells, so that the photo stays exactly under them.
    private var pinch = 0f; private var anchor = -1; private var fx = 0f; private var fy = 0f; private var ox = 0f; private var oy = 0f
    private val ax get() = fx + ox * pinch
    private val ay get() = fy + oy * pinch
    private var pinchAnim: ValueAnimator? = null
    private var finger1 = -1; private var finger2 = -1; private var pinching = false
    private var span0 = 0f; private var raw0 = 0f; private var pinchV = 0f; private var pinchT = 0L
    private var flingAfter = 0; private var made = 0

    private fun cell(c: Int) = (width - gap * (c - 1)) / c
    private fun bandH() = (width - dp(32f)) * (if (mode == Mode.YEARS) .62f else .82f) + dp(14f)
    private fun contentH(): Float = padTop + padBottom + if (mode == Mode.ALL) { val r = (set.size + cols - 1) / cols; r * (cell(cols) + gap) } else spans.size * bandH()
    private fun maxScroll() = maxOf(0f, contentH() - height)

    fun set(s: Media.Set) {
        val keepId = if (!atEnd && set.size > 0 && mode == Mode.ALL) firstVisible().let { if (it in 0 until set.size) set.id(it) else -1 } else -1L
        val off = if (keepId >= 0) scroll - rowTop(firstVisible() / cols) else 0f
        val sel = if (selecting) HashSet<Long>().also { h -> forSelected { h.add(set.id(it)) } } else null
        set = s
        if (anchor >= s.size) dropPinch()
        if (mode != Mode.ALL) spans = Dates.spans(s, mode == Mode.MONTHS)
        if (sel != null) { selected.clear(); for (i in 0 until s.size) if (s.id(i) in sel) selected.set(i); onSelect(selected.cardinality()) }
        if (width > 0) {
            if (atEnd) scroll = maxScroll()
            else if (keepId >= 0) { val i = s.indexOf(keepId); if (i >= 0) scroll = rowTop(i / cols) + off }
            scroll = scroll.coerceIn(0f, maxScroll())
        }
        redraw()
    }

    fun startAtTop() { atEnd = false; scroll = 0f }
    fun toEnd() { scroller.abortAnimation(); val d = maxScroll() - scroll; if (d > height * 3) scroll = maxScroll() - height * 3; scroller.startScroll(0, scroll.toInt(), 0, (maxScroll() - scroll).toInt(), 450); redraw() }

    fun setMode(m: Mode, at: Int = -1) {
        if (m == mode && at < 0) return
        val item = if (at >= 0) at else firstVisible()
        mode = m
        spans = if (m == Mode.ALL) emptyList() else Dates.spans(set, m == Mode.MONTHS)
        scroller.abortAnimation()
        scroll = if (m == Mode.ALL) rowTop(item / cols) - padTop
        else spans.indexOfFirst { item < it.end }.coerceAtLeast(0) * bandH()
        scroll = scroll.coerceIn(0f, maxScroll())
        atEnd = false
        onMode(m)
        alpha = .3f; animate().alpha(1f).setDuration(220).setUpdateListener { host.touch() }.start()
        redraw()
    }

    fun select(on: Boolean) { selecting = on; selected.clear(); onSelect(0); redraw() }
    fun selectAll() { selected.set(0, set.size); onSelect(set.size); redraw() }
    inline fun forSelected(f: (Int) -> Unit) { var i = selected.nextSetBit(0); while (i >= 0) { f(i); i = selected.nextSetBit(i + 1) } }

    private fun redraw() { invalidate(); host.touch() }
    private fun rowTop(r: Int) = padTop + r * (cell(cols) + gap)
    private fun firstVisible(): Int {
        if (mode != Mode.ALL) return spans.getOrNull(((scroll + height / 3f - padTop) / bandH()).toInt().coerceIn(0, maxOf(0, spans.size - 1)))?.start ?: 0
        return (((scroll + padTop * .5f - padTop) / (cell(cols) + gap)).toInt().coerceAtLeast(0) * cols).coerceAtMost(maxOf(0, set.size - 1))
    }

    /** Where item [i] is on screen, scrolling it into view first when asked. */
    fun rectOf(i: Int, reveal: Boolean): RectF? {
        if (mode != Mode.ALL || i !in 0 until set.size || width == 0) return null
        val s = cell(cols); val r = i / cols
        if (reveal) {
            val top = rowTop(r)
            if (top - scroll < padTop) scroll = (top - padTop).coerceIn(0f, maxScroll())
            else if (top + s - scroll > height - padBottom) scroll = (top + s + padBottom - height).coerceIn(0f, maxScroll())
            atEnd = scroll >= maxScroll() - 1
            redraw()
        }
        val x = (i % cols) * (s + gap); val y = rowTop(r) - scroll
        return if (y > height || y + s < 0) null else RectF(x, y, x + s, y + s)
    }

    private fun itemAt(x: Float, y: Float): Int {
        if (mode != Mode.ALL) { val i = ((y + scroll - padTop) / bandH()); return if (i < 0 || i >= spans.size) -1 else i.toInt() }
        val yy = y + scroll - padTop
        if (yy < 0) return -1
        val s = cell(cols) + gap
        val i = (yy / s).toInt() * cols + (x / s).toInt().coerceIn(0, cols - 1)
        return if (i < set.size) i else -1
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        dropPinch()
        levels = IntArray(steps.size) { steps[it] * wide(w, h) }
        if (atEnd) scroll = maxScroll()
        else if (ow > 0 && mode == Mode.ALL) {
            // Turning the phone keeps the same photos at the top.
            val oc = base * wide(ow, oh); val row = ((scroll) / ((ow - gap * (oc - 1)) / oc + gap)).toInt()
            scroll = rowTop(row * oc / cols) - padTop
        }
        scroll = scroll.coerceIn(0f, maxScroll())
    }

    // ---- drawing ----

    override fun onDraw(cv: Canvas) {
        if (scroller.computeScrollOffset()) {
            val s = scroller.currY.toFloat()
            if (s != scroll) { val d = s > scroll; scroll = s; if (scroll in 0f..maxScroll()) onScrolled(d) }
            atEnd = scroll >= maxScroll() - 1
            postInvalidateOnAnimation(); host.touch()
        }
        val now = System.nanoTime()
        if (now - velAt > 8_000_000) { velocity = abs(scroll - velPos) / ((now - velAt) / 1e9f); velAt = now; velPos = scroll }
        queue.begin()
        made = Thumbs.made
        if (mode != Mode.ALL) drawBands(cv)
        else if (anchor >= 0) drawPinch(cv)
        else drawLevel(cv, cols, 1f, 0f, padTop - scroll, 255)
        // While flinging very fast the previews are enough; full thumbnails start as the list slows down.
        if (velocity > height * 7 && !scroller.isFinished) queue.begin()
        queue.commit()
        if (Thumbs.made - made >= PREVIEWS) postInvalidateOnAnimation()
        drawBar(cv)
    }

    private fun drawLevel(cv: Canvas, c: Int, s: Float, x0: Float, y0: Float, alpha: Int, load: Boolean = true) {
        val size = cell(c) * s; val step = size + gap * s
        val r0 = ((0 - y0) / step).toInt().coerceAtLeast(0)
        val r1 = ((height - y0) / step).toInt().coerceAtMost((set.size - 1) / c)
        if (set.size == 0) return
        val tier = Thumbs.tierFor(cell(c)) or if (fit) Thumbs.FIT else 0
        val f = r0 * c; val l = minOf(set.size, (r1 + 1) * c) - 1
        if (alpha == 255 && l >= f) onRange(minOf(f + (if (padTop > 0) ((padTop * .6f) / step).toInt() * c else 0), l), l)
        for (r in r1 downTo r0) {
            val top = y0 + r * step
            for (k in c - 1 downTo 0) {
                val i = r * c + k
                if (i >= set.size) continue
                val left = x0 + k * step
                if (left > width || left + size < 0) continue
                if (i == hole) continue
                dst.set(left, top, left + size, top + size)
                drawCell(cv, i, tier, alpha, size, load)
            }
        }
    }

    private fun drawCell(cv: Canvas, i: Int, tier: Int, alpha: Int, size: Float, load: Boolean) {
        val key = set.key(i, tier)
        var b = Thumbs.get(key)
        if (b == null) { if (load) queue.want(key, set.video(i)); b = Thumbs.any(key, Thumbs.made - made < PREVIEWS) }
        if (b == null) {
            fillP.color = if (Ui.dark) 0xFF1A1A1C.toInt() else 0xFFEDEDF0.toInt(); fillP.alpha = alpha
            cv.drawRect(dst, fillP)
        } else {
            bmp.alpha = alpha
            if (fit && b.width != b.height) {
                val k = minOf(dst.width() / b.width, dst.height() / b.height); val w = b.width * k / 2; val h = b.height * k / 2
                val cx = dst.centerX(); val cy = dst.centerY()
                dst.set(cx - w, cy - h, cx + w, cy + h)
            }
            cv.drawBitmap(b, null, dst, bmp)
        }
        if (size < dp(56f)) { if (selecting && selected[i]) { fillP.color = Ui.accent; fillP.alpha = 110 * alpha / 255; cv.drawRect(dst, fillP) }; return }
        // Badges fade in with the cell size instead of popping up in the middle of a pinch.
        val ink = (alpha * ((size - dp(56f)) / dp(20f)).coerceIn(0f, 1f)).toInt()
        val m = dp(6f)
        if (set.video(i)) {
            txt.textSize = minOf(dp(12.5f), size * .13f); txt.textAlign = Paint.Align.RIGHT; txt.alpha = ink
            cv.drawText(Dates.dur(set.dur(i)), dst.right - m, dst.bottom - m, txt)
        }
        if (set.fav(i)) {
            val h = minOf(dp(15f), size * .15f)
            heart.setBounds((dst.left + m).toInt(), (dst.bottom - m - h).toInt(), (dst.left + m + h).toInt(), (dst.bottom - m).toInt())
            heart.alpha = ink; heart.draw(cv)
        }
        if (selecting) {
            val on = selected[i]; val r = minOf(dp(11f), size * .12f); val cx = dst.right - m - r; val cy = dst.bottom - m - r
            if (on) { fillP.color = -1; fillP.alpha = 0x4D * alpha / 255; cv.drawRect(dst, fillP); fillP.color = Ui.accent; fillP.alpha = ink; cv.drawCircle(cx, cy, r, fillP) }
            fillP.style = Paint.Style.STROKE; fillP.strokeWidth = dp(1.5f); fillP.color = Color.WHITE; fillP.alpha = ink
            if (on || !set.video(i)) cv.drawCircle(cx, cy, r, fillP)
            fillP.style = Paint.Style.FILL
            if (on) { val q = r * .62f; check.setBounds((cx - q).toInt(), (cy - q).toInt(), (cx + q).toInt(), (cy + q).toInt()); check.alpha = ink; check.draw(cv) }
        }
    }

    /** Cross-fades between the two nearest column counts while keeping one photo under the fingers. */
    private fun drawPinch(cv: Canvas) {
        var a = 0
        while (a < levels.size - 2 && cell(levels[a + 1]) > pinch) a++
        val big = levels[a]; val small = levels[a + 1]
        // 0 = big cells, 1 = small cells; a little outside that range while a pinch stretches past the last level.
        val t = ln(cell(big) / pinch) / ln(cell(big) / cell(small))
        // Only the level the pinch is closest to loads full thumbnails. The other one is about to go away.
        drawAnchored(cv, small, abs(1f - t), 255, t > .5f)
        val al = 1f - ((t - .15f) / .7f).coerceIn(0f, 1f)
        if (al > 0f) drawAnchored(cv, big, abs(t), (al * 255).toInt(), t <= .5f)
    }

    private fun drawAnchored(cv: Canvas, c: Int, away: Float, alpha: Int, load: Boolean) {
        val s = pinch / cell(c); val step = (cell(c) + gap) * s
        val k = anchor % c; val r = anchor / c; val w = 1f - away.coerceIn(0f, 1f)
        val x = lerp(ax - k * step - pinch / 2, (width - c * step + gap * s) / 2, w)
        val natural = ay - pinch / 2 - r * step
        val rows = (set.size + c - 1) / c
        val full = padTop + padBottom + rows * (cell(c) + gap)
        // Where this level would have to scroll to, against how far it can scroll. The difference fades in as it settles.
        val wanted = padTop - (ay - cell(c) / 2 - r * (cell(c) + gap))
        val fix = wanted - wanted.coerceIn(0f, maxOf(0f, full - height))
        drawLevel(cv, c, s, x, natural + w * fix, alpha, load)
    }

    private fun drawBands(cv: Canvas) {
        val h = bandH(); val m = dp(16f)
        val a = ((scroll - padTop) / h).toInt().coerceAtLeast(0); val b = ((scroll + height - padTop) / h).toInt().coerceAtMost(spans.size - 1)
        if (spans.isEmpty()) return
        onRange(spans[a.coerceAtMost(b)].start, spans[b].end - 1)
        for (i in a..b) {
            val s = spans[i]; val y = padTop - scroll + i * h
            dst.set(m, y, width - m, y + h - dp(14f))
            val k = cover(s)
            val key = set.key(k, Thumbs.XL)
            var bm = Thumbs.get(key)
            if (bm == null) { queue.want(key, set.video(k)); val lk = set.key(k, Thumbs.L); if (Thumbs.get(lk) == null) queue.want(lk, set.video(k)); bm = Thumbs.any(key) }
            if (bm == null) { fillP.color = Ui.card; cv.drawRoundRect(dst, dp(22f), dp(22f), fillP) }
            else {
                val sh = BitmapShader(bm, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); val z = dst.width() / bm.width
                sh.setLocalMatrix(Matrix().apply { setScale(z, z); postTranslate(dst.left, dst.centerY() - bm.height * z / 2) })
                fillP.color = -1; fillP.shader = sh; cv.drawRoundRect(dst, dp(22f), dp(22f), fillP)
                fillP.shader = LinearGradient(0f, dst.top, 0f, dst.top + dp(110f), 0x80000000.toInt(), 0, Shader.TileMode.CLAMP)
                cv.drawRoundRect(dst, dp(22f), dp(22f), fillP); fillP.shader = null
            }
            txt.textAlign = Paint.Align.LEFT; txt.alpha = 255; txt.textSize = dp(26f); txt.typeface = Ui.bold
            cv.drawText(if (mode == Mode.YEARS) s.year.toString() else Dates.month(set.taken(s.start)), dst.left + dp(18f), dst.top + dp(38f), txt)
            txt.textSize = dp(14f); txt.typeface = Ui.medium
            cv.drawText("%,d".format(s.end - s.start), dst.left + dp(18f), dst.top + dp(60f), txt)
        }
    }

    private fun cover(s: Dates.Span): Int {
        for (i in s.start until minOf(s.end, s.start + 400)) if (set.fav(i) && !set.video(i)) return i
        val mid = (s.start + s.end) / 2
        for (i in mid until minOf(s.end, mid + 60)) if (!set.video(i) && !set.flag(i, Media.SHOT)) return i
        return mid
    }

    private fun drawBar(cv: Canvas) {
        val max = maxScroll()
        if (max < height * 1.5f || anchor >= 0) return
        val moving = barGrab || dragging || !scroller.isFinished
        val to = if (moving) 1f else 0f
        if (barAlpha != to) { barAlpha = if (moving) 1f else maxOf(0f, barAlpha - .03f); postInvalidateOnAnimation() }
        if (barAlpha <= 0f) return
        val y = barY(); val w = if (barGrab) dp(7f) else dp(4f); val h = dp(46f)
        fillP.color = if (Ui.dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt(); fillP.alpha = (barAlpha * 130).toInt()
        cv.drawRoundRect(width - w - dp(3f), y, width - dp(3f), y + h, w / 2, w / 2, fillP)
        if (barGrab && set.size > 0) {
            val s = Dates.month(set.taken(firstVisible())); txt.textSize = dp(16f); txt.textAlign = Paint.Align.CENTER
            val tw = txt.measureText(s) + dp(34f)
            dst.set(width - dp(28f) - tw, y + h / 2 - dp(20f), width - dp(28f), y + h / 2 + dp(20f))
            fillP.color = 0xCC2C2C2E.toInt(); cv.drawRoundRect(dst, dp(20f), dp(20f), fillP)
            txt.alpha = 255; cv.drawText(s, dst.centerX(), dst.centerY() + dp(5.5f), txt)
        }
    }

    private fun barRange() = height - padTop - padBottom - dp(46f)
    private fun barY() = padTop + (scroll / maxScroll()).coerceIn(0f, 1f) * barRange()

    // ---- touch ----

    private val hold = Runnable {
        val i = itemAt(downX, downY)
        if (i >= 0 && mode == Mode.ALL && !selecting) {
            held = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            rectOf(i, false)?.let { r -> val l = IntArray(2); getLocationInWindow(l); onHold(i, Rect(r.left.toInt() + l[0], r.top.toInt() + l[1], r.right.toInt() + l[0], r.bottom.toInt() + l[1])) }
        }
    }

    /** Two fingers are down. Nothing moves until they do, and then it starts from where the grid is right now. */
    private fun startPinch(e: MotionEvent) {
        if (mode != Mode.ALL || set.size == 0 || held || barGrab || sweeping || pinching) return
        finger1 = e.getPointerId(0); finger2 = e.getPointerId(1)
        span0 = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0)); raw0 = 0f
    }

    private fun movePinch(e: MotionEvent) {
        val a = e.findPointerIndex(finger1); val b = e.findPointerIndex(finger2)
        if (a < 0 || b < 0) return
        val span = maxOf(1f, hypot(e.getX(b) - e.getX(a), e.getY(b) - e.getY(a)))
        val x = (e.getX(a) + e.getX(b)) / 2; val y = (e.getY(a) + e.getY(b)) / 2
        if (!pinching) {
            if (abs(span - span0) < slop / 2f) return
            if (anchor < 0) {
                scroller.abortAnimation()
                val i = itemAt(x, y).let { if (it < 0) set.size - 1 else it }
                val s = cell(cols)
                anchor = i; pinch = s; fx = x; fy = y
                ox = ((i % cols) * (s + gap) + s / 2 - x) / s; oy = (rowTop(i / cols) - scroll + s / 2 - y) / s
            } else {
                // Caught while still settling: carry on from the size on screen.
                pinchAnim?.let { pinchAnim = null; it.cancel() }
                val cx = ax; val cy = ay
                fx = x; fy = y; ox = (cx - x) / pinch; oy = (cy - y) / pinch
            }
            pinching = true; flingAfter = 0; span0 = span; raw0 = ln(pinch); pinchV = 0f; pinchT = e.eventTime
            parent.requestDisallowInterceptTouchEvent(true)
        }
        val lo = ln(cell(levels.last())); val hi = ln(cell(levels.first()))
        val raw = raw0 + ln(span / span0) * 1.15f
        // Past the last level the grid gives way less and less, like a scroll past the end.
        val at = if (raw < lo) lo - .16f * (1 - exp((raw - lo) / .5f)) else if (raw > hi) hi + .16f * (1 - exp((hi - raw) / .5f)) else raw
        val dt = (e.eventTime - pinchT) / 1000f
        if (dt > 0) { pinchV = lerp(pinchV, (at - ln(pinch)) / dt, .5f); pinchT = e.eventTime }
        pinch = exp(at); fx = x; fy = y
        redraw()
    }

    private fun endPinch(time: Long) {
        finger1 = -1; finger2 = -1
        if (!pinching) return
        pinching = false
        if (time - pinchT > 50) pinchV = 0f
        // A quick pinch carries on in its direction, and a clear one always moves at least one step.
        val goal = ln(pinch) + pinchV * .1f
        val was = levels.indexOf(cols).coerceAtLeast(0)
        var best = levels.indices.minBy { abs(ln(cell(levels[it])) - goal) }
        if (best == was) { val k = goal - ln(cell(cols)); if (k > .16f && was > 0) best-- else if (k < -.16f && was < levels.size - 1) best++ }
        settle(levels[best])
    }

    /** A damped spring that takes over the speed of the fingers, so letting go is not visible as a stop. */
    private fun settle(c: Int) {
        val to = ln(cell(c)); val d = ln(pinch) - to; val v = pinchV.coerceIn(-8f, 8f) + SPRING * d
        pinchAnim = ValueAnimator.ofFloat(0f, .45f).apply {
            duration = 450; interpolator = null
            addUpdateListener { val t = it.animatedValue as Float; pinch = exp(to + (d + v * t) * exp(-SPRING * t)); redraw() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    if (pinchAnim !== a) return
                    pinch = cell(c)
                    if (cols != c) tap()
                    base = c / wide(width, height); Store.prefs.edit().putInt("cols", base).apply()
                    scroll = (padTop - (ay - cell(c) / 2 - (anchor / c) * (cell(c) + gap))).coerceIn(0f, maxScroll())
                    atEnd = scroll >= maxScroll() - 1
                    anchor = -1; pinchAnim = null
                    if (flingAfter != 0) { fling(flingAfter); flingAfter = 0 }
                    redraw()
                }
            })
            start()
        }
    }

    private fun dropPinch() { pinchAnim?.let { pinchAnim = null; it.cancel() }; anchor = -1; pinching = false; finger1 = -1; finger2 = -1; flingAfter = 0 }
    private fun fling(v: Int) = scroller.fling(0, scroll.toInt(), 0, v, 0, 0, 0, maxScroll().roundToInt(), 0, dp(70))

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.pointerCount > 1) {
            removeCallbacks(hold)
            when (e.actionMasked) {
                MotionEvent.ACTION_POINTER_DOWN -> { dragging = false; stopTap = true; if (e.pointerCount == 2) startPinch(e) }
                MotionEvent.ACTION_MOVE -> movePinch(e)
                MotionEvent.ACTION_CANCEL -> endPinch(e.eventTime)
                MotionEvent.ACTION_POINTER_UP -> {
                    val up = e.getPointerId(e.actionIndex)
                    if (up == finger1 || up == finger2) endPinch(e.eventTime)
                    // The finger that stays down has to move on purpose before it scrolls.
                    val rest = if (e.actionIndex == 0) 1 else 0
                    downX = e.getX(rest); downY = e.getY(rest); lastY = downY; pinchT = e.eventTime
                }
            }
            tracker?.clear(); return true
        }
        val t = tracker ?: VelocityTracker.obtain().also { tracker = it }
        t.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; lastY = e.y; dragging = false; held = false; sweeping = false
                stopTap = !scroller.isFinished || anchor >= 0
                scroller.abortAnimation()
                barGrab = barAlpha > .2f && e.x > width - dp(34f) && abs(e.y - barY() - dp(23f)) < dp(44f)
                if (barGrab) { tap(); parent.requestDisallowInterceptTouchEvent(true) } else if (anchor < 0) postDelayed(hold, 380)
                redraw()
            }
            MotionEvent.ACTION_MOVE -> {
                if (held) return true
                if (barGrab) { scroll = ((e.y - dp(23f) - padTop) / barRange()).coerceIn(0f, 1f) * maxScroll(); redraw(); return true }
                val dx = e.x - downX; val dy = e.y - downY
                if (!dragging && !sweeping && (abs(dx) > slop || abs(dy) > slop)) {
                    removeCallbacks(hold)
                    if (selecting && abs(dx) > abs(dy) * 1.2f) {
                        sweeping = true; sweepFrom = itemAt(downX, downY)
                        if (sweepFrom < 0) sweeping = false
                        else { sweepOn = !selected[sweepFrom]; sweepBase = selected.clone() as BitSet; parent.requestDisallowInterceptTouchEvent(true) }
                    }
                    if (!sweeping) { dragging = true; lastY = e.y }
                }
                if (sweeping) sweep(e.x, e.y)
                else if (dragging) {
                    var d = lastY - e.y; lastY = e.y
                    if (anchor >= 0) { fy -= d; redraw(); return true }
                    if (scroll < 0 || scroll > maxScroll()) d *= .42f
                    scroll += d
                    if (abs(d) > 1) onScrolled(d > 0)
                    redraw()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold); removeCallbacks(auto)
                val up = e.actionMasked == MotionEvent.ACTION_UP
                if (dragging) {
                    t.computeCurrentVelocity(1000, maxFling.toFloat())
                    val v = -t.yVelocity; val max = maxScroll().roundToInt()
                    if (anchor >= 0) { if (abs(v) > dp(60f) && e.eventTime - pinchT > 200) flingAfter = v.toInt() }
                    else if (scroll < 0 || scroll > max) scroller.springBack(0, scroll.toInt(), 0, 0, 0, max)
                    else if (abs(v) > dp(60f) && e.eventTime - pinchT > 200) fling(v.toInt())
                } else if (up && !held && !sweeping && !barGrab && !stopTap) click(e.x, e.y)
                atEnd = scroll >= maxScroll() - 1
                dragging = false; barGrab = false; sweeping = false
                tracker?.recycle(); tracker = null
                redraw()
            }
        }
        return true
    }

    private fun click(x: Float, y: Float) {
        val i = itemAt(x, y)
        if (i < 0) return
        playSoundEffect(SoundEffectConstants.CLICK)
        when {
            mode == Mode.YEARS -> setMode(Mode.MONTHS, spans[i].start)
            mode == Mode.MONTHS -> setMode(Mode.ALL, spans[i].start)
            selecting -> { selected.flip(i); tap(); onSelect(selected.cardinality()); redraw() }
            else -> onOpen(i)
        }
    }

    private var sx = 0f; private var sy = 0f
    private val auto = object : Runnable {
        override fun run() {
            val edge = dp(90f); val top = padTop.toFloat()
            val d = if (sy < top + edge) (sy - top - edge) / 6 else if (sy > height - edge) (sy - height + edge) / 6 else return
            scroll = (scroll + d).coerceIn(0f, maxScroll()); sweep(sx, sy, false); postOnAnimation(this)
        }
    }

    private fun sweep(x: Float, y: Float, kick: Boolean = true) {
        sx = x; sy = y
        val to = itemAt(x, y).let { if (it < 0) set.size - 1 else it }
        selected.clear(); selected.or(sweepBase)
        selected.set(minOf(sweepFrom, to), maxOf(sweepFrom, to) + 1, sweepOn)
        onSelect(selected.cardinality())
        redraw()
        if (kick) { removeCallbacks(auto); postOnAnimation(auto) }
    }

    override fun onDetachedFromWindow() { dropPinch(); queue.clear(); super.onDetachedFromWindow() }

    private companion object {
        /** Stiffness of the spring that ends a pinch. */
        const val SPRING = 19f
        /** How many stored previews may be turned into pictures per frame; a dense level fills in over a few frames. */
        const val PREVIEWS = 90
    }
}
