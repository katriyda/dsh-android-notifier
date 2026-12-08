package app.dsh.notify

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.ValueCallback
import android.widget.FrameLayout
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private val settings by lazy { Settings(this) }
    private val notifier by lazy { Notifier(this) }
    private val downloader by lazy { Downloader(this) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var ui by mutableStateOf(UiState())
    private var pageLoaded = false
    private var pendingSession: String? = null
    private var pendingLocalUrl: String? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    private val versionName: String by lazy {
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "unknown"
    }

    private val debugBuild: Boolean
        get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    override fun onCreate(savedInstanceState: Bundle?) {
        // The platform theme decides the system bar scrim colour, which apps can no longer set
        // directly once they target SDK 35+.
        if (nightMode()) setTheme(android.R.style.Theme_Material_NoActionBar)
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        readDebugExtras(intent)
        Notifier.ensureChannels(this)
        ensureNotificationPermission()

        web = WebView(this)
        setupWebView()
        ui = ui.copy(
            keepAwake = settings.keepAwake,
            versionName = versionName,
            notificationsAllowed = notificationsAllowed(),
            // Must be in place before buildUi: the overlay reads it once while composing.
            gearTopDp = settings.gearTop,
            gearEndDp = settings.gearEnd,
            islandEnabled = settings.islandEnabled,
            perSessionAlert = settings.perSessionAlert,
            doneDwellSec = settings.doneDwellSec,
            quietEnabled = settings.quietEnabled,
            hideOnLock = settings.hideOnLock,
            doneNotify = settings.doneNotify,
            offlineAlert = settings.offlineAlert,
        )
        refreshIslandStatus()
        buildUi(
            overlay = {
                DshApp(
                    state = ui,
                    onConnect = { value -> connect(value) },
                    onClosePanel = { ui = ui.copy(panel = Panel.None) },
                    onReconnect = { settings.baseUrl?.let { connect(it) } },
                    onTestNotification = { notifier.showTest() },
                    onKeepAwake = { checked ->
                        settings.keepAwake = checked
                        ui = ui.copy(keepAwake = checked)
                        startKeepAlive()
                    },
                    onBatterySettings = { openSystemSettings(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) },
                    onNotificationSettings = { openSystemSettings(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS, extraPackage = true) },
                    onCheckUpdates = { checkUpdates() },
                    onOpenUpdate = { openUpdate() },
                    onRetry = {
                        ui = ui.copy(panel = Panel.None)
                        settings.baseUrl?.let { connect(it) }
                    },
                    onEditUrl = {
                        ui = ui.copy(panel = Panel.Setup, setupPrefill = settings.baseUrl.orEmpty())
                    },
                    onOpenAppSettings = { openAppSettings() },
                    onQuit = { finishAndRemoveTask() },
                    onGearMoved = { top, end ->
                        settings.gearTop = top
                        settings.gearEnd = end
                        ui = ui.copy(gearTopDp = top, gearEndDp = end)
                    },
                    onOpenGear = { ui = ui.copy(panel = Panel.Gear) },
                    onIslandEnabled = { checked -> updateIsland(checked) },
                    onPerSessionAlert = { checked -> settings.perSessionAlert = checked; ui = ui.copy(perSessionAlert = checked) },
                    onDoneDwell = { seconds -> settings.doneDwellSec = seconds; ui = ui.copy(doneDwellSec = seconds); refreshIsland() },
                    onQuiet = { checked -> settings.quietEnabled = checked; ui = ui.copy(quietEnabled = checked) },
                    onHideOnLock = { checked -> settings.hideOnLock = checked; ui = ui.copy(hideOnLock = checked); refreshIsland() },
                    onDoneNotify = { checked -> settings.doneNotify = checked; ui = ui.copy(doneNotify = checked) },
                    onOfflineAlert = { checked -> settings.offlineAlert = checked; ui = ui.copy(offlineAlert = checked); refreshIsland() },
                    onTestIsland = { NotifyService.startTestIsland(this) },
                    onPromotionSettings = { openPromotionSettings() },
                )
            },
        )

        configureWindow()
        scope.launch {
            PushRuntime.connected.collect { connected ->
                ui = ui.copy(pushConnected = connected)
                refreshStatus()
            }
        }

        scheduleCatchUp()
        if (settings.baseUrl == null) {
            ui = ui.copy(panel = Panel.Setup)
        } else {
            connect(settings.baseUrl!!)
        }
        intent.getStringExtra("dsh_session")?.let { focusSession(it) }
        if (intent.getStringExtra("dsh_panel") != null) ui = ui.copy(panel = Panel.Gear)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != FILE_CHOOSER_REQUEST) return
        val callback = fileChooserCallback
        fileChooserCallback = null
        if (callback == null) return
        callback.onReceiveValue(if (resultCode == Activity.RESULT_OK) pickedFiles(data) else null)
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
        // uiMode is handled in place so the WebView keeps its page; the system bar chrome has to
        // be recoloured by hand.
        if (nightMode()) setTheme(android.R.style.Theme_Material_NoActionBar) else setTheme(android.R.style.Theme_Material_Light_NoActionBar)
        configureWindow()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra("dsh_session")?.let { focusSession(it) }
        if (intent.getStringExtra("dsh_panel") != null) ui = ui.copy(panel = Panel.Gear)
    }

    override fun onResume() {
        super.onResume()
        AppVisibility.onActivityResumed()
        ui = ui.copy(notificationsAllowed = notificationsAllowed())
        refreshStatus()
        refreshIslandStatus()
        if (ui.panel == Panel.Error && ui.errorOfferSettings && localNetworkGranted()) {
            ui = ui.copy(panel = Panel.None)
            settings.baseUrl?.let { connect(it) }
        }
    }

    override fun onPause() {
        AppVisibility.onActivityPaused()
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != LOCAL_NETWORK_REQUEST) return
        val target = pendingLocalUrl
        pendingLocalUrl = null
        val localIndex = permissions.indexOf(Manifest.permission.ACCESS_LOCAL_NETWORK)
        val localGranted = localIndex < 0 || grantResults.getOrNull(localIndex) == PackageManager.PERMISSION_GRANTED
        if (!localGranted) {
            pageLoaded = false
            val message = getString(R.string.error_local_network)
            ui = ui.copy(panel = Panel.Error, errorMessage = message, errorOfferSettings = true)
            refreshStatus()
            return
        }
        val page = target ?: settings.baseUrl ?: return
        ui = ui.copy(panel = Panel.None, errorMessage = null)
        loadPage(page)
    }

    @Deprecated("Keeps the WebView alive; Android 13+ still routes the legacy callback.")
    override fun onBackPressed() {
        if (ui.panel != Panel.None) {
            ui = ui.copy(panel = Panel.None)
            return
        }
        moveTaskToBack(true)
    }

    // The WebView is hosted by a plain FrameLayout rather than a Compose AndroidView: when a
    // WebView is measured by Compose its CSS viewport collapses to zero, so pages that size
    // themselves with percentages or viewport units paint blank. Compose only draws the
    // overlay on top of it.
    private fun buildUi(overlay: @Composable () -> Unit) {
        val root = FrameLayout(this)
        root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val overlayView = ComposeView(this).apply {
            setContent { DshTheme { overlay() } }
        }
        root.addView(overlayView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                view.setPadding(0, bars.top, 0, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            }
            insets
        }
        setContentView(root)
    }

    // ---------------------------------------------------------------- debug + downloads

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

    private fun readDebugExtras(intent: Intent) {
        val url = intent.getStringExtra("dsh_url")
        if (url != null) {
            Settings.normalize(url)?.let { settings.baseUrl = it }
        }
        val cookie = intent.getStringExtra("dsh_cookie")
        Log.i(Notifier.TAG, "EXTRA url=${url != null} cookieLength=${cookie?.length ?: 0}")
        if (cookie != null) {
            if (debugBuild) {
                settings.baseUrl?.let { injectCookies(it, cookie) }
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
        Log.i(Notifier.TAG, "COOKIE storedNames=${manager.getCookie(baseUrl).orEmpty().split(";").map { it.substringBefore('=').trim() }}")
    }

    // ---------------------------------------------------------------- connection

    private fun connect(target: String) {
        val base = Settings.normalize(target) ?: run {
            ui = ui.copy(panel = Panel.Setup, setupPrefill = target)
            return
        }
        settings.baseUrl = base
        ui = ui.copy(panel = Panel.None, errorMessage = null, setupPrefill = "")
        startKeepAlive()
        scheduleCatchUp()
        connectTo(target)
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
        return missing
    }

    private fun localNetworkGranted(): Boolean =
        Build.VERSION.SDK_INT < 37
            || checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    private fun notificationsAllowed(): Boolean =
        getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() != false

    private fun openAppSettings() {
        try {
            startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "app settings unavailable", error)
        }
    }

    private fun openSystemSettings(action: String, extraPackage: Boolean = false) {
        try {
            val intent = Intent(action)
            if (extraPackage) intent.putExtra(AndroidSettings.EXTRA_APP_PACKAGE, packageName)
            startActivity(intent)
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "system settings unavailable", error)
        }
    }

    private fun loadPage(baseUrl: String) {
        pageLoaded = false
        refreshStatus()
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

    private fun scheduleCatchUp() {
        try {
            val job = JobInfo.Builder(7001, ComponentName(this, PushCatchUpJob::class.java))
                .setPeriodic(15 * 60_000L)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .build()
            (getSystemService(JobScheduler::class.java)).schedule(job)
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "catch-up job unavailable", error)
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
                pageLoaded = true
                // The page builds blob: links for its download menu; the hook streams them
                // to the bridge because WebView silently drops those downloads.
                web.evaluateJavascript(DownloadHook.SCRIPT, null)
                refreshStatus()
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
                val message = if (blocked) {
                    getString(R.string.error_local_network)
                } else {
                    description ?: getString(R.string.error_generic)
                }
                ui = ui.copy(panel = Panel.Error, errorMessage = message, errorOfferSettings = blocked)
                refreshStatus()
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: android.webkit.WebResourceResponse) {
                if (!request.isForMainFrame) return
                Log.w(Notifier.TAG, "HTTP ${response.statusCode} ${request.url.toString().substringBefore('?')}")
                if (response.statusCode == 401 || response.statusCode == 403) {
                    val message = getString(R.string.error_auth)
                    ui = ui.copy(panel = Panel.Error, errorMessage = message, errorOfferSettings = false)
                    refreshStatus()
                }
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                ui = ui.copy(progress = if (newProgress >= 100) null else newProgress)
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
                params: FileChooserParams,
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
                    if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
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

    private fun openExternally(target: Uri): Boolean = try {
        startActivity(Intent(Intent.ACTION_VIEW, target))
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    // ---------------------------------------------------------------- session focus

    private fun focusSession(sessionId: String) {
        settings.focus(sessionId)
        refreshIsland()
        if (!pageLoaded) {
            pendingSession = sessionId
            return
        }
        web.evaluateJavascript(FOCUS_SCRIPT(sessionId), null)
    }

    private fun FOCUS_SCRIPT(sessionId: String): String = """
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

    // ---------------------------------------------------------------- status + updates

    private fun refreshStatus() {
        val tone = when {
            ui.errorMessage != null || !pageLoaded -> StatusTone.BAD
            ui.pushConnected -> StatusTone.OK
            else -> StatusTone.WARN
        }
        val text = when {
            ui.errorMessage != null -> getString(R.string.status_error)
            !pageLoaded -> getString(R.string.status_offline)
            ui.pushConnected -> getString(R.string.status_ready)
            else -> getString(R.string.status_no_push)
        }
        ui = ui.copy(statusTone = tone, statusText = text)
    }

    private fun updateIsland(enabled: Boolean) {
        settings.islandEnabled = enabled
        val hint = enabled && !Notifier.canPromote(this) && !settings.islandHintShown
        if (hint) settings.islandHintShown = true
        ui = ui.copy(islandEnabled = enabled, islandHint = hint, islandStatus = islandStatusText())
        startKeepAlive()
        refreshIsland()
    }

    private fun refreshIsland() {
        startKeepAlive()
    }

    private fun refreshIslandStatus() {
        ui = ui.copy(islandStatus = islandStatusText(), pluginLegacy = settings.pluginLegacy)
    }

    /** What this phone would actually do with the island, read from the system itself. */
    private fun islandStatusText(): String = when {
        !settings.islandEnabled || !notificationsAllowed() -> getString(R.string.selfcheck_off)
        !Notifier.canPromote(this) -> getString(R.string.selfcheck_plain)
        Build.MANUFACTURER.uppercase() in ISLAND_ROMS -> getString(R.string.selfcheck_rom)
        else -> getString(R.string.selfcheck_chip)
    }

    private fun openPromotionSettings() {
        try {
            val intent = if (Build.VERSION.SDK_INT >= 36) {
                Intent(AndroidSettings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).putExtra(AndroidSettings.EXTRA_APP_PACKAGE, packageName)
            } else {
                Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(AndroidSettings.EXTRA_APP_PACKAGE, packageName)
            }
            startActivity(intent)
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "promotion settings unavailable", error)
            openSystemSettings(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS, extraPackage = true)
        }
    }

    private fun checkUpdates() {
        ui = ui.copy(updateText = getString(R.string.update_checking), updateDownloadUrl = null)
        Updater.check(versionName) { outcome ->
            runOnUiThread {
                ui = when (outcome) {
                    is Updater.Outcome.Newer -> ui.copy(
                        updateText = getString(R.string.update_available, outcome.release.tag.removePrefix("v")),
                        updateDownloadUrl = outcome.release.apkUrl ?: outcome.release.pageUrl,
                    )
                    Updater.Outcome.UpToDate -> ui.copy(updateText = getString(R.string.update_latest, versionName))
                    Updater.Outcome.Failed -> ui.copy(updateText = getString(R.string.update_failed))
                }
            }
        }
    }

    private fun openUpdate() {
        val url = ui.updateDownloadUrl ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (error: Exception) {
            Log.w(Notifier.TAG, "update page unavailable", error)
        }
    }

    // ---------------------------------------------------------------- window

    private fun nightMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun configureWindow() {
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        val night = nightMode()
        val background = if (night) 0xFF10141A.toInt() else 0xFFF6F7FA.toInt()
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(background))
        @Suppress("DEPRECATION")
        window.statusBarColor = background
        @Suppress("DEPRECATION")
        window.navigationBarColor = background
        if (Build.VERSION.SDK_INT >= 30) {
            val controller = window.decorView.windowInsetsController ?: return
            val masks = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            controller?.setSystemBarsAppearance(if (night) 0 else masks, masks)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (night) {
                0
            } else {
                android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        }
    }

    private companion object {
        const val LOCAL_NETWORK_REQUEST = 2
        const val FILE_CHOOSER_REQUEST = 3
        val ISLAND_ROMS = setOf("XIAOMI", "OPPO", "HONOR")
    }
}
