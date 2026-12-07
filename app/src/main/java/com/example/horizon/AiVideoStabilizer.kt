package com.example.horizon

import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.min

/**
 * Post-recording GPU + AI Optical Flow Video Stabilizer (Google Photos style):
 * Executed immediately when recording finishes on a background worker:
 *  - Pass 1: Hardware MediaCodec decode -> GPU downsampled Luma FBO -> IRLS M-Estimator optical flow
 *            fused with recorded 500Hz IMU speeds -> Non-Causal Zero-Phase Optimal Path Solver.
 *  - Pass 2: Hardware MediaCodec decode -> Per-pixel OpenGL ES 2.0 homography warp ->
 *            Hardware MediaCodec H.264 encode + passthrough AAC audio -> MediaStore MP4.
 */
class AiVideoStabilizer(private val context: Context) {

  companion object {
    private const val TAG = "AiVideoStabilizer"
    private const val EGL_RECORDABLE_ANDROID = 0x3142
    private const val TIMEOUT_US = 12_000L

    private const val VERTEX_SHADER =
      """
      attribute vec4 aPosition;
      attribute vec2 aTexCoord;
      varying vec2 vTexCoord;
      void main() {
        gl_Position = aPosition;
        vTexCoord = aTexCoord;
      }
      """

    private const val FRAGMENT_SHADER =
      """
      #extension GL_OES_EGL_image_external : require
      #ifdef GL_FRAGMENT_PRECISION_HIGH
      precision highp float;
      #else
      precision mediump float;
      #endif
      varying vec2 vTexCoord;
      uniform mat3 uHomography;
      uniform mat4 uSurfaceMatrix;
      uniform samplerExternalOES sTexture;
      void main() {
        vec3 projected = uHomography * vec3(vTexCoord, 1.0);
        vec2 normUv = projected.xy / max(projected.z, 0.0001);
        vec2 sensorUv = (uSurfaceMatrix * vec4(normUv, 0.0, 1.0)).xy;
        vec2 uv = clamp(sensorUv, vec2(0.001), vec2(0.999));
        gl_FragColor = texture2D(sTexture, uv);
      }
      """

    private val QUAD_VERTICES = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val QUAD_TEX = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    private val IDENTITY_3X3 = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
  }

