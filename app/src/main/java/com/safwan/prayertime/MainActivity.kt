package com.safwan.prayertime

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.util.Locale

/**
 * Thin native shell around the offline Salat & Qibla web app.
 *
 * All product logic (prayer time math, Qibla bearing, city database,
 * settings, i18n) lives in assets/index.html and runs entirely inside the
 * WebView. This class bridges the things the web app cannot do on its own
 * from inside a WebView sandbox:
 *
 *  1. Android's runtime location permission — the web app's own
 *     `navigator.geolocation.getCurrentPosition()` call surfaces here as
 *     [WebChromeClient.onGeolocationPermissionsShowPrompt]; we ask Android
 *     for permission and only then answer the web app's prompt.
 *  2. Loading the local asset and turning on JS/DOM storage, which are off
 *     by default for a raw WebView.
 *  3. The home-screen widget's data — via [NativeBridge], addJavascriptInterface'd
 *     in as `NativeBridge` (see index.html's syncPrayerDataToNative()).
 *  4. The Qibla compass — index.html's startCompassNative()/stopCompassNative()
 *     (see index.html's Qibla Compass JS) hand off to [QiblaSensorController]
 *     + [QiblaCompassView], a real SensorManager-driven compass overlaid
 *     exactly on top of the WebView's `#qibla-compass-stack` element via
 *     [qiblaOverlay]. Position/size come from [NativeBridge.qiblaRingRect];
 *     visibility/theme from [NativeBridge.qiblaVisible].
 */
class MainActivity : AppCompatActivity(), QiblaSensorController.Listener {

    lateinit var webView: WebView
        private set

    private lateinit var rootContainer: FrameLayout
    private lateinit var statusBarScrim: View
    private lateinit var contentContainer: FrameLayout
    private lateinit var qiblaOverlay: FrameLayout
    private lateinit var qiblaCompassView: QiblaCompassView
    private lateinit var qiblaSensorController: QiblaSensorController

    // Whether the Qibla screen is the currently-active WebView screen, per
    // the last NativeBridge.qiblaVisible() call — kept separately from
    // whether the sensor is actually registered right now, since onPause()/
    // onResume() stop/restart the sensor independently of this (see the
    // "app backgrounded" case in the class doc above).
    private var qiblaScreenVisible = false
    private var qiblaShowingWorking = false
    private var hasValidQiblaRect = false
    private lateinit var backPressedCallback: OnBackPressedCallback

    // True once assets/index.html has finished loading. A background GPS fix
    // can only be handed to JS after that (window.__nativeLocationApplied
    // doesn't exist before), so pushPendingLocationFix() waits for it instead
    // of consuming the fix into a page that isn't there yet.
    private var webViewPageLoaded = false

