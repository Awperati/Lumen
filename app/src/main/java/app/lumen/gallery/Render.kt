package app.lumen.gallery

import android.content.Context
import android.graphics.*
import android.hardware.HardwareBuffer
import android.media.ExifInterface
import android.media.ImageReader
import android.net.Uri
import java.io.File
import kotlin.math.abs

/** Order of [EditState.v]. */
object Adj {
    const val EXPOSURE = 0; const val BRILLIANCE = 1; const val HIGHLIGHTS = 2; const val SHADOWS = 3; const val CONTRAST = 4; const val BRIGHTNESS = 5
    const val BLACK = 6; const val SATURATION = 7; const val VIBRANCE = 8; const val WARMTH = 9; const val TINT = 10; const val SHARP = 11
    const val DEFINITION = 12; const val NOISE = 13; const val VIGNETTE = 14
    val names = listOf("Exposure", "Brilliance", "Highlights", "Shadows", "Contrast", "Brightness", "Black Point", "Saturation", "Vibrance", "Warmth", "Tint", "Sharpness", "Definition", "Noise Reduction", "Vignette")
    val icons = listOf(R.drawable.i_exposure, R.drawable.i_brilliance, R.drawable.i_highlights, R.drawable.i_shadows, R.drawable.i_contrast, R.drawable.i_brightness, R.drawable.i_blackpoint, R.drawable.i_saturation,
        R.drawable.i_vibrance, R.drawable.i_warmth, R.drawable.i_tint, R.drawable.i_sharpness, R.drawable.i_definition, R.drawable.i_noise, R.drawable.i_vignette)
    fun oneSided(i: Int) = i == SHARP || i == DEFINITION || i == NOISE
}

/** saturation, contrast, warmth, fade, gamma */
class Look(val name: String, val sat: Float, val con: Float, val warm: Float, val fade: Float, val gamma: Float)

val LOOKS = listOf(
    Look("Original", 1f, 0f, 0f, 0f, 1f), Look("Vivid", 1.3f, .35f, 0f, 0f, .97f), Look("Vivid Warm", 1.28f, .33f, .09f, 0f, .96f), Look("Vivid Cool", 1.28f, .33f, -.09f, 0f, .97f),
    Look("Dramatic", .78f, .5f, 0f, .02f, 1.14f), Look("Dramatic Warm", .8f, .48f, .1f, .02f, 1.12f), Look("Dramatic Cool", .78f, .5f, -.1f, .02f, 1.12f),
    Look("Mono", 0f, .12f, 0f, 0f, 1f), Look("Silvertone", 0f, -.12f, 0f, .035f, .86f), Look("Noir", 0f, .85f, 0f, 0f, 1.28f))

/**
 * All colour work in one GPU pass. The preview and the full-size export run this same shader,
 * so what is saved is what was on screen.
 */
