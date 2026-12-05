// app/src/main/java/com/example/snaphq/video/VideoOptimizer.kt
package com.example.snaphq.video

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.floor

enum class ColorPreset(val glMode: Int) {
    NATURAL(0),
    SNAPHD_SMART(1),
    CINEMA_WARM(2),
    LOG_REC709(3)
}

data class OptimizeOptions(
    val targetFps: Int = 30,
    val colorPreset: ColorPreset = ColorPreset.SNAPHD_SMART,
    val enableMotionBlur: Boolean = true
)

class VideoOptimizer(context: Context) {

    interface Callback {
        fun onProgress(percent: Int) {}
        fun onSuccess(savedUri: Uri)
        fun onError(exception: Exception)
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SnapHD-Optimizer")
    }

    fun optimize(sourceUri: Uri, callback: Callback) {
        optimize(sourceUri, OptimizeOptions(), callback)
    }

    fun optimize(sourceUri: Uri, options: OptimizeOptions, callback: Callback) {
        executor.execute {
            try {
                val session = TranscodeSession(appContext, sourceUri, options) { percent ->
                    mainHandler.post { callback.onProgress(percent) }
                }
                val savedUri = session.execute()
                mainHandler.post { callback.onSuccess(savedUri) }
            } catch (t: Throwable) {
                val error: Exception = if (t is Exception) t else RuntimeException(t)
                mainHandler.post { callback.onError(error) }
            }
        }
    }

    fun optimizeAndShareToSnapchat(
        sourceUri: Uri,
        options: OptimizeOptions = OptimizeOptions(),
        onProgress: (Int) -> Unit = {},
        onError: (Exception) -> Unit = {},
        onSuccess: (Uri) -> Unit = {}
    ) {
        optimize(sourceUri, options, object : Callback {
            override fun onProgress(percent: Int) {
                onProgress.invoke(percent)
            }

            override fun onSuccess(savedUri: Uri) {
                onSuccess.invoke(savedUri)
                try {
                    shareToSnapchat(savedUri)
                } catch (e: Exception) {
                    onError.invoke(e)
                }
            }

            override fun onError(exception: Exception) {
                onError.invoke(exception)
            }
        })
    }

    fun shareToSnapchat(videoUri: Uri) {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, videoUri)
            clipData = ClipData.newRawUri("SnapHD", videoUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage(SNAPCHAT_PACKAGE)
        }
        try {
            appContext.startActivity(sendIntent)
        } catch (e: ActivityNotFoundException) {
            val generic = Intent(sendIntent).apply { setPackage(null) }
            val chooser = Intent.createChooser(generic, "SnapHD").apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(chooser)
        }
    }

    private companion object {
        const val SNAPCHAT_PACKAGE = "com.snapchat.android"
    }
}

private val COLOR_VERTEX_SHADER = """
uniform mat4 uMvpMatrix;
uniform mat4 uTexMatrix;
attribute vec4 aPosition;
attribute vec4 aTextureCoord;
varying vec2 vTextureCoord;
void main() {
    gl_Position = uMvpMatrix * aPosition;
    vTextureCoord = (uTexMatrix * aTextureCoord).xy;
}
""".trimIndent()

