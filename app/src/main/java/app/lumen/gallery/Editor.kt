package app.lumen.gallery

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.net.Uri
import android.provider.MediaStore
import android.view.*
import android.widget.*
import kotlin.math.abs
import kotlin.math.roundToInt

/** Ruler dial. Values run from [min] to 1; [scale] is only for how many ticks there are. */
class Dial(c: Context) : View(c) {
    var min = -1f; var value = 0f; private set
    var onChange: (Float, Boolean) -> Unit = { _, _ -> }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG); private var lx = 0f; private var raw = 0f
    private val span = dp(230f)                          // pixels from 0 to 1
    init { ownEdges() }
    fun set(v: Float, lo: Float) { value = v; raw = v; min = lo; invalidate() }

    override fun onDraw(c: Canvas) {
        val mid = width / 2f; val step = span / 25
        for (i in (min * 25).roundToInt()..25) {
            val x = mid + i * step - value * span
            if (x < 0 || x > width) continue
            val big = i % 5 == 0
            p.color = Color.WHITE; p.alpha = ((if (big) 235 else 110) * (1f - (abs(x - mid) / mid).let { it * it })).toInt().coerceIn(0, 255)
            p.strokeWidth = dp(1.3f); c.drawLine(x, height / 2f - dp(6f), x, height / 2f + dp(6f), p)
            if (i == 0) c.drawCircle(x, height / 2f - dp(13f), dp(2.2f), p)
        }
        p.color = Ui.YELLOW; p.strokeWidth = dp(2.2f); c.drawLine(mid, height / 2f - dp(12f), mid, height / 2f + dp(12f), p)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lx = e.x; raw = value; parent.requestDisallowInterceptTouchEvent(true) }
            MotionEvent.ACTION_MOVE -> {
                raw = (raw - (e.x - lx) / span).coerceIn(min, 1f); lx = e.x
                val v = if (abs(raw) < .018f) 0f else (raw * 100).roundToInt() / 100f
                if (v != value) { if (v == 0f || v == min || v == 1f || (v * 25).toInt() != (value * 25).toInt()) tap(); value = v; onChange(v, false); invalidate() }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onChange(value, true)
        }
        return true
    }
}

/** Row of round tools that snaps to the middle. Each ring shows how far its value is from zero. */
class Tools(c: Context, private val icons: List<Int>, private val names: List<String>, private val value: (Int) -> Float) : View(c) {
    private val d = icons.map { c.getDrawable(it)!!.mutate() }
    var at = 0; private set
    var onPick: (Int) -> Unit = {}
    var onAgain: (Int) -> Unit = {}
    private var x = 0f; private var lx = 0f; private var dx = 0f; private val cell = dp(64f); private val r = dp(24f)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG); private val o = RectF(); private var tr: VelocityTracker? = null; private var an: ValueAnimator? = null

    init { contentDescription = "Tools"; ownEdges() }

    fun go(i: Int) { an?.cancel(); an = ValueAnimator.ofFloat(x, i.toFloat()).apply { duration = 260; interpolator = Ui.ease; addUpdateListener { x = it.animatedValue as Float; invalidate() }; start() }; if (i != at) { at = i; onPick(i) }; contentDescription = names[i] }

    override fun onDraw(c: Canvas) {
        for (i in d.indices) {
            val cx = width / 2f + (i - x) * cell; if (cx < -cell || cx > width + cell) continue
            val cy = r + dp(4f); val v = value(i); val on = i == at
            p.style = Paint.Style.FILL; p.color = 0x2EFFFFFF; c.drawCircle(cx, cy, r, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = dp(2f)
            if (v != 0f) { p.color = if (v > 0) Ui.YELLOW else Color.WHITE; o.set(cx - r, cy - r, cx + r, cy + r); c.drawArc(o, -90f, v * 360f, false, p) }
            if (on && v != 0f) {
                p.style = Paint.Style.FILL; p.color = if (v > 0) Ui.YELLOW else Color.WHITE; p.textSize = dp(15f); p.textAlign = Paint.Align.CENTER; p.typeface = Ui.medium
                c.drawText((v * 100).roundToInt().toString(), cx, cy + dp(5.3f), p)
            } else { val h = dp(12); d[i].setTint(if (v != 0f || on) Color.WHITE else 0xB3FFFFFF.toInt()); d[i].setBounds((cx - h).toInt(), (cy - h).toInt(), (cx + h).toInt(), (cy + h).toInt()); d[i].draw(c) }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val t = tr ?: VelocityTracker.obtain().also { tr = it }; t.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { an?.cancel(); lx = e.x; dx = e.x }
            MotionEvent.ACTION_MOVE -> { x = (x - (e.x - lx) / cell).coerceIn(-.4f, d.size - .6f); lx = e.x; val n = x.roundToInt().coerceIn(0, d.size - 1); if (n != at && abs(e.x - dx) > dp(8f)) { at = n; tap(); onPick(n) }; invalidate() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                t.computeCurrentVelocity(1000)
                if (abs(e.x - dx) < dp(8f)) { val i = (x + (e.x - width / 2f) / cell).roundToInt(); if (i in d.indices) { if (i == at) onAgain(i) else { tap(); go(i) } } else go(at) }
                else go((x - t.xVelocity * .15f / cell).roundToInt().coerceIn(0, d.size - 1))
                tr?.recycle(); tr = null
            }
        }
        return true
    }
}

