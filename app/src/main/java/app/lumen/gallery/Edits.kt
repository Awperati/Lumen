package app.lumen.gallery

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.net.Uri
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class Stroke(val color: Int, val width: Float, val marker: Boolean, val pts: ArrayList<Float>) {
    /** Built once per stroke; quadratic segments through the midpoints keep the line smooth. */
    var path = Path(); private set
    fun build() {
        path = Path()
        if (pts.size < 2) return
        path.moveTo(pts[0], pts[1])
        if (pts.size == 2) { path.lineTo(pts[0] + .1f, pts[1]); return }
        var i = 2
        while (i < pts.size) { val x0 = pts[i - 2]; val y0 = pts[i - 1]; path.quadTo(x0, y0, (x0 + pts[i]) / 2, (y0 + pts[i + 1]) / 2); i += 2 }
        path.lineTo(pts[pts.size - 2], pts[pts.size - 1])
    }
}

/** Every decision made in the editor. The photo itself is never touched until it is exported. */
class EditState {
    val v = FloatArray(16)
    var filter = 0; var filterAmt = 1f
    var rot = 0; var flip = false; var angle = 0f; var kx = 0f; var ky = 0f
    /** Wanted crop around the image centre, in image pixels. Null means as large as possible. */
    var crop: RectF? = null
    var aspect = 0f
    var strokes: List<Stroke> = emptyList()

    fun copy() = EditState().also { o -> v.copyInto(o.v); o.filter = filter; o.filterAmt = filterAmt; o.rot = rot; o.flip = flip; o.angle = angle; o.kx = kx; o.ky = ky; o.crop = crop?.let { RectF(it) }; o.aspect = aspect; o.strokes = strokes }
    fun plainGeometry() = rot == 0 && !flip && angle == 0f && kx == 0f && ky == 0f && crop == null
    fun untouched() = v.all { it == 0f } && filter == 0 && plainGeometry() && strokes.isEmpty()
    fun same(o: EditState) = json().toString() == o.json().toString()

    fun json(): JSONObject = JSONObject().put("v", JSONArray(v.map { it.toDouble() })).put("f", filter).put("fa", filterAmt.toDouble()).put("r", rot).put("fl", flip).put("a", angle.toDouble()).put("kx", kx.toDouble()).put("ky", ky.toDouble()).put("as", aspect.toDouble())
        .apply {
            crop?.let { put("c", JSONArray(listOf(it.left.toDouble(), it.top.toDouble(), it.right.toDouble(), it.bottom.toDouble()))) }
            put("s", JSONArray().apply { strokes.forEach { s -> put(JSONObject().put("c", s.color).put("w", s.width.toDouble()).put("m", s.marker).put("p", JSONArray(s.pts.map { it.toDouble() }))) } })
        }

    companion object {
        fun from(o: JSONObject) = EditState().apply {
            val a = o.getJSONArray("v"); for (i in 0 until minOf(16, a.length())) v[i] = a.getDouble(i).toFloat()
            filter = o.getInt("f"); filterAmt = o.getDouble("fa").toFloat(); rot = o.getInt("r"); flip = o.getBoolean("fl"); angle = o.getDouble("a").toFloat(); kx = o.getDouble("kx").toFloat(); ky = o.getDouble("ky").toFloat(); aspect = o.optDouble("as", 0.0).toFloat()
            o.optJSONArray("c")?.let { crop = RectF(it.getDouble(0).toFloat(), it.getDouble(1).toFloat(), it.getDouble(2).toFloat(), it.getDouble(3).toFloat()) }
            val s = o.getJSONArray("s"); strokes = List(s.length()) { i -> val q = s.getJSONObject(i); val p = q.getJSONArray("p"); Stroke(q.getInt("c"), q.getDouble("w").toFloat(), q.getBoolean("m"), ArrayList<Float>().apply { for (k in 0 until p.length()) add(p.getDouble(k).toFloat()) }).apply { build() } }
        }
    }
}