// الشيدر الاحترافي من GPT لمعالجة HDR والألوان
private val COLOR_FRAGMENT_SHADER = """
#extension GL_OES_EGL_image_external : require
precision highp float;

varying vec2 vTextureCoord;
uniform samplerExternalOES sTexture;
uniform int uColorMode;
uniform mat4 uTexMatrix;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);
const vec3 AMBER = vec3(1.0, 0.965, 0.91);

const mat3 BT2020_TO_BT709 = mat3(
    1.660491, -0.124550, -0.018151,
   -0.587641,  1.132900, -0.100579,
   -0.072850, -0.008349,  1.118730
);

float lumaOf(vec3 c) { return dot(c, LUMA709); }

float skinMask(vec3 c) {
    float y = lumaOf(c);
    float cb = (c.b - y) / 1.8556;
    float cr = (c.r - y) / 1.5748;
    float mCb = smoothstep(-0.22, -0.14, cb) * (1.0 - smoothstep(-0.02, 0.03, cb));
    float mCr = smoothstep(0.02, 0.06, cr) * (1.0 - smoothstep(0.16, 0.22, cr));
    float mY = smoothstep(0.10, 0.25, y) * (1.0 - smoothstep(0.90, 1.0, y));
    return mCb * mCr * mY;
}

vec3 smartVibrance(vec3 c, float amount) {
    float y = lumaOf(c);
    float mx = max(c.r, max(c.g, c.b));
    float mn = min(c.r, min(c.g, c.b));
    float sat = (mx - mn) / max(mx, 0.0001);
    float muted = 1.0 - sat;
    float protectSkin = 1.0 - 0.85 * skinMask(c);
    float gain = 1.0 + amount * muted * protectSkin;
    return clamp(vec3(y) + (c - vec3(y)) * gain, 0.0, 1.0);
}

float pqEotf(float v) {
    const float m1 = 0.1593017578125; const float m2 = 78.84375;
    const float c1 = 0.8359375; const float c2 = 18.8515625; const float c3 = 18.6875;
    float p = pow(max(v, 0.0), 1.0 / m2);
    float n = max(p - c1, 0.0);
    float d = max(c2 - c3 * p, 0.000001);
    return 10000.0 * pow(n / d, 1.0 / m1);
}

float hlgEotf(float v) {
    const float a = 0.17883277; const float b = 0.28466892; const float c = 0.55991073;
    return v <= 0.5 ? (v * v) / 3.0 : (exp((v - c) / a) + b) / 12.0;
}

vec3 rec709Oetf(vec3 x) {
    x = max(x, vec3(0.0));
    vec3 low = 4.5 * x;
    vec3 high = 1.099 * pow(x, vec3(0.45)) - 0.099;
    return mix(low, high, step(vec3(0.018), x));
}

vec3 toneMap(vec3 linearNits) {
    vec3 x = max(linearNits, vec3(0.0)) / 100.0;
    float Y = dot(x, vec3(0.2627, 0.6780, 0.0593));
    float mappedY = Y * (1.0 + Y / 16.0) / (1.0 + Y);
    float scale = mappedY / max(Y, 0.00001);
    return x * scale;
}

vec3 presetSnapHDSmart(vec3 c) {
    c = c * 1.05 - 0.02;
    float y = lumaOf(c);
    float maxC = max(c.r, max(c.g, c.b));
    float minC = min(c.r, min(c.g, c.b));
    float sat = (maxC - minC) / max(maxC, 0.001);
    float skin = skinMask(c);
    float boost = 1.0 + 0.35 * (1.0 - smoothstep(0.2, 0.8, sat)) * (1.0 - skin);
    c = mix(vec3(y), c, boost);
    vec3 s = c * c * (3.0 - 2.0 * c);
    c = mix(c, s, 0.20);
    return clamp(c, 0.0, 1.0);
}

vec3 presetCinemaWarm(vec3 c) {
    float y = lumaOf(c);
    float shadowW = 1.0 - smoothstep(0.0, 0.30, y);
    c *= 1.0 - 0.04 * shadowW;
    float highlightW = smoothstep(0.40, 1.0, lumaOf(c));
    c = mix(c, c * AMBER, 0.12 * highlightW);
    return clamp(c, 0.0, 1.0);
}

vec3 presetLogRec709(vec3 c) {
    vec3 x = clamp(c, 0.0, 1.0);
    x = (x - 0.1) / 0.8;
    x = pow(max(x, 0.0), vec3(1.3));
    float luma = lumaOf(x);
    x = mix(vec3(luma), x, 1.30);
    return smartVibrance(clamp(x, 0.0, 1.0), 0.20);
}

void main() {
    vec2 uv = (uTexMatrix * vec4(vTextureCoord, 0.0, 1.0)).xy;
    vec3 encoded = texture2D(sTexture, uv).rgb;
    vec3 c;

    if (uColorMode == 3) {
         c = presetLogRec709(encoded);
    } else {
        vec3 linear2020 = vec3(pqEotf(encoded.r), pqEotf(encoded.g), pqEotf(encoded.b));
        linear2020 *= 1.0;
        vec3 linear709 = BT2020_TO_BT709 * linear2020;
        linear709 = max(linear709, vec3(0.0));
        vec3 mapped = toneMap(linear709);
        vec3 output709 = rec709Oetf(mapped);
        c = clamp(output709, 0.0, 1.0);

        if (uColorMode == 1) c = presetSnapHDSmart(c);
        else if (uColorMode == 2) c = presetCinemaWarm(c);
    }
    
    gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
""".trimIndent()

