package app.lumen.gallery

import android.content.Context
import android.graphics.*
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.view.*
import android.view.inputmethod.EditorInfo
import android.widget.*
import java.util.Locale
import kotlin.math.abs

/** Fades the content out under the status bar and titles. */
class Shade(c: Context, private val strong: Boolean = false) : View(c) {
    private val p = Paint()
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val a = if (strong) 0xF2 else if (Ui.dark) 0xB0 else 0xC8; val c = Ui.bg and 0xFFFFFF
        p.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), intArrayOf(c or (a shl 24), c or ((if (strong) 0xD0 else a / 2) shl 24), c), floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP)
    }
    override fun onDraw(c: Canvas) { c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p) }
}

/** Grid plus header, selection bar and the way into the viewer. Shared by the library, albums and search. */
class GridPane(val a: MainActivity, val host: Screen, private val title: String, private val kind: Kind, private val album: Store.Album? = null) {
    enum class Kind { LIBRARY, ALBUM, TRASH, HIDDEN }

    val grid = Grid(a, host)
    private val shade = Shade(a)
    private val head = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val name = a.text(title, if (kind == Kind.LIBRARY) 31f else 20f, face = Ui.bold).oneLine()
    private val sub = a.text("", 14f, face = Ui.medium).oneLine()
    private val empty = a.text("", 17f, Ui.label2).apply { gravity = Gravity.CENTER }
    private val buttons = LinearLayout(a).apply { clipChildren = false }
    private val selectBtn = a.glassText("Select") { toggleSelect() }
    private val moreBtn = GlassButton(a, R.drawable.i_more, "More") { more(it) }
    private val backBtn = GlassButton(a, R.drawable.i_back, "Back") { host.close() }
    val tools = LinearLayout(a).apply { visibility = View.GONE; gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
    private val countText = a.text("", 15f, face = Ui.medium).apply { gravity = Gravity.CENTER }
    var onSelecting: (Boolean) -> Unit = {}
    private var full = Media.EMPTY.all
    private var filter = 0

    init {
        host.addView(grid, 0, lp(MATCH, MATCH))
        host.addView(shade)
        host.addView(empty, lp(MATCH, WRAP, Gravity.CENTER, l = dp(40), r = dp(40)))
        head.addView(name); head.addView(sub, llp(WRAP, WRAP, t = dp(3)))
        host.addView(head)
        buttons.addView(selectBtn, llp(WRAP, dp(46), r = dp(10)))
        buttons.addView(moreBtn, llp(dp(46), dp(46)))
        host.addView(buttons)
        if (kind != Kind.LIBRARY) { host.addView(backBtn); grid.startAtTop() }
        buildTools()
        host.addView(tools)
        grid.onRange = { f, l ->
            val s = grid.set
            if (s.size > 0) { val t = Dates.range(s.taken(f), s.taken(l)); if (sub.text != t) sub.post { sub.text = t } }
        }
        grid.onOpen = { open(it) }
        grid.onHold = { i, r -> hold(i, r) }
        grid.onSelect = { n -> countText.text = if (n == 0) "Select Items" else if (n == 1) "1 Selected" else "%,d Selected".format(n) }
    }

    fun insets() {
        val t = host.safeTop; val b = host.safeBottom
        shade.layoutParams = lp(MATCH, t + dp(110))
        val left = if (kind == Kind.LIBRARY) dp(18) else dp(74)
        head.layoutParams = lp(MATCH, WRAP, l = left, t = t + if (kind == Kind.LIBRARY) dp(8) else dp(12), r = dp(170))
        buttons.layoutParams = lp(WRAP, WRAP, Gravity.TOP or Gravity.END, t = t + dp(8), r = dp(16))
        if (kind != Kind.LIBRARY) backBtn.layoutParams = lp(dp(46), dp(46), l = dp(16), t = t + dp(8))
        tools.layoutParams = lp(MATCH, dp(52), Gravity.BOTTOM, l = dp(18), r = dp(18), b = b + dp(14))
        grid.padTop = t + dp(66); grid.padBottom = b + dp(if (kind == Kind.LIBRARY) 92 else 80)
    }

    fun show(s: Media.Set) {
        full = s
        val f = filter
        val shownSet = if (f == 0) s else s.filter { if (f == -1) s.m.flags[it].toInt() and Media.VIDEO == 0 else s.m.flags[it].toInt() and f != 0 }
        grid.set(shownSet)
        empty.text = if (shownSet.size > 0) "" else when (kind) { Kind.TRASH -> "Nothing deleted in the last 30 days"; Kind.HIDDEN -> "Nothing hidden"; else -> "No photos or videos" }
        if (shownSet.size == 0) sub.text = ""
    }

    fun back(): Boolean { if (!grid.selecting) return false; toggleSelect(); return true }

    fun visible(v: Boolean) { val x = if (v) View.VISIBLE else View.GONE; for (w in listOf(grid, shade, head, buttons, empty)) w.visibility = x }

    /** Moves the grid and everything that floats above it sideways. */
    fun slide(x: Float) { grid.translationX = x; shade.translationX = x; head.translationX = x; buttons.translationX = x; empty.translationX = x }

    /** Years and Months carry their own titles, and nothing can be selected there. */
    fun titled(on: Boolean) { val x = if (on) View.VISIBLE else View.GONE; head.visibility = x; buttons.visibility = x }

    private fun toggleSelect() {
        val on = !grid.selecting
        grid.select(on)
        (selectBtn.getChildAt(0) as TextView).text = if (on) "Cancel" else "Select"
        moreBtn.visibility = if (on) View.GONE else View.VISIBLE
        tools.visibility = if (on) View.VISIBLE else View.GONE
        onSelecting(on)
    }

    private fun open(i: Int) {
        val s = grid.set
        if (a.picking) return a.picked(s.uri(i))
        if (kind == Kind.TRASH) { toggleSelect(); grid.selected.set(i); grid.onSelect(1); return }
        a.push(Viewer(a, s, i, grid, hidden = kind == Kind.HIDDEN), false)
    }

    private fun picks(f: (ArrayList<Uri>, List<Long>) -> Unit) {
        val u = ArrayList<Uri>(); val ids = ArrayList<Long>()
        grid.forSelected { u.add(grid.set.uri(it)); ids.add(grid.set.id(it)) }
        if (u.isNotEmpty()) f(u, ids)
    }
    private fun done() { if (grid.selecting) toggleSelect() }

    private fun buildTools() {
        fun add(res: Int, d: String, f: (View) -> Unit) = tools.addView(GlassButton(a, res, d, dp(50), f), llp(dp(50), dp(50)))
        val mid = GlassView(a, dp(25f)).apply { addView(countText, lp(MATCH, MATCH)) }
        when (kind) {
            Kind.TRASH -> {
                add(R.drawable.i_restore, "Recover") { picks { u, _ -> a.restore(u) { done(); host.data() } } }
                tools.addView(mid, llp(0, dp(50), 1f, l = dp(10), r = dp(10)))
                add(R.drawable.i_trash, "Delete forever") { picks { u, _ -> Popup.alert(host, "Delete ${u.size} for good?", "This cannot be undone.", "Delete", red = true) { a.erase(u) { done(); host.data() } } } }
            }
            else -> {
                add(R.drawable.i_share, "Share") { picks { u, _ -> a.share(u, true) } }
                tools.addView(mid, llp(0, dp(50), 1f, l = dp(10), r = dp(10)))
                add(R.drawable.i_trash, "Delete") { picks { u, _ -> a.confirmTrash(u) { done() } } }
                tools.addView(View(a), llp(dp(10), 1))
                add(R.drawable.i_more, "More actions") { v ->
                    val anyPlain = run { var x = false; grid.forSelected { if (!grid.set.fav(it)) x = true }; x }
                    Popup.menu(host, v, listOfNotNull(
                        MenuItem("Select All", R.drawable.i_check) { grid.selectAll() },
                        MenuItem(if (anyPlain) "Favorite" else "Unfavorite", R.drawable.i_heart) { picks { u, _ -> a.favourite(u, anyPlain) { done() } } },
                        MenuItem("Add to Album", R.drawable.i_album_add) { picks { _, ids -> a.addToAlbum(ids) { done() } } },
                        album?.let { al -> MenuItem("Remove from Album", R.drawable.i_close) { picks { _, ids -> al.ids.removeAll(ids.toSet()); Store.save(); done(); host.data() } } },
                        MenuItem(if (kind == Kind.HIDDEN) "Unhide" else "Hide", R.drawable.i_hide) { picks { _, ids -> a.hide(ids, kind != Kind.HIDDEN); done(); if (kind == Kind.HIDDEN) host.data() } }))
                }
            }
        }
    }

    private fun more(v: View) {
        fun f(t: String, i: Int, x: Int) = MenuItem(t, i, checked = filter == x) { filter = x; show(full) }
        Popup.menu(host, v, listOfNotNull(
            f("All Items", R.drawable.i_library, 0), f("Favorites", R.drawable.i_heart, Media.FAV), f("Photos", R.drawable.i_library, -1),
            f("Videos", R.drawable.i_video, Media.VIDEO), f("Screenshots", R.drawable.i_screenshot, Media.SHOT),
            MenuItem(if (grid.fit) "Square Photo Grid" else "Aspect Ratio Grid", R.drawable.i_aspect) { grid.fit = !grid.fit },
            if (a.partial()) MenuItem("Choose More Photos", R.drawable.i_plus) { a.askMedia() } else null,
            album?.let { al -> MenuItem("Rename Album", R.drawable.i_pen) { Popup.alert(host, "Rename Album", ok = "Save", input = al.name) { n -> if (n.isNotEmpty()) { al.name = n; name.text = n; Store.save() } } } },
            album?.let { al -> MenuItem("Delete Album", R.drawable.i_trash, red = true) { Popup.alert(host, "Delete “${al.name}”?", "The photos stay in your library.", "Delete", red = true) { Store.albums.remove(al); Store.save(); host.close() } } }))
    }

    /** Long press: the photo lifts out of the grid with a menu beneath it. */
    private fun hold(i: Int, r: Rect) {
        if (kind == Kind.TRASH) { open(i); return }
        val s = grid.set; val uri = s.uri(i); val id = s.id(i)
        val ow = maxOf(1, s.w(i)); val oh = maxOf(1, s.h(i))
        val mw = host.width - dp(48f); val mh = host.height * .42f
        val k = minOf(mw / ow, mh / oh); val w = (ow * k).toInt(); val h = (oh * k).toInt()
        val x = (r.centerX() - w / 2).coerceIn(dp(24), maxOf(dp(24), host.width - w - dp(24)))
        val y = (r.centerY() - h / 2).coerceIn(host.safeTop + dp(20), maxOf(host.safeTop + dp(20), host.height - h - dp(400)))
        val pic = Thumb(a, dp(18f)).apply { set(s.key(i, Thumbs.XL or Thumbs.FIT), s.video(i)); layoutParams = lp(w, h, l = x, t = y) }
        pic.pivotX = (r.centerX() - x).toFloat(); pic.pivotY = (r.centerY() - y).toFloat()
        val z = r.width() / minOf(w, h).toFloat(); pic.scaleX = z; pic.scaleY = z
        pic.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(Ui.ease).start()
        Popup.menu(host, Rect(x, y, x + w, y + h), listOfNotNull(
            MenuItem("Copy", R.drawable.i_copy) { a.copy(uri) },
            MenuItem("Share", R.drawable.i_share) { a.share(arrayListOf(uri)) },
            MenuItem(if (s.fav(i)) "Unfavorite" else "Favorite", if (s.fav(i)) R.drawable.i_heart_fill else R.drawable.i_heart) { a.favourite(listOf(uri), !s.fav(i)) },
            MenuItem("Add to Album", R.drawable.i_album_add) { a.addToAlbum(listOf(id)) },
            MenuItem(if (kind == Kind.HIDDEN) "Unhide" else "Hide", R.drawable.i_hide) { a.hide(listOf(id), kind != Kind.HIDDEN); if (kind == Kind.HIDDEN) host.data() },
            MenuItem("Delete", R.drawable.i_trash, red = true) { a.confirmTrash(listOf(uri)) }), above = pic)
    }
}

/** One rounded thumbnail. Loads only while it is on screen and holds no bitmap of its own. */
class Thumb(c: Context, private val r: Float) : View(c) {
    private val q = Thumbs.Queue(this); private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var key = 0L; private var video = false; private val m = Matrix(); private val vis = Rect()
    private var last: Bitmap? = null; private var sh: BitmapShader? = null
    fun set(k: Long, v: Boolean) { key = k; video = v; invalidate() }
    val blank get() = last == null
    override fun onDraw(c: Canvas) {
        if (key == 0L || !getGlobalVisibleRect(vis)) { drop(); p.shader = null; p.color = Ui.card; c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, p); return }
        q.begin(); if (Thumbs.get(key) == null) q.want(key, video); q.commit()
        val b = Thumbs.any(key)
        if (b == null) { p.shader = null; p.color = Ui.card }
        else {
            if (b !== last) { last = b; sh = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            val k = maxOf(width / b.width.toFloat(), height / b.height.toFloat())
            m.setScale(k, k); m.postTranslate((width - b.width * k) / 2, (height - b.height * k) / 2)
            sh!!.setLocalMatrix(m); p.shader = sh; p.color = -1
        }
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, p)
    }
    private fun drop() { last = null; sh = null; q.clear() }
    override fun onDetachedFromWindow() { drop(); super.onDetachedFromWindow() }
}

