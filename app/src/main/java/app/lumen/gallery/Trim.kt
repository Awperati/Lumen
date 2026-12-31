package app.lumen.gallery

import android.graphics.*
import android.media.*
import android.net.Uri
import android.view.*
import android.widget.FrameLayout
import java.nio.ByteBuffer
import kotlin.math.abs

/** Cuts a video without re-encoding it: the chosen stretch is copied as is, so it is quick and loses no quality. */
class Trim(a: MainActivity, private val uri: Uri, ms: Int) : Screen(a) {
    override val slides = false
    override val lightBars = false
    private val wasDark = Ui.dark.also { Ui.dark = true }
    private val content = FrameLayout(a).apply { setBackgroundColor(Color.BLACK) }
    private val tex = TextureView(a).apply { isOpaque = false }   // an opaque layer does not refresh inside the glass host
    private val bar = Bar()
    private var mp: MediaPlayer? = null; private var busy = false; private var mute = false
    private var ms = ms; private var ready = false; private var startPending = false; private var wantPlay = false; private var vw = 0; private var vh = 0
    private val label = a.text("", 15f, face = Ui.medium).apply { gravity = Gravity.CENTER }
    private val cancel = GlassButton(a, R.drawable.i_close, "Cancel") { if (!busy) close() }
    private val done = GlassButton(a, R.drawable.i_check, "Save as new clip") { save() }.apply { tint = Ui.YELLOW; set(R.drawable.i_check, Color.BLACK) }
    private val play = GlassButton(a, R.drawable.i_play, "Play or pause", dp(50)) { toggle() }
    private val sound = GlassButton(a, R.drawable.i_sound, "Keep or remove sound", dp(50)) { mute = !mute; icons() }

