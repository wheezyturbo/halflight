package io.github.wheezyturbo.halflight.gl

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** The link between OpenGL and the surfaces it draws on. */
class Egl {
    val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: EGLContext
    private val context10: EGLContext?
    private val tiny: EGLSurface
    private val config8: EGLConfig
    private val config10: EGLConfig?
    val canRecord10: Boolean get() = context10 != null

    init {
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "EGL didn't start" }
        config8 = checkNotNull(pick(8, 0) ?: pick(8, 8)) { "No EGL configuration for recording" }
        config10 = pick(10, 2)
        val attrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        val c = EGL14.eglCreateContext(display, config8, EGL14.EGL_NO_CONTEXT, attrs, 0)
        check(c != null && c != EGL14.EGL_NO_CONTEXT) { "This phone's graphics don't support OpenGL ES 3" }
        context = c
        // A context is tied to one kind of surface, so 10-bit files get their own. The two share
        // textures and shaders.
        context10 = config10?.let { EGL14.eglCreateContext(display, it, c, attrs, 0) }?.takeIf { it != EGL14.EGL_NO_CONTEXT }
        tiny = EGL14.eglCreatePbufferSurface(display, config8, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        rest()
    }

    private fun pick(bits: Int, alpha: Int): EGLConfig? {
        val want = intArrayOf(
            EGL14.EGL_RED_SIZE, bits, EGL14.EGL_GREEN_SIZE, bits, EGL14.EGL_BLUE_SIZE, bits, EGL14.EGL_ALPHA_SIZE, alpha,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            RECORDABLE, 1, EGL14.EGL_NONE,
        )
        val found = arrayOfNulls<EGLConfig>(32)
        val n = IntArray(1)
        if (!EGL14.eglChooseConfig(display, want, 0, found, 0, found.size, n, 0)) return null
        val v = IntArray(1)
        return found.take(n[0]).filterNotNull().firstOrNull { c ->
            EGL14.eglGetConfigAttrib(display, c, EGL14.EGL_RED_SIZE, v, 0) && v[0] == bits
        }
    }

    fun window(surface: Surface, tenBit: Boolean): EGLSurface {
        val c = if (tenBit) checkNotNull(config10) { "No 10-bit drawing surface" } else config8
        val s = EGL14.eglCreateWindowSurface(display, c, surface, intArrayOf(EGL14.EGL_NONE), 0)
        check(s != null && s != EGL14.EGL_NO_SURFACE) { "Couldn't draw on that surface (EGL ${EGL14.eglGetError()})" }
        return s
    }

    fun use(s: EGLSurface, tenBit: Boolean = false): Boolean =
        EGL14.eglMakeCurrent(display, s, s, if (tenBit) context10 else context)
    fun rest() { EGL14.eglMakeCurrent(display, tiny, tiny, context) }
    /** Lets a slow screen skip pictures instead of making the drawing wait. */
    fun neverWait(s: EGLSurface) { if (use(s)) EGL14.eglSwapInterval(display, 0); rest() }
    fun swap(s: EGLSurface): Boolean = EGL14.eglSwapBuffers(display, s)
    fun time(s: EGLSurface, ns: Long) { EGLExt.eglPresentationTimeANDROID(display, s, ns) }

    fun size(s: EGLSurface): Pair<Int, Int> {
        val w = IntArray(1)
        val h = IntArray(1)
        EGL14.eglQuerySurface(display, s, EGL14.EGL_WIDTH, w, 0)
        EGL14.eglQuerySurface(display, s, EGL14.EGL_HEIGHT, h, 0)
        return w[0] to h[0]
    }

    fun drop(s: EGLSurface) { rest(); EGL14.eglDestroySurface(display, s) }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, tiny)
        context10?.let { EGL14.eglDestroyContext(display, it) }
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }

    companion object {
        private const val RECORDABLE = 0x3142
    }
}

/** A linked shader program that remembers where its settings live. */
class Program(vertex: String, fragment: String) {
    val id: Int
    private val spots = HashMap<String, Int>()

    init {
        val v = compile(GLES30.GL_VERTEX_SHADER, vertex)
        val f = compile(GLES30.GL_FRAGMENT_SHADER, fragment)
        id = GLES30.glCreateProgram()
        GLES30.glAttachShader(id, v)
        GLES30.glAttachShader(id, f)
        GLES30.glLinkProgram(id)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, ok, 0)
        val log = GLES30.glGetProgramInfoLog(id)
        GLES30.glDeleteShader(v)
        GLES30.glDeleteShader(f)
        check(ok[0] == 1) { "Shader link failed: $log" }
    }

    fun use() = GLES30.glUseProgram(id)
    fun at(name: String): Int = spots.getOrPut(name) { GLES30.glGetUniformLocation(id, name) }
    fun set(name: String, v: Int) = GLES30.glUniform1i(at(name), v)
    fun set(name: String, v: Boolean) = GLES30.glUniform1i(at(name), if (v) 1 else 0)
    fun set(name: String, v: Float) = GLES30.glUniform1f(at(name), v)
    fun set(name: String, x: Float, y: Float) = GLES30.glUniform2f(at(name), x, y)
    fun set(name: String, x: Float, y: Float, z: Float) = GLES30.glUniform3f(at(name), x, y, z)
    fun set(name: String, x: Float, y: Float, z: Float, w: Float) = GLES30.glUniform4f(at(name), x, y, z, w)
    fun set(name: String, x: Int, y: Int) = GLES30.glUniform2i(at(name), x, y)
    fun release() = GLES30.glDeleteProgram(id)

    private fun compile(type: Int, source: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, source)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] != 1) {
            val log = GLES30.glGetShaderInfoLog(s)
            GLES30.glDeleteShader(s)
            error("Shader didn't compile: $log")
        }
        return s
    }
}

object Gl {
    fun texture(target: Int, filter: Int): Int {
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(target, t[0])
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        if (target == GLES30.GL_TEXTURE_3D) GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    fun external(): Int = texture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_LINEAR)

    fun floats(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(a).apply { position(0) }

    fun checkError(where: String) {
        val e = GLES30.glGetError()
        if (e != 0) android.util.Log.w("HalflightGl", "GL error 0x${e.toString(16)} at $where")
    }
}
