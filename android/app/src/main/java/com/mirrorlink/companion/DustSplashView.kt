package com.mirrorlink.companion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.AnimationUtils
import androidx.core.content.ContextCompat
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Avengers "Thanos Snap" dust-particle splash animation:
 * 1) Floating dust particles swirl in and integrate into the MirrorLink icon.
 * 2) "MirrorLink" name emerges from dust below the icon.
 * 3) Brief crisp hold, then diagonal wind wave disintegrates both into drifting dust
 *    while revealing the live app underneath.
 */
class DustSplashView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onFinished: (() -> Unit)? = null

    private var iconCount = 0
    private var textCount = 0
    private var totalCount = 0

    private lateinit var targetX: FloatArray
    private lateinit var targetY: FloatArray
    private lateinit var startX: FloatArray
    private lateinit var startY: FloatArray
    private lateinit var driftX: FloatArray
    private lateinit var driftY: FloatArray
    private lateinit var snapDelay: FloatArray
    private lateinit var baseSize: FloatArray
    private lateinit var colorArr: IntArray
    private lateinit var isText: BooleanArray

    private var built = false
    private var running = false
    private var finished = false
    private var startTimeMs = 0L

    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 17, 24, 39)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    private var iconBmp: Bitmap? = null
    private var textBmp: Bitmap? = null
    private var iconLeft = 0f
    private var iconTop = 0f
    private var textLeft = 0f
    private var textTop = 0f
    private var subY = 0f

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            finishNow()
            return true
        }
        return true
    }

    fun start() {
        if (finished) return
        running = true
        startTimeMs = AnimationUtils.currentAnimationTimeMillis()
        visibility = VISIBLE
        invalidate()
    }

    private fun finishNow() {
        if (finished) return
        finished = true
        running = false
        visibility = GONE
        iconBmp?.recycle(); iconBmp = null
        textBmp?.recycle(); textBmp = null
        onFinished?.invoke()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0 || built) return
        buildParticles(w, h)
        built = true
        if (running) invalidate()
    }

    private fun buildParticles(w: Int, h: Int) {
        val density = resources.displayMetrics.density
        val iconSize = (min(w, h) * 0.28f).toInt().coerceIn((92 * density).toInt(), (138 * density).toInt())
        val cx = w / 2f
        val iconCy = h * 0.43f

        // Render launcher icon to offscreen bitmap
        val ic = Bitmap.createBitmap(iconSize, iconSize, Bitmap.Config.ARGB_8888)
        val icCanvas = Canvas(ic)
        val drawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher)
        drawable?.setBounds(0, 0, iconSize, iconSize)
        drawable?.draw(icCanvas)
        iconBmp = ic
        iconLeft = cx - iconSize / 2f
        iconTop = iconCy - iconSize / 2f

        // Render app name to offscreen bitmap
        val textSizePx = 30f * density
        val tPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#111827")
            textSize = textSizePx
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val label = "MirrorLink"
        val tw = (tPaint.measureText(label) + 20f * density).toInt()
        val th = (textSizePx * 1.45f).toInt()
        val tb = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        val tbCanvas = Canvas(tb)
        val baseline = th * 0.72f
        tbCanvas.drawText(label, tw / 2f, baseline, tPaint)
        textBmp = tb
        textLeft = cx - tw / 2f
        textTop = iconTop + iconSize + 18f * density

        subPaint.textSize = 12.5f * density
        subY = textTop + th + 6f * density

        // Sample particles from icon and text
        val rng = Random(42)
        val ptsX = ArrayList<Float>(3600)
        val ptsY = ArrayList<Float>(3600)
        val ptsCol = ArrayList<Int>(3600)
        val ptsText = ArrayList<Boolean>(3600)

        val iconStep = max(3, iconSize / 40)
        val icPixels = IntArray(iconSize * iconSize)
        ic.getPixels(icPixels, 0, iconSize, 0, 0, iconSize, iconSize)
        for (y in 0 until iconSize step iconStep) {
            for (x in 0 until iconSize step iconStep) {
                val c = icPixels[y * iconSize + x]
                if (Color.alpha(c) > 60) {
                    ptsX.add(iconLeft + x)
                    ptsY.add(iconTop + y)
                    ptsCol.add(c)
                    ptsText.add(false)
                }
            }
        }
        iconCount = ptsX.size

        val txtStep = max(2, (density * 2.1f).toInt())
        val tbPixels = IntArray(tw * th)
        tb.getPixels(tbPixels, 0, tw, 0, 0, tw, th)
        for (y in 0 until th step txtStep) {
            for (x in 0 until tw step txtStep) {
                val c = tbPixels[y * tw + x]
                if (Color.alpha(c) > 80) {
                    ptsX.add(textLeft + x)
                    ptsY.add(textTop + y)
                    ptsCol.add(c)
                    ptsText.add(true)
                }
            }
        }
        textCount = ptsX.size - iconCount
        totalCount = ptsX.size

        targetX = FloatArray(totalCount)
        targetY = FloatArray(totalCount)
        startX = FloatArray(totalCount)
        startY = FloatArray(totalCount)
        driftX = FloatArray(totalCount)
        driftY = FloatArray(totalCount)
        snapDelay = FloatArray(totalCount)
        baseSize = FloatArray(totalCount)
        colorArr = IntArray(totalCount)
        isText = BooleanArray(totalCount)

        val minY = iconTop
        val maxY = textTop + th
        val spanY = max(1f, maxY - minY)
        val minX = min(iconLeft, textLeft)
        val maxX = max(iconLeft + iconSize, textLeft + tw)
        val spanX = max(1f, maxX - minX)

        for (i in 0 until totalCount) {
            val tx = ptsX[i]
            val ty = ptsY[i]
            targetX[i] = tx
            targetY[i] = ty
            colorArr[i] = ptsCol[i]
            val txt = ptsText[i]
            isText[i] = txt

            val angle = rng.nextFloat() * (2f * Math.PI.toFloat())
            val dist = if (txt) (36f + rng.nextFloat() * 110f) * density
                       else (75f + rng.nextFloat() * 195f) * density
            startX[i] = tx + cos(angle) * dist + if (txt) 0f else (rng.nextFloat() - 0.5f) * 30f * density
            startY[i] = ty + sin(angle) * dist + if (txt) 42f * density else 0f

            // Thanos Snap wind: sweeps upward-right with organic scatter
            val normX = ((tx - minX) / spanX).coerceIn(0f, 1f)
            val normY = ((ty - minY) / spanY).coerceIn(0f, 1f)
            snapDelay[i] = ((1f - normX) * 0.42f + normY * 0.24f + rng.nextFloat() * 0.16f).coerceIn(0f, 0.78f)
            driftX[i] = (90f + rng.nextFloat() * 210f) * density
            driftY[i] = (-70f - rng.nextFloat() * 165f) * density

            baseSize[i] = if (txt) (1.25f + rng.nextFloat() * 1.15f) * density
                          else (1.8f + rng.nextFloat() * 1.6f) * density
        }
    }

    private fun easeOutCubic(t: Float): Float {
        val u = 1f - t
        return 1f - u * u * u
    }

    private fun easeInCubic(t: Float): Float = t * t * t

    override fun onDraw(canvas: Canvas) {
        if (!running || !built || finished) return

        val elapsed = (AnimationUtils.currentAnimationTimeMillis() - startTimeMs) / 1000f
        val totalDuration = 2.95f
        if (elapsed >= totalDuration) {
            finishNow()
            return
        }

        // Frosted Liquid Glass backdrop dissolves smoothly during final snap wave
        val bgAlpha = if (elapsed < 2.0f) 248
                      else (248f * (1f - easeInCubic(((elapsed - 2.0f) / 0.90f).coerceIn(0f, 1f)))).toInt().coerceIn(0, 248)
        bgPaint.color = Color.argb(bgAlpha, 238, 243, 252)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        // Phase timelines
        val iconAssembleT = (elapsed / 0.92f).coerceIn(0f, 1f)
        val textAssembleT = ((elapsed - 0.78f) / 0.62f).coerceIn(0f, 1f)
        val snapStart = 1.80f
        val snapWindow = 1.05f
        val snapGlobal = ((elapsed - snapStart) / snapWindow).coerceIn(0f, 1f)

        // Subtle crisp icon/text underlay during the hold moment (between assemble & snap)
        val holdIconAlpha = when {
            elapsed < 0.78f -> 0f
            elapsed < 0.98f -> (elapsed - 0.78f) / 0.20f
            elapsed < snapStart -> 1f
            elapsed < snapStart + 0.25f -> 1f - (elapsed - snapStart) / 0.25f
            else -> 0f
        }.coerceIn(0f, 1f)

        if (holdIconAlpha > 0.01f && iconBmp != null) {
            particlePaint.alpha = (holdIconAlpha * 255).toInt()
            canvas.drawBitmap(iconBmp!!, iconLeft, iconTop, particlePaint)
        }

        val holdTextAlpha = when {
            elapsed < 1.25f -> 0f
            elapsed < 1.45f -> (elapsed - 1.25f) / 0.20f
            elapsed < snapStart -> 1f
            elapsed < snapStart + 0.22f -> 1f - (elapsed - snapStart) / 0.22f
            else -> 0f
        }.coerceIn(0f, 1f)

        if (holdTextAlpha > 0.01f && textBmp != null) {
            particlePaint.alpha = (holdTextAlpha * 255).toInt()
            canvas.drawBitmap(textBmp!!, textLeft, textTop, particlePaint)
        }

        // Subtitle fades in smoothly and fades out with snap
        val subAlpha = when {
            elapsed < 1.18f -> 0f
            elapsed < 1.48f -> (elapsed - 1.18f) / 0.30f
            elapsed < snapStart -> 1f
            elapsed < snapStart + 0.35f -> 1f - (elapsed - snapStart) / 0.35f
            else -> 0f
        }.coerceIn(0f, 1f)
        if (subAlpha > 0.01f) {
            subPaint.alpha = (subAlpha * 215).toInt()
            canvas.drawText("by Bhagavanth S", width / 2f, subY, subPaint)
        }

        // Draw dust particles
        val drawParticles = elapsed < snapStart || snapGlobal < 1f
        if (drawParticles) {
            for (i in 0 until totalCount) {
                val txt = isText[i]
                if (elapsed < snapStart) {
                    val rawT = if (txt) textAssembleT else iconAssembleT
                    if (rawT <= 0.001f) continue
                    val e = easeOutCubic(rawT)
                    val px = startX[i] + (targetX[i] - startX[i]) * e
                    val py = startY[i] + (targetY[i] - startY[i]) * e
                    val alpha = (rawT * 1.15f).coerceIn(0f, 1f) * (if (txt) (1f - holdTextAlpha * 0.55f) else (1f - holdIconAlpha * 0.55f))
                    if (alpha < 0.04f) continue
                    val sz = baseSize[i] * (0.7f + 0.3f * e)
                    val c = colorArr[i]
                    particlePaint.color = Color.argb((alpha * 255).toInt(), Color.red(c), Color.green(c), Color.blue(c))
                    canvas.drawCircle(px, py, sz, particlePaint)
                } else {
                    // Thanos Snap disintegration wave
                    val localT = ((snapGlobal - snapDelay[i]) / 0.55f).coerceIn(0f, 1f)
                    if (localT >= 1f) continue
                    val e = easeInCubic(localT)
                    val px = targetX[i] + driftX[i] * e
                    val py = targetY[i] + driftY[i] * e
                    val alpha = (1f - localT * localT).coerceIn(0f, 1f)
                    val sz = baseSize[i] * (1f - localT * 0.65f).coerceAtLeast(0.5f)
                    val c = colorArr[i]
                    // Subtle warm ash/gold tint shift as dust dissolves
                    val r = (Color.red(c) + (185 - Color.red(c)) * e * 0.35f).toInt().coerceIn(0, 255)
                    val g = (Color.green(c) + (175 - Color.green(c)) * e * 0.35f).toInt().coerceIn(0, 255)
                    val b = (Color.blue(c) + (165 - Color.blue(c)) * e * 0.35f).toInt().coerceIn(0, 255)
                    particlePaint.color = Color.argb((alpha * 255).toInt(), r, g, b)
                    canvas.drawCircle(px, py, sz, particlePaint)
                }
            }
        }

        postInvalidateOnAnimation()
    }
}
