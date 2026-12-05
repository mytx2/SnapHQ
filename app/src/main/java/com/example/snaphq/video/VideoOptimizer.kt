package com.example.snaphq.video

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import kotlin.math.abs

class VideoOptimizer(private val context: Context) {

    companion object {
        private const val TARGET_SHORT_EDGE = 1080
        private const val TARGET_LONG_EDGE = 1920
        private const val DEFAULT_TARGET_FPS = 30
        private const val BITRATE_30FPS = 12_000_000
        private const val BITRATE_60FPS = 20_000_000
        private const val I_FRAME_INTERVAL_SEC = 2
        private const val OUTPUT_SUBDIR = "SnapHD"
        private const val TIMEOUT_US = 10_000L
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private val executor = Executors.newSingleThreadExecutor()
        private val mainHandler = Handler(Looper.getMainLooper())
    }

    interface Callback {
        fun onSuccess(savedUri: Uri)
        fun onError(exception: Exception)
    }

    fun optimizeAndShareToSnapchat(sourceUri: Uri, onError: (Exception) -> Unit = {}) {
        optimize(
            sourceUri,
            DEFAULT_TARGET_FPS,
            object : Callback {
                override fun onSuccess(savedUri: Uri) = shareToSnapchat(savedUri)
                override fun onError(exception: Exception) = onError(exception)
            }
        )
    }

    fun optimize(sourceUri: Uri, callback: Callback) {
        optimize(sourceUri, DEFAULT_TARGET_FPS, callback)
    }

    fun optimize(sourceUri: Uri, targetFps: Int, callback: Callback) {
        val safeFps = if (targetFps >= 50) 60 else 30
        executor.execute {
            val tempFile = File(context.cacheDir, "snaphd_v2_${System.currentTimeMillis()}.mp4")
            try {
                transcodeHardwarePipeline(sourceUri, tempFile, safeFps)
                val savedUri = saveToMovies(tempFile, "SnapHD_${System.currentTimeMillis()}.mp4")
                tempFile.delete()
                mainHandler.post { callback.onSuccess(savedUri) }
            } catch (e: Exception) {
                tempFile.delete()
                mainHandler.post { callback.onError(e) }
            }
        }
    }