class Home(a: MainActivity) : Screen(a) {
    private val lib = GridPane(a, this, "Library", GridPane.Kind.LIBRARY)
    private val content = FrameLayout(a)
    private val coll = Collections(a, this)
    private val tabs = Segmented(a, listOf("Library", "Collections"), listOf(R.drawable.i_library, R.drawable.i_collections)) { tab(it) }
    private val modes = Segmented(a, listOf("Years", "Months", "All")) { lib.grid.setMode(Grid.Mode.entries[it]) }
    private val search = GlassButton(a, R.drawable.i_search, "Search", dp(58)) { a.push(Search(a)) }
    private val fade = Shade(a, strong = true)
    private var tab = 0; private var modesShown = false; private var travel = 0f

    init {
        // The grid and Collections share the first child, which is what the glass samples.
        removeView(lib.grid)
        content.addView(lib.grid, lp(MATCH, MATCH)); content.addView(coll, lp(MATCH, MATCH))
        addView(content, 0, lp(MATCH, MATCH))
        coll.visibility = View.GONE; fade.visibility = View.GONE
        addView(fade); addView(tabs); addView(modes); addView(search)
        modes.select(2, false); modes.visibility = View.GONE
        lib.onSelecting = { on -> val v = if (on) View.GONE else View.VISIBLE; search.visibility = v; (if (modesShown) modes else tabs).visibility = v }
        lib.grid.onMode = { modes.select(it.ordinal); showModes(true); lib.titled(it == Grid.Mode.ALL) }
        lib.grid.onScrolled = { down -> if (!lib.grid.selecting) { travel = if (down == travel > 0) travel + (if (down) 1 else -1) else if (down) 1f else -1f; if (travel < -6) showModes(true) else if (travel > 6 && lib.grid.mode == Grid.Mode.ALL) showModes(false) } }
    }

