package kr.ac.pbl.busdriver

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator

class RouteTimeline(context: Context, attrs: AttributeSet) : View(context, attrs) {
    var stops: List<Stop> = emptyList()
    var current: Int = 0
    var designScale: Float = 1f

    private var renderedStopsKey: String = ""
    private var renderedCurrent: Int = -1
    private var markerSequence: Float = 0f
    private var markerAnimator: ValueAnimator? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val colorLine = Color.rgb(217, 220, 225)
    private val colorPast = Color.parseColor("#62666C")
    private val colorCurrent = Color.parseColor("#1B73E8")
    private val colorNext = Color.parseColor("#F44336")
    private val colorFuture = Color.parseColor("#D9DCE1")
    private val colorMutedText = Color.rgb(98, 102, 108)

    fun updateState(newStops: List<Stop>, newCurrent: Int) {
        val key = "${newStops.size}:${newStops.firstOrNull()?.name.orEmpty()}:${newStops.lastOrNull()?.name.orEmpty()}"
        if (key == renderedStopsKey && newCurrent == renderedCurrent) return
        val sameRoute = key == renderedStopsKey && renderedCurrent >= 0
        val from = if (sameRoute) markerSequence else newCurrent.toFloat()
        stops = newStops
        current = newCurrent
        renderedStopsKey = key
        renderedCurrent = newCurrent
        markerAnimator?.cancel()
        if (sameRoute && kotlin.math.abs(newCurrent - from) in 0.01f..4f) {
            markerAnimator = ValueAnimator.ofFloat(from, newCurrent.toFloat()).apply {
                duration = 450L
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener {
                    markerSequence = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            markerSequence = newCurrent.toFloat()
            invalidate()
        }
        contentDescription = stops.joinToString { "${it.sequence + 1}. ${it.name}" }
    }

    override fun onDetachedFromWindow() {
        markerAnimator?.cancel()
        markerAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        if (stops.isEmpty()) return
        val d = resources.displayMetrics.density * designScale
        val first = (current - 1).coerceAtLeast(0).coerceAtMost((stops.size - 5).coerceAtLeast(0))
        val visible = stops.drop(first).take(5)
        val pad = 32 * d
        val step = (width - pad * 2) / (visible.size - 1).coerceAtLeast(1)
        val y = 21 * d
        paint.strokeWidth = 5 * d
        paint.color = colorLine
        c.drawLine(pad, y, pad + step * (visible.size - 1), y, paint)

        visible.forEachIndexed { i, stop ->
            val x = pad + step * i
            paint.color = Color.WHITE
            c.drawCircle(x, y, 12 * d, paint)
            paint.color = when {
                stop.sequence < current -> colorPast
                stop.sequence == current -> colorCurrent
                stop.sequence == current + 1 -> colorNext
                else -> colorFuture
            }
            c.drawCircle(x, y, 8 * d, paint)
            if (stop.sequence > current + 1) paint.color = colorMutedText
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = 9 * d
            paint.isFakeBoldText = stop.sequence == current
            val name = if (stop.name.length > 10) stop.name.take(9) + "…" else stop.name
            c.drawText(name, x, y + 21 * d, paint)
            paint.textSize = 8 * d
            paint.isFakeBoldText = false
            c.drawText(
                when {
                    stop.sequence < current -> "이전"
                    stop.sequence == current -> "현재"
                    stop.sequence == current + 1 -> "다음"
                    else -> "${stop.sequence - current}개 정류장 후"
                },
                x, y + 34 * d, paint
            )
        }

        // 이동 애니메이션 중에는 현재 위치 마커가 정류장 사이를 부드럽게 이동합니다.
        val animatedIndex = markerSequence - first
        if (animatedIndex in 0f..(visible.size - 1).toFloat() && kotlin.math.abs(markerSequence - current) > 0.01f) {
            val mx = pad + step * animatedIndex
            paint.color = Color.WHITE
            c.drawCircle(mx, y, 12 * d, paint)
            paint.color = colorCurrent
            c.drawCircle(mx, y, 8 * d, paint)
        }
    }
}