class EditShader {
    val rs = RuntimeShader(SRC)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = rs }

    fun input(image: Shader, soft: Shader) { rs.setInputShader("img", image); rs.setInputShader("soft", soft) }

    fun params(s: EditState, step: Float, softStep: Float) {
        val v = s.v; val l = LOOKS[s.filter]
        rs.setFloatUniform("stp", step); rs.setFloatUniform("ssp", softStep)
        rs.setFloatUniform("a", v[0], v[1], v[2], v[3]); rs.setFloatUniform("b", v[4], v[5], v[6], v[7])
        rs.setFloatUniform("c", v[8], v[9], v[10], v[11]); rs.setFloatUniform("d", v[12], v[13])
        rs.setFloatUniform("f", l.sat, l.con, l.warm, l.fade); rs.setFloatUniform("g", l.gamma, if (s.filter == 0) 0f else s.filterAmt)
        paint.shader = rs
    }

    companion object {
        const val SRC = """
uniform shader img;
uniform shader soft;
uniform float stp;
uniform float ssp;
uniform float4 a;
uniform float4 b;
uniform float4 c;
uniform float2 d;
uniform float4 f;
uniform float2 g;

float lum(float3 x) { return dot(x, float3(0.2627, 0.678, 0.0593)); }
float3 sat(float3 x, float k) { return mix(float3(lum(x)), x, k); }
float3 curve(float3 x, float k) {
    if (k >= 0.0) return mix(x, x * x * (3.0 - 2.0 * x), k);
    return mix(x, 0.5 + (x - 0.5) * 0.45, -k);
}
half4 main(float2 p) {
    half4 src = img.eval(p);
    float3 x = src.rgb;
    if (d.y > 0.0) {
        float3 sum = x; float w = 1.0;
        float cut = 1.0 / (0.0015 + 0.012 * d.y * d.y);
        for (int i = -2; i <= 2; i++) for (int j = -2; j <= 2; j++) {
            float3 n = img.eval(p + float2(float(i), float(j)) * stp * 1.4).rgb;
            float3 e = n - x;
            float k = exp(-dot(e, e) * cut);
            sum += n * k; w += k;
        }
        x = mix(x, sum / w, min(1.0, d.y * 1.4));
    }
    if (c.w > 0.0) {
        float3 n = (img.eval(p + float2(stp, 0.0)).rgb + img.eval(p - float2(stp, 0.0)).rgb + img.eval(p + float2(0.0, stp)).rgb + img.eval(p - float2(0.0, stp)).rgb) * 0.25;
        x = max(x + clamp((float3(src.rgb) - n) * c.w * 2.4, -0.25, 0.25), 0.0);
    }
    float3 s4 = (soft.eval(p + float2(ssp, ssp)).rgb + soft.eval(p + float2(-ssp, ssp)).rgb + soft.eval(p + float2(ssp, -ssp)).rgb + soft.eval(p - float2(ssp, ssp)).rgb) * 0.25;
    float ls = lum(s4);
    float l0 = lum(x);
    if (d.x > 0.0) {
        float mid = 1.0 - abs(2.0 * l0 - 1.0);
        x = max(x * (1.0 + (l0 - ls) * d.x * (0.5 + mid) * 1.1), 0.0);
    }
    if (a.x != 0.0) {
        float3 y = pow(max(x, 0.0), float3(2.2)) * exp2(a.x * 2.0);
        if (a.x > 0.0) y = mix(y, 1.0 - exp(-y * 1.35), smoothstep(0.55, 1.6, y));
        x = pow(y, float3(1.0 / 2.2));
    }
    float gd = clamp(mix(lum(x), ls * exp2(a.x * 0.9), 0.45), 0.0, 1.0);
    float dark = pow(1.0 - gd, 3.0) * smoothstep(0.0, 0.12, gd + 0.04);
    float light = smoothstep(0.35, 1.0, gd);
    float sh = a.w + a.y * 0.55;
    float hi = a.z - a.y * 0.45;
    x *= 1.0 + dark * sh * (sh > 0.0 ? 1.5 : 0.75);
    if (hi < 0.0) x *= 1.0 + light * hi * 0.42;
    else x = mix(x, 1.0 - (1.0 - min(x, 1.0)) * (1.0 - 0.6 * hi), light);
    if (a.y != 0.0) x = sat(curve(clamp(x, 0.0, 1.0), a.y * 0.12), 1.0 + a.y * 0.12);
    if (b.y != 0.0) x = pow(max(x, 0.0), float3(exp2(-b.y * 0.85)));
    x = clamp(x, 0.0, 1.0);
    if (b.x != 0.0) x = curve(x, b.x * (b.x > 0.0 ? 0.85 : 0.6));
    if (b.z != 0.0) x = b.z > 0.0 ? max((x - b.z * 0.18) / (1.0 - b.z * 0.18), 0.0) : x * (1.0 + b.z * 0.16) - b.z * 0.16;
    if (b.w != 0.0) x = max(sat(x, 1.0 + b.w), 0.0);
    if (c.x != 0.0) {
        float mx = max(x.r, max(x.g, x.b)); float mn = min(x.r, min(x.g, x.b));
        x = max(sat(x, 1.0 + c.x * (1.0 - (mx - mn)) * 0.9), 0.0);
    }
    float l1 = lum(x);
    if (c.y != 0.0 || c.z != 0.0) {
        x *= float3(1.0 + 0.20 * c.y + 0.08 * c.z, 1.0 + 0.02 * c.y - 0.13 * c.z, 1.0 - 0.24 * c.y + 0.08 * c.z);
        x *= l1 / max(lum(x), 0.0005);
    }
    x = clamp(x, 0.0, 1.0);
    if (g.y > 0.0) {
        float3 y = pow(x, float3(g.x));
        y = curve(max(sat(y, f.x), 0.0), f.y);
        y *= float3(1.0 + f.z, 1.0, 1.0 - f.z);
        y = y * (1.0 - f.w) + f.w;
        x = mix(x, clamp(y, 0.0, 1.0), g.y);
    }
    return half4(half3(x), 1.0) * src.a;
}"""
    }
}