    /** Scrolling back through the library swaps the tab bar for Years / Months / All. */
    private fun showModes(on: Boolean) {
        if (on == modesShown || tab != 0) return
        modesShown = on
        val (i, o) = if (on) modes to tabs else tabs to modes
        i.animate().cancel(); o.animate().cancel()
        i.visibility = View.VISIBLE; i.alpha = 0f
        i.animate().alpha(1f).setDuration(200).start()
        o.animate().alpha(0f).setDuration(160).withEndAction { o.visibility = View.GONE; o.alpha = 1f }.start()
    }

    private fun tab(i: Int) {
        if (i == tab) { if (i == 0) lib.grid.toEnd() else coll.smoothScrollTo(0, 0); return }
        sliding?.let { sliding = null; it.cancel() }
        tab = i
        if (i == 1) coll.fill()
        place(i.toFloat()); rest()
    }

    // ---- sliding between the two tabs ----

    /** 0 shows the library, 1 shows Collections, anything between shows a part of both. */
    private var at = 0f
    private var sliding: android.animation.ValueAnimator? = null
    private var grabbed = false; private var decided = false; private var finger = 0
    private var downX = 0f; private var downY = 0f; private var lastX = 0f
    private var speed: VelocityTracker? = null
    private val slop = ViewConfiguration.get(a).scaledTouchSlop

