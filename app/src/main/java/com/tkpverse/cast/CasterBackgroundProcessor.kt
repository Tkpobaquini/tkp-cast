package com.tkpverse.cast

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.SegmentationMask
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import livekit.org.webrtc.JavaI420Buffer
import livekit.org.webrtc.VideoFrame
import livekit.org.webrtc.VideoProcessor
import livekit.org.webrtc.VideoSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

enum class CasterBackgroundMode(val id: String) {
    NONE("none"),
    CHROMA_GREEN("chroma_green"),
    BLUR("blur"),
    STUDIO_DARK("studio_dark"),
    STUDIO_NEON("studio_neon"),
    CUSTOM_IMAGE("custom_image");

    val usesCachedBackground: Boolean
        get() = this == STUDIO_DARK || this == STUDIO_NEON || this == CUSTOM_IMAGE

    companion object {
        fun fromId(raw: String?): CasterBackgroundMode {
            return entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: NONE
        }
    }
}

enum class CasterCameraFormat(
    val id: String,
    val outputWidth: Int,
    val outputHeight: Int,
) {
    LANDSCAPE_16_9("16:9", 1280, 720),
    PORTRAIT_9_16("9:16", 720, 1280);

    companion object {
        fun fromId(raw: String?): CasterCameraFormat {
            return entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) }
                ?: LANDSCAPE_16_9
        }
    }
}

/**
 * Procesador de video en tiempo real para el Modo Caster:
 * - Recorte de fondo con Google ML Kit Selfie Segmentation ([NONE], [CHROMA_GREEN], [BLUR],
 *   [STUDIO_DARK], [STUDIO_NEON] y [CUSTOM_IMAGE]).
 * - Los fondos [STUDIO_DARK], [STUDIO_NEON] y [CUSTOM_IMAGE] se pre-generan/convierten una sola
 *   vez a planos I420 cacheados para `(targetWidth, targetHeight)` (0 asignaciones de Bitmap por frame).
 * - Formato manual fijo de salida ([LANDSCAPE_16_9] = 1280×720, [PORTRAIT_9_16] = 720×1280)
 *   independiente de la rotación física del teléfono, aplicado en caliente sin reconectar.
 */
class CasterBackgroundProcessor : VideoProcessor {

    @Volatile
    private var sink: VideoSink? = null

    @Volatile
    private var mode: CasterBackgroundMode = CasterBackgroundMode.NONE

    @Volatile
    private var cameraFormat: CasterCameraFormat = CasterCameraFormat.LANDSCAPE_16_9

    @Volatile
    private var latestMask: MaskSnapshot? = null

    private val maskGeneration = AtomicInteger(0)
    private val inferenceInFlight = AtomicBoolean(false)
    private val segmenterLock = Any()
    private val bufferLock = Any()

    private var segmenter: Segmenter? = null

    // Buffers reutilizables para evitar presión de GC a 30 FPS (solo usados bajo bufferLock).
    private var frameW = 0
    private var frameH = 0
    private var chromaW = 0
    private var chromaH = 0
    private var srcY = ByteArray(0)
    private var srcU = ByteArray(0)
    private var srcV = ByteArray(0)
    private var outY = ByteArray(0)
    private var outU = ByteArray(0)
    private var outV = ByteArray(0)

    // Buffers reutilizables para rotación + recorte centrado + escalado hacia formato objetivo.
    private var finalW = 0
    private var finalH = 0
    private var finalCW = 0
    private var finalCH = 0
    private var finalY = ByteArray(0)
    private var finalU = ByteArray(0)
    private var finalV = ByteArray(0)
    private var uxMapY = IntArray(0)
    private var uyMapY = IntArray(0)
    private var uxMapC = IntArray(0)
    private var uyMapC = IntArray(0)
    private var maskNormX = FloatArray(0)
    private var maskNormY = FloatArray(0)
    private var maskNormCX = FloatArray(0)
    private var maskNormCY = FloatArray(0)

    // Fondo cacheado en planos I420 para STUDIO_DARK, STUDIO_NEON y CUSTOM_IMAGE (0 Bitmap/frame).
    private var customSourceBitmap: Bitmap? = null
    private var customBgVersion = 0
    private var cachedBgMode: CasterBackgroundMode? = null
    private var cachedBgW = 0
    private var cachedBgH = 0
    private var cachedBgCW = 0
    private var cachedBgCH = 0
    private var cachedBgCustomVersion = -1
    private var cachedBgY = ByteArray(0)
    private var cachedBgU = ByteArray(0)
    private var cachedBgV = ByteArray(0)

    // Buffers para inferencia reducida NV21.
    private var inferW = 0
    private var inferH = 0
    private var nv21Buffer = ByteArray(0)

    // Buffers para blur separable en 1/4 de resolución.
    private var blurYW = 0
    private var blurYH = 0
    private var blurCW = 0
    private var blurCH = 0
    private var smallY = IntArray(0)
    private var tmpY = IntArray(0)
    private var blurY = IntArray(0)
    private var smallU = IntArray(0)
    private var tmpU = IntArray(0)
    private var blurU = IntArray(0)
    private var smallV = IntArray(0)
    private var tmpV = IntArray(0)
    private var blurV = IntArray(0)

    private class MaskSnapshot(
        val alpha256: IntArray,
        val width: Int,
        val height: Int,
        val rotation: Int,
        val generation: Int,
    )

    override fun onCapturerStarted(success: Boolean) {
        // Sin estado extra requerido; el segmentador se inicializa perezosamente si mode != NONE.
    }

    override fun onCapturerStopped() {
        release()
    }

    override fun setSink(sink: VideoSink?) {
        this.sink = sink
    }

    fun setBackgroundMode(newMode: CasterBackgroundMode) {
        val previous = mode
        if (previous == newMode) return
        mode = newMode
        if (newMode == CasterBackgroundMode.NONE) {
            maskGeneration.incrementAndGet()
            latestMask = null
            closeSegmenter()
            clearScratchBuffers(recycleCustomBitmap = false)
        } else if (!newMode.usesCachedBackground) {
            synchronized(bufferLock) {
                invalidateCachedBackgroundLocked()
            }
        }
    }

