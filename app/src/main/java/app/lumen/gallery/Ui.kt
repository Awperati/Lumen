package app.lumen.gallery

import android.content.Context
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.*
import android.view.animation.PathInterpolator
import android.widget.*

/** Colours and small helpers shared by every screen. */
object Ui {
    var density = 3f
    var dark = false
    /** Turning this off replaces live blur with flat translucent colour, which saves GPU work. */
    var glass = true

    fun init(c: Context) {
        density = c.resources.displayMetrics.density
        dark = c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        glass = Store.prefs.getBoolean("glass", true)
    }

    val bg get() = if (dark) Color.BLACK else Color.WHITE
    val card get() = if (dark) 0xFF1C1C1E.toInt() else 0xFFF2F2F7.toInt()
    val fill get() = if (dark) 0xFF2C2C2E.toInt() else 0xFFE5E5EA.toInt()
    val label get() = if (dark) Color.WHITE else Color.BLACK
    val label2 get() = if (dark) 0x99EBEBF5.toInt() else 0x993C3C43.toInt()
    val sep get() = if (dark) 0x4D545458 else 0x333C3C43
    val accent get() = if (dark) 0xFF0A84FF.toInt() else 0xFF007AFF.toInt()
    const val RED = 0xFFFF453A.toInt()
    const val YELLOW = 0xFFFFD60A.toInt()

    val ease = PathInterpolator(0.22f, 0.9f, 0.26f, 1f)
    val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val bold: Typeface = Typeface.create(Typeface.SANS_SERIF, 700, false)
}

fun dp(v: Float) = v * Ui.density
fun dp(v: Int) = (v * Ui.density + .5f).toInt()
fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
/** Drags that start at the screen edge belong to this view, not to the system's Back gesture. */
fun View.ownEdges() = addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ -> v.systemGestureExclusionRects = listOf(Rect(0, 0, r - l, b - t)) }
fun View.tap() = performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)

fun lp(w: Int, h: Int, g: Int = Gravity.TOP or Gravity.START, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
    FrameLayout.LayoutParams(w, h, g).apply { setMargins(l, t, r, b) }
fun llp(w: Int, h: Int, weight: Float = 0f, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
    LinearLayout.LayoutParams(w, h, weight).apply { setMargins(l, t, r, b) }
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT

fun Context.text(s: CharSequence, size: Float, color: Int = Ui.label, face: Typeface = Typeface.DEFAULT) = TextView(this).apply {
    text = s
    setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
    setTextColor(color)
    typeface = face
    includeFontPadding = false
    if (size >= 20) letterSpacing = -0.02f
}

fun Context.icon(res: Int, tint: Int = Ui.label, pad: Int = dp(11), desc: String = "") = ImageView(this).apply {
    setImageResource(res)
    setColorFilter(tint)
    setPadding(pad, pad, pad, pad)
    contentDescription = desc
}

fun rounded(color: Int, r: Float) = GradientDrawable().apply { setColor(color); cornerRadius = r }

/** Shrinks a view slightly while it is held, then runs [f]. */
fun View.onTap(f: () -> Unit) {
    setOnClickListener { f() }
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> v.animate().scaleX(.93f).scaleY(.93f).setDuration(90).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(220).setInterpolator(Ui.ease).start()
        }
        false
    }
}

/**
 * A screen whose first child is the content and whose other children float above it.
 * The content is recorded into one RenderNode; every [GlassView] draws that same node again, blurred and
 * refracted, so the frosted look costs a few small GPU passes and no bitmap copies.
 */
open class GlassHost(c: Context) : FrameLayout(c) {
    val contentNode = RenderNode("content")
    private val panes = ArrayList<GlassView>()
    var backdrop = Ui.bg

    init { setBackgroundColor(Ui.bg); clipChildren = false }

    fun register(g: GlassView) { panes.add(g) }
    fun unregister(g: GlassView) { panes.remove(g) }