/** Live picture in the editor: colour preview, crop frame and drawing surface. */
class Stage(c: Context, private val host: GlassHost) : View(c) {
    enum class Mode { VIEW, CROP, DRAW }
    var mode = Mode.VIEW; set(v) { if (field != v) { field = v; zoom = 1f; zx = 0f; zy = 0f; fit(true) } }
    var state = EditState()
    var compare = false; set(v) { field = v; redraw() }
    var padT = 0; var padB = 0
    var onEdit: (Boolean) -> Unit = {}
    var onCompare: (Boolean) -> Unit = {}
    var color = 0xFFFF3B30.toInt(); var nib = .006f; var marker = false
    lateinit var geo: Geometry; private set
    private var img: Bitmap? = null; private var soft: Bitmap? = null
    private val sh = EditShader(); private val zero = EditState()
    private val view = Matrix(); private val m = Matrix(); private val crop = RectF(); private val frame = RectF(); private var vs = 1f; private var vx = 0f; private var vy = 0f
    private var zoom = 1f; private var zx = 0f; private var zy = 0f
    private val p = Paint(Paint.ANTI_ALIAS_FLAG); private var an: ValueAnimator? = null; private var grid = 0f; private var live: Stroke? = null

    fun load(b: Bitmap, s: Bitmap, w: Int, h: Int, st: EditState) {
        img = b; soft = s; geo = Geometry(w.toFloat(), h.toFloat()); state = st
        sh.input(Render.scaled(b, geo.w, geo.h), Render.scaled(s, geo.w, geo.h)); fit(false)
    }
    val loaded get() = img != null
    private fun redraw() { invalidate(); host.touch() }

    private fun area(): RectF { val s = if (mode == Mode.CROP) dp(34f) else 0f; return RectF(s, padT + s, width - s, height - padB - s) }

    /** Moves the view so that the crop fills the space between the toolbars. */
    fun fit(animate: Boolean) {
        if (img == null || width == 0) return
        crop.set(geo.crop(state))
        val a = area(); val s = minOf(a.width() / crop.width(), a.height() / crop.height()); val x = a.centerX() - crop.centerX() * s; val y = a.centerY() - crop.centerY() * s
        an?.cancel()
        if (!animate) { vs = s; vx = x; vy = y; redraw(); return }
        val s0 = vs; val x0 = vx; val y0 = vy
        an = ValueAnimator.ofFloat(0f, 1f).apply { duration = 320; interpolator = Ui.ease; addUpdateListener { val t = it.animatedValue as Float; vs = lerp(s0, s, t); vx = lerp(x0, x, t); vy = lerp(y0, y, t); redraw() }; start() }
    }

    fun changed() { if (img != null) { if (mode == Mode.CROP) fit(false) else redraw() } }
    fun gridOn(on: Boolean) { val a = grid; ValueAnimator.ofFloat(a, if (on) 1f else 0f).apply { duration = 180; addUpdateListener { grid = it.animatedValue as Float; redraw() }; start() } }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = fit(false)