    private fun place(p: Float) {
        at = p
        lib.slide(-width * p)
        coll.translationX = width * (1 - p); fade.translationX = coll.translationX
        if (p > 0f) coll.wake()
        touch()
    }

    /** Hides the page that is out of sight, so that it draws nothing and loads nothing. */
    private fun rest() {
        lib.visible(tab == 0)
        coll.visibility = if (tab == 1) View.VISIBLE else View.GONE; fade.visibility = coll.visibility
        if (tab == 0 && lib.grid.mode != Grid.Mode.ALL) { lib.titled(false); showModes(true) }
        touch()
    }

    private fun grab(x: Float) {
        sliding?.let { sliding = null; it.cancel() }
        grabbed = true; decided = true; lastX = x
        if (modesShown) showModes(false)
        coll.fill()
        lib.visible(true); lib.titled(lib.grid.mode == Grid.Mode.ALL)
        coll.visibility = View.VISIBLE; fade.visibility = View.VISIBLE
        place(at)
    }

    private fun slideTo(to: Int, v: Float = 0f) {
        grabbed = false
        if (to == 1) coll.fill()
        tab = to
        val far = abs(to - at)
        sliding = android.animation.ValueAnimator.ofFloat(at, to.toFloat()).apply {
            // A quick flick arrives sooner.
            duration = minOf(340f * far + 60f, if (abs(v) > 1f) 1800f * far * width / abs(v) else 400f).toLong().coerceIn(90, 400)
            interpolator = Ui.ease
            addUpdateListener { val p = it.animatedValue as Float; place(p); tabs.follow(p) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(x: android.animation.Animator) { if (sliding === x) { sliding = null; place(to.toFloat()); tabs.follow(to.toFloat()); rest() } }
            })
            start()
        }
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; finger = e.getPointerId(0)
                speed?.recycle(); speed = VelocityTracker.obtain().also { it.addMovement(e) }
                decided = lib.grid.selecting || Popup.shown(this)
                // Catch the pages while they are still moving.
                if (!decided && sliding != null) { grab(e.x); return true }
            }
            MotionEvent.ACTION_POINTER_DOWN -> decided = true
            MotionEvent.ACTION_MOVE -> if (!decided) {
                speed?.addMovement(e)
                val dx = e.x - downX; val dy = e.y - downY
                if (abs(dx) > slop || abs(dy) > slop) {
                    decided = true
                    val open = if (tab == 0) dx < 0 else dx > 0 && !coll.rowCanMove(downY, dx)
                    if (open && abs(dx) > abs(dy) * 1.3f && !Popup.shown(this)) { grab(e.x); return true }
                }
            }
        }
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!grabbed) return super.onTouchEvent(e)
        speed?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val i = e.findPointerIndex(finger)
                if (i >= 0) { val x = e.getX(i); val p = (at - (x - lastX) / width).coerceIn(0f, 1f); lastX = x; place(p); tabs.follow(p) }
            }
            MotionEvent.ACTION_POINTER_UP -> if (e.getPointerId(e.actionIndex) == finger) { val i = if (e.actionIndex == 0) 1 else 0; finger = e.getPointerId(i); lastX = e.getX(i) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val v = speed?.run { computeCurrentVelocity(1000); getXVelocity(finger) } ?: 0f
                slideTo(if (e.actionMasked == MotionEvent.ACTION_UP && abs(v) > dp(300f)) (if (v < 0) 1 else 0) else if (at > .5f) 1 else 0, v)
                speed?.recycle(); speed = null
            }
        }
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); place(at) }

    override fun insets() {
        lib.insets()
        val b = safeBottom + dp(12)
        tabs.layoutParams = lp(dp(226), dp(58), Gravity.BOTTOM, l = dp(20), b = b)
        modes.layoutParams = lp(dp(246), dp(50), Gravity.BOTTOM, l = dp(20), b = b + dp(4))
        search.layoutParams = lp(dp(58), dp(58), Gravity.BOTTOM or Gravity.END, r = dp(20), b = b)
        fade.layoutParams = lp(MATCH, safeTop + dp(14))
        coll.setPadding(0, safeTop + dp(14), 0, b + dp(80))
    }

    override fun data() { lib.show(a.media.all); if (tab == 1) coll.fill() }
    override fun shown() { if (tab == 1) coll.fill() }
    override fun back(): Boolean {
        if (lib.back()) return true
        if (tab == 1) { grab(0f); slideTo(0); return true }
        if (lib.grid.mode != Grid.Mode.ALL) { lib.grid.setMode(Grid.Mode.ALL); return true }
        return false
    }
}

