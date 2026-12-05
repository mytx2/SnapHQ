package com.example.snaphq.video

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.GLES20
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.io.FileInputStream

@OptIn(UnstableApi::class)
class VideoOptimizer(private val context: Context) {

    companion object {
        private const val TARGET_SHORT_EDGE = 1080
        private const val TARGET_LONG_EDGE = 1920
        private const val TARGET_FPS = 30f
        private const val VIDEO_BITRATE_BPS = 6_000_000
        private const val AUDIO_BITRATE_BPS = 192_000
        private const val I_FRAME_INTERVAL_SECONDS = 1f
        private const val SHARPEN_AMOUNT = 0.35f
        private const val VIBRANCE_AMOUNT = 0.22f
        private const val SATURATION_AMOUNT = 1.12f
        private const val OUTPUT_SUBDIR = "SnapHQ"
    }

    interface Callback {
        fun onSuccess(savedUri: Uri)
        fun onError(exception: Exception)
    }

    fun optimizeAndShareToSnapchat(sourceUri: Uri, onError: (Exception) -> Unit = {}) {
        optimize(
            sourceUri,
            object : Callback {
                override fun onSuccess(savedUri: Uri) = shareToSnapchat(savedUri)
                override fun onError(exception: Exception) = onError(exception)
            }
        )
    }