    init {
        setBackgroundColor(Color.BLACK); backdrop = Color.BLACK
        addView(content, lp(MATCH, MATCH)); addView(tex, lp(MATCH, MATCH))
        for (v in listOf(cancel, done, play, sound, bar, label)) addView(v)
        Ui.dark = wasDark
        tex.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = open(Surface(s))
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) { fitTransform() }
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean { mp?.release(); mp = null; return true }
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        text()
    }

    override fun insets() {
        cancel.layoutParams = lp(dp(46), dp(46), l = dp(16), t = safeTop + dp(8)); done.layoutParams = lp(dp(46), dp(46), Gravity.END, r = dp(16), t = safeTop + dp(8))
        val b = safeBottom + dp(20)
        play.layoutParams = lp(dp(50), dp(50), Gravity.BOTTOM, l = dp(20), b = b); sound.layoutParams = lp(dp(50), dp(50), Gravity.BOTTOM or Gravity.END, r = dp(20), b = b)
        label.layoutParams = lp(MATCH, dp(50), Gravity.BOTTOM, l = dp(80), r = dp(80), b = b)
        bar.layoutParams = lp(MATCH, dp(54), Gravity.BOTTOM, l = dp(30), r = dp(30), b = b + dp(66))
        tex.layoutParams = lp(MATCH, MATCH, t = safeTop + dp(70), b = b + dp(140))
    }

    private fun open(s: Surface) {
        val p = MediaPlayer(); mp = p
        ready = false; startPending = false; wantPlay = false; vw = 0; vh = 0
        runCatching {
            p.setDataSource(a, uri); p.setSurface(s)
            p.setOnPreparedListener {
                if (mp !== it) return@setOnPreparedListener
                ready = true
                // MediaStore can report a stale or rounded duration; the player knows the real length.
                if (it.duration > 0) { ms = it.duration; text(); bar.invalidate() }
                vw = it.videoWidth; vh = it.videoHeight
                fitTransform()
                if (wantPlay) { wantPlay = false; startAt((bar.a0 * ms).toLong(), (bar.b * ms).toLong()) }
                icons()
            }
            p.setOnSeekCompleteListener {
                if (mp === it && startPending) { startPending = false; runCatching { it.start(); removeCallbacks(tick); post(tick) }.onFailure { icons() }; icons() }
            }
            p.setOnCompletionListener { if (mp === it) { startPending = false; wantPlay = false; removeCallbacks(tick); icons() } }
            p.setOnErrorListener { _, _, _ -> if (mp === p) { startPending = false; wantPlay = false; removeCallbacks(tick); icons(); Popup.toast(this, "Cannot play this video") }; true }
            p.prepareAsync()
        }.onFailure { Popup.toast(this, "Cannot play this video") }
    }

    private fun fitTransform() {
        if (vw <= 0 || vh <= 0 || tex.width == 0 || tex.height == 0) return
        val k = minOf(tex.width / vw.toFloat(), tex.height / vh.toFloat())
        tex.setTransform(Matrix().apply { setScale(vw * k / tex.width, vh * k / tex.height, tex.width / 2f, tex.height / 2f) })
    }

    private fun icons() { val v = if (mute) 0f else 1f; runCatching { mp?.setVolume(v, v) }; sound.set(if (mute) R.drawable.i_mute else R.drawable.i_sound, Color.WHITE); val playing = wantPlay || (ready && (startPending || runCatching { mp?.isPlaying }.getOrNull() == true)); play.set(if (playing) R.drawable.i_pause else R.drawable.i_play, Color.WHITE) }
    private fun startAt(a: Long, b: Long) {
        val p = mp ?: return
        if (p.currentPosition >= b - 60 || p.currentPosition < a - 60) {
            // Seeking is asynchronous: wait for it before starting, otherwise the progress tick sees the old end position and pauses at once.
            startPending = true; bar.head = bar.a0; bar.invalidate()
            runCatching { p.seekTo(a, MediaPlayer.SEEK_CLOSEST) }.onFailure { startPending = false }
        } else runCatching { p.start(); removeCallbacks(tick); post(tick) }.onFailure { startPending = false }
    }
    private fun toggle() {
        val p = mp ?: return
        if (!ready) { wantPlay = !wantPlay; icons(); return }
        if (p.isPlaying) { p.pause(); startPending = false; wantPlay = false; removeCallbacks(tick); icons(); return }
        if (startPending) return   // already seeking to the clip start; keep the request instead of cancelling it
        if (wantPlay) { wantPlay = false; icons(); return }
        startAt((bar.a0 * ms).toLong(), (bar.b * ms).toLong()); icons()
    }
    private val tick = object : Runnable { override fun run() {
        val p = mp ?: return
        if (!ready || startPending || !p.isPlaying) return
        val dur = p.duration.takeIf { it > 0 } ?: ms
        if (dur > 0 && p.currentPosition >= bar.b * dur) { p.pause(); icons(); return }
        if (dur > 0) { bar.head = (p.currentPosition / dur.toFloat()).coerceIn(0f, 1f); bar.invalidate() }
        postDelayed(this, 33)
    } }
    private fun text() { label.text = Dates.dur(((bar.b - bar.a0) * ms).toInt()) }
    override fun gone() { startPending = false; wantPlay = false; runCatching { mp?.pause() }; removeCallbacks(tick) }
    override fun back() = busy

    private fun save() {
        if (busy) return
        if (bar.a0 <= .001f && bar.b >= .999f && !mute) return close()
        busy = true; label.text = "Saving…"; runCatching { mp?.pause() }; val from = (bar.a0 * ms * 1000L).toLong(); val to = (bar.b * ms * 1000L).toLong(); val quiet = mute
        a.io.execute {
            val r = runCatching { Edits.insert(a, uri, true, "video/mp4", " trimmed") { out -> cut(out, from, to, quiet) } }
            a.main.post { busy = false; if (r.isSuccess) { close(); a.reload(true); Popup.toast(a.stack.last(), "Saved as a new clip") } else { android.util.Log.e("Lumen", "trim", r.exceptionOrNull()); text(); Popup.alert(this, "Could not save", "This video uses a format that cannot be cut here. The original is unchanged.", cancel = false) } }
        }
    }

    private fun cut(out: Uri, from: Long, to: Long, quiet: Boolean) {
        val ex = MediaExtractor(); ex.setDataSource(a, uri, null)
        a.contentResolver.openFileDescriptor(out, "rw")!!.use { fd ->
            val mux = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val map = HashMap<Int, Int>(); var size = 1 shl 20; var video = -1
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i); val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (!(m.startsWith("video/") || (m.startsWith("audio/") && !quiet))) continue
                if (m.startsWith("video/")) { video = i; if (f.containsKey(MediaFormat.KEY_ROTATION)) mux.setOrientationHint(f.getInteger(MediaFormat.KEY_ROTATION)) }
                if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) size = maxOf(size, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                map[i] = mux.addTrack(f); ex.selectTrack(i)
            }
            check(map.isNotEmpty() && video >= 0)
            mux.start()
            // A clip has to begin on a key frame, so the start may move back by a fraction of a second.
            ex.seekTo(from, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val zero = ex.sampleTime.coerceAtLeast(0)
            ex.seekTo(zero, MediaExtractor.SEEK_TO_CLOSEST_SYNC)   // brings the sound back to the same point
            val buf = ByteBuffer.allocateDirect(size); val info = MediaCodec.BufferInfo()
            while (true) {
                val t = ex.sampleTime; if (t < 0) break
                val track = map[ex.sampleTrackIndex]
                if (t > to + 500_000) break
                if (track != null && t <= to && t >= zero) {
                    info.size = ex.readSampleData(buf, 0); info.offset = 0; info.presentationTimeUs = t - zero
                    info.flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    mux.writeSampleData(track, buf, info)
                }
                ex.advance()
            }
            mux.stop(); mux.release()
        }
        ex.release()
    }

    private inner class Bar : View(a) {
        var a0 = 0f; var b = 1f; var head = 0f
        private val shots = arrayOfNulls<Bitmap>(9); private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG); private var grab = 0; private var asked = false; private val r = RectF(); private val s = Rect(); private val hw = dp(15f)
        init { ownEdges() }
        private fun x(f: Float) = hw + f * (width - 2 * hw)
        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            if (asked) return; asked = true
            a.io.execute { val m = MediaMetadataRetriever(); runCatching { m.setDataSource(a, uri); for (i in shots.indices) { val f = m.getScaledFrameAtTime((i + .5f).toLong() * ms * 1000 / shots.size, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 160); a.main.post { shots[i] = f; invalidate() } } }; m.release() }
        }
        override fun onDraw(c: Canvas) {
            val w = (width - 2 * hw) / shots.size; val h = height.toFloat()
            for (i in shots.indices) { r.set(hw + i * w, dp(3f), hw + (i + 1) * w, h - dp(3f)); val q = shots[i]; if (q == null) { p.color = 0xFF2C2C2E.toInt(); c.drawRect(r, p) } else { val k = minOf(q.width / r.width(), q.height / r.height()); val cw = (r.width() * k / 2).toInt(); val ch = (r.height() * k / 2).toInt(); s.set(q.width / 2 - cw, q.height / 2 - ch, q.width / 2 + cw, q.height / 2 + ch); c.drawBitmap(q, s, r, p) } }
            p.color = 0xA0000000.toInt(); c.drawRect(hw, 0f, x(a0), h, p); c.drawRect(x(b), 0f, width - hw, h, p)
            p.color = Ui.YELLOW; val l = x(a0); val e = x(b)
            c.drawRoundRect(l - hw, 0f, l, h, dp(7f), dp(7f), p); c.drawRoundRect(e, 0f, e + hw, h, dp(7f), dp(7f), p); c.drawRect(l - dp(4f), 0f, e + dp(4f), dp(3f), p); c.drawRect(l - dp(4f), h - dp(3f), e + dp(4f), h, p)
            p.color = Color.BLACK; p.strokeWidth = dp(2.4f); for (q in listOf(l - hw / 2, e + hw / 2)) c.drawLine(q, h / 2 - dp(7f), q, h / 2 + dp(7f), p)
            p.color = Color.WHITE; c.drawRoundRect(x(head) - dp(2f), -dp(2f), x(head) + dp(2f), h + dp(2f), dp(2f), dp(2f), p)
        }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val f = ((e.x - hw) / (width - 2 * hw)).coerceIn(0f, 1f); val gap = maxOf(.02f, 500f / maxOf(ms, 1)).coerceAtMost(1f)
            val up = e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { val g = if (abs(e.x - (x(a0) - hw / 2)) < dp(24f)) 1 else if (abs(e.x - (x(b) + hw / 2)) < dp(24f)) 2 else 3; grab = g; startPending = false; wantPlay = false; runCatching { mp?.pause() }; removeCallbacks(tick); icons() }
                MotionEvent.ACTION_MOVE -> {}
            }
            if (grab != 0) when (grab) { 1 -> { a0 = f.coerceIn(0f, maxOf(0f, b - gap)); head = a0 }; 2 -> { b = f.coerceIn(minOf(1f, a0 + gap), 1f); head = b }; 3 -> head = f.coerceIn(a0, b) }
            // Keyframes are enough while dragging; decode the exact frame once the finger lifts.
            runCatching { mp?.seekTo((head * ms).toLong(), if (up) MediaPlayer.SEEK_CLOSEST else MediaPlayer.SEEK_CLOSEST_SYNC) }; text(); invalidate()
            if (up) { grab = 0; return true }
            return true
        }
    }
}