/** The Collections tab: rows of albums, memories, media types and utilities. */
class Collections(private val a: MainActivity, private val host: Screen) : ScrollView(a) {
    private val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private var filledFor: Any? = null

    init { isVerticalScrollBarEnabled = false; clipToPadding = false; addView(col) }

    override fun onScrollChanged(l: Int, t: Int, ol: Int, ot: Int) { super.onScrollChanged(l, t, ol, ot); refreshThumbs(col); host.touch() }
    /** Draws the pictures that were off screen until now, while the page slides in. */
    fun wake() = wake(col)
    private fun wake(v: View) { if (v is Thumb) { if (v.blank) v.invalidate() } else if (v is ViewGroup) for (i in 0 until v.childCount) wake(v.getChildAt(i)) }

    /** Whether the row of cards at height [y] can itself still scroll when the finger moves by [dx]. */
    fun rowCanMove(y: Float, dx: Float): Boolean {
        val at = y + scrollY - col.top
        for (i in 0 until col.childCount) { val v = col.getChildAt(i); if (at >= v.top && at < v.bottom) return v is HorizontalScrollView && v.canScrollHorizontally(if (dx > 0) -1 else 1) }
        return false
    }

    private fun refreshThumbs(v: View) { if (v is Thumb) v.invalidate() else if (v is ViewGroup) for (i in 0 until v.childCount) refreshThumbs(v.getChildAt(i)) }

    fun fill() {
        val m = a.media
        val state = listOf(m, Store.albums.map { it.name to it.ids.size }, Store.hidden.size)
        if (state == filledFor) return
        filledFor = state
        val y = scrollY
        col.removeAllViews()
        col.addView(LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(a.text("Collections", 31f, face = Ui.bold), llp(0, WRAP, 1f))
            addView(a.icon(R.drawable.i_more, desc = "Settings").apply { background = rounded(Ui.card, dp(23f)); onTap { settings(this) } }, llp(dp(46), dp(46)))
        }, llp(MATCH, WRAP, l = dp(18), r = dp(16)))

        val day = onThisDay(m)
        if (day.size > 0) row("Memories") { big ->
            var i = 0
            while (i < day.size) {
                val yr = Dates.at(day.taken(i)).year; var j = i; while (j < day.size && Dates.at(day.taken(j)).year == yr) j++
                val part = Media.Set(m, day.at.copyOfRange(i, j)); val ago = java.time.LocalDate.now().year - yr
                big(card(if (ago == 1) "1 Year Ago" else "$ago Years Ago", "On This Day", part, dp(236), dp(290), over = true)); i = j
            }
        }
        row("Pinned") { add ->
            fun flag(n: String, f: Int) { val s = m.byFlag(f); add(card(n, count(s), s) { AlbumScreen(a, n) { a.media.byFlag(f) } }) }
            flag("Favorites", Media.FAV); flag("Videos", Media.VIDEO); flag("Screenshots", Media.SHOT)
        }
        row("Albums", "New" to { newAlbum() }) { add ->
            Store.albums.forEach { al -> val s = m.byIds(al.ids); add(card(al.name, count(s), s) { AlbumScreen(a, al.name, al) { a.media.byIds(al.ids) } }) }
            m.folders.indices.map { it to m.byFolder(it) }.filter { it.second.size > 0 }.sortedByDescending { it.second.size }.forEach { (i, s) ->
                val id = m.folders[i].id
                add(card(m.folders[i].name, count(s), s) { AlbumScreen(a, m.folders[i].name) { a.media.byFolder(a.media.folders.indexOfFirst { it.id == id }) } })
            }
        }
        val days = recentDays(m)
        if (days.isNotEmpty()) row("Recent Days") { add -> days.forEach { add(card(Dates.day(it.taken(0)), count(it), it)) } }