  fun stabilizeClip(
    rawClip: RecordedClip,
    imuLog: List<RecordingImuSample>,
    cancelled: AtomicBoolean,
    onProgress: (AiStabilizePhase, Float) -> Unit,
  ): RecordedClip? {
    val tempOutFile = File(context.cacheDir, "ai_stab_${System.currentTimeMillis()}.mp4")
    val stThread = HandlerThread("AiStabilizerSurfaceThread").apply { start() }
    val stHandler = Handler(stThread.looper)

    var eglDisplay: EGLDisplay? = null
    var eglContext: EGLContext? = null
    var eglConfig: EGLConfig? = null

    try {
      // 1. Inspect source video track metadata
      val meta = inspectVideoFormat(rawClip.uri) ?: return null
      if (meta.durationUs < 300_000L || cancelled.get()) return null

      // Initialize EGL14 context cleanly on this worker thread
      val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
      if (display == null || display == EGL14.EGL_NO_DISPLAY) return null
      val vers = IntArray(2)
      if (!EGL14.eglInitialize(display, vers, 0, vers, 1)) return null
      eglDisplay = display

      val configAttribs =
        intArrayOf(
          EGL14.EGL_RED_SIZE, 8,
          EGL14.EGL_GREEN_SIZE, 8,
          EGL14.EGL_BLUE_SIZE, 8,
          EGL14.EGL_ALPHA_SIZE, 8,
          EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
          EGL_RECORDABLE_ANDROID, 1,
          EGL14.EGL_NONE,
        )
      val configs = arrayOfNulls<EGLConfig>(1)
      val numConfigs = IntArray(1)
      if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
        return null
      }
      val config = configs[0] ?: return null
      eglConfig = config

      val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
      val ctx = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
      if (ctx == null || ctx == EGL14.EGL_NO_CONTEXT) return null
      eglContext = ctx

      val pbuffer =
        EGL14.eglCreatePbufferSurface(
          display,
          config,
          intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
          0,
        )
      if (pbuffer == null || pbuffer == EGL14.EGL_NO_SURFACE) return null
      EGL14.eglMakeCurrent(display, pbuffer, pbuffer, ctx)

      val gl = buildGlProgram() ?: return null

      // PASS 1: Decode frames -> 96x160 GPU FBO -> IRLS Optical Flow
      onProgress(AiStabilizePhase.ANALYZING_MOTION, 0.02f)
      val observations =
        analyzeMotionPass(
          rawUri = rawClip.uri,
          meta = meta,
          imuLog = imuLog,
          gl = gl,
          stHandler = stHandler,
          cancelled = cancelled,
        ) { frac ->
          onProgress(AiStabilizePhase.ANALYZING_MOTION, 0.02f + frac * 0.40f)
        }

      EGL14.eglMakeCurrent(display, pbuffer, pbuffer, ctx)
      if (cancelled.get() || observations.size < 4) return null

      // PASS 1.5: Solve Zero-Phase Forward-Backward Optimal Cinema Path
      onProgress(AiStabilizePhase.SOLVING_PATH, 0.44f)
      val solvedPath =
        AiMotionPathSolver.solveOptimalTrajectory(
          observations = observations,
          outWidth = meta.evenWidth,
          outHeight = meta.evenHeight,
          maxShiftMarginUv = 0.062f,
        )

      if (cancelled.get()) return null

      // PASS 2: Render GPU Homography Warped Video + Passthrough Audio
      onProgress(AiStabilizePhase.RENDERING_VIDEO, 0.46f)
      val renderOk =
        renderStabilizedPass(
          rawUri = rawClip.uri,
          outFile = tempOutFile,
          meta = meta,
          solvedPath = solvedPath,
          display = display,
          config = config,
          contextGl = ctx,
          gl = gl,
          stHandler = stHandler,
          cancelled = cancelled,
        ) { frac ->
          onProgress(AiStabilizePhase.RENDERING_VIDEO, 0.46f + frac * 0.52f)
        }

      EGL14.eglMakeCurrent(display, pbuffer, pbuffer, ctx)
      cleanupGlProgram(gl)
      EGL14.eglDestroySurface(display, pbuffer)

      if (!renderOk || cancelled.get() || !tempOutFile.exists() || tempOutFile.length() < 4096L) {
        return null
      }

      // Publish HORIZON_AI_...mp4 to MediaStore and delete unpolished raw temp clip
      val published = publishStabilizedClipToMediaStore(tempOutFile, rawClip)
      if (published != null) {
        onProgress(AiStabilizePhase.RENDERING_VIDEO, 1.0f)
        runCatching { context.contentResolver.delete(rawClip.uri, null, null) }
      }
      return published
    } catch (t: Throwable) {
      Log.e(TAG, "Post-recording AI stabilization failed cleanly; preserving original clip", t)
      return null
    } finally {
      if (eglDisplay != null && eglDisplay != EGL14.EGL_NO_DISPLAY) {
        EGL14.eglMakeCurrent(
          eglDisplay,
          EGL14.EGL_NO_SURFACE,
          EGL14.EGL_NO_SURFACE,
          EGL14.EGL_NO_CONTEXT,
        )
        if (eglContext != null && eglContext != EGL14.EGL_NO_CONTEXT) {
          EGL14.eglDestroyContext(eglDisplay, eglContext)
        }
        EGL14.eglTerminate(eglDisplay)
      }
      stThread.quitSafely()
      tempOutFile.delete()
    }
  }

  private data class VideoMetadata(
    val codedWidth: Int,
    val codedHeight: Int,
    val evenWidth: Int,
    val evenHeight: Int,
    val rotationDeg: Int,
    val frameRate: Int,
    val bitRate: Int,
    val durationUs: Long,
    val videoTrackIndex: Int,
    val audioTrackIndex: Int,
    val videoFormat: MediaFormat,
    val audioFormat: MediaFormat?,
  )

  private fun inspectVideoFormat(uri: Uri): VideoMetadata? {
    val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
    val extractor = MediaExtractor()
    return pfd.use { fd ->
      extractor.setDataSource(fd.fileDescriptor)
      var videoIdx = -1
      var audioIdx = -1
      var vFormat: MediaFormat? = null
      var aFormat: MediaFormat? = null
      for (i in 0 until extractor.trackCount) {
        val fmt = extractor.getTrackFormat(i)
        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("video/") && videoIdx == -1) {
          videoIdx = i
          vFormat = fmt
        } else if (mime.startsWith("audio/") && audioIdx == -1) {
          audioIdx = i
          aFormat = fmt
        }
      }
      extractor.release()
      if (videoIdx == -1 || vFormat == null) return@use null

      val w = vFormat.getInteger(MediaFormat.KEY_WIDTH)
      val h = vFormat.getInteger(MediaFormat.KEY_HEIGHT)
      val evenW = (w and 1.inv()).coerceAtLeast(16)
      val evenH = (h and 1.inv()).coerceAtLeast(16)
      val rot =
        if (vFormat.containsKey(MediaFormat.KEY_ROTATION)) vFormat.getInteger(MediaFormat.KEY_ROTATION)
        else 0
      val fps =
        if (vFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) vFormat.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(24, 60)
        else 30
      val defaultBitrate = if (maxOf(evenW, evenH) >= 3000) 42_000_000 else 20_000_000
      val bitRate =
        if (vFormat.containsKey(MediaFormat.KEY_BIT_RATE)) vFormat.getInteger(MediaFormat.KEY_BIT_RATE).coerceAtLeast(12_000_000)
        else defaultBitrate
      val durUs =
        if (vFormat.containsKey(MediaFormat.KEY_DURATION)) vFormat.getLong(MediaFormat.KEY_DURATION)
        else 1_000_000L

      VideoMetadata(
        codedWidth = w,
        codedHeight = h,
        evenWidth = evenW,
        evenHeight = evenH,
        rotationDeg = rot,
        frameRate = fps,
        bitRate = bitRate,
        durationUs = durUs,
        videoTrackIndex = videoIdx,
        audioTrackIndex = audioIdx,
        videoFormat = vFormat,
        audioFormat = aFormat,
      )
    }
  }

  private fun analyzeMotionPass(
    rawUri: Uri,
    meta: VideoMetadata,
    imuLog: List<RecordingImuSample>,
    gl: GlProgramHolder,
    stHandler: Handler,
    cancelled: AtomicBoolean,
    onFraction: (Float) -> Unit,
  ): List<FrameMotionObservation> {
    val analysisW = if (meta.evenWidth >= meta.evenHeight) 160 else 96
    val analysisH = if (meta.evenWidth >= meta.evenHeight) 96 else 160

    val fboIds = IntArray(1)
    val texIds = IntArray(1)
    GLES20.glGenFramebuffers(1, fboIds, 0)
    GLES20.glGenTextures(1, texIds, 0)
    val fbo = fboIds[0]
    val fboTex = texIds[0]

    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
    GLES20.glTexImage2D(
      GLES20.GL_TEXTURE_2D,
      0,
      GLES20.GL_RGBA,
      analysisW,
      analysisH,
      0,
      GLES20.GL_RGBA,
      GLES20.GL_UNSIGNED_BYTE,
      null,
    )
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
    GLES20.glFramebufferTexture2D(
      GLES20.GL_FRAMEBUFFER,
      GLES20.GL_COLOR_ATTACHMENT0,
      GLES20.GL_TEXTURE_2D,
      fboTex,
      0,
    )

    val pfd = context.contentResolver.openFileDescriptor(rawUri, "r") ?: return emptyList()
    val extractor = MediaExtractor()
    var decoder: MediaCodec? = null
    var st: SurfaceTexture? = null
    var decodeSurface: Surface? = null

    val observations = mutableListOf<FrameMotionObservation>()
    val rgbaBuffer = ByteBuffer.allocateDirect(analysisW * analysisH * 4).order(ByteOrder.nativeOrder())
    var prevLuma: ByteArray? = null
    var firstFramePtsUs = -1L

    try {
      extractor.setDataSource(pfd.fileDescriptor)
      extractor.selectTrack(meta.videoTrackIndex)

      st = SurfaceTexture(gl.oesTexId)
      val frameWaiter = SurfaceFrameWaiter()
      st.setOnFrameAvailableListener({ frameWaiter.notifyFrameAvailable() }, stHandler)
      decodeSurface = Surface(st)

      val mime = meta.videoFormat.getString(MediaFormat.KEY_MIME) ?: "video/avc"
      decoder = MediaCodec.createDecoderByType(mime)
      decoder.configure(meta.videoFormat, decodeSurface, null, 0)
      decoder.start()

      val bufferInfo = MediaCodec.BufferInfo()
      val stMatrix = FloatArray(16)
      var inputDone = false
      var outputDone = false

      while (!outputDone && !cancelled.get()) {
        if (!inputDone) {
          val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
          if (inIdx >= 0) {
            val inBuf = decoder.getInputBuffer(inIdx)
            val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
            if (sampleSize < 0) {
              decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
              inputDone = true
            } else {
              decoder.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
              extractor.advance()
            }
          }
        }

        val outIdx = decoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
        if (outIdx >= 0) {
          val doRender = bufferInfo.size > 0
          val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
          decoder.releaseOutputBuffer(outIdx, doRender)

          if (doRender && frameWaiter.awaitNewFrame()) {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
            GLES20.glViewport(0, 0, analysisW, analysisH)
            drawQuad(gl, IDENTITY_3X3, stMatrix)
            rgbaBuffer.position(0)
            GLES20.glReadPixels(
              0,
              0,
              analysisW,
              analysisH,
              GLES20.GL_RGBA,
              GLES20.GL_UNSIGNED_BYTE,
              rgbaBuffer,
            )

            val currLuma = extractLumaFromRgba(rgbaBuffer, analysisW * analysisH)
            val ptsUs = bufferInfo.presentationTimeUs
            if (firstFramePtsUs < 0L) firstFramePtsUs = ptsUs
            val relNs = (ptsUs - firstFramePtsUs).coerceAtLeast(0L) * 1000L
            val imuSpeed = AiMotionPathSolver.lookupImuAngularSpeed(imuLog, relNs)

            val prev = prevLuma
            if (prev == null) {
              observations.add(FrameMotionObservation(ptsUs, 0f, 0f, 0f, 1.0f, imuSpeed))
            } else {
              observations.add(
                AiMotionPathSolver.estimateRobustOpticalMotion(
                  prevLuma = prev,
                  currLuma = currLuma,
                  width = analysisW,
                  height = analysisH,
                  ptsUs = ptsUs,
                  imuAngularSpeedRadPerSec = imuSpeed,
                )
              )
            }
            prevLuma = currLuma

            if (meta.durationUs > 0L) {
              onFraction(((ptsUs - firstFramePtsUs).toFloat() / meta.durationUs.toFloat()).coerceIn(0f, 1f))
            }
          }
          if (isEos) outputDone = true
        }
      }
    } finally {
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
      GLES20.glDeleteFramebuffers(1, fboIds, 0)
      GLES20.glDeleteTextures(1, texIds, 0)
      runCatching { decoder?.stop() }
      runCatching { decoder?.release() }
      runCatching { decodeSurface?.release() }
      runCatching { st?.release() }
      runCatching { extractor.release() }
      runCatching { pfd.close() }
    }
    return observations
  }

  private fun renderStabilizedPass(
    rawUri: Uri,
    outFile: File,
    meta: VideoMetadata,
    solvedPath: List<SolvedFrameTransform>,
    display: EGLDisplay,
    config: EGLConfig,
    contextGl: EGLContext,
    gl: GlProgramHolder,
    stHandler: Handler,
    cancelled: AtomicBoolean,
    onFraction: (Float) -> Unit,
  ): Boolean {
    val pfd = context.contentResolver.openFileDescriptor(rawUri, "r") ?: return false
    val videoExtractor = MediaExtractor()
    val audioExtractor = MediaExtractor()
    var audioPfd: android.os.ParcelFileDescriptor? = null

    var decoder: MediaCodec? = null
    var encoder: MediaCodec? = null
    var encoderSurface: Surface? = null
    var encoderEglSurface: EGLSurface? = null
    var muxer: MediaMuxer? = null
    var st: SurfaceTexture? = null
    var decodeSurface: Surface? = null

    try {
      videoExtractor.setDataSource(pfd.fileDescriptor)
      videoExtractor.selectTrack(meta.videoTrackIndex)

      val encFmt =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, meta.evenWidth, meta.evenHeight).apply {
          setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
          setInteger(MediaFormat.KEY_BIT_RATE, meta.bitRate)
          setInteger(MediaFormat.KEY_FRAME_RATE, meta.frameRate)
          setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
      encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
      encoder.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      encoderSurface = encoder.createInputSurface()
      encoder.start()

      encoderEglSurface =
        EGL14.eglCreateWindowSurface(display, config, encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
      if (encoderEglSurface == null || encoderEglSurface == EGL14.EGL_NO_SURFACE) return false

      st = SurfaceTexture(gl.oesTexId)
      val frameWaiter = SurfaceFrameWaiter()
      st.setOnFrameAvailableListener({ frameWaiter.notifyFrameAvailable() }, stHandler)
      decodeSurface = Surface(st)

      val mime = meta.videoFormat.getString(MediaFormat.KEY_MIME) ?: "video/avc"
      decoder = MediaCodec.createDecoderByType(mime)
      decoder.configure(meta.videoFormat, decodeSurface, null, 0)
      decoder.start()

      muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
      if (meta.rotationDeg != 0) {
        muxer.setOrientationHint(meta.rotationDeg)
      }

      var muxVideoTrack = -1
      var muxAudioTrack = -1
      var hasAudioStream = false
      var audioInputEos = false
      if (meta.audioTrackIndex >= 0 && meta.audioFormat != null) {
        audioPfd = context.contentResolver.openFileDescriptor(rawUri, "r")
        if (audioPfd != null) {
          audioExtractor.setDataSource(audioPfd.fileDescriptor)
          audioExtractor.selectTrack(meta.audioTrackIndex)
          muxAudioTrack = muxer.addTrack(meta.audioFormat)
          hasAudioStream = true
        }
      }

      var muxerStarted = false
      val decInfo = MediaCodec.BufferInfo()
      val encInfo = MediaCodec.BufferInfo()
      val audioBuf = ByteBuffer.allocateDirect(256 * 1024)
      val audioInfo = MediaCodec.BufferInfo()
      val stMatrix = FloatArray(16)

      var decInputDone = false
      var decOutputDone = false
      var encOutputDone = false
      var frameIndex = 0
      var lastVideoPtsUs = 0L

      while (!encOutputDone && !cancelled.get()) {
        // 1. Feed video decoder
        if (!decInputDone) {
          val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
          if (inIdx >= 0) {
            val buf = decoder.getInputBuffer(inIdx)
            val size = if (buf != null) videoExtractor.readSampleData(buf, 0) else -1
            if (size < 0) {
              decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
              decInputDone = true
            } else {
              decoder.queueInputBuffer(inIdx, 0, size, videoExtractor.sampleTime, 0)
              videoExtractor.advance()
            }
          }
        }

        // 2. Receive decoded frame -> render with AI Homography to encoder EGLSurface
        if (!decOutputDone) {
          val decIdx = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US)
          if (decIdx >= 0) {
            val doRender = decInfo.size > 0
            val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            decoder.releaseOutputBuffer(decIdx, doRender)

            if (doRender && frameWaiter.awaitNewFrame()) {
              EGL14.eglMakeCurrent(display, encoderEglSurface, encoderEglSurface, contextGl)
              st.updateTexImage()
              st.getTransformMatrix(stMatrix)

              val transform = solvedPath[min(frameIndex, solvedPath.lastIndex)]
              val homographyColMajor =
                AiMotionPathSolver.buildPostWarpHomographyColumnMajor(
                  outWidth = meta.evenWidth.toFloat(),
                  outHeight = meta.evenHeight.toFloat(),
                  transform = transform,
                )

              GLES20.glViewport(0, 0, meta.evenWidth, meta.evenHeight)
              GLES20.glClearColor(0f, 0f, 0f, 1f)
              GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
              drawQuad(gl, homographyColMajor, stMatrix)

              EGLExt.eglPresentationTimeANDROID(display, encoderEglSurface, decInfo.presentationTimeUs * 1000L)
              EGL14.eglSwapBuffers(display, encoderEglSurface)

              lastVideoPtsUs = decInfo.presentationTimeUs
              frameIndex++
              onFraction((frameIndex.toFloat() / solvedPath.size.coerceAtLeast(1)).coerceIn(0f, 1f))
            }

            if (isEos) {
              decOutputDone = true
              encoder.signalEndOfInputStream()
            }
          }
        }

        // 3. Drain encoder packets into MediaMuxer
        var drainMore = true
        while (drainMore && !cancelled.get()) {
          val encIdx = encoder.dequeueOutputBuffer(encInfo, if (decOutputDone) TIMEOUT_US else 0L)
          when {
            encIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> drainMore = false
            encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
              if (!muxerStarted) {
                muxVideoTrack = muxer.addTrack(encoder.outputFormat)
                muxer.start()
                muxerStarted = true
              }
            }
            encIdx >= 0 -> {
              val outBuf = encoder.getOutputBuffer(encIdx)
              if (outBuf != null && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encInfo.size > 0 && muxerStarted) {
                outBuf.position(encInfo.offset)
                outBuf.limit(encInfo.offset + encInfo.size)
                muxer.writeSampleData(muxVideoTrack, outBuf, encInfo)
              }
              val eos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
              encoder.releaseOutputBuffer(encIdx, false)
              if (eos) {
                encOutputDone = true
                drainMore = false
              }
            }
          }
        }

        // 4. Interleave AAC audio track cleanly up to current encoded video PTS (or flush at EOS)
        if (muxerStarted && hasAudioStream && !audioInputEos) {
          while (!audioInputEos) {
            val aPts = audioExtractor.sampleTime
            if (aPts < 0L) {
              audioInputEos = true
              break
            }
            if (!encOutputDone && aPts > lastVideoPtsUs + 50_000L) {
              break
            }
            val sampleSize = audioExtractor.readSampleData(audioBuf, 0)
            if (sampleSize < 0) {
              audioInputEos = true
              break
            }
            audioInfo.offset = 0
            audioInfo.size = sampleSize
            audioInfo.presentationTimeUs = aPts
            audioInfo.flags =
              if ((audioExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                MediaCodec.BUFFER_FLAG_KEY_FRAME
              } else {
                0
              }
            muxer.writeSampleData(muxAudioTrack, audioBuf, audioInfo)
            audioExtractor.advance()
          }
        }
      }

      if (muxerStarted && hasAudioStream && !audioInputEos && !cancelled.get()) {
        while (!audioInputEos) {
          val aPts = audioExtractor.sampleTime
          if (aPts < 0L) {
            audioInputEos = true
            break
          }
          val sampleSize = audioExtractor.readSampleData(audioBuf, 0)
          if (sampleSize < 0) {
            audioInputEos = true
            break
          }
          audioInfo.offset = 0
          audioInfo.size = sampleSize
          audioInfo.presentationTimeUs = aPts
          audioInfo.flags =
            if ((audioExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
              MediaCodec.BUFFER_FLAG_KEY_FRAME
            } else {
              0
            }
          muxer.writeSampleData(muxAudioTrack, audioBuf, audioInfo)
          audioExtractor.advance()
        }
      }

      if (muxerStarted) {
        muxer.stop()
      }
      return muxerStarted && frameIndex >= 4 && !cancelled.get()
    } finally {
      runCatching { decoder?.stop() }
      runCatching { decoder?.release() }
      runCatching { encoder?.stop() }
      runCatching { encoder?.release() }
      runCatching {
        if (encoderEglSurface != null && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
          EGL14.eglDestroySurface(display, encoderEglSurface)
        }
      }
      runCatching { encoderSurface?.release() }
      runCatching { decodeSurface?.release() }
      runCatching { st?.release() }
      runCatching { muxer?.release() }
      runCatching { videoExtractor.release() }
      runCatching { audioExtractor.release() }
      runCatching { pfd.close() }
      runCatching { audioPfd?.close() }
    }
  }

  private fun publishStabilizedClipToMediaStore(
    tempOutFile: File,
    rawClip: RecordedClip,
  ): RecordedClip? {
    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val baseName = "HORIZON_AI_$timestamp"
    val resolver = context.contentResolver

    val values =
      ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, baseName)
        put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/HorizonCam")
          put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        if (rawClip.durationMs > 0L) {
          put(MediaStore.Video.Media.DURATION, rawClip.durationMs)
        }
      }

    val destUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
    return try {
      resolver.openOutputStream(destUri)?.use { out ->
        tempOutFile.inputStream().use { input ->
          input.copyTo(out, bufferSize = 64 * 1024)
        }
      } ?: return null

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val finishVals = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        resolver.update(destUri, finishVals, null, null)
      }

      RecordedClip(
        uri = destUri,
        displayName = "$baseName.mp4",
        durationMs = rawClip.durationMs,
        timestampMs = System.currentTimeMillis(),
        isAiStabilized = true,
      )
    } catch (t: Throwable) {
      Log.e(TAG, "Failed writing AI clip into MediaStore", t)
      runCatching { resolver.delete(destUri, null, null) }
      null
    }
  }

  private fun extractLumaFromRgba(rgbaBuf: ByteBuffer, pixelCount: Int): ByteArray {
    rgbaBuf.position(0)
    val bytes = ByteArray(pixelCount * 4)
    rgbaBuf.get(bytes)
    val luma = ByteArray(pixelCount)
    var p = 0
    for (i in 0 until pixelCount) {
      val r = bytes[p].toInt() and 0xFF
      val g = bytes[p + 1].toInt() and 0xFF
      val b = bytes[p + 2].toInt() and 0xFF
      luma[i] = ((3 * r + 6 * g + b) / 10).coerceIn(0, 255).toByte()
      p += 4
    }
    return luma
  }

  private class GlProgramHolder(
    val programId: Int,
    val aPosition: Int,
    val aTexCoord: Int,
    val uHomography: Int,
    val uSurfaceMatrix: Int,
    val oesTexId: Int,
    val vertexBuffer: FloatBuffer,
    val texBuffer: FloatBuffer,
  )

  private fun buildGlProgram(): GlProgramHolder? {
    val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
    val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
    if (vs == 0 || fs == 0) return null

    val prog = GLES20.glCreateProgram()
    GLES20.glAttachShader(prog, vs)
    GLES20.glAttachShader(prog, fs)
    GLES20.glLinkProgram(prog)
    val linkStatus = IntArray(1)
    GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
    GLES20.glDeleteShader(vs)
    GLES20.glDeleteShader(fs)
    if (linkStatus[0] == 0) {
      GLES20.glDeleteProgram(prog)
      return null
    }

    val tex = IntArray(1)
    GLES20.glGenTextures(1, tex, 0)
    val oesId = tex[0]
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesId)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

    val vb =
      ByteBuffer.allocateDirect(QUAD_VERTICES.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(QUAD_VERTICES)
        position(0)
      }
    val tb =
      ByteBuffer.allocateDirect(QUAD_TEX.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(QUAD_TEX)
        position(0)
      }

    return GlProgramHolder(
      programId = prog,
      aPosition = GLES20.glGetAttribLocation(prog, "aPosition"),
      aTexCoord = GLES20.glGetAttribLocation(prog, "aTexCoord"),
      uHomography = GLES20.glGetUniformLocation(prog, "uHomography"),
      uSurfaceMatrix = GLES20.glGetUniformLocation(prog, "uSurfaceMatrix"),
      oesTexId = oesId,
      vertexBuffer = vb,
      texBuffer = tb,
    )
  }

  private fun drawQuad(gl: GlProgramHolder, homographyColMajor: FloatArray, stMatrix: FloatArray) {
    GLES20.glUseProgram(gl.programId)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, gl.oesTexId)
    GLES20.glUniformMatrix3fv(gl.uHomography, 1, false, homographyColMajor, 0)
    GLES20.glUniformMatrix4fv(gl.uSurfaceMatrix, 1, false, stMatrix, 0)
    GLES20.glEnableVertexAttribArray(gl.aPosition)
    GLES20.glVertexAttribPointer(gl.aPosition, 2, GLES20.GL_FLOAT, false, 0, gl.vertexBuffer)
    GLES20.glEnableVertexAttribArray(gl.aTexCoord)
    GLES20.glVertexAttribPointer(gl.aTexCoord, 2, GLES20.GL_FLOAT, false, 0, gl.texBuffer)
    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    GLES20.glDisableVertexAttribArray(gl.aPosition)
    GLES20.glDisableVertexAttribArray(gl.aTexCoord)
  }

  private fun cleanupGlProgram(gl: GlProgramHolder) {
    GLES20.glDeleteProgram(gl.programId)
    GLES20.glDeleteTextures(1, intArrayOf(gl.oesTexId), 0)
  }

  private fun compileShader(type: Int, src: String): Int {
    val s = GLES20.glCreateShader(type)
    GLES20.glShaderSource(s, src)
    GLES20.glCompileShader(s)
    val compiled = IntArray(1)
    GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, compiled, 0)
    if (compiled[0] == 0) {
      GLES20.glDeleteShader(s)
      return 0
    }
    return s
  }

  private class SurfaceFrameWaiter {
    private val lock = ReentrantLock()
    private val condition = lock.newCondition()
    private var frameAvailable = false

    fun notifyFrameAvailable() {
      lock.withLock {
        frameAvailable = true
        condition.signalAll()
      }
    }

    fun awaitNewFrame(): Boolean {
      lock.withLock {
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(450L)
        while (!frameAvailable) {
          val remaining = deadlineNs - System.nanoTime()
          if (remaining <= 0L) return false
          condition.awaitNanos(remaining)
        }
        frameAvailable = false
        return true
      }
    }
  }
}
