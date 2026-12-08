package io.legado.app.ui.widget.text

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.style.ReplacementSpan

/**
 * 圆圈字标记: 把一个字画进彩色圆圈里(用于发现页的排序能力标注 字/评/新)。
 * 只画前景, 不参与点击/换行逻辑。
 */
class CircleBadgeSpan(
    private val text: String,
    private val fillColor: Int,
    private val strokeColor: Int,
    private val textColor: Int,
    private val sizePx: Int,
    private val gapPx: Int
) : ReplacementSpan() {

    override fun getSize(
        paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?
    ): Int = sizePx + gapPx

    override fun draw(
        canvas: Canvas, text: CharSequence?, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint
    ) {
        val cy = (top + bottom) / 2f
        val r = sizePx / 2f
        val oval = RectF(x, cy - r, x + sizePx, cy + r)
        val oldColor = paint.color
        val oldStyle = paint.style
        val oldStroke = paint.strokeWidth
        val oldAlign = paint.textAlign
        val oldSize = paint.textSize
        //底
        paint.style = Paint.Style.FILL
        paint.color = fillColor
        canvas.drawOval(oval, paint)
        //描边
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = strokeColor
        canvas.drawOval(oval, paint)
        //字
        paint.style = Paint.Style.FILL
        //textColor 传 0 表示跟随 TextView 自身文字色(主题适配)
        paint.color = if (textColor != 0) textColor else oldColor
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = sizePx * 0.62f
        val baseline = cy - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(this.text, x + sizePx / 2f, baseline, paint)
        //还原, 否则同一 paint 后续绘制全被改掉
        paint.color = oldColor
        paint.style = oldStyle
        paint.strokeWidth = oldStroke
        paint.textAlign = oldAlign
        paint.textSize = oldSize
    }
}