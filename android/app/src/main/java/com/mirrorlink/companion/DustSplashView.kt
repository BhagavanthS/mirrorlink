package com.mirrorlink.companion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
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
 * Razor-sharp Avengers "Thanos Snap" launch animation:
 * 1) Dust particles swirl inward and fade to 0% as the exact native vector launcher icon
 *    cross-fades to 100% perfection (zero particles sitting on top of the logo).
 * 2) Crisp native vector typography ("MirrorLink" + "by Bhagavanth S") emerges smoothly below.
 * 3) Brief clean hold with zero blur or speckles.
 * 4) Diagonal Thanos Snap wipe clips the crisp icon & text away while dust particles
 *    peel off from the exact edge and drift upward-right into the live app.
 */
class DustSplashView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onFinished: (() -> Unit)? = null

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

    private var iconDrawable: Drawable? = null
    private var iconLeft = 0
    private var iconTop = 0
    private var iconSize = 0
    private var titleBaseline = 0f
    private var subBaseline = 0f

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        letterSpacing = -0.02f
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64748B")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        letterSpacing = 0.04f
    }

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
        iconDrawable = null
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
        iconSize = (min(w, h) * 0.28f).toInt().coerceIn((104 * density).toInt(), (148 * density).toInt())
        val cx = w / 2f
        val iconCy = h * 0.42f
        iconLeft = (cx - iconSize / 2f).toInt()
        iconTop = (iconCy - iconSize / 2f).toInt()

        // Keep exact native vector Drawable for razor-sharp rendering
        iconDrawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher)?.mutate()
        iconDrawable?.setBounds(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)

        titlePaint.textSize = 31f * density
        subPaint.textSize = 13.5f * density
        titleBaseline = iconTop + iconSize + 44f * density
        subBaseline = titleBaseline + 26f * density

        // Offscreen sampling bitmap ONLY for particle colors & spawn positions
        val sampleSize = 64
        val sampleBmp = Bitmap.createBitmap(sampleSize, sampleSize, Bitmap.Config.ARGB_8888)
        val sc = Canvas(sampleBmp)
        val sd = ContextCompat.getDrawable(context, R.mipmap.ic_launcher)?.mutate()
        sd?.setBounds(0, 0, sampleSize, sampleSize)
        sd?.draw(sc)

        val rng = Random(7)
        val ptsX = ArrayList<Float>(2800)
        val ptsY = ArrayList<Float>(2800)
        val ptsCol = ArrayList<Int>(2800)
        val ptsText = ArrayList<Boolean>(2800)

        val icPixels = IntArray(sampleSize * sampleSize)
        sampleBmp.getPixels(icPixels, 0, sampleSize, 0, 0, sampleSize, sampleSize)
        val scale = iconSize.toFloat() / sampleSize.toFloat()
        for (y in 0 until sampleSize step 2) {
            for (x in 0 until sampleSize step 2) {
                val c = icPixels[y * sampleSize + x]
                if (Color.alpha(c) > 80) {
                    ptsX.add(iconLeft + x * scale)
                    ptsY.add(iconTop + y * scale)
                    ptsCol.add(c)
                    ptsText.add(false)
                }
            }
        }
        sampleBmp.recycle()

        // Light, clean dust band aligned directly along the real typography area
        val textHalfW = titlePaint.measureText("MirrorLink") * 0.52f
        val bandTop = titleBaseline - 26f * density
        val bandBot = subBaseline + 6f * density
        for (i in 0 until 260) {
            val isSub = i > 175
            val tx = cx + (rng.nextFloat() * 2f - 1f) * (if (isSub) textHalfW * 0.78f else textHalfW)
            val ty = if (isSub) subBaseline - rng.nextFloat() * 12f * density
                     else bandTop + rng.nextFloat() * (bandBot - 22f * density - bandTop)
            ptsX.add(tx)
            ptsY.add(ty)
            ptsCol.add(if (isSub) Color.parseColor("#64748B") else Color.parseColor("#1E293B"))
            ptsText.add(true)
        }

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

        val minX = iconLeft.toFloat()
        val spanX = max(1f, iconSize.toFloat())
        val minY = iconTop.toFloat()
        val spanY = max(1f, subBaseline - minY)

        for (i in 0 until totalCount) {
            val tx = ptsX[i]
            val ty = ptsY[i]
            targetX[i] = tx
            targetY[i] = ty
            colorArr[i] = ptsCol[i]
            val txt = ptsText[i]
            isText[i] = txt

            val angle = rng.nextFloat() * (2f * Math.PI.toFloat())
            val dist = if (txt) (24f + rng.nextFloat() * 78f) * density
                       else (68f + rng.nextFloat() * 175f) * density
            startX[i] = tx + cos(angle) * dist
            startY[i] = ty + sin(angle) * dist + if (txt) 28f * density else 0f

            val normX = ((tx - minX) / spanX).coerceIn(0f, 1f)
            val normY = ((ty - minY) / spanY).coerceIn(0f, 1f)
            snapDelay[i] = ((1f - normX) * 0.42f + normY * 0.24f + rng.nextFloat() * 0.14f).coerceIn(0f, 0.78f)
            driftX[i] = (88f + rng.nextFloat() * 205f) * density
            driftY[i] = (-68f - rng.nextFloat() * 155f) * density
            baseSize[i] = if (txt) (1.3f + rng.nextFloat() * 1.1f) * density
                          else (1.6f + rng.nextFloat() * 1.4f) * density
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

        // Smooth frosted Liquid Glass background that melts away at the end
        val bgAlpha = if (elapsed < 2.02f) 252
                      else (252f * (1f - easeInCubic(((elapsed - 2.02f) / 0.88f).coerceIn(0f, 1f)))).toInt().coerceIn(0, 252)
        bgPaint.shader = LinearGradient(
            0f, 0f, width.toFloat(), height.toFloat(),
            Color.argb(bgAlpha, 244, 248, 255),
            Color.argb(bgAlpha, 232, 239, 252),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        bgPaint.shader = null

        val snapStart = 1.85f
        val snapWindow = 1.02f
        val snapGlobal = ((elapsed - snapStart) / snapWindow).coerceIn(0f, 1f)

        // Exact crisp icon alpha: fades cleanly IN as particles finish integrating, ZERO particles on top during hold
        val iconAlpha = when {
            elapsed < 0.56f -> 0f
            elapsed < 0.90f -> easeOutCubic((elapsed - 0.56f) / 0.34f)
            elapsed < snapStart -> 1f
            else -> (1f - easeInCubic((elapsed - snapStart) / 0.42f)).coerceIn(0f, 1f)
        }

        // Exact crisp text alpha: real vector typography, never a blurry bitmap!
        val textAlpha = when {
            elapsed < 0.95f -> 0f
            elapsed < 1.38f -> easeOutCubic((elapsed - 0.95f) / 0.43f)
            elapsed < snapStart -> 1f
            else -> (1f - easeInCubic((elapsed - snapStart) / 0.38f)).coerceIn(0f, 1f)
        }

        // Subtle upward rise on text reveal
        val textOffsetY = if (elapsed < 1.38f) {
            (1f - easeOutCubic(((elapsed - 0.95f) / 0.43f).coerceIn(0f, 1f))) * 14f * resources.displayMetrics.density
        } else 0f

        // 1. Draw pure, razor-sharp native vector icon (exact match to launcher icon)
        if (iconAlpha > 0.01f && iconDrawable != null) {
            iconDrawable?.alpha = (iconAlpha * 255).toInt().coerceIn(0, 255)
            iconDrawable?.draw(canvas)
        }

        // 2. Draw pure, razor-sharp native vector typography
        if (textAlpha > 0.01f) {
            titlePaint.alpha = (textAlpha * 255).toInt().coerceIn(0, 255)
            subPaint.alpha = (textAlpha * 215).toInt().coerceIn(0, 255)
            canvas.drawText("MirrorLink", width / 2f, titleBaseline + textOffsetY, titlePaint)
            canvas.drawText("by Bhagavanth S", width / 2f, subBaseline + textOffsetY, subPaint)
        }

        // 3. Draw particles ONLY during integration (0..0.90) and disintegration (1.85..2.95) — ZERO during hold!
        val integrating = elapsed < 0.92f
        val disintegrating = elapsed >= snapStart && snapGlobal < 1f

        if (integrating || disintegrating) {
            for (i in 0 until totalCount) {
                val txt = isText[i]
                if (integrating) {
                    val rawT = if (txt) ((elapsed - 0.78f) / 0.48f).coerceIn(0f, 1f)
                               else (elapsed / 0.88f).coerceIn(0f, 1f)
                    if (rawT <= 0.001f) continue
                    val e = easeOutCubic(rawT)
                    val px = startX[i] + (targetX[i] - startX[i]) * e
                    val py = startY[i] + (targetY[i] - startY[i]) * e
                    // Fade particles cleanly to ZERO as the crisp real icon/text takes over
                    val fadeOut = if (rawT > 0.62f) 1f - ((rawT - 0.62f) / 0.38f) else 1f
                    val alpha = (rawT * 1.4f).coerceIn(0f, 1f) * fadeOut.coerceIn(0f, 1f)
                    if (alpha < 0.03f) continue
                    val c = colorArr[i]
                    particlePaint.color = Color.argb((alpha * 255).toInt(), Color.red(c), Color.green(c), Color.blue(c))
                    canvas.drawCircle(px, py, baseSize[i] * (0.75f + 0.25f * e), particlePaint)
                } else {
                    val localT = ((snapGlobal - snapDelay[i]) / 0.56f).coerceIn(0f, 1f)
                    if (localT >= 1f) continue
                    val e = easeInCubic(localT)
                    val px = targetX[i] + driftX[i] * e
                    val py = targetY[i] + driftY[i] * e
                    val alpha = (1f - localT * localT).coerceIn(0f, 1f)
                    val sz = baseSize[i] * (1f - localT * 0.62f).coerceAtLeast(0.6f)
                    val c = colorArr[i]
                    val r = (Color.red(c) + (188 - Color.red(c)) * e * 0.34f).toInt().coerceIn(0, 255)
                    val g = (Color.green(c) + (178 - Color.green(c)) * e * 0.34f).toInt().coerceIn(0, 255)
                    val b = (Color.blue(c) + (166 - Color.blue(c)) * e * 0.34f).toInt().coerceIn(0, 255)
                    particlePaint.color = Color.argb((alpha * 255).toInt(), r, g, b)
                    canvas.drawCircle(px, py, sz, particlePaint)
                }
            }
        }

        postInvalidateOnAnimation()
    }
}