    /**
     * Asigna o limpia la imagen fuente del modo [CasterBackgroundMode.CUSTOM_IMAGE].
     * La propiedad del [Bitmap] se transfiere al procesador para poder regenerar los planos I420
     * al cambiar entre 16:9 y 9:16 sin volver a leer del selector de galería.
     */
    fun setCustomBackgroundBitmap(bitmap: Bitmap?) {
        synchronized(bufferLock) {
            val previous = customSourceBitmap
            if (previous !== bitmap) {
                customSourceBitmap = bitmap
                customBgVersion += 1
                invalidateCachedBackgroundLocked()
                if (previous != null && !previous.isRecycled) {
                    previous.recycle()
                }
            }
        }
    }

    fun getBackgroundMode(): CasterBackgroundMode = mode

    fun setCameraFormat(newFormat: CasterCameraFormat) {
        cameraFormat = newFormat
    }

    fun getCameraFormat(): CasterCameraFormat = cameraFormat

    /**
     * Invalida la máscara cacheada (p. ej. al alternar entre cámara frontal y trasera)
     * manteniendo activo el modo de fondo seleccionado.
     */
    fun resetMask() {
        maskGeneration.incrementAndGet()
        latestMask = null
    }

    /**
     * Libera el segmentador de ML Kit, planos cacheados, buffers temporales y bitmap propio.
     * Conserva el [sink] y el modo seleccionado para que reanudar la cámara funcione sin reconectar.
     */
    fun release() {
        maskGeneration.incrementAndGet()
        latestMask = null
        closeSegmenter()
        clearScratchBuffers(recycleCustomBitmap = true)
    }

    override fun onFrameCaptured(frame: VideoFrame) {
        val activeSink = sink ?: return
        val activeMode = mode
        val activeFormat = cameraFormat
        val rotation = normalizeRotation(frame.rotation)

        val rawW = frame.buffer.width
        val rawH = frame.buffer.height
        val isQuarterTurn = rotation == 90 || rotation == 270
        val uprightW = if (isQuarterTurn) rawH else rawW
        val uprightH = if (isQuarterTurn) rawW else rawH
        val targetW = activeFormat.outputWidth
        val targetH = activeFormat.outputHeight
        val needsFormatTransform = uprightW != targetW || uprightH != targetH

        // Bypass directo sin copia ni inferencia cuando el fondo es Normal y el formato ya coincide.
        if (activeMode == CasterBackgroundMode.NONE && !needsFormatTransform) {
            activeSink.onFrame(frame)
            return
        }

        val i420 = frame.buffer.toI420()
        if (i420 == null) {
            activeSink.onFrame(frame)
            return
        }

        var outFrame: VideoFrame? = null
        try {
            val width = i420.width
            val height = i420.height
            if (width < 2 || height < 2) {
                activeSink.onFrame(frame)
                return
            }

            synchronized(bufferLock) {
                ensureFrameBuffers(width, height)
                copyPlane(i420.dataY, i420.strideY, width, height, srcY)
                copyPlane(i420.dataU, i420.strideU, chromaW, chromaH, srcU)
                copyPlane(i420.dataV, i420.strideV, chromaW, chromaH, srcV)

                if (activeMode.usesCachedBackground) {
                    val hasReadyBackground = ensureCachedBackgroundLocked(
                        targetMode = activeMode,
                        targetW = targetW,
                        targetH = targetH,
                    )
                    if (hasReadyBackground) {
                        submitInferenceIfIdle(width, height, rotation)
                    }

                    ensureFinalBuffers(targetW, targetH)
                    transformPlane(srcY, width, height, finalY, targetW, targetH, rotation, uxMapY, uyMapY)
                    transformPlane(srcU, chromaW, chromaH, finalU, finalCW, finalCH, rotation, uxMapC, uyMapC)
                    transformPlane(srcV, chromaW, chromaH, finalV, finalCW, finalCH, rotation, uxMapC, uyMapC)

                    val mask = latestMask
                    if (
                        hasReadyBackground &&
                        mask != null &&
                        mask.rotation == rotation &&
                        mask.generation == maskGeneration.get()
                    ) {
                        composeCachedBackgroundUpright(
                            rawW = width,
                            rawH = height,
                            targetW = targetW,
                            targetH = targetH,
                            rotation = rotation,
                            mask = mask,
                        )
                    }

                    val outBuffer = JavaI420Buffer.allocate(targetW, targetH)
                    writePlane(finalY, targetW, targetH, outBuffer.dataY, outBuffer.strideY)
                    writePlane(finalU, finalCW, finalCH, outBuffer.dataU, outBuffer.strideU)
                    writePlane(finalV, finalCW, finalCH, outBuffer.dataV, outBuffer.strideV)

                    outFrame = VideoFrame(outBuffer, 0, frame.timestampNs)
                } else {
                    var useComposed = false
                    if (activeMode != CasterBackgroundMode.NONE) {
                        submitInferenceIfIdle(width, height, rotation)

                        val mask = latestMask
                        if (mask != null && mask.rotation == rotation && mask.generation == maskGeneration.get()) {
                            when (activeMode) {
                                CasterBackgroundMode.CHROMA_GREEN -> {
                                    composeChromaGreen(width, height, rotation, mask)
                                    useComposed = true
                                }

                                CasterBackgroundMode.BLUR -> {
                                    composeBlurredBackground(width, height, rotation, mask)
                                    useComposed = true
                                }

                                else -> Unit
                            }
                        }
                    }

                    val planeY = if (useComposed) outY else srcY
                    val planeU = if (useComposed) outU else srcU
                    val planeV = if (useComposed) outV else srcV

                    if (needsFormatTransform) {
                        ensureFinalBuffers(targetW, targetH)
                        transformPlane(planeY, width, height, finalY, targetW, targetH, rotation, uxMapY, uyMapY)
                        transformPlane(planeU, chromaW, chromaH, finalU, finalCW, finalCH, rotation, uxMapC, uyMapC)
                        transformPlane(planeV, chromaW, chromaH, finalV, finalCW, finalCH, rotation, uxMapC, uyMapC)

                        val outBuffer = JavaI420Buffer.allocate(targetW, targetH)
                        writePlane(finalY, targetW, targetH, outBuffer.dataY, outBuffer.strideY)
                        writePlane(finalU, finalCW, finalCH, outBuffer.dataU, outBuffer.strideU)
                        writePlane(finalV, finalCW, finalCH, outBuffer.dataV, outBuffer.strideV)

                        outFrame = VideoFrame(outBuffer, 0, frame.timestampNs)
                    } else if (useComposed) {
                        val outBuffer = JavaI420Buffer.allocate(width, height)
                        writePlane(outY, width, height, outBuffer.dataY, outBuffer.strideY)
                        writePlane(outU, chromaW, chromaH, outBuffer.dataU, outBuffer.strideU)
                        writePlane(outV, chromaW, chromaH, outBuffer.dataV, outBuffer.strideV)

                        outFrame = VideoFrame(outBuffer, frame.rotation, frame.timestampNs)
                    } else {
                        // Sin máscara lista y geometría coincidente: pasar el frame original sin congelar.
                        activeSink.onFrame(frame)
                        return
                    }
                }
            }

            val composed = outFrame
            if (composed != null) {
                activeSink.onFrame(composed)
            } else {
                activeSink.onFrame(frame)
            }
        } catch (_: Exception) {
            activeSink.onFrame(frame)
        } finally {
            outFrame?.release()
            i420.release()
        }
    }

