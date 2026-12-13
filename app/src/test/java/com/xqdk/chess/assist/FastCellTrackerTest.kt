/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import com.xqdk.chess.gamelogic.Piece
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 快速逐格模板路径的纯 JVM 单测：用合成棋盘（自绘木纹底、格线、按兵种区分的
 * 图案与红黑配色）验证「采样几何 → 特征 → 学模板 → 帧间判读」整条链路。
 *
 * 合成图覆盖不了真实皮肤的观感差异，但能确定性地验证：采样点确实落在各自的
 * 交点上、模板能跟踪走子/吃子、颜色不匹配与未知兵种一律拒绝（回退模型）。
 */
class FastCellTrackerTest {

    /** 合成棋盘渲染器：交点间距 100px，四角 (100,60)~(900,960) */
    private class SyntheticBoard(
        val width: Int = 1000,
        val height: Int = 1080,
    ) {
        val left = 100f
        val top = 60f
        val step = 100f

        val corners = floatArrayOf(
            left, top,
            left + 8 * step, top,
            left, top + 9 * step,
            left + 8 * step, top + 9 * step,
        )

        fun render(
            board: Array<IntArray>,
            forceRedAt: Pair<Int, Int>? = null,
            rings: Set<Pair<Int, Int>> = emptySet(),
        ): IntArray {
            val px = IntArray(width * height) { WOOD }
            drawLines(px)
            for (row in 0 until 10) {
                for (col in 0 until 9) {
                    val piece = board[row][col]
                    if (piece == Piece.EMPTY) continue
                    val red = if (forceRedAt != null && forceRedAt.first == row && forceRedAt.second == col) {
                        true
                    } else Piece.isRed(piece)
                    drawPiece(px, x(col), y(row), red, piece)
                }
            }
            // 上一步标记环：多数对弈 App 在起点/终点画圈（半径约 0.4 格，落在中心窗口外）
            for ((row, col) in rings) drawRing(px, x(col), y(row), 40, MARK)
            return px
        }

        private fun drawRing(px: IntArray, cx: Int, cy: Int, radius: Int, color: Int) {
            var prevX = Int.MIN_VALUE
            var prevY = Int.MIN_VALUE
            for (deg in 0 until 3600) {
                val a = Math.toRadians(deg / 10.0)
                val x = cx + (radius * Math.cos(a)).toInt()
                val y = cy + (radius * Math.sin(a)).toInt()
                if (x == prevX && y == prevY) continue
                prevX = x
                prevY = y
                for (d in -1..1) set(px, x, y + d, color)
            }
        }

        fun x(col: Int): Int = (left + col * step).toInt()
        fun y(row: Int): Int = (top + row * step).toInt()

        private fun drawLines(px: IntArray) {
            for (row in 0 until 10) {
                drawHLine(px, y(row), x(0), x(8))
            }
            for (col in 0 until 9) {
                // 河界：纵线在 4~5 行之间断开
                drawVLine(px, x(col), y(0), y(4))
                drawVLine(px, x(col), y(5), y(9))
            }
            // 九宫斜线
            drawLine(px, x(3), y(0), x(5), y(2))
            drawLine(px, x(5), y(0), x(3), y(2))
            drawLine(px, x(3), y(7), x(5), y(9))
            drawLine(px, x(5), y(7), x(3), y(9))
        }

        private fun drawHLine(px: IntArray, y: Int, x0: Int, x1: Int) {
            for (x in x0..x1) set(px, x, y, LINE)
        }

        private fun drawVLine(px: IntArray, x: Int, y0: Int, y1: Int) {
            for (y in y0..y1) set(px, x, y, LINE)
        }

        private fun drawLine(px: IntArray, x0: Int, y0: Int, x1: Int, y1: Int) {
            val steps = maxOf(kotlin.math.abs(x1 - x0), kotlin.math.abs(y1 - y0))
            for (i in 0..steps) {
                val t = i.toFloat() / steps
                set(px, (x0 + (x1 - x0) * t).toInt(), (y0 + (y1 - y0) * t).toInt(), LINE)
            }
        }

        private fun drawPiece(px: IntArray, cx: Int, cy: Int, red: Boolean, id: Int) {
            val ink = if (red) RED else BLACK
            val r = 44
            val inner = r - 3
            for (dy in -r..r) {
                for (dx in -r..r) {
                    val d2 = dx * dx + dy * dy
                    if (d2 <= r * r) {
                        val color = if (d2 >= inner * inner) ink else FACE
                        set(px, cx + dx, cy + dy, color)
                    }
                }
            }
            // 兵种图案：7×7 位掩码，按棋子常量散列——同兵种稳定、不同兵种不同
            var bits = (id * -1640531527) xor (id shl 13) xor (id * 7919)
            for (gy in 0 until 7) {
                for (gx in 0 until 7) {
                    val on = (bits and 1) == 1
                    bits = bits ushr 1
                    if (!on) continue
                    val bx = cx - 21 + gx * 7
                    val by = cy - 21 + gy * 7
                    for (yy in 0 until 6) for (xx in 0 until 6) set(px, bx + xx, by + yy, ink)
                }
            }
        }

        private fun set(px: IntArray, x: Int, y: Int, color: Int) {
            if (x < 0 || y < 0 || x >= width || y >= height) return
            px[y * width + x] = color
        }
    }