    fun optimize(sourceUri: Uri, callback: Callback) {
        val (targetWidth, targetHeight) = resolveTargetDimensions(sourceUri)
        val tempOutputFile = File(context.cacheDir, "snaphq_${System.currentTimeMillis()}.mp4")

        val videoEncoderSettings = VideoEncoderSettings.Builder()
            .setBitrate(VIDEO_BITRATE_BPS)
            .setBitrateMode(EncoderCapabilities.BITRATE_MODE_VBR)
            .setEncodingProfileLevel(CodecProfileLevel.AVCProfileHigh, CodecProfileLevel.AVCLevel41)
            .setiFrameIntervalSeconds(I_FRAME_INTERVAL_SECONDS)
            .setEncoderPerformanceParameters(30, 0)
            .build()

        val audioEncoderSettings = AudioEncoderSettings.Builder()
            .setBitrate(AUDIO_BITRATE_BPS)
            .build()

        val encoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(videoEncoderSettings)
            .setRequestedAudioEncoderSettings(audioEncoderSettings)
            .setEnableFallback(true)
            .build()

        val editedMediaItem = EditedMediaItem.Builder(MediaItem.fromUri(sourceUri))
            .setEffects(
                Effects(
                    emptyList(),
                    listOf(
                        Presentation.createForWidthAndHeight(
                            targetWidth, targetHeight, Presentation.LAYOUT_SCALE_TO_FIT
                        ),
                        FrameDropEffect.createDefaultFrameDropEffect(TARGET_FPS),
                        SharpenEffect(SHARPEN_AMOUNT, VIBRANCE_AMOUNT, SATURATION_AMOUNT)
                    )
                )
            )
            .build()

        val composition = Composition.Builder(EditedMediaItemSequence(editedMediaItem))
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()

        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    try {
                        val savedUri = saveToMovies(
                            tempOutputFile, "SnapHQ_${System.currentTimeMillis()}.mp4"
                        )
                        tempOutputFile.delete()
                        callback.onSuccess(savedUri)
                    } catch (e: Exception) {
                        callback.onError(e)
                    }
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    tempOutputFile.delete()
                    callback.onError(exportException)
                }
            })
            .build()

        transformer.start(composition, tempOutputFile.absolutePath)
    }

    private fun resolveTargetDimensions(sourceUri: Uri): Pair<Int, Int> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, sourceUri)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: TARGET_SHORT_EDGE
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: TARGET_LONG_EDGE
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            val isPortraitSource = if (rotation == 90 || rotation == 270) width > height else height >= width
            if (isPortraitSource) TARGET_SHORT_EDGE to TARGET_LONG_EDGE else TARGET_LONG_EDGE to TARGET_SHORT_EDGE
        } finally {
            retriever.release()
        }
    }

    private fun saveToMovies(sourceFile: File, displayName: String): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$OUTPUT_SUBDIR")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val itemUri = resolver.insert(collection, values)
            ?: throw IllegalStateException("MediaStore insert failed")

        resolver.openOutputStream(itemUri)?.use { out ->
            FileInputStream(sourceFile).use { input -> input.copyTo(out) }
        } ?: throw IllegalStateException("Output stream failed")

        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        resolver.update(itemUri, values, null, null)

        return itemUri
    }

    fun shareToSnapchat(videoUri: Uri) {
        val directIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, videoUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage("com.snapchat.android")
        }

        val intentToLaunch = if (directIntent.resolveActivity(context.packageManager) != null) {
            directIntent
        } else {
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "video/mp4"
                    putExtra(Intent.EXTRA_STREAM, videoUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                "Share optimized video"
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        context.startActivity(intentToLaunch)
    }

    private class SharpenEffect(
        private val sharpness: Float,
        private val vibrance: Float,
        private val saturation: Float
    ) : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            return SharpenShaderProgram(useHdr, sharpness, vibrance, saturation)
        }
    }

    private class SharpenShaderProgram(
        useHdr: Boolean,
        private val sharpness: Float,
        private val vibrance: Float,
        private val saturation: Float
    ) : BaseGlShaderProgram(useHdr, 1) {

        private var inputWidth = 1
        private var inputHeight = 1
        private val glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
            setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), 4)
            setBufferAttribute("aTexSamplingCoord", GlUtil.getTextureCoordinateBounds(), 4)
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            this.inputWidth = inputWidth
            this.inputHeight = inputHeight
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            glProgram.use()
            glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            glProgram.setFloatsUniform(
                "uTexelSize",
                floatArrayOf(1.0f / inputWidth.toFloat(), 1.0f / inputHeight.toFloat())
            )
            glProgram.setFloatUniform("uSharpness", sharpness)
            glProgram.setFloatUniform("uVibrance", vibrance)
            glProgram.setFloatUniform("uSaturation", saturation)
            glProgram.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
        }

        override fun release() {
            super.release()
            glProgram.delete()
        }

        companion object {
            private const val VERTEX_SHADER = """
                #version 100
                attribute vec4 aFramePosition;
                attribute vec4 aTexSamplingCoord;
                varying vec2 vTexSamplingCoord;
                void main() {
                  gl_Position = aFramePosition;
                  vTexSamplingCoord = aTexSamplingCoord.xy;
                }
            """

            private const val FRAGMENT_SHADER = """
                #version 100
                precision mediump float;
                uniform sampler2D uTexSampler;
                uniform vec2 uTexelSize;
                uniform float uSharpness;
                uniform float uVibrance;
                uniform float uSaturation;
                varying vec2 vTexSamplingCoord;
                void main() {
                  vec4 center = texture2D(uTexSampler, vTexSamplingCoord);
                  vec3 top = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, -uTexelSize.y)).rgb;
                  vec3 bottom = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, uTexelSize.y)).rgb;
                  vec3 left = texture2D(uTexSampler, vTexSamplingCoord + vec2(-uTexelSize.x, 0.0)).rgb;
                  vec3 right = texture2D(uTexSampler, vTexSamplingCoord + vec2(uTexelSize.x, 0.0)).rgb;
                  vec3 blur = (top + bottom + left + right) * 0.25;
                  vec3 sharpened = center.rgb + (center.rgb - blur) * uSharpness;
                  float luma = dot(sharpened, vec3(0.2126, 0.7152, 0.0722));
                  float maxChannel = max(sharpened.r, max(sharpened.g, sharpened.b));
                  float minChannel = min(sharpened.r, min(sharpened.g, sharpened.b));
                  float sat = maxChannel - minChannel;
                  float vibranceBoost = 1.0 + uVibrance * (1.0 - sat);
                  vec3 colored = mix(vec3(luma), sharpened, vibranceBoost * uSaturation);
                  colored = clamp((colored - 0.5) * 1.04 + 0.5, 0.0, 1.0);
                  gl_FragColor = vec4(colored, center.a);
                }
            """
        }
    }
}