        title("Media Types")
        val box = list()
        fun kind(n: String, ic: Int, f: Int) { val s = m.byFlag(f); if (s.size > 0) line(box, n, ic, "%,d".format(s.size)) { a.push(AlbumScreen(a, n) { a.media.byFlag(f) }) } }
        kind("Videos", R.drawable.i_video, Media.VIDEO); kind("Screenshots", R.drawable.i_screenshot, Media.SHOT); kind("Panoramas", R.drawable.i_pano, Media.PANO)
        kind("Animated", R.drawable.i_gif, Media.GIF); kind("RAW", R.drawable.i_raw, Media.RAW)
        if (box.childCount == 0) line(box, "Photos", R.drawable.i_library, "%,d".format(m.size)) { a.push(AlbumScreen(a, "Photos") { a.media.all }) }

        title("Utilities")
        val u = list()
        line(u, "Hidden", R.drawable.i_hide, "", lock = true) { a.unlock("View Hidden") { a.push(AlbumScreen(a, "Hidden", kind = GridPane.Kind.HIDDEN) { Media.query(a, hidden = true)?.all }) } }
        line(u, "Recently Deleted", R.drawable.i_trash, "", lock = true) { a.unlock("View Recently Deleted") { a.push(AlbumScreen(a, "Recently Deleted", kind = GridPane.Kind.TRASH) { Media.query(a, trashed = true)?.all }) } }
        line(u, "Duplicates", R.drawable.i_duplicates, "") { a.push(AlbumScreen(a, "Duplicates") { Edits.duplicates(a, a.media) }) }
        line(u, "Recently Saved", R.drawable.i_clock, "") { a.push(AlbumScreen(a, "Recently Saved") { recent(a.media) }) }
        line(u, "Largest Files", R.drawable.i_folder, "") { a.push(AlbumScreen(a, "Largest Files") { val x = a.media; Media.Set(x, x.all.at.sortedByDescending { x.kb[it] }.take(200).toIntArray()) }) }
        post { scrollTo(0, y); refreshThumbs(col) }
    }

    private fun recent(m: Media): Media.Set { val lim = System.currentTimeMillis() / 1000 - 30 * 86400; return m.all.filter { m.mod[it] > lim } }
    private fun onThisDay(m: Media): Media.Set {
        val now = java.time.LocalDate.now(); val out = ArrayList<Int>(); var i = 0
        for (y in now.year - 1 downTo now.year - 25) {
            val d = runCatching { now.withYear(y) }.getOrNull() ?: continue
            val a0 = d.minusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond().toInt(); val b0 = a0 + 3 * 86400
            i = m.taken.binarySearch(a0).let { if (it < 0) -it - 1 else it }
            while (i < m.size && m.taken[i] < b0) { if (m.flags[i].toInt() and Media.SHOT == 0) out.add(i); i++ }
        }
        return Media.Set(m, out.toIntArray())
    }
    private fun recentDays(m: Media): List<Media.Set> {
        val out = ArrayList<Media.Set>(); var e = m.size
        while (e > 0 && out.size < 8) {
            val d = Dates.at(m.taken[e - 1]).toLocalDate(); var s = e
            while (s > 0 && Dates.at(m.taken[s - 1]).toLocalDate() == d) s--
            out.add(Media.Set(m, IntArray(e - s) { s + it })); e = s
        }
        return out
    }

    private fun count(s: Media.Set) = "%,d".format(s.size)

    private fun title(s: String, action: Pair<String, () -> Unit>? = null) = col.addView(LinearLayout(a).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(a.text(s, 21f, face = Ui.bold), llp(0, WRAP, 1f))
        action?.let { (t, f) -> addView(a.text(t, 16f, Ui.accent).apply { setPadding(dp(12), dp(6), 0, dp(6)); isClickable = true; onTap(f) }) }
    }, llp(MATCH, WRAP, l = dp(18), r = dp(18), t = dp(28), b = dp(12)))

    private fun row(t: String, action: Pair<String, () -> Unit>? = null, build: ((View) -> Unit) -> Unit) {
        title(t, action)
        val r = LinearLayout(a).apply { setPadding(dp(18), 0, dp(6), 0) }
        build { r.addView(it) }
        col.addView(object : HorizontalScrollView(a) {
            override fun onScrollChanged(l: Int, tp: Int, ol: Int, ot: Int) { super.onScrollChanged(l, tp, ol, ot); refreshThumbs(this); host.touch() }
        }.apply { isHorizontalScrollBarEnabled = false; addView(r) }, llp(MATCH, WRAP))
    }

    private fun card(n: String, s: String, set: Media.Set, w: Int = dp(158), h: Int = dp(158), over: Boolean = false, open: () -> Screen = { AlbumScreen(a, n) { keep(set) } }) = FrameLayout(a).apply {
        val t = Thumb(a, dp(20f))
        if (set.size > 0) (set.size - 1).let { t.set(set.key(it, if (over) Thumbs.XL else Thumbs.L), set.video(it)) }
        addView(t, lp(w, h))
        val cap = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(a.text(n, if (over) 22f else 15f, if (over) Color.WHITE else Ui.label, if (over) Ui.bold else Ui.medium).oneLine().apply { if (over) setShadowLayer(dp(5f), 0f, 0f, 0xAA000000.toInt()) })
            addView(a.text(s, 13.5f, if (over) Color.WHITE else Ui.label2).apply { if (over) setShadowLayer(dp(5f), 0f, 0f, 0xAA000000.toInt()) }, llp(WRAP, WRAP, t = dp(3)))
        }
        addView(cap, if (over) lp(w - dp(32), WRAP, Gravity.BOTTOM, l = dp(16), b = dp(16)) else lp(w - dp(6), WRAP, l = dp(3), t = h + dp(8)))
        layoutParams = llp(w, WRAP, r = dp(12))
        contentDescription = "$n, $s"
        onTap { a.push(open()) }
    }

    private fun keep(s: Media.Set): Media.Set { val ids = HashSet<Long>(); for (i in 0 until s.size) ids.add(s.id(i)); return a.media.byIds(ids) }

    private fun list() = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; background = rounded(Ui.card, dp(22f)); clipToOutline = true }.also { col.addView(it, llp(MATCH, WRAP, l = dp(16), r = dp(16))) }

    private fun line(box: LinearLayout, n: String, ic: Int, s: String, lock: Boolean = false, f: () -> Unit) {
        if (box.childCount > 0) box.addView(View(a).apply { setBackgroundColor(Ui.sep) }, llp(MATCH, 1, l = dp(54)))
        box.addView(LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(12), 0); background = a.ripple()
            addView(a.icon(ic, Ui.accent, 0), llp(dp(24), dp(24)))
            addView(a.text(n, 16.5f), llp(0, WRAP, 1f, l = dp(14)))
            if (lock) addView(a.icon(R.drawable.i_lock, Ui.label2, 0), llp(dp(17), dp(17), r = dp(4)))
            addView(a.text(s, 16f, Ui.label2)); addView(a.icon(R.drawable.i_chevron, Ui.label2, 0), llp(dp(15), dp(15), l = dp(6)))
            setOnClickListener { f() }
        }, llp(MATCH, dp(52)))
    }

    private fun newAlbum() = Popup.alert(host, "New Album", ok = "Create", input = "Title") { n -> if (n.isNotEmpty()) { Store.albums.add(Store.Album(n, LinkedHashSet())); Store.save(); fill() } }

    private fun settings(v: View) = Popup.menu(host, v, listOf(
        MenuItem("Glass Effects", R.drawable.i_filters, checked = Ui.glass) { Ui.glass = !Ui.glass; Store.prefs.edit().putBoolean("glass", Ui.glass).apply(); host.invalidate(); a.recreate() },
        MenuItem("Autoplay Videos", R.drawable.i_play, checked = Store.prefs.getBoolean("autoplay", true)) { Store.prefs.edit().putBoolean("autoplay", !Store.prefs.getBoolean("autoplay", true)).apply() },
        MenuItem("Manage Media Access", R.drawable.i_lock) { a.askManage() }))
}