    private val boardRenderer = SyntheticBoard()

    private fun features(frame: FastCellSampler, argb: IntArray): Array<CellFeature> {
        val patch = IntArray(FastCellSampler.CELLS * FastCellSampler.PATCH_PIXELS)
        frame.sample(argb, patch)
        val out = Array(FastCellSampler.CELLS) { CellFeature() }
        var offset = 0
        for (i in 0 until FastCellSampler.CELLS) {
            CellFeatureExtractor.extract(patch, offset, out[i])
            offset += FastCellSampler.PATCH_PIXELS
        }
        return out
    }

    private fun sampler() = FastCellSampler(
        boardRenderer.width, boardRenderer.height, boardRenderer.corners)
    @Test
    fun `sampler maps every cell to its own intersection`() {
        // 每格中心画一块独立纯色，采样后中心区域颜色必须与格位一一对应（行优先）
        val argb = IntArray(boardRenderer.width * boardRenderer.height) { 0xFF000000.toInt() }
        for (row in 0 until 10) {
            for (col in 0 until 9) {
                val color = 0xFF000000.toInt() or ((row * 9 + col + 1) * 0x20305)
                val cx = boardRenderer.x(col)
                val cy = boardRenderer.y(row)
                for (dy in -20..20) {
                    for (dx in -20..20) {
                        argb[(cy + dy) * boardRenderer.width + cx + dx] = color
                    }
                }
            }
        }
        val sampler = sampler()
        val patch = IntArray(FastCellSampler.CELLS * FastCellSampler.PATCH_PIXELS)
        sampler.sample(argb, patch)
        for (row in 0 until 10) {
            for (col in 0 until 9) {
                val expected = 0xFF000000.toInt() or ((row * 9 + col + 1) * 0x20305)
                // 取格子中心 4×4 采样点（避开格边插值）
                val center = (row * 9 + col) * FastCellSampler.PATCH_PIXELS + 15 * FastCellSampler.PATCH + 15
                for (k in 0 until 4) {
                    assertEquals(
                        "cell($row,$col) center sample $k",
                        expected, patch[center + k * FastCellSampler.PATCH],
                    )
                }
            }
        }
    }

    @Test
    fun `templates track a quiet piece move`() {
        val start = AssistBoard.canonicalStart()
        val bank = FastCellTemplateBank()
        bank.learn(start, features(sampler(), boardRenderer.render(start)))
        assertTrue(bank.active)

        // 红炮 7,1 -> 7,4（中间格为空）
        val moved = AssistBoard.clone(start)
        moved[7][4] = moved[7][1]
        moved[7][1] = Piece.EMPTY
        val match = bank.match(features(sampler(), boardRenderer.render(moved)))
        assertNotNull(match)
        assertEquals(0, match!!.uncertainCells)
        assertTrue(AssistBoard.equal(moved, match.raw))
        assertEquals(32, match.pieceCount)
    }

    @Test
    fun `templates track a capture and piece count drops`() {
        // 红炮 7,1 打黑马 0,1：目标格换红炮、起点清空、黑马少一
        val start = AssistBoard.canonicalStart()
        val bank = FastCellTemplateBank()
        bank.learn(start, features(sampler(), boardRenderer.render(start)))

        val captured = AssistBoard.clone(start)
        captured[0][1] = Piece.WPAO
        captured[7][1] = Piece.EMPTY
        val match = bank.match(features(sampler(), boardRenderer.render(captured)))
        assertNotNull(match)
        assertEquals(0, match!!.uncertainCells)
        assertTrue(AssistBoard.equal(captured, match.raw))
        assertEquals(31, match.pieceCount)
    }