object Render {
    /** Tiny, heavily blurred copy that tells the shader how bright each neighbourhood is. */
    fun soft(b: Bitmap): Bitmap {
        val k = 96f / maxOf(b.width, b.height); val w = maxOf(2, (b.width * k).toInt()); val h = maxOf(2, (b.height * k).toInt())
        val s = shrink(b, w, h); val px = IntArray(w * h); s.getPixels(px, 0, w, 0, 0, w, h)
        repeat(2) { blur(px, w, h, 1); blur(px, h, w, 1, true) }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    fun shrink(b: Bitmap, w: Int, h: Int): Bitmap {
        var s = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) else b
        while (s.width > w * 2 && s.height > h * 2) s = Bitmap.createScaledBitmap(s, s.width / 2, s.height / 2, true)
        return Bitmap.createScaledBitmap(s, w, h, true).let { if (it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, false) }
    }

    private fun blur(p: IntArray, n: Int, rows: Int, r: Int, turned: Boolean = false) {
        val line = IntArray(n)
        for (y in 0 until rows) {
            fun at(i: Int) = if (turned) i * rows + y else y * n + i
            for (i in 0 until n) line[i] = p[at(i)]
            for (i in 0 until n) {
                var a = 0; var g = 0; var b = 0; var c = 0
                for (d in -2 * r..2 * r) { val q = line[(i + d).coerceIn(0, n - 1)]; a += q shr 16 and 255; g += q shr 8 and 255; b += q and 255; c++ }
                p[at(i)] = (255 shl 24) or (a / c shl 16) or (g / c shl 8) or (b / c)
            }
        }
    }

    fun scaled(b: Bitmap, w: Float, h: Float) = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { filterMode = BitmapShader.FILTER_MODE_LINEAR; setLocalMatrix(Matrix().apply { setScale(w / b.width, h / b.height) }) }

    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    fun strokes(c: Canvas, l: List<Stroke>) { synchronized(pen) { for (s in l) { pen.color = s.color; pen.alpha = if (s.marker) 110 else 255; pen.strokeWidth = s.width; c.drawPath(s.path, pen) } } }

    /** Darkens or lightens towards the corners of the finished frame. */
    fun vignette(c: Canvas, r: RectF, v: Float) {
        if (v == 0f) return
        val col = if (v > 0) 0 else 0xFFFFFF; val a = (abs(v) * 215).toInt()
        val p = Paint().apply { shader = RadialGradient(0f, 0f, 1f, intArrayOf(col, col, col or ((a * .35f).toInt() shl 24), col or (a shl 24)), floatArrayOf(0f, .42f, .72f, 1f), Shader.TileMode.CLAMP).apply {
            setLocalMatrix(Matrix().apply { setScale(r.width() * .72f, r.height() * .72f); postTranslate(r.centerX(), r.centerY()) }) } }
        c.drawRect(r, p)
    }

    /** Sensible starting values from the photo's own histogram. */
    fun auto(b: Bitmap): FloatArray {
        val s = shrink(b, 128, maxOf(1, 128 * b.height / b.width)); val px = IntArray(s.width * s.height); s.getPixels(px, 0, s.width, 0, 0, s.width, s.height)
        val hist = IntArray(256); var sat = 0f
        for (q in px) { val r = q shr 16 and 255; val g = q shr 8 and 255; val bl = q and 255; hist[(r * 54 + g * 183 + bl * 19) shr 8]++; sat += (maxOf(r, g, bl) - minOf(r, g, bl)) / 255f }
        fun pct(f: Float): Float { var n = 0; val t = px.size * f; for (i in 0..255) { n += hist[i]; if (n >= t) return i / 255f }; return 1f }
        val lo = pct(.01f); val lq = pct(.2f); val mid = pct(.5f); val hi = pct(.985f); val v = FloatArray(16)
        v[Adj.EXPOSURE] = ((.45f - mid) * .45f).coerceIn(-.18f, .28f) * if (hi > .97f && mid < .45f) .5f else 1f
        v[Adj.BRILLIANCE] = (.18f + (.3f - lq).coerceIn(0f, .3f) * .9f).coerceAtMost(.45f)
        v[Adj.SHADOWS] = ((.22f - lq) * 1.3f).coerceIn(0f, .28f)
        v[Adj.HIGHLIGHTS] = -((hi - .9f) * 2.2f).coerceIn(0f, .24f)
        v[Adj.BLACK] = ((lo - .02f) * 1.8f).coerceIn(0f, .35f)
        v[Adj.CONTRAST] = ((.75f - (hi - lo)) * .5f).coerceIn(0f, .25f)
        v[Adj.VIBRANCE] = ((.36f - sat / px.size) * .8f).coerceIn(.02f, .25f)
        return v
    }