private val BLEND_VERTEX_SHADER = """
attribute vec4 aPosition;
attribute vec4 aTextureCoord;
varying vec2 vTextureCoord;
void main() {
    gl_Position = aPosition;
    vTextureCoord = aTextureCoord.xy;
}
""".trimIndent()

private val BLEND_FRAGMENT_SHADER = """
precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D uPrev;
uniform sampler2D uCurr;
uniform float uMix;
void main() {
    vec3 a = texture2D(uPrev, vTextureCoord).rgb;
    vec3 b = texture2D(uCurr, vTextureCoord).rgb;
    gl_FragColor = vec4(mix(a, b, uMix), 1.0);
}
""".trimIndent()

private object GlUtil {
    fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES20.glCreateProgram()
        if (program == 0) throw RuntimeException("glCreateProgram failed")
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw RuntimeException("Program link failed: $log")
        }
        return program
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) throw RuntimeException("glCreateShader failed")
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw RuntimeException("Shader compile failed: $log")
        }
        return shader
    }

    fun createFloatBuffer(values: FloatArray): FloatBuffer {
        val buffer = ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buffer.put(values)
        buffer.position(0)
        return buffer
    }
}

private class MotionBlendFbo(private val width: Int, private val height: Int) {
    private val textures = IntArray(2)
    private val framebuffers = IntArray(2)
    private var program = 0
    private var aPositionLoc = 0
    private var aTexCoordLoc = 0
    private var uPrevLoc = 0
    private var uCurrLoc = 0
    private var uMixLoc = 0
    private var writeIndex = 0
    private var currentIndex = -1
    private var previousIndex = -1

    fun init() {
        GLES20.glGenTextures(2, textures, 0)
        GLES20.glGenFramebuffers(2, framebuffers, 0)
        for (i in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[i])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffers[i])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, textures[i], 0)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        program = GlUtil.createProgram(BLEND_VERTEX_SHADER, BLEND_FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTextureCoord")
        uPrevLoc = GLES20.glGetUniformLocation(program, "uPrev")
        uCurrLoc = GLES20.glGetUniformLocation(program, "uCurr")
        uMixLoc = GLES20.glGetUniformLocation(program, "uMix")
    }
    fun beginFrame() { writeIndex = if (currentIndex < 0) 0 else 1 - currentIndex; GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffers[writeIndex]) }
    fun endFrame() { previousIndex = if (currentIndex < 0) writeIndex else currentIndex; currentIndex = writeIndex; GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0) }
    fun drawBlend(vertices: FloatBuffer, texCoords: FloatBuffer, mix: Float) {
        if (currentIndex < 0 || previousIndex < 0) return
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[previousIndex])
        GLES20.glUniform1i(uPrevLoc, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[currentIndex])
        GLES20.glUniform1i(uCurrLoc, 1)
        GLES20.glUniform1f(uMixLoc, mix)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 8, vertices)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 8, texCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }
    fun release() { GLES20.glDeleteFramebuffers(2, framebuffers, 0); GLES20.glDeleteTextures(2, textures, 0); if (program != 0) GLES20.glDeleteProgram(program) }
}

private interface AudioSource {
    val format: MediaFormat
    val startUs: Long
    fun peekPtsUs(): Long
    fun writeNext(muxer: MediaMuxer, trackIndex: Int, timeBaseUs: Long): Boolean
    fun release()
}

private class EncodedSample(val data: ByteArray, val ptsUs: Long, val flags: Int)

private class PassthroughAudioSource(context: Context, uri: Uri, trackIndex: Int) : AudioSource {
    private val extractor = MediaExtractor()
    private val buffer: ByteBuffer
    private val bufferInfo = MediaCodec.BufferInfo()
    override val format: MediaFormat
    override val startUs: Long

