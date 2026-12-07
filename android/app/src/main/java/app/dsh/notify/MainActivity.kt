package app.dsh.notify

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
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

class MainActivity : Activity() {

    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var progress: ProgressBar
    private lateinit var dot: View

    private val settings by lazy { Settings(this) }
    private val notifier by lazy { Notifier(this) }

    private var pageLoaded = false
    private var pluginReady = false
    private var loadError: String? = null
    private var pendingSession: String? = null
    private var pendingLocalUrl: String? = null
    private var overlay: View? = null
    private var gearStatus: TextView? = null

    private val debugBuild: Boolean
        get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readDebugExtras(intent)
        buildUi()
        applyInsets()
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

    /** Called by the bridge for every notification request from the plugin. */
    fun deliverNotification(kind: String, sessionId: String, title: String) {
        if (sessionId.isBlank()) return
        notifier.onNotify(kind, sessionId, title)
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
            userAgentString = "$userAgentString DshNotifier/1.0.1"
        }
        web.addJavascriptInterface(DshBridge(this), "DshNotify")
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
        if (::dot.isInitialized) {
            (dot.background.mutate() as? GradientDrawable)?.setColor(statusColor())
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

        dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(getColor(R.color.bad))
            }
        }
        val gear = ImageButton(this).apply {
            setImageResource(R.drawable.ic_gear)
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(0xE6FFFFFF.toInt())
            }
            contentDescription = getString(R.string.open_settings)
            setOnClickListener { showGearPanel() }
        }
        val topRight = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRight.addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(8) })
        topRight.addView(gear, LinearLayout.LayoutParams(dp(40), dp(40)))
        val topLp = FrameLayout.LayoutParams(WRAP, dp(40)).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = dp(10)
            rightMargin = dp(10)
        }
        root.addView(topRight, topLp)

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

    private fun showOverlay(view: View) {
        hideOverlay()
        root.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
        overlay = view
    }

    private fun hideOverlay() {
        overlay?.let { root.removeView(it) }
        overlay = null
        gearStatus = null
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

    private fun showSetupPanel() {
        val (scrim, sheet) = card()
        sheet.addView(heading(getString(R.string.setup_title)))
        sheet.addView(body(getString(R.string.setup_body)))
        val input = urlField("")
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
        showOverlay(scrim)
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
        showOverlay(scrim)
    }

    private fun showGearPanel() {
        val (scrim, sheet) = card()
        sheet.addView(heading(getString(R.string.panel_title)))

        val status = body(statusText())
        status.setTextColor(statusColor())
        gearStatus = status
        sheet.addView(status)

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
        val input = urlField(settings.baseUrl.orEmpty())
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

        sheet.addView(button(getString(R.string.test_notification)) {
            notifier.showTest()
        })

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

        showOverlay(scrim)
    }

    // ---------------------------------------------------------------- helpers

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        const val LOCAL_NETWORK_REQUEST = 2
    }
}