    // Held while we wait on the Android runtime permission dialog so we can
    // resume the web app's own geolocation prompt once the user answers.
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rootContainer = findViewById(R.id.root_container)
        statusBarScrim = findViewById(R.id.status_bar_scrim)
        contentContainer = findViewById(R.id.content_container)

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val i = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            val sp = statusBarScrim.layoutParams
            if (sp.height != i.top) {
                sp.height = i.top
                statusBarScrim.layoutParams = sp
            }
            val cp = contentContainer.layoutParams as FrameLayout.LayoutParams
            if (cp.leftMargin != i.left || cp.topMargin != i.top ||
                cp.rightMargin != i.right || cp.bottomMargin != i.bottom
            ) {
                cp.setMargins(i.left, i.top, i.right, i.bottom)
                contentContainer.layoutParams = cp
            }
            WindowInsetsCompat.CONSUMED
        }

        webView = findViewById(R.id.webview)
        setupWebView()

        qiblaOverlay = findViewById(R.id.qibla_overlay)
        qiblaCompassView = QiblaCompassView(this)
        qiblaOverlay.addView(
            qiblaCompassView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        // Belt-and-suspenders alongside activity_main.xml's own 0dp default
        // (see that file's comment) — the overlay's child is MATCH_PARENT,
        // so it must never be measured while ambiguously sized.
        qiblaOverlay.layoutParams = FrameLayout.LayoutParams(0, 0)
        qiblaSensorController = QiblaSensorController(this, this)

        // Always load: a recreated Activity gets a fresh, empty WebView, and all
        // app state lives in localStorage, so reloading is both safe and required.
        webView.loadUrl("file:///android_asset/index.html")

        // Only intercept back when the WebView is on an overlay screen
        // (settings/onboard/citypicker). Leaving isEnabled = false on base
        // tabs preserves Android 13–17 predictive-back animations natively.
        backPressedCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, backPressedCallback)
    }

    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true          // required for localStorage (saved settings/location)
            setGeolocationEnabled(true)
            allowFileAccess = true
            allowContentAccess = true
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT

            // Accessibility (item 7): respect the system "Font size" setting
            // instead of rendering the WebView content at a fixed size
            // regardless of it. textZoom is a percentage; clamped so an
            // extreme system setting doesn't blow the layout apart before
            // the CSS-side overflow protections (see index.html) even get
            // a chance to help.
            textZoom = (resources.configuration.fontScale * 100f)
                .toInt()
                .coerceIn(100, 150)
        }

        // The app is a single local page (assets/index.html) with one
        // deliberate exception: the "See Reference" link on the Prohibited
        // Times card, which points at an external hadith source. Anything
        // http(s) is handed off to the system browser via ACTION_VIEW so it
        // never replaces the app's own page inside this WebView (which has
        // no address bar or back-out affordance); the local asset itself
        // still loads through the default in-WebView path.
        //
        // Both overloads are implemented: the WebResourceRequest one is
        // what API 24+ actually calls, but minSdk here is 21, and on
        // 21–23 the system only ever calls the deprecated String-URL
        // overload — silently skipping it would mean external links keep
        // opening in-WebView on those OS versions.
        webView.webViewClient = object : WebViewClient() {
            private fun handleExternal(url: Uri): Boolean {
                if (url.scheme == "http" || url.scheme == "https") {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, url))
                    } catch (_: ActivityNotFoundException) {
                        // No browser installed — swallow rather than crash or
                        // replace the app's local asset inside WebView.
                    }
                    return true
                }
                return false
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: android.webkit.WebResourceRequest
            ): Boolean = handleExternal(request.url)

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                handleExternal(Uri.parse(url))

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                webViewPageLoaded = true
                // A fix may have arrived while the app was closed (or before
                // this page finished loading on a cold start) — its JS handler
                // only exists now, so this is the first moment it can be applied.
                pushPendingLocationFix()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String,
                callback: GeolocationPermissions.Callback
            ) {
                if (hasLocationPermission()) {
                    callback.invoke(origin, true, false)
                } else {
                    // Deny any prior unanswered callback before stashing the new one.
                    pendingGeoCallback?.invoke(pendingGeoOrigin, false, false)
                    pendingGeoOrigin = origin
                    pendingGeoCallback = callback
                    ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        ),
                        LOCATION_PERMISSION_REQUEST_CODE
                    )
                }
            }
        }

        webView.addJavascriptInterface(NativeBridge(this), "NativeBridge")
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == LOCATION_PERMISSION_REQUEST_CODE) {
            val granted = hasLocationPermission()
            pendingGeoCallback?.invoke(pendingGeoOrigin, granted, false)
            pendingGeoOrigin = null
            pendingGeoCallback = null
        } else if (requestCode == BACKGROUND_LOCATION_PERMISSION_REQUEST_CODE) {
            // The "Allow all the time" overlay may not fire a WebView visibilitychange,
            // so tell the page to re-check the Auto Location Update permission hint.
            webView.evaluateJavascript(
                "if (typeof window.__refreshAutoLocationSettings === 'function') window.__refreshAutoLocationSettings();",
                null
            )
        }
    }

    /** True if either precise (FINE) or approximate (COARSE) location is
     *  granted. Deliberately accepts COARSE alone: Android 12+ lets a user
     *  choose "Approximate location" via the split permission dialog, and
     *  prayer-time math doesn't need meter-level precision — a few km of
     *  slack changes nothing astronomically. Treating that choice as "no
     *  permission" would wrongly reject a user who did grant location
     *  access, just not the more precise kind. */
    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    /** [NativeBridge.requestBackgroundLocationPermission] — Settings >
     *  Auto Location Update. Android requires ACCESS_BACKGROUND_LOCATION
     *  to be requested in its OWN separate dialog, never bundled with
     *  the foreground fine/coarse request (the system silently ignores
     *  it otherwise), and it only exists at all on API 29+. Foreground
     *  location must already be granted first — if it isn't, this is a
     *  no-op; the existing GPS onboarding flow already covers asking
     *  for that. */
    fun requestBackgroundLocation() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!hasLocationPermission()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
            BACKGROUND_LOCATION_PERMISSION_REQUEST_CODE
        )
    }

    override fun onPause() {
        webView.onPause()
        // Mirrors the JS compass's own battery hygiene: unregister the
        // sensor whenever the activity isn't in the foreground, regardless
        // of whether the Qibla screen is still the active WebView screen —
        // onResume() re-registers it if qiblaScreenVisible is still true.
        qiblaSensorController.stop()
        qiblaCompassView.stop()
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::qiblaSensorController.isInitialized) {
            qiblaSensorController.refreshDisplayRotation()
        }
        if (qiblaScreenVisible && ::webView.isInitialized) {
            webView.post {
                webView.evaluateJavascript(
                    "if (typeof window.__qiblaNativeRefreshRect === 'function') window.__qiblaNativeRefreshRect();",
                    null
                )
            }
        }
    }

    override fun onDestroy() {
        pendingGeoCallback?.invoke(pendingGeoOrigin, false, false)
        pendingGeoOrigin = null
        pendingGeoCallback = null
        if (::qiblaSensorController.isInitialized) qiblaSensorController.stop()
        if (::qiblaCompassView.isInitialized) qiblaCompassView.stop()
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("NativeBridge")
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        // Widget may have been resized/added while the app was backgrounded;
        // cheap to just push the latest known state again.
        WidgetUpdater.refreshAll(this)
        if (qiblaScreenVisible) {
            qiblaCompassView.resetHeading()
            qiblaCompassView.start()
            qiblaSensorController.start()
            // The overlay's position may be stale (e.g. a rotation that
            // happened while backgrounded) — ask JS to re-measure and
            // re-send #qibla-compass-stack's rect rather than trusting the
            // last one we have.
            webView.evaluateJavascript("if (typeof window.__qiblaNativeRefreshRect === 'function') window.__qiblaNativeRefreshRect();", null)
        }
        // Settings > Auto Location Update may have taken a fresh GPS fix while
        // the app was closed — hand it to JS before anything else re-renders.
        pushPendingLocationFix()
    }

    /**
     * A background GPS refresh (LocationRefreshScheduler) writes the new
     * location into SharedPreferences, but the WebView's JS keeps its own
     * copy of lat/lon in localStorage and re-sends it to us on every
     * renderHome() — so without this hand-off the next render would quietly
     * overwrite the fresh fix with the stale coordinates, and the on-screen
     * times would stay pointed at wherever the user used to be.
     *
     * The flag is cleared as soon as it's consumed, so a fix is applied once.
     * JS ignores the call unless it's in "gps" location mode, which is also
     * the only mode the native scheduler ever arms in.
     */
    private fun pushPendingLocationFix() {
        if (!::webView.isInitialized || !webViewPageLoaded) return
        val prefs = AlarmScheduler.prefs(this)
        if (!prefs.getBoolean(AlarmScheduler.KEY_PENDING_LOCATION_FIX, false)) return
        val lat = prefs.getFloat("recipe_lat", Float.NaN)
        val lon = prefs.getFloat("recipe_lon", Float.NaN)
        prefs.edit().putBoolean(AlarmScheduler.KEY_PENDING_LOCATION_FIX, false).apply()
        if (lat.isNaN() || lon.isNaN()) return
        webView.evaluateJavascript(
            "if (typeof window.__nativeLocationApplied === 'function') " +
                "window.__nativeLocationApplied(${lat.toDouble()}, ${lon.toDouble()});",
            null
        )
    }

    /** [NativeBridge.setDarkMode] — keeps native window background, system
     *  navigation bar icon tint, and Qibla compass theme synchronized with
     *  index.html's `state.darkMode` toggle. */
    fun applyNativeDarkMode(dark: Boolean) {
        if (::qiblaCompassView.isInitialized) {
            qiblaCompassView.setDarkMode(dark)
        }
        if (::rootContainer.isInitialized) {
            rootContainer.setBackgroundColor(
                ContextCompat.getColor(
                    this,
                    if (dark) R.color.qibla_paper_dark else R.color.qibla_paper_light
                )
            )
            WindowCompat.getInsetsController(window, rootContainer).isAppearanceLightNavigationBars = !dark
        }
    }

    /** [NativeBridge.setCanGoBack] — enables the back callback only when an
     *  overlay screen is active so predictive-back works on base tabs. */
    fun setCanGoBack(canGoBack: Boolean) {
        if (::backPressedCallback.isInitialized) {
            backPressedCallback.isEnabled = canGoBack
        }
    }

    /** [NativeBridge.qiblaVisible] — called whenever the Qibla screen
     *  becomes visible/hidden in the WebView. Must run on the UI thread
     *  (NativeBridge dispatches it there via runOnUiThread). */
    fun setQiblaVisible(visible: Boolean, dark: Boolean) {
        qiblaScreenVisible = visible
        qiblaShowingWorking = false
        hasValidQiblaRect = false
        applyNativeDarkMode(dark)
        if (visible) {
            val (lat, lon) = qiblaLatLon() ?: run {
                // Recipe not synced yet (e.g. onboarding not finished) —
                // nothing to bear toward; behave like "unavailable" rather
                // than showing a needle pointed at nothing.
                qiblaOverlay.visibility = android.view.View.GONE
                pushQiblaUnavailable(null)
                return
            }
            qiblaCompassView.setQiblaBearingDeg(Astro.qiblaBearing(lat, lon).toFloat())
            qiblaCompassView.setCalibrating(true)
            qiblaCompassView.resetHeading()
            qiblaSensorController.setLocation(lat, lon)
            // Reset to 0x0 and stay GONE until setQiblaRingRect() supplies
            // this visit's freshly-measured bounds.
            qiblaOverlay.layoutParams = FrameLayout.LayoutParams(0, 0)
            qiblaOverlay.translationX = 0f
            qiblaOverlay.translationY = 0f
            qiblaCompassView.start()
            qiblaSensorController.start()
        } else {
            qiblaSensorController.stop()
            qiblaCompassView.stop()
            qiblaOverlay.visibility = android.view.View.GONE
        }
    }

    /** [NativeBridge.qiblaRingRect] — positions/sizes [qiblaOverlay] to sit
     *  exactly on top of the WebView's `#qibla-compass-stack`. When width and
     *  height haven't changed (e.g. during scroll), only GPU translation is
     *  updated — avoiding `LayoutParams` allocations and layout passes. */
    fun setQiblaRingRect(leftCssPx: Float, topCssPx: Float, widthCssPx: Float, heightCssPx: Float) {
        if (widthCssPx <= 0f || heightCssPx <= 0f) return
        val density = resources.displayMetrics.density
        val widthPx = (widthCssPx * density).toInt()
        val heightPx = (heightCssPx * density).toInt()
        if (widthPx <= 0 || heightPx <= 0) return

        val lp = qiblaOverlay.layoutParams
        if (lp == null || lp.width != widthPx || lp.height != heightPx) {
            qiblaOverlay.layoutParams = FrameLayout.LayoutParams(widthPx, heightPx)
        }
        qiblaOverlay.translationX = leftCssPx * density
        qiblaOverlay.translationY = topCssPx * density
        hasValidQiblaRect = true

        if (qiblaScreenVisible) qiblaOverlay.visibility = android.view.View.VISIBLE
    }

    // ---- QiblaSensorController.Listener ----

    override fun onHeading(headingDeg: Float) {
        qiblaCompassView.setHeading(headingDeg)
        if (!qiblaShowingWorking && qiblaScreenVisible) {
            // Late-arriving reading after an unavailable timeout already
            // fired — restore the overlay cleanly if a valid rect is known.
            qiblaShowingWorking = true
            if (hasValidQiblaRect) qiblaOverlay.visibility = android.view.View.VISIBLE
            qiblaCompassView.start()
            pushQiblaWorking(calibrating = false)
        }
    }

    override fun onCalibrationStateChanged(calibrating: Boolean) {
        qiblaCompassView.setCalibrating(calibrating)
        if (!qiblaScreenVisible) return
        if (!qiblaShowingWorking) {
            qiblaShowingWorking = true
            if (hasValidQiblaRect) qiblaOverlay.visibility = android.view.View.VISIBLE
            qiblaCompassView.start()
        }
        pushQiblaWorking(calibrating)
    }

    override fun onUnavailable() {
        qiblaShowingWorking = false
        qiblaOverlay.visibility = android.view.View.GONE
        qiblaCompassView.stop()
        val (lat, lon) = qiblaLatLon() ?: (null to null)
        pushQiblaUnavailable(if (lat != null && lon != null) Astro.qiblaBearing(lat, lon) else null)
    }

    /** index.html's __qiblaNativeWorking() — hint text is resolved/localized
     *  here (native string resources) rather than in JS, per the app's
     *  bilingual requirement for native-compass text. */
    private fun pushQiblaWorking(calibrating: Boolean) {
        val hint = qiblaString(if (calibrating) R.string.qibla_calib_hint else R.string.qibla_align_hint)
        webView.evaluateJavascript(
            "if (typeof window.__qiblaNativeWorking === 'function') window.__qiblaNativeWorking(${JSONObject.quote(hint)});",
            null
        )
    }

    /** index.html's __qiblaNativeUnavailable(). [bearing] is null when there's
     *  no location on record yet either — in that case the static-bearing
     *  text is skipped (nothing to compute it from) and only the generic
     *  "unavailable" note is shown. */
    private fun pushQiblaUnavailable(bearing: Double?) {
        val note = qiblaString(R.string.qibla_compass_unavailable)
        val staticBearing = if (bearing != null) {
            qiblaString(R.string.qibla_static_bearing, Math.round(bearing).toInt())
        } else ""
        webView.evaluateJavascript(
            "if (typeof window.__qiblaNativeUnavailable === 'function') " +
                "window.__qiblaNativeUnavailable(${JSONObject.quote(note)}, ${JSONObject.quote(staticBearing)});",
            null
        )
    }

    /** Reads lat/lon straight from the already-synced recipe prefs (same
     *  SharedPreferences AlarmScheduler writes via syncRecipeAndSchedule) —
     *  deliberately not a second location-fetch path. -999f mirrors
     *  AlarmScheduler's private LAT_UNSET sentinel for "no recipe synced
     *  yet". */
    private fun qiblaLatLon(): Pair<Double, Double>? {
        val p = AlarmScheduler.prefs(this)
        val lat = p.getFloat("recipe_lat", -999f)
        if (lat == -999f) return null
        val lon = p.getFloat("recipe_lon", 0f)
        return lat.toDouble() to lon.toDouble()
    }

    /** Resolves a string in the app's in-app-selected language (index.html's
     *  `lang` state, already synced into AlarmScheduler's prefs under the
     *  "lang" key by syncPrayerData) rather than the device's system
     *  locale — the two can differ, same as index.html's own I18N.lang(). */
    private fun qiblaString(resId: Int, vararg args: Any): String {
        val lang = AlarmScheduler.prefs(this).getString("lang", "en") ?: "en"
        val config = Configuration(resources.configuration)
        config.setLocale(Locale.forLanguageTag(lang))
        return createConfigurationContext(config).resources.getString(resId, *args)
    }

    companion object {
        private const val LOCATION_PERMISSION_REQUEST_CODE = 1001
        private const val BACKGROUND_LOCATION_PERMISSION_REQUEST_CODE = 1002
    }
}
