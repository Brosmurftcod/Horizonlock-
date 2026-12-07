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
import android.opengl.Matrix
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
import java.util.concurrent.Executor

/**
 * Hardware-accelerated OpenGL ES 2.0 CameraX SurfaceProcessor that performs real-time
 * 360-degree Horizon Lock + adaptive inscribed crop + optional mirror flip on the GPU for both
 * live Preview and VideoCapture MediaCodec encoder streams simultaneously.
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
      attribute vec4 aTexCoord;
      uniform mat4 uSurfaceMatrix;
      uniform mat4 uStabilizeMatrix;
      varying vec2 vTexCoord;
      void main() {
        gl_Position = aPosition;
        vec4 stabilizedUv = uStabilizeMatrix * aTexCoord;
        vTexCoord = (uSurfaceMatrix * stabilizedUv).xy;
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
      uniform samplerExternalOES sTexture;
      void main() {
        vec2 uv = clamp(vTexCoord, vec2(0.001), vec2(0.999));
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
  private var uSurfaceMatrixLoc = -1
  private var uStabilizeMatrixLoc = -1
  private var oesTextureId = -1

  private var vertexBuffer: FloatBuffer? = null
  private var texCoordBuffer: FloatBuffer? = null

  private var inputSurfaceTexture: SurfaceTexture? = null
  private var inputSurface: Surface? = null
  private var inputSize: Size = Size(1920, 1080)

  private val outputTargets = mutableMapOf<SurfaceOutput, OutputTarget>()

  private val stMatrix = FloatArray(16)
  private val surfaceMatrix = FloatArray(16)
  private val stabilizeMatrix = FloatArray(16)
  private val tempMatrixA = FloatArray(16)
  private val tempMatrixB = FloatArray(16)

  @Volatile private var isReleased = false
  @Volatile var isGlHealthy: Boolean = false
    private set
  @Volatile private var horizonMode: HorizonMode = HorizonMode.LOCK_360
  @Volatile private var cropStrategy: CropStrategy = CropStrategy.CONSTANT_ACTION
  @Volatile private var smartEisEnabled: Boolean = true
  @Volatile private var mirrorFlip: Boolean = false
  @Volatile private var isFrontCamera: Boolean = false

  @Volatile var onFrameProcessed: ((Size) -> Unit)? = null
  @Volatile var onGlError: ((String) -> Unit)? = null

  init {
    glHandler.post { initGlSafe() }
  }

  fun updateProcessingOptions(
    mode: HorizonMode,
    cropStrategy: CropStrategy,
    smartEisEnabled: Boolean,
    mirrorFlip: Boolean,
    isFrontCamera: Boolean,
  ) {
    this.horizonMode = mode
    this.cropStrategy = cropStrategy
    this.smartEisEnabled = smartEisEnabled
    this.mirrorFlip = mirrorFlip
    this.isFrontCamera = isFrontCamera
  }

  private fun hasValidDisplay(): Boolean =
    eglDisplay != null && eglDisplay != EGL14.EGL_NO_DISPLAY

  private fun hasValidContext(): Boolean =
    eglContext != null && eglContext != EGL14.EGL_NO_CONTEXT

  private fun hasValidPbuffer(): Boolean =
    pbufferSurface != null && pbufferSurface != EGL14.EGL_NO_SURFACE

  fun createCameraEffect(onError: (Throwable) -> Unit): CameraEffect? {
    if (!isGlHealthy && !hasValidDisplay()) {
      // Wait briefly if GL init is still finishing on startup thread, otherwise let caller inspect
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
    uSurfaceMatrixLoc = GLES20.glGetUniformLocation(programId, "uSurfaceMatrix")
    uStabilizeMatrixLoc = GLES20.glGetUniformLocation(programId, "uStabilizeMatrix")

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
    val strategy = cropStrategy
    val mirror = mirrorFlip
    val comp = sensorEngine.queryCompensatedFrame(frameTimestampNs)
    // Rear camera compensates -rollRad; Front camera output is horizontally mirrored by CameraX
    val signedRollRad = if (isFrontCamera) comp.rollRad else -comp.rollRad
    val eisX = if (smartEisEnabled) (if (isFrontCamera) -comp.eisShiftXUv else comp.eisShiftXUv) else 0f
    val eisY = if (smartEisEnabled) comp.eisShiftYUv else 0f
    val eisMargin = if (smartEisEnabled) comp.maxEisShiftUv else 0f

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

      val cropScale =
        HorizonMath.computeInscribedCropScale(
          sourceWidth = outW,
          sourceHeight = outH,
          targetWidth = outW,
          targetHeight = outH,
          rollRad = signedRollRad,
          mode = mode,
          cropStrategy = strategy,
          maxEisShiftUv = eisMargin,
        )
      reportedCropScale = cropScale

      buildStabilizeMatrix(
        outWidth = outW.toFloat(),
        outHeight = outH.toFloat(),
        rollRad = signedRollRad,
        cropScale = cropScale,
        mirror = mirror,
        eisShiftXUv = eisX,
        eisShiftYUv = eisY,
      )

      GLES20.glUseProgram(programId)
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
      GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)

      GLES20.glUniformMatrix4fv(uSurfaceMatrixLoc, 1, false, surfaceMatrix, 0)
      GLES20.glUniformMatrix4fv(uStabilizeMatrixLoc, 1, false, stabilizeMatrix, 0)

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

  /**
   * Builds uStabilizeMatrix mapping output UV [0,1]^2 -> centered isotropic px -> mirror ->
   * inscribed crop zoom -> horizon rotation -> UV [0,1]^2.
   */
  private fun buildStabilizeMatrix(
    outWidth: Float,
    outHeight: Float,
    rollRad: Float,
    cropScale: Float,
    mirror: Boolean,
    eisShiftXUv: Float,
    eisShiftYUv: Float,
  ) {
    Matrix.setIdentityM(stabilizeMatrix, 0)
    // T_back + 3-Axis Pitch/Yaw EIS Shift inside reserved UV border: 0.5 + shift
    Matrix.translateM(stabilizeMatrix, 0, 0.5f + eisShiftXUv, 0.5f + eisShiftYUv, 0f)
    // S_to_uv: (1/w, 1/h)
    Matrix.scaleM(stabilizeMatrix, 0, 1f / outWidth, 1f / outHeight, 1f)
    // Rotate Z
    val deg = Math.toDegrees(rollRad.toDouble()).toFloat()
    Matrix.setRotateM(tempMatrixA, 0, deg, 0f, 0f, 1f)
    Matrix.multiplyMM(tempMatrixB, 0, stabilizeMatrix, 0, tempMatrixA, 0)
    // Crop scale (zoom in by dividing lookup vector by cropScale)
    val invScale = 1f / cropScale.coerceAtLeast(1f)
    Matrix.scaleM(tempMatrixB, 0, invScale, invScale, 1f)
    // Optional horizontal mirror flip
    if (mirror) {
      Matrix.scaleM(tempMatrixB, 0, -1f, 1f, 1f)
    }
    // S_to_px: (w, h)
    Matrix.scaleM(tempMatrixB, 0, outWidth, outHeight, 1f)
    // T_center: -0.5, -0.5
    Matrix.translateM(tempMatrixB, 0, -0.5f, -0.5f, 0f)
    System.arraycopy(tempMatrixB, 0, stabilizeMatrix, 0, 16)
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