    private fun submitInferenceIfIdle(
        width: Int,
        height: Int,
        rotation: Int,
    ) {
        if (!inferenceInFlight.compareAndSet(false, true)) return

        val generationAtStart = maskGeneration.get()
        try {
            val activeSegmenter = synchronized(segmenterLock) {
                if (mode == CasterBackgroundMode.NONE || maskGeneration.get() != generationAtStart) {
                    inferenceInFlight.set(false)
                    return
                }
                getOrCreateSegmenterLocked()
            }

            ensureInferBuffer(width, height)
            fillDownscaledNv21(width, height)

            val image = InputImage.fromByteArray(
                nv21Buffer,
                inferW,
                inferH,
                rotation,
                InputImage.IMAGE_FORMAT_NV21,
            )

            activeSegmenter.process(image)
                .addOnSuccessListener { segmentationMask ->
                    handleSegmentationResult(segmentationMask, rotation, generationAtStart)
                }
                .addOnCompleteListener {
                    inferenceInFlight.set(false)
                }
        } catch (_: Exception) {
            inferenceInFlight.set(false)
        }
    }

    private fun handleSegmentationResult(
        segmentationMask: SegmentationMask,
        rotation: Int,
        generationAtStart: Int,
    ) {
        if (mode == CasterBackgroundMode.NONE || generationAtStart != maskGeneration.get()) {
            return
        }

        val maskWidth = segmentationMask.width
        val maskHeight = segmentationMask.height
        val total = maskWidth * maskHeight
        if (maskWidth <= 0 || maskHeight <= 0 || total <= 0) return

        val buffer = segmentationMask.buffer
        buffer.order(ByteOrder.nativeOrder())
        buffer.rewind()
        val floatBuffer = buffer.asFloatBuffer()
        if (floatBuffer.remaining() < total) return

        val alpha256 = IntArray(total)
        for (i in 0 until total) {
            val confidence = floatBuffer.get()
            alpha256[i] = confidenceToAlpha256(confidence)
        }

        if (mode != CasterBackgroundMode.NONE && generationAtStart == maskGeneration.get()) {
            latestMask = MaskSnapshot(
                alpha256 = alpha256,
                width = maskWidth,
                height = maskHeight,
                rotation = rotation,
                generation = generationAtStart,
            )
        }
    }

    private fun confidenceToAlpha256(confidence: Float): Int {
        if (confidence <= EDGE_LOW) return 0
        if (confidence >= EDGE_HIGH) return 256
        val t = (confidence - EDGE_LOW) / (EDGE_HIGH - EDGE_LOW)
        // Smoothstep para bordes limpios sin halos duros.
        val smooth = t * t * (3f - 2f * t)
        return (smooth * 256f).toInt().coerceIn(0, 256)
    }

    private fun composeChromaGreen(
        width: Int,
        height: Int,
        rotation: Int,
        mask: MaskSnapshot,
    ) {
        val mw = mask.width
        val mh = mask.height
        val alphaData = mask.alpha256
        val wDenom = (width - 1).coerceAtLeast(1)
        val hDenom = (height - 1).coerceAtLeast(1)
        val cwDenom = (chromaW - 1).coerceAtLeast(1)
        val chDenom = (chromaH - 1).coerceAtLeast(1)

        // Plano Y (resolución completa)
        var rowOffset = 0
        for (y in 0 until height) {
            val sy = y.toFloat() / hDenom
            for (x in 0 until width) {
                val sx = x.toFloat() / wDenom
                val alpha = sampleMaskAlpha256(alphaData, mw, mh, sx, sy, rotation)
                val idx = rowOffset + x
                val fg = srcY[idx].toInt() and 0xFF
                outY[idx] = when {
                    alpha <= 0 -> CHROMA_Y
                    alpha >= 256 -> fg
                    else -> ((fg * alpha + CHROMA_Y * (256 - alpha)) shr 8)
                }.toByte()
            }
            rowOffset += width
        }

        // Planos U y V (mitad de resolución)
        var cRowOffset = 0
        for (cy in 0 until chromaH) {
            val sy = cy.toFloat() / chDenom
            for (cx in 0 until chromaW) {
                val sx = cx.toFloat() / cwDenom
                val alpha = sampleMaskAlpha256(alphaData, mw, mh, sx, sy, rotation)
                val idx = cRowOffset + cx
                val fgU = srcU[idx].toInt() and 0xFF
                val fgV = srcV[idx].toInt() and 0xFF
                outU[idx] = when {
                    alpha <= 0 -> CHROMA_U
                    alpha >= 256 -> fgU
                    else -> ((fgU * alpha + CHROMA_U * (256 - alpha)) shr 8)
                }.toByte()
                outV[idx] = when {
                    alpha <= 0 -> CHROMA_V
                    alpha >= 256 -> fgV
                    else -> ((fgV * alpha + CHROMA_V * (256 - alpha)) shr 8)
                }.toByte()
            }
            cRowOffset += chromaW
        }
    }