/** Crop, rotation and perspective. "Stage" space is the transformed image, centred on zero, in image pixels. */
class Geometry(val w: Float, val h: Float) {
    fun toStage(s: EditState) = Matrix().apply {
        setTranslate(-w / 2, -h / 2)
        if (s.flip) postScale(-1f, 1f)
        postRotate(90f * s.rot)
        if (s.kx != 0f || s.ky != 0f) { val k = .7f / maxOf(w, h); postConcat(Matrix().apply { setValues(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, s.kx * k, s.ky * k, 1f)) }) }
        postRotate(s.angle)
    }

    fun full(s: EditState): RectF { val t = s.rot % 2 != 0; val a = (if (t) h else w) / 2; val b = (if (t) w else h) / 2; return RectF(-a, -b, a, b) }

    fun fits(s: EditState, r: RectF, inv: Matrix = Matrix().also { toStage(s).invert(it) }): Boolean {
        val p = floatArrayOf(r.left, r.top, r.right, r.top, r.right, r.bottom, r.left, r.bottom)
        inv.mapPoints(p); val e = 1f
        for (i in 0 until 4) if (p[i * 2] < -e || p[i * 2] > w + e || p[i * 2 + 1] < -e || p[i * 2 + 1] > h + e) return false
        return true
    }

    /** The wanted crop, shrunk just enough that no empty corner shows. */
    fun crop(s: EditState): RectF {
        val want = s.crop ?: full(s)
        val inv = Matrix().also { toStage(s).invert(it) }
        if (fits(s, want, inv)) return want
        val r = RectF()
        for (c in 0..4) {
            val k = 1f - c / 4f; val cx = want.centerX() * k; val cy = want.centerY() * k
            fun at(z: Float) { r.set(cx - want.width() / 2 * z, cy - want.height() / 2 * z, cx + want.width() / 2 * z, cy + want.height() / 2 * z) }
            at(.05f); if (!fits(s, r, inv)) continue
            var lo = .05f; var hi = 1f
            repeat(18) { val m = (lo + hi) / 2; at(m); if (fits(s, r, inv)) lo = m else hi = m }
            at(lo); return r
        }
        return want
    }
}

/** Saved edits. The first edit keeps a private copy of the original, so it can always be reverted or changed later. */
object Edits {
    private fun dir(c: Context) = File(c.filesDir, "originals").apply { mkdirs() }
    private fun orig(c: Context, id: Long) = File(dir(c), "$id")
    private fun note(c: Context, id: Long) = File(dir(c), "$id.json")

    /** Asks for the unredacted file, so that location data survives an edit. */
    fun original(u: Uri): Uri = if (u.authority == MediaStore.AUTHORITY) MediaStore.setRequireOriginal(u) else u
    fun open(c: Context, u: Uri) = (try { c.contentResolver.openInputStream(original(u)) } catch (e: SecurityException) { null } catch (e: UnsupportedOperationException) { null }) ?: c.contentResolver.openInputStream(u)!!

    private fun name(c: Context, u: Uri) = c.contentResolver.query(u, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: ""
    private fun length(c: Context, u: Uri) = c.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize } ?: -1

    /** The stored edit, but only if the file is still the one this app wrote. Media ids can be reused. */
    fun load(c: Context, id: Long, u: Uri): EditState? = runCatching {
        if (id < 0 || !note(c, id).exists() || !orig(c, id).exists()) return null
        val o = JSONObject(note(c, id).readText())
        if (o.getString("name") != name(c, u)) return null
        if (!o.getBoolean("writing") && o.getLong("size") != length(c, u)) return null
        EditState.from(o.getJSONObject("state"))
    }.getOrNull()

    fun has(c: Context, id: Long, u: Uri) = load(c, id, u) != null
    fun source(c: Context, id: Long, u: Uri): Uri = if (has(c, id, u)) Uri.fromFile(orig(c, id)) else u
    fun forget(c: Context, id: Long) { orig(c, id).delete(); note(c, id).delete() }

    private fun put(c: Context, f: File, u: Uri) = c.contentResolver.openOutputStream(u, "rwt")!!.use { o -> f.inputStream().use { it.copyTo(o, 1 shl 16) } }

