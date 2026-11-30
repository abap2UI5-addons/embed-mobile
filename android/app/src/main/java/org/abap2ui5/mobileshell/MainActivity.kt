package org.abap2ui5.mobileshell

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject

/**
 * Generic abap2UI5 shell: a full-screen WebView pointed at one abap2UI5
 * endpoint, plus the native bridge (see /bridge/README.md, contract v1).
 *
 * Onboarding order for the endpoint URL:
 *   1. managed configuration (MDM app config, see ManagedConfig)
 *   2. stored preference (manual entry or QR onboarding)
 *   3. first-run dialog
 *
 * Authentication happens inside the WebView: the first request runs the
 * regular OAuth/SAML redirect dance of the backend (or of the Mobile
 * Services destination in front of it) and the session cookies persist in
 * the WebView's CookieManager. After BACKGROUND_RELOAD_MS in background the
 * SPA is reloaded so an expired server session re-authenticates cleanly.
 *
 * The bridge serves pages of the configured endpoint's origin only
 * (BridgeOrigin): IdP login pages and sites an app links to load in the
 * same WebView and get neither the shim nor answers from the native side.
 * Its transport is the message channel of androidx.webkit
 * (WebViewCompat.addWebMessageListener), which the WebView hands only to
 * frames of the endpoint's origin, so a third-party frame inside an app
 * page does not even see it. A WebView without that feature falls back to
 * the @JavascriptInterface object, which reaches every frame; there the
 * main frame's origin is the only check.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var pendingScan: Reply? = null
    private var pausedAt: Long = 0

    /**
     * Whether the page in the main frame may use the bridge. Written on the
     * UI thread whenever a page starts or finishes, read by [NativeBridge]
     * on the WebView's bridge thread.
     */
    @Volatile
    private var bridgeAllowed = false

    /**
     * Origin (`scheme://host:port`) of the page in the main frame, written
     * with [bridgeAllowed]. A fallback-transport call remembers it, and its
     * answer is delivered only while the main frame still has that origin.
     */
    @Volatile
    private var mainFrameOrigin: String? = null

    /** The allowed-origin rule the message channel is registered with, null when it is not. */
    private var channelRule: String? = null
    private var javascriptInterfaceAdded = false

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val reply = pendingScan ?: return@registerForActivityResult
        pendingScan = null
        if (result.contents != null) {
            reply.send(result.contents, null)
        } else {
            reply.send(null, "cancelled")
        }
    }

    private val qrOnboardingLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        val url = Onboarding.onboard(this, contents)
        if (url != null) {
            saveEndpoint(url)
            loadEndpoint(url)
        } else {
            Toast.makeText(this, getString(R.string.toast_qr_invalid), Toast.LENGTH_LONG).show()
        }
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val managed = ManagedConfig.read(this)

        // Keep the app out of screenshots and the recents thumbnail when the
        // EMM asks for it (Phase 4). Must be set before the window shows.
        if (managed.screenshotProtection == true) {
            window.setFlags(WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE)
        }

        // Debug builds only: lets chrome://inspect attach to the WebView, so
        // the bridge methods without a framework control can be called from
        // the console (docs/TESTING.md section 1).
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        webView = WebView(this)
        setContentView(webView)

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.webViewClient = object : WebViewClient() {
            // Keep navigation inside the shell; auth redirects (IdP login
            // pages) must also run in here so the cookies land in this
            // WebView's cookie store. Only pages of the endpoint's origin
            // get the bridge.
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                mainFrameOrigin = BridgeOrigin.origin(url)
                bridgeAllowed = BridgeOrigin.isAllowed(url, endpointUrl())
            }

            override fun onPageFinished(view: WebView, url: String) {
                mainFrameOrigin = BridgeOrigin.origin(view.url)
                bridgeAllowed = BridgeOrigin.isAllowed(view.url, endpointUrl())
                if (bridgeAllowed) {
                    view.evaluateJavascript(loadAsset("native-bridge.js"), null)
                }
            }
        }

        if (Build.VERSION.SDK_INT >= 33) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        managed.endpointUrl?.let { saveEndpoint(it) }
        installBridgeTransport()

        if (AppLock.isEnabled(this)) {
            AppLock.gate(this, onSuccess = { start() }, onFailure = ::lockFailed)
        } else {
            start()
        }
    }

    /** The app lock was not passed: an enforced lock without a credential says why; the shell closes. */
    private fun lockFailed(reason: AppLock.Failure) {
        if (reason == AppLock.Failure.NO_AUTHENTICATOR) {
            Toast.makeText(this, getString(R.string.app_lock_required_no_credential),
                Toast.LENGTH_LONG).show()
        }
        finish()
    }

    private fun start() {
        warnOnOutdatedWebView()
        // A notification tap hands the target URL over as an extra
        // (see PushService); it wins over the configured endpoint once.
        val url = deepLinkOf(intent) ?: endpointUrl()
        if (url.isNullOrBlank()) askForEndpoint() else loadEndpoint(url)
    }

    /**
     * Every path to the SPA goes through here, so an http:// endpoint is
     * named as the reason wherever it was entered. Cleartext is blocked by
     * res/xml/network_security_config.xml and would otherwise leave nothing
     * but a bare WebView error page.
     */
    private fun loadEndpoint(url: String) {
        if (url.startsWith("http://", ignoreCase = true)) {
            Toast.makeText(this, getString(R.string.endpoint_cleartext), Toast.LENGTH_LONG).show()
        }
        webView.loadUrl(url)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        deepLinkOf(intent)?.let { webView.loadUrl(it) }
    }

    /**
     * The deep link of a notification tap, if it points into the configured
     * endpoint's origin. This activity is exported as the launcher, so any
     * app on the device can start it with this extra — a `javascript:` URL
     * would run in the signed-in app page, any other site would open inside
     * the trusted shell.
     *
     * PushService sets [PushService.EXTRA_DEEPLINK_URL] for a notification
     * it posts itself (app in the foreground). One that arrives while the
     * app is in the background is posted by Firebase, whose tap hands the
     * data keys over as extras as they are, the link under "url".
     */
    private fun deepLinkOf(intent: Intent?): String? =
        (intent?.getStringExtra(PushService.EXTRA_DEEPLINK_URL)
            ?: intent?.getStringExtra(PushService.DATA_KEY_URL))
            ?.takeIf { BridgeOrigin.isAllowed(it, endpointUrl()) }

    override fun onPause() {
        super.onPause()
        pausedAt = SystemClock.elapsedRealtime()
    }

    override fun onResume() {
        super.onResume()
        // After a long background stay the abap2UI5 draft session and the
        // auth session are likely gone — reload instead of resuming a dead
        // SPA (risk 3 in PLAN.md), and re-gate the app lock first, like
        // iOS: the page stays hidden until the user authenticates, and a
        // failed gate closes the shell as it does at start.
        if (pausedAt > 0 && SystemClock.elapsedRealtime() - pausedAt > BACKGROUND_RELOAD_MS) {
            if (AppLock.isEnabled(this)) {
                webView.visibility = View.INVISIBLE
                AppLock.gate(this,
                    onSuccess = {
                        webView.visibility = View.VISIBLE
                        reloadEndpoint()
                    },
                    onFailure = ::lockFailed)
            } else {
                reloadEndpoint()
            }
        }
        pausedAt = 0
    }

    private fun reloadEndpoint() {
        endpointUrl()?.let { webView.loadUrl(it) }
    }

    // Managed settings are not offered in the UI: an EMM-pushed endpoint
    // would be restored on the next start anyway, and an enforced app lock
    // must not be toggled away.
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (ManagedConfig.read(this).endpointUrl == null) {
            menu.add(0, MENU_ENDPOINT, 0, getString(R.string.menu_endpoint))
            menu.add(0, MENU_QR_ONBOARDING, 1, getString(R.string.menu_qr_onboarding))
        }
        if (AppLock.isUserConfigurable(this)) {
            menu.add(0, MENU_APP_LOCK, 2, getString(appLockMenuTitle()))
        }
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(MENU_APP_LOCK)?.title = getString(appLockMenuTitle())
        return super.onPrepareOptionsMenu(menu)
    }

    private fun appLockMenuTitle(): Int =
        if (AppLock.isEnabled(this)) R.string.menu_app_lock_disable
        else R.string.menu_app_lock_enable

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        MENU_ENDPOINT -> { askForEndpoint(); true }
        MENU_QR_ONBOARDING -> { launchQrOnboarding(); true }
        MENU_APP_LOCK -> { AppLock.toggle(this); true }
        else -> super.onOptionsItemSelected(item)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    /**
     * A WebView below the floor renders the UI5 SPA half-broken rather than
     * failing outright — say so once instead of letting users debug it
     * (PLAN.md risk 2). Non-blocking: the shell still tries to load.
     */
    private fun warnOnOutdatedWebView() {
        WebViewVersion.logCurrent(this)
        if (WebViewVersion.isBelowMinimum(this)) {
            Toast.makeText(
                this,
                getString(R.string.webview_outdated, WebViewVersion.MINIMUM_MAJOR),
                Toast.LENGTH_LONG).show()
        }
    }

    private fun endpointUrl(): String? =
        getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_URL, null)

    private fun saveEndpoint(url: String) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_URL, url).apply()
        installBridgeTransport()
    }

    /**
     * Registers the bridge transport for the current endpoint. The message
     * channel's allowed-origin rule is fixed at registration, so a new
     * endpoint origin re-registers it; the WebView applies it from the next
     * navigation on, and every endpoint change loads the endpoint next.
     */
    private fun installBridgeTransport() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            if (!javascriptInterfaceAdded) {
                Log.w(TAG, "WebView without WEB_MESSAGE_LISTENER: bridge falls back to " +
                    "@JavascriptInterface, which frames inside an app page can reach")
                webView.addJavascriptInterface(NativeBridge(), "__a2u5Android")
                javascriptInterfaceAdded = true
            }
            return
        }
        val rule = BridgeOrigin.allowedOriginRule(endpointUrl())
        if (rule == channelRule) return
        if (channelRule != null) {
            WebViewCompat.removeWebMessageListener(webView, CHANNEL)
            channelRule = null
        }
        if (rule == null) return
        try {
            WebViewCompat.addWebMessageListener(webView, CHANNEL, setOf(rule), channelListener)
            channelRule = rule
        } catch (e: IllegalArgumentException) {
            // A host the rule syntax rejects: no frame gets the bridge.
            Log.w(TAG, "No bridge for origin rule $rule", e)
        }
    }

    /**
     * Native side of the message channel, on the UI thread. The WebView
     * hands the channel only to frames of the endpoint's origin; the
     * listener still answers the main frame only (like iOS) and checks the
     * origin against the endpoint configured now.
     */
    private val channelListener =
        WebViewCompat.WebMessageListener { _, message, sourceOrigin, isMainFrame, replyProxy ->
            val call = BridgeMessage.parse(message.data) ?: return@WebMessageListener
            val reply = Reply { result, error ->
                runOnUiThread { replyProxy.postMessage(BridgeMessage.reply(call.id, result, error)) }
            }
            if (!isMainFrame || !BridgeOrigin.isAllowed(sourceOrigin.toString(), endpointUrl())) {
                reply.send(null, "forbidden")
                return@WebMessageListener
            }
            when (call.method) {
                "getDeviceInfo" -> reply.send(deviceInfo(), null)
                "showToast" -> { toast(call.text); reply.send(null, null) }
                "scanBarcode" -> scan(reply)
                "getPushToken" -> pushToken(reply)
                "biometricConfirm" -> confirmBiometric(call.reason, reply)
                else -> reply.send(null, "unsupported")
            }
        }

    private fun askForEndpoint() {
        val input = EditText(this).apply {
            hint = getString(R.string.dialog_endpoint_hint)
            setText(endpointUrl() ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.dialog_endpoint_title))
            .setView(input)
            .setCancelable(endpointUrl() != null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val url = input.text.toString().trim()
                if (url.isNotEmpty()) {
                    saveEndpoint(url)
                    loadEndpoint(url)
                }
            }
            .setNeutralButton(R.string.menu_qr_onboarding) { _, _ -> launchQrOnboarding() }
            .show()
    }

    private fun launchQrOnboarding() {
        qrOnboardingLauncher.launch(ScanOptions().apply {
            setPrompt(getString(R.string.qr_onboarding_prompt))
            setBeepEnabled(false)
            setOrientationLocked(false)
        })
    }

    private fun loadAsset(name: String): String =
        assets.open(name).bufferedReader().use { it.readText() }

    /**
     * Settle a pending bridge promise of the fallback transport through
     * `__a2u5BridgeResolve`. [callOrigin] is the main frame's origin when
     * the call was made: a late answer (a scan, a biometric prompt) after
     * the main frame navigated elsewhere would reach a page that never
     * asked — and `__a2u5BridgeResolve` is writable by that page — so it is
     * dropped unless the main frame still has that origin.
     */
    private fun resolveBridge(id: String, callOrigin: String?, result: Any?, error: String?) {
        val errorLiteral = if (error == null) "null" else JSONObject.quote(error)
        val js = "window.__a2u5BridgeResolve(${JSONObject.quote(id)}, " +
            "${BridgeMessage.literal(result)}, $errorLiteral)"
        runOnUiThread {
            if (!BridgeOrigin.isSameOrigin(webView.url, callOrigin)) {
                Log.w(TAG, "Bridge answer $id dropped: the main frame left $callOrigin")
                return@runOnUiThread
            }
            webView.evaluateJavascript(js, null)
        }
    }

    /**
     * Where the answer to one bridge call goes: the calling frame's reply
     * proxy (message channel) or `__a2u5BridgeResolve` (fallback). [result]
     * is null, a String, a Boolean or a JSONObject (see BridgeMessage).
     */
    private fun interface Reply {
        fun send(result: Any?, error: String?)
    }

    // The bridge methods, shared by both transports.

    private fun deviceInfo(): JSONObject =
        JSONObject()
            .put("platform", "android")
            .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("osVersion", Build.VERSION.RELEASE)
            .put("appVersion", BuildConfig.VERSION_NAME)

    private fun toast(text: String) {
        runOnUiThread {
            Toast.makeText(this@MainActivity, text, Toast.LENGTH_SHORT).show()
        }
    }

    private fun scan(reply: Reply) {
        runOnUiThread {
            if (pendingScan != null) {
                reply.send(null, "busy")
                return@runOnUiThread
            }
            pendingScan = reply
            scanLauncher.launch(ScanOptions().apply {
                setBeepEnabled(false)
                setOrientationLocked(false)
            })
        }
    }

    private fun pushToken(reply: Reply) {
        val token = PushService.storedToken(this@MainActivity)
        if (token != null) reply.send(token, null) else reply.send(null, "unavailable")
    }

    private fun confirmBiometric(reason: String, reply: Reply) {
        runOnUiThread {
            AppLock.confirm(this@MainActivity, reason,
                onResult = { ok -> reply.send(ok, null) },
                onUnavailable = { reply.send(null, "unavailable") })
        }
    }

    /**
     * Fallback transport of bridge contract v1, for a WebView without
     * WEB_MESSAGE_LISTENER — runs on a WebView worker thread.
     *
     * `addJavascriptInterface` hands `__a2u5Android` to every page and every
     * frame, so each method first checks that the main frame may use the
     * bridge and throws otherwise: the page sees a JS error, the shim a
     * rejected promise.
     */
    inner class NativeBridge {

        private fun requireAllowed() {
            if (!bridgeAllowed) throw SecurityException("forbidden")
        }

        /** The answer's way back, bound to the main frame's origin at call time. */
        private fun replyTo(id: String): Reply {
            val callOrigin = mainFrameOrigin
            return Reply { result, error -> resolveBridge(id, callOrigin, result, error) }
        }

        @JavascriptInterface
        fun platformInfo(): String {
            requireAllowed()
            return deviceInfo().toString()
        }

        @JavascriptInterface
        fun showToast(text: String) {
            requireAllowed()
            toast(text)
        }

        @JavascriptInterface
        fun scanBarcode(id: String) {
            requireAllowed()
            scan(replyTo(id))
        }

        @JavascriptInterface
        fun getPushToken(id: String) {
            requireAllowed()
            pushToken(replyTo(id))
        }

        @JavascriptInterface
        fun biometricConfirm(id: String, reason: String) {
            requireAllowed()
            confirmBiometric(reason, replyTo(id))
        }
    }

    companion object {
        private const val PREFS = "shell_prefs"
        private const val KEY_URL = "endpoint_url"
        private const val MENU_ENDPOINT = 1
        private const val MENU_QR_ONBOARDING = 2
        private const val MENU_APP_LOCK = 3
        private const val BACKGROUND_RELOAD_MS = 30L * 60 * 1000
        private const val TAG = "Abap2UI5Shell"

        /** The message channel's object in the page; private like `__a2u5Android`. */
        private const val CHANNEL = "__a2u5AndroidChannel"
    }
}
