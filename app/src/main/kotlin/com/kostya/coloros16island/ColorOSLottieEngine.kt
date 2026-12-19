package com.kostya.coloros16island

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.Base64
import android.util.Log
import com.airbnb.lottie.ImageAssetDelegate
import com.airbnb.lottie.LottieComposition
import com.airbnb.lottie.LottieCompositionFactory
import com.airbnb.lottie.LottieDrawable
import com.airbnb.lottie.LottieImageAsset
import com.airbnb.lottie.LottieProperty
import com.airbnb.lottie.model.KeyPath
import com.airbnb.lottie.value.LottieValueCallback
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

/**
 * Нативный движок оригинальных Lottie-анимаций ColorOS 16 Fluid Cloud
 * (извлечённых напрямую из `ColorOS16_SystemUI.apk` / `MediaControl.upk` / `RingModeTip.upk`).
 *
 * Синхронизируется строго с 120Hz `SpringDriver` через `step(dt)`:
 * - Ноль фоновых `ValueAnimator` внутри `com.android.systemui` (мгновенная остановка при скрытии/сне).
 * - Ноль обращений к ресурсам хоста — парсится прямо из `AssetManager` нашего модуля.
 */
object ColorOSLottieEngine {
    private const val TAG = "FluidCloud16"

    private val compositionCache = ConcurrentHashMap<String, LottieComposition>()
    private val failedKeys = ConcurrentHashMap.newKeySet<String>()
    private val embeddedImageCache = ConcurrentHashMap<String, Bitmap>()

    private val noopDrawableCallback = object : Drawable.Callback {
        override fun invalidateDrawable(who: Drawable) = Unit
        override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) = Unit
        override fun unscheduleDrawable(who: Drawable, what: Runnable) = Unit
    }

    fun clearFailed() {
        failedKeys.clear()
    }

    private fun decodeEmbeddedDataUri(asset: LottieImageAsset): Bitmap? {
        val fileName = asset.fileName ?: return null
        if (!fileName.startsWith("data:") || !fileName.contains("base64,")) return null
        val cacheKey = "${asset.id}_${fileName.hashCode()}"
        embeddedImageCache[cacheKey]?.let { if (!it.isRecycled) return it }
        val bmp = runCatching {
            val base64Part = fileName.substringAfter("base64,")
            val bytes = Base64.decode(base64Part, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.onFailure {
            Log.w(TAG, "ColorOSLottie base64 decode failed (${asset.id}): ${it.message}")
        }.getOrNull()
        if (bmp != null) {
            embeddedImageCache[cacheKey] = bmp
        }
        return bmp
    }

    fun preload(assets: AssetManager, assetPath: String): LottieComposition? {
        compositionCache[assetPath]?.let { return it }
        if (failedKeys.contains(assetPath)) return null
        val comp = runCatching {
            assets.open(assetPath).use { stream ->
                val result = LottieCompositionFactory.fromJsonInputStreamSync(stream, assetPath)
                if (result.exception != null) {
                    Log.w(TAG, "ColorOSLottie parse error ($assetPath): ${result.exception?.message}")
                }
                result.value
            }
        }.onFailure { err ->
            Log.w(TAG, "ColorOSLottie preload failed ($assetPath): ${err.message}")
        }.getOrNull()
        if (comp != null) {
            for (img in comp.images.values) {
                decodeEmbeddedDataUri(img)?.let { bmp ->
                    img.bitmap = bmp
                }
            }
            compositionCache.putIfAbsent(assetPath, comp)
        } else {
            failedKeys.add(assetPath)
        }
        return comp
    }

    fun createPlayer(assets: AssetManager, assetPath: String, loop: Boolean = false): LottiePlayer? {
        val comp = preload(assets, assetPath) ?: return null
        return LottiePlayer(comp, loop)
    }

    /**
     * Живой инстанс Lottie-анимации ColorOS 16 с ручным 120Hz шагом и безопасной отрисовкой в Canvas.
     */
    class LottiePlayer(
        val composition: LottieComposition,
        var loop: Boolean = false
    ) {
        private val drawable = LottieDrawable().apply {
            // Без Callback LottieDrawable.getImageAssetManager() возвращает null и не рисует base64-слои (op_vibrate.json)
            callback = noopDrawableCallback
            setImageAssetDelegate(ImageAssetDelegate { asset ->
                asset.bitmap ?: decodeEmbeddedDataUri(asset)
            })
            setComposition(composition)
            setApplyingOpacityToLayersEnabled(true)
        }
        private val durationSec: Float = (composition.duration / 1000f).coerceAtLeast(0.15f)
        private var progress: Float = 0f
        private var playing: Boolean = false
        private var speed: Float = 1f
        private var lastTint: Int = 0
        private var tintApplied: Boolean = false

        val isPlaying: Boolean
            get() = playing

        fun playFromStart(looping: Boolean = this.loop, playbackSpeed: Float = 1f) {
            loop = looping
            speed = playbackSpeed.coerceIn(0.25f, 3.0f)
            progress = 0f
            playing = true
            drawable.progress = 0f
        }

        fun ensurePlaying(looping: Boolean = true, playbackSpeed: Float = 1f) {
            loop = looping
            speed = playbackSpeed.coerceIn(0.25f, 3.0f)
            if (!playing) {
                playing = true
            }
        }

        fun stopAt(targetProgress: Float = 1f) {
            playing = false
            progress = targetProgress.coerceIn(0f, 1f)
            drawable.progress = progress
        }

        fun setTint(color: Int) {
            if (tintApplied && lastTint == color) return
            runCatching {
                val filter: ColorFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
                drawable.addValueCallback(
                    KeyPath("**"),
                    LottieProperty.COLOR_FILTER,
                    LottieValueCallback(filter)
                )
                lastTint = color
                tintApplied = true
            }
        }

        fun step(dtSec: Float): Boolean {
            if (!playing) return false
            val dt = dtSec.coerceIn(0.001f, 0.05f)
            progress += (dt * speed) / durationSec
            if (progress >= 1f) {
                if (loop) {
                    progress %= 1f
                } else {
                    progress = 1f
                    playing = false
                }
            }
            drawable.progress = progress.coerceIn(0f, 1f)
            return playing
        }

        fun draw(canvas: Canvas, dst: RectF, alpha: Float = 1f) {
            if (alpha <= 0.01f || dst.width() <= 1f || dst.height() <= 1f) return
            val compBounds = composition.bounds
            val cw = compBounds.width().toFloat().coerceAtLeast(1f)
            val ch = compBounds.height().toFloat().coerceAtLeast(1f)
            val scale = min(dst.width() / cw, dst.height() / ch)
            val drawW = cw * scale
            val drawH = ch * scale
            val left = dst.centerX() - drawW * 0.5f
            val top = dst.centerY() - drawH * 0.5f

            val save = canvas.save()
            try {
                canvas.translate(left, top)
                canvas.scale(scale, scale)
                drawable.setBounds(0, 0, compBounds.width(), compBounds.height())
                drawable.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
                drawable.draw(canvas)
            } catch (t: Throwable) {
                // Никогда не роняем SystemUI при сбое отрисовки Lottie
            } finally {
                canvas.restoreToCount(save)
            }
        }
    }
}
