package app.lumen.gallery

import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.*
import android.media.ExifInterface
import android.media.MediaPlayer
import android.net.Uri
import android.provider.MediaStore
import android.view.*
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** One photo or video at a time, over the grid it came from. */
class Viewer(a: MainActivity, private var set: Media.Set, private val start: Int, private val grid: Grid?, private val hidden: Boolean = false) : Screen(a) {
    override val slides = false
    private val content = FrameLayout(a)
    val pager = Pager(a, this)
    private val tex = TextureView(a).apply { visibility = View.GONE; isOpaque = false }
    private var player: MediaPlayer? = null; private var ready = false; private var muted = true; private var playingFor = -1L
    private val strip = Strip(a, this)
    private val date = a.text("", 14.5f, face = Ui.medium); private val time = a.text("", 12f, Ui.label2)
    private val title = GlassView(a, dp(23f)).apply { addView(LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(20), 0, dp(20), 0); addView(date, llp(WRAP, WRAP)); addView(time, llp(WRAP, WRAP, t = dp(2))) }, lp(WRAP, MATCH, Gravity.CENTER_HORIZONTAL)) }
    private val back = GlassButton(a, R.drawable.i_back, "Back") { leave() }
    private val more = GlassButton(a, R.drawable.i_more, "More") { menu(it) }
    private val share = GlassButton(a, R.drawable.i_share, "Share", dp(50)) { a.share(arrayListOf(uri())) }
    private val trash = GlassButton(a, R.drawable.i_trash, "Delete", dp(50)) { a.confirmTrash(listOf(uri())) }
    private val heart = a.icon(R.drawable.i_heart, pad = dp(13), desc = "Favorite")
    private val info = a.icon(R.drawable.i_info, pad = dp(13), desc = "Info")
    private val edit = a.icon(R.drawable.i_sliders, pad = dp(13), desc = "Edit")
    private val pill = GlassView(a, dp(25f)).apply { addView(LinearLayout(a).apply { setPadding(dp(8), 0, dp(8), 0); for (v in listOf(heart, info, edit)) addView(v, llp(dp(58), dp(50))) }) }
    private val seek = SeekLine(a)
    private val timeText = a.text("0:00", 13f, face = Ui.medium)
    private val playBtn = a.icon(R.drawable.i_play, pad = dp(12), desc = "Play or pause")
    private val soundBtn = a.icon(R.drawable.i_mute, pad = dp(12), desc = "Sound")
    private val transport = GlassView(a, dp(23f)).apply {
        addView(LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL; addView(playBtn, llp(dp(46), dp(46))); addView(seek, llp(0, dp(46), 1f)); addView(timeText, llp(WRAP, WRAP, l = dp(12))); addView(soundBtn, llp(dp(46), dp(46))) }, lp(MATCH, MATCH))
        visibility = View.GONE
    }
    private val chrome = listOf<View>(title, back, more, share, trash, pill, strip, transport)
    private var chromeOn = true; private var sheet: View? = null
    private val external = set.m.external != null
    private var leaving = false

    init {
        setBackgroundColor(0); backdrop = Ui.bg
        content.addView(pager, lp(MATCH, MATCH)); content.addView(tex)
        addView(content, lp(MATCH, MATCH))
        chrome.forEach { addView(it) }
        title.minimumWidth = dp(150)
        strip.set = set; strip.at = start.toFloat()
        strip.onScrubTo = { pager.jump(it) }
        pager.onPage = { page() }
        pager.onScrub = { f -> strip.at = pager.pos + f; if (player != null) place() }
        pager.onTapped = { if (sheet != null) closeInfo() else chrome(!chromeOn) }
        pager.onDismiss = { pull -> if (pull) leave() else closeInfo() }
        pager.onInfo = { openInfo() }
        pager.onSharp = { hdr() }
        pager.onMove = { if (tex.visibility == View.VISIBLE) place() }
        heart.onTap { fav() }; info.onTap { if (sheet == null) openInfo() else closeInfo() }; edit.onTap { edit() }
        playBtn.onTap { toggle() }; soundBtn.onTap { muted = !muted; volume() }
        seek.onSeek = { f, done -> player?.let { if (ready) { it.seekTo((f * it.duration).toLong(), if (done) MediaPlayer.SEEK_CLOSEST else MediaPlayer.SEEK_CLOSEST_SYNC); clock() } } }
        if (external) listOf(heart, trash, strip, more).forEach { it.visibility = View.GONE }
        pager.show(set, start)
        if (external && !set.video(0)) edit.visibility = View.GONE
        tex.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) { player?.setSurface(Surface(s)) }
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean { player?.setSurface(null); return true }
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
    }

    private fun uri() = set.uri(pager.pos)
    private var flown = false

    override fun onLayout(c: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(c, l, t, r, b)
        if (!flown && width > 0) {
            flown = true
            val cell = grid?.rectOf(start, false)
            if (cell != null) { grid!!.hole = start; pager.flyIn(cell); chrome.forEach { v -> v.alpha = 0f; v.animate().alpha(1f).setDuration(260).setUpdateListener { touch() }.start() } }
            page()
        }
    }

    override fun insets() {
        back.layoutParams = lp(dp(46), dp(46), l = dp(16), t = safeTop + dp(8))
        more.layoutParams = lp(dp(46), dp(46), Gravity.END, r = dp(16), t = safeTop + dp(8))
        title.layoutParams = lp(WRAP, dp(46), Gravity.CENTER_HORIZONTAL, t = safeTop + dp(8))
        val b = safeBottom + dp(12)
        share.layoutParams = lp(dp(50), dp(50), Gravity.BOTTOM, l = dp(20), b = b)
        trash.layoutParams = lp(dp(50), dp(50), Gravity.BOTTOM or Gravity.END, r = dp(20), b = b)
        pill.layoutParams = lp(WRAP, dp(50), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, b = b)
        strip.layoutParams = lp(MATCH, dp(38), Gravity.BOTTOM, b = b + dp(64))
        transport.layoutParams = lp(MATCH, dp(46), Gravity.BOTTOM, l = dp(20), r = dp(20), b = b + dp(116))
    }

    /** Called whenever another item comes to rest in the middle of the screen. */
    private fun page() {
        if (set.size == 0) return
        val i = pager.pos
        grid?.let { it.hole = it.set.indexOf(set.id(i)) }
        strip.at = i.toFloat()
        if (external) { date.text = "Photo"; time.text = "Opened from another app" }
        else { date.text = Dates.day(set.taken(i)); time.text = Dates.time(set.taken(i)) }
        heart.setImageResource(if (set.fav(i)) R.drawable.i_heart_fill else R.drawable.i_heart)
        heart.contentDescription = if (set.fav(i)) "Unfavorite" else "Favorite"
        edit.setImageResource(if (set.video(i)) R.drawable.i_trim else R.drawable.i_sliders)
        if (sheet != null) fillInfo()
        hdr()
        if (playingFor != set.id(i) || !set.video(i)) stop()
        if (set.video(i) && player == null) prepare()
    }

    private fun hdr() { a.window.colorMode = if (pager.hdr()) ActivityInfo.COLOR_MODE_HDR else ActivityInfo.COLOR_MODE_DEFAULT }

    private fun chrome(on: Boolean) {
        chromeOn = on
        for (v in chrome) { if (on && v.visibility == View.INVISIBLE) v.visibility = View.VISIBLE; v.animate().alpha(if (on) 1f else 0f).setDuration(200).withEndAction { if (!on && v.visibility == View.VISIBLE) v.visibility = View.INVISIBLE }.start() }
        android.animation.ValueAnimator.ofArgb(pager.bgColor, if (on) Ui.bg else Color.BLACK).apply { duration = 200; addUpdateListener { pager.bgColor = it.animatedValue as Int }; start() }
        rootView.windowInsetsController?.let { if (on) it.show(WindowInsets.Type.statusBars()) else { it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE; it.hide(WindowInsets.Type.statusBars()) } }
    }

    fun leave() {
        if (leaving) return
        leaving = true
        stop()
        if (sheet != null) closeInfo()
        a.window.colorMode = ActivityInfo.COLOR_MODE_DEFAULT
        rootView.windowInsetsController?.show(WindowInsets.Type.statusBars())
        if (external) return close()
        chrome.forEach { it.animate().alpha(0f).setDuration(120).start() }
        val g = grid; val i = if (set.size > 0) g?.set?.indexOf(set.id(pager.pos)) ?: -1 else -1
        g?.hole = i
        pager.flyOut(if (i >= 0) g?.rectOf(i, true) else null) { g?.hole = -1; close() }
    }

    override fun back(): Boolean { if (sheet != null) closeInfo() else leave(); return true }
    override fun gone() { stop(); if (a.stack.indexOf(this) < 0) { pager.release(); grid?.hole = -1 } }
    override fun shown() { if (flown && set.size > 0 && set.video(pager.pos) && player == null) prepare() }

    override fun data() {
        // The page below refreshes first; then follow the same photo into the new list.
        a.io.execute { a.main.post { if (!leaving) sync() } }
    }

    private fun sync() {
        if (external || set.size == 0) return
        val id = set.id(pager.pos); val n = grid?.set ?: a.media.all
        if (n.m === set.m && n.size == set.size) return
        val i = n.indexOf(id)
        if (n.size == 0) { set = n; return leave() }
        set = n; strip.set = n
        pager.show(n, if (i >= 0) i else pager.pos.coerceIn(0, n.size - 1))
        page()
    }

    private fun fav() {
        val i = pager.pos; val on = !set.fav(i); heart.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        a.favourite(listOf(uri()), on) { heart.setImageResource(if (on) R.drawable.i_heart_fill else R.drawable.i_heart) }
    }

    private fun edit() {
        stop()
        if (set.video(pager.pos)) a.push(Trim(a, uri(), set.dur(pager.pos)), false)
        else a.push(Editor(a, uri(), set.id(pager.pos)) { pager.reloadCurrent(); a.reload(true) }, false)
    }

    private fun menu(v: View) {
        val u = uri(); val id = set.id(pager.pos); val vid = set.video(pager.pos)
        Popup.menu(this, v, listOfNotNull(
            MenuItem("Copy", R.drawable.i_copy) { a.copy(u) },
            MenuItem("Duplicate", R.drawable.i_duplicates) { a.duplicate(u, vid) },
            MenuItem("Add to Album", R.drawable.i_album_add) { a.addToAlbum(listOf(id)) },
            MenuItem(if (hidden) "Unhide" else "Hide", R.drawable.i_hide) { a.hide(listOf(id), !hidden) },
            if (vid) null else MenuItem("Use as Wallpaper", R.drawable.i_wallpaper) { a.wallpaper(u) },
            if (!vid && Edits.has(a, id, u)) MenuItem("Revert to Original", R.drawable.i_restore, red = true) { revert(u, id) } else null))
    }

    private fun revert(u: Uri, id: Long) = Popup.alert(this, "Revert to Original?", "This removes every edit made in Lumen.", "Revert", red = true) {
        a.launch(MediaStore.createWriteRequest(a.contentResolver, listOf(u))) { ok -> if (ok) a.io.execute { val done = runCatching { Edits.revert(a, u, id) }.isSuccess; a.main.post { Popup.toast(this, if (done) "Reverted" else "Could not revert"); pager.reloadCurrent(); a.reload(true) } } }
    }

    // ---- info sheet ----

    private lateinit var rows: LinearLayout

    private fun openInfo() {
        if (sheet != null || external) return
        rows = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(20), dp(22), dp(20)) }
        val g = GlassView(a, dp(34f)).apply { tint = if (Ui.dark) 0xC0202024.toInt() else 0xD8F6F6F9.toInt(); addView(rows); isClickable = true }
        sheet = g
        addView(g, indexOfChild(share), lp(MATCH, WRAP, Gravity.BOTTOM, l = dp(10), r = dp(10), b = safeBottom + dp(76)))
        strip.animate().alpha(0f).setDuration(120).start(); transport.animate().alpha(0f).setDuration(120).start()
        g.translationY = dp(420f)
        g.animate().translationY(0f).setDuration(360).setInterpolator(Ui.ease).start()
        android.animation.ValueAnimator.ofFloat(0f, dp(130f)).apply { duration = 360; interpolator = Ui.ease; addUpdateListener { pager.lift = it.animatedValue as Float }; start() }
        info.setColorFilter(Ui.accent)
        fillInfo()
    }

    private fun closeInfo() {
        val s = sheet ?: return
        sheet = null; info.setColorFilter(Ui.label)
        s.animate().translationY(s.height + dp(120f)).setDuration(260).setInterpolator(Ui.ease).withEndAction { removeView(s) }.start()
        strip.animate().alpha(1f).start(); transport.animate().alpha(1f).start()
        android.animation.ValueAnimator.ofFloat(pager.lift, 0f).apply { duration = 280; interpolator = Ui.ease; addUpdateListener { pager.lift = it.animatedValue as Float }; start() }
    }

    private fun fillInfo() {
        val i = pager.pos; val u = uri(); val vid = set.video(i); val id = set.id(i); val taken = set.taken(i); val sz = "${set.w(i)} × ${set.h(i)}"; val kb = set.m.kb[set.at[i]]; val dur = set.dur(i)
        a.io.execute {
            var name = ""; var path = ""
            runCatching { a.contentResolver.query(u, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH), null, null)?.use { if (it.moveToFirst()) { name = it.getString(0) ?: ""; path = it.getString(1) ?: "" } } }
            var cam = ""; val shot = ArrayList<String>(); var gps: DoubleArray? = null
            if (!vid) runCatching {
                a.contentResolver.openInputStream(Edits.original(u))!!.use { s ->
                    val e = ExifInterface(s)
                    val make = e.getAttribute(ExifInterface.TAG_MAKE)?.trim() ?: ""; val model = e.getAttribute(ExifInterface.TAG_MODEL)?.trim() ?: ""
                    cam = if (model.startsWith(make, true)) model else "$make $model".trim()
                    e.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)?.let { shot.add("ISO $it") }
                    e.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0.0).let { if (it > 0) shot.add("${it.toInt()} mm") }
                    e.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0).let { if (it > 0) shot.add("ƒ%.1f".format(it)) }
                    e.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0).let { if (it > 0) shot.add(if (it >= .4) "%.1f s".format(it) else "1/${Math.round(1 / it)} s") }
                    val ll = FloatArray(2); if (e.getLatLong(ll) && (ll[0] != 0f || ll[1] != 0f)) gps = doubleArrayOf(ll[0].toDouble(), ll[1].toDouble())
                }
            }
            a.main.post {
                if (sheet == null || set.size <= pager.pos || set.id(pager.pos) != id) return@post
                rows.removeAllViews()
                fun t(s: String, size: Float, c: Int, f: Typeface = Typeface.DEFAULT, top: Int = 4): TextView = a.text(s, size, c, f).also { rows.addView(it, llp(MATCH, WRAP, t = dp(top))) }
                t(Dates.full(taken) + " · " + Dates.time(taken), 17f, Ui.label, Ui.bold, 0)
                t(name, 15f, Ui.label2, top = 6); t(path, 13f, Ui.label2)
                rows.addView(LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL; background = rounded(if (Ui.dark) 0x24FFFFFF else 0x10000000, dp(18f)); setPadding(dp(16), dp(13), dp(16), dp(13))
                    if (cam.isNotEmpty()) addView(a.text(cam, 15.5f, face = Ui.medium))
                    val size = if (kb >= 1024) "%.1f MB".format(kb / 1024f) else "$kb KB"
                    val mp = set.w(i) * set.h(i) / 1e6
                    addView(a.text(listOfNotNull(if (vid) Dates.dur(dur) else if (mp >= 1) "%.0f MP".format(mp) else null, sz, size).joinToString("  ·  "), 14f, Ui.label2), llp(WRAP, WRAP, t = if (cam.isEmpty()) 0 else dp(6)))
                    if (shot.isNotEmpty()) addView(a.text(shot.joinToString("   |   "), 14f, Ui.label2), llp(WRAP, WRAP, t = dp(8)))
                }, llp(MATCH, WRAP, t = dp(14)))
                gps?.let { g -> rows.addView(LinearLayout(a).apply {
                    gravity = Gravity.CENTER_VERTICAL; isClickable = true
                    addView(a.icon(R.drawable.i_map, Ui.accent, 0), llp(dp(22), dp(22))); addView(a.text("%.5f, %.5f".format(g[0], g[1]), 15f, Ui.accent), llp(WRAP, WRAP, l = dp(10)))
                    onTap { runCatching { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:${g[0]},${g[1]}?q=${g[0]},${g[1]}"))) }.onFailure { Popup.toast(this@Viewer, "No map app installed") } }
                }, llp(MATCH, WRAP, t = dp(16))) }
            }
        }
    }

    // ---- video ----

    private fun place() = pager.place(tex)

    private fun prepare() {
        if (width == 0) { post { prepare() }; return }
        val i = pager.pos; playingFor = set.id(i); ready = false
        transport.visibility = if (chromeOn) View.VISIBLE else View.INVISIBLE
        seek.at = 0f; timeText.text = Dates.dur(set.dur(i)); playBtn.setImageResource(R.drawable.i_play)
        val mp = MediaPlayer(); player = mp
        runCatching {
            mp.setDataSource(a, uri())
            mp.setOnPreparedListener {
                if (player !== mp) return@setOnPreparedListener
                ready = true; volume()
                val r = pager.currentRect()
                val k = minOf(width / mp.videoWidth.coerceAtLeast(1).toFloat(), height / mp.videoHeight.coerceAtLeast(1).toFloat())
                if (mp.videoWidth > 0) { val w = mp.videoWidth * k; val h = mp.videoHeight * k; r.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2) }
                tex.layoutParams = lp(r.width().toInt(), r.height().toInt(), l = r.left.toInt(), t = r.top.toInt())
                tex.visibility = View.VISIBLE; tex.alpha = 0f
                if (tex.isAvailable) mp.setSurface(Surface(tex.surfaceTexture))
                if (Store.prefs.getBoolean("autoplay", true)) toggle()
            }
            mp.setOnInfoListener { _, w, _ -> if (w == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) tex.alpha = 1f; false }
            mp.setOnSeekCompleteListener { tex.alpha = 1f; touch() }
            mp.setOnCompletionListener { playBtn.setImageResource(R.drawable.i_play); a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); clock(); if (!chromeOn && sheet == null) chrome(true) }
            mp.setOnErrorListener { _, _, _ -> timeText.text = "Cannot play"; stop(); true }
            mp.prepareAsync()
        }.onFailure { stop() }
    }

    private fun volume() { val v = if (muted) 0f else 1f; runCatching { player?.setVolume(v, v) }; soundBtn.setImageResource(if (muted) R.drawable.i_mute else R.drawable.i_sound) }

    private fun toggle() {
        val p = player ?: return prepare(); if (!ready) return
        if (p.isPlaying) { p.pause(); playBtn.setImageResource(R.drawable.i_play); a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        else { p.start(); playBtn.setImageResource(R.drawable.i_pause); a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); removeCallbacks(tick); post(tick) }
    }

    private fun clock() { val p = player ?: return; if (!ready) return; val d = p.duration.coerceAtLeast(1); seek.at = p.currentPosition / d.toFloat(); timeText.text = Dates.dur(maxOf(0, d - p.currentPosition)) }
    private val tick = object : Runnable { override fun run() { val p = player ?: return; if (!ready || !p.isPlaying) return; if (!seek.held) clock(); postDelayed(this, 200) } }

    private fun stop() {
        removeCallbacks(tick)
        a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        player?.let { p -> player = null; ready = false; p.setOnPreparedListener(null); runCatching { p.setSurface(null) }; p.release() }
        playingFor = -1; tex.visibility = View.GONE; transport.visibility = View.GONE
    }
}

/** Thin draggable progress line. */
class SeekLine(c: android.content.Context) : View(c) {
    var at = 0f; set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var held = false; private set
    var onSeek: (Float, Boolean) -> Unit = { _, _ -> }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(c: Canvas) {
        val h = if (held) dp(8f) else dp(5f); val y = height / 2f; val r = h / 2
        p.color = Ui.label; p.alpha = 60; c.drawRoundRect(0f, y - r, width.toFloat(), y + r, r, r, p)
        p.alpha = 235; c.drawRoundRect(0f, y - r, maxOf(h, width * at), y + r, r, r, p)
    }
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val up = e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL
        held = !up; at = e.x / width; onSeek(at, up); invalidate(); parent.requestDisallowInterceptTouchEvent(true); return true
    }
}