    @Test
    fun `unknown piece type forces fallback`() {
        // 学一个没有黑车（BJU）残局；画面出现黑车时没有模板可比 → 整帧不确定
        val board = AssistBoard.canonicalStart()
        for (row in 0 until 10) for (col in 0 until 9) {
            if (board[row][col] == Piece.BJU) board[row][col] = Piece.EMPTY
        }
        val bank = FastCellTemplateBank()
        bank.learn(board, features(sampler(), boardRenderer.render(board)))

        val withChariot = AssistBoard.clone(board)
        withChariot[0][0] = Piece.BJU
        val match = bank.match(features(sampler(), boardRenderer.render(withChariot)))
        assertNotNull(match)
        assertTrue(match!!.uncertainCells > 0)
    }

    @Test
    fun `color mismatch forces fallback`() {
        // 黑车位画成红车配色：形状能对上、颜色差太多 → 必须判不确定而不是瞎认
        val start = AssistBoard.canonicalStart()
        val bank = FastCellTemplateBank()
        bank.learn(start, features(sampler(), boardRenderer.render(start)))

        val recolored = boardRenderer.render(start, forceRedAt = 0 to 0)
        val match = bank.match(features(sampler(), recolored))
        assertNotNull(match)
        assertTrue(match!!.uncertainCells > 0)
    }

    @Test
    fun `last move marker rings do not break matching`() {
        // 真实对弈 App 会在上一步的起点/终点画标记圈（落在中心窗口之外）：
        // 快路径必须照常判读，否则每帧都会回退模型、感知延迟回到秒级
        val start = AssistBoard.canonicalStart()
        val bank = FastCellTemplateBank()
        bank.learn(start, features(sampler(), boardRenderer.render(start)))

        val moved = AssistBoard.clone(start)
        moved[7][4] = moved[7][1]
        moved[7][1] = Piece.EMPTY
        val marked = boardRenderer.render(moved, rings = setOf(7 to 1, 7 to 4))
        val match = bank.match(features(sampler(), marked))
        assertNotNull(match)
        assertEquals(0, match!!.uncertainCells)
        assertTrue(AssistBoard.equal(moved, match.raw))
        assertEquals(32, match.pieceCount)
    }

    @Test
    fun `delta rule accepts one move or one capture`() {
        val start = AssistBoard.canonicalStart()
        val moved = AssistBoard.clone(start)
        moved[7][4] = moved[7][1]
        moved[7][1] = Piece.EMPTY
        assertTrue(FastBoardDelta.plausible(start, moved))

        val captured = AssistBoard.clone(start)
        captured[0][1] = Piece.WPAO
        captured[7][1] = Piece.EMPTY
        assertTrue(FastBoardDelta.plausible(start, captured))

        // 首次识别没有基线：放行
        assertTrue(FastBoardDelta.plausible(null, start))
    }

    @Test
    fun `delta rule rejects multi cell jumps and piece growth`() {
        val start = AssistBoard.canonicalStart()
        // 多格变化（换局/误读形态）→ 拒绝
        val three = AssistBoard.clone(start)
        three[7][4] = three[7][1]
        three[7][1] = Piece.EMPTY
        three[6][0] = Piece.EMPTY
        three[6][2] = Piece.EMPTY
        assertFalse(FastBoardDelta.plausible(start, three))

        // 单格凭空多子 → 拒绝
        val more = AssistBoard.clone(start)
        more[5][4] = Piece.WJU
        assertFalse(FastBoardDelta.plausible(start, more))

        // 单格凭空少子（无落点）→ 拒绝
        val less = AssistBoard.clone(start)
        less[9][0] = Piece.EMPTY
        assertFalse(FastBoardDelta.plausible(start, less))

        // 两格同时清空（子数 -2，一步棋不可能）→ 拒绝
        val vanish = AssistBoard.clone(start)
        vanish[9][0] = Piece.EMPTY
        vanish[9][1] = Piece.EMPTY
        assertFalse(FastBoardDelta.plausible(start, vanish))
    }

    companion object {
        private val WOOD = 0xFFE6C27A.toInt()
        private val LINE = 0xFF6B4A1E.toInt()
        private val FACE = 0xFFF7EFDC.toInt()
        private val RED = 0xFFC02020.toInt()
        private val BLACK = 0xFF202020.toInt()
        private val MARK = 0xFF2080D0.toInt()
    }
}
