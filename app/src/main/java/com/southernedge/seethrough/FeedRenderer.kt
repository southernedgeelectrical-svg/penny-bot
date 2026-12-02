package com.southernedge.seethrough

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max

/**
 * Draws the main rear camera onto a Surface (the wallpaper, or the settings preview).
 * Everything runs on one background thread. Public calls are safe from any thread.
 *
 * - The camera only runs while [setCameraOn] is true.
 * - If the camera can't be opened (no permission, in use by another app, error),
 *   the surface is painted solid dark instead.
 */
class FeedRenderer(
    context: Context,
    private val target: Surface,
    private val screenOverride: (() -> Screen?)? = null
) {
    private val ctx = context.applicationContext
    private val thread = HandlerThread("SeeThroughFeed").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    // GL state
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var texId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var camSurface: Surface? = null
    private val stMatrix = FloatArray(16)
    private val texMatrix = FloatArray(16)
    private val mvp = FloatArray(16)

    // Size / camera state
    private var width = 0
    private var height = 0
    private var cameraWanted = false
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var opening = false
    private var haveFrame = false
    private var previewSize = Size(1440, 1080)
    private var sensorOrientation = 90
    private var released = false

    /** How far the picture can currently be shifted (fraction of screen); read by the settings screen. */
    @Volatile var lastMaxX = 1f
    @Volatile var lastMaxY = 1f

    private val quad: FloatBuffer = floatBuffer(
        // x, y, u, v
        -1f, -1f, 0f, 0f,
        1f, -1f, 1f, 0f,
        -1f, 1f, 0f, 1f,
        1f, 1f, 1f, 1f
    )

    init {
        handler.post { initGl() }
    }

    fun setSize(w: Int, h: Int) = handler.post {
        width = w; height = h
        draw()
    }

    fun setCameraOn(on: Boolean) = handler.post {
        cameraWanted = on
        if (on) openCamera() else closeCamera()
    }

    /** Settings changed (zoom, offset, brightness...). */
    fun refresh() = handler.post {
        draw()
        // fps cap lives in the capture request, so rebuild it if the camera is running
        val s = session
        val c = camera
        if (s != null && c != null) startRepeating(c, s)
    }

    fun release() {
        handler.post {
            released = true
            closeCamera()
            releaseGl()
            thread.quitSafely()
        }
    }

    // ---------------------------------------------------------------- camera

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (released || camera != null || opening) return
        if (ctx.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            haveFrame = false; draw(); return
        }
        val mgr = ctx.getSystemService(CameraManager::class.java) ?: return
        val id = pickRearCamera(mgr) ?: run { haveFrame = false; draw(); return }
        try {
            val ch = mgr.getCameraCharacteristics(id)
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            previewSize = pickPreviewSize(ch)
            opening = true
            mgr.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    opening = false
                    if (!cameraWanted || released) { device.close(); return }
                    camera = device
                    createSession(device)
                }
                override fun onDisconnected(device: CameraDevice) {
                    // Another app took the camera
                    opening = false
                    device.close()
                    if (camera == device) { camera = null; session = null }
                    haveFrame = false; draw()
                }
                override fun onError(device: CameraDevice, error: Int) {
                    Log.w(TAG, "camera error $error")
                    opening = false
                    device.close()
                    if (camera == device) { camera = null; session = null }
                    haveFrame = false; draw()
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "openCamera failed", e)
            opening = false
            haveFrame = false; draw()
        }
    }

    private fun createSession(device: CameraDevice) {
        val st = surfaceTexture ?: return
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val out = camSurface ?: Surface(st).also { camSurface = it }
        try {
            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(out)),
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (camera != device) { s.close(); return }
                        session = s
                        startRepeating(device, s)
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Log.w(TAG, "session configure failed")
                        haveFrame = false; draw()
                    }
                })
            device.createCaptureSession(cfg)
        } catch (e: Exception) {
            Log.w(TAG, "createSession failed", e)
            haveFrame = false; draw()
        }
    }

    private fun startRepeating(device: CameraDevice, s: CameraCaptureSession) {
        val out = camSurface ?: return
        try {
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(out)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                pickFpsRange(device.id)?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            }.build()
            s.setRepeatingRequest(req, null, handler)
        } catch (e: Exception) {
            Log.w(TAG, "setRepeatingRequest failed", e)
        }
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        session = null
        camera = null
        haveFrame = false
        draw()
    }

    /** The main wide rear camera. On Samsung phones that is the first rear camera ("0"). */
    private fun pickRearCamera(mgr: CameraManager): String? = try {
        mgr.cameraIdList.firstOrNull {
            mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }
    } catch (e: Exception) { null }

    /** A 4:3 size no wider than 1920 px: enough detail, light on battery, covers the square inner screen. */
    private fun pickPreviewSize(ch: CameraCharacteristics): Size {
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return Size(1440, 1080)
        val sizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        val ok = sizes.filter { it.width <= 1920 && it.height <= 1440 }
        val fourThree = ok.filter { abs(it.width.toFloat() / it.height - 4f / 3f) < 0.02f }
        return (fourThree.ifEmpty { ok }).maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height } ?: Size(1440, 1080)
    }

    private fun pickFpsRange(id: String): Range<Int>? = try {
        val mgr = ctx.getSystemService(CameraManager::class.java)
        val ranges = mgr.getCameraCharacteristics(id)
            .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        if (Prefs.fpsCap(ctx)) {
            ranges.filter { it.upper <= 30 }.maxWithOrNull(compareBy({ it.upper }, { -it.lower }))
        } else {
            ranges.maxWithOrNull(compareBy({ it.upper }, { it.lower }))
        }
    } catch (e: Exception) { null }

    // ---------------------------------------------------------------- GL

    private fun initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, num, 0)
        val config = configs[0] ?: return
        eglContext = EGL14.eglCreateContext(
            eglDisplay, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, target, intArrayOf(EGL14.EGL_NONE), 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) { Log.w(TAG, "no EGL surface"); return }
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        program = buildProgram(VERTEX.trimIndent(), FRAGMENT.trimIndent())
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texId = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        surfaceTexture = SurfaceTexture(texId).apply {
            setOnFrameAvailableListener({
                if (released) return@setOnFrameAvailableListener
                try { updateTexImage(); haveFrame = camera != null } catch (_: Exception) {}
                draw()
            }, handler)
        }
        draw()
    }

    private fun releaseGl() {
        try { camSurface?.release() } catch (_: Exception) {}
        try { surfaceTexture?.release() } catch (_: Exception) {}
        camSurface = null; surfaceTexture = null
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY; eglContext = EGL14.EGL_NO_CONTEXT; eglSurface = EGL14.EGL_NO_SURFACE
    }

    private fun displayRotationDegrees(): Int = try {
        @Suppress("DEPRECATION")
        when ((ctx.getSystemService(WindowManager::class.java)).defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    } catch (e: Exception) { 0 }

    private val qw = IntArray(1)
    private val qh = IntArray(1)

    private fun draw() {
        if (released || eglSurface == EGL14.EGL_NO_SURFACE) return
        // Ask the surface for its real size every frame. When the Fold switches screens the
        // wallpaper surface can change size without a size-change callback, which left the
        // picture stuck in a corner at the old size.
        if (EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, qw, 0) &&
            EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, qh, 0) &&
            qw[0] > 0 && qh[0] > 0) {
            width = qw[0]; height = qh[0]
        }
        if (width <= 0 || height <= 0) return
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0.06f, 0.06f, 0.07f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val st = surfaceTexture
        if (haveFrame && st != null) {
            val screen = screenOverride?.invoke() ?: Screen.forSize(width, height)
            val pr = Prefs.profile(ctx, screen)

            // Rotation from camera sensor to the screen (rear camera formula) plus manual fix
            val rot = ((sensorOrientation - displayRotationDegrees() + pr.extraRotation) % 360 + 360) % 360

            // Image size as it appears on screen after rotating
            val iw = if (rot % 180 == 0) previewSize.width else previewSize.height
            val ih = if (rot % 180 == 0) previewSize.height else previewSize.width

            // Fill the screen (center-crop), then apply the user's zoom
            val fill = max(width.toFloat() / iw, height.toFloat() / ih) * pr.zoom.coerceIn(Z_MIN, Z_MAX)
            val sx = iw * fill / width
            val sy = ih * fill / height

            // Bigger than the screen: shift only as far as the picture allows (no black band).
            // Smaller than the screen: keep the whole picture on screen.
            val maxX = abs(sx - 1f) / 2f
            val maxY = abs(sy - 1f) / 2f
            lastMaxX = maxX; lastMaxY = maxY
            val ox = pr.offsetX.coerceIn(-maxX, maxX)
            val oy = pr.offsetY.coerceIn(-maxY, maxY)

            Matrix.setIdentityM(mvp, 0)
            Matrix.translateM(mvp, 0, ox * 2f, -oy * 2f, 0f)
            Matrix.scaleM(mvp, 0, sx, sy, 1f)

            // Texture coords: rotate about the centre, then apply the SurfaceTexture's own transform
            st.getTransformMatrix(stMatrix)
            val r = FloatArray(16)
            Matrix.setIdentityM(r, 0)
            Matrix.translateM(r, 0, 0.5f, 0.5f, 0f)
            Matrix.rotateM(r, 0, rot.toFloat(), 0f, 0f, 1f)
            Matrix.translateM(r, 0, -0.5f, -0.5f, 0f)
            Matrix.multiplyMM(texMatrix, 0, stMatrix, 0, r, 0)

            GLES20.glUseProgram(program)
            val aPos = GLES20.glGetAttribLocation(program, "aPos")
            val aTex = GLES20.glGetAttribLocation(program, "aTex")
            quad.position(0)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aPos)
            quad.position(2)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uMvp"), 1, false, mvp, 0)
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTex"), 1, false, texMatrix, 0)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uBright"), Prefs.brightness(ctx))
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "sTex"), 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun buildProgram(vs: String, fs: String): Int {
        fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) Log.w(TAG, "shader: " + GLES20.glGetShaderInfoLog(s))
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        return p
    }

    companion object {
        private const val TAG = "SeeThrough"
        const val Z_MIN = 0.25f
        const val Z_MAX = 6f

        private const val VERTEX = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uMvp;
            uniform mat4 uTex;
            varying vec2 vTex;
            void main() {
                gl_Position = uMvp * aPos;
                vTex = (uTex * aTex).xy;
            }
        """

        private const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTex;
            uniform float uBright;
            varying vec2 vTex;
            void main() {
                gl_FragColor = vec4(texture2D(sTex, vTex).rgb * uBright, 1.0);
            }
        """

        private fun floatBuffer(vararg v: Float): FloatBuffer =
            ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(v); position(0)
            }
    }
}
