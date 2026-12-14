package com.sanwer.smplayer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

/**
 * 列表右侧常显滚动条：滑块位置与长度跟随列表滚动，按住拖动可快速定位。
 * 列表不足一屏时整体隐藏。
 */
class ListScrollBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val thumbMinHeight = 32f * density
    private val trackWidth = 3f * density
    private val thumbWidth = 6f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.scroll_track)
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.scroll_thumb)
    }

    private var recycler: RecyclerView? = null
    private var thumbTop = 0f
    private var thumbHeight = 0f

    /** 拖动结束（抬手/取消）回调：由界面在此时把列表吸附到整行行首。 */
    var onScrollEnd: (() -> Unit)? = null

    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = sync()
    }

    private val layoutListener = OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sync() }

    private val dataObserver = object : RecyclerView.AdapterDataObserver() {
        override fun onChanged() {
            post { sync() }
        }

        override fun onItemRangeChanged(positionStart: Int, itemCount: Int) {
            post { sync() }
        }

        override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
            post { sync() }
        }

        override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) {
            post { sync() }
        }
    }

    /** 绑定列表：滚动、布局变化、数据变化时同步滑块。 */
    fun attach(rv: RecyclerView) {
        if (recycler === rv) return
        recycler?.let {
            it.removeOnScrollListener(scrollListener)
            it.removeOnLayoutChangeListener(layoutListener)
            it.adapter?.unregisterAdapterDataObserver(dataObserver)
        }
        recycler = rv
        rv.addOnScrollListener(scrollListener)
        rv.addOnLayoutChangeListener(layoutListener)
        rv.adapter?.registerAdapterDataObserver(dataObserver)
        sync()
    }

    /** 按列表当前滚动比例重算滑块。 */
    fun sync() {
        val rv = recycler ?: return
        val range = rv.computeVerticalScrollRange()
        val extent = rv.computeVerticalScrollExtent()
        if (extent <= 0 || range <= extent || height <= 0) {
            thumbHeight = 0f
            alpha = 0f
            invalidate()
            return
        }
        alpha = 1f
        val trackHeight = height.toFloat()
        thumbHeight = maxOf(thumbMinHeight, trackHeight * extent / range)
        val maxScroll = (range - extent).toFloat()
        val fraction = (rv.computeVerticalScrollOffset() / maxScroll).coerceIn(0f, 1f)
        thumbTop = (trackHeight - thumbHeight) * fraction
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (thumbHeight <= 0f) return
        val centerX = width / 2f
        canvas.drawRoundRect(
            centerX - trackWidth / 2f, 0f,
            centerX + trackWidth / 2f, height.toFloat(),
            trackWidth / 2f, trackWidth / 2f, trackPaint
        )
        canvas.drawRoundRect(
            centerX - thumbWidth / 2f, thumbTop,
            centerX + thumbWidth / 2f, thumbTop + thumbHeight,
            thumbWidth / 2f, thumbWidth / 2f, thumbPaint
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val rv = recycler ?: return false
        if (thumbHeight <= 0f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val usable = (height - thumbHeight).coerceAtLeast(1f)
                val fraction = ((event.y - thumbHeight / 2f) / usable).coerceIn(0f, 1f)
                val maxScroll = (rv.computeVerticalScrollRange() -
                    rv.computeVerticalScrollExtent()).coerceAtLeast(0)
                val delta = (fraction * maxScroll).toInt() - rv.computeVerticalScrollOffset()
                if (delta != 0) rv.scrollBy(0, delta)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                // 拖动过程中是直接 scrollBy，不会产生 SCROLL_STATE 变化：
                // 抬手时通知界面吸附到最近的行首，避免停在小数行位置
                onScrollEnd?.invoke()
                return true
            }
        }
        return false
    }
}
