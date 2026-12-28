package com.serban.hearthlauncher.data

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.Executors

class HearthSnapshotService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var backdropRepository: BackdropRepository
    private var powerManager: PowerManager? = null

    private var currentAppPkg: String? = null
    private val lastCaptureTime = HashMap<String, Long>()

    private val captureRunnable = object : Runnable {
        override fun run() {
            val pkg = currentAppPkg ?: return
            if (powerManager?.isInteractive == false) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return

            val now = System.currentTimeMillis()
            val last = lastCaptureTime[pkg] ?: 0L
            if (now - last >= MIN_CAPTURE_INTERVAL_MS) {
                takeSnapshotFor(pkg)
            }

            if (currentAppPkg == pkg) {
                handler.postDelayed(this, REFRESH_INTERVAL_MS)
            }
        }
    }

    private fun takeSnapshotFor(pkg: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            executor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val hardwareBuffer = screenshot.hardwareBuffer
                    var softBitmap: Bitmap? = null
                    try {
                        val hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
                            ?: return
                        softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        hwBitmap.recycle()
                    } finally {
                        hardwareBuffer.close()
                    }

                    val captured = softBitmap ?: return
                    if (isMostlyBlack(captured)) {
                        captured.recycle()
                        return
                    }

                    val saved = backdropRepository.saveAppSnapshot(pkg, captured)
                    if (saved) {
                        lastCaptureTime[pkg] = System.currentTimeMillis()
                        val intent = Intent(BackdropRepository.ACTION_LIVE_BACKDROP_UPDATED).apply {
                            setPackage(packageName)
                            putExtra(BackdropRepository.EXTRA_PACKAGE_NAME, pkg)
                        }
                        sendBroadcast(intent)
                    }
                    captured.recycle()
                }

                override fun onFailure(errorCode: Int) {
                    // DRM/secure windows or transient errors are silently skipped.
                }
            },
        )
    }

    override fun onCreate() {
        super.onCreate()
        backdropRepository = BackdropRepository(applicationContext)
        powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return

        if (pkg == packageName || pkg in STOP_PACKAGES) {
            currentAppPkg = null
            handler.removeCallbacks(captureRunnable)
            return
        }
        if (pkg in IGNORED_OVERLAY_PACKAGES) return

        currentAppPkg = pkg
        handler.removeCallbacks(captureRunnable)
        handler.postDelayed(captureRunnable, INITIAL_CAPTURE_DELAY_MS)
    }

    override fun onInterrupt() {
        currentAppPkg = null
        handler.removeCallbacks(captureRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        currentAppPkg = null
        handler.removeCallbacks(captureRunnable)
        executor.shutdownNow()
    }

    private fun isMostlyBlack(bitmap: Bitmap): Boolean {
        val cols = 16
        val rows = 9
        var sumLuma = 0.0
        var brightPixels = 0
        var samples = 0
        for (y in 0 until rows) {
            val py = ((y + 0.5f) / rows * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
            for (x in 0 until cols) {
                val px = ((x + 0.5f) / cols * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
                val pixel = bitmap.getPixel(px, py)
                val luma = 0.299 * Color.red(pixel) + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel)
                sumLuma += luma
                if (luma > 22.0) brightPixels++
                samples++
            }
        }
        val meanLuma = sumLuma / samples.coerceAtLeast(1)
        return meanLuma < 5.0 || brightPixels < 4
    }

    companion object {
        private const val INITIAL_CAPTURE_DELAY_MS = 1200L
        private const val REFRESH_INTERVAL_MS = 4000L
        private const val MIN_CAPTURE_INTERVAL_MS = 3000L

        private val STOP_PACKAGES = setOf(
            "com.google.android.apps.tv.dreamx",
            "com.google.android.backdrop",
        )

        private val IGNORED_OVERLAY_PACKAGES = setOf(
            "com.android.systemui",
            "android",
            "com.google.android.inputmethod.latin",
            "com.google.android.katniss",
        )
    }
}
