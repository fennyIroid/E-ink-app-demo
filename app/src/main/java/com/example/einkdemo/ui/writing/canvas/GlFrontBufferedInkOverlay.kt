package com.example.einkdemo.ui.writing.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.SystemClock
import android.view.SurfaceView
import androidx.graphics.lowlatency.BufferInfo
import androidx.graphics.lowlatency.GLFrontBufferedRenderer
import androidx.graphics.opengl.egl.EGLManager
import androidx.graphics.surface.SurfaceControlCompat
import com.example.einkdemo.diagnostics.PerformanceMonitor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Live-stroke overlay using androidx.graphics [GLFrontBufferedRenderer] (OpenGL ES front buffer),
 * the spec's "low-latency graphics option" implemented with OpenGL rather than Canvas.
 *
 * Draws each [LiveSegment] as solid triangles (quad per sub-segment + round joins), without
 * anti-aliasing, so the ink is pure 1-bit pixels for the panel's fast waveform. Committed ink is
 * drawn underneath by [InkCanvasView]; this layer is cleared once that has been presented.
 */
@SuppressLint("ViewConstructor")
class GlFrontBufferedInkOverlay(
    context: Context,
    private val perf: PerformanceMonitor,
) : SurfaceView(context),
    GLFrontBufferedRenderer.Callback<LiveBatch>,
    InkController.FrontBufferSink {

    private var renderer: GLFrontBufferedRenderer<LiveBatch>? = null
    // One frame in flight, later segments merged: avoids the render-thread backlog.
    private val batcher = LiveSegmentBatcher(
        perf,
        submit = { renderer?.renderFrontBufferedLayer(it) },
        afterNextWindowFrame = { viewTreeObserver.registerFrameCommitCallback(it) },
    )

    // ---- render-thread state
    private var program = 0
    private var aPos = 0
    private var uMvp = 0
    private var uColor = 0
    private val ortho = FloatArray(16)
    private val mvp = FloatArray(16)
    private var vertices = FloatArray(4096)
    private var vertexBuffer: FloatBuffer = allocate(vertices.size)
    private var vertexCount = 0
    private val damageLock = Any()
    private var pendingDamage: Region? = null
    // Eraser patches (textured quads).
    private var texProgram = 0
    private var texPos = 0
    private var texUv = 0
    private var texMvp = 0
    private var texSampler = 0
    private var texture = 0
    private val patchBuffer: FloatBuffer = allocate(24)

    init {
        setZOrderOnTop(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        isClickable = false
        isFocusable = false
    }

    override val isReady: Boolean get() = renderer?.isValid() == true

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        renderer = try {
            GLFrontBufferedRenderer(this, this)
        } catch (e: RuntimeException) {
            perf.log("GL front-buffered renderer unavailable, using standard canvas: ${e.message}")
            null
        }
    }

    override fun onDetachedFromWindow() {
        batcher.release()
        renderer?.release(true)
        renderer = null
        super.onDetachedFromWindow()
    }

    // ---- FrontBufferSink (main thread)
    override fun renderSegment(segment: LiveSegment) = batcher.add(segment)
    override fun flush() = batcher.flush()
    override fun clearAfterCommit() = batcher.clearAfterCommit()
    override fun cancelLive() = batcher.cancel()
    override fun warmUp() = batcher.warmUp()
    override fun setPatchSource(source: () -> LiveSegment?) { batcher.patchSource = source }
    override fun requestPatch() = batcher.requestPatch()
    override fun setPrediction(prediction: LivePrediction?) = batcher.setPrediction(prediction)

    // ---- GL callbacks (render thread)
    override fun onDrawFrontBufferedLayer(
        eglManager: EGLManager,
        width: Int,
        height: Int,
        bufferInfo: BufferInfo,
        transform: FloatArray,
        param: LiveBatch,
    ) {
        ensureProgram()
        GLES20.glViewport(0, 0, bufferInfo.width, bufferInfo.height)
        // Same projection as the androidx.graphics sample: the front buffer's GL origin is already
        // flipped relative to view coordinates, so bottom=0/top=height keeps ink under the pen
        // (a top-left ortho drew it mirrored vertically on the AiPaper Pro). transform handles rotation.
        Matrix.orthoM(ortho, 0, 0f, bufferInfo.width.toFloat(), 0f, bufferInfo.height.toFloat(), -1f, 1f)
        Matrix.multiplyMM(mvp, 0, ortho, 0, transform, 0)

        // Blending off: an alpha-0 draw then overwrites pixels (used to erase the old prediction).
        GLES20.glDisable(GLES20.GL_BLEND)
        param.eraseRect?.let { r ->
            vertexCount = 0
            addTri(r.left, r.top, r.right, r.top, r.left, r.bottom)
            addTri(r.right, r.top, r.right, r.bottom, r.left, r.bottom)
            drawTriangles(0)
            // Restore the real ink that was under it (pixels outside the rect redraw identically).
            drawSegments(param.redraw)
        }
        drawSegments(param.segments)
        param.prediction?.let { p ->
            vertexCount = 0
            val r = p.width / 2f
            addCircle(p.xs[0], p.ys[0], r)
            for (i in 1 until p.xs.size) {
                addQuad(p.xs[i - 1], p.ys[i - 1], p.xs[i], p.ys[i], r)
                addCircle(p.xs[i], p.ys[i], r)
            }
            drawTriangles(p.color)
        }
        if (FrontBufferDamage.enabled && isIdentity(transform)) {
            FrontBufferDamage.bounds(param, bufferInfo.width, bufferInfo.height)?.let { r ->
                // The GL buffer's row order vs view y is driver-dependent (see the ortho note above),
                // so also mark the vertically mirrored rect: still tiny, and correct either way.
                val mirrored = Rect(r.left, bufferInfo.height - r.bottom, r.right, bufferInfo.height - r.top)
                synchronized(damageLock) {
                    val region = pendingDamage ?: Region().also { pendingDamage = it }
                    region.union(r)
                    region.union(mirrored)
                }
            }
        }
        batcher.onRendered(param, SystemClock.uptimeMillis())
    }

    override fun onFrontBufferedLayerRenderComplete(
        frontBufferedLayerSurfaceControl: SurfaceControlCompat,
        transaction: SurfaceControlCompat.Transaction,
    ) {
        val damage = synchronized(damageLock) { pendingDamage.also { pendingDamage = null } } ?: return
        if (!FrontBufferDamage.enabled) return
        transaction.setDamageRegion(frontBufferedLayerSurfaceControl, damage)
        val b = damage.bounds
        perf.onFrontBufferDamage(b.width() * b.height())
    }

    private fun isIdentity(m: FloatArray): Boolean {
        for (i in 0 until 16) if (m[i] != (if (i % 5 == 0) 1f else 0f)) return false
        return true
    }

    /** As few draw calls as possible (one per colour run). */
    private fun drawSegments(segments: List<LiveSegment>) {
        if (segments.isEmpty()) return
        vertexCount = 0
        var color = segments[0].color
        for (seg in segments) {
            val patch = seg.patch
            if (patch != null) {
                // Keep drawing order: flush the ink so far, then the eraser patch on top.
                drawTriangles(color)
                vertexCount = 0
                drawPatch(seg, patch)
                continue
            }
            if (seg.color != color) {
                drawTriangles(color)
                vertexCount = 0
                color = seg.color
            }
            tessellate(seg)
        }
        drawTriangles(color)
    }

    private fun tessellate(seg: LiveSegment) {
        val r = seg.width / 2f
        if (seg.isDot) {
            addCircle(seg.sx, seg.sy, r)
            return
        }
        // Tessellate the quadratic Bezier into short straight pieces.
        var px = seg.sx
        var py = seg.sy
        addCircle(px, py, r)
        for (i in 1..CURVE_STEPS) {
            val t = i.toFloat() / CURVE_STEPS
            val u = 1f - t
            val x = u * u * seg.sx + 2f * u * t * seg.cx + t * t * seg.ex
            val y = u * u * seg.sy + 2f * u * t * seg.cy + t * t * seg.ey
            addQuad(px, py, x, y, r)
            addCircle(x, y, r)
            px = x
            py = y
        }
    }

    override fun onDrawMultiBufferedLayer(
        eglManager: EGLManager,
        width: Int,
        height: Int,
        bufferInfo: BufferInfo,
        transform: FloatArray,
        params: Collection<LiveBatch>,
    ) {
        // Committed ink lives in InkCanvasView underneath; keep this layer transparent.
        GLES20.glViewport(0, 0, bufferInfo.width, bufferInfo.height)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }

    // ---- geometry helpers (render thread)
    private fun addQuad(x0: Float, y0: Float, x1: Float, y1: Float, r: Float) {
        val len = hypot(x1 - x0, y1 - y0)
        if (len < 1e-3f) return
        val nx = -(y1 - y0) / len * r
        val ny = (x1 - x0) / len * r
        addTri(x0 + nx, y0 + ny, x0 - nx, y0 - ny, x1 + nx, y1 + ny)
        addTri(x1 + nx, y1 + ny, x0 - nx, y0 - ny, x1 - nx, y1 - ny)
    }

    private fun addCircle(cx: Float, cy: Float, r: Float) {
        if (r < 0.75f) return // sub-pixel joins add nothing
        var prevX = cx + r
        var prevY = cy
        for (i in 1..CIRCLE_SEGMENTS) {
            val a = (2.0 * Math.PI * i / CIRCLE_SEGMENTS)
            val x = cx + r * cos(a).toFloat()
            val y = cy + r * sin(a).toFloat()
            addTri(cx, cy, prevX, prevY, x, y)
            prevX = x
            prevY = y
        }
    }

    private fun addTri(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float) {
        if ((vertexCount + 3) * 2 > vertices.size) {
            vertices = vertices.copyOf(vertices.size * 2)
            vertexBuffer = allocate(vertices.size)
        }
        var o = vertexCount * 2
        vertices[o++] = ax; vertices[o++] = ay
        vertices[o++] = bx; vertices[o++] = by
        vertices[o++] = cx; vertices[o] = cy
        vertexCount += 3
    }

    private fun drawTriangles(color: Int) {
        if (vertexCount == 0) return
        vertexBuffer.clear()
        vertexBuffer.put(vertices, 0, vertexCount * 2)
        vertexBuffer.position(0)
        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glUniform4f(
            uColor,
            ((color shr 16) and 0xFF) / 255f,
            ((color shr 8) and 0xFF) / 255f,
            (color and 0xFF) / 255f,
            ((color ushr 24) and 0xFF) / 255f,
        )
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, vertexCount)
        GLES20.glDisableVertexAttribArray(aPos)
    }

    /** Eraser result: the changed canvas pixels (others transparent), as a textured quad. */
    private fun drawPatch(seg: LiveSegment, bitmap: Bitmap) {
        ensureTextureProgram()
        val l = seg.sx; val t = seg.sy; val r = seg.ex; val b = seg.ey
        // x, y, u, v — bitmap row 0 is the rect's top edge (view coords, same space as the ink).
        val quad = floatArrayOf(
            l, t, 0f, 0f, r, t, 1f, 0f, l, b, 0f, 1f,
            r, t, 1f, 0f, r, b, 1f, 1f, l, b, 0f, 1f,
        )
        patchBuffer.clear()
        patchBuffer.put(quad)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        GLES20.glUseProgram(texProgram)
        GLES20.glUniformMatrix4fv(texMvp, 1, false, mvp, 0)
        GLES20.glUniform1i(texSampler, 0)
        patchBuffer.position(0)
        GLES20.glEnableVertexAttribArray(texPos)
        GLES20.glVertexAttribPointer(texPos, 2, GLES20.GL_FLOAT, false, 16, patchBuffer)
        patchBuffer.position(2)
        GLES20.glEnableVertexAttribArray(texUv)
        GLES20.glVertexAttribPointer(texUv, 2, GLES20.GL_FLOAT, false, 16, patchBuffer)
        // Unchanged pixels are transparent: blend (premultiplied) so they leave the layer as is.
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisableVertexAttribArray(texPos)
        GLES20.glDisableVertexAttribArray(texUv)
    }

    private fun ensureTextureProgram() {
        if (texProgram != 0) return
        val vs = compile(GLES20.GL_VERTEX_SHADER, TEX_VERTEX_SHADER)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, TEX_FRAGMENT_SHADER)
        texProgram = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
        }
        texPos = GLES20.glGetAttribLocation(texProgram, "aPos")
        texUv = GLES20.glGetAttribLocation(texProgram, "aUv")
        texMvp = GLES20.glGetUniformLocation(texProgram, "uMvp")
        texSampler = GLES20.glGetUniformLocation(texProgram, "uTex")
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        texture = ids[0]
    }

    private fun ensureProgram() {
        if (program != 0) return
        val vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
        }
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        uMvp = GLES20.glGetUniformLocation(program, "uMvp")
        uColor = GLES20.glGetUniformLocation(program, "uColor")
    }

    private fun compile(type: Int, src: String): Int = GLES20.glCreateShader(type).also {
        GLES20.glShaderSource(it, src)
        GLES20.glCompileShader(it)
    }

    private companion object {
        const val CURVE_STEPS = 4
        const val CIRCLE_SEGMENTS = 10

        const val VERTEX_SHADER = """
            uniform mat4 uMvp;
            attribute vec2 aPos;
            void main() { gl_Position = uMvp * vec4(aPos, 0.0, 1.0); }
        """
        const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform vec4 uColor;
            void main() { gl_FragColor = uColor; }
        """

        const val TEX_VERTEX_SHADER = """
            uniform mat4 uMvp;
            attribute vec2 aPos;
            attribute vec2 aUv;
            varying vec2 vUv;
            void main() { vUv = aUv; gl_Position = uMvp * vec4(aPos, 0.0, 1.0); }
        """
        const val TEX_FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTex;
            varying vec2 vUv;
            void main() { gl_FragColor = texture2D(uTex, vUv); }
        """

        fun allocate(floats: Int): FloatBuffer =
            ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }
}
