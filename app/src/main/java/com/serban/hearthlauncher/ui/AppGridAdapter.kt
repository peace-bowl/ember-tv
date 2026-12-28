package com.serban.hearthlauncher.ui

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.serban.hearthlauncher.R
import com.serban.hearthlauncher.data.AppEntry

class AppGridAdapter(
    private val onAppFocused: (AppEntry) -> Unit,
    private val onAppClick: (AppEntry) -> Unit,
    private val onAppLongClick: (AppEntry, Int) -> Unit,
) : RecyclerView.Adapter<AppGridAdapter.TileHolder>() {

    private var items: List<AppEntry> = emptyList()
    private var darkEditorialMode: Boolean = false
    private val fallbackCache = HashMap<Int, GradientDrawable>()
    private var fontMedium: Typeface? = null
    private var fontSemiBold: Typeface? = null

    init {
        setHasStableIds(true)
    }

    fun submitList(newItems: List<AppEntry>, darkEditorial: Boolean) {
        items = newItems
        darkEditorialMode = darkEditorial
        notifyDataSetChanged()
    }

    fun currentPackages(): List<String> = items.map { it.packageName }

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long = items[position].packageName.hashCode().toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TileHolder {
        if (fontMedium == null) {
            fontMedium = ResourcesCompat.getFont(parent.context, R.font.manrope_medium)
            fontSemiBold = ResourcesCompat.getFont(parent.context, R.font.manrope_semibold)
        }
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_app_tile, parent, false)
        return TileHolder(view)
    }

    override fun onBindViewHolder(holder: TileHolder, position: Int) {
        holder.bind(items[position])
    }

    inner class TileHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardContainer: FrameLayout = itemView.findViewById(R.id.cardContainer)
        private val bannerImage: ImageView = itemView.findViewById(R.id.bannerImage)
        private val iconFallbackContainer: FrameLayout = itemView.findViewById(R.id.iconFallbackContainer)
        private val iconImage: ImageView = itemView.findViewById(R.id.iconImage)
        private val initialText: TextView = itemView.findViewById(R.id.initialText)
        private val dimOverlay: View = itemView.findViewById(R.id.dimOverlay)
        private val borderOverlay: View = itemView.findViewById(R.id.borderOverlay)
        private val pinDot: View = itemView.findViewById(R.id.pinDot)
        private val appLabel: TextView = itemView.findViewById(R.id.appLabel)

        private var boundApp: AppEntry? = null
        private var longPressHandled = false
        private val cornerPx = 16f * itemView.resources.displayMetrics.density

        init {
            itemView.setOnFocusChangeListener { _, hasFocus ->
                val app = boundApp ?: return@setOnFocusChangeListener
                val targetScale = if (hasFocus) 1.05f else 1.0f
                cardContainer.animate().cancel()
                cardContainer.animate()
                    .withLayer()
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .setDuration(90L)
                    .setInterpolator(DECEL)
                    .start()

                dimOverlay.alpha = if (hasFocus || darkEditorialMode) 0f else 1f
                borderOverlay.setBackgroundResource(
                    if (hasFocus) R.drawable.bg_tile_border_focused else R.drawable.bg_tile_border_idle
                )
                appLabel.setTextColor(if (hasFocus) COLOR_ALABASTER else COLOR_MUTED)
                appLabel.typeface = if (hasFocus) fontSemiBold else fontMedium

                if (hasFocus) {
                    onAppFocused(app)
                }
            }

            itemView.setOnClickListener {
                boundApp?.let(onAppClick)
            }

            itemView.setOnLongClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    boundApp?.let { onAppLongClick(it, pos) }
                }
                true
            }

            itemView.setOnKeyListener { _, keyCode, event ->
                val isOk = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                if (isOk) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 && !longPressHandled) {
                        longPressHandled = true
                        val pos = bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            boundApp?.let { onAppLongClick(it, pos) }
                        }
                        return@setOnKeyListener true
                    }
                    if (event.action == KeyEvent.ACTION_UP && longPressHandled) {
                        longPressHandled = false
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }

        fun bind(app: AppEntry) {
            boundApp = app
            appLabel.text = app.label
            pinDot.visibility = if (app.isPinned) View.VISIBLE else View.GONE

            val focused = itemView.hasFocus()
            cardContainer.scaleX = if (focused) 1.05f else 1.0f
            cardContainer.scaleY = if (focused) 1.05f else 1.0f
            borderOverlay.setBackgroundResource(
                if (focused) R.drawable.bg_tile_border_focused else R.drawable.bg_tile_border_idle
            )
            appLabel.setTextColor(if (focused) COLOR_ALABASTER else COLOR_MUTED)
            appLabel.typeface = if (focused) fontSemiBold else fontMedium

            val showBanner = !darkEditorialMode && app.banner != null
            if (showBanner) {
                bannerImage.visibility = View.VISIBLE
                bannerImage.setImageBitmap(app.banner)
                iconFallbackContainer.visibility = View.GONE
                dimOverlay.visibility = View.VISIBLE
                dimOverlay.alpha = if (focused) 0f else 1f
            } else {
                bannerImage.visibility = View.GONE
                bannerImage.setImageDrawable(null)
                iconFallbackContainer.visibility = View.VISIBLE
                iconFallbackContainer.background = getFallbackDrawable(app.accentColor, cornerPx)
                dimOverlay.visibility = View.GONE
                if (app.icon != null) {
                    iconImage.visibility = View.VISIBLE
                    iconImage.setImageBitmap(app.icon)
                    initialText.visibility = View.GONE
                } else {
                    iconImage.visibility = View.GONE
                    initialText.visibility = View.VISIBLE
                    initialText.text = app.label.take(1).uppercase()
                }
            }
        }
    }

    private fun getFallbackDrawable(accent: Int, cornerPx: Float): GradientDrawable {
        return fallbackCache.getOrPut(accent) {
            val top = ColorUtils.blendARGB(COLOR_STONE, accent, 0.24f)
            val bottom = ColorUtils.blendARGB(COLOR_STONE, accent, 0.08f)
            GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom)).apply {
                cornerRadius = cornerPx
            }
        }
    }

    companion object {
        private const val COLOR_STONE = 0xFF1E1C1A.toInt()
        private const val COLOR_ALABASTER = 0xFFF5F1EA.toInt()
        private const val COLOR_MUTED = 0xFFA8A29A.toInt()
        private val DECEL = DecelerateInterpolator()
    }
}
