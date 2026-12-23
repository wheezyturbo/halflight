package io.github.wheezyturbo.halflight

import android.opengl.GLES30
import android.util.Half
import android.util.Size
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.wheezyturbo.halflight.camera.FrameInfo
import io.github.wheezyturbo.halflight.camera.Lens
import io.github.wheezyturbo.halflight.core.HalfLog
import io.github.wheezyturbo.halflight.core.Look
import io.github.wheezyturbo.halflight.gl.Egl
import io.github.wheezyturbo.halflight.gl.Gl
import io.github.wheezyturbo.halflight.gl.Program
import io.github.wheezyturbo.halflight.gl.RawDeveloper
import io.github.wheezyturbo.halflight.gl.Shaders
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Runs the real shaders on Android's own graphics and checks the numbers that come out. */
@RunWith(AndroidJUnit4::class)
class PictureTest {
    private lateinit var egl: Egl

    @Before fun start() { egl = Egl() }
    @After fun stop() { egl.release() }

    @Test fun everyShaderCompiles() {
        val ext = GLES30.glGetString(GLES30.GL_EXTENSIONS)
        for (i in Shaders.Input.entries) {
            if (i == Shaders.Input.CAMERA_HLG_YUV && !ext.contains("GL_EXT_YUV_target")) continue
            for (s in listOf(Shaders.record(i), Shaders.preview(i), Shaders.meter(i))) Program(Shaders.VERTEX, s).release()
        }
        for (p in listOf(true, false)) for (h in listOf(true, false)) Program(RawDeveloper.FULL_SCREEN, Shaders.develop(p, h)).release()
        Tools.note("graphics", "${GLES30.glGetString(GLES30.GL_RENDERER)}, 10-bit recording surface ${egl.canRecord10}, YUV target ${ext.contains("GL_EXT_YUV_target")}")
    }

