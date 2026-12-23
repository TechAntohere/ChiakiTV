package com.metallic.chiaki.cloudpadui.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.TextureView
import androidx.compose.ui.geometry.Offset
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

/**
 * The PS5 launch ripple drawn with OpenGL ES 2 (Debug "Preview: launch ripple via OpenGL"): Android 11 / 12 have no
 * shaders in their own drawing (RuntimeShader is 13+), so there it can only run on a GL surface over the scene. The
 * same translated PS5 code ([PS5_RIPPLE_AGSL]) turned into GLSL at runtime; both pictures are stills: Home's frame
 * and the launch scene's first frame (the scene holds still under it, its HUD comes in afterwards).
 */
internal object GlLaunchRipple {
    private const val TAG = "LaunchRipple"

    /** AGSL -> GLSL ES 1.0: types, the two images as textures (coordinates 0..1, top-left origin as the bitmaps are
     *  uploaded), fragCoord from gl_FragCoord with y flipped, and the result into gl_FragColor */
    val fragment: String by lazy {
        var s = PS5_RIPPLE_AGSL
            .replace("uniform shader newImage;", "uniform sampler2D newImage;")
            .replace("uniform shader oldImage;", "uniform sampler2D oldImage;")
            .replace("float2 uvClamp(float x, float y) { return clamp(float2(x, y), float2(0.0), float2(1.0)) * size; }",
                "vec2 uvClamp(float x, float y) { return clamp(vec2(x, y), vec2(0.0), vec2(1.0)); }")
            .replace("newImage.eval(", "texture2D(newImage, ")
            .replace("oldImage.eval(", "texture2D(oldImage, ")
            .replace("half4 main(float2 fragCoord) {",
                "void main() {\n    vec2 fragCoord = vec2(gl_FragCoord.x, size.y - gl_FragCoord.y);")
            .replace("half4", "vec4").replace("half(", "float(")
            .replace("float2", "vec2").replace("float3", "vec3").replace("float4", "vec4")
        val i = s.lastIndexOf("return vec4(")
        if (i >= 0) s = s.substring(0, i) + "gl_FragColor = vec4(" + s.substring(i + "return vec4(".length)
        "precision highp float;\n$s"
    }

    private const val VERTEX = "attribute vec2 pos;\nvoid main() { gl_Position = vec4(pos, 0.0, 1.0); }\n"

    /**
     * A TextureView playing the ripple from [old] to [new] out of [center] (0..1) once its surface exists, then
     * [onDone] (also on any GL failure: the scene then just shows). [onFirstFrame]: its first frame (= [old]) is up.
     */
    class View(
        context: Context,
        private val old: Bitmap,
        private val new: Bitmap,
        private val center: Offset,
        private val durationMs: Int,
        private val onFirstFrame: () -> Unit,
        private val onDone: () -> Unit
    ) : TextureView(context), TextureView.SurfaceTextureListener {
        @Volatile private var stop = false
        private var thread: Thread? = null
        private val main = Handler(Looper.getMainLooper())

        init { surfaceTextureListener = this; isOpaque = true }

        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
            thread = Thread({ render(st, width, height) }, "GlLaunchRipple").apply { start() }
        }
        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { stop = true; runCatching { thread?.join(500) }; return true }
        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}
        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

        private fun render(st: SurfaceTexture, w: Int, h: Int) {
            var dpy = EGL14.EGL_NO_DISPLAY
            var ctx = EGL14.EGL_NO_CONTEXT
            var surf = EGL14.EGL_NO_SURFACE
            try {
                dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                val ver = IntArray(2)
                check(EGL14.eglInitialize(dpy, ver, 0, ver, 1)) { "eglInitialize" }
                val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
                check(EGL14.eglChooseConfig(dpy, intArrayOf(
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_NONE), 0, cfgs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
                ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
                surf = EGL14.eglCreateWindowSurface(dpy, cfgs[0], st, intArrayOf(EGL14.EGL_NONE), 0)
                check(EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) { "eglMakeCurrent" }

                val prog = program(VERTEX, fragment)
                GLES20.glUseProgram(prog)
                val tex = IntArray(2)
                GLES20.glGenTextures(2, tex, 0)
                upload(GLES20.GL_TEXTURE0, tex[0], old)
                upload(GLES20.GL_TEXTURE1, tex[1], new)
                fun u(name: String) = GLES20.glGetUniformLocation(prog, name)
                GLES20.glUniform1i(u("oldImage"), 0)
                GLES20.glUniform1i(u("newImage"), 1)
                GLES20.glUniform2f(u("size"), w.toFloat(), h.toFloat())
                GLES20.glUniform2f(u("center"), center.x, center.y)
                GLES20.glUniform1f(u("freq"), 2f)
                GLES20.glUniform1f(u("aspect"), w.toFloat() / h)
                GLES20.glUniform1f(u("amp0"), 0.05f)
                GLES20.glUniform1f(u("amp1"), 0.1f)
                GLES20.glUniform1f(u("amp2"), 0.1f)
                GLES20.glUniform1f(u("opacity"), 1f)
                val uR = u("radius"); val uR22 = u("radius22")
                val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                    .put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).apply { position(0) }
                val aPos = GLES20.glGetAttribLocation(prog, "pos")
                GLES20.glEnableVertexAttribArray(aPos)
                GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
                GLES20.glViewport(0, 0, w, h)

                var start = 0L
                var first = true
                while (!stop) {
                    val now = System.nanoTime()
                    if (first) start = now
                    val t = ((now - start) / 1e6f / durationMs).coerceIn(0f, 1f)
                    val r = Ps5LaunchRipple.radius(t)
                    GLES20.glUniform1f(uR, r)
                    GLES20.glUniform1f(uR22, r.toDouble().pow(2.2).toFloat())
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    check(EGL14.eglSwapBuffers(dpy, surf)) { "eglSwapBuffers" }
                    if (first) { first = false; main.post(onFirstFrame) }
                    if (t >= 1f) break
                }
                GLES20.glDeleteTextures(2, tex, 0)
                GLES20.glDeleteProgram(prog)
            } catch (x: Throwable) {
                Log.w(TAG, "OpenGL ripple: ${x.message}")
            } finally {
                if (dpy != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf)
                    if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
                    EGL14.eglReleaseThread()
                }
                main.post(onDone)
            }
        }

        private fun upload(unit: Int, id: Int, b: Bitmap) {
            GLES20.glActiveTexture(unit)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
        }

        private fun program(vs: String, fs: String): Int {
            fun shader(type: Int, src: String): Int {
                val s = GLES20.glCreateShader(type)
                GLES20.glShaderSource(s, src)
                GLES20.glCompileShader(s)
                val ok = IntArray(1)
                GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
                if (ok[0] == 0) { val log = GLES20.glGetShaderInfoLog(s); GLES20.glDeleteShader(s); error("compile: $log") }
                return s
            }
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(p)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) error("link: ${GLES20.glGetProgramInfoLog(p)}")
            return p
        }
    }
}
