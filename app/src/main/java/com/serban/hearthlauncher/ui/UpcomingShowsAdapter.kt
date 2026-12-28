package com.serban.hearthlauncher.ui

import android.graphics.Typeface
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import androidx.recyclerview.widget.RecyclerView
import com.serban.hearthlauncher.R
import com.serban.hearthlauncher.data.UpcomingShowItem
import com.serban.hearthlauncher.data.UpcomingShowsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class UpcomingShowsAdapter(
    private val scope: CoroutineScope,
    private val upcomingShowsRepository: UpcomingShowsRepository,
    private val onFocused: (UpcomingShowItem, View) -> Unit,
    private val onClick: (UpcomingShowItem) -> Unit,
    private val onLongClick: (UpcomingShowItem) -> Unit,
) : RecyclerView.Adapter<UpcomingShowsAdapter.ShowHolder>() {

    private var items: List<UpcomingShowItem> = emptyList()
    private var fontMedium: Typeface? = null
    private var fontSemiBold: Typeface? = null

    init {
        setHasStableIds(true)
    }

    fun submitList(newItems: List<UpcomingShowItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long = items[position].tvmazeId.toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ShowHolder {
        if (fontMedium == null) {
            fontMedium = ResourcesCompat.getFont(parent.context, R.font.manrope_medium)
            fontSemiBold = ResourcesCompat.getFont(parent.context, R.font.manrope_semibold)
        }
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_upcoming_card, parent, false)
        return ShowHolder(view)
    }

    override fun onBindViewHolder(holder: ShowHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun onViewRecycled(holder: ShowHolder) {
        super.onViewRecycled(holder)
        holder.cancelThumbLoad()
    }

    inner class ShowHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardContainer: FrameLayout = itemView.findViewById(R.id.upcomingCardContainer)
        private val thumbImage: ImageView = itemView.findViewById(R.id.upcomingThumbImage)
        private val dimOverlay: View = itemView.findViewById(R.id.upcomingDimOverlay)
        private val countdownBadge: TextView = itemView.findViewById(R.id.upcomingCountdownBadge)
        private val starIcon: ImageView = itemView.findViewById(R.id.upcomingStarIcon)
        private val borderOverlay: View = itemView.findViewById(R.id.upcomingBorderOverlay)
        private val titleText: TextView = itemView.findViewById(R.id.upcomingTitle)
        private val metaText: TextView = itemView.findViewById(R.id.upcomingMeta)

        private var boundItem: UpcomingShowItem? = null
        private var thumbJob: Job? = null
        private var longPressHandled = false

        init {
            itemView.setOnFocusChangeListener { _, hasFocus ->
                val item = boundItem ?: return@setOnFocusChangeListener
                val targetScale = if (hasFocus) 1.05f else 1.0f
                cardContainer.animate().cancel()
                cardContainer.animate()
                    .withLayer()
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .setDuration(90L)
                    .setInterpolator(DECEL)
                    .start()

                dimOverlay.alpha = if (hasFocus) 0f else 1f
                borderOverlay.setBackgroundResource(
                    if (hasFocus) R.drawable.bg_tile_border_focused else R.drawable.bg_tile_border_idle
                )
                titleText.setTextColor(if (hasFocus) COLOR_ALABASTER else COLOR_MUTED)
                titleText.typeface = if (hasFocus) fontSemiBold else fontMedium

                if (hasFocus) {
                    onFocused(item, itemView)
                }
            }

            itemView.setOnClickListener {
                boundItem?.let(onClick)
            }

            itemView.setOnLongClickListener {
                boundItem?.let(onLongClick)
                true
            }

            itemView.setOnKeyListener { _, keyCode, event ->
                val isOk = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                if (isOk) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 && !longPressHandled) {
                        longPressHandled = true
                        boundItem?.let(onLongClick)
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

        fun bind(item: UpcomingShowItem) {
            boundItem = item
            thumbJob?.cancel()

            val imminent = item.isImminent()
            countdownBadge.text = item.countdownLabel()
            countdownBadge.setBackgroundResource(
                if (imminent) R.drawable.bg_badge_terracotta else R.drawable.bg_badge_dark
            )
            countdownBadge.setTextColor(if (imminent) COLOR_WARM_INK else COLOR_ALABASTER)

            starIcon.visibility = if (item.isUserChosen) View.VISIBLE else View.GONE
            titleText.text = item.showName
            metaText.text = item.metaLine()

            val focused = itemView.hasFocus()
            cardContainer.scaleX = if (focused) 1.05f else 1.0f
            cardContainer.scaleY = if (focused) 1.05f else 1.0f
            dimOverlay.alpha = if (focused) 0f else 1f
            borderOverlay.setBackgroundResource(
                if (focused) R.drawable.bg_tile_border_focused else R.drawable.bg_tile_border_idle
            )
            titleText.setTextColor(if (focused) COLOR_ALABASTER else COLOR_MUTED)
            titleText.typeface = if (focused) fontSemiBold else fontMedium

            thumbImage.visibility = View.GONE
            thumbImage.setImageDrawable(null)
            thumbJob = scope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    upcomingShowsRepository.loadShowThumbnail(item.tvmazeId, item.imageUrl)
                }
                if (boundItem?.tvmazeId == item.tvmazeId && bmp != null) {
                    thumbImage.setImageBitmap(bmp)
                    thumbImage.visibility = View.VISIBLE
                }
            }
        }

        fun cancelThumbLoad() {
            thumbJob?.cancel()
            thumbJob = null
        }
    }

    companion object {
        private const val COLOR_WARM_INK = 0xFF141312.toInt()
        private const val COLOR_ALABASTER = 0xFFF5F1EA.toInt()
        private const val COLOR_MUTED = 0xFFA8A29A.toInt()
        private val DECEL = DecelerateInterpolator()
    }
}
