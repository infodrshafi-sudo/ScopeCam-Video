package dev.toniogela.scopecamera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * Touch-friendly vertical 0–360 degree camera rotation control.
 * Drag upward to increase the angle; 0° is at the bottom and 360° is at the top.
 */
class VerticalRotationSlider @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var onRotationChanged: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(65, 91, 108)
        strokeWidth = 5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(30, 159, 225)
        strokeWidth = 5f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(176, 207, 225)
        strokeWidth = 1.5f * density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(190, 218, 234)
        textSize = 10f * density
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val thumbRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(23, 151, 218)
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }

    private var rotationDegrees = 0
    private var topY = 18f * density
    private var bottomY = 18f * density
    private var trackX = 0f

    init {
        isFocusable = true
        isClickable = true
        contentDescription = "Camera rotation slider"
    }

    fun setRotationDegrees(degrees: Int) {
        rotationDegrees = degrees.coerceIn(0, 360)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredWidth = (64f * density).roundToInt()
        val desiredHeight = (220f * density).roundToInt()
        val width = resolveSize(desiredWidth, widthMeasureSpec)
        val height = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        trackX = width - 17f * density
        topY = 12f * density
        bottomY = height - 12f * density
        if (bottomY <= topY) return

        canvas.drawLine(trackX, topY, trackX, bottomY, trackPaint)
        val currentY = bottomY - (rotationDegrees / 360f) * (bottomY - topY)
        canvas.drawLine(trackX, currentY, trackX, bottomY, activePaint)

        for (degree in listOf(0, 90, 180, 270, 360)) {
            val y = bottomY - (degree / 360f) * (bottomY - topY)
            canvas.drawLine(trackX - 7f * density, y, trackX + 7f * density, y, tickPaint)
            canvas.drawText(degree.toString(), 3f * density, y + 3.5f * density, textPaint)
        }

        canvas.drawCircle(trackX, currentY, 9f * density, thumbPaint)
        canvas.drawCircle(trackX, currentY, 9f * density, thumbRingPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                updateFromTouch(event.y)
                return true
            }
            MotionEvent.ACTION_UP -> {
                updateFromTouch(event.y)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> return true
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun updateFromTouch(y: Float) {
        val range = (bottomY - topY).coerceAtLeast(1f)
        val fraction = ((bottomY - y) / range).coerceIn(0f, 1f)
        val next = (fraction * 360f).roundToInt().coerceIn(0, 360)
        if (next != rotationDegrees) {
            rotationDegrees = next
            invalidate()
            onRotationChanged?.invoke(next)
        }
    }
}