    /** Call whenever the content redraws so that the glass above it follows. */
    fun touch() { if (Ui.glass) for (i in panes.indices) panes[i].invalidate() }

    override fun drawChild(canvas: Canvas, child: View, time: Long): Boolean {
        if (indexOfChild(child) != 0 || !Ui.glass || !canvas.isHardwareAccelerated || panes.isEmpty())
            return super.drawChild(canvas, child, time)
        contentNode.setPosition(0, 0, width, height)
        val more: Boolean
        val rc = contentNode.beginRecording()
        try { more = super.drawChild(rc, child, time) } finally { contentNode.endRecording() }
        canvas.drawRenderNode(contentNode)
        return more
    }
}

/** A rounded container that shows whatever is behind it as frosted, edge-refracting glass. */
open class GlassView(c: Context, var radius: Float = dp(24f)) : FrameLayout(c) {
    private var host: GlassHost? = null
    private val node = RenderNode("glass")
    private val outline = Outline()
    private val shader = RuntimeShader(SRC)
    private var effW = 0; private var effH = 0; private var effR = 0f; private var effTint = 0
    private val a = IntArray(2); private val b = IntArray(2)
    private val onDark = Ui.dark
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { setShadowLayer(dp(9f), 0f, dp(2f), if (Ui.dark) 0x40000000 else 0x30000000) }
    var tint = if (Ui.dark) 0x66202024 else 0x80FAFAFC.toInt()
        set(v) { field = v; invalidate() }

    init { setWillNotDraw(false) }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        var p = parent
        while (p != null && p !is GlassHost) p = p.parent
        host = p as GlassHost?
        host?.register(this)
    }

    override fun onDetachedFromWindow() {
        host?.unregister(this); host = null
        node.discardDisplayList()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val h = host
        val r = minOf(radius, height / 2f, width / 2f)
        if (h == null || !Ui.glass || !canvas.isHardwareAccelerated || width == 0 || height == 0) {
            paint.style = Paint.Style.FILL
            paint.color = if (onDark) 0xEE242428.toInt() else 0xF2F4F4F7.toInt()
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, paint)
            return
        }
        getLocationInWindow(a); h.getLocationInWindow(b)
        node.setPosition(0, 0, width, height)
        val rc = node.beginRecording()
        rc.drawColor(h.backdrop)
        rc.translate((b[0] - a[0]).toFloat(), (b[1] - a[1]).toFloat())
        rc.drawRenderNode(h.contentNode)
        node.endRecording()
        if (effW != width || effH != height || effR != r || effTint != tint) {
            effW = width; effH = height; effR = r; effTint = tint
            shader.setFloatUniform("size", width.toFloat(), height.toFloat())
            shader.setFloatUniform("radius", r)
            shader.setFloatUniform("edge", minOf(dp(16f), r))
            shader.setFloatUniform("tint", Color.red(tint) / 255f, Color.green(tint) / 255f, Color.blue(tint) / 255f, Color.alpha(tint) / 255f)
            val blur = RenderEffect.createBlurEffect(dp(9f), dp(9f), Shader.TileMode.CLAMP)
            node.setRenderEffect(RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"), blur))
            outline.setRoundRect(0, 0, width, height, r)
            outline.alpha = 0f
            node.setOutline(outline)
            node.clipToOutline = true
        }
        // A soft shadow lifts the glass off plain backgrounds.
        shadow.color = h.backdrop
        canvas.drawRoundRect(dp(1f), dp(1f), width - dp(1f), height - dp(1f), r, r, shadow)
        canvas.drawRenderNode(node)
    }

    private companion object {
        const val SRC = """
            uniform shader content;
            uniform float2 size;
            uniform float radius;
            uniform float edge;
            uniform float4 tint;
            float sd(float2 p, float2 b) {
                float2 q = abs(p) - b + radius;
                return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - radius;
            }
            half4 main(float2 p) {
                float2 c = size * 0.5;
                float d = sd(p - c, c);
                float e = clamp(1.0 + d / edge, 0.0, 1.0);
                float2 g = float2(sd(p - c + float2(1.0, 0.0), c) - d, sd(p - c + float2(0.0, 1.0), c) - d);
                g = g / max(length(g), 0.001);
                float3 col = content.eval(p - g * e * e * e * edge * 1.4).rgb;
                float l = dot(col, float3(0.3, 0.59, 0.11));
                col = mix(float3(l), col, 1.35);
                col = mix(col, tint.rgb, tint.a);
                float rim = smoothstep(0.88, 1.0, e) * (0.10 + 0.32 * abs(dot(g, float2(0.55, 0.83))));
                return half4(half3(clamp(col + rim, 0.0, 1.0)), 1.0);
            }"""
    }
}