/** A grid page for an album, a folder, search results, hidden items or the trash. */
class AlbumScreen(a: MainActivity, title: String, album: Store.Album? = null, private val kind: GridPane.Kind = GridPane.Kind.ALBUM, private val load: () -> Media.Set?) : Screen(a) {
    override val locked = kind == GridPane.Kind.HIDDEN || kind == GridPane.Kind.TRASH
    private val pane = GridPane(a, this, title, kind, album)
    override fun insets() = pane.insets()
    override fun data() { a.io.execute { val s = load() ?: return@execute; a.main.post { pane.show(s) } } }
    override fun shown() { data() }
    override fun back() = pane.back()
}

class Search(a: MainActivity) : Screen(a) {
    private val pane = GridPane(a, this, "", GridPane.Kind.ALBUM)
    private val hints = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val hintScroll = ScrollView(a).apply { addView(hints); setBackgroundColor(Ui.bg); clipToPadding = false }
    private val box = GlassView(a, dp(27f))
    private val field = EditText(a).apply {
        hint = "Dates, albums, file names"; background = null; isSingleLine = true; textSize = 17f
        setTextColor(Ui.label); setHintTextColor(Ui.label2); imeOptions = EditorInfo.IME_ACTION_SEARCH; setPadding(0, 0, 0, 0)
    }
    private var run = 0

