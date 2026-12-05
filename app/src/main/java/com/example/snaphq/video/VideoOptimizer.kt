package com.example.snaphq.video

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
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
        private const val TARGET_FPS = 60f
        private const val VIDEO_BITRATE_BPS = 14_000_000
        private const val AUDIO_BITRATE_BPS = 192_000
        private const val I_FRAME_INTERVAL_SECONDS = 2f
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
            .setEncodingProfileLevel(CodecProfileLevel.AVCProfileHigh, CodecProfileLevel.AVCLevel42)
            .setiFrameIntervalSeconds(I_FRAME_INTERVAL_SECONDS)
            .setEncoderPerformanceParameters(60, 0)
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
                        FrameDropEffect.createDefaultFrameDropEffect(TARGET_FPS)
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
}
