package app.lumen.gallery

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.*
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.view.*
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedDispatcher
import java.util.concurrent.Executors

/** One full-screen page. Pages are plain views on a stack inside the only activity. */
abstract class Screen(val a: MainActivity) : GlassHost(a) {
    var safeTop = a.insetTop; var safeBottom = a.insetBottom
    /** Lets a screen handle Back itself, for example to leave selection mode. */
    open fun back() = false
    open fun data() {}
    open fun insets() {}
    open fun shown() {}
    open fun gone() {}
    open val slides = true
    /** Dark status bar icons, for screens that follow the light theme. */
    open val lightBars get() = !Ui.dark
    /** Behind the screen lock: closed when the app leaves the screen, and never shown in the app switcher. */
    open val locked = false
    fun close() = a.pop(this)
}

class MainActivity : Activity() {
    lateinit var root: FrameLayout
    var insetTop = 0; var insetBottom = 0
    var media = Media.EMPTY; private set
    val stack = ArrayList<Screen>()
    val main = Handler(Looper.getMainLooper())
    /** Library queries and file work. The thread ends when it has nothing to do. */
    val io = java.util.concurrent.ThreadPoolExecutor(1, 1, 5, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue()).apply { allowCoreThreadTimeOut(true) }
    private val dates = java.util.concurrent.ThreadPoolExecutor(1, 1, 2, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue()).apply { allowCoreThreadTimeOut(true) }
    var picking = false; private set
    private var results = HashMap<Int, (Int) -> Unit>(); private var nextCode = 10
    private var loadedGen = -1L
    private var started = false
    private var pendingEdit: Uri? = null