    /** Puts [file] in place of the photo. Order matters: the original is safely on disk before anything is overwritten. */
    fun replace(c: Context, u: Uri, id: Long, file: File, s: EditState) {
        val old = has(c, id, u)
        if (!old) {
            val tmp = File(dir(c), "$id.tmp")
            FileOutputStream(tmp).use { o -> open(c, u).use { it.copyTo(o, 1 shl 16) }; o.fd.sync() }
            check(tmp.length() > 0 && tmp.renameTo(orig(c, id)))
        }
        fun mark(writing: Boolean) {
            val t = File(dir(c), "$id.json.tmp")
            FileOutputStream(t).use { it.write(JSONObject().put("name", name(c, u)).put("size", file.length()).put("writing", writing).put("state", s.json()).toString().toByteArray()); it.fd.sync() }
            check(t.renameTo(note(c, id)))
        }
        mark(true); put(c, file, u); mark(false)
    }

    fun revert(c: Context, u: Uri, id: Long) {
        check(has(c, id, u))
        put(c, orig(c, id), u)
        check(length(c, u) == orig(c, id).length())
        forget(c, id)
    }

    /** Writes a new item next to [near]. */
    fun insert(c: Context, near: Uri, video: Boolean, mime: String, tag: String, write: (Uri) -> Unit): Uri {
        var base = "Photo"; var path: String? = null; var taken = 0L
        runCatching { c.contentResolver.query(near, arrayOf("_display_name", "relative_path", "datetaken"), null, null)?.use { if (it.moveToFirst()) { base = it.getString(0)?.substringBeforeLast('.') ?: base; path = it.getString(1); taken = it.getLong(2) } } }
        if (path?.let { it.startsWith("DCIM") || it.startsWith("Pictures") || (video && it.startsWith("Movies")) } != true) path = if (video) "Movies/Lumen/" else "Pictures/Lumen/"
        val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: if (video) "mp4" else "jpg"
        val vals = ContentValues().apply { put("_display_name", "$base$tag.$ext"); put("mime_type", mime); put("relative_path", path); put("is_pending", 1); if (taken > 0) put("datetaken", taken) }
        val u = c.contentResolver.insert(if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, vals)!!
        try { write(u); c.contentResolver.update(u, ContentValues().apply { put("is_pending", 0) }, null, null) } catch (e: Throwable) { c.contentResolver.delete(u, null, null); throw e }
        return u
    }

    fun copy(c: Context, u: Uri, video: Boolean) = insert(c, u, video, c.contentResolver.getType(u) ?: "image/jpeg", " copy") { o -> c.contentResolver.openOutputStream(o, "w")!!.use { out -> open(c, u).use { it.copyTo(out, 1 shl 16) } } }
    fun saveNew(c: Context, u: Uri, f: File, mime: String) = insert(c, u, false, mime, " edited") { put(c, f, it) }

    /** Exact copies only: same dimensions and size first, then the same content. */
    fun duplicates(c: Context, m: Media): Media.Set {
        val groups = HashMap<Long, ArrayList<Int>>()
        for (i in 0 until m.size) groups.getOrPut(((m.kb[i].toLong() shl 32) xor (m.w[i].toLong() shl 16) xor m.h[i].toLong() xor (m.dur[i].toLong() shl 8))) { ArrayList() }.add(i)
        val out = ArrayList<List<Int>>()
        val buf = ByteArray(1 shl 16)
        for (g in groups.values) if (g.size > 1) {
            g.groupBy { i -> runCatching { val md = java.security.MessageDigest.getInstance("SHA-256"); c.contentResolver.openInputStream(Media.uri(m.ids[i], m.flags[i].toInt() and Media.VIDEO != 0))!!.use { s -> while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) } }; String(md.digest(), Charsets.ISO_8859_1) }.getOrDefault("$i") }
                .values.filter { it.size > 1 }.forEach { out.add(it) }
        }
        return Media.Set(m, out.sortedBy { it[0] }.flatten().toIntArray())
    }
}
