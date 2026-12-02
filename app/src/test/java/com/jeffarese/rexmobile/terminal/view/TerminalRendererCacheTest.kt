package com.jeffarese.rexmobile.terminal.view

import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.graphics.Typeface
import android.hardware.HardwareBuffer
import android.media.ImageReader
import com.jeffarese.rexmobile.terminal.emulator.TextStyle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.ceil

/**
 * On a hardware canvas the renderer keeps each row's display list from one frame to the next. Whatever changed, a
 * frame drawn with the display lists kept must look exactly like one drawn afresh, through Android's own renderer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TerminalRendererCacheTest {
    private val columns = 30
    private val rows = 8
    private lateinit var term: TestSession
    private lateinit var renderer: TerminalRenderer
    private var lineHeight = 0
    private var width = 0
    private var height = 0
    /** One for the whole test, as a window has one for all its frames. */
    private lateinit var hardware: HardwareRenderer
    private lateinit var root: RenderNode

    private fun renderer() = TerminalRenderer(28, Typeface.MONOSPACE)

    @Before
    fun setUp() {
        term = TestSession(columns, rows)
        renderer = renderer()
        lineHeight = renderer.fontLineSpacing
        width = ceil(columns * renderer.fontWidth).toInt() + 2
        // Room for the part of one more row that shows between rows.
        height = (rows + 2) * lineHeight
        hardware = HardwareRenderer()
        root = RenderNode("frame")
        root.setPosition(0, 0, 2 * width + GAP, height)
        term.printLines(0, 40)
        term.print(STYLED)
    }

    @After
    fun tearDown() {
        hardware.destroy()
    }

    @Test
    fun aFrameDrawnFromKeptDisplayListsLooksLikeOneDrawnAfresh() {
        expectSame("the first frame")
        expectSame("a frame where nothing changed")
        // As when the app goes to the background: the window lets go of every display list it drew.
        hardware.clearContent()
        expectSame("a frame after the window let go of its display lists")
        renderer.dropRows()
        expectSame("a frame after the view let go of its rows, as a hidden one does")
        term.print("$E[3;1H✻")
        expectSame("a spinner turned")
        term.print("$E[5;10H")
        expectSame("the cursor moved")
        term.print("$E[?25l")
        expectSame("the cursor hidden")
        term.print("$E[?25h")
        expectSame("the cursor shown again")
        term.emulator.setCursorBlinkingEnabled(true)
        term.emulator.setCursorBlinkState(false)
        expectSame("the cursor blinked off")
        term.emulator.setCursorBlinkState(true)
        expectSame("the cursor blinked on")
        term.print("$E[6 q")
        expectSame("a bar cursor")
        term.print("$E[4 q")
        expectSame("an underline cursor")
        expectSame("a selection", selection = intArrayOf(1, 3, 4, 12))
        expectSame("the selection grown", selection = intArrayOf(1, 4, 4, 2))
        expectSame("the selection gone")
        term.print("$E[?5h")
        expectSame("reverse video")
        term.print("$E[?5l")
        expectSame("reverse video off")
        val palette = term.emulator.mColors.mCurrentColors
        palette[1] = 0xff00c000.toInt()
        expectSame("a color changed in place, as a theme changes it")
        palette[TextStyle.COLOR_INDEX_FOREGROUND] = 0xffffd700.toInt()
        expectSame("the foreground changed")
        term.printLines(100, 3)
        expectSame("output scrolled the screen")
        expectSame("history, between rows", top = -5, offset = lineHeight / 3)
        expectSame("history, scrolled on", top = -7, offset = 2 * lineHeight / 3)
        expectSame("back at the bottom")
        term.print("$E[?1049h$E[H$E[2J$E[7m top bar $E[0m\r\nfull screen")
        expectSame("the alternate screen")
        term.print("$E[?1049l")
        expectSame("the main screen again")
    }

    /** The test above means something only because display lists are kept: a row is drawn again only when its version changes. */
    @Test
    fun aRowKeepsItsDisplayListWhileItsVersionStays() {
        expectSame("the first frame")
        val row = term.emulator.screen.allocateFullLineIfNecessary(0)
        val version = row.version
        row.mText[0] = if (row.mText[0] == 'X') 'Y' else 'X'
        assertEquals(version, row.version)
        val (kept, afresh) = frame()
        assertFalse("a row changed behind its version's back was drawn again", kept.contentEquals(afresh))
    }

    private fun expectSame(what: String, top: Int = 0, offset: Int = 0, selection: IntArray = NO_SELECTION) {
        val (kept, afresh) = frame(top, offset, selection)
        assertTrue("$what: nothing drawn", kept.toSet().size > 2)
        assertTrue("$what: differs from a frame drawn afresh", kept.contentEquals(afresh))
    }

    /**
     * One frame through Android's hardware renderer, as the view's are: the test's renderer on the left, with the display
     * lists it kept, and a new one on the right. Both are in every frame, as a view's rows are: a display list that
     * leaves the frame is let go. Each comes back as RGBA bytes.
     */
    private fun frame(top: Int = 0, offset: Int = 0, selection: IntArray = NO_SELECTION): Pair<ByteArray, ByteArray> {
        val canvas = root.beginRecording()
        try {
            for ((i, r) in listOf(renderer, renderer()).withIndex()) {
                canvas.save()
                canvas.translate((i * (width + GAP)).toFloat(), 0f)
                canvas.clipRect(0, 0, width, height)
                canvas.drawColor(term.emulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND])
                r.render(term.emulator, canvas, top, offset, selection[0], selection[1], selection[2], selection[3])
                canvas.restore()
            }
        } finally {
            root.endRecording()
        }
        // Each frame to a surface of its own, read back once drawn.
        ImageReader.newInstance(2 * width + GAP, height, PixelFormat.RGBA_8888, 1, HardwareBuffer.USAGE_CPU_READ_OFTEN).use { reader ->
            hardware.setSurface(reader.surface)
            hardware.setContentRoot(root)
            hardware.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            reader.acquireNextImage().use { image ->
                val plane = image.planes[0]
                val buffer = plane.buffer
                fun half(left: Int) = ByteArray(width * height * 4).also { pixels ->
                    for (y in 0 until height) {
                        buffer.position(y * plane.rowStride + left * 4)
                        buffer.get(pixels, y * width * 4, width * 4)
                    }
                }
                return half(0) to half(width + GAP)
            }
        }
    }

    private companion object {
        val NO_SELECTION = intArrayOf(-1, -1, -1, -1)
        /** Between the two renderers' frames, for what a row draws past its last column. */
        const val GAP = 16
        const val E = "\u001b"
        /** Every style a row can draw differently: colors, attributes, wide and combined characters. */
        const val STYLED = "$E[41mred$E[0m $E[1mbold$E[0m $E[3mitalic$E[0m $E[4munder$E[0m\r\n" +
            "$E[4:3mcurly$E[0m $E[9mstruck$E[0m $E[7minverse$E[0m $E[2mdim$E[0m\r\n" +
            "$E[38;5;174m⏺$E[0m 漢字 🙂 ─── ⎿ ● ✻ $E[53mover$E[0m\r\n"
    }
}
