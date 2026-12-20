package app.airplayer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/** A plain progress line: buffered part, played part and a thumb. Cheap to draw on a slow box. */
class SeekBarView @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : View(c, a) {
    var duration = 0L
    var position = 0L
    var buffered = 0L
    var scrubbing = false

    /** Called with a position in ms; `done` is true when the finger or mouse button is lifted. */
    var onSeek: ((Long, Boolean) -> Unit)? = null

    private val dp = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFFFFF }
    private val buf = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x70FFFFFF }
    private val played = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3DA9FC.toInt() }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val r = RectF()

    fun set(pos: Long, buf: Long, dur: Long, scrub: Boolean) {
        if (pos == position && buf == buffered && dur == duration && scrub == scrubbing) return
        position = pos; buffered = buf; duration = dur; scrubbing = scrub
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val pad = 8 * dp
        val w = width - 2 * pad
        val cy = height / 2f
        val h = (if (scrubbing) 4f else 2.5f) * dp
        val rad = h
        r.set(pad, cy - h, pad + w, cy + h); c.drawRoundRect(r, rad, rad, track)
        if (duration <= 0) return
        val fb = (buffered.toFloat() / duration).coerceIn(0f, 1f)
        val fp = (position.toFloat() / duration).coerceIn(0f, 1f)
        r.right = pad + w * fb; c.drawRoundRect(r, rad, rad, buf)
        r.right = pad + w * fp; c.drawRoundRect(r, rad, rad, played)
        c.drawCircle(pad + w * fp, cy, (if (scrubbing) 8f else 6f) * dp, thumb)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (duration <= 0) return false
        val pad = 8 * dp
        val f = ((e.x - pad) / (width - 2 * pad)).coerceIn(0f, 1f)
        val pos = (duration * f.toDouble()).toLong()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> onSeek?.invoke(pos, false)
            MotionEvent.ACTION_UP -> onSeek?.invoke(pos, true)
            MotionEvent.ACTION_CANCEL -> onSeek?.invoke(pos, true)
        }
        return true
    }
}