    private val observer = object : ContentObserver(main) {
        override fun onChange(self: Boolean) { main.removeCallbacks(refresh); main.postDelayed(refresh, 350) }
    }
    private val refresh = Runnable { reload() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Store.init(this); RealDates.init(this); Ui.init(this); Thumbs.init(this)
        window.setDecorFitsSystemWindows(false)
        window.isNavigationBarContrastEnforced = false
        root = FrameLayout(this)
        root.setOnApplyWindowInsetsListener { _, i ->
            val s = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            if (s.top != insetTop || s.bottom != insetBottom) {
                insetTop = s.top; insetBottom = s.bottom
                stack.forEach { it.safeTop = s.top; it.safeBottom = s.bottom; it.insets() }
            }
            i
        }
        setContentView(root)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, object : OnBackAnimationCallback {
            private var sliding: Screen? = null
            override fun onBackStarted(e: BackEvent) { sliding = stack.lastOrNull()?.takeIf { stack.size > 1 && it.slides && !hasPopup(it) } }
            override fun onBackProgressed(e: BackEvent) { sliding?.let { it.translationX = root.width * .28f * e.progress; under(it)?.translationX = -root.width * .3f * (1 - e.progress * .28f) } }
            override fun onBackCancelled() { sliding?.let { it.animate().translationX(0f).setDuration(200).start(); under(it)?.translationX = 0f }; sliding = null }
            override fun onBackInvoked() { sliding = null; goBack() }
        })
        picking = intent.action == Intent.ACTION_PICK
        val editUri = if (intent.action == Intent.ACTION_EDIT) intent.data else null
        pendingEdit = editUri
        val viewUri = intent.data?.takeIf { intent.action == Intent.ACTION_VIEW || intent.action == "com.android.camera.action.REVIEW" }
        when {
            editUri != null && !allowed() -> push(Welcome(this), false)
            editUri != null -> begin()
            viewUri != null -> openExternal(viewUri, intent.type)
            allowed() -> begin()
            else -> push(Welcome(this), false)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent)
        val editUri = if (intent.action == Intent.ACTION_EDIT) intent.data else null
        if (editUri != null) {
            if (allowed()) openEditExternal(editUri) else { pendingEdit = editUri; push(Welcome(this), false) }
        }
    }

    /** The system screenshot preview (and other apps) send ACTION_EDIT: open the photo straight in the editor. */
    private fun openEditExternal(uri: Uri) {
        pendingEdit = null
        val id = if (uri.authority == MediaStore.AUTHORITY) runCatching { android.content.ContentUris.parseId(uri) }.getOrDefault(-1L) else -1L
        push(Editor(this, uri, id) { reload(true); finish() }, false)
    }

    private fun hasPopup(s: Screen) = (0 until s.childCount).any { s.getChildAt(it).getTag(0x7f00aaaa) == true }
    private fun under(s: Screen) = stack.getOrNull(stack.indexOf(s) - 1)

    fun allowed() = checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
        checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED || partial()
    fun partial() = checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED &&
        checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED

    fun askMedia() = requestPermissions(arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED, Manifest.permission.ACCESS_MEDIA_LOCATION), 1)

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        if (!allowed()) { (stack.lastOrNull() as? Welcome)?.denied(); return }
        if (stack.lastOrNull() is Welcome) { root.removeAllViews(); stack.clear() }
        loadedGen = -1
        if (started) reload() else begin()
        if (!MediaStore.canManageMedia(this) && !Store.prefs.getBoolean("askedManage", false)) {
            Store.prefs.edit().putBoolean("askedManage", true).apply()
            stack.last().let { Popup.alert(it, "Skip the confirmations?", "Android asks you to confirm every delete, favourite and edit. Allow media management to turn those prompts off for Lumen.", "Allow") { askManage() } }
        }
    }

    fun askManage() { runCatching { startActivity(Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:$packageName"))) } }

    private fun begin() {
        started = true
        val home = Home(this)
        // Draw the last known library at once; the real query follows in the background.
        media = Media.cached(this) ?: Media.EMPTY
        push(home, false)
        home.data()
        if (picking) Popup.toast(home, "Choose a photo")
        contentResolver.registerContentObserver(MediaStore.Files.getContentUri("external"), true, observer)
        reload()
        pendingEdit?.let { openEditExternal(it) }
    }

    private fun openExternal(uri: Uri, type: String?) {
        val id = if (uri.authority == MediaStore.AUTHORITY) runCatching { android.content.ContentUris.parseId(uri) }.getOrDefault(-1) else -1
        if (allowed() && id > 0) {
            // Opened from the camera or a file manager: load the library so that swiping works as usual.
            begin()
            io.execute {
                val m = Media.query(this) ?: return@execute
                main.post { apply(m); val i = m.all.indexOf(id); if (i >= 0) push(Viewer(this, m.all, i, null), false) }
            }
            return
        }
        val m = Media(1, listOf(Folder(0, "")))
        m.external = uri
        m.ids[0] = -1
        if ((type ?: contentResolver.getType(uri) ?: "").startsWith("video")) m.flags[0] = Media.VIDEO.toByte()
        push(Viewer(this, m.all, 0, null), false)
    }

    fun reload(force: Boolean = false) {
        if (!started) return
        io.execute {
            val gen = runCatching { MediaStore.getGeneration(this, MediaStore.VOLUME_EXTERNAL_PRIMARY) }.getOrDefault(0)
            if (gen == loadedGen && !force) return@execute
            val m = Media.query(this) ?: return@execute
            loadedGen = gen
            dates.execute { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); if (RealDates.fill(this)) reload(true) }
            if (m.same(media)) return@execute
            m.save(this)
            main.post { apply(m) }
        }
    }

    private fun apply(m: Media) { media = m; Thumbs.retryFailed(); stack.toList().forEach { it.data() } }

    override fun onStart() { super.onStart(); reload(); stack.lastOrNull()?.shown() }
    override fun onStop() {
        stack.toList().forEach { it.gone() }
        val i = stack.indexOfFirst { it.locked }
        if (i > 0 && !isChangingConfigurations) {
            while (stack.size > i) { val s = stack.removeAt(stack.size - 1); s.gone(); root.removeView(s) }
            stack.last().let { it.animate().cancel(); it.visibility = View.VISIBLE; it.translationX = 0f }
            bars()
        }
        Thumbs.trim(false); super.onStop()
    }
    override fun onTrimMemory(level: Int) { super.onTrimMemory(level); if (level >= TRIM_MEMORY_BACKGROUND) Thumbs.trim(true) }
    override fun onDestroy() { runCatching { contentResolver.unregisterContentObserver(observer) }; super.onDestroy() }

    override fun onConfigurationChanged(c: Configuration) { super.onConfigurationChanged(c); Ui.density = resources.displayMetrics.density }

    // ---- navigation ----

    private fun bars() {
        if (stack.any { it.locked }) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val m = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (stack.lastOrNull()?.lightBars != false) m else 0, m)
    }

    fun push(s: Screen, animate: Boolean = true) {
        val below = stack.lastOrNull()
        stack.add(s)
        root.addView(s, FrameLayout.LayoutParams(MATCH, MATCH))
        s.insets(); bars()
        if (!animate || !s.slides || below == null) { s.shown(); return }
        s.translationX = root.width.toFloat()
        s.animate().translationX(0f).setDuration(380).setInterpolator(Ui.ease).withEndAction { if (stack.lastOrNull() === s) below.visibility = View.INVISIBLE }.start()
        below.animate().translationX(-root.width * .3f).setDuration(380).setInterpolator(Ui.ease).start()
        s.shown()
    }

    fun pop(s: Screen) {
        val i = stack.indexOf(s)
        if (i < 0) return
        if (i == 0) { finish(); return }
        stack.removeAt(i)
        s.gone(); bars()
        val below = stack[i - 1]
        below.visibility = View.VISIBLE
        if (!s.slides) { root.removeView(s); below.translationX = 0f; below.shown(); return }
        if (below.translationX == 0f) below.translationX = -root.width * .3f
        below.animate().translationX(0f).setDuration(300).setInterpolator(Ui.ease).start()
        s.animate().translationX(root.width.toFloat()).setDuration(300).setInterpolator(Ui.ease).withEndAction { root.removeView(s) }.start()
        below.shown()
    }

    fun goBack() {
        val s = stack.lastOrNull() ?: return finish()
        if (Popup.dismiss(s) || s.back()) return
        if (stack.size == 1) { if (picking || !started) finish() else moveTaskToBack(true) } else pop(s)
    }

    // ---- actions on media ----

    fun launch(pi: PendingIntent, done: (Boolean) -> Unit) {
        val code = nextCode++
        results[code] = { done(it == RESULT_OK) }
        runCatching { startIntentSenderForResult(pi.intentSender, code, null, 0, 0, 0) }.onFailure { results.remove(code); done(false) }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) { results.remove(code)?.invoke(result) }

    private fun top() = stack.last()

    /** The system accepts at most 2,000 items in one request, so larger selections go in parts. */
    private fun batch(uris: List<Uri>, make: (List<Uri>) -> PendingIntent, done: () -> Unit) {
        if (uris.isEmpty()) return done()
        launch(make(uris.take(1500))) { ok -> if (ok) { reload(true); batch(uris.drop(1500), make, done) } }
    }

    fun trash(uris: List<Uri>, done: () -> Unit = {}) = batch(uris, { MediaStore.createTrashRequest(contentResolver, it, true) }, done)
    fun restore(uris: List<Uri>, done: () -> Unit) = batch(uris, { MediaStore.createTrashRequest(contentResolver, it, false) }, done)
    fun erase(uris: List<Uri>, done: () -> Unit) = batch(uris, { MediaStore.createDeleteRequest(contentResolver, it) }) {
        uris.forEach { u -> Edits.forget(this, android.content.ContentUris.parseId(u)) }; done()
    }
    fun favourite(uris: List<Uri>, on: Boolean, done: () -> Unit = {}) = batch(uris, { MediaStore.createFavoriteRequest(contentResolver, it, on) }, done)

    fun confirmTrash(uris: List<Uri>, done: () -> Unit = {}) {
        // With media management allowed Android shows no dialog of its own, so this is the only question asked.
        if (!MediaStore.canManageMedia(this)) return trash(uris, done)
        val n = uris.size
        Popup.alert(top(), if (n == 1) "Delete this item?" else "Delete $n items?", "You can get ${if (n == 1) "it" else "them"} back from Recently Deleted for 30 days.", "Delete", red = true) { trash(uris, done) }
    }

    fun hide(ids: Collection<Long>, on: Boolean) {
        if (on) Store.hidden.addAll(ids) else Store.hidden.removeAll(ids.toSet())
        Store.save(); reload(true)
        Popup.toast(top(), if (on) "Hidden in Lumen" else "Visible again")
    }

    fun share(uris: ArrayList<Uri>, video: Boolean = false) {
        if (uris.isEmpty()) return
        val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0]) else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        i.type = if (uris.size == 1) contentResolver.getType(uris[0]) ?: "image/*" else if (video) "*/*" else "image/*"
        i.clipData = ClipData.newRawUri(null, uris[0]).apply { for (k in 1 until uris.size) addItem(ClipData.Item(uris[k])) }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(i, null)) }
    }

    fun copy(uri: Uri) { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newUri(contentResolver, "Photo", uri)); Popup.toast(top(), "Copied") }

    fun wallpaper(uri: Uri) { runCatching { startActivity(Intent.createChooser(Intent(Intent.ACTION_ATTACH_DATA).setDataAndType(uri, "image/*").putExtra("mimeType", "image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null)) } }

    fun duplicate(uri: Uri, video: Boolean) = io.execute {
        val ok = runCatching { Edits.copy(this, uri, video) }.isSuccess
        main.post { Popup.toast(top(), if (ok) "Duplicated" else "Could not duplicate"); reload(true) }
    }

    fun picked(uri: Uri) { setResult(RESULT_OK, Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); finish() }

    fun addToAlbum(ids: Collection<Long>, done: () -> Unit = {}) {
        val s = top()
        val new = MenuItem("New Album…", R.drawable.i_plus) {
            Popup.alert(s, "New Album", "Photos stay where they are. An album only points to them.", "Create", input = "Title") { n ->
                if (n.isNotEmpty()) { Store.albums.add(Store.Album(n, LinkedHashSet(ids))); Store.save(); s.data(); Popup.toast(s, "Added to $n"); done() }
            }
        }
        Popup.menu(s, Rect(s.width / 2 - 1, s.height - dp(90), s.width / 2, s.height - dp(80)), Store.albums.map { al ->
            MenuItem(al.name, R.drawable.i_collections) { al.ids.addAll(ids); Store.save(); Popup.toast(s, "Added to ${al.name}"); done() }
        } + new)
    }

    /** Runs [ok] after fingerprint or screen lock. A phone with no lock at all goes straight in. */
    fun unlock(title: String, ok: () -> Unit) {
        val kinds = BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        if (!getSystemService(android.app.KeyguardManager::class.java).isDeviceSecure) return ok()
        BiometricPrompt.Builder(this).setTitle(title).setAllowedAuthenticators(kinds).build()
            .authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) = ok()
            })
    }
}

class Welcome(a: MainActivity) : Screen(a) {
    override val slides = false
    private val note = a.text("Lumen has no internet access. Your photos never leave this phone.", 16f, Ui.label2).apply { gravity = Gravity.CENTER; setLineSpacing(dp(4f), 1f) }
    private var refused = false

    init {
        addView(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(36), 0, dp(36), 0)
            addView(a.icon(R.mipmap.ic_launcher, pad = 0).apply { clearColorFilter() }, llp(dp(104), dp(104)))
            addView(a.text("Welcome to Lumen", 30f, face = Ui.bold), llp(WRAP, WRAP, t = dp(24)))
            addView(note, llp(MATCH, WRAP, t = dp(12)))
            addView(a.text("Allow Photo Access", 17f, Color.WHITE, Ui.medium).apply {
                gravity = Gravity.CENTER; background = rounded(Ui.accent, dp(27f)); isClickable = true
                onTap { if (refused) a.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.packageName}"))) else a.askMedia() }
            }, llp(MATCH, dp(54), t = dp(44)))
        }, lp(MATCH, MATCH))
    }

    fun denied() { refused = true; note.text = "Lumen needs access to your photos to show them. Allow Photos and videos in Android's settings, then come back." }
    override fun shown() { if (refused && a.allowed()) a.onRequestPermissionsResult(1, emptyArray(), IntArray(0)) }
}