    // ---- full-size export ----

    private const val TILE = 1536

    /**
     * Renders the finished photo tile by tile on the GPU. Only the output bitmap is ever held at full size;
     * the source is read in pieces straight from the file.
     */
    fun full(c: Context, src: Uri, s: EditState, progress: (Float) -> Unit = {}): Bitmap {
        val reg = runCatching { Regions(c, src) }.getOrNull()
        // Formats without region support, such as RAW, are decoded once instead.
        val whole = if (reg == null) ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, src)) { d, _, _ -> d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE } else null
        val w = (reg?.w ?: whole!!.width).toFloat(); val h = (reg?.h ?: whole!!.height).toFloat()
        val geo = Geometry(w, h); val crop = geo.crop(s)
        val m = geo.toStage(s).apply { postTranslate(-crop.left, -crop.top) }
        val inv = Matrix().also { m.invert(it) }
        val ow = maxOf(1, Math.round(crop.width())); val oh = maxOf(1, Math.round(crop.height()))
        val small = ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, src)) { d, i, _ -> val k = minOf(1f, 1024f / maxOf(i.size.width, i.size.height)); d.setTargetSize(maxOf(1, (i.size.width * k).toInt()), maxOf(1, (i.size.height * k).toInt())); d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE }
        val softBmp = soft(small)
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888); val oc = Canvas(out)
        val sh = EditShader(); val reader = ImageReader.newInstance(TILE, TILE, PixelFormat.RGBA_8888, 2, HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
        val hr = HardwareRenderer(); val node = RenderNode("tile").apply { setPosition(0, 0, TILE, TILE) }
        try {
            hr.setSurface(reader.surface); hr.setContentRoot(node); hr.isOpaque = false
            val nx = (ow + TILE - 1) / TILE; val ny = (oh + TILE - 1) / TILE
            for (ty in 0 until ny) for (tx in 0 until nx) {
                val x = tx * TILE; val y = ty * TILE
                val box = RectF(x - 2f, y - 2f, minOf(x + TILE, ow) + 2f, minOf(y + TILE, oh) + 2f); inv.mapRect(box); box.inset(-12f, -12f)
                if (!box.intersect(0f, 0f, w, h)) continue
                var smp = 1; while (box.width() / smp > 4000 || box.height() / smp > 4000) smp *= 2
                val patch = if (reg != null) reg.read(box, smp, false) else { val q = Rect(); box.roundOut(q); q.intersect(0, 0, whole!!.width, whole.height); Regions.Patch(Bitmap.createBitmap(whole, q.left, q.top, q.width(), q.height()), Matrix().apply { setTranslate(q.left.toFloat(), q.top.toFloat()) }) }
                patch ?: continue
                sh.input(BitmapShader(patch.bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { filterMode = BitmapShader.FILTER_MODE_LINEAR; setLocalMatrix(patch.toImage) }, scaled(softBmp, w, h))
                sh.params(s, maxOf(1f, maxOf(w, h) / 3000f), w / softBmp.width * .5f)
                val rc = node.beginRecording()
                rc.drawColor(Color.TRANSPARENT, BlendMode.CLEAR)
                rc.translate(-x.toFloat(), -y.toFloat())
                rc.save(); rc.concat(m); rc.drawRect(0f, 0f, w, h, sh.paint); strokes(rc, s.strokes); rc.restore()
                vignette(rc, RectF(0f, 0f, ow.toFloat(), oh.toFloat()), s.v[Adj.VIGNETTE])
                node.endRecording()
                val st = hr.createRenderRequest().setWaitForPresent(true).syncAndDraw()
                check(st and (HardwareRenderer.SYNC_LOST_SURFACE_REWARD_IF_FOUND or HardwareRenderer.SYNC_CONTEXT_IS_STOPPED) == 0) { "GPU render failed" }
                val im = reader.acquireNextImage() ?: error("no frame")
                im.use { i -> i.fence.awaitForever(); i.hardwareBuffer!!.use { hb -> val t = Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB))!!; val sw = t.copy(Bitmap.Config.ARGB_8888, false); oc.drawBitmap(sw, x.toFloat(), y.toFloat(), null); sw.recycle(); t.recycle() } }
                patch.bmp.recycle()
                progress((ty * nx + tx + 1f) / (nx * ny))
            }
        } finally { hr.destroy(); node.discardDisplayList(); reader.close(); reg?.close(); softBmp.recycle(); whole?.recycle() }
        small.gainmap?.let { g -> runCatching { out.gainmap = gain(g, w, h, m, ow, oh) } }
        return out
    }

    /** Ultra HDR photos carry a second image with extra brightness. It gets the same crop and rotation. */
    private fun gain(g: Gainmap, w: Float, h: Float, m: Matrix, ow: Int, oh: Int): Gainmap {
        val src = g.gainmapContents.let { if (it.config == Bitmap.Config.HARDWARE) it.copy(Bitmap.Config.ARGB_8888, false) else it }
        val d = 4; val o = Bitmap.createBitmap(maxOf(1, ow / d), maxOf(1, oh / d), if (src.config == Bitmap.Config.ALPHA_8) Bitmap.Config.ALPHA_8 else Bitmap.Config.ARGB_8888)
        // Gain map pixels to image pixels, then through the edit, then down to the new map's size.
        val c = Canvas(o); val mm = Matrix().apply { setScale(w / src.width, h / src.height); postConcat(m); postScale(o.width / ow.toFloat(), o.height / oh.toFloat()) }
        c.concat(mm); c.drawBitmap(src, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        return Gainmap(o).apply {
            g.ratioMin.let { setRatioMin(it[0], it[1], it[2]) }; g.ratioMax.let { setRatioMax(it[0], it[1], it[2]) }; g.gamma.let { setGamma(it[0], it[1], it[2]) }
            g.epsilonSdr.let { setEpsilonSdr(it[0], it[1], it[2]) }; g.epsilonHdr.let { setEpsilonHdr(it[0], it[1], it[2]) }
            displayRatioForFullHdr = g.displayRatioForFullHdr; minDisplayRatioForHdrTransition = g.minDisplayRatioForHdrTransition
        }
    }

    private val TAGS = listOf(ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_METERING_MODE, ExifInterface.TAG_EXPOSURE_PROGRAM, ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_SHUTTER_SPEED_VALUE, ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT, ExifInterface.TAG_USER_COMMENT, ExifInterface.TAG_IMAGE_DESCRIPTION, ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF, ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_GPS_IMG_DIRECTION, ExifInterface.TAG_GPS_IMG_DIRECTION_REF)

    fun file(c: Context, src: Uri, s: EditState, mime: String, takenMs: Long, progress: (Float) -> Unit): File {
        val b = full(c, src, s, progress)
        val f = File(c.cacheDir, "export.tmp")
        f.outputStream().use { o -> check(b.compress(when (mime) { "image/png" -> Bitmap.CompressFormat.PNG; "image/webp" -> Bitmap.CompressFormat.WEBP_LOSSY; else -> Bitmap.CompressFormat.JPEG }, 95, o)) }
        b.gainmap?.gainmapContents?.recycle(); b.recycle()
        runCatching {
            val from = Edits.open(c, src).use { ExifInterface(it) }; val to = ExifInterface(f)
            for (t in TAGS) from.getAttribute(t)?.let { to.setAttribute(t, it) }
            // Screenshots and received pictures carry no date of their own: keep the one the library showed.
            if (from.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) == null) {
                val day = from.getAttribute(ExifInterface.TAG_DATETIME)
                    ?: if (takenMs > 0) java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(takenMs)) else null
                day?.let { to.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, it) }
            }
            // Without a time zone Android guesses the capture time from the file's new date and the photo would move. Pin it.
            val shot = to.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            if (shot != null && to.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL) == null) runCatching {
                val at = java.time.LocalDateTime.parse(shot, java.time.format.DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")).atZone(java.time.ZoneId.systemDefault())
                val off = at.offset.id.let { if (it == "Z") "+00:00" else it }
                to.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, off); to.setAttribute(ExifInterface.TAG_OFFSET_TIME, off)
            }
            to.setAttribute(ExifInterface.TAG_ORIENTATION, "1"); to.setAttribute(ExifInterface.TAG_SOFTWARE, "Lumen")
            to.saveAttributes()
        }
        return f
    }
}