    init {
        extractor.setDataSource(context, uri, null)
        format = extractor.getTrackFormat(trackIndex)
        extractor.selectTrack(trackIndex)
        startUs = extractor.sampleTime.coerceAtLeast(0L)
        buffer = ByteBuffer.allocate(512 * 1024)
    }
    override fun peekPtsUs(): Long = extractor.sampleTime
    override fun writeNext(muxer: MediaMuxer, trackIndex: Int, timeBaseUs: Long): Boolean {
        buffer.clear()
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) return false
        val ptsUs = (extractor.sampleTime - timeBaseUs).coerceAtLeast(0L)
        val flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        bufferInfo.set(0, size, ptsUs, flags)
        muxer.writeSampleData(trackIndex, buffer, bufferInfo)
        extractor.advance()
        return true
    }
    override fun release() { extractor.release() }
}

private class BufferedAudioSource(override val format: MediaFormat, override val startUs: Long, private val samples: List<EncodedSample>) : AudioSource {
    private var index = 0
    private val bufferInfo = MediaCodec.BufferInfo()
    override fun peekPtsUs(): Long = if (index < samples.size) samples[index].ptsUs else -1L
    override fun writeNext(muxer: MediaMuxer, trackIndex: Int, timeBaseUs: Long): Boolean {
        if (index >= samples.size) return false
        val sample = samples[index]; index++
        bufferInfo.set(0, sample.data.size, (sample.ptsUs - timeBaseUs).coerceAtLeast(0L), sample.flags)
        muxer.writeSampleData(trackIndex, ByteBuffer.wrap(sample.data), bufferInfo)
        return true
    }
    override fun release() {}
}

private class LinearResampler(inRate: Int, outRate: Int) {
    private val step = inRate.toDouble() / outRate.toDouble()
    private var nextPos = 0.0; private var base = 0L
    private var prevL = 0f; private var prevR = 0f
    fun process(input: ShortArray, frames: Int): ShortArray {
        if (frames <= 0) return ShortArray(0)
        val out = ShortArray(((frames / step).toInt() + 4) * 2); var n = 0
        while (true) {
            val i0 = floor(nextPos).toLong()
            if (i0 + 1 > base + frames - 1 || n + 2 > out.size) break
            val frac = (nextPos - i0).toFloat()
            val aL = if (i0 < base) prevL else input[(i0 - base).toInt() * 2].toFloat()
            val aR = if (i0 < base) prevR else input[(i0 - base).toInt() * 2 + 1].toFloat()
            val bIdx = (i0 + 1 - base).toInt() * 2
            out[n++] = (aL + (input[bIdx].toFloat() - aL) * frac).toInt().toShort()
            out[n++] = (aR + (input[bIdx + 1].toFloat() - aR) * frac).toInt().toShort()
            nextPos += step
        }
        prevL = input[(frames - 1) * 2].toFloat(); prevR = input[(frames - 1) * 2 + 1].toFloat()
        base += frames
        return out.copyOf(n)
    }
}

private class StereoAacTranscoder(private val context: Context, private val uri: Uri, private val trackIndex: Int) {
    private val samples = ArrayList<EncodedSample>()
    private val encoderInfo = MediaCodec.BufferInfo()
    private var encoder: MediaCodec? = null
    private var encoderOutputFormat: MediaFormat? = null
    private var basePtsUs = -1L; private var framesFed = 0L

    fun transcode(): BufferedAudioSource? {
        val extractor = MediaExtractor(); var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null); extractor.selectTrack(trackIndex)
            val inFormat = extractor.getTrackFormat(trackIndex)
            val mime = inFormat.getString(MediaFormat.KEY_MIME) ?: return null
            var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var sampleRate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var resampler: LinearResampler? = if (sampleRate != 48000) LinearResampler(sampleRate, 48000) else null