    override fun onDraw(c: Canvas) {
        val b = img ?: return
        val z = vs * zoom; val ox = (vx - width / 2f) * zoom + width / 2f + zx; val oy = (vy - height / 2f) * zoom + height / 2f + zy
        view.setScale(z, z); view.postTranslate(ox, oy)
        crop.set(geo.crop(state)); view.mapRect(frame, crop)
        m.set(geo.toStage(state)); m.postConcat(view)
        val s = if (compare) zero else state
        sh.params(s, maxOf(geo.w / b.width, 1f), geo.w / soft!!.width * .5f)
        c.save()
        if (mode != Mode.CROP) c.clipRect(frame)
        c.concat(m); c.drawRect(0f, 0f, geo.w, geo.h, sh.paint)
        if (!compare) { Render.strokes(c, state.strokes); live?.let { Render.strokes(c, listOf(it)) } }
        c.restore()
        if (mode != Mode.CROP) { if (!compare) Render.vignette(c, frame, state.v[Adj.VIGNETTE]); return }
        p.style = Paint.Style.FILL; p.color = Color.BLACK; p.alpha = (185 - 70 * grid).toInt()
        c.drawRect(0f, 0f, width.toFloat(), frame.top, p); c.drawRect(0f, frame.bottom, width.toFloat(), height.toFloat(), p)
        c.drawRect(0f, frame.top, frame.left, frame.bottom, p); c.drawRect(frame.right, frame.top, width.toFloat(), frame.bottom, p)
        p.style = Paint.Style.STROKE; p.color = Color.WHITE; p.strokeWidth = dp(1f); c.drawRect(frame, p)
        if (grid > 0) { p.alpha = (grid * 150).toInt(); for (i in 1..2) { val x = lerp(frame.left, frame.right, i / 3f); val y = lerp(frame.top, frame.bottom, i / 3f); c.drawLine(x, frame.top, x, frame.bottom, p); c.drawLine(frame.left, y, frame.right, y, p) } }
        p.color = Color.WHITE; p.strokeWidth = dp(3f); val l = dp(20f); val k = dp(1.5f)
        for (x in listOf(frame.left - k to 1, frame.right + k to -1)) for (y in listOf(frame.top - k to 1, frame.bottom + k to -1)) { c.drawLine(x.first - x.second * k, y.first, x.first + x.second * l, y.first, p); c.drawLine(x.first, y.first, x.first, y.first + y.second * l, p) }
        val mx = frame.centerX(); val my = frame.centerY()
        c.drawLine(mx - l / 2, frame.top - k, mx + l / 2, frame.top - k, p); c.drawLine(mx - l / 2, frame.bottom + k, mx + l / 2, frame.bottom + k, p)
        c.drawLine(frame.left - k, my - l / 2, frame.left - k, my + l / 2, p); c.drawLine(frame.right + k, my - l / 2, frame.right + k, my + l / 2, p)
    }

    // ---- touch ----

