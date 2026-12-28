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
import com.serban.hearthlauncher.data.MediaHistoryRepository
import com.serban.hearthlauncher.data.RecentMediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ResumeMediaAdapter(
    private val scope: CoroutineScope,
    private val mediaHistoryRepository: MediaHistoryRepository,
    private val onFocused: (RecentMediaItem, View) -> Unit,
    private val onClick: (RecentMediaItem) -> Unit,
    private val onLongClick: (RecentMediaItem) -> Unit,
) : RecyclerView.Adapter<ResumeMediaAdapter.ResumeHolder>() {

    private var items: List<RecentMediaItem> = emptyList()
    private var fontMedium: Typeface? = null
    private var fontSemiBold: Typeface? = null

    init {
        setHasStableIds(true)
    }

    fun submitList(newItems: List<RecentMediaItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ResumeHolder {
        if (fontMedium == null) {
            fontMedium = ResourcesCompat.getFont(parent.context, R.font.manrope_medium)
            fontSemiBold = ResourcesCompat.getFont(parent.context, R.font.manrope_semibold)
        }
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_resume_card, parent, false)
        return ResumeHolder(view)
    }

    override fun onBindViewHolder(holder: ResumeHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun onViewRecycled(holder: ResumeHolder) {
        super.onViewRecycled(holder)
        holder.cancelThumbLoad()
    }

    inner class ResumeHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardContainer: FrameLayout = itemView.findViewById(R.id.resumeCardContainer)
        private val thumbImage: ImageView = itemView.findViewById(R.id.resumeThumbImage)
        private val dimOverlay: View = itemView.findViewById(R.id.resumeDimOverlay)
        private val stateDot: View = itemView.findViewById(R.id.resumeStateDot)
        private val appLabel: TextView = itemView.findViewById(R.id.resumeAppLabel)
        private val progressTrack: FrameLayout = itemView.findViewById(R.id.resumeProgressTrack)
        private val progressFill: View = itemView.findViewById(R.id.resumeProgressFill)
        private val borderOverlay: View = itemView.findViewById(R.id.resumeBorderOverlay)
        private val titleText: TextView = itemView.findViewById(R.id.resumeTitle)
        private val metaText: TextView = itemView.findViewById(R.id.resumeMeta)

        private var boundItem: RecentMediaItem? = null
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

        fun bind(item: RecentMediaItem) {
            boundItem = item
            thumbJob?.cancel()

            appLabel.text = item.appLabel
            stateDot.setBackgroundResource(
                if (item.isPlaying) R.drawable.dot_terracotta else R.drawable.dot_subtle
            )
            titleText.text = item.title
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

            val frac = item.progressFraction
            if (frac > 0.01f && !item.isSnapshotFallback) {
                progressTrack.visibility = View.VISIBLE
                progressTrack.post {
                    val currentFrac = boundItem?.takeIf { !it.isSnapshotFallback }?.progressFraction ?: return@post
                    if (currentFrac <= 0.01f) {
                        progressTrack.visibility = View.GONE
                        return@post
                    }
                    val lp = progressFill.layoutParams
                    lp.width = (progressTrack.width * currentFrac).toInt().coerceAtLeast(6)
                    progressFill.layoutParams = lp
                }
            } else {
                progressTrack.visibility = View.GONE
            }

            thumbImage.visibility = View.GONE
            thumbImage.setImageDrawable(null)
            thumbJob = scope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    mediaHistoryRepository.loadItemThumbnail(item)
                }
                if (boundItem?.id == item.id && bmp != null) {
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
        private const val COLOR_ALABASTER = 0xFFF5F1EA.toInt()
        private const val COLOR_MUTED = 0xFFA8A29A.toInt()
        private val DECEL = DecelerateInterpolator()
    }
}