    private fun transcodeHardwarePipeline(sourceUri: Uri, outputFile: File, targetFps: Int) {
        val sourceInfo = inspectSourceVideo(sourceUri)
        val targetWidth = sourceInfo.targetWidth
        val targetHeight = sourceInfo.targetHeight
        val targetBitrate = if (targetFps > 30) BITRATE_60FPS else BITRATE_30FPS

        val videoExtractor = MediaExtractor()
        var audioExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var eglState: EglRenderer? = null
        var decoderSurface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        val surfaceThread = HandlerThread("SnapHDSurfaceThread").apply { start() }

        try {
            videoExtractor.setDataSource(context, sourceUri, null)
            val videoTrackIndex = selectTrack(videoExtractor, "video/")
            if (videoTrackIndex < 0) {
                throw IllegalArgumentException("No video track found in source")
            }
            videoExtractor.selectTrack(videoTrackIndex)
            val inputVideoFormat = videoExtractor.getTrackFormat(videoTrackIndex)
            val inputMime = inputVideoFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalArgumentException("Missing video MIME type")

            // Setup separate audio extractor for clean Android 16 PTS shifting & interleaving
            val probeAudio = MediaExtractor()
            probeAudio.setDataSource(context, sourceUri, null)
            val audioTrackIdx = selectTrack(probeAudio, "audio/")
            val inputAudioFormat: MediaFormat? = if (audioTrackIdx >= 0) {
                probeAudio.selectTrack(audioTrackIdx)
                audioExtractor = probeAudio
                probeAudio.getTrackFormat(audioTrackIdx)
            } else {
                probeAudio.release()
                null
            }

            // Configure H.264 Hardware Encoder
            val encoderFormat = createAvcEncoderFormat(targetWidth, targetHeight, targetFps, targetBitrate)
            encoder = createHardwareAvcEncoder(targetWidth, targetHeight, targetFps)
            encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encoderInputSurface = encoder.createInputSurface()
            encoder.start()

            // Setup EGL14 + OpenGL ES 2.0 direct surface renderer
            val renderer = EglRenderer(
                encoderInputSurface,
                sourceInfo.displayWidth,
                sourceInfo.displayHeight,
                targetWidth,
                targetHeight
            )
            eglState = renderer

            val frameSyncLock = Object()
            var frameAvailable = false

            val st = SurfaceTexture(renderer.oesTextureId).apply {
                setOnFrameAvailableListener({
                    synchronized(frameSyncLock) {
                        frameAvailable = true
                        frameSyncLock.notifyAll()
                    }
                }, Handler(surfaceThread.looper))
            }
            surfaceTexture = st
            val decSurface = Surface(st)
            decoderSurface = decSurface

            // Configure Hardware Decoder with Snapdragon HDR10+/HLG -> BT.709 SDR tone-mapping
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                inputVideoFormat.setInteger(
                    MediaFormat.KEY_COLOR_TRANSFER_REQUEST,
                    MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                )
            }
            decoder = MediaCodec.createDecoderByType(inputMime)
            decoder.configure(inputVideoFormat, decSurface, null, 0)
            decoder.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val decoderBufferInfo = MediaCodec.BufferInfo()
            val encoderBufferInfo = MediaCodec.BufferInfo()

            // Audio pump state
            val audioBuffer = ByteBuffer.allocateDirect(512 * 1024)
            val audioBufferInfo = MediaCodec.BufferInfo()
            var audioPtsShiftUs = Long.MIN_VALUE
            var audioEos = inputAudioFormat == null
            var nextAudioPtsUs = 0L

            var muxerVideoTrack = -1
            var muxerAudioTrack = -1
            var muxerStarted = false

            var extractorDone = false
            var decoderDone = false
            var encoderDone = false

            // Nanosecond VFR -> CFR FramePacer state
            val intervalNs = 1_000_000_000L / targetFps
            val halfIntervalNs = intervalNs / 2L
            var firstVideoPtsUs = Long.MIN_VALUE
            var lastVideoPtsUs = 0L
            var outputFrameIndex = 0L
            var hasRenderedAtLeastOneFrame = false

            fun primeNextAudioSample() {
                val aExt = audioExtractor ?: return
                if (audioEos) return
                while (true) {
                    audioBuffer.clear()
                    val sampleSize = aExt.readSampleData(audioBuffer, 0)
                    if (sampleSize < 0) {
                        audioEos = true
                        return
                    }
                    val flags = aExt.sampleFlags
                    val rawPtsUs = aExt.sampleTime
                    if ((flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        aExt.advance()
                        continue
                    }
                    if (audioPtsShiftUs == Long.MIN_VALUE) {
                        audioPtsShiftUs = -rawPtsUs
                    }
                    nextAudioPtsUs = (rawPtsUs + audioPtsShiftUs).coerceAtLeast(0L)
                    audioBufferInfo.set(0, sampleSize, nextAudioPtsUs, flags)
                    return
                }
            }

            if (!audioEos) {
                primeNextAudioSample()
            }

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    encoder.signalEndOfInputStream()
                }
                while (true) {
                    val outIdx = encoder.dequeueOutputBuffer(encoderBufferInfo, TIMEOUT_US)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!endOfStream) break
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (muxerStarted) {
                            throw IllegalStateException("Encoder output format changed twice")
                        }
                        muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                        if (inputAudioFormat != null) {
                            muxerAudioTrack = muxer.addTrack(inputAudioFormat)
                        }
                        muxer.start()
                        muxerStarted = true
                    } else if (outIdx >= 0) {
                        val encodedData = encoder.getOutputBuffer(outIdx)
                            ?: throw IllegalStateException("Encoder output buffer was null")

                        if ((encoderBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            encoderBufferInfo.size = 0
                        }

                        if (encoderBufferInfo.size > 0 && muxerStarted) {
                            val videoPtsUs = encoderBufferInfo.presentationTimeUs
                            if (videoPtsUs > lastVideoPtsUs) {
                                lastVideoPtsUs = videoPtsUs
                            }

                            // Interleave audio packets strictly up to current video PTS
                            val aExt = audioExtractor
                            if (aExt != null && muxerAudioTrack >= 0) {
                                while (!audioEos && nextAudioPtsUs <= videoPtsUs) {
                                    audioBuffer.position(audioBufferInfo.offset)
                                    audioBuffer.limit(audioBufferInfo.offset + audioBufferInfo.size)
                                    muxer.writeSampleData(muxerAudioTrack, audioBuffer, audioBufferInfo)
                                    aExt.advance()
                                    primeNextAudioSample()
                                }
                            }

                            encodedData.position(encoderBufferInfo.offset)
                            encodedData.limit(encoderBufferInfo.offset + encoderBufferInfo.size)
                            muxer.writeSampleData(muxerVideoTrack, encodedData, encoderBufferInfo)
                        }

                        val isEos = (encoderBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        encoder.releaseOutputBuffer(outIdx, false)
                        if (isEos) {
                            encoderDone = true
                            break
                        }
                    }
                }
            }

