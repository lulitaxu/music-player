package com.arzx.music

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.view.animation.OvershootInterpolator
import androidx.annotation.RequiresApi
import kotlin.math.max

/**
 * Liquid glass for the floating chrome (0.6.36).
 *
 * The backdrop is still a snapshot: Android Views have no
 * backdrop-filter primitive inside one window, and a live
 * per-frame capture is exactly the cost the Helio G95 perf
 * rules exist to prevent. The snapshot is recaptured only at
 * discrete moments (shell build, screen change, scroll
 * settle, track change), now at 160px wide with a lighter
 * blur so there is real content left for the lens to bend.
 *
 * What changed is what happens to that snapshot. On API 33+
 * an AGSL RuntimeShader treats the capsule as a physical
 * lens: a rounded-rect SDF gives the edge distance and
 * normal, sample coordinates bend inward near the rim
 * (refraction), the RGB channels bend by slightly different
 * amounts (chromatic fringe), saturation is boosted the way
 * real glass deepens colour, and a specular rim follows the
 * shape's normal against a fixed light. Pressing a surface
 * deepens the bend and lights a soft glow under the finger,
 * springing back on release — the Apple press read.
 *
 * Below API 33 the same snapshot is drawn with a saturation
 * colour matrix plus painted rim layers: bright top edge,
 * dim bottom edge, inner top highlight, inner bottom shade.
 * No refraction there — the platform has no shader surface
 * to bend with — but the rim light still follows the shape.
 */