    private var hx = 0; private var hy = 0; private var lx = 0f; private var ly = 0f; private var moved = false; private var multi = false
    private val hold = Runnable { if (!moved && mode == Mode.VIEW) { compare = true; onCompare(true) } }
    private val scaler = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            if (mode == Mode.CROP) { val r = RectF(geo.crop(state)); val k = 1 / d.scaleFactor; val w = r.width() * k / 2; val h = r.height() * k / 2; if (w * 2 < geo.w * .06f) return true; r.set(r.centerX() - w, r.centerY() - h, r.centerX() + w, r.centerY() + h); if (geo.fits(state, r)) { state.crop = r; fit(false) } }
            else { val k = (zoom * d.scaleFactor).coerceIn(1f, 6f) / zoom; val cx = d.focusX - width / 2f; val cy = d.focusY - height / 2f; zx = cx - (cx - zx) * k; zy = cy - (cy - zy) * k; zoom *= k; redraw() }
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (img == null) return true
        scaler.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lx = e.x; ly = e.y; moved = false; multi = false; hx = 0; hy = 0
                if (mode == Mode.CROP) {
                    an?.end(); val t = dp(26f)
                    val inX = e.x > frame.left - t && e.x < frame.right + t; val inY = e.y > frame.top - t && e.y < frame.bottom + t
                    if (inX && inY) { hx = if (abs(e.x - frame.left) < t) -1 else if (abs(e.x - frame.right) < t) 1 else 0; hy = if (abs(e.y - frame.top) < t) -1 else if (abs(e.y - frame.bottom) < t) 1 else 0 }
                    gridOn(true)
                } else if (mode == Mode.VIEW) postDelayed(hold, 160)
                else { live = Stroke(color, nib * maxOf(geo.w, geo.h) * (if (marker) 3.2f else 1f) / zoom, marker, ArrayList()); add(e.x, e.y) }
            }
            MotionEvent.ACTION_POINTER_DOWN -> { multi = true; live = null; removeCallbacks(hold); hx = 0; hy = 0; lx = scaler.focusX; ly = scaler.focusY; if (compare) { compare = false; onCompare(false) } }
            MotionEvent.ACTION_MOVE -> {
                val x = if (e.pointerCount > 1) scaler.focusX else e.x; val y = if (e.pointerCount > 1) scaler.focusY else e.y
                if (multi && e.pointerCount == 1) { lx = x; ly = y; return true }
                val dx = x - lx; val dy = y - ly
                if (!moved && abs(dx) + abs(dy) < dp(5f) && mode != Mode.DRAW) return true
                moved = true; lx = x; ly = y
                when (mode) {
                    Mode.CROP -> if (hx != 0 || hy != 0) resize(dx / vs, dy / vs) else pan(-dx / vs, -dy / vs)
                    Mode.VIEW -> if (!compare && zoom > 1f) { removeCallbacks(hold); zx += dx; zy += dy; redraw() }
                    Mode.DRAW -> if (e.pointerCount > 1) { zx += dx; zy += dy; redraw() } else live?.let { for (h in 0 until e.historySize) add(e.getHistoricalX(h), e.getHistoricalY(h)); add(e.x, e.y) }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold)
                when (mode) {
                    Mode.CROP -> { gridOn(false); if (moved) { state.crop = RectF(geo.crop(state)); fit(true); onEdit(true) } }
                    Mode.VIEW -> { if (compare) { compare = false; onCompare(false) }; clamp() }
                    Mode.DRAW -> { live?.let { s -> s.build(); state.strokes = state.strokes + s; live = null; onEdit(true) }; clamp(); redraw() }
                }
            }
        }
        return true
    }

    private fun clamp() {
        if (zoom <= 1.02f) { zoom = 1f; zx = 0f; zy = 0f }
        else { val mx = width * (zoom - 1) / 2; val my = height * (zoom - 1) / 2; zx = zx.coerceIn(-mx, mx); zy = zy.coerceIn(-my, my) }
        redraw()
    }

    private fun add(x: Float, y: Float) { val s = live ?: return; val i = Matrix(); m.invert(i); val q = floatArrayOf(x, y); i.mapPoints(q); s.pts.add(q[0]); s.pts.add(q[1]); s.build(); redraw() }

    private fun pan(dx: Float, dy: Float) {
        val r = RectF(geo.crop(state)); r.offset(dx, dy)
        if (!geo.fits(state, r)) { r.offset(0f, -dy); if (!geo.fits(state, r)) { r.offset(-dx, dy); if (!geo.fits(state, r)) return } }
        state.crop = r; fit(false)
    }

    private fun resize(dx: Float, dy: Float) {
        val r = RectF(geo.crop(state)); val lim = maxOf(geo.w, geo.h) * .05f
        if (hx < 0) r.left += dx else if (hx > 0) r.right += dx
        if (hy < 0) r.top += dy else if (hy > 0) r.bottom += dy
        if (state.aspect > 0) {
            // Locked ratio: the dragged side leads and the other follows.
            if (hx != 0) { val h = r.width() / state.aspect; if (hy < 0) r.top = r.bottom - h else if (hy > 0) r.bottom = r.top + h else { val c = r.centerY(); r.top = c - h / 2; r.bottom = c + h / 2 } }
            else { val w = r.height() * state.aspect; val c = r.centerX(); r.left = c - w / 2; r.right = c + w / 2 }
        }
        if (r.width() < lim || r.height() < lim || !geo.fits(state, r)) return
        state.crop = r; redraw()
    }

    fun ratio(a: Float) {
        state.aspect = a
        if (a <= 0f) return
        state.crop = null; val f = geo.crop(state); var w = f.width(); var h = w / a; if (h > f.height()) { h = f.height(); w = h * a }
        state.crop = RectF(f.centerX() - w / 2, f.centerY() - h / 2, f.centerX() + w / 2, f.centerY() + h / 2); fit(true)
    }

    fun turn() {
        val r = RectF(geo.crop(state)); val had = state.crop != null
        state.rot = (state.rot + 3) % 4; val k = state.kx; state.kx = state.ky; state.ky = -k
        if (had) state.crop = RectF(r.top, -r.right, r.bottom, -r.left)
        if (state.aspect > 0) state.aspect = 1 / state.aspect
        fit(false); val s = this; s.rotation = 90f; s.animate().rotation(0f).setDuration(280).setInterpolator(Ui.ease).setUpdateListener { host.touch() }.start()
    }

    fun mirror() {
        val r = RectF(geo.crop(state)); val had = state.crop != null
        state.flip = !state.flip; state.rot = (4 - state.rot) % 4; state.angle = -state.angle; state.kx = -state.kx
        if (had) state.crop = RectF(-r.right, r.top, -r.left, r.bottom)
        fit(false)
    }
}