            val dec = MediaCodec.createDecoderByType(mime); decoder = dec
            dec.configure(inFormat, null, null, 0); dec.start()

            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC); encoder = enc
            enc.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); enc.start()

            val info = MediaCodec.BufferInfo(); var inputDone = false; var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(10000)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(inBuf, 0)
                        if (size < 0) { dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { dec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0); extractor.advance() }
                    }
                }
                val outIdx = dec.dequeueOutputBuffer(info, 10000)
                if (outIdx >= 0) {
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val outBuf = dec.getOutputBuffer(outIdx)
                        if (outBuf != null) {
                            outBuf.position(info.offset); outBuf.limit(info.offset + info.size)
                            val shorts = ShortArray(info.size / 2); outBuf.asShortBuffer().get(shorts)
                            val frames = shorts.size / channels; val stereo = ShortArray(frames * 2)
                            for (f in 0 until frames) {
                                stereo[f*2] = shorts[f*channels]; stereo[f*2+1] = if(channels>1) shorts[f*channels+1] else shorts[f*channels]
                            }
                            val finalSamples = resampler?.process(stereo, frames) ?: stereo
                            val bytes = ByteBuffer.allocate(finalSamples.size * 2).putShortArray(finalSamples).array()
                            
                            var offset = 0
                            while (offset < bytes.size) {
                                val idx = enc.dequeueInputBuffer(10000)
                                if (idx >= 0) {
                                    val buf = enc.getInputBuffer(idx)!!; buf.clear()
                                    val chunk = minOf(buf.remaining(), bytes.size - offset); buf.put(bytes, offset, chunk)
                                    enc.queueInputBuffer(idx, 0, chunk, basePtsUs + framesFed * 1_000_000L / 48000, 0)
                                    framesFed += chunk / 4; offset += chunk
                                }
                            }
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                }
                while (true) {
                    val encIdx = enc.dequeueOutputBuffer(encoderInfo, 0)
                    if (encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) encoderOutputFormat = enc.outputFormat
                    else if (encIdx >= 0) {
                        val data = enc.getOutputBuffer(encIdx)
                        if (data != null && encoderInfo.size > 0 && (encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val b = ByteArray(encoderInfo.size); data.get(b)
                            samples.add(EncodedSample(b, encoderInfo.presentationTimeUs, encoderInfo.flags))
                        }
                        enc.releaseOutputBuffer(encIdx, false)
                        if ((encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    } else break
                }
            }
            return BufferedAudioSource(encoderOutputFormat ?: return null, basePtsUs, samples)
        } finally { decoder?.release(); encoder?.release(); extractor.release() }
    }
}

private class TranscodeSession(private val context: Context, private val sourceUri: Uri, private val options: OptimizeOptions, private val onProgress: (Int) -> Unit) {
    private companion object {
        const val TIMEOUT_US = 10_000L; const val MAX_IDLE_LOOPS = 1_000
        const val FRAME_WAIT_SECONDS = 4L; const val EGL_RECORDABLE_ANDROID = 0x3142
    }

    private var videoExtractor: MediaExtractor? = null
    private var audioTrackInSource = -1; private lateinit var inputVideoFormat: MediaFormat
    private var audioSource: AudioSource? = null; private var videoStartUs = 0L
    private var durationUs = 0L; private var sourceFps = 0f; private var lastReportedPercent = -2

    private var outWidth = 1080; private var outHeight = 1920; private var outFps = 30; private var bitRate = 10_000_000
    private var useMotionBlend = false; private var toleranceNs = 0L; private var timeBaseUs = 0L
    private var emittedFrames = 0L; private val mvpMatrix = FloatArray(16); private val texMatrix = FloatArray(16)

    private var outputUri: Uri? = null; private var outputPfd: ParcelFileDescriptor? = null
    private var muxer: MediaMuxer? = null; private var muxerStarted = false
    private var videoTrackIndex = -1; private var audioTrackIndex = -1

    private var decoder: MediaCodec? = null; private var encoder: MediaCodec? = null
    private val encoderInfo = MediaCodec.BufferInfo()
    private var encoderInputSurface: Surface? = null; private var decoderSurface: Surface? = null
    private var surfaceTexture: SurfaceTexture? = null; private var frameThread: HandlerThread? = null
    private val frameSignal = Semaphore(0)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY; private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE; private var colorProgram = 0
    private var oesTextureId = 0; private var aPositionLoc = 0; private var aTexCoordLoc = 0
    private var uMvpLoc = 0; private var uTexLoc = 0; private var uSamplerLoc = 0; private var uColorModeLoc = 0
    private var blendFbo: MotionBlendFbo? = null
    private val quadVertices = GlUtil.createFloatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val quadTexCoords = GlUtil.createFloatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