class GlassBlurDrawable(
    private val radiusPx: Float,
    private val strokeWidthPx: Float,
    private val bitmapProvider: () -> Bitmap?,
    private val tintProvider: () -> Int,
    private val strokeProvider: () -> Int,
    private val highlight: Boolean = false
) : android.graphics.drawable.Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val loc = IntArray(2)

    private var drawableAlpha = 255
    private var drawableColorFilter: ColorFilter? = null

    private var press = 0f
    private var pressX = 0f
    private var pressY = 0f
    private var pressAnim: ValueAnimator? = null

    private var shader: RuntimeShader? = null
    private var shaderFailed = false
    private var shaderBitmap: Bitmap? = null
    private var bitmapShader: BitmapShader? = null

    /** Finger down on the glass: bend deepens, glow lights
     *  under the touch point. Coordinates are view-local. */
    fun onPress(x: Float, y: Float) {
        pressX = x
        pressY = y
        animatePress(1f)
    }

    fun onRelease() = animatePress(0f)

    private fun animatePress(target: Float) {
        pressAnim?.cancel()
        if (press == target) return
        pressAnim = ValueAnimator.ofFloat(press, target).apply {
            duration = if (target > press) 120 else 320
            interpolator = OvershootInterpolator(1.6f)
            addUpdateListener {
                press = (it.animatedValue as Float).coerceIn(-0.15f, 1.15f)
                invalidateSelf()
            }
            start()
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val bf = RectF(b)
        path.reset()
        if (radiusPx > 0f) {
            path.addRoundRect(bf, radiusPx, radiusPx, Path.Direction.CW)
        } else {
            path.addRect(bf, Path.Direction.CW)
        }
        val bmp = bitmapProvider()
        val view = callback as? View
        val drewShader = if (Build.VERSION.SDK_INT >= 33 && !shaderFailed &&
            bmp != null && view != null && !bmp.isRecycled
        ) {
            drawLiquid(canvas, bf, bmp, view)
        } else false
        if (!drewShader) drawPainted(canvas, bf, bmp, view)
    }

    @RequiresApi(33)
    private fun drawLiquid(canvas: Canvas, bf: RectF, bmp: Bitmap, view: View): Boolean {
        return try {
            val rs = shader ?: RuntimeShader(AGSL).also { shader = it }
            if (shaderBitmap !== bmp) {
                bitmapShader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                shaderBitmap = bmp
            }
            val root = view.rootView
            val sx = bmp.width.toFloat() / max(1, root.width)
            val sy = bmp.height.toFloat() / max(1, root.height)
            view.getLocationInWindow(loc)
            val m = Matrix()
            m.setScale(sx, sy)
            m.postTranslate((loc[0] + bf.left) * sx, (loc[1] + bf.top) * sy)
            bitmapShader?.setLocalMatrix(m)
            rs.setInputShader("content", bitmapShader!!)
            rs.setFloatUniform("size", bf.width(), bf.height())
            rs.setFloatUniform("radius", minOf(radiusPx, bf.height() / 2f))
            val tint = tintProvider()
            rs.setFloatUniform(
                "tint",
                Color.red(tint) / 255f, Color.green(tint) / 255f,
                Color.blue(tint) / 255f, Color.alpha(tint) / 255f
            )
            val stroke = strokeProvider()
            rs.setFloatUniform(
                "stroke",
                Color.red(stroke) / 255f, Color.green(stroke) / 255f,
                Color.blue(stroke) / 255f, Color.alpha(stroke) / 255f
            )
            rs.setFloatUniform("press", press)
            rs.setFloatUniform("pressPos", pressX, pressY)
            rs.setFloatUniform("alphaMul", drawableAlpha / 255f)
            paint.reset()
            paint.isAntiAlias = true
            paint.shader = rs
            paint.colorFilter = drawableColorFilter
            val save = canvas.save()
            canvas.clipPath(path)
            canvas.translate(bf.left, bf.top)
            canvas.drawRect(0f, 0f, bf.width(), bf.height(), paint)
            canvas.restoreToCount(save)
            paint.shader = null
            true
        } catch (_: Throwable) {
            shaderFailed = true
            false
        }
    }

    private fun drawPainted(canvas: Canvas, bf: RectF, bmp: Bitmap?, view: View?) {
        val save = canvas.save()
        canvas.clipPath(path)
        if (bmp != null && view != null && !bmp.isRecycled) {
            view.getLocationInWindow(loc)
            val root = view.rootView
            val sx = bmp.width.toFloat() / max(1, root.width)
            val sy = bmp.height.toFloat() / max(1, root.height)
            val src = Rect(
                ((loc[0] + bf.left) * sx).toInt(),
                ((loc[1] + bf.top) * sy).toInt(),
                ((loc[0] + bf.right) * sx).toInt().coerceAtMost(bmp.width),
                ((loc[1] + bf.bottom) * sy).toInt().coerceAtMost(bmp.height)
            )
            if (!src.isEmpty) {
                paint.reset()
                paint.isFilterBitmap = true
                paint.alpha = drawableAlpha
                paint.colorFilter = drawableColorFilter ?: saturationFilter
                val lens = RectF(bf).apply {
                    inset(-bf.width() * 0.035f, -bf.height() * 0.10f)
                }
                canvas.drawBitmap(bmp, src, lens, paint)
                paint.reset()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = bf.height() * 0.16f
                paint.shader = LinearGradient(
                    bf.left, bf.top, bf.right, bf.bottom,
                    intArrayOf(
                        Color.argb(52, 255, 255, 255),
                        Color.TRANSPARENT,
                        Color.argb(38, 0, 0, 0),
                        Color.argb(44, 255, 255, 255)
                    ),
                    null, Shader.TileMode.CLAMP
                )
                paint.alpha = drawableAlpha
                val rim = RectF(bf).apply {
                    inset(paint.strokeWidth / 2f, paint.strokeWidth / 2f)
                }
                canvas.drawRoundRect(rim, radiusPx, radiusPx, paint)
                paint.shader = null
            }
        }
        paint.reset()
        paint.style = Paint.Style.FILL
        paint.color = tintProvider()
        paint.alpha = drawableAlpha
        paint.colorFilter = drawableColorFilter
        canvas.drawRect(bf, paint)
        if (highlight) {
            paint.reset()
            paint.shader = LinearGradient(
                0f, bf.top, 0f, bf.top + bf.height() * 0.45f,
                Color.argb(78, 255, 255, 255), Color.TRANSPARENT,
                Shader.TileMode.CLAMP
            )
            paint.alpha = drawableAlpha
            paint.colorFilter = drawableColorFilter
            canvas.drawRect(bf, paint)
            paint.shader = null
        }
        if (press > 0.01f) {
            paint.reset()
            paint.shader = android.graphics.RadialGradient(
                bf.left + pressX, bf.top + pressY, bf.height() * 1.4f,
                Color.argb((70 * press).toInt().coerceIn(0, 90), 255, 255, 255),
                Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            paint.alpha = drawableAlpha
            canvas.drawRect(bf, paint)
            paint.shader = null
        }
        paint.reset()
        paint.shader = LinearGradient(
            0f, bf.bottom - bf.height() * 0.3f, 0f, bf.bottom,
            Color.TRANSPARENT, Color.argb(46, 0, 0, 0),
            Shader.TileMode.CLAMP
        )
        paint.alpha = drawableAlpha
        canvas.drawRect(bf, paint)
        paint.shader = null
        canvas.restoreToCount(save)
        val stroke = strokeProvider()
        if (strokeWidthPx > 0f && Color.alpha(stroke) > 0) {
            paint.reset()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = strokeWidthPx
            paint.shader = LinearGradient(
                0f, bf.top, 0f, bf.bottom,
                Color.argb(225, 255, 255, 255),
                Color.argb(70, 255, 255, 255),
                Shader.TileMode.CLAMP
            )
            paint.alpha = drawableAlpha
            paint.colorFilter = drawableColorFilter
            val inset = strokeWidthPx / 2f
            val sf = RectF(bf).apply { inset(inset, inset) }
            if (radiusPx > 0f) {
                canvas.drawRoundRect(sf, radiusPx, radiusPx, paint)
            } else {
                canvas.drawRect(sf, paint)
            }
            paint.shader = null
        }
    }

    override fun setAlpha(alpha: Int) {
        drawableAlpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        drawableColorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Drawable opacity contract")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        private val saturationFilter: ColorFilter =
            ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.35f) })

        // Lens SDF, circleMap refraction and dispersion below are
        // vendored from Kyant0/AndroidLiquidGlass (Backdrop),
        // Copyright 2025 Kyant, Apache-2.0:
        // https://github.com/Kyant0/AndroidLiquidGlass
        // backdrop/src/commonMain/kotlin/com/kyant/backdrop/internal/Shaders.kt
        // Material recipe follows their LiquidBottomTabs catalog
        // component: vibrancy, blur, lens(24dp, 24dp), surface
        // 0x121212 at 0.4 alpha. Tint, rim and press layers are ours.
        // The library itself is Compose Multiplatform and needs the
        // background recorded inside Compose; arzxsh chrome is Views
        // over a Views scroll tree, so embedding it would sample an
        // empty backdrop. Vendoring the shader is the honest port.
        private const val AGSL = """
uniform shader content;
uniform float2 size;
uniform float radius;
uniform vec4 tint;
uniform vec4 stroke;
uniform float press;
uniform float2 pressPos;
uniform float alphaMul;

float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}

float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half3 frost(float2 p) {
    half3 c = content.eval(p).rgb;
    c += content.eval(p + float2(9.0, 0.0)).rgb;
    c += content.eval(p - float2(9.0, 0.0)).rgb;
    c += content.eval(p + float2(0.0, 9.0)).rgb;
    c += content.eval(p - float2(0.0, 9.0)).rgb;
    return c * 0.2;
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = coord - halfSize;
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    float refractionHeight = halfSize.y * 1.5;
    float refractionAmount = -(halfSize.y * 1.5) * (1.0 + 0.45 * press);

    half3 col;
    if (-sd >= refractionHeight) {
        col = frost(coord);
    } else {
        float d = circleMap(1.0 - -min(sd, 0.0) / refractionHeight) * refractionAmount;
        float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
        float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius));
        float2 refractedCoord = coord + d * grad;
        float dispersionIntensity = (centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y);
        float2 dispersedCoord = d * grad * dispersionIntensity;
        col = half3(0.0);
        half3 red = frost(refractedCoord + dispersedCoord);
        col.r += red.r / 3.5;
        half3 orange = frost(refractedCoord + dispersedCoord * (2.0 / 3.0));
        col.r += orange.r / 3.5;
        col.g += orange.g / 7.0;
        half3 yellow = frost(refractedCoord + dispersedCoord * (1.0 / 3.0));
        col.r += yellow.r / 3.5;
        col.g += yellow.g / 3.5;
        half3 green = frost(refractedCoord);
        col.g += green.g / 3.5;
        half3 cyan = frost(refractedCoord - dispersedCoord * (1.0 / 3.0));
        col.g += cyan.g / 3.5;
        col.b += cyan.b / 3.0;
        half3 blue = frost(refractedCoord - dispersedCoord * (2.0 / 3.0));
        col.b += blue.b / 3.0;
        half3 purple = frost(refractedCoord - dispersedCoord);
        col.r += purple.r / 7.0;
        col.b += purple.b / 3.0;
    }

    half lum = dot(col, half3(0.2126, 0.7152, 0.0722));
    col = mix(half3(lum), col, 1.5);
    col = mix(col, half3(tint.rgb), tint.a);
    col += half3(1.0) * (0.5 - coord.y / size.y) * 0.11;
    col = col * 1.05 + half3(0.015);

    float2 grad = gradSdRoundedRect(centeredCoord, halfSize, min(radius * 1.5, min(halfSize.x, halfSize.y)));
    float rim = smoothstep(-3.6, 0.0, sd);
    float facing = clamp(dot(grad, normalize(float2(-0.35, -1.0))), 0.0, 1.0);
    float spec = pow(facing, 2.4) * rim;
    col += half3(1.0) * spec * (0.72 + 0.38 * press);
    col += half3(1.0) * rim * 0.20;
    float innerGlow = smoothstep(-14.0, -1.0, sd) * (1.0 - rim);
    col += half3(1.0) * innerGlow * clamp(-grad.y, 0.0, 1.0) * 0.20;
    col -= half3(1.0) * innerGlow * clamp(grad.y, 0.0, 1.0) * 0.14;
    float pd = length(coord - pressPos);
    float glow = exp(-pd * pd / (halfSize.y * halfSize.y * 3.2)) * press;
    col += half3(1.0) * glow * 0.13;
    col = mix(col, half3(stroke.rgb), stroke.a * rim * 0.85);
    return half4(col, 1.0) * alphaMul;
}
"""
    }
}


/** Snapshot capture + blur for [GlassBlurDrawable]. */
object GlassCapture {

    fun capture(source: View): Bitmap? {
        val raw = captureRaw(source) ?: return null
        return blur(raw)
    }

    fun captureRaw(source: View): Bitmap? {
        if (source.width <= 0 || source.height <= 0) return null
        val w = 192
        val scale = w.toFloat() / source.width
        val h = max(1, (source.height * scale).toInt())
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.scale(scale, scale)
        source.draw(canvas)
        return bmp
    }

    fun blur(raw: Bitmap): Bitmap {
        var bmp = raw
        repeat(3) {
            val next = boxBlur(bmp, 3)
            if (next !== bmp) bmp.recycle()
            bmp = next
        }
        return bmp
    }

    private fun boxBlur(src: Bitmap, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var r = 0; var g = 0; var b = 0; var n = 0
                for (dx in -radius..radius) {
                    val xx = (x + dx).coerceIn(0, w - 1)
                    val c = px[y * w + xx]
                    r += Color.red(c); g += Color.green(c); b += Color.blue(c); n++
                }
                out[y * w + x] = Color.rgb(r / n, g / n, b / n)
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, w, 0, 0, w, h)
        return bmp
    }
}
