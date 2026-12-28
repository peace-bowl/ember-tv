package com.serban.hearthlauncher.data

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

data class AppEntry(
    val packageName: String,
    val label: String,
    val banner: Bitmap?,
    val icon: Bitmap?,
    @ColorInt val accentColor: Int,
    val isPinned: Boolean,
    val isHidden: Boolean,
)

class AppRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val pm: PackageManager = context.packageManager

    init {
        applyV3DefaultsIfNeeded()
    }

    private fun applyV3DefaultsIfNeeded() {
        if (!prefs.getBoolean(KEY_V3_DEFAULTS, false)) {
            val hidden = loadHiddenSet().toMutableSet()
            hidden.add("com.android.tv.settings")
            prefs.edit()
                .putStringSet(KEY_HIDDEN, hidden)
                .putBoolean(KEY_V3_DEFAULTS, true)
                .apply()
        }
    }

    fun isDarkEditorialMode(): Boolean = prefs.getBoolean(KEY_DARK_EDITORIAL, false)

    fun toggleDarkEditorialMode(): Boolean {
        val next = !isDarkEditorialMode()
        prefs.edit().putBoolean(KEY_DARK_EDITORIAL, next).apply()
        return next
    }

    fun loadPinnedOrder(): List<String> {
        val raw = prefs.getString(KEY_PINNED, "").orEmpty()
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun loadCustomOrder(): List<String> {
        val raw = prefs.getString(KEY_CUSTOM_ORDER, "").orEmpty()
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun loadHiddenSet(): Set<String> {
        return prefs.getStringSet(KEY_HIDDEN, emptySet()).orEmpty().toSet()
    }

    fun togglePin(packageName: String) {
        val current = loadPinnedOrder().toMutableList()
        if (current.contains(packageName)) {
            current.remove(packageName)
        } else {
            current.add(packageName)
        }
        prefs.edit().putString(KEY_PINNED, current.joinToString(",")).apply()
    }

    fun moveApp(packageName: String, delta: Int, visiblePackages: List<String>) {
        val pinnedOrder = loadPinnedOrder()
        val pinnedSet = pinnedOrder.toSet()
        if (packageName in pinnedSet) {
            val pinnedVisible = visiblePackages.filter { it in pinnedSet }.toMutableList()
            val idx = pinnedVisible.indexOf(packageName)
            if (idx < 0) return
            val target = (idx + delta).coerceIn(0, pinnedVisible.lastIndex)
            if (target == idx) return
            val item = pinnedVisible.removeAt(idx)
            pinnedVisible.add(target, item)
            val updatedPinned = pinnedVisible + pinnedOrder.filter { it !in pinnedVisible }
            prefs.edit().putString(KEY_PINNED, updatedPinned.joinToString(",")).apply()
        } else {
            val unpinnedVisible = visiblePackages.filter { it !in pinnedSet }.toMutableList()
            val idx = unpinnedVisible.indexOf(packageName)
            if (idx < 0) return
            val target = (idx + delta).coerceIn(0, unpinnedVisible.lastIndex)
            if (target == idx) return
            val item = unpinnedVisible.removeAt(idx)
            unpinnedVisible.add(target, item)
            prefs.edit().putString(KEY_CUSTOM_ORDER, unpinnedVisible.joinToString(",")).apply()
        }
    }

    fun hideApp(packageName: String) {
        val hidden = loadHiddenSet().toMutableSet()
        hidden.add(packageName)
        val pinned = loadPinnedOrder().toMutableList()
        pinned.remove(packageName)
        prefs.edit()
            .putStringSet(KEY_HIDDEN, hidden)
            .putString(KEY_PINNED, pinned.joinToString(","))
            .apply()
    }

    fun unhideApp(packageName: String) {
        val hidden = loadHiddenSet().toMutableSet()
        hidden.remove(packageName)
        prefs.edit().putStringSet(KEY_HIDDEN, hidden).apply()
    }

    fun getRecentlyActivePackages(windowMs: Long = 20 * 60 * 1000L): Set<String> {
        return runCatching {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                ?: return emptySet()
            val now = System.currentTimeMillis()
            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - windowMs, now)
                ?: return emptySet()
            val self = context.packageName
            stats.filter { it.lastTimeUsed >= now - windowMs && it.packageName != self }
                .mapTo(mutableSetOf()) { it.packageName }
        }.getOrDefault(emptySet())
    }

    fun getSystemSummary(): String {
        val freeStorageGb = runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            val bytes = stat.availableBlocksLong * stat.blockSizeLong
            String.format(Locale.US, "%.1f GB free", bytes / (1024.0 * 1024.0 * 1024.0))
        }.getOrNull()

        val availRamMb = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return@runCatching null
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            "${info.availMem / (1024 * 1024)} MB RAM free"
        }.getOrNull()

        return listOfNotNull(freeStorageGb, availRamMb).joinToString(" · ").ifBlank {
            "System controls & display preferences"
        }
    }

    suspend fun loadApps(): List<AppEntry> = withContext(Dispatchers.IO) {
        val selfPackage = context.packageName
        val pinnedOrder = loadPinnedOrder()
        val pinnedIndex = pinnedOrder.withIndex().associate { it.value to it.index }
        val customOrder = loadCustomOrder()
        val customIndex = customOrder.withIndex().associate { it.value to it.index }
        val hiddenSet = loadHiddenSet()

        val resolveMap = linkedMapOf<String, ResolveInfo>()

        val leanbackIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        }
        pm.queryIntentActivities(leanbackIntent, 0).forEach { info ->
            val pkg = info.activityInfo.packageName
            if (pkg != selfPackage && !resolveMap.containsKey(pkg)) {
                resolveMap[pkg] = info
            }
        }

        val standardIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        pm.queryIntentActivities(standardIntent, 0).forEach { info ->
            val pkg = info.activityInfo.packageName
            if (pkg != selfPackage && !resolveMap.containsKey(pkg)) {
                resolveMap[pkg] = info
            }
        }

        val entries = resolveMap.values.map { info ->
            val pkg = info.activityInfo.packageName
            val label = info.loadLabel(pm).toString().ifBlank { pkg }

            val bannerDrawable = runCatching {
                info.activityInfo.loadBanner(pm) ?: pm.getApplicationBanner(pkg)
            }.getOrNull()

            val iconDrawable = runCatching {
                info.loadIcon(pm)
            }.getOrNull()

            val rawBanner = bannerDrawable?.let { drawableToBitmap(it, BANNER_W, BANNER_H) }
            val roundedBanner = rawBanner?.let { roundBitmap(it, BANNER_W, BANNER_H, CORNER_PX) }
            val iconBitmap = iconDrawable?.let { drawableToBitmap(it, ICON_SIZE, ICON_SIZE) }
            val accent = extractAccentColor(rawBanner ?: iconBitmap)

            AppEntry(
                packageName = pkg,
                label = label,
                banner = roundedBanner,
                icon = iconBitmap,
                accentColor = accent,
                isPinned = pinnedIndex.containsKey(pkg),
                isHidden = hiddenSet.contains(pkg),
            )
        }

        entries.sortedWith(
            compareBy<AppEntry> { !it.isPinned }
                .thenBy { pinnedIndex[it.packageName] ?: Int.MAX_VALUE }
                .thenBy { customIndex[it.packageName] ?: Int.MAX_VALUE }
                .thenBy { it.label.lowercase() }
        )
    }

    fun launchApp(packageName: String) {
        val intent = pm.getLeanbackLaunchIntentForPackage(packageName)
            ?: pm.getLaunchIntentForPackage(packageName)
            ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        runCatching { context.startActivity(intent) }
    }

    fun resumeOrLaunchApp(packageName: String) {
        val intent = pm.getLeanbackLaunchIntentForPackage(packageName)
            ?: pm.getLaunchIntentForPackage(packageName)
            ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        runCatching { context.startActivity(intent) }
    }

    fun isPackageInstalled(packageName: String): Boolean {
        return runCatching { pm.getPackageInfo(packageName, 0) }.isSuccess
    }

    fun openAppInfo(packageName: String) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun openBluetoothSettings() {
        val btIntent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (btIntent.resolveActivity(pm) != null) {
            runCatching { context.startActivity(btIntent) }
        } else {
            openSystemSettings()
        }
    }

    fun openSystemSettings() {
        val intent = Intent(Settings.ACTION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun registerPackageReceiver(onChanged: () -> Unit): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                onChanged()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        return receiver
    }

    private fun drawableToBitmap(drawable: Drawable, maxWidth: Int, maxHeight: Int): Bitmap? {
        return runCatching {
            if (drawable is BitmapDrawable && drawable.bitmap != null) {
                val src = drawable.bitmap
                if (src.width <= maxWidth && src.height <= maxHeight) {
                    return src.copy(Bitmap.Config.ARGB_8888, false)
                }
                val scale = minOf(maxWidth.toFloat() / src.width, maxHeight.toFloat() / src.height)
                val targetW = (src.width * scale).toInt().coerceAtLeast(1)
                val targetH = (src.height * scale).toInt().coerceAtLeast(1)
                return Bitmap.createScaledBitmap(src, targetW, targetH, true)
            }
            val intrinsicW = drawable.intrinsicWidth.takeIf { it > 0 } ?: maxWidth
            val intrinsicH = drawable.intrinsicHeight.takeIf { it > 0 } ?: maxHeight
            val scale = minOf(maxWidth.toFloat() / intrinsicW, maxHeight.toFloat() / intrinsicH)
            val targetW = (intrinsicW * scale).toInt().coerceAtLeast(1)
            val targetH = (intrinsicH * scale).toInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            bitmap
        }.getOrNull()
    }

    private fun roundBitmap(src: Bitmap, outW: Int, outH: Int, radius: Float): Bitmap {
        val output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                val scale = maxOf(outW.toFloat() / src.width, outH.toFloat() / src.height)
                val dx = (outW - src.width * scale) * 0.5f
                val dy = (outH - src.height * scale) * 0.5f
                val matrix = Matrix().apply {
                    setScale(scale, scale)
                    postTranslate(dx, dy)
                }
                setLocalMatrix(matrix)
            }
        }
        canvas.drawRoundRect(RectF(0f, 0f, outW.toFloat(), outH.toFloat()), radius, radius, paint)
        return output
    }

    @ColorInt
    private fun extractAccentColor(bitmap: Bitmap?): Int {
        if (bitmap == null) return DEFAULT_TERRACOTTA
        val swatch = runCatching {
            val palette = Palette.from(bitmap).maximumColorCount(12).generate()
            palette.mutedSwatch
                ?: palette.vibrantSwatch
                ?: palette.lightMutedSwatch
                ?: palette.dominantSwatch
        }.getOrNull() ?: return DEFAULT_TERRACOTTA

        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(swatch.rgb, hsl)
        hsl[1] = hsl[1].coerceIn(0.18f, 0.48f)
        hsl[2] = hsl[2].coerceIn(0.32f, 0.56f)
        return ColorUtils.HSLToColor(hsl)
    }

    companion object {
        const val DEFAULT_TERRACOTTA = 0xFFD97757.toInt()
        private const val PREFS_NAME = "hearth_launcher_prefs"
        private const val KEY_PINNED = "pinned_packages"
        private const val KEY_CUSTOM_ORDER = "custom_order_packages"
        private const val KEY_HIDDEN = "hidden_packages"
        private const val KEY_DARK_EDITORIAL = "dark_editorial_mode"
        private const val KEY_V3_DEFAULTS = "v3_defaults_applied"
        private const val BANNER_W = 384
        private const val BANNER_H = 216
        private const val ICON_SIZE = 112
        private const val CORNER_PX = 28f
    }
}