    fun execute(): Uri {
        var succeeded = false
        try {
            openSource(); prepareAudio()
            timeBaseUs = minOf(videoStartUs, audioSource?.startUs ?: videoStartUs)
            createOutput(); createEncoder(); setupEgl(); setupGl(); createDecoder()
            runDecodeLoop(); val savedUri = finishOutput()
            succeeded = true; onProgress(100); return savedUri
        } finally { releaseAll(); if (!succeeded) discardOutput() }
    }

    private fun openSource() {
        val extractor = MediaExtractor(); videoExtractor = extractor
        extractor.setDataSource(context, sourceUri, null)
        var videoTrack = -1; var audioTrack = -1
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (videoTrack < 0 && mime.startsWith("video/")) videoTrack = i
            else if (audioTrack < 0 && mime.startsWith("audio/")) audioTrack = i
        }
        audioTrackInSource = audioTrack; extractor.selectTrack(videoTrack)
        val format = extractor.getTrackFormat(videoTrack); inputVideoFormat = format

        val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) ((format.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360 else 0
        val swap = rotation == 90 || rotation == 270
        val displayWidth = if (swap) format.getInteger(MediaFormat.KEY_HEIGHT) else format.getInteger(MediaFormat.KEY_WIDTH)
        val displayHeight = if (swap) format.getInteger(MediaFormat.KEY_WIDTH) else format.getInteger(MediaFormat.KEY_HEIGHT)

        if (displayWidth > displayHeight) { outWidth = 1920; outHeight = 1080 } else { outWidth = 1080; outHeight = 1920 }
        
        val srcAspect = displayWidth.toFloat() / displayHeight.toFloat()
        val dstAspect = outWidth.toFloat() / outHeight.toFloat()
        val scaleX = if (srcAspect > dstAspect) 1f else srcAspect / dstAspect
        val scaleY = if (srcAspect > dstAspect) dstAspect / srcAspect else 1f
        Matrix.setIdentityM(mvpMatrix, 0); Matrix.scaleM(mvpMatrix, 0, scaleX, scaleY, 1f); Matrix.setIdentityM(texMatrix, 0)

        videoStartUs = extractor.sampleTime.coerceAtLeast(0L)
        durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        val formatFps = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() else 30f
        sourceFps = if (formatFps > 0f) formatFps else 30f

        outFps = if (options.targetFps >= 60) 60 else 30
        bitRate = if (outFps == 60) 15_000_000 else 10_000_000
        useMotionBlend = options.enableMotionBlur && sourceFps >= 45f && outFps == 30
        toleranceNs = (1_000_000_000.0 / sourceFps / 2.0).toLong()
    }

    private fun prepareAudio() {
        val track = audioTrackInSource; if (track < 0) return
        val format = videoExtractor!!.getTrackFormat(track)
        val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
        audioSource = if (channels > 2) StereoAacTranscoder(context, sourceUri, track).transcode() else PassthroughAudioSource(context, sourceUri, track)
    }

    private fun createOutput() {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "SnapHD_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SnapHD")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val uri = resolver.insert(collection, values) ?: throw IllegalStateException("MediaStore insert failed")
        outputUri = uri
        val pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IllegalStateException("Cannot open the output file")
        outputPfd = pfd
        muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    private fun startMuxer(videoOutputFormat: MediaFormat) {
        if (muxerStarted) throw IllegalStateException("Encoder output format changed twice")
        videoTrackIndex = muxer!!.addTrack(videoOutputFormat)
        audioSource?.let { audioTrackIndex = muxer!!.addTrack(it.format) }
        muxer!!.start(); muxerStarted = true
    }

    private fun writeAudioUpTo(limitUs: Long) {
        val audio = audioSource ?: return; val mux = muxer ?: return
        if (!muxerStarted || audioTrackIndex < 0) return
        while (true) {
            val pts = audio.peekPtsUs(); if (pts < 0L) return
            if (pts - timeBaseUs > limitUs) return
            if (!audio.writeNext(mux, audioTrackIndex, timeBaseUs)) return
        }
    }

    private fun finishOutput(): Uri {
        encoder!!.signalEndOfInputStream(); drainVideoEncoder(true)
        if (!muxerStarted) throw IllegalStateException("No video frames were encoded")
        writeAudioUpTo(Long.MAX_VALUE)
        muxer!!.stop(); muxerStarted = false; muxer!!.release(); muxer = null
        outputPfd?.close(); outputPfd = null
        val uri = outputUri!!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        }
        return uri
    }

    private fun discardOutput() { outputUri?.let { try { context.contentResolver.delete(it, null, null) } catch (ignored: Exception) {} }; outputUri = null }

    private fun createEncoder() {
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outWidth, outHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate); setInteger(MediaFormat.KEY_FRAME_RATE, outFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder!!.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoderInputSurface = encoder!!.createInputSurface()
        encoder!!.start()
        
        // [DeepSeek NDK] تهيئة النافذة الأصلية لمنع سقوط الإطارات
        NativeBridge.initNativeWindow(encoderInputSurface!!, outWidth, outHeight, outFps)
    }

    private fun drainVideoEncoder(endOfStream: Boolean) {
        val enc = encoder ?: return; var idleCount = 0
        while (true) {
            val idx = enc.dequeueOutputBuffer(encoderInfo, if (endOfStream) TIMEOUT_US else 0L)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return
                idleCount++; if (idleCount > MAX_IDLE_LOOPS) throw IllegalStateException("Video encoder did not finish")
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                startMuxer(enc.outputFormat)
            } else if (idx >= 0) {
                idleCount = 0; val data = enc.getOutputBuffer(idx)
                if ((encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) encoderInfo.size = 0
                if (data != null && encoderInfo.size > 0 && muxerStarted) {
                    data.position(encoderInfo.offset); data.limit(encoderInfo.offset + encoderInfo.size)
                    muxer!!.writeSampleData(videoTrackIndex, data, encoderInfo)
                    writeAudioUpTo(encoderInfo.presentationTimeUs)
                }
                val eos = (encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                enc.releaseOutputBuffer(idx, false); if (eos) return
            }
        }
    }

    private fun setupEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        EGL14.eglInitialize(eglDisplay, IntArray(2), 0, IntArray(2), 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1); val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, numConfigs, 0)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderInputSurface, intArrayOf(EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    private fun setupGl() {
        colorProgram = GlUtil.createProgram(COLOR_VERTEX_SHADER, COLOR_FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(colorProgram, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(colorProgram, "aTextureCoord")
        uMvpLoc = GLES20.glGetUniformLocation(colorProgram, "uMvpMatrix")
        uTexLoc = GLES20.glGetUniformLocation(colorProgram, "uTexMatrix")
        uSamplerLoc = GLES20.glGetUniformLocation(colorProgram, "sTexture")
        uColorModeLoc = GLES20.glGetUniformLocation(colorProgram, "uColorMode")

        val tex = IntArray(1); GLES20.glGenTextures(1, tex, 0); oesTextureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        frameThread = HandlerThread("SnapHD-FrameListener").also { it.start() }
        val st = SurfaceTexture(oesTextureId)
        st.setOnFrameAvailableListener({ _ -> frameSignal.release() }, Handler(frameThread!!.looper))
        surfaceTexture = st; decoderSurface = Surface(st)

        if (useMotionBlend) { blendFbo = MotionBlendFbo(outWidth, outHeight).apply { init() } }
    }

    private fun drawColorPass() {
        GLES20.glViewport(0, 0, outWidth, outHeight); GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(colorProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(uSamplerLoc, 0); GLES20.glUniform1i(uColorModeLoc, options.colorPreset.glMode)
        GLES20.glUniformMatrix4fv(uMvpLoc, 1, false, mvpMatrix, 0); GLES20.glUniformMatrix4fv(uTexLoc, 1, false, texMatrix, 0)
        GLES20.glEnableVertexAttribArray(aPositionLoc); GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 8, quadVertices)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc); GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 8, quadTexCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun createDecoder() {
        val format = inputVideoFormat
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
            val transfer = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
            if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) {
                format.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
        }
        
        var codec: MediaCodec? = null
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
        for (info in codecList.codecInfos) {
            if (!info.isEncoder && info.supportedTypes.any { it.equals(mime, true) } && info.isHardwareAccelerated) {
                codec = MediaCodec.createByCodecName(info.name); break
            }
        }
        if (codec == null) codec = MediaCodec.createDecoderByType(mime)
        
        decoder = codec
        codec.configure(format, decoderSurface, null, 0)
        codec.start()
    }

    private fun runDecodeLoop() {
        val dec = decoder!!; val extractor = videoExtractor!!; val info = MediaCodec.BufferInfo()
        var inputDone = false; var outputDone = false; var idleLoops = 0
        while (!outputDone) {
            if (!inputDone) {
                val inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                if (inIdx >= 0) {
                    val inBuf = dec.getInputBuffer(inIdx)!!
                    val size = extractor.readSampleData(inBuf, 0)
                    if (size < 0) { dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                    else { dec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0); extractor.advance() }
                }
            }
            val outIdx = dec.dequeueOutputBuffer(info, TIMEOUT_US)
            if (outIdx >= 0) {
                idleLoops = 0
                val render = info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                dec.releaseOutputBuffer(outIdx, render)
                if (render) handleDecodedFrame()
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
            } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (inputDone) { idleLoops++; if (idleLoops > MAX_IDLE_LOOPS) throw IllegalStateException("Video decoder stalled") }
            }
            drainVideoEncoder(false)
        }
    }

    private fun handleDecodedFrame() {
        if (!frameSignal.tryAcquire(FRAME_WAIT_SECONDS, TimeUnit.SECONDS)) throw IllegalStateException("Frame timeout")
        val st = surfaceTexture!!
        st.updateTexImage(); st.getTransformMatrix(texMatrix)
        if (blendFbo != null) { blendFbo!!.beginFrame(); drawColorPass(); blendFbo!!.endFrame() }
        
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0); GLES20.glViewport(0, 0, outWidth, outHeight)
        if (blendFbo != null) { GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT); blendFbo!!.drawBlend(quadVertices, quadTexCoords, 0.35f) }
        else { drawColorPass() }
        
        val cfrPtsNs = NativeBridge.getNextCfrPts()
        NativeBridge.swapBuffersWithPts(eglDisplay.nativeHandle, eglSurface.nativeHandle, cfrPtsNs)
        
        drainVideoEncoder(false)
        emittedFrames++
        reportProgress()
    }

    private fun reportProgress() {
        if (durationUs <= 0L) return
        val percent = (emittedFrames * 100L / (durationUs / 1_000_000L * outFps)).coerceIn(0L, 100L).toInt()
        if (percent >= lastReportedPercent + 2) { lastReportedPercent = percent; onProgress(percent) }
    }

    private fun releaseAll() {
        try { decoder?.stop(); decoder?.release() } catch (ignored: Exception) {}
        try { encoder?.stop(); encoder?.release() } catch (ignored: Exception) {}
        try { blendFbo?.release() } catch (ignored: Exception) {}
        try { if (colorProgram != 0) GLES20.glDeleteProgram(colorProgram); if (oesTextureId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0) } catch (ignored: Exception) {}
        try {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, eglSurface); EGL14.eglDestroyContext(eglDisplay, eglContext); EGL14.eglTerminate(eglDisplay)
        } catch (ignored: Exception) {}
        try { frameThread?.quitSafely() } catch (ignored: Exception) {}
        try { decoderSurface?.release(); surfaceTexture?.release(); encoderInputSurface?.release() } catch (ignored: Exception) {}
        try { if (muxerStarted) muxer?.stop(); muxer?.release() } catch (ignored: Exception) {}
        try { outputPfd?.close() } catch (ignored: Exception) {}
        try { videoExtractor?.release() } catch (ignored: Exception) {}
        audioSource?.release()
    }
}