    private fun target(w: Int, h: Int): Int {
        val t = Gl.texture(GLES30.GL_TEXTURE_2D, GLES30.GL_NEAREST)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, w, h)
        val f = IntArray(1)
        GLES30.glGenFramebuffers(1, f, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, t, 0)
        GLES30.glViewport(0, 0, w, h)
        return f[0]
    }

    /** Rows from the bottom up, as OpenGL reads them. */
    private fun read(w: Int, h: Int): (Int, Int) -> IntArray {
        val b = ByteBuffer.allocateDirect(w * h * 4)
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, b)
        assertEquals(0, GLES30.glGetError())
        return { x, y -> IntArray(3) { b.get((y * w + x) * 4 + it).toInt() and 255 } }
    }

    private fun source(w: Int, h: Int, f: (Int, Int) -> FloatArray): Int {
        val t = Gl.texture(GLES30.GL_TEXTURE_2D, GLES30.GL_LINEAR)
        val b = ByteBuffer.allocateDirect(w * h * 8).order(ByteOrder.nativeOrder())
        val s = b.asShortBuffer()
        for (y in 0 until h) for (x in 0 until w) { val c = f(x, y); for (k in 0..2) s.put(Half.toHalf(c[k])); s.put(Half.toHalf(1f)) }
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, b)
        return t
    }

    private fun lut(l: io.github.wheezyturbo.halflight.core.CubeLut): Int {
        val t = Gl.texture(GLES30.GL_TEXTURE_3D, GLES30.GL_LINEAR)
        val b = ByteBuffer.allocateDirect(l.size * l.size * l.size * 8).order(ByteOrder.nativeOrder())
        val s = b.asShortBuffer()
        for (i in 0 until l.data.size / 3) { for (k in 0..2) s.put(Half.toHalf(l.data[i * 3 + k])); s.put(Half.toHalf(1f)) }
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F, l.size, l.size, l.size, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, b)
        return t
    }

    private fun plain(p: Program) {
        p.use()
        p.set("uTurn", 0); p.set("uMirror", false); p.set("uView", 0.5f, 0.5f, 1f, 0f); p.set("uCrop", 0f, 0f, 1f, 1f); p.set("uTex", 0); p.set("uLut", 1)
        p.set("uDither", 0f)
    }

    @Test fun theLookInTheFileMatchesTheMaths() {
        val w = 64
        val h = 32
        val p = Program(Shaders.VERTEX, Shaders.record(Shaders.Input.TEXTURE_LOG))
        for (look in Look.all) {
            target(w, h)
            val colour = { x: Int, y: Int -> floatArrayOf(x / 63f, y / 31f, ((x * 7 + y * 3) % 64) / 63f) }
            val t = source(w, h, colour)
            val l = look.toLut()
            val t3 = lut(l)
            plain(p)
            p.set("uUseLut", true); p.set("uLutSize", l.size.toFloat())
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1); GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, t3)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            val got = read(w, h)
            var worst = 0f
            for (y in 0 until h) for (x in 0 until w) {
                // The first row the sensor reads is the top of the picture, the last row here.
                val c = colour(x, y)
                val want = l.sample(c[0], c[1], c[2])
                val g = got(x, h - 1 - y)
                for (k in 0..2) worst = maxOf(worst, kotlin.math.abs(want[k] * 255 - g[k]))
            }
            assertTrue("${look.id} off by $worst", worst < 2.6f)
        }
    }

    @Test fun thePictureStandsUprightEachWay() {
        // Sensor corners: red top left, green top right, blue bottom left, grey bottom right.
        val red = floatArrayOf(1f, 0f, 0f); val green = floatArrayOf(0f, 1f, 0f); val blue = floatArrayOf(0f, 0f, 1f); val grey = floatArrayOf(.5f, .5f, .5f)
        val t = source(8, 8) { x, y -> if (y < 4) (if (x < 4) red else green) else (if (x < 4) blue else grey) }
        val p = Program(Shaders.VERTEX, Shaders.record(Shaders.Input.TEXTURE_LOG))
        // Turning clockwise by 90 moves bottom left to top left, and so on.
        val want = mapOf(0 to listOf(red, green, blue, grey), 90 to listOf(blue, red, grey, green), 180 to listOf(grey, blue, green, red), 270 to listOf(green, grey, red, blue))
        for ((turn, corners) in want) {
            target(32, 32)
            plain(p); p.set("uUseLut", false); p.set("uTurn", turn)
            val l = lut(Look.all[0].toLut(3))
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1); GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, l)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            val g = read(32, 32)
            for ((i, at) in listOf(4 to 27, 27 to 27, 4 to 4, 27 to 4).withIndex()) {
                val c = g(at.first, at.second)
                for (k in 0..2) assertEquals("turn $turn corner $i channel $k", corners[i][k] * 255, c[k].toFloat(), 3f)
            }
        }
    }

    private fun sensor(packed: Boolean, w: Int, h: Int, cfa: Int, black: Int, white: Int, light: (Int, Int) -> DoubleArray): Pair<ByteBuffer, Int> {
        val red = when (cfa) { 0 -> 0 to 0; 1 -> 1 to 0; 2 -> 0 to 1; else -> 1 to 1 }
        val v = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val c = light(x, y)
            val k = if (x % 2 == red.first && y % 2 == red.second) 0 else if (x % 2 != red.first && y % 2 != red.second) 2 else 1
            v[y * w + x] = (black + c[k].coerceIn(0.0, 1.0) * (white - black) + 0.5).toInt().coerceIn(0, white)
        }
        // Real buffers have padding at the end of each row, so these do too.
        val stride = if (packed) w * 5 / 4 + 16 else w * 2 + 32
        val b = ByteBuffer.allocateDirect(stride * h).order(ByteOrder.nativeOrder())
        for (y in 0 until h) for (x in 0 until w) {
            val s = v[y * w + x]
            if (!packed) b.putShort(y * stride + x * 2, s.toShort())
            else {
                val g = y * stride + x / 4 * 5
                b.put(g + x % 4, (s shr 2).toByte())
                b.put(g + 4, ((b.get(g + 4).toInt() and 255) or ((s and 3) shl (x % 4 * 2))).toByte())
            }
        }
        return b to stride
    }

    @Test fun gainIsAWholeNumberOfStops() {
        // A grey one stop under middle, brightened by two, has to land exactly on middle grey.
        val y = HalfLog.encode(HalfLog.MID_GREY / 2).toFloat()
        val t = source(4, 4) { _, _ -> floatArrayOf(y, y, y) }
        val p = Program(Shaders.VERTEX, Shaders.record(Shaders.Input.TEXTURE_LOG))
        for ((gain, light) in listOf(1f to 0.5, 2f to 1.0, 4f to 2.0)) {
            target(8, 8)
            plain(p); p.set("uUseLut", false); p.set("uGain", gain)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1); GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut(Look.all[0].toLut(3)))
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            assertEquals("gain $gain", HalfLog.encode(HalfLog.MID_GREY * light) * 255, read(8, 8)(4, 4)[1].toDouble(), 2.5)
        }
    }

    @Test fun rawFramesBecomeTheRightColours() {
        val gains = floatArrayOf(2.0f, 1f, 1f, 1.6f)
        val matrix = doubleArrayOf(1.6, -0.5, -0.1, -0.25, 1.55, -0.3, 0.05, -0.55, 1.5)
        val scene = { x: Int, y: Int -> val s = 0.03 + 0.10 * x / 512 + 0.05 * y / 384; doubleArrayOf(s * 1.1 / 2.0, s, s * 0.8 / 1.6) }
        val report = StringBuilder()
        for (packed in listOf(true, false)) for (half in listOf(true, false)) for (cfa in 0..3) {
            val w = 512
            val h = 384
            val out = if (half) Size(192, 108) else Size(1936, 100)
            val rawW = if (half) w else 2048
            val rawH = if (half) h else 128
            val raw = Lens.RawSize(if (packed) 37 else 32, Size(rawW, rawH), 0, 0)
            val lens = Tools.lens(cfa, listOf(raw))
            val dev = RawDeveloper(lens, raw, out)
            dev.info(FrameInfo(0, 100, 1, 1, 0f, false, false, gains, matrix, 0, null, 0, 0, floatArrayOf(64f, 64f, 64f, 64f)))
            val f = { x: Int, y: Int -> scene(x * w / rawW, y * h / rawH) }
            val (data, stride) = sensor(packed, rawW, rawH, cfa, 64, 1023, f)
            val tex = dev.develop(data, stride)
            target(out.width, out.height)
            val fb = IntArray(1)
            GLES30.glGenFramebuffers(1, fb, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fb[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
            val b = ByteBuffer.allocateDirect(out.width * out.height * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, out.width, out.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, b)
            assertEquals(0, GLES30.glGetError())
            val step = if (half) 2 else 1
            val ox = (rawW - out.width * step) / 2 and 1.inv()
            val oy = (rawH - out.height * step) / 2 and 1.inv()
            var worst = 0.0
            for (y in 6 until out.height - 6 step 7) for (x in 6 until out.width - 6 step 11) {
                val c = f(ox + x * step, oy + y * step)
                val lin = doubleArrayOf(c[0] * gains[0], c[1], c[2] * gains[3])
                val px = b.getInt((y * out.width + x) * 4)
                for (k in 0..2) {
                    val v = HalfLog.encode((matrix[k * 3] * lin[0] + matrix[k * 3 + 1] * lin[1] + matrix[k * 3 + 2] * lin[2]) * HalfLog.CLIP)
                    worst = maxOf(worst, kotlin.math.abs(v - (px shr (8 * k) and 255) / 255.0))
                }
            }
            report.append("packed $packed half $half pattern $cfa: worst $worst\n")
            assertTrue("packed $packed half $half pattern $cfa off by $worst", worst < 0.02)
            dev.release()
        }
        Tools.note("raw", report.toString())
    }

    @Test fun burntRawStaysNeutral() {
        val raw = Lens.RawSize(32, Size(512, 384), 0, 0)
        val dev = RawDeveloper(Tools.lens(0, listOf(raw)), raw, Size(192, 108))
        val (d, s) = sensor(false, 512, 384, 0, 64, 1023) { _, _ -> doubleArrayOf(1.0, 1.0, 1.0) }
        val tex = dev.develop(d, s)
        target(192, 108)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        val b = ByteBuffer.allocateDirect(192 * 108 * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, 192, 108, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, b)
        val px = b.getInt((50 * 192 + 90) * 4)
        for (k in 0..2) assertEquals(0.935, (px shr (8 * k) and 255) / 255.0, 0.02)
    }
}