    private fun composeBlurredBackground(
        width: Int,
        height: Int,
        rotation: Int,
        mask: MaskSnapshot,
    ) {
        ensureBlurBuffers(width, height)

        // Downsample 4x para Y y 2x sobre chroma (1/4 de la resolución original).
        downsamplePlane(srcY, width, height, smallY, blurYW, blurYH)
        boxBlurSeparable(smallY, tmpY, blurY, blurYW, blurYH, BLUR_RADIUS_Y)

        downsamplePlane(srcU, chromaW, chromaH, smallU, blurCW, blurCH)
        boxBlurSeparable(smallU, tmpU, blurU, blurCW, blurCH, BLUR_RADIUS_UV)

        downsamplePlane(srcV, chromaW, chromaH, smallV, blurCW, blurCH)
        boxBlurSeparable(smallV, tmpV, blurV, blurCW, blurCH, BLUR_RADIUS_UV)

        val mw = mask.width
        val mh = mask.height
        val alphaData = mask.alpha256
        val wDenom = (width - 1).coerceAtLeast(1)
        val hDenom = (height - 1).coerceAtLeast(1)
        val cwDenom = (chromaW - 1).coerceAtLeast(1)
        val chDenom = (chromaH - 1).coerceAtLeast(1)

        var rowOffset = 0
        for (y in 0 until height) {
            val sy = y.toFloat() / hDenom
            for (x in 0 until width) {
                val sx = x.toFloat() / wDenom
                val alpha = sampleMaskAlpha256(alphaData, mw, mh, sx, sy, rotation)
                val idx = rowOffset + x
                val fg = srcY[idx].toInt() and 0xFF
                outY[idx] = if (alpha >= 256) {
                    fg
                } else {
                    val bg = sampleBilinearInt(blurY, blurYW, blurYH, sx, sy)
                    if (alpha <= 0) bg else ((fg * alpha + bg * (256 - alpha)) shr 8)
                }.toByte()
            }
            rowOffset += width
        }

        var cRowOffset = 0
        for (cy in 0 until chromaH) {
            val sy = cy.toFloat() / chDenom
            for (cx in 0 until chromaW) {
                val sx = cx.toFloat() / cwDenom
                val alpha = sampleMaskAlpha256(alphaData, mw, mh, sx, sy, rotation)
                val idx = cRowOffset + cx
                val fgU = srcU[idx].toInt() and 0xFF
                val fgV = srcV[idx].toInt() and 0xFF
                if (alpha >= 256) {
                    outU[idx] = fgU.toByte()
                    outV[idx] = fgV.toByte()
                } else {
                    val bgU = sampleBilinearInt(blurU, blurCW, blurCH, sx, sy)
                    val bgV = sampleBilinearInt(blurV, blurCW, blurCH, sx, sy)
                    if (alpha <= 0) {
                        outU[idx] = bgU.toByte()
                        outV[idx] = bgV.toByte()
                    } else {
                        outU[idx] = ((fgU * alpha + bgU * (256 - alpha)) shr 8).toByte()
                        outV[idx] = ((fgV * alpha + bgV * (256 - alpha)) shr 8).toByte()
                    }
                }
            }
            cRowOffset += chromaW
        }
    }

    /**
     * Compone en vivo `finalY/U/V` (ya orientado en `targetW × targetH`, `rotation = 0`)
     * contra el fondo I420 cacheado (`cachedBgY/U/V`) usando la máscara vertical de ML Kit.
     * Cero asignaciones por frame.
     */
    private fun composeCachedBackgroundUpright(
        rawW: Int,
        rawH: Int,
        targetW: Int,
        targetH: Int,
        rotation: Int,
        mask: MaskSnapshot,
    ) {
        val isQuarter = rotation == 90 || rotation == 270
        val upW = if (isQuarter) rawH else rawW
        val upH = if (isQuarter) rawW else rawH

        val srcAspect = upW.toFloat() / upH.toFloat()
        val dstAspect = targetW.toFloat() / targetH.toFloat()
        val cropW: Float
        val cropH: Float
        if (srcAspect > dstAspect) {
            cropH = upH.toFloat()
            cropW = cropH * dstAspect
        } else {
            cropW = upW.toFloat()
            cropH = cropW / dstAspect
        }
        val cropX0 = (upW - cropW) * 0.5f
        val cropY0 = (upH - cropH) * 0.5f
        val upWDenom = (upW - 1).coerceAtLeast(1)
        val upHDenom = (upH - 1).coerceAtLeast(1)

        for (ox in 0 until targetW) {
            val ux = cropX0 + ((ox + 0.5f) / targetW) * cropW - 0.5f
            maskNormX[ox] = (ux / upWDenom).coerceIn(0f, 1f)
        }
        for (oy in 0 until targetH) {
            val uy = cropY0 + ((oy + 0.5f) / targetH) * cropH - 0.5f
            maskNormY[oy] = (uy / upHDenom).coerceIn(0f, 1f)
        }

        val cropX0Norm = cropX0 / upW
        val cropWNorm = cropW / upW
        val cropY0Norm = cropY0 / upH
        val cropHNorm = cropH / upH
        for (cx in 0 until finalCW) {
            maskNormCX[cx] = (cropX0Norm + ((cx + 0.5f) / finalCW) * cropWNorm).coerceIn(0f, 1f)
        }
        for (cy in 0 until finalCH) {
            maskNormCY[cy] = (cropY0Norm + ((cy + 0.5f) / finalCH) * cropHNorm).coerceIn(0f, 1f)
        }

        val mw = mask.width
        val mh = mask.height
        val alphaData = mask.alpha256

        // Plano Y (resolución completa)
        var rowOffset = 0
        for (oy in 0 until targetH) {
            val my = maskNormY[oy]
            for (ox in 0 until targetW) {
                val alpha = sampleUprightMaskAlpha256(alphaData, mw, mh, maskNormX[ox], my)
                val idx = rowOffset + ox
                when {
                    alpha <= 0 -> finalY[idx] = cachedBgY[idx]
                    alpha >= 256 -> Unit
                    else -> {
                        val fg = finalY[idx].toInt() and 0xFF
                        val bg = cachedBgY[idx].toInt() and 0xFF
                        finalY[idx] = ((fg * alpha + bg * (256 - alpha)) shr 8).toByte()
                    }
                }
            }
            rowOffset += targetW
        }

        // Planos U y V (mitad de resolución)
        var cRowOffset = 0
        for (cy in 0 until finalCH) {
            val my = maskNormCY[cy]
            for (cx in 0 until finalCW) {
                val alpha = sampleUprightMaskAlpha256(alphaData, mw, mh, maskNormCX[cx], my)
                val idx = cRowOffset + cx
                when {
                    alpha <= 0 -> {
                        finalU[idx] = cachedBgU[idx]
                        finalV[idx] = cachedBgV[idx]
                    }

                    alpha >= 256 -> Unit
                    else -> {
                        val inv = 256 - alpha
                        val fgU = finalU[idx].toInt() and 0xFF
                        val bgU = cachedBgU[idx].toInt() and 0xFF
                        finalU[idx] = ((fgU * alpha + bgU * inv) shr 8).toByte()
                        val fgV = finalV[idx].toInt() and 0xFF
                        val bgV = cachedBgV[idx].toInt() and 0xFF
                        finalV[idx] = ((fgV * alpha + bgV * inv) shr 8).toByte()
                    }
                }
            }
            cRowOffset += finalCW
        }
    }

