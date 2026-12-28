package com.pleaseinconvenienceme.pim

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Opens the challenge over a restricted app, and makes sure a blocked launch is never silent.
 *
 * PIM opens the challenge from the background, which Android used to allow because the user
 * granted "display over other apps". Android 17 QPR2 (December 2026) added a check that runs
 * before that permission is looked at (DifferentDisplayLaunchCheck in the framework). It blocks
 * the launch unless the app has a live activity, had focus in the last 3 seconds, or has a
 * window visible on screen. startActivity() reports nothing when that happens, so the restricted
 * app simply stayed open with no challenge.
 *
 * Two parts:
 *  1. On Android 17+, put up a tiny invisible window first and launch once it is on screen.
 *     Having a visible window exempts PIM from the check.
 *  2. If the challenge still isn't up shortly after, cover the restricted app with a blocking
 *     screen and try again from there. This works for any cause and any Android version.
 *
 * All window state lives on the main thread; the public functions may be called from any thread.
 */
class ChallengeLauncher(
    private val context: Context,
    private val mainHandler: Handler,
) {
    private companion object {
        const val ANDROID_17 = 37
        // The window counts as visible only once the system has put its first frame on screen,
        // which happens just after we draw it. Launching too early would be blocked.
        const val LAUNCH_AFTER_DRAW_MS = 80L
        // Launch anyway if the tiny window never reports a draw.
        const val DRAW_TIMEOUT_MS = 400L
        // How long the challenge gets to appear before the restricted app is covered.
        const val COVER_AFTER_MS = 1_000L
        // How often to check whether the challenge has appeared behind the cover.
        const val COVER_CHECK_MS = 100L
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    // The restricted app that needs a challenge right now, or null. Written by the polling
    // thread, read on the main thread.
    @Volatile private var neededFor: String? = null
    // Package the cover is showing for. Written on the main thread, read by the polling thread.
    @Volatile private var coverPackage: String? = null

    // Main thread only:
    private var tinyWindow: View? = null
    private var cover: View? = null
    private var pendingLaunch: Runnable? = null
    private var pendingCheck: Runnable? = null

    /** Open the challenge described by [intent] over [packageName]. */
    fun launch(intent: Intent, appName: String, packageName: String) {
        neededFor = packageName
        mainHandler.post {
            if (TaskActivity.isActive.get()) return@post
            when {
                // Without the overlay permission neither window is possible.
                !Settings.canDrawOverlays(context) -> start(intent)
                // The cover is itself a visible window, so the tiny one isn't needed.
                cover != null -> start(intent)
                else -> {
                    if (Build.VERSION.SDK_INT >= ANDROID_17) startBehindTinyWindow(intent) else start(intent)
                    scheduleCheck(intent, appName, packageName)
                }
            }
        }
    }

    /**
     * Called after every poll with the restricted app that still needs a challenge, or null.
     * Takes the cover down as soon as the user leaves the app or is allowed into it.
     */
    fun update(packageNeedingChallenge: String?) {
        neededFor = packageNeedingChallenge
        val covered = coverPackage ?: return
        if (covered != packageNeedingChallenge) {
            mainHandler.post { if (coverPackage != neededFor) removeCover("left") }
        }
    }

    /** Remove everything. Main thread. */
    fun shutDown() {
        neededFor = null
        pendingCheck?.let { mainHandler.removeCallbacks(it) }
        pendingCheck = null
        removeTinyWindow()
        removeCover("shutdown")
    }

    private fun start(intent: Intent) {
        try {
            context.startActivity(intent, ActivityOptions.makeCustomAnimation(context, 0, 0).toBundle())
        } catch (e: Exception) {
            android.util.Log.e("PIM", "challenge launch failed", e)
        }
    }

    private fun startBehindTinyWindow(intent: Intent) {
        removeTinyWindow()
        val view = View(context).apply { setBackgroundColor(0x01000000) }
        val params = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        val launchNow = Runnable {
            pendingLaunch = null
            // The system decides during this call, so the window can go right after it.
            start(intent)
            removeTinyWindow()
        }
        pendingLaunch = launchNow

        var drawn = false
        view.viewTreeObserver.addOnDrawListener(ViewTreeObserver.OnDrawListener {
            if (!drawn) {
                drawn = true
                if (pendingLaunch === launchNow) {
                    mainHandler.removeCallbacks(launchNow)
                    mainHandler.postDelayed(launchNow, LAUNCH_AFTER_DRAW_MS)
                }
            }
        })

        try {
            windowManager.addView(view, params)
            tinyWindow = view
            mainHandler.postDelayed(launchNow, DRAW_TIMEOUT_MS)
        } catch (e: Exception) {
            android.util.Log.w("PIM", "tiny window refused, launching without it", e)
            launchNow.run()
        }
    }

    private fun removeTinyWindow() {
        pendingLaunch?.let { mainHandler.removeCallbacks(it) }
        pendingLaunch = null
        tinyWindow?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        tinyWindow = null
    }

    private fun scheduleCheck(intent: Intent, appName: String, packageName: String) {
        pendingCheck?.let { mainHandler.removeCallbacks(it) }
        val check = Runnable {
            pendingCheck = null
            // Opened normally, or the user already left the app: nothing to cover.
            if (TaskActivity.isActive.get() || neededFor != packageName) return@Runnable
            android.util.Log.w("PIM", "challenge did not open, covering the app")
            MonitorEventLog.log(context, "challenge-blocked $appName, covering")
            showCover(intent, appName, packageName)
        }
        pendingCheck = check
        mainHandler.postDelayed(check, COVER_AFTER_MS)
    }

    private val coverCheck = object : Runnable {
        override fun run() {
            if (cover == null) return
            if (TaskActivity.isActive.get()) removeCover("challenge opened")
            else mainHandler.postDelayed(this, COVER_CHECK_MS)
        }
    }

    private fun showCover(intent: Intent, appName: String, packageName: String) {
        if (cover != null) return
        removeTinyWindow()
        val view = buildCover(intent, appName)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Focusable on purpose: it closes the restricted app's keyboard and stops Back from
            // reaching the app. Home and recents still work, and leaving removes the cover.
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.OPAQUE
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Reach under the system bars and camera cutout so nothing of the app shows.
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        try {
            windowManager.addView(view, params)
        } catch (e: Exception) {
            android.util.Log.e("PIM", "cover refused", e)
            return
        }
        cover = view
        coverPackage = packageName
        mainHandler.postDelayed(coverCheck, COVER_CHECK_MS)
        // With the cover on screen PIM has a visible window, so try once more right away. The
        // regular polling keeps retrying after that for as long as the cover is needed.
        mainHandler.postDelayed({
            if (cover === view && !TaskActivity.isActive.get()) start(intent)
        }, DRAW_TIMEOUT_MS)
    }

    private fun removeCover(reason: String) {
        mainHandler.removeCallbacks(coverCheck)
        val view = cover ?: return
        cover = null
        coverPackage = null
        MonitorEventLog.log(context, "cover-removed ($reason)")
        try { windowManager.removeView(view) } catch (_: Exception) {}
    }

    @SuppressLint("SetTextI18n")
    private fun buildCover(intent: Intent, appName: String): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        fun text(value: String, sizeSp: Float, bold: Boolean) = TextView(context).apply {
            text = value
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

        fun button(label: String, filled: Boolean, onClick: () -> Unit) = text(label, 18f, true).apply {
            setPadding(dp(24), dp(14), dp(24), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = 28 * density
                if (filled) setColor(0xFFFFFFFF.toInt()) else setStroke(dp(2), 0xFFFFFFFF.toInt())
            }
            if (filled) setTextColor(0xFF006492.toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

        fun spaced(top: Int) = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(top) }

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF006492.toInt())
            setPadding(dp(32), dp(48), dp(32), dp(48))
            // Swallow taps so none reach the app underneath.
            isClickable = true
            addView(text("$appName is restricted", 26f, true), spaced(0))
            // "May have": the cover also appears if the challenge is only slow to open.
            addView(text("Android may have blocked PIM's challenge. Tap below to open it.", 17f, false), spaced(12))
            addView(button("Open challenge", filled = true) { start(intent) }, spaced(36))
            addView(button("Go to home screen", filled = false) { goHome() }, spaced(14))
        }
    }

    private fun goHome() {
        try {
            context.startActivity(Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
        } catch (e: Exception) {
            android.util.Log.e("PIM", "could not open home", e)
        }
        // The cover comes down when polling sees the home screen, not here: if the launch was
        // refused, the restricted app must stay covered.
    }
}
