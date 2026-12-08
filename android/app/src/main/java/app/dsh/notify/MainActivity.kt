package app.dsh.notify

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.ValueCallback
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.app.Activity
import android.provider.Settings as AndroidSettings
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var progress: ProgressBar

    private val settings by lazy { Settings(this) }
    private val notifier by lazy { Notifier(this) }
    private val downloader by lazy { Downloader(this) }

    private var pageLoaded = false
    private var pluginReady = false
    private var loadError: String? = null
    private var pendingSession: String? = null
    private var pendingLocalUrl: String? = null
    private var overlay: View? = null
    private var overlayRebuild: ((String?) -> Unit)? = null
    private var gearStatus: TextView? = null
    private var gearDot: View? = null
    private var gearButton: ImageButton? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    private val versionName: String by lazy {
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "unknown"
    }

    private val debugBuild: Boolean
        get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readDebugExtras(intent)
        buildUi()
        applyInsets()
        applyBars()
        applyChrome()
        setupWebView()
        Notifier.ensureChannels(this)

        if (settings.baseUrl == null) {
            showSetupPanel()
        } else {
            connect(settings.baseUrl!!)
        }
        val session = intent.getStringExtra("dsh_session")
        if (session != null) focusSession(session)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != FILE_CHOOSER_REQUEST) return
        val callback = fileChooserCallback
        fileChooserCallback = null
        if (callback == null) return
        callback.onReceiveValue(if (resultCode == RESULT_OK) pickedFiles(data) else null)
    }

    private fun pickedFiles(data: Intent?): Array<Uri>? {
        data ?: return null
        val clip = data.clipData
        if (clip != null) {
            val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            return uris.takeIf { it.isNotEmpty() }?.toTypedArray()
        }
        return data.data?.let { arrayOf(it) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The activity stays alive (configChanges includes uiMode) so the WebView keeps the page;
        // re-apply the theme so text fields and buttons created afterwards use the new palette.
        setTheme(R.style.AppTheme)
        applyBars()
        applyChrome()
        updateStatus()
        val rebuild = overlayRebuild ?: return
        if (overlay == null) return
        val typed = overlayInput()
        hideOverlay()
        rebuild(typed)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val session = intent.getStringExtra("dsh_session") ?: return
        focusSession(session)
    }

    override fun onResume() {
        super.onResume()
        AppVisibility.onActivityResumed()
        updateStatus()
        val base = settings.baseUrl ?: return
        if (loadError == getString(R.string.error_local_network) && localNetworkGranted()) {
            hideOverlay()
            connect(base)
        }
    }

    override fun onPause() {
        AppVisibility.onActivityPaused()
        super.onPause()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != LOCAL_NETWORK_REQUEST) return
        val target = pendingLocalUrl
        pendingLocalUrl = null
        val localIndex = permissions.indexOf(Manifest.permission.ACCESS_LOCAL_NETWORK)
        val localGranted = localIndex < 0 || grantResults.getOrNull(localIndex) == PackageManager.PERMISSION_GRANTED
        if (!localGranted) {
            loadError = getString(R.string.error_local_network)
            updateStatus()
            showErrorPanel(loadError!!, offerAppSettings = true)
            return
        }
        val page = target ?: settings.baseUrl ?: return
        hideOverlay()
        loadError = null
        loadPage(page)
    }

    @Deprecated("Keeps the WebView alive; Android 13+ still routes the legacy callback.")
    override fun onBackPressed() {
        if (overlay != null) {
            hideOverlay()
            return
        }
        moveTaskToBack(true)
    }

    /** Called by the bridge when the notifier plugin reports that it is running. */
    fun onPluginReady() {
        pluginReady = true
        updateStatus()
    }

    /** Called by the bridge when the page starts saving a blob: download. */
    fun beginDownload(name: String, mimeType: String): String = downloader.begin(name, mimeType)

    fun appendDownload(id: String, base64: String): Boolean = downloader.chunk(id, base64)

    fun endDownload(id: String): Boolean = downloader.finish(id)

    fun cancelDownload(id: String) {
        downloader.cancel(id)
    }

    fun failDownload(name: String) {
        downloader.failed(name)
    }

    fun downloadFromUrl(url: String, contentDisposition: String, mimeType: String) {
        downloader.saveUrl(
            url,
            contentDisposition.ifBlank { null },
            mimeType.ifBlank { null },
            CookieManager.getInstance().getCookie(url),
        )
    }

    /** Called by the bridge for every notification request from the plugin. */
    fun deliverNotification(kind: String, sessionId: String, title: String) {
        if (sessionId.isBlank()) return
        notifier.onNotify(kind, sessionId, title)
    }

    private fun applyBars() {
        window.statusBarColor = getColor(R.color.surface)
        window.navigationBarColor = getColor(R.color.surface)
        if (Build.VERSION.SDK_INT >= 30) {
            val controller = window.insetsController ?: return
            val masks = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val appearance = if (isNight()) 0 else masks
            controller.setSystemBarsAppearance(appearance, masks)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (isNight()) {
                0
            } else {
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        }
    }

    private fun applyChrome() {
        root.setBackgroundColor(getColor(R.color.surface))
        web.setBackgroundColor(getColor(R.color.surface))
        progress.progressTintList = ColorStateList.valueOf(getColor(R.color.accent))
        gearButton?.let { gear ->
            gear.background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(getColor(R.color.gear_bg))
            }
            gear.imageTintList = ColorStateList.valueOf(getColor(R.color.ink))
        }
    }

    private fun isNight(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** Lets the gear be dragged out of the page's own controls; a short tap still opens the panel. */
    private fun enableDrag(handle: View, container: View) {
        var downX = 0f
        var downY = 0f
        var startTop = 0
        var startEnd = 0
        var moved = false
        handle.setOnTouchListener { view, event ->
            val lp = container.layoutParams as? FrameLayout.LayoutParams
                ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startTop = lp.topMargin
                    startEnd = lp.rightMargin
                    moved = false
                    view.alpha = 1f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!moved && (abs(dx) > dp(8) || abs(dy) > dp(8))) moved = true
                    if (moved) {
                        val maxTop = (root.height - root.paddingTop - root.paddingBottom - container.height).coerceAtLeast(0)
                        val maxEnd = (root.width - container.width).coerceAtLeast(0)
                        lp.topMargin = (startTop + dy.roundToInt()).coerceIn(0, maxTop)
                        lp.rightMargin = (startEnd - dx.roundToInt()).coerceIn(0, maxEnd)
                        container.layoutParams = lp
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.alpha = 0.75f
                    if (!moved) {
                        view.performClick()
                    } else {
                        settings.gearTop = pxToDp(lp.topMargin)
                        settings.gearEnd = pxToDp(lp.rightMargin)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun pxToDp(value: Int): Int = (value / resources.displayMetrics.density).roundToInt()

    private fun overlayInput(): String? {
        val container = overlay ?: return null
        val stack = ArrayDeque<View>()
        stack.addLast(container)
        while (stack.isNotEmpty()) {
            val view = stack.removeLast()
            if (view is EditText) return view.text.toString()
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) stack.addLast(view.getChildAt(index))
            }
        }
        return null
    }

    // ---------------------------------------------------------------- setup

    private fun readDebugExtras(intent: Intent) {
        val url = intent.getStringExtra("dsh_url")
        if (url != null) {
            Settings.normalize(url)?.let { settings.baseUrl = it }
        }
        val cookie = intent.getStringExtra("dsh_cookie")
        Log.i(Notifier.TAG, "EXTRA url=${url != null} cookieLength=${cookie?.length ?: 0}")
        if (cookie != null) {
            if (debugBuild) {
                val base = settings.baseUrl
                if (base != null) injectCookies(base, cookie)
            } else {
                Log.w(Notifier.TAG, "ignoring dsh_cookie outside a debug build")
            }
        }
    }

    private fun injectCookies(baseUrl: String, header: String) {
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        header.split(";").forEach { part ->
            val pair = part.trim()
            // No Domain attribute: Chrome rejects domain cookies for IP-address hosts.
            if (pair.indexOf('=') > 0) manager.setCookie(baseUrl, "$pair; path=/")
        }
        manager.flush()
        val stored = manager.getCookie(baseUrl).orEmpty()
        Log.i(Notifier.TAG, "COOKIE storedNames=${stored.split(";").map { it.substringBefore('=').trim() }}")
    }

    private fun connect(baseUrl: String) {
        hideOverlay()
        loadError = null
        startKeepAlive()
        connectTo(baseUrl)
    }

    /**
     * Loads the page once every runtime permission the connection needs is granted.
     * Android 17 blocks LAN traffic for apps targeting SDK 37, and the WebView
     * inherits that decision, so a missing ACCESS_LOCAL_NETWORK shows up as
     * ERR_LOCAL_NETWORK_PERMISSION_MISSING instead of a network error.
     */
    private fun connectTo(target: String) {
        val missing = requiredPermissions()
        if (missing.isEmpty()) {
            loadPage(target)
            return
        }
        pendingLocalUrl = target
        requestPermissions(missing.toTypedArray(), LOCAL_NETWORK_REQUEST)
    }

    private fun requiredPermissions(): List<String> {
        val missing = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 37
            && checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
        ) {
            missing += Manifest.permission.ACCESS_LOCAL_NETWORK
        }
        if (Build.VERSION.SDK_INT >= 33
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            && !settings.notificationsAsked
        ) {
            settings.notificationsAsked = true
            missing += Manifest.permission.POST_NOTIFICATIONS
        }
        return missing
    }

    private fun localNetworkGranted(): Boolean =
        Build.VERSION.SDK_INT < 37
            || checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
            )
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "app settings unavailable", error)
        }
    }

    private fun loadPage(baseUrl: String) {
        pageLoaded = false
        pluginReady = false
        updateStatus()
        web.loadUrl(baseUrl)
    }

    private fun startKeepAlive() {
        val intent = Intent(this, NotifyService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "foreground service start failed", error)
        }
    }

    // ---------------------------------------------------------------- web view

    private fun setupWebView() {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = "$userAgentString DshNotifier/$versionName"
        }
        web.addJavascriptInterface(DshBridge(this), "DshNotify")
        web.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            // blob:/data: links are streamed by DownloadHook; only network URLs end up here.
            if (url.startsWith("http")) downloadFromUrl(url, contentDisposition.orEmpty(), mimeType.orEmpty())
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val target = request.url
                val base = settings.baseUrl?.let { Uri.parse(it) }
                if (base != null && target.host == base.host) return false
                return openExternally(target)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                Log.i(Notifier.TAG, "PAGE start ${url?.substringBefore('?')}")
            }

            override fun onPageFinished(view: WebView, url: String?) {
                Log.i(Notifier.TAG, "PAGE finish ${url?.substringBefore('?')}")
                Log.i(Notifier.TAG, "COOKIE now=${CookieManager.getInstance().getCookie(url)?.length ?: 0}")
                pageLoaded = true
                // The page builds blob: links for its download menu; the hook streams them
                // to the bridge because WebView silently drops those downloads.
                web.evaluateJavascript(DownloadHook.SCRIPT, null)
                updateStatus()
                pendingSession?.let { session ->
                    pendingSession = null
                    focusSession(session)
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                pageLoaded = false
                val description = error.description?.toString()
                val blocked = !localNetworkGranted()
                    || description?.contains("ERR_LOCAL_NETWORK_PERMISSION_MISSING") == true
                loadError = if (blocked) getString(R.string.error_local_network) else description ?: getString(R.string.error_generic)
                updateStatus()
                showErrorPanel(loadError!!, offerAppSettings = blocked)
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: android.webkit.WebResourceResponse) {
                if (!request.isForMainFrame) return
                Log.w(Notifier.TAG, "HTTP ${response.statusCode} ${request.url.toString().substringBefore('?')}")
                if (response.statusCode == 401 || response.statusCode == 403) {
                    loadError = getString(R.string.error_auth)
                    showErrorPanel(loadError!!)
                }
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (newProgress >= 100) {
                    progress.visibility = View.GONE
                } else {
                    progress.visibility = View.VISIBLE
                    progress.progress = newProgress
                }
            }

            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                val text = message.message()
                if (text.contains("[DSH-FOCUS]")) {
                    Log.i(Notifier.TAG, "FOCUS " + text.substringAfter("[DSH-FOCUS]").trim())
                }
                return super.onConsoleMessage(message)
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: WebChromeClient.FileChooserParams,
            ): Boolean {
                // The page's <input type="file"> only works when this is implemented.
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = callback
                val mimeTypes = params.acceptTypes.orEmpty()
                    .flatMap { it.split(',') }
                    .map { it.trim() }
                    .filter { it.contains('/') && it != "*/*" }
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    type = mimeTypes.firstOrNull() ?: "*/*"
                    if (mimeTypes.isNotEmpty()) putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
                    if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }
                val title = params.title?.takeIf { it.isNotBlank() } ?: getString(R.string.choose_file)
                return try {
                    startActivityForResult(Intent.createChooser(intent, title), FILE_CHOOSER_REQUEST)
                    true
                } catch (error: Exception) {
                    Log.w(Notifier.TAG, "file chooser unavailable", error)
                    fileChooserCallback = null
                    callback.onReceiveValue(null)
                    false
                }
            }
        }
    }

    private fun openExternally(target: Uri): Boolean {
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, target))
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    // ---------------------------------------------------------------- session focus

    private fun focusSession(sessionId: String) {
        val js = """
            (function () {
              var id = ${org.json.JSONObject.quote(sessionId)};
              var tries = 0;
              var expanded = [];
              var notes = [];
              function note(text) { notes.push(text); }
              function report(state) {
                console.log('[DSH-FOCUS] ' + state + ' ' + id
                  + (notes.length ? ' diag(' + notes.join(' ') + ')' : ''));
              }
              function row() { return document.querySelector('[data-row-key="session:' + id + '"]'); }
              function groups() {
                return [].slice.call(document.querySelectorAll('[role="treeitem"][data-row-key^="workspace:"][aria-expanded="false"]'));
              }
              function sidebarToggle() {
                var selector = ['[aria-label*="sidebar" i]', '[aria-label*="侧边栏"]'][0];
                var buttons = [].slice.call(document.querySelectorAll(selector));
                for (var i = 0; i < buttons.length; i++) {
                  var label = (buttons[i].getAttribute('aria-label') || '').toLowerCase();
                  if (label.indexOf('expand') >= 0 || label.indexOf('展开') >= 0) return buttons[i];
                }
                return null;
              }
              function restore() {
                for (var i = 0; i < expanded.length; i++) {
                  var el = expanded[i];
                  if (el.isConnected && el.getAttribute('aria-expanded') === 'true') el.click();
                }
              }
              function expandAll() {
                var list = groups();
                for (var i = 0; i < list.length; i++) {
                  list[i].click();
                  expanded.push(list[i]);
                }
                return list.length;
              }
              function attempt() {
                tries++;
                var target = row();
                if (target) {
                  target.scrollIntoView({ block: 'center' });
                  target.click();
                  restore();
                  report('ok');
                  return;
                }
                if (tries === 1) {
                  var toggle = sidebarToggle();
                  if (toggle) { toggle.click(); note('sidebar'); setTimeout(attempt, 500); return; }
                }
                if (tries <= 4) {
                  note('expandAll:' + expandAll());
                  setTimeout(attempt, 450);
                  return;
                }
                note('rows=' + document.querySelectorAll('[data-row-key^="session:"]').length);
                note('groups=' + groups().length);
                report('fail');
              }
              attempt();
            })();
        """.trimIndent()
        if (!pageLoaded) {
            pendingSession = sessionId
            return
        }
        runOnUiThread { web.evaluateJavascript(js, null) }
    }

    // ---------------------------------------------------------------- status

    private fun statusColor(): Int = when {
        pageLoaded && pluginReady -> getColor(R.color.ok)
        pageLoaded -> getColor(R.color.warn)
        else -> getColor(R.color.bad)
    }

    private fun statusText(): String = when {
        loadError != null -> getString(R.string.status_error)
        pageLoaded && pluginReady -> getString(R.string.status_ready)
        pageLoaded -> getString(R.string.status_no_plugin)
        else -> getString(R.string.status_offline)
    }

    private fun updateStatus() {
        gearDot?.let { marker ->
            (marker.background.mutate() as? GradientDrawable)?.setColor(statusColor())
        }
        gearStatus?.text = statusText()
    }

    // ---------------------------------------------------------------- ui

    private fun buildUi() {
        root = FrameLayout(this)
        web = WebView(this)
        root.addView(web, FrameLayout.LayoutParams(MATCH, MATCH))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            progressTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.accent))
            backgroundTintList = android.content.res.ColorStateList.valueOf(0x00000000)
        }
        root.addView(progress, FrameLayout.LayoutParams(MATCH, dp(3), Gravity.TOP))

        val gear = ImageButton(this).apply {
            setImageResource(R.drawable.ic_gear)
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(getColor(R.color.gear_bg))
            }
            imageTintList = ColorStateList.valueOf(getColor(R.color.ink))
            contentDescription = getString(R.string.open_settings)
            alpha = 0.75f
            setOnClickListener { showGearPanel() }
        }
        gearButton = gear
        val topRight = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRight.addView(gear, LinearLayout.LayoutParams(dp(40), dp(40)))
        val topLp = FrameLayout.LayoutParams(WRAP, dp(40)).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = dp(settings.gearTop)
            rightMargin = dp(settings.gearEnd)
        }
        root.addView(topRight, topLp)
        enableDrag(gear, topRight)

        setContentView(root)
    }

    private fun applyInsets() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                top = bars.top
                bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            view.setPadding(0, top, 0, bottom)
            insets
        }
    }

    private fun showOverlay(view: View, rebuild: ((String?) -> Unit)? = null) {
        hideOverlay()
        root.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        overlay = view
        overlayRebuild = rebuild
    }

    private fun hideOverlay() {
        overlay?.let { root.removeView(it) }
        overlay = null
        overlayRebuild = null
        gearStatus = null
        gearDot = null
    }

    private fun card(): Pair<FrameLayout, LinearLayout> {
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(0xC0000000.toInt())
            isClickable = true
        }
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(getColor(R.color.card))
            }
        }
        val scroll = ScrollView(this).apply { addView(sheet) }
        scrim.addView(scroll, FrameLayout.LayoutParams(MATCH, WRAP).apply {
            gravity = Gravity.CENTER
            leftMargin = dp(20)
            rightMargin = dp(20)
            topMargin = dp(24)
            bottomMargin = dp(24)
        })
        return scrim to sheet
    }

    private fun heading(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 20f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(getColor(R.color.ink))
    }

    private fun body(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(getColor(R.color.muted))
        setPadding(0, dp(8), 0, dp(10))
    }

    private fun urlField(value: String): EditText = EditText(this).apply {
        hint = getString(R.string.url_hint)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        setSingleLine(true)
        setText(value)
    }

    private fun button(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun showSetupPanel(prefill: String = "") {
        val (scrim, sheet) = card()
        sheet.addView(heading(getString(R.string.setup_title)))
        sheet.addView(body(getString(R.string.setup_body)))
        val input = urlField(prefill)
        sheet.addView(input)
        val hint = body("")
        hint.visibility = View.GONE
        val connectButton = button(getString(R.string.connect)) {
            val raw = input.text.toString()
            val base = Settings.normalize(raw)
            if (base == null) {
                hint.text = getString(R.string.bad_url)
                hint.visibility = View.VISIBLE
                return@button
            }
            settings.baseUrl = base
            val target = if (raw.contains("://")) raw.trim() else "http://${raw.trim()}"
            hideOverlay()
            startKeepAlive()
            connectTo(target)
        }
        sheet.addView(connectButton, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        sheet.addView(hint)
        sheet.addView(body(getString(R.string.setup_hint)))
        showOverlay(scrim) { typed -> showSetupPanel(typed.orEmpty()) }
    }

    private fun showErrorPanel(message: String, offerAppSettings: Boolean = false) {
        val (scrim, sheet) = card()
        sheet.addView(heading(getString(R.string.error_title)))
        sheet.addView(body(message))
        sheet.addView(button(getString(R.string.retry)) {
            hideOverlay()
            settings.baseUrl?.let { connect(it) }
        })
        if (offerAppSettings) {
            sheet.addView(button(getString(R.string.grant_local_network)) { openAppSettings() },
                LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
        }
        sheet.addView(button(getString(R.string.edit_url)) {
            hideOverlay()
            showSetupPanel()
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
        showOverlay(scrim) { _ -> showErrorPanel(message, offerAppSettings) }
    }

    private fun showGearPanel(prefill: String? = null) {
        val (scrim, sheet) = card()
        sheet.addView(heading(getString(R.string.panel_title)))

        val statusDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(statusColor())
            }
        }
        val status = body(statusText())
        status.setTextColor(statusColor())
        status.setPadding(0, 0, 0, 0)
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(10))
        }
        statusRow.addView(statusDot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(8) })
        statusRow.addView(status, LinearLayout.LayoutParams(WRAP, WRAP))
        gearDot = statusDot
        gearStatus = status
        sheet.addView(statusRow)

        if (Build.VERSION.SDK_INT >= 33
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val denied = body(getString(R.string.notice_denied))
            denied.setTextColor(getColor(R.color.bad))
            sheet.addView(denied)
        }

        if (!localNetworkGranted()) {
            val denied = body(getString(R.string.notice_local_network))
            denied.setTextColor(getColor(R.color.bad))
            sheet.addView(denied)
            sheet.addView(button(getString(R.string.grant_local_network)) { openAppSettings() })
        }

        sheet.addView(body(getString(R.string.panel_url_label)))
        val input = urlField(prefill ?: settings.baseUrl.orEmpty())
        sheet.addView(input)

        val reconnect = button(getString(R.string.reconnect)) {
            val base = Settings.normalize(input.text.toString())
            if (base == null) {
                status.text = getString(R.string.bad_url)
                status.setTextColor(getColor(R.color.bad))
                return@button
            }
            settings.baseUrl = base
            hideOverlay()
            connect(base)
        }
        sheet.addView(reconnect, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })

        val updateLine = body(getString(R.string.version_label, versionName))
        sheet.addView(updateLine)

        var downloadUrl: String? = null
        val download = button(getString(R.string.update_download)) {
            val url = downloadUrl ?: return@button
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (error: Exception) {
                Log.w(Notifier.TAG, "update link unavailable", error)
            }
        }.apply { visibility = View.GONE }

        lateinit var checkButton: Button
        checkButton = button(getString(R.string.check_updates)) {
            checkButton.isEnabled = false
            download.visibility = View.GONE
            updateLine.text = getString(R.string.update_checking)
            updateLine.setTextColor(getColor(R.color.muted))
            Updater.check(versionName) { outcome ->
                runOnUiThread {
                    if (!updateLine.isAttachedToWindow) return@runOnUiThread
                    checkButton.isEnabled = true
                    when (outcome) {
                        is Updater.Outcome.Newer -> {
                            updateLine.text = getString(R.string.update_available, outcome.release.tag.removePrefix("v"))
                            updateLine.setTextColor(getColor(R.color.ok))
                            downloadUrl = outcome.release.apkUrl ?: outcome.release.pageUrl
                            download.visibility = View.VISIBLE
                        }
                        Updater.Outcome.UpToDate -> {
                            updateLine.text = getString(R.string.update_latest, versionName)
                            updateLine.setTextColor(getColor(R.color.muted))
                        }
                        Updater.Outcome.Failed -> {
                            updateLine.text = getString(R.string.update_failed)
                            updateLine.setTextColor(getColor(R.color.bad))
                        }
                    }
                }
            }
        }
        val versionRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        versionRow.addView(checkButton, LinearLayout.LayoutParams(MATCH, WRAP))
        versionRow.addView(download, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
        sheet.addView(versionRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })

        sheet.addView(button(getString(R.string.test_notification)) {
            notifier.showTest()
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })

        val awake = Switch(this).apply {
            text = getString(R.string.keep_awake)
            isChecked = settings.keepAwake
            setOnCheckedChangeListener { _, checked ->
                settings.keepAwake = checked
                startKeepAlive()
            }
        }
        sheet.addView(awake, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })

        sheet.addView(button(getString(R.string.battery_settings)) {
            try {
                startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (error: Exception) {
                Log.w(Notifier.TAG, "battery settings unavailable", error)
            }
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })

        sheet.addView(button(getString(R.string.notification_settings)) {
            val intent = Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(AndroidSettings.EXTRA_APP_PACKAGE, packageName)
            try {
                startActivity(intent)
            } catch (error: Exception) {
                Log.w(Notifier.TAG, "notification settings unavailable", error)
            }
        })

        sheet.addView(body(getString(R.string.panel_note)))

        sheet.addView(button(getString(R.string.exit)) {
            hideOverlay()
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        sheet.addView(button(getString(R.string.quit)) {
            finishAndRemoveTask()
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })

        showOverlay(scrim) { typed -> showGearPanel(typed) }
    }

    // ---------------------------------------------------------------- helpers

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        const val LOCAL_NETWORK_REQUEST = 2
        const val FILE_CHOOSER_REQUEST = 3
    }
}
