package com.example.horizon

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Hardware-accelerated OpenGL ES 2.0 CameraX SurfaceProcessor executing per-pixel 3x3 rotational
 * homography H = K * R_eis * K^-1 * M_roll_crop_mirror in the fragment shader for simultaneous
 * 9:16 Preview and MediaCodec VideoCapture streams.
 */
class HorizonSurfaceProcessor(
  private val sensorEngine: HorizonSensorEngine,
) : SurfaceProcessor {

  companion object {
    private const val TAG = "HorizonSurfaceProc"
    private const val EGL_RECORDABLE_ANDROID = 0x3142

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

    private val QUAD_VERTICES =
      floatArrayOf(
        -1f, -1f,
         1f, -1f,
        -1f,  1f,
         1f,  1f,
      )

    private val QUAD_TEX_COORDS =
      floatArrayOf(
        0f, 0f,
        1f, 0f,
        0f, 1f,
        1f, 1f,
      )
  }

  private class OutputTarget(
    val surfaceOutput: SurfaceOutput,
    val surface: Surface,
    val eglSurface: EGLSurface,
    val size: Size,
  )

  private val glThread =
    HandlerThread("HorizonGLThread", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
  private val glHandler = Handler(glThread.looper)
  val glExecutor: Executor = Executor { runnable -> glHandler.post(runnable) }

  private var eglDisplay: EGLDisplay? = null
  private var eglContext: EGLContext? = null
  private var eglConfig: EGLConfig? = null
  private var pbufferSurface: EGLSurface? = null

  private var programId = 0
  private var aPositionLoc = -1
  private var aTexCoordLoc = -1
  private var uHomographyLoc = -1
  private var uSurfaceMatrixLoc = -1
  private var oesTextureId = -1

  private var vertexBuffer: FloatBuffer? = null
  private var texCoordBuffer: FloatBuffer? = null

  private var inputSurfaceTexture: SurfaceTexture? = null
  private var inputSurface: Surface? = null
  private var inputSize: Size = Size(1080, 1920)

  private val outputTargets = mutableMapOf<SurfaceOutput, OutputTarget>()

  private val stMatrix = FloatArray(16)
  private val surfaceMatrix = FloatArray(16)

  @Volatile private var isReleased = false
  @Volatile var isGlHealthy: Boolean = false
    private set
  @Volatile private var horizonMode: HorizonMode = HorizonMode.LOCK_360
  @Volatile private var smartEisEnabled: Boolean = true
  @Volatile private var mirrorFlip: Boolean = false
  @Volatile private var isFrontCamera: Boolean = false
  @Volatile private var activeHorizontalFovDeg: Float = 105f

  @Volatile var onFrameProcessed: ((Size) -> Unit)? = null
  @Volatile var onGlError: ((String) -> Unit)? = null

  init {
    glHandler.post { initGlSafe() }
  }

  fun updateProcessingOptions(
    mode: HorizonMode,
    smartEisEnabled: Boolean,
    mirrorFlip: Boolean,
    isFrontCamera: Boolean,
    horizontalFovDeg: Float,
  ) {
    this.horizonMode = mode
    this.smartEisEnabled = smartEisEnabled
    this.mirrorFlip = mirrorFlip
    this.isFrontCamera = isFrontCamera
    this.activeHorizontalFovDeg = horizontalFovDeg.coerceIn(30f, 145f)
  }

  private fun hasValidDisplay(): Boolean =
    eglDisplay != null && eglDisplay != EGL14.EGL_NO_DISPLAY

  fun createCameraEffect(onError: (Throwable) -> Unit): CameraEffect? {
    if (!isGlHealthy && !hasValidDisplay()) {
      runCatching { Thread.sleep(25L) }
    }
    if (!isGlHealthy) return null
    return object :
      CameraEffect(
        PREVIEW or VIDEO_CAPTURE,
        glExecutor,
        this@HorizonSurfaceProcessor,
        androidx.core.util.Consumer { t -> onError(t) },
      ) {}
  }

  override fun onInputSurface(request: SurfaceRequest) {
    if (isReleased) {
      request.willNotProvideSurface()
      return
    }
    glHandler.post {
      if (isReleased) {
        request.willNotProvideSurface()
        return@post
      }
      try {
        ensureGlReady()
        if (!isGlHealthy || oesTextureId == -1) {
          request.willNotProvideSurface()
          return@post
        }

        inputSurfaceTexture?.setOnFrameAvailableListener(null)
        inputSurface?.release()
        inputSurfaceTexture?.release()

        inputSize = request.resolution
        val st = SurfaceTexture(oesTextureId).apply {
          setDefaultBufferSize(request.resolution.width, request.resolution.height)
        }
        val surface = Surface(st)
        inputSurfaceTexture = st
        inputSurface = surface

        st.setOnFrameAvailableListener({ renderCurrentFrameSafe() }, glHandler)

        request.provideSurface(surface, glExecutor) {
          surface.release()
          st.release()
          if (inputSurface === surface) inputSurface = null
          if (inputSurfaceTexture === st) inputSurfaceTexture = null
        }
      } catch (t: Throwable) {
        Log.e(TAG, "onInputSurface failed", t)
        request.willNotProvideSurface()
        onGlError?.invoke(t.message ?: "GPU input surface error")
      }
    }
  }

  override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
    if (isReleased) {
      surfaceOutput.close()
      return
    }
    glHandler.post {
      if (isReleased) {
        surfaceOutput.close()
        return@post
      }
      try {
        ensureGlReady()
        val surface =
          surfaceOutput.getSurface(glExecutor) {
            removeOutputTarget(surfaceOutput)
          }
        val display = eglDisplay
        val config = eglConfig
        if (!isGlHealthy || config == null || display == null || display == EGL14.EGL_NO_DISPLAY || !surface.isValid) {
          surfaceOutput.close()
          return@post
        }
        val attribList = intArrayOf(EGL14.EGL_NONE)
        val eglSurface =
          EGL14.eglCreateWindowSurface(display, config, surface, attribList, 0)
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
          Log.e(TAG, "Failed to create EGLSurface for output")
          surfaceOutput.close()
          return@post
        }
        outputTargets[surfaceOutput] =
          OutputTarget(surfaceOutput, surface, eglSurface, surfaceOutput.size)
      } catch (t: Throwable) {
        Log.e(TAG, "onOutputSurface failed", t)
        runCatching { surfaceOutput.close() }
      }
    }
  }

  private fun removeOutputTarget(surfaceOutput: SurfaceOutput) {
    val target = outputTargets.remove(surfaceOutput)
    val display = eglDisplay
    val context = eglContext
    val pbuffer = pbufferSurface
    if (target != null && display != null && display != EGL14.EGL_NO_DISPLAY) {
      if (pbuffer != null && pbuffer != EGL14.EGL_NO_SURFACE && context != null && context != EGL14.EGL_NO_CONTEXT) {
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
      }
      EGL14.eglDestroySurface(display, target.eglSurface)
    }
    surfaceOutput.close()
  }

  /**
   * Immediately detaches and releases active input/output GL surfaces so Camera2 HAL can power
   * down the previous physical camera sensor before opening another lens.
   */
  fun closeActiveStreams() {
    if (isReleased) return
    val task = Runnable {
      val display = eglDisplay
      val context = eglContext
      val pbuffer = pbufferSurface
      if (
        display != null &&
          display != EGL14.EGL_NO_DISPLAY &&
          pbuffer != null &&
          pbuffer != EGL14.EGL_NO_SURFACE &&
          context != null &&
          context != EGL14.EGL_NO_CONTEXT
      ) {
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
      }
      outputTargets.values.toList().forEach { target ->
        if (display != null && display != EGL14.EGL_NO_DISPLAY) {
          EGL14.eglDestroySurface(display, target.eglSurface)
        }
        runCatching { target.surfaceOutput.close() }
      }
      outputTargets.clear()

      inputSurfaceTexture?.setOnFrameAvailableListener(null)
      runCatching { inputSurface?.release() }
      runCatching { inputSurfaceTexture?.release() }
      inputSurface = null
      inputSurfaceTexture = null
    }

    if (Thread.currentThread() === glThread) {
      task.run()
    } else {
      val latch = CountDownLatch(1)
      val posted =
        glHandler.post {
          try {
            task.run()
          } finally {
            latch.countDown()
          }
        }
      if (posted) {
        runCatching { latch.await(250L, TimeUnit.MILLISECONDS) }
      }
    }
  }

  fun release() {
    if (isReleased) return
    isReleased = true
    glHandler.post {
      val display = eglDisplay
      outputTargets.values.toList().forEach { target ->
        if (display != null && display != EGL14.EGL_NO_DISPLAY) {
          EGL14.eglDestroySurface(display, target.eglSurface)
        }
        target.surfaceOutput.close()
      }
      outputTargets.clear()

      inputSurfaceTexture?.setOnFrameAvailableListener(null)
      inputSurface?.release()
      inputSurfaceTexture?.release()
      inputSurface = null
      inputSurfaceTexture = null

      if (programId != 0) {
        GLES20.glDeleteProgram(programId)
        programId = 0
      }
      if (oesTextureId != -1) {
        GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
        oesTextureId = -1
      }
      if (display != null && display != EGL14.EGL_NO_DISPLAY) {
        EGL14.eglMakeCurrent(
          display,
          EGL14.EGL_NO_SURFACE,
          EGL14.EGL_NO_SURFACE,
          EGL14.EGL_NO_CONTEXT,
        )
        val pbuffer = pbufferSurface
        if (pbuffer != null && pbuffer != EGL14.EGL_NO_SURFACE) {
          EGL14.eglDestroySurface(display, pbuffer)
        }
        pbufferSurface = null
        val context = eglContext
        if (context != null && context != EGL14.EGL_NO_CONTEXT) {
          EGL14.eglDestroyContext(display, context)
        }
        eglContext = null
        EGL14.eglTerminate(display)
        eglDisplay = null
      }
      glThread.quitSafely()
    }
  }

  private fun ensureGlReady() {
    if (!hasValidDisplay() || !isGlHealthy) {
      initGlSafe()
    }
  }

  private fun initGlSafe() {
    try {
      initGl()
    } catch (t: Throwable) {
      isGlHealthy = false
      Log.e(TAG, "GPU GL init failed; falling back safely", t)
      onGlError?.invoke(t.message ?: "OpenGL ES unavailable")
    }
  }

  private fun initGl() {
    if (isGlHealthy && hasValidDisplay()) return
    val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    if (display == null || display == EGL14.EGL_NO_DISPLAY) {
      Log.e(TAG, "Unable to get EGLDisplay")
      return
    }
    val version = IntArray(2)
    if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
      Log.e(TAG, "Unable to initialize EGL14")
      return
    }
    eglDisplay = display

    val recordableAttribs =
      intArrayOf(
        EGL14.EGL_RED_SIZE, 8,
        EGL14.EGL_GREEN_SIZE, 8,
        EGL14.EGL_BLUE_SIZE, 8,
        EGL14.EGL_ALPHA_SIZE, 8,
        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
        EGL_RECORDABLE_ANDROID, 1,
        EGL14.EGL_NONE,
      )
    val fallbackAttribs =
      intArrayOf(
        EGL14.EGL_RED_SIZE, 8,
        EGL14.EGL_GREEN_SIZE, 8,
        EGL14.EGL_BLUE_SIZE, 8,
        EGL14.EGL_ALPHA_SIZE, 8,
        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
        EGL14.EGL_NONE,
      )
    val configs = arrayOfNulls<EGLConfig>(1)
    val numConfigs = IntArray(1)
    val chose =
      EGL14.eglChooseConfig(display, recordableAttribs, 0, configs, 0, 1, numConfigs, 0) &&
        numConfigs[0] > 0 ||
        (EGL14.eglChooseConfig(display, fallbackAttribs, 0, configs, 0, 1, numConfigs, 0) &&
          numConfigs[0] > 0)
    if (!chose) {
      Log.e(TAG, "Unable to choose EGLConfig")
      return
    }
    val config = configs[0] ?: return
    eglConfig = config

    val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
    val context =
      EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
    if (context == null || context == EGL14.EGL_NO_CONTEXT) {
      Log.e(TAG, "Unable to create EGLContext")
      return
    }
    eglContext = context

    val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
    val pbuffer = EGL14.eglCreatePbufferSurface(display, config, pbufferAttribs, 0)
    if (pbuffer == null || pbuffer == EGL14.EGL_NO_SURFACE) {
      Log.e(TAG, "Unable to create pbuffer surface")
      return
    }
    pbufferSurface = pbuffer
    EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)

    programId = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
    aPositionLoc = GLES20.glGetAttribLocation(programId, "aPosition")
    aTexCoordLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
    uHomographyLoc = GLES20.glGetUniformLocation(programId, "uHomography")
    uSurfaceMatrixLoc = GLES20.glGetUniformLocation(programId, "uSurfaceMatrix")

    val textures = IntArray(1)
    GLES20.glGenTextures(1, textures, 0)
    oesTextureId = textures[0]
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
    GLES20.glTexParameteri(
      GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
      GLES20.GL_TEXTURE_MIN_FILTER,
      GLES20.GL_LINEAR,
    )
    GLES20.glTexParameteri(
      GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
      GLES20.GL_TEXTURE_MAG_FILTER,
      GLES20.GL_LINEAR,
    )
    GLES20.glTexParameteri(
      GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
      GLES20.GL_TEXTURE_WRAP_S,
      GLES20.GL_CLAMP_TO_EDGE,
    )
    GLES20.glTexParameteri(
      GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
      GLES20.GL_TEXTURE_WRAP_T,
      GLES20.GL_CLAMP_TO_EDGE,
    )

    vertexBuffer =
      ByteBuffer.allocateDirect(QUAD_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
          put(QUAD_VERTICES)
          position(0)
        }
    texCoordBuffer =
      ByteBuffer.allocateDirect(QUAD_TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
          put(QUAD_TEX_COORDS)
          position(0)
        }
    isGlHealthy = true
  }

  private fun renderCurrentFrameSafe() {
    try {
      renderCurrentFrame()
    } catch (t: Throwable) {
      Log.w(TAG, "renderCurrentFrame failed", t)
    }
  }

  private fun renderCurrentFrame() {
    if (isReleased || !isGlHealthy) return
    val st = inputSurfaceTexture ?: return
    val display = eglDisplay
    val context = eglContext
    val pbuffer = pbufferSurface
    if (
      display == null || display == EGL14.EGL_NO_DISPLAY ||
      context == null || context == EGL14.EGL_NO_CONTEXT ||
      pbuffer == null || pbuffer == EGL14.EGL_NO_SURFACE
    ) {
      return
    }

    EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
    try {
      st.updateTexImage()
    } catch (e: RuntimeException) {
      Log.w(TAG, "updateTexImage skipped", e)
      return
    }
    st.getTransformMatrix(stMatrix)
    val frameTimestampNs = st.timestamp

    val mode = horizonMode
    val mirror = mirrorFlip
    val comp = sensorEngine.queryCompensatedFrame(frameTimestampNs)
    val signedRollRad = if (isFrontCamera) comp.rollRad else -comp.rollRad
    val eisPitchRad = if (smartEisEnabled) comp.eisPitchRad else 0f
    val eisYawRad =
      if (smartEisEnabled) (if (isFrontCamera) -comp.eisYawRad else comp.eisYawRad) else 0f
    val eisMargin = if (smartEisEnabled) comp.maxEisMarginUv else 0f
    val fovDeg = activeHorizontalFovDeg

    if (outputTargets.isEmpty()) return

    var reportedCropScale = 1.0f
    var reportedSize = inputSize

    for (target in outputTargets.values.toList()) {
      if (!target.surface.isValid) {
        removeOutputTarget(target.surfaceOutput)
        continue
      }
      if (!EGL14.eglMakeCurrent(display, target.eglSurface, target.eglSurface, context)) {
        continue
      }
      val outW = target.size.width.coerceAtLeast(1)
      val outH = target.size.height.coerceAtLeast(1)
      reportedSize = target.size

      GLES20.glViewport(0, 0, outW, outH)
      GLES20.glClearColor(0f, 0f, 0f, 1f)
      GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

      target.surfaceOutput.updateTransformMatrix(surfaceMatrix, stMatrix)

      val activeCrop =
        HorizonMath.computeFixedModeCropScale(
          sourceWidth = outW,
          sourceHeight = outH,
          targetWidth = outW,
          targetHeight = outH,
          mode = mode,
          maxEisMarginUv = eisMargin,
        )
      reportedCropScale = activeCrop

      val homographyColMajor =
        HorizonMath.buildHomographyColumnMajor(
          outWidth = outW.toFloat(),
          outHeight = outH.toFloat(),
          horizontalFovDeg = fovDeg,
          rollRad = signedRollRad,
          pitchRad = eisPitchRad,
          yawRad = eisYawRad,
          cropScale = activeCrop,
          mirror = mirror,
        )

      GLES20.glUseProgram(programId)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

      GLES20.glUniformMatrix3fv(uHomographyLoc, 1, false, homographyColMajor, 0)
      GLES20.glUniformMatrix4fv(uSurfaceMatrixLoc, 1, false, surfaceMatrix, 0)

      val vb = vertexBuffer ?: continue
      val tb = texCoordBuffer ?: continue
      GLES20.glEnableVertexAttribArray(aPositionLoc)
      GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vb)
      GLES20.glEnableVertexAttribArray(aTexCoordLoc)
      GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, tb)

      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

      GLES20.glDisableVertexAttribArray(aPositionLoc)
      GLES20.glDisableVertexAttribArray(aTexCoordLoc)

      EGLExt.eglPresentationTimeANDROID(display, target.eglSurface, frameTimestampNs)
      EGL14.eglSwapBuffers(display, target.eglSurface)
    }

    sensorEngine.updateLatestCropScale(reportedCropScale)
    onFrameProcessed?.invoke(reportedSize)
  }

  private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
    val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
    val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
    val prog = GLES20.glCreateProgram()
    GLES20.glAttachShader(prog, vs)
    GLES20.glAttachShader(prog, fs)
    GLES20.glLinkProgram(prog)
    val linkStatus = IntArray(1)
    GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
    if (linkStatus[0] == 0) {
      val log = GLES20.glGetProgramInfoLog(prog)
      GLES20.glDeleteProgram(prog)
      throw IllegalStateException("GL program link failed: $log")
    }
    GLES20.glDeleteShader(vs)
    GLES20.glDeleteShader(fs)
    return prog
  }

  private fun compileShader(type: Int, src: String): Int {
    val shader = GLES20.glCreateShader(type)
    GLES20.glShaderSource(shader, src)
    GLES20.glCompileShader(shader)
    val compiled = IntArray(1)
    GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
    if (compiled[0] == 0) {
      val log = GLES20.glGetShaderInfoLog(shader)
      GLES20.glDeleteShader(shader)
      throw IllegalStateException("GL shader compile failed: $log")
    }
    return shader
  }
}