/** Round glass button with one icon. */
class GlassButton(c: Context, res: Int, desc: String, size: Int = dp(46), action: (View) -> Unit) : GlassView(c, size / 2f) {
    val img = c.icon(res, pad = (size * .25f).toInt()).also { addView(it, lp(MATCH, MATCH)) }
    init {
        contentDescription = desc
        minimumWidth = size; minimumHeight = size
        onTap { action(this) }
    }
    fun set(res: Int, tint: Int = Ui.label) { img.setImageResource(res); img.setColorFilter(tint) }
}

/** Glass pill holding text. */
fun Context.glassText(s: String, desc: String = s, action: (View) -> Unit) = GlassView(this, dp(23f)).apply {
    addView(text(s, 16f, face = Ui.medium).apply { gravity = Gravity.CENTER; setPadding(dp(18), 0, dp(18), 0) }, lp(WRAP, MATCH))
    contentDescription = desc
    onTap { action(this) }
}

/** Segmented control with a sliding highlight. */
class Segmented(c: Context, val names: List<String>, val icons: List<Int> = emptyList(), val pick: (Int) -> Unit) : GlassView(c, dp(28f)) {
    private var pos = 0f
    private val onDark = Ui.dark; private val plain = Ui.label; private val chosen = Ui.accent
    var index = 0
        private set
    private val row = LinearLayout(c)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var anim: android.animation.ValueAnimator? = null