    private fun ensureCachedBackgroundLocked(
        targetMode: CasterBackgroundMode,
        targetW: Int,
        targetH: Int,
    ): Boolean {
        val targetVersion = if (targetMode == CasterBackgroundMode.CUSTOM_IMAGE) customBgVersion else -1
        if (
            cachedBgMode == targetMode &&
            cachedBgW == targetW &&
            cachedBgH == targetH &&
            cachedBgCustomVersion == targetVersion &&
            cachedBgY.isNotEmpty()
        ) {
            return true
        }

        val cw = (targetW + 1) / 2
        val ch = (targetH + 1) / 2
        val ySize = targetW * targetH
        val cSize = cw * ch

        val yPlane = if (cachedBgY.size == ySize) cachedBgY else ByteArray(ySize)
        val uPlane = if (cachedBgU.size == cSize) cachedBgU else ByteArray(cSize)
        val vPlane = if (cachedBgV.size == cSize) cachedBgV else ByteArray(cSize)

        val generated = when (targetMode) {
            CasterBackgroundMode.STUDIO_DARK -> {
                generateStudioDarkPlanes(yPlane, uPlane, vPlane, targetW, targetH, cw, ch)
                true
            }

            CasterBackgroundMode.STUDIO_NEON -> {
                generateStudioNeonPlanes(yPlane, uPlane, vPlane, targetW, targetH, cw, ch)
                true
            }

            CasterBackgroundMode.CUSTOM_IMAGE -> {
                val srcBitmap = customSourceBitmap
                if (srcBitmap == null || srcBitmap.isRecycled) {
                    false
                } else {
                    generateCustomImagePlanes(srcBitmap, yPlane, uPlane, vPlane, targetW, targetH, cw, ch)
                }
            }

            else -> false
        }

        if (!generated) {
            invalidateCachedBackgroundLocked()
            return false
        }

        cachedBgMode = targetMode
        cachedBgW = targetW
        cachedBgH = targetH
        cachedBgCW = cw
        cachedBgCH = ch
        cachedBgCustomVersion = targetVersion
        cachedBgY = yPlane
        cachedBgU = uPlane
        cachedBgV = vPlane
        return true
    }

    private fun generateStudioDarkPlanes(
        yPlane: ByteArray,
        uPlane: ByteArray,
        vPlane: ByteArray,
        width: Int,
        height: Int,
        cw: Int,
        ch: Int,
    ) {
        val invW = 1f / width
        val invH = 1f / height
        var rowOffset = 0
        for (y in 0 until height) {
            val ny = (y + 0.5f) * invH
            val dy = (ny - 0.40f) * 1.35f
            val dy2 = dy * dy
            val vy = ny - 0.5f
            val vy2 = vy * vy
            val baseBand = (1f - abs(ny - 0.46f) * 1.35f).coerceIn(0f, 1f)
            val isEvenRow = (y and 1) == 0
            val cRowOffset = (y shr 1) * cw

            for (x in 0 until width) {
                val nx = (x + 0.5f) * invW
                val dx = (nx - 0.50f) * 1.15f
                val spotRaw = (1f - (dx * dx + dy2) / 0.68f).coerceAtLeast(0f)
                val spot = spotRaw * spotRaw
                val vx = nx - 0.5f
                val vig = (1f - (vx * vx + vy2) * 1.45f).coerceIn(0.45f, 1f)

                val r = ((10f + 10f * baseBand + 26f * spot) * vig).toInt().coerceIn(0, 255)
                val g = ((14f + 15f * baseBand + 36f * spot) * vig).toInt().coerceIn(0, 255)
                val b = ((21f + 22f * baseBand + 50f * spot) * vig).toInt().coerceIn(0, 255)

                yPlane[rowOffset + x] = rgbToY(r, g, b)
                if (isEvenRow && (x and 1) == 0) {
                    val cx = x shr 1
                    if (cx < cw && (y shr 1) < ch) {
                        val cIdx = cRowOffset + cx
                        uPlane[cIdx] = rgbToU(r, g, b)
                        vPlane[cIdx] = rgbToV(r, g, b)
                    }
                }
            }
            rowOffset += width
        }
    }

    private fun generateStudioNeonPlanes(
        yPlane: ByteArray,
        uPlane: ByteArray,
        vPlane: ByteArray,
        width: Int,
        height: Int,
        cw: Int,
        ch: Int,
    ) {
        val invW = 1f / width
        val invH = 1f / height
        var rowOffset = 0
        for (y in 0 until height) {
            val ny = (y + 0.5f) * invH
            val cyDy = (ny - 0.30f) * 1.2f
            val cyDy2 = cyDy * cyDy
            val puDy = (ny - 0.28f) * 1.2f
            val puDy2 = puDy * puDy
            val blDy = (ny - 0.92f) * 1.25f
            val blDy2 = blDy * blDy
            val horizonRaw = (1f - abs(ny - 0.72f) / 0.08f).coerceAtLeast(0f)
            val horizon = horizonRaw * horizonRaw * 0.24f
            val vy = ny - 0.5f
            val vy2 = vy * vy
            val isEvenRow = (y and 1) == 0
            val cRowOffset = (y shr 1) * cw

            for (x in 0 until width) {
                val nx = (x + 0.5f) * invW
                val cyDx = nx - 0.10f
                val cyRaw = (1f - (cyDx * cyDx + cyDy2) / 0.58f).coerceAtLeast(0f)
                val cyanGlow = cyRaw * cyRaw

                val puDx = nx - 0.90f
                val puRaw = (1f - (puDx * puDx + puDy2) / 0.58f).coerceAtLeast(0f)
                val purpleGlow = puRaw * puRaw

                val blDx = (nx - 0.50f) * 0.85f
                val blRaw = (1f - (blDx * blDx + blDy2) / 0.66f).coerceAtLeast(0f)
                val blueGlow = blRaw * blRaw

                val vx = nx - 0.5f
                val vig = (1f - (vx * vx + vy2) * 0.85f).coerceIn(0.62f, 1f)

                val r = ((7f + 88f * purpleGlow + 24f * blueGlow + 8f * horizon) * vig)
                    .toInt().coerceIn(0, 255)
                val g = ((10f + 118f * cyanGlow + 40f * purpleGlow + 52f * blueGlow + 42f * horizon) * vig)
                    .toInt().coerceIn(0, 255)
                val b = ((18f + 140f * cyanGlow + 136f * purpleGlow + 108f * blueGlow + 56f * horizon) * vig)
                    .toInt().coerceIn(0, 255)

                yPlane[rowOffset + x] = rgbToY(r, g, b)
                if (isEvenRow && (x and 1) == 0) {
                    val cx = x shr 1
                    if (cx < cw && (y shr 1) < ch) {
                        val cIdx = cRowOffset + cx
                        uPlane[cIdx] = rgbToU(r, g, b)
                        vPlane[cIdx] = rgbToV(r, g, b)
                    }
                }
            }
            rowOffset += width
        }
    }

