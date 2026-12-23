package io.github.wheezyturbo.halflight.gl

import android.media.Image
import android.opengl.GLES30
import android.util.Size
import io.github.wheezyturbo.halflight.camera.FrameInfo
import io.github.wheezyturbo.halflight.camera.Lens
import java.nio.ByteBuffer

/** Turns raw sensor frames into HalfLog pictures on the graphics chip. */
class RawDeveloper(private val lens: Lens, private val raw: Lens.RawSize, out: Size) {
    private val packed = raw.format == Lens.FORMAT_RAW10
    private val half = Lens.joinsPixels(raw, out)
    private val program = Program(FULL_SCREEN, Shaders.develop(packed, half))
    private val width = out.width
    private val height = out.height
    private var rawTex = 0
    private var rawStride = 0
    private val shadeTex = Gl.texture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
    private val outTex: Int
    private val fbo: Int

    private var gains = floatArrayOf(2f, 1f, 1f, 1.8f)
    private var matrix = doubleArrayOf(1.6, -0.5, -0.1, -0.2, 1.5, -0.3, 0.0, -0.5, 1.5)
    private var black = FloatArray(4) { lens.blackLevel[it].toFloat() }
    private var shadeSize = 0 to 0
    private var copy: ByteBuffer? = null

    init {
        outTex = Gl.texture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGB10_A2, width, height)
        val f = IntArray(1)
        GLES30.glGenFramebuffers(1, f, 0)
        fbo = f[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, outTex, 0)
        val state = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        check(state == GLES30.GL_FRAMEBUFFER_COMPLETE) { "No 10-bit drawing for raw pictures" }
        shading(FloatArray(4) { 1f }, 1, 1)
    }

    fun info(i: FrameInfo) {
        i.gains?.let { if (it.all { g -> g > 0.2f }) gains = it }
        i.matrix?.let { if (it.any { v -> v != 0.0 }) matrix = it }
        i.black?.let { if (it.size == 4) black = it }
        val s = i.shading
        if (s != null && s.size == i.shadingCols * i.shadingRows * 4 && s.isNotEmpty()) shading(s, i.shadingCols, i.shadingRows)
    }

    private fun shading(v: FloatArray, w: Int, h: Int) {
        val buf = ByteBuffer.allocateDirect(v.size * 2).order(java.nio.ByteOrder.nativeOrder())
        val s = buf.asShortBuffer()
        for (x in v) s.put(android.util.Half.toHalf(x))
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadeTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        if (shadeSize != w to h) {
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, buf)
            shadeSize = w to h
        } else GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, buf)
    }

    /** Set to get the sensor's own numbers for the next picture. For the phone check. */
    @Volatile var levelsWanted: java.util.concurrent.CompletableFuture<String>? = null

    private fun levels(b: ByteBuffer, stride: Int): String {
        val d = b.duplicate().order(java.nio.ByteOrder.nativeOrder())
        val v = IntArray(4096) { i ->
            val x = (i % 64) * (raw.size.width / 64) + i / 64 % 2
            val y = (i / 64) * (raw.size.height / 64) + i % 2
            if (packed) (d.get(y * stride + x / 4 * 5 + x % 4).toInt() and 255) shl 2 else d.getShort(y * stride + x * 2).toInt() and 0xffff
        }.also { it.sort() }
        return "sensor numbers ${v[0]}/${v[205]}/${v[2048]}/${v[3891]}/${v[4095]}, black now ${black.joinToString("/") { "%.1f".format(java.util.Locale.ROOT, it) }}"
    }

    fun develop(image: Image): Int {
        val plane = image.planes[0]
        levelsWanted?.let { f -> levelsWanted = null; f.complete(levels(plane.buffer, plane.rowStride)) }
        if (!VIRTUAL) return develop(plane.buffer, plane.rowStride)
        // A virtual phone can't hand camera memory straight to its graphics, so it gets a copy.
        val from = plane.buffer
        val to = copy?.takeIf { it.capacity() >= from.remaining() } ?: ByteBuffer.allocateDirect(from.remaining()).also { copy = it }
        to.clear()
        to.put(from)
        to.flip()
        return develop(to, plane.rowStride)
    }

    /** @param stride bytes from one row to the next */
    fun develop(data: ByteBuffer, stride: Int): Int {
        val w = raw.size.width
        val h = raw.size.height
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        val texels = if (packed) stride else stride / 2
        if (rawTex == 0 || rawStride != stride) {
            if (rawTex != 0) GLES30.glDeleteTextures(1, intArrayOf(rawTex), 0)
            rawTex = Gl.texture(GLES30.GL_TEXTURE_2D, GLES30.GL_NEAREST)
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, if (packed) GLES30.GL_R8UI else GLES30.GL_R16UI, texels, h)
            rawStride = stride
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        // The last row may stop short of the stride, so its width comes from the picture itself.
        val used = if (packed) w * 5 / 4 else w
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, texels)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, used, h, GLES30.GL_RED_INTEGER,
            if (packed) GLES30.GL_UNSIGNED_BYTE else GLES30.GL_UNSIGNED_SHORT, data)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, width, height)
        val p = program
        p.use()
        p.set("uRaw", 0)
        p.set("uShade", 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadeTex)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        val step = if (half) 2 else 1
        // An even start keeps the colour pattern in step.
        p.set("uOrigin", (w - width * step) / 2 and 1.inv(), (h - height * step) / 2 and 1.inv())
        // Colour patterns by number: RGGB, GRBG, GBRG, BGGR.
        p.set("uRed", if (lens.cfa == 1 || lens.cfa == 3) 1 else 0, if (lens.cfa == 2 || lens.cfa == 3) 1 else 0)
        p.set("uBlack", black[0], black[1], black[2], black[3])
        p.set("uWhite", lens.whiteLevel.toFloat())
        p.set("uGains", gains[0], gains[1], gains[2], gains[3])
        p.set("uRawSize", w.toFloat(), h.toFloat())
        val m = FloatArray(9) { matrix[(it % 3) * 3 + it / 3].toFloat() }
        GLES30.glUniformMatrix3fv(p.at("uMatrix"), 1, false, m, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return outTex
    }

    fun release() {
        program.release()
        GLES30.glDeleteTextures(3, intArrayOf(rawTex, shadeTex, outTex), 0)
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
    }

    companion object {
        private val VIRTUAL = android.os.Build.HARDWARE in setOf("ranchu", "goldfish")

        const val FULL_SCREEN = """#version 300 es
void main() {
  vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
  gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"""
    }
}