    init {
        val m = dp(4)
        for ((i, n) in names.withIndex()) {
            val cell = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                if (icons.isNotEmpty()) addView(c.icon(icons[i], pad = 0), llp(dp(24), dp(24)))
                addView(c.text(n, if (icons.isEmpty()) 15f else 10.5f, face = Ui.medium).apply { maxLines = 1; if (icons.isNotEmpty()) setPadding(0, dp(2), 0, 0) }, llp(WRAP, WRAP))
                contentDescription = n
                setOnClickListener { if (index != i) { tap(); select(i); pick(i) } else pick(i) }
            }
            row.addView(cell, llp(0, MATCH, 1f))
        }
        addView(row, lp(MATCH, MATCH, l = m, t = m, r = m, b = m))
        paintCells()
    }

    fun select(i: Int, animate: Boolean = true) {
        index = i
        paintCells()
        anim?.cancel()
        if (!animate) { pos = i.toFloat(); invalidate(); return }
        anim = android.animation.ValueAnimator.ofFloat(pos, i.toFloat()).apply {
            duration = 320; interpolator = Ui.ease
            addUpdateListener { pos = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    /** Moves the highlight along with a finger. [p] may lie between two segments. */
    fun follow(p: Float) {
        anim?.cancel(); pos = p; invalidate()
        val i = (p + .5f).toInt().coerceIn(0, names.size - 1)
        if (i != index) { index = i; paintCells() }
    }

    private fun paintCells() {
        for (i in 0 until row.childCount) {
            val cell = row.getChildAt(i) as LinearLayout
            val col = if (i == index && icons.isNotEmpty()) chosen else plain
            cell.isSelected = i == index
            for (k in 0 until cell.childCount) when (val v = cell.getChildAt(k)) {
                is ImageView -> v.setColorFilter(col)
                is TextView -> v.setTextColor(col)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val m = dp(4f); val w = (width - 2 * m) / names.size
        p.color = if (onDark) 0x38FFFFFF else 0x1F000000
        val r = (height - 2 * m) / 2
        canvas.drawRoundRect(m + pos * w, m, m + (pos + 1) * w, height - m, r, r, p)
    }
}

class MenuItem(val title: String, val icon: Int = 0, val red: Boolean = false, val checked: Boolean = false, val run: () -> Unit)

/** Menus, alerts and text prompts, all drawn as glass over the current screen. */
object Popup {
    private const val TAG_POPUP = 0x7f00aaaa

    fun shown(host: FrameLayout) = (0 until host.childCount).any { host.getChildAt(it).getTag(TAG_POPUP) == true }

    fun dismiss(host: FrameLayout): Boolean {
        val v = (0 until host.childCount).map { host.getChildAt(it) }.lastOrNull { it.getTag(TAG_POPUP) == true && it.isEnabled } ?: return false
        v.callOnClick()
        return true
    }

    private fun layer(host: FrameLayout, dim: Int, onClose: () -> Unit = {}): FrameLayout = FrameLayout(host.context).apply {
        setTag(TAG_POPUP, true)
        setBackgroundColor(dim)
        alpha = 0f
        setOnClickListener {
            if (!isEnabled) return@setOnClickListener
            isEnabled = false
            onClose()
            animate().alpha(0f).setDuration(160).withEndAction { host.removeView(this) }.start()
        }
        host.addView(this, lp(MATCH, MATCH))
        animate().alpha(1f).setDuration(160).start()
    }

    /** iOS-style pull-down menu that grows out of [anchor] (window coordinates). */
    fun menu(host: FrameLayout, anchor: Rect, items: List<MenuItem>, above: View? = null, onClose: () -> Unit = {}) {
        val c = host.context
        val back = layer(host, if (above != null) 0x66000000 else 0x14000000, onClose)
        val w = dp(248)
        val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
        for (it in items) {
            val col = if (it.red) Ui.RED else Ui.label
            list.addView(LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), 0, dp(16), 0)
                addView(c.icon(if (it.checked) R.drawable.i_check else if (it.icon != 0) it.icon else R.drawable.i_check, col, 0).apply { if (!it.checked && it.icon == 0) visibility = View.INVISIBLE }, llp(dp(21), dp(21)))
                addView(c.text(it.title, 16f, col), llp(0, WRAP, 1f, l = dp(14)))
                background = c.ripple()
                setOnClickListener { _ -> back.callOnClick(); it.run() }
            }, llp(MATCH, dp(46)))
        }
        val loc = IntArray(2); host.getLocationInWindow(loc)
        val h = items.size * dp(46) + dp(16)
        val maxH = host.height - dp(120)
        val top0 = anchor.bottom - loc[1] + dp(8)
        val fitsBelow = top0 + h < host.height - dp(30)
        val y = (if (fitsBelow) top0 else anchor.top - loc[1] - dp(8) - h).coerceIn(dp(40), maxOf(dp(40), host.height - h - dp(20)))
        val x = (if (anchor.centerX() > host.width / 2) anchor.right - loc[0] - w else anchor.left - loc[0]).coerceIn(dp(10), maxOf(dp(10), host.width - w - dp(10)))
        above?.let { back.addView(it) }
        val glass = GlassView(c, dp(26f)).apply {
            tint = if (Ui.dark) 0xB8222226.toInt() else 0xC8F8F8FA.toInt()
            addView(ScrollView(c).apply { isVerticalScrollBarEnabled = false; addView(list) }, lp(MATCH, MATCH))
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(26f)); o.alpha = 0f } }
            isClickable = true
            pivotX = if (anchor.centerX() > host.width / 2) w.toFloat() else 0f
            pivotY = if (fitsBelow) 0f else minOf(h, maxH).toFloat()
            scaleX = .4f; scaleY = .4f
            animate().scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(Ui.ease).start()
        }
        back.addView(glass, lp(w, minOf(h, maxH), l = x, t = y))
    }

    fun menu(host: FrameLayout, v: View, items: List<MenuItem>) {
        val l = IntArray(2); v.getLocationInWindow(l)
        menu(host, Rect(l[0], l[1], l[0] + v.width, l[1] + v.height), items)
    }

    /** Centered alert. [input] turns it into a text prompt. */
    fun alert(host: FrameLayout, title: String, msg: String = "", ok: String = "OK", red: Boolean = false, input: String? = null, cancel: Boolean = true, run: (String) -> Unit = {}) {
        val c = host.context
        val back = layer(host, 0x59000000)
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(22), dp(20), dp(16)) }
        col.addView(c.text(title, 18f, face = Ui.bold))
        if (msg.isNotEmpty()) col.addView(c.text(msg, 15f, Ui.label2).apply { setLineSpacing(dp(3f), 1f) }, llp(MATCH, WRAP, t = dp(8)))
        val edit = input?.let { hintText ->
            EditText(c).apply {
                hint = hintText; background = rounded(Ui.fill, dp(12f)); setPadding(dp(14), dp(11), dp(14), dp(11))
                setTextColor(Ui.label); setHintTextColor(Ui.label2); textSize = 16f; isSingleLine = true
                col.addView(this, llp(MATCH, WRAP, t = dp(14)))
            }
        }
        val row = LinearLayout(c)
        fun btn(s: String, fg: Int, bgc: Int, l: Int, f: () -> Unit) = row.addView(c.text(s, 16f, fg, Ui.medium).apply {
            gravity = Gravity.CENTER; background = rounded(bgc, dp(22f)); isClickable = true; onTap { f() }
        }, llp(0, dp(44), 1f, l = l))
        if (cancel) btn("Cancel", Ui.label, if (Ui.dark) 0x33FFFFFF else 0x14000000, 0) { back.callOnClick() }
        btn(ok, Color.WHITE, if (red) Ui.RED else Ui.accent, if (cancel) dp(10) else 0) { back.callOnClick(); run(edit?.text?.toString()?.trim() ?: "") }
        col.addView(row, llp(MATCH, WRAP, t = dp(20)))
        val g = GlassView(c, dp(30f)).apply {
            tint = if (Ui.dark) 0xD0232327.toInt() else 0xDCF8F8FA.toInt()
            addView(col); isClickable = true
            scaleX = 1.12f; scaleY = 1.12f
            animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(Ui.ease).start()
        }
        // A screen that was only just added has no width yet; the window size stands in for it.
        val room = if (host.width > 0) host.width else c.resources.displayMetrics.widthPixels
        back.addView(g, lp(minOf(room - dp(56), dp(330)), WRAP, Gravity.CENTER))
        edit?.let { it.requestFocus(); it.postDelayed({ it.windowInsetsController?.show(WindowInsets.Type.ime()) }, 150) }
    }

    fun toast(host: FrameLayout, s: String) {
        val c = host.context
        val g = GlassView(c, dp(22f)).apply { addView(c.text(s, 15f, face = Ui.medium).apply { setPadding(dp(20), dp(13), dp(20), dp(13)) }); alpha = 0f }
        host.addView(g, lp(WRAP, WRAP, Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM, b = dp(130)))
        g.animate().alpha(1f).setDuration(200).withEndAction {
            g.animate().alpha(0f).setStartDelay(1700).setDuration(250).withEndAction { host.removeView(g) }.start()
        }.start()
    }
}

fun Context.ripple() = TypedValue().let { theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true); getDrawable(it.resourceId) }
fun TextView.oneLine() = apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
