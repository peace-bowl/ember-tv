package com.serban.hearthlauncher.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

class MaxHeightScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ScrollView(context, attrs, defStyleAttr) {

    private val maxHeightPx: Int

    init {
        val defaultMaxPx = (310f * resources.displayMetrics.density).toInt()
        if (attrs != null) {
            val ta = context.obtainStyledAttributes(attrs, intArrayOf(android.R.attr.maxHeight))
            maxHeightPx = ta.getDimensionPixelSize(0, defaultMaxPx)
            ta.recycle()
        } else {
            maxHeightPx = defaultMaxPx
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cappedHeightSpec = if (maxHeightPx > 0) {
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            when (mode) {
                MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
                MeasureSpec.AT_MOST, MeasureSpec.EXACTLY ->
                    MeasureSpec.makeMeasureSpec(minOf(size, maxHeightPx), mode)
                else -> heightMeasureSpec
            }
        } else {
            heightMeasureSpec
        }
        super.onMeasure(widthMeasureSpec, cappedHeightSpec)
    }
}