/** Small live preview of one filter. */
class LookView(c: Context, b: Bitmap, soft: Bitmap, look: Int) : View(c) {
    private val sh = EditShader(); private val s = EditState().apply { filter = look }; private val r = RectF(); private val clip = Path()
    var on = false; set(v) { field = v; invalidate() }
    private val w = b.width.toFloat(); private val h = b.height.toFloat(); private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2.5f); color = Ui.YELLOW }
    init { sh.input(Render.scaled(b, w, h), Render.scaled(soft, w, h)) }
    override fun onDraw(c: Canvas) {
        sh.params(s, 1f, w / 90 * .5f); val k = maxOf(width / w, height / h)
        r.set(dp(1.5f), dp(1.5f), width - dp(1.5f), height - dp(1.5f)); clip.rewind(); clip.addRoundRect(r, dp(12f), dp(12f), Path.Direction.CW)
        c.save(); c.clipPath(clip); c.translate((width - w * k) / 2, (height - h * k) / 2); c.scale(k, k); c.drawRect(0f, 0f, w, h, sh.paint); c.restore()
        if (on) c.drawRoundRect(r, dp(12f), dp(12f), p)
    }
}

class Editor(a: MainActivity, private val uri: Uri, private val id: Long, private val saved: () -> Unit) : Screen(a) {
    override val slides = false
    override val lightBars = false
    private val wasDark = Ui.dark.also { Ui.dark = true }    // the editor is always dark
    private val stage = Stage(a, this)
    private var src = uri
    private var first = EditState()
    private val past = ArrayList<EditState>(); private val next = ArrayList<EditState>()
    private var tab = 0; private var busy = false
    private val name = a.text("", 13f, face = Ui.medium).apply { gravity = Gravity.CENTER }
    private val dial = Dial(a)
    private val panel = FrameLayout(a)
    private val cancel = GlassButton(a, R.drawable.i_close, "Cancel") { leave() }
    private val undo = a.icon(R.drawable.i_undo, desc = "Undo"); private val redo = a.icon(R.drawable.i_redo, desc = "Redo")
    private val pen = a.icon(R.drawable.i_pen, desc = "Markup"); private val more = a.icon(R.drawable.i_more, desc = "More")
    private val mid = GlassView(a, dp(23f)).apply { addView(LinearLayout(a).apply { setPadding(dp(4), 0, dp(4), 0); for (v in listOf(undo, redo, pen, more)) addView(v, llp(dp(48), dp(46))) }) }
    private val done = GlassButton(a, R.drawable.i_check, "Done") { save(false) }.apply { tint = Ui.YELLOW; set(R.drawable.i_check, Color.BLACK) }
    private val tabs = Segmented(a, listOf("Adjust", "Filters", "Crop"), listOf(R.drawable.i_sliders, R.drawable.i_filters, R.drawable.i_crop)) { show(it) }
    private val adjust = Tools(a, listOf(R.drawable.i_auto) + Adj.icons, listOf("Auto") + Adj.names) { if (it == 0) 0f else stage.state.v[it - 1] }
    private val cropTools = Tools(a, listOf(R.drawable.i_straighten, R.drawable.i_vertical, R.drawable.i_horizontal), listOf("Straighten", "Vertical", "Horizontal")) { val s = stage.state; when (it) { 0 -> s.angle / 45f; 1 -> s.ky; else -> s.kx } }
    private val looks = LinearLayout(a).apply { setPadding(dp(16), 0, dp(16), 0) }
    private val looksRow = HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(looks) }
    private val cropBar = LinearLayout(a).apply { gravity = Gravity.CENTER }
    private val drawBar = LinearLayout(a).apply { gravity = Gravity.CENTER }
    private var small: Bitmap? = null
    private val veil = a.text("Saving…", 17f, Color.WHITE, Ui.medium).apply { gravity = Gravity.CENTER; setBackgroundColor(0x99000000.toInt()); isClickable = true; visibility = View.GONE }

    init {
        setBackgroundColor(Color.BLACK); backdrop = Color.BLACK
        addView(stage, lp(MATCH, MATCH)); addView(panel); addView(cancel); addView(mid); addView(done); addView(tabs); addView(veil, lp(MATCH, MATCH))
        panel.addView(name, lp(MATCH, dp(20), t = dp(32)))
        panel.addView(adjust, lp(MATCH, dp(58), t = dp(56))); panel.addView(cropTools, lp(MATCH, dp(58), t = dp(56))); panel.addView(looksRow, lp(MATCH, dp(66), t = dp(56)))
        panel.addView(dial, lp(MATCH, dp(44), t = dp(122))); panel.addView(cropBar, lp(MATCH, dp(46))); panel.addView(drawBar, lp(MATCH, dp(100), t = dp(56)))
        fun bar(res: Int, d: String, f: (View) -> Unit) = cropBar.addView(a.icon(res, desc = d).apply { onTap { if (stage.loaded) f(this) } }, llp(dp(60), dp(46)))
        bar(R.drawable.i_rotate, "Rotate") { stage.turn(); sync(); commit() }; bar(R.drawable.i_flip, "Flip") { stage.mirror(); sync(); commit() }; bar(R.drawable.i_aspect, "Aspect ratio") { ratios(it) }
        bar(R.drawable.i_restore, "Reset crop") { stage.state.apply { rot = 0; flip = false; angle = 0f; kx = 0f; ky = 0f; crop = null; aspect = 0f }; stage.fit(true); sync(); commit() }
        buildDraw()
        undo.onTap { step(past, next) }; redo.onTap { step(next, past) }; pen.onTap { draw(stage.mode != Stage.Mode.DRAW) }; more.onTap { menu() }
        adjust.onPick = { sync() }; adjust.onAgain = { if (it == 0) auto() else { stage.state.v[it - 1] = 0f; stage.changed(); sync(); commit() } }
        cropTools.onPick = { sync() }; cropTools.onAgain = { turnBy(0f); sync(); commit() }
        dial.onChange = { v, end -> if (stage.loaded) { change(v); if (end) { commit(); if (tab == 2) { stage.gridOn(false) } } else if (tab == 2) stage.gridOn(true) } }
        stage.onEdit = { commit(); sync() }
        stage.onCompare = { on -> name.text = if (on) "Original" else ""; if (!on) sync() }
        show(0)
        load()
        Ui.dark = wasDark
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); alpha = 0f; animate().alpha(1f).setDuration(220).start() }

    private fun load() = a.io.execute {
        val r = runCatching {
            src = Edits.source(a, id, uri); val st = Edits.load(a, id, uri) ?: EditState()
            var w = 0; var h = 0
            val b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(a.contentResolver, src)) { d, i, _ ->
                w = i.size.width; h = i.size.height; val k = minOf(1f, 2048f / maxOf(w, h)); d.setTargetSize(maxOf(1, (w * k).toInt()), maxOf(1, (h * k).toInt())); d.allocator = ImageDecoder.ALLOCATOR_HARDWARE
            }
            val sm = Render.shrink(b, maxOf(1, b.width * 200 / maxOf(b.width, b.height)), maxOf(1, b.height * 200 / maxOf(b.width, b.height))); val soft = Render.soft(sm)
            a.main.post { small = sm; first = st.copy(); stage.load(b, soft, w, h, st); buildLooks(sm, soft); sync(); buttons() }
        }
        if (r.isFailure) a.main.post { Popup.alert(this, "Cannot open this photo", "The file is damaged or in a format Android cannot read.", cancel = false) { close() } }
    }

    override fun insets() {
        val b = safeBottom + dp(12)
        cancel.layoutParams = lp(dp(46), dp(46), l = dp(16), t = safeTop + dp(8)); done.layoutParams = lp(dp(46), dp(46), Gravity.END, r = dp(16), t = safeTop + dp(8))
        mid.layoutParams = lp(WRAP, dp(46), Gravity.CENTER_HORIZONTAL, t = safeTop + dp(8))
        tabs.layoutParams = lp(dp(276), dp(58), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, b = b)
        panel.layoutParams = lp(MATCH, dp(168), Gravity.BOTTOM, b = b + dp(66))
        stage.padT = safeTop + dp(66); stage.padB = b + dp(66) + dp(174); stage.fit(false)
    }

    private fun show(i: Int) {
        tab = i; stage.mode = if (i == 2) Stage.Mode.CROP else Stage.Mode.VIEW
        adjust.visibility = if (i == 0) View.VISIBLE else View.GONE; looksRow.visibility = if (i == 1) View.VISIBLE else View.GONE; cropTools.visibility = if (i == 2) View.VISIBLE else View.GONE
        cropBar.visibility = if (i == 2) View.VISIBLE else View.GONE; drawBar.visibility = View.GONE; dial.visibility = View.VISIBLE; tabs.visibility = View.VISIBLE; pen.setColorFilter(Color.WHITE)
        val off = if (i == 2) dp(26) else 0
        cropTools.translationY = off / 2f; dial.translationY = off / 4f
        name.translationY = if (i == 2) dp(11f) else 0f
        sync()
    }

    /** Brings the dial and labels in line with the current state. */
    private fun sync() {
        val s = stage.state
        dial.visibility = if (stage.mode == Stage.Mode.DRAW || (tab == 0 && adjust.at == 0) || (tab == 1 && s.filter == 0)) View.INVISIBLE else View.VISIBLE
        when (tab) {
            0 -> { val i = adjust.at; if (i == 0) name.text = "Tap for Auto" else { name.text = Adj.names[i - 1]; dial.set(s.v[i - 1], if (Adj.oneSided(i - 1)) 0f else -1f) } }
            1 -> { name.text = LOOKS[s.filter].name + if (s.filter > 0) "  ${(s.filterAmt * 100).roundToInt()}" else ""; dial.set(s.filterAmt, 0f); for (i in 0 until looks.childCount) (looks.getChildAt(i) as LookView).on = i == s.filter }
            else -> { name.text = listOf("Straighten  ${s.angle.roundToInt()}°", "Vertical", "Horizontal")[cropTools.at]; dial.set(when (cropTools.at) { 0 -> s.angle / 45f; 1 -> s.ky; else -> s.kx }, -1f) }
        }
        if (stage.mode == Stage.Mode.DRAW) name.text = "Draw with one finger, zoom with two"
        adjust.invalidate(); cropTools.invalidate()
    }

    private fun change(v: Float) {
        val s = stage.state
        when (tab) { 0 -> if (adjust.at > 0) s.v[adjust.at - 1] = v; 1 -> { s.filterAmt = v; name.text = "${LOOKS[s.filter].name}  ${(v * 100).roundToInt()}" }; else -> { turnBy(v); if (cropTools.at == 0) name.text = "Straighten  ${s.angle.roundToInt()}°" } }
        adjust.invalidate(); cropTools.invalidate(); stage.changed()
    }
    private fun turnBy(v: Float) { val s = stage.state; when (cropTools.at) { 0 -> s.angle = v * 45f; 1 -> s.ky = v; else -> s.kx = v }; stage.changed() }

    private fun auto() {
        val b = small ?: return; val s = stage.state; val v = Render.auto(b)
        val undoing = v.indices.all { abs(s.v[it] - v[it]) < .001f }
        if (undoing) s.v.fill(0f) else for (i in 0..14) if (v[i] != 0f || i <= 8) s.v[i] = v[i]
        tap(); stage.changed(); commit(); sync(); name.text = if (undoing) "Auto Off" else "Auto On"
    }

    private fun buildLooks(b: Bitmap, soft: Bitmap) {
        looks.removeAllViews()
        LOOKS.forEachIndexed { i, l -> looks.addView(LookView(a, b, soft, i).apply { contentDescription = l.name; onTap { if (stage.state.filter != i) { stage.state.filter = i; stage.state.filterAmt = 1f; tap(); stage.changed(); sync(); commit() } } }, llp(dp(58), dp(62), r = dp(8))) }
    }

    private fun ratios(v: View) {
        val s = stage.state; val o = stage.geo.full(s).let { it.width() / it.height() }; val tall = o < 1f
        fun r(n: String, x: Float) = MenuItem(n, checked = abs(s.aspect - x) < .001f) { stage.ratio(x); stage.fit(true); commit() }
        fun p(a: Int, b: Int) = if (tall) r("$b : $a", b / a.toFloat()) else r("$a : $b", a / b.toFloat())
        Popup.menu(this, v, listOf(r("Freeform", 0f), r("Original", o), r("Square", 1f), p(16, 9), p(3, 2), p(4, 3), p(5, 4), p(7, 5)) + MenuItem("Swap Orientation", R.drawable.i_rotate) { if (s.aspect > 0) { stage.ratio(1 / s.aspect); commit() } })
    }

    // ---- markup ----

    private fun buildDraw() {
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val dots = LinearLayout(a).apply { gravity = Gravity.CENTER }; val nibs = LinearLayout(a).apply { gravity = Gravity.CENTER }
        fun mark() { for (i in 0 until dots.childCount) dots.getChildAt(i).let { val on = it.tag == stage.color; it.scaleX = if (on) 1.25f else .9f; it.scaleY = it.scaleX }; for (i in 0 until nibs.childCount) nibs.getChildAt(i).alpha = if (nibs.getChildAt(i).tag == (stage.nib to stage.marker)) 1f else .45f }
        for (c in intArrayOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFFF3B30.toInt(), 0xFFFF9500.toInt(), 0xFFFFD60A.toInt(), 0xFF34C759.toInt(), 0xFF0A84FF.toInt(), 0xFFAF52DE.toInt()))
            dots.addView(View(a).apply { tag = c; background = rounded(c, dp(14f)).apply { setStroke(dp(2), 0x80FFFFFF.toInt()) }; setOnClickListener { stage.color = c; mark() } }, llp(dp(28), dp(28), l = dp(6), r = dp(6)))
        for ((n, m, t) in listOf(Triple(.003f, false, "Fine"), Triple(.006f, false, "Pen"), Triple(.013f, false, "Bold"), Triple(.009f, true, "Marker")))
            nibs.addView(a.text(t, 15f, face = Ui.medium).apply { tag = n to m; setPadding(dp(16), dp(12), dp(16), dp(8)); setOnClickListener { stage.nib = n; stage.marker = m; mark() } })
        col.addView(dots, llp(MATCH, dp(42))); col.addView(nibs, llp(MATCH, dp(46))); drawBar.addView(col, llp(MATCH, MATCH)); mark()
    }

    private fun draw(on: Boolean) {
        if (!stage.loaded) return
        if (!on) { show(tab); tabs.select(tab, false); return }
        stage.mode = Stage.Mode.DRAW; pen.setColorFilter(Ui.YELLOW)
        for (v in listOf(adjust, looksRow, cropTools, cropBar)) v.visibility = View.GONE
        dial.visibility = View.INVISIBLE; drawBar.visibility = View.VISIBLE; sync()
    }

    // ---- history ----

    private var last = EditState()
    private fun commit() { if (stage.state.same(last)) return; past.add(last); if (past.size > 60) past.removeAt(0); last = stage.state.copy(); next.clear(); buttons() }
    private fun step(from: ArrayList<EditState>, to: ArrayList<EditState>) {
        if (from.isEmpty()) return
        to.add(last); last = from.removeAt(from.size - 1); stage.state = last.copy(); stage.fit(true); sync(); buttons(); tap()
    }
    private fun buttons() { if (past.isEmpty() && next.isEmpty()) last = stage.state.copy(); undo.alpha = if (past.isEmpty()) .35f else 1f; redo.alpha = if (next.isEmpty()) .35f else 1f }

    private fun menu() = Popup.menu(this, more, listOfNotNull(
        MenuItem("Save as Copy", R.drawable.i_duplicates) { save(true) },
        MenuItem("Copy Edits", R.drawable.i_copy) { clip = stage.state.copy(); Popup.toast(this, "Edits copied") },
        clip?.let { c -> MenuItem("Paste Edits", R.drawable.i_album_add) { val s = stage.state; c.v.copyInto(s.v); s.filter = c.filter; s.filterAmt = c.filterAmt; stage.changed(); sync(); commit() } },
        MenuItem("Revert to Original", R.drawable.i_restore, red = true) { stage.state = EditState(); stage.fit(true); sync(); commit() }))

    override fun back(): Boolean { if (!busy) { if (stage.mode == Stage.Mode.DRAW) draw(false) else leave() }; return true }

    private fun leave() {
        if (busy) return
        if (!stage.loaded || stage.state.same(first)) return out()
        Popup.alert(this, "Discard Changes?", "Your edits have not been saved.", "Discard", red = true) { out() }
    }
    private fun out() { animate().alpha(0f).setDuration(180).withEndAction { close() }.start() }

    private fun save(asCopy: Boolean) {
        if (busy || !stage.loaded) return
        if (!asCopy && stage.state.same(first)) return out()
        val s = stage.state.copy(); val mime = a.contentResolver.getType(uri) ?: "image/jpeg"
        val same = mime == "image/jpeg" || mime == "image/png" || mime == "image/webp"
        val copy = asCopy || !same || id < 0
        val go = {
            busy = true; veil.visibility = View.VISIBLE; veil.text = "Saving…"
            a.io.execute {
                val r = runCatching {
                    if (!copy && s.untouched() && Edits.has(a, id, uri)) Edits.revert(a, uri, id)
                    else {
                        val taken = runCatching { a.contentResolver.query(uri, arrayOf("datetaken", "date_modified"), null, null)?.use { if (it.moveToFirst()) it.getLong(0).takeIf { t -> t > 0 } ?: (it.getLong(1) * 1000) else 0 } }.getOrNull() ?: 0
                        val type = if (same) mime else "image/jpeg"
                        val f = Render.file(a, src, s, type, taken) { p -> a.main.post { veil.text = "Saving… ${(p * 100).toInt()}%" } }
                        try { if (copy) Edits.saveNew(a, uri, f, type) else Edits.replace(a, uri, id, f, s) } finally { f.delete() }
                    }
                }
                System.gc()   // the large pixel buffers live outside the Java heap; hand them back now
                a.main.post {
                    busy = false; veil.visibility = View.GONE
                    if (r.isSuccess) { saved(); out(); if (copy && !asCopy) Popup.toast(a.stack[maxOf(0, a.stack.size - 2)], "Saved as a new JPEG") }
                    else { android.util.Log.e("Lumen", "save", r.exceptionOrNull()); Popup.alert(this, "Could not save", "The photo was not changed. ${r.exceptionOrNull()?.message ?: ""}", cancel = false) }
                }
            }
        }
        if (copy) go() else a.launch(MediaStore.createWriteRequest(a.contentResolver, listOf(uri))) { ok -> if (ok) go() }
    }

    override fun gone() { if (a.stack.indexOf(this) < 0) { small = null } }

    companion object { private var clip: EditState? = null }
}