            while (!encoderDone) {
                // 1. Feed compressed video packets into hardware decoder
                if (!extractorDone) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = videoExtractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(
                                inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            extractorDone = true
                        } else {
                            val ptsUs = videoExtractor.sampleTime
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                            videoExtractor.advance()
                        }
                    }
                }

                // 2. Receive decoded frames, pace onto strict CFR nanosecond grid, and render via OpenGL
                if (!decoderDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decoderBufferInfo, TIMEOUT_US)
                    if (outIdx >= 0) {
                        val isEos = (decoderBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val hasFrame = decoderBufferInfo.size > 0 && !isEos

                        if (hasFrame) {
                            val rawPtsUs = decoderBufferInfo.presentationTimeUs
                            if (firstVideoPtsUs == Long.MIN_VALUE) {
                                firstVideoPtsUs = rawPtsUs
                            }
                            val currPtsNs = (rawPtsUs - firstVideoPtsUs).coerceAtLeast(0L) * 1000L

                            synchronized(frameSyncLock) {
                                frameAvailable = false
                            }
                            decoder.releaseOutputBuffer(outIdx, true)

                            synchronized(frameSyncLock) {
                                val deadline = System.currentTimeMillis() + 500L
                                while (!frameAvailable && System.currentTimeMillis() < deadline) {
                                    frameSyncLock.wait(50L)
                                }
                            }

                            // Fill any VFR time gaps by duplicating the previous held texture before updating
                            if (hasRenderedAtLeastOneFrame) {
                                while (true) {
                                    val nextTargetNs = (outputFrameIndex * 1_000_000_000L) / targetFps
                                    if (nextTargetNs + halfIntervalNs < currPtsNs) {
                                        renderer.drawCurrentTexture(nextTargetNs)
                                        outputFrameIndex++
                                    } else {
                                        break
                                    }
                                }
                            }

                            // Latch newly decoded frame into SurfaceTexture
                            st.updateTexImage()

                            // Render onto CFR grid if within temporal window (drops excess 60/120fps frames cleanly)
                            var nextTargetNs = (outputFrameIndex * 1_000_000_000L) / targetFps
                            if (!hasRenderedAtLeastOneFrame || nextTargetNs < currPtsNs + halfIntervalNs) {
                                if (!hasRenderedAtLeastOneFrame) {
                                    nextTargetNs = 0L
                                }
                                renderer.drawCurrentTexture(nextTargetNs)
                                outputFrameIndex++
                                hasRenderedAtLeastOneFrame = true
                            }
                        } else {
                            decoder.releaseOutputBuffer(outIdx, false)
                        }

                        if (isEos) {
                            decoderDone = true
                            drainEncoder(endOfStream = true)
                        }
                    }
                }

                // 3. Drain encoded H.264 packets to MediaMuxer
                if (!encoderDone) {
                    drainEncoder(endOfStream = false)
                }
            }
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { videoExtractor.release() } catch (_: Exception) {}
            try { audioExtractor?.release() } catch (_: Exception) {}
            try { decoderSurface?.release() } catch (_: Exception) {}
            try { surfaceTexture?.release() } catch (_: Exception) {}
            try { eglState?.release() } catch (_: Exception) {}
            surfaceThread.quitSafely()
        }
    }

    private data class SourceVideoInfo(
        val displayWidth: Int,
        val displayHeight: Int,
        val targetWidth: Int,
        val targetHeight: Int
    )

    private fun inspectSourceVideo(sourceUri: Uri): SourceVideoInfo {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, sourceUri)
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: TARGET_SHORT_EDGE
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: TARGET_LONG_EDGE
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0

            val (dispW, dispH) = if (rotation == 90 || rotation == 270) {
                rawH to rawW
            } else {
                rawW to rawH
            }
            val isPortrait = dispH >= dispW
            val (targetW, targetH) = if (isPortrait) {
                TARGET_SHORT_EDGE to TARGET_LONG_EDGE
            } else {
                TARGET_LONG_EDGE to TARGET_SHORT_EDGE
            }
            SourceVideoInfo(dispW, dispH, targetW, targetH)
        } finally {
            retriever.release()
        }
    }

    private fun selectTrack(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) {
                return i
            }
        }
        return -1
    }

    private fun createAvcEncoderFormat(
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int
    ): MediaFormat {
        return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC)
            setInteger(
                MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            )
            setInteger(
                MediaFormat.KEY_LEVEL,
                MediaCodecInfo.CodecProfileLevel.AVCLevel42
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
    }

    private fun createHardwareAvcEncoder(width: Int, height: Int, fps: Int): MediaCodec {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val hwCodec = list.codecInfos.firstOrNull { info ->
            if (!info.isEncoder) return@firstOrNull false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (!info.isHardwareAccelerated || info.isAlias) return@firstOrNull false
            }
            val supportsAvc = info.supportedTypes.any {
                it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
            }
            if (!supportsAvc) return@firstOrNull false
            val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            caps.videoCapabilities.areSizeAndRateSupported(width, height, fps.toDouble())
        }
        return if (hwCodec != null) {
            MediaCodec.createByCodecName(hwCodec.name)
        } else {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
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

    /**
     * Offscreen EGL14 + OpenGL ES 2.0 renderer mapping decoded OES texture directly
     * onto the MediaCodec encoder input Surface with exact aspect-fit and nanosecond PTS.
     */
    private class EglRenderer(
        encoderSurface: Surface,
        srcDisplayWidth: Int,
        srcDisplayHeight: Int,
        private val targetWidth: Int,
        private val targetHeight: Int
    ) {
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var programId = 0
        val oesTextureId: Int

        private val mvpMatrix = FloatArray(16)
        private val texMatrix = FloatArray(16)

        private val vertexBuffer: FloatBuffer
        private val texCoordBuffer: FloatBuffer

        private val posHandle: Int
        private val texHandle: Int
        private val mvpHandle: Int
        private val texMatHandle: Int

        init {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                throw RuntimeException("Unable to get EGL14 display")
            }
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                throw RuntimeException("Unable to initialize EGL14")
            }

            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.size, numConfigs, 0)) {
                throw RuntimeException("Unable to find RGB888+recordable ES2 EGL config")
            }

            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
            )
            eglContext = EGL14.eglCreateContext(
                eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0
            )
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                throw RuntimeException("Failed to create EGL context")
            }

            val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, configs[0], encoderSurface, surfaceAttribs, 0
            )
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                throw RuntimeException("Failed to create EGL window surface")
            }

            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw RuntimeException("eglMakeCurrent failed")
            }

            val quadVertices = floatArrayOf(
                -1f, -1f,
                 1f, -1f,
                -1f,  1f,
                 1f,  1f
            )
            val quadTexCoords = floatArrayOf(
                0f, 0f,
                1f, 0f,
                0f, 1f,
                1f, 1f
            )
            vertexBuffer = ByteBuffer.allocateDirect(quadVertices.size * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                    put(quadVertices)
                    position(0)
                }
            texCoordBuffer = ByteBuffer.allocateDirect(quadTexCoords.size * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                    put(quadTexCoords)
                    position(0)
                }

            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            oesTextureId = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES20.glTexParameterf(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR.toFloat()
            )
            GLES20.glTexParameterf(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR.toFloat()
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE
            )

            programId = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            posHandle = GLES20.glGetAttribLocation(programId, "aPosition")
            texHandle = GLES20.glGetAttribLocation(programId, "aTexCoord")
            mvpHandle = GLES20.glGetUniformLocation(programId, "uMvpMatrix")
            texMatHandle = GLES20.glGetUniformLocation(programId, "uTexMatrix")

            // Compute clean aspect-fit scale (no stretching)
            val srcAspect = srcDisplayWidth.toFloat() / srcDisplayHeight.toFloat().coerceAtLeast(1f)
            val dstAspect = targetWidth.toFloat() / targetHeight.toFloat().coerceAtLeast(1f)
            val scaleX: Float
            val scaleY: Float
            if (abs(srcAspect - dstAspect) < 0.01f) {
                scaleX = 1f
                scaleY = 1f
            } else if (srcAspect > dstAspect) {
                scaleX = 1f
                scaleY = dstAspect / srcAspect
            } else {
                scaleX = srcAspect / dstAspect
                scaleY = 1f
            }
            Matrix.setIdentityM(mvpMatrix, 0)
            Matrix.scaleM(mvpMatrix, 0, scaleX, scaleY, 1f)
            Matrix.setIdentityM(texMatrix, 0)
        }

        fun drawCurrentTexture(presentationTimeNs: Long) {
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
            GLES20.glViewport(0, 0, targetWidth, targetHeight)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(programId)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

            GLES20.glEnableVertexAttribArray(posHandle)
            GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

            GLES20.glEnableVertexAttribArray(texHandle)
            GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

            GLES20.glUniformMatrix4fv(mvpHandle, 1, false, mvpMatrix, 0)
            GLES20.glUniformMatrix4fv(texMatHandle, 1, false, texMatrix, 0)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(posHandle)
            GLES20.glDisableVertexAttribArray(texHandle)

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }

        fun release() {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                if (programId != 0) GLES20.glDeleteProgram(programId)
                if (oesTextureId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
        }

        private fun createProgram(vertexSource: String, fragmentSource: String): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            return prog
        }

        private fun compileShader(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            return shader
        }

        companion object {
            private const val VERTEX_SHADER = """
                attribute vec4 aPosition;
                attribute vec4 aTexCoord;
                uniform mat4 uMvpMatrix;
                uniform mat4 uTexMatrix;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = uMvpMatrix * aPosition;
                    vTexCoord = (uTexMatrix * aTexCoord).xy;
                }
            """

            private const val FRAGMENT_SHADER = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES uTexture;
                varying vec2 vTexCoord;
                void main() {
                    gl_FragColor = texture2D(uTexture, vTexCoord);
                }
            """
        }
    }
}