    private fun generateCustomImagePlanes(
        source: Bitmap,
        yPlane: ByteArray,
        uPlane: ByteArray,
        vPlane: ByteArray,
        width: Int,
        height: Int,
        cw: Int,
        ch: Int,
    ): Boolean {
        var scaled: Bitmap? = null
        return try {
            val srcW = source.width
            val srcH = source.height
            if (srcW < 2 || srcH < 2) return false

            val srcAspect = srcW.toFloat() / srcH.toFloat()
            val dstAspect = width.toFloat() / height.toFloat()
            val srcRect = if (srcAspect > dstAspect) {
                val cropW = (srcH * dstAspect).toInt().coerceIn(1, srcW)
                val left = (srcW - cropW) / 2
                Rect(left, 0, left + cropW, srcH)
            } else {
                val cropH = (srcW / dstAspect).toInt().coerceIn(1, srcH)
                val top = (srcH - cropH) / 2
                Rect(0, top, srcW, top + cropH)
            }

            val targetBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            scaled = targetBitmap
            val canvas = Canvas(targetBitmap)
            canvas.drawBitmap(source, srcRect, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))

            val argb = IntArray(width * height)
            targetBitmap.getPixels(argb, 0, width, 0, 0, width, height)

            for (i in argb.indices) {
                val pixel = argb[i]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                yPlane[i] = rgbToY(r, g, b)
            }

            var cIdx = 0
            for (cy in 0 until ch) {
                val y0 = (cy shl 1).coerceAtMost(height - 1)
                val y1 = (y0 + 1).coerceAtMost(height - 1)
                val row0 = y0 * width
                val row1 = y1 * width
                for (cx in 0 until cw) {
                    val x0 = (cx shl 1).coerceAtMost(width - 1)
                    val x1 = (x0 + 1).coerceAtMost(width - 1)
                    val p00 = argb[row0 + x0]
                    val p01 = argb[row0 + x1]
                    val p10 = argb[row1 + x0]
                    val p11 = argb[row1 + x1]
                    val r = (((p00 shr 16) and 0xFF) + ((p01 shr 16) and 0xFF) +
                        ((p10 shr 16) and 0xFF) + ((p11 shr 16) and 0xFF)) shr 2
                    val g = (((p00 shr 8) and 0xFF) + ((p01 shr 8) and 0xFF) +
                        ((p10 shr 8) and 0xFF) + ((p11 shr 8) and 0xFF)) shr 2
                    val b = ((p00 and 0xFF) + (p01 and 0xFF) +
                        (p10 and 0xFF) + (p11 and 0xFF)) shr 2
                    uPlane[cIdx] = rgbToU(r, g, b)
                    vPlane[cIdx] = rgbToV(r, g, b)
                    cIdx++
                }
            }
            true
        } catch (_: Throwable) {
            false
        } finally {
            scaled?.recycle()
        }
    }

    private fun rgbToY(r: Int, g: Int, b: Int): Byte {
        return (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(16, 235).toByte()
    }

    private fun rgbToU(r: Int, g: Int, b: Int): Byte {
        return (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(16, 240).toByte()
    }

    private fun rgbToV(r: Int, g: Int, b: Int): Byte {
        return (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(16, 240).toByte()
    }

    private fun invalidateCachedBackgroundLocked() {
        cachedBgMode = null
        cachedBgW = 0
        cachedBgH = 0
        cachedBgCW = 0
        cachedBgCH = 0
        cachedBgCustomVersion = -1
        cachedBgY = ByteArray(0)
        cachedBgU = ByteArray(0)
        cachedBgV = ByteArray(0)
    }

    /**
     * Mapea coordenadas normalizadas del buffer sin rotar (sx, sy) a coordenadas de la máscara
     * vertical generada por ML Kit tras aplicar [rotation] en sentido horario.
     */
    private fun sampleMaskAlpha256(
        alphaData: IntArray,
        maskW: Int,
        maskH: Int,
        sx: Float,
        sy: Float,
        rotation: Int,
    ): Int {
        val mx: Float
        val my: Float
        when (rotation) {
            90 -> {
                mx = 1f - sy
                my = sx
            }

            180 -> {
                mx = 1f - sx
                my = 1f - sy
            }

            270 -> {
                mx = sy
                my = 1f - sx
            }

            else -> {
                mx = sx
                my = sy
            }
        }
        return sampleUprightMaskAlpha256(alphaData, maskW, maskH, mx, my)
    }

    private fun sampleUprightMaskAlpha256(
        alphaData: IntArray,
        maskW: Int,
        maskH: Int,
        mx: Float,
        my: Float,
    ): Int {
        val fx = (mx * (maskW - 1)).coerceIn(0f, (maskW - 1).toFloat())
        val fy = (my * (maskH - 1)).coerceIn(0f, (maskH - 1).toFloat())
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val x1 = (x0 + 1).coerceAtMost(maskW - 1)
        val y1 = (y0 + 1).coerceAtMost(maskH - 1)
        val dx = fx - x0
        val dy = fy - y0

        val row0 = y0 * maskW
        val row1 = y1 * maskW
        val top = alphaData[row0 + x0] + (alphaData[row0 + x1] - alphaData[row0 + x0]) * dx
        val bottom = alphaData[row1 + x0] + (alphaData[row1 + x1] - alphaData[row1 + x0]) * dx
        return (top + (bottom - top) * dy).toInt().coerceIn(0, 256)
    }

    private fun sampleBilinearInt(
        data: IntArray,
        w: Int,
        h: Int,
        sx: Float,
        sy: Float,
    ): Int {
        val fx = (sx * (w - 1)).coerceIn(0f, (w - 1).toFloat())
        val fy = (sy * (h - 1)).coerceIn(0f, (h - 1).toFloat())
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val dx = fx - x0
        val dy = fy - y0

        val row0 = y0 * w
        val row1 = y1 * w
        val top = data[row0 + x0] + (data[row0 + x1] - data[row0 + x0]) * dx
        val bottom = data[row1 + x0] + (data[row1 + x1] - data[row1 + x0]) * dx
        return (top + (bottom - top) * dy).toInt().coerceIn(0, 255)
    }

    private fun downsamplePlane(
        src: ByteArray,
        srcW: Int,
        srcH: Int,
        dst: IntArray,
        dstW: Int,
        dstH: Int,
    ) {
        var dstIdx = 0
        for (dy in 0 until dstH) {
            val sy = (dy * srcH) / dstH
            val rowOffset = sy * srcW
            for (dx in 0 until dstW) {
                val sx = (dx * srcW) / dstW
                dst[dstIdx++] = src[rowOffset + sx].toInt() and 0xFF
            }
        }
    }

    private fun boxBlurSeparable(
        input: IntArray,
        temp: IntArray,
        output: IntArray,
        w: Int,
        h: Int,
        radius: Int,
    ) {
        val window = radius * 2 + 1

        // Pasada horizontal con ventana deslizante
        for (y in 0 until h) {
            val row = y * w
            var sum = 0
            for (k in -radius..radius) {
                sum += input[row + k.coerceIn(0, w - 1)]
            }
            for (x in 0 until w) {
                temp[row + x] = sum / window
                val removeX = (x - radius).coerceIn(0, w - 1)
                val addX = (x + radius + 1).coerceIn(0, w - 1)
                sum += input[row + addX] - input[row + removeX]
            }
        }

        // Pasada vertical con ventana deslizante
        for (x in 0 until w) {
            var sum = 0
            for (k in -radius..radius) {
                sum += temp[k.coerceIn(0, h - 1) * w + x]
            }
            for (y in 0 until h) {
                output[y * w + x] = sum / window
                val removeY = (y - radius).coerceIn(0, h - 1)
                val addY = (y + radius + 1).coerceIn(0, h - 1)
                sum += temp[addY * w + x] - temp[removeY * w + x]
            }
        }
    }

    private fun fillDownscaledNv21(width: Int, height: Int) {
        val iw = inferW
        val ih = inferH
        val ySize = iw * ih
        val uvH = ih / 2
        val uvW = iw / 2

        // Plano Y
        var dstY = 0
        for (y in 0 until ih) {
            val sy = (y * height) / ih
            val srcRow = sy * width
            for (x in 0 until iw) {
                val sx = (x * width) / iw
                nv21Buffer[dstY++] = srcY[srcRow + sx]
            }
        }

        // Planos V y U intercalados (NV21: V primero, luego U)
        var dstUv = ySize
        for (cy in 0 until uvH) {
            val scy = (cy * chromaH) / uvH
            val srcRow = scy * chromaW
            for (cx in 0 until uvW) {
                val scx = (cx * chromaW) / uvW
                val srcIdx = srcRow + scx
                nv21Buffer[dstUv++] = srcV[srcIdx]
                nv21Buffer[dstUv++] = srcU[srcIdx]
            }
        }
    }

    private fun ensureFrameBuffers(width: Int, height: Int) {
        if (frameW == width && frameH == height && srcY.isNotEmpty()) return
        frameW = width
        frameH = height
        chromaW = (width + 1) / 2
        chromaH = (height + 1) / 2
        val ySize = width * height
        val cSize = chromaW * chromaH
        srcY = ByteArray(ySize)
        srcU = ByteArray(cSize)
        srcV = ByteArray(cSize)
        outY = ByteArray(ySize)
        outU = ByteArray(cSize)
        outV = ByteArray(cSize)
    }

    private fun ensureFinalBuffers(targetW: Int, targetH: Int) {
        if (finalW == targetW && finalH == targetH && finalY.isNotEmpty()) return
        finalW = targetW
        finalH = targetH
        finalCW = (targetW + 1) / 2
        finalCH = (targetH + 1) / 2
        val ySize = targetW * targetH
        val cSize = finalCW * finalCH
        finalY = ByteArray(ySize)
        finalU = ByteArray(cSize)
        finalV = ByteArray(cSize)
        uxMapY = IntArray(targetW)
        uyMapY = IntArray(targetH)
        uxMapC = IntArray(finalCW)
        uyMapC = IntArray(finalCH)
        maskNormX = FloatArray(targetW)
        maskNormY = FloatArray(targetH)
        maskNormCX = FloatArray(finalCW)
        maskNormCY = FloatArray(finalCH)
    }

    /**
     * Rota (sentido horario), recorta centrado para respetar la relación de aspecto destino
     * y escala un plano I420 dejando salida vertical (`rotation = 0`).
     */
    private fun transformPlane(
        src: ByteArray,
        srcW: Int,
        srcH: Int,
        dst: ByteArray,
        dstW: Int,
        dstH: Int,
        rotation: Int,
        uxMap: IntArray,
        uyMap: IntArray,
    ) {
        val isQuarter = rotation == 90 || rotation == 270
        val upW = if (isQuarter) srcH else srcW
        val upH = if (isQuarter) srcW else srcH

        val srcAspect = upW.toFloat() / upH.toFloat()
        val dstAspect = dstW.toFloat() / dstH.toFloat()
        val cropW: Float
        val cropH: Float
        if (srcAspect > dstAspect) {
            cropH = upH.toFloat()
            cropW = cropH * dstAspect
        } else {
            cropW = upW.toFloat()
            cropH = cropW / dstAspect
        }
        val cropX0 = (upW - cropW) * 0.5f
        val cropY0 = (upH - cropH) * 0.5f

        for (ox in 0 until dstW) {
            uxMap[ox] = (cropX0 + ((ox + 0.5f) / dstW) * cropW - 0.5f)
                .toInt()
                .coerceIn(0, upW - 1)
        }
        for (oy in 0 until dstH) {
            uyMap[oy] = (cropY0 + ((oy + 0.5f) / dstH) * cropH - 0.5f)
                .toInt()
                .coerceIn(0, upH - 1)
        }

        val maxBx = srcW - 1
        val maxBy = srcH - 1
        var dstIdx = 0
        when (rotation) {
            90 -> {
                for (oy in 0 until dstH) {
                    val bx = uyMap[oy]
                    for (ox in 0 until dstW) {
                        val by = maxBy - uxMap[ox]
                        dst[dstIdx++] = src[by * srcW + bx]
                    }
                }
            }

            180 -> {
                for (oy in 0 until dstH) {
                    val by = maxBy - uyMap[oy]
                    val rowOffset = by * srcW
                    for (ox in 0 until dstW) {
                        val bx = maxBx - uxMap[ox]
                        dst[dstIdx++] = src[rowOffset + bx]
                    }
                }
            }

            270 -> {
                for (oy in 0 until dstH) {
                    val bx = maxBx - uyMap[oy]
                    for (ox in 0 until dstW) {
                        val by = uxMap[ox]
                        dst[dstIdx++] = src[by * srcW + bx]
                    }
                }
            }

            else -> {
                for (oy in 0 until dstH) {
                    val by = uyMap[oy]
                    val rowOffset = by * srcW
                    for (ox in 0 until dstW) {
                        dst[dstIdx++] = src[rowOffset + uxMap[ox]]
                    }
                }
            }
        }
    }

    private fun ensureInferBuffer(width: Int, height: Int) {
        val targetW = (((width / INFER_DOWNSCALE) / 2) * 2).coerceAtLeast(2)
        val targetH = (((height / INFER_DOWNSCALE) / 2) * 2).coerceAtLeast(2)
        val requiredSize = targetW * targetH * 3 / 2
        if (inferW == targetW && inferH == targetH && nv21Buffer.size == requiredSize) return
        inferW = targetW
        inferH = targetH
        nv21Buffer = ByteArray(requiredSize)
    }

    private fun ensureBlurBuffers(width: Int, height: Int) {
        val yw = (width / BLUR_DOWNSCALE).coerceAtLeast(8)
        val yh = (height / BLUR_DOWNSCALE).coerceAtLeast(8)
        val cw = (yw / 2).coerceAtLeast(4)
        val ch = (yh / 2).coerceAtLeast(4)
        if (blurYW == yw && blurYH == yh && blurY.isNotEmpty()) return
        blurYW = yw
        blurYH = yh
        blurCW = cw
        blurCH = ch
        val ySize = yw * yh
        val cSize = cw * ch
        smallY = IntArray(ySize)
        tmpY = IntArray(ySize)
        blurY = IntArray(ySize)
        smallU = IntArray(cSize)
        tmpU = IntArray(cSize)
        blurU = IntArray(cSize)
        smallV = IntArray(cSize)
        tmpV = IntArray(cSize)
        blurV = IntArray(cSize)
    }

    private fun copyPlane(
        src: ByteBuffer,
        stride: Int,
        width: Int,
        height: Int,
        dst: ByteArray,
    ) {
        val dup = src.duplicate()
        if (stride == width) {
            dup.rewind()
            dup.get(dst, 0, width * height)
            return
        }
        for (y in 0 until height) {
            dup.position(y * stride)
            dup.get(dst, y * width, width)
        }
    }

    private fun writePlane(
        src: ByteArray,
        width: Int,
        height: Int,
        dst: ByteBuffer,
        stride: Int,
    ) {
        val dup = dst.duplicate()
        if (stride == width) {
            dup.rewind()
            dup.put(src, 0, width * height)
            return
        }
        for (y in 0 until height) {
            dup.position(y * stride)
            dup.put(src, y * width, width)
        }
    }

    private fun getOrCreateSegmenterLocked(): Segmenter {
        segmenter?.let { return it }
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
            .enableRawSizeMask()
            .build()
        return Segmentation.getClient(options).also { segmenter = it }
    }

    private fun closeSegmenter() {
        synchronized(segmenterLock) {
            val active = segmenter ?: return
            segmenter = null
            try {
                active.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun clearScratchBuffers(recycleCustomBitmap: Boolean) {
        synchronized(bufferLock) {
            frameW = 0
            frameH = 0
            chromaW = 0
            chromaH = 0
            srcY = ByteArray(0)
            srcU = ByteArray(0)
            srcV = ByteArray(0)
            outY = ByteArray(0)
            outU = ByteArray(0)
            outV = ByteArray(0)
            finalW = 0
            finalH = 0
            finalCW = 0
            finalCH = 0
            finalY = ByteArray(0)
            finalU = ByteArray(0)
            finalV = ByteArray(0)
            uxMapY = IntArray(0)
            uyMapY = IntArray(0)
            uxMapC = IntArray(0)
            uyMapC = IntArray(0)
            maskNormX = FloatArray(0)
            maskNormY = FloatArray(0)
            maskNormCX = FloatArray(0)
            maskNormCY = FloatArray(0)
            invalidateCachedBackgroundLocked()
            if (recycleCustomBitmap) {
                val bitmap = customSourceBitmap
                customSourceBitmap = null
                if (bitmap != null && !bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }
            inferW = 0
            inferH = 0
            nv21Buffer = ByteArray(0)
            blurYW = 0
            blurYH = 0
            blurCW = 0
            blurCH = 0
            smallY = IntArray(0)
            tmpY = IntArray(0)
            blurY = IntArray(0)
            smallU = IntArray(0)
            tmpU = IntArray(0)
            blurU = IntArray(0)
            smallV = IntArray(0)
            tmpV = IntArray(0)
            blurV = IntArray(0)
        }
    }

    private fun normalizeRotation(rotation: Int): Int {
        return when (((rotation % 360) + 360) % 360) {
            90 -> 90
            180 -> 180
            270 -> 270
            else -> 0
        }
    }

    companion object {
        // BT.601 rango limitado equivalente a verde puro #00FF00 para chroma key en OBS.
        private const val CHROMA_Y = 145
        private const val CHROMA_U = 54
        private const val CHROMA_V = 34

        // Umbral con smoothstep para bordes limpios sin halo.
        private const val EDGE_LOW = 0.35f
        private const val EDGE_HIGH = 0.70f

        private const val INFER_DOWNSCALE = 4
        private const val BLUR_DOWNSCALE = 4
        private const val BLUR_RADIUS_Y = 5
        private const val BLUR_RADIUS_UV = 3
    }
}
