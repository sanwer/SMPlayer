package com.sanwer.smplayer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.util.AttributeSet
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import kotlin.math.abs

/**
 * 歌词视图：视口固定显示整数行（不换行三行、一句换行四行、两句以上换行五行），
 * 整段歌词按像素连续滚动，滚动停止位置吸附到行顶边，停留时不会露出半行；当前句逐字染色。
 */
class LyricsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TEXT_SIZE_SP * resources.displayMetrics.scaledDensity
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private var textSizeSp = TEXT_SIZE_SP
    private var sungColor = ContextCompat.getColor(context, R.color.accent)
    private var unsungColor = ContextCompat.getColor(context, R.color.song_title)
    private var previewColor = ContextCompat.getColor(context, R.color.lyric_preview)
    /** 是否按演唱进度逐字染色；关闭后当前句整句用已唱色高亮。 */
    private var karaokeEnabled = true

    private val lineGap = LINE_GAP_DP * resources.displayMetrics.density
    /** 句与句之间也留一个行距，保证每句的顶边都落在整行网格上。 */
    private val entryGap = lineGap

    private var lines: List<LyricLine> = emptyList()
    private var currentIndex = -1
    private var startMs = 0L
    private var endMs = 0L
    private var positionMs = 0L

    /** 每句歌词排好版后的布局、累计顶边与高度，供滚动定位使用。 */
    private var layouts: List<StaticLayout> = emptyList()
    private var layoutWidth = 0
    private var builtLines: List<LyricLine> = emptyList()
    private var tops = FloatArray(0)
    private var heights = FloatArray(0)
    private var totalHeight = 0f

    /** 单行像素高度；每句歌词的顶边都按它对齐，停止时不会出现半行。 */
    private var rowHeight = 0f
    /** 所有行的顶边（内容坐标），滚动停止位置会吸附到这些点上。 */
    private var rowTops = FloatArray(0)
    /** 视口行数：有换行时四行，全是单行时三行。 */
    private var visibleRows = ROWS_ONE_WRAP

    /** 当前句的染色布局：整句已唱部分与未唱部分用不同颜色。 */
    private var karaokeLayout: StaticLayout? = null
    private var karaokeIndex = -1
    private var karaokeSung = -1

    private var scrollY = 0f
    private var targetScrollY = 0f
    private var scrolling = false
    /** 是否已经排队一次重新测量，避免同一帧内重复请求。 */
    private var relayoutPosted = false

    init {
        // 歌词全靠 Canvas 绘制，没有子 View，默认不会被 TalkBack 当作可读节点；
        // 这里显式声明可访问，具体文本在 onInitializeAccessibilityNodeInfo 里给出。
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private val scrollFrame = object : Runnable {
        override fun run() {
            val diff = targetScrollY - scrollY
            if (abs(diff) < 0.5f) {
                scrollY = targetScrollY
                scrolling = false
                invalidate()
                return
            }
            scrollY += diff * SCROLL_FOLLOW
            invalidate()
            postOnAnimation(this)
        }
    }

    /**
     * 更新歌词与播放进度。
     * [positionMs] 直接来自播放器时间，同一帧内所有行的位置与染色都按它计算。
     */
    fun bind(lines: List<LyricLine>, index: Int, startMs: Long, endMs: Long, positionMs: Long) {
        val listChanged = lines !== this.lines
        this.lines = lines
        this.currentIndex = index
        this.startMs = startMs
        this.endMs = endMs
        this.positionMs = positionMs
        if (listChanged) {
            invalidateLayouts()
            snapToTarget()
        }
        ensureLayouts()
        rebuildKaraoke()
        val target = computeTarget()
        targetScrollY = target
        if (listChanged || abs(target - scrollY) > viewportHeight()) {
            // 换歌或大幅跳转时直接到位，避免长距离滑过整段歌词
            scrollY = target
            stopScroll()
            invalidate()
        } else {
            startScroll()
        }
    }

    /** 无歌词时清空，避免下次显示时闪出旧内容。 */
    fun clear() {
        lines = emptyList()
        currentIndex = -1
        invalidateLayouts()
        scrollY = 0f
        targetScrollY = 0f
        stopScroll()
        invalidate()
    }

    /**
     * TalkBack 支持：把最近一句已唱的歌词作为节点描述暴露出去。
     * 空白句（间奏）向前找最近一句非空文本，避免读出「暂无歌词」。
     */
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val text = lines.asSequence()
            .take((currentIndex + 1).coerceAtLeast(0))
            .lastOrNull { it.text.isNotBlank() }
            ?.text
        info.contentDescription = if (text != null) {
            context.getString(R.string.lyrics_accessibility_current, text)
        } else {
            context.getString(R.string.lyrics_accessibility_empty)
        }
    }

    /**
     * 按设置页的歌词选项更新字号、配色与逐字染色。
     * 字号变化会重新排版并重新测量；配色变化只需重建当前句的染色布局。
     */
    fun configure(
        sung: Int,
        unsung: Int,
        preview: Int,
        karaoke: Boolean,
        sizeSp: Float
    ) {
        if (sung != sungColor || unsung != unsungColor || preview != previewColor) {
            sungColor = sung
            unsungColor = unsung
            previewColor = preview
            resetKaraoke()
        }
        if (karaoke != karaokeEnabled) {
            karaokeEnabled = karaoke
            resetKaraoke()
        }
        if (sizeSp != textSizeSp) {
            textSizeSp = sizeSp
            textPaint.textSize = sizeSp * resources.displayMetrics.scaledDensity
            invalidateLayouts()
            requestLayout()
        }
        invalidate()
    }

    private fun resetKaraoke() {
        karaokeLayout = null
        karaokeIndex = -1
        karaokeSung = -1
    }

    private fun invalidateLayouts() {
        layouts = emptyList()
        builtLines = emptyList()
        layoutWidth = 0
        karaokeLayout = null
        karaokeIndex = -1
        karaokeSung = -1
    }

    private fun viewportHeight(): Int =
        (height - paddingTop - paddingBottom).coerceAtLeast(0)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        // 视口固定显示整数行，换句时卡片高度不变，也看不到半行
        val lineHeight = if (rowHeight > 0f) {
            rowHeight
        } else {
            textPaint.fontMetrics.let { it.descent - it.ascent } + lineGap
        }
        val desired = (lineHeight * visibleRows).toInt() + paddingTop + paddingBottom
        setMeasuredDimension(width, resolveSize(desired, heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        invalidateLayouts()
        ensureLayouts()
        targetScrollY = computeTarget()
        scrollY = targetScrollY
        invalidate()
    }

    private fun ensureLayouts() {
        val width = width - paddingLeft - paddingRight
        if (width <= 0 || lines.isEmpty()) return
        if (builtLines === lines && layoutWidth == width) return
        builtLines = lines
        layoutWidth = width
        val built = ArrayList<StaticLayout>(lines.size)
        for (line in lines) built.add(createLayout(line.text))
        layouts = built
        tops = FloatArray(built.size)
        heights = FloatArray(built.size)
        var y = 0f
        var wrappedCount = 0
        var singleRow = 0f
        for (i in built.indices) {
            tops[i] = y
            heights[i] = built[i].height.toFloat()
            y += heights[i] + entryGap
            if (built[i].lineCount > 1) {
                wrappedCount++
                val spacing = built[i].getLineTop(1) - built[i].getLineTop(0)
                if (spacing > singleRow) singleRow = spacing.toFloat()
            }
        }
        totalHeight = if (built.isEmpty()) 0f else y - entryGap
        if (singleRow <= 0f) {
            // 全是单行歌词：行高取字体行高加行距
            singleRow = textPaint.fontMetrics.let { it.descent - it.ascent } + lineGap
        }
        rowHeight = singleRow
        // 换行的句子越多，视口越高：不换行三行、一句换行四行、两句以上五行
        val rows = when {
            wrappedCount <= 0 -> ROWS_NO_WRAP
            wrappedCount == 1 -> ROWS_ONE_WRAP
            else -> ROWS_MULTI_WRAP
        }
        val metricsChanged = rows != visibleRows || abs(rowHeight - measuredRowHeight()) > 0.5f
        visibleRows = rows
        buildRowTops()
        karaokeLayout = null
        karaokeIndex = -1
        karaokeSung = -1
        if (metricsChanged) requestRelayout()
    }

    /**
     * 行数或行高变化时需要重新测量。
     * 这里可能处于绘制流程中，直接 requestLayout 会被忽略，因此放到下一帧执行。
     */
    private fun requestRelayout() {
        if (relayoutPosted) return
        relayoutPosted = true
        post {
            relayoutPosted = false
            requestLayout()
            invalidate()
        }
    }

    /** 记录每行文字的顶边，供滚动停止时对齐整行。 */
    private fun buildRowTops() {
        val list = ArrayList<Float>(layouts.size * 2)
        for (i in layouts.indices) {
            val layout = layouts[i]
            for (line in 0 until layout.lineCount) {
                list.add(tops[i] + layout.getLineTop(line))
            }
        }
        if (list.isEmpty() || list.last() < totalHeight) list.add(totalHeight)
        rowTops = list.toFloatArray()
    }

    /** 上一次测量使用的行高，用于判断是否需要重新布局。 */
    private fun measuredRowHeight(): Float =
        if (height <= 0 || visibleRows <= 0) 0f
        else (height - paddingTop - paddingBottom).toFloat() / visibleRows

    @Suppress("DEPRECATION")
    private fun createLayout(text: CharSequence): StaticLayout =
        StaticLayout(
            text,
            textPaint,
            layoutWidth,
            Layout.Alignment.ALIGN_NORMAL,
            1f,
            lineGap,
            false
        )

    /** 当前句按已唱比例重新染色；只有染色位置变化时才重建布局。 */
    private fun rebuildKaraoke() {
        if (currentIndex !in lines.indices || layoutWidth <= 0) return
        val text = lines[currentIndex].text
        // 关闭逐字染色时当前句整句高亮，不再跟演唱进度推进
        val sung = if (karaokeEnabled) sungCharCount(text) else text.length
        if (currentIndex == karaokeIndex && sung == karaokeSung && karaokeLayout != null) return
        karaokeIndex = currentIndex
        karaokeSung = sung
        val styled = SpannableStringBuilder(text)
        if (sung > 0) {
            styled.setSpan(
                ForegroundColorSpan(sungColor), 0, sung, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        if (sung < text.length) {
            styled.setSpan(
                ForegroundColorSpan(unsungColor), sung, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        karaokeLayout = createLayout(styled)
    }

    private fun sungCharCount(text: String): Int {
        if (endMs <= startMs) return 0
        val fraction = ((positionMs - startMs).toFloat() / (endMs - startMs)).coerceIn(0f, 1f)
        return (text.length * fraction).toInt().coerceIn(0, text.length)
    }

    /**
     * 目标滚动位置：先按当前句居中算理想位置，再吸附到最近的行顶边，
     * 这样停止时视口里永远是整行，不会出现半行字。
     */
    private fun computeTarget(): Float {
        if (currentIndex !in lines.indices) return 0f
        ensureLayouts()
        if (tops.isEmpty()) return 0f
        val viewport = viewportHeight()
        val maxScroll = (totalHeight - viewport).coerceAtLeast(0f)
        val ideal = tops[currentIndex] + heights[currentIndex] / 2f - viewport / 2f
        // 吸附后当前句仍要完整可见
        val lower = (tops[currentIndex] + heights[currentIndex] - viewport).coerceAtLeast(0f)
        val upper = minOf(tops[currentIndex], maxScroll)
        var best = Float.NaN
        var bestDiff = Float.MAX_VALUE
        for (top in rowTops) {
            if (top < lower - 0.5f || top > upper + 0.5f) continue
            val diff = abs(top - ideal)
            if (diff < bestDiff) {
                bestDiff = diff
                best = top
            }
        }
        if (best.isNaN()) best = ideal
        return best.coerceIn(0f, maxScroll)
    }

    private fun snapToTarget() {
        stopScroll()
        scrollY = computeTarget()
        targetScrollY = scrollY
    }

    private fun startScroll() {
        if (scrolling) return
        scrolling = true
        postOnAnimation(scrollFrame)
    }

    private fun stopScroll() {
        scrolling = false
        removeCallbacks(scrollFrame)
    }

    override fun onDetachedFromWindow() {
        stopScroll()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val viewport = viewportHeight()
        if (viewport <= 0) return
        ensureLayouts()
        if (layouts.isEmpty()) return
        textPaint.color = previewColor
        val left = paddingLeft.toFloat()
        val right = (width - paddingRight).toFloat()
        val clipTop = paddingTop.toFloat()
        val clipBottom = (height - paddingBottom).toFloat()
        for (i in layouts.indices) {
            val top = clipTop + tops[i] - scrollY
            val bottom = top + heights[i]
            if (bottom <= clipTop || top >= clipBottom) continue
            val layout = if (i == currentIndex && karaokeLayout != null) karaokeLayout!! else layouts[i]
            val restore = canvas.save()
            canvas.clipRect(left, clipTop, right, clipBottom)
            canvas.translate(left, top)
            layout.draw(canvas)
            canvas.restoreToCount(restore)
        }
    }

    private companion object {
        /** 没有换行歌词时的视口行数。 */
        const val ROWS_NO_WRAP = 3
        /** 有一句换行时的视口行数。 */
        const val ROWS_ONE_WRAP = 4
        /** 有两句以上换行时的视口行数。 */
        const val ROWS_MULTI_WRAP = 5
        const val TEXT_SIZE_SP = 18f
        /** 同一句换行后的行间距。 */
        const val LINE_GAP_DP = 2f
        /** 每帧追上目标位置的比例，越大越快，越小越绵软。 */
        const val SCROLL_FOLLOW = 0.16f
    }
}