    init {
        addView(hintScroll, 1, lp(MATCH, MATCH))
        box.addView(a.icon(R.drawable.i_search, Ui.label2, 0), lp(dp(20), dp(20), Gravity.CENTER_VERTICAL, l = dp(18)))
        box.addView(field, lp(MATCH, MATCH, l = dp(48), r = dp(50)))
        box.addView(a.icon(R.drawable.i_close, Ui.label2, dp(15), "Clear").apply { setOnClickListener { if (field.text.isEmpty()) close() else field.setText("") } }, lp(dp(50), dp(54), Gravity.END))
        addView(box)
        pane.visible(false)
        field.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) = find(s.toString())
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        setOnApplyWindowInsetsListener { _, i ->
            val k = maxOf(i.getInsets(WindowInsets.Type.ime()).bottom, safeBottom)
            box.layoutParams = lp(MATCH, dp(54), Gravity.BOTTOM, l = dp(16), r = dp(16), b = k + dp(10)); i
        }
    }

    override fun insets() {
        pane.insets()
        box.layoutParams = lp(MATCH, dp(54), Gravity.BOTTOM, l = dp(16), r = dp(16), b = safeBottom + dp(10))
        hintScroll.setPadding(0, safeTop + dp(70), 0, safeBottom + dp(90))
        suggest()
    }

    override fun shown() { field.requestFocus(); field.postDelayed({ field.windowInsetsController?.show(WindowInsets.Type.ime()) }, 320) }
    override fun gone() { windowInsetsController?.hide(WindowInsets.Type.ime()) }
    override fun data() = find(field.text.toString())
    override fun back() = pane.back()

    private fun suggest() {
        hints.removeAllViews()
        fun head(s: String) = hints.addView(a.text(s, 20f, face = Ui.bold), llp(WRAP, WRAP, l = dp(18), t = dp(18), b = dp(6)))
        fun item(s: String, ic: Int) = hints.addView(LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), 0, dp(18), 0); background = a.ripple()
            addView(a.icon(ic, Ui.accent, 0), llp(dp(22), dp(22))); addView(a.text(s, 17f), llp(0, WRAP, 1f, l = dp(16)))
            setOnClickListener { field.setText(s); field.setSelection(s.length); gone() }
        }, llp(MATCH, dp(48)))
        head("Kinds")
        item("Favorites", R.drawable.i_heart); item("Videos", R.drawable.i_video); item("Screenshots", R.drawable.i_screenshot)
        val sp = Dates.spans(a.media.all, true).takeLast(4).reversed()
        if (sp.isNotEmpty()) { head("Dates"); sp.forEach { item(Dates.month(a.media.taken[it.start]), R.drawable.i_calendar) } }
        val f = a.media.folders.indices.sortedByDescending { i -> a.media.folder.count { it.toInt() == i } }.take(5)
        if (f.isNotEmpty()) { head("Folders"); f.forEach { item(a.media.folders[it].name, R.drawable.i_folder) } }
    }

    /** Every word must match something: a kind, a year, a month, a weekday, a folder, an album or the file name. */
    private fun find(text: String) {
        val words = text.lowercase(Locale.getDefault()).split(' ', ',').filter { it.isNotBlank() }
        val me = ++run
        hintScroll.visibility = if (words.isEmpty()) View.VISIBLE else View.GONE
        pane.visible(words.isNotEmpty())
        if (words.isEmpty()) return
        val m = a.media
        a.io.execute {
            if (me != run) return@execute
            var s = m.all
            for (w in words) s = match(m, s, w)
            a.main.post { if (me == run) { pane.grid.startAtTop(); pane.show(s) } }
        }
    }

    private fun match(m: Media, s: Media.Set, w: String): Media.Set {
        val kinds = mapOf("favorite" to Media.FAV, "favourite" to Media.FAV, "video" to Media.VIDEO, "screenshot" to Media.SHOT, "gif" to Media.GIF, "animated" to Media.GIF, "raw" to Media.RAW, "panorama" to Media.PANO)
        val flag = if (w.length < 3) null else kinds.entries.firstOrNull { it.key.startsWith(w.removeSuffix("s")) }?.value
        if (w == "photo" || w == "photos") return s.filter { m.flags[it].toInt() and Media.VIDEO == 0 }
        val year = w.toIntOrNull()?.takeIf { it in 1970..2100 }
        val loc = Locale.getDefault(); val full = java.time.format.TextStyle.FULL
        val month = if (w.length < 3) null else java.time.Month.entries.firstOrNull { it.getDisplayName(full, loc).lowercase(loc).startsWith(w) || it.getDisplayName(full, Locale.ENGLISH).lowercase().startsWith(w) }?.value
        val day = if (w.length < 4) null else java.time.DayOfWeek.entries.firstOrNull { it.getDisplayName(full, loc).lowercase(loc).startsWith(w) }
        val fold = m.folders.map { it.name.lowercase(loc).contains(w) }
        val ids = HashSet<Long>()
        Store.albums.filter { it.name.lowercase(loc).contains(w) }.forEach { ids.addAll(it.ids) }
        // File names are not kept in memory; the system index searches them.
        if (w.length >= 2) runCatching {
            val esc = w.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            a.contentResolver.query(android.provider.MediaStore.Files.getContentUri("external"), arrayOf("_id"), "_display_name LIKE ? ESCAPE '\\' AND media_type IN (1,3)", arrayOf("%$esc%"), null)?.use { while (it.moveToNext()) ids.add(it.getLong(0)) }
        }
        return s.filter { i ->
            if (flag != null && m.flags[i].toInt() and flag != 0) return@filter true
            if (fold[m.folder[i].toInt()] || m.ids[i] in ids) return@filter true
            if (year != null || month != null || day != null) { val d = Dates.at(m.taken[i]); d.year == year || d.monthValue == month || d.dayOfWeek == day } else false
        }
    }
}
