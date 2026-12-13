/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import com.xqdk.chess.gamelogic.Piece
import kotlin.math.abs

/**
 * 逐格模板库（纯 JVM，可单测）：把"已确认的一帧"学成模板，之后每帧只做
 * 90 次小图比对（个位数 ms），替代全盘 Swin 分类。
 *
 * 模板分两类：
 * - **棋子模板**（按兵种，最多 [MAX_VARIANTS] 个变体）：用中心 12×12 描述子，
 *   避开选中环/上一步标记；同一兵种不同皮肤/高亮/吃子动画状态会各自成变体。
 * - **空格背景模板**（逐格）：棋盘底色、格线、河界字形都是固定的，空格只用
 *   它自己的背景模板比对，比"全局空模板"可靠得多。
 *
 * 判读规则（宁缺毋滥）：每个格子只有"明显胜出"才给结论——最佳相似度低于
 * [MIN_SCORE]、与次佳差距不足 [MARGIN]、或棋子与空格都够像时一律标记
 * uncertain，整帧回退到模型路径。模板匹配只是快路径，正确性由模型兜底。
 *
 * 【线程】识别 worker 线程独占（与 [OnnxBoardRecognizer] 同制式）。
 */
class FastCellTemplateBank {

    companion object {
        /** 每兵种保留的变体数（普通/选中/上一步/不同皮肤） */
        private const val MAX_VARIANTS = 3

        /** 逐格判读的最低相似度（NCC 减颜色罚分） */
        private const val MIN_SCORE = 0.80f

        /** 最佳与次佳的最小差距：不足视为不确定 */
        private const val MARGIN = 0.04f

        /** 红度差容差：同一棋子在抗锯齿/渲染抖动下也会有几个单位的漂移 */
        private const val COLOR_TOL = 12f

        /** 红度差超过容差后的罚分标度（红/黑阵营差约 80~150 → 足够压到阈值下） */
        private const val COLOR_SCALE = 200f

        /** 颜色罚分上限：别让颜色完全吃掉形状分（避免光照偏色时全军覆没） */
        private const val COLOR_MAX_PENALTY = 0.45f

        /** 无背景模板时的空格墨迹上限（只剩格线） */
        private const val EMPTY_INK_MAX = 0.06f

        /** 变体去重：与已有变体相似度高于此值视为同一外观 */
        private const val VARIANT_DEDUP = 0.995f

        private const val NEG = -2f
    }

    /** 单帧模板匹配结果 */
    class Match(
        /** 屏幕 raw 布局 [gy][gx]（warp 空间，gy=0 为俯视图顶部） */
        val raw: Array<IntArray>,
        val avgScore: Double,
        val pieceCount: Int,
        /** 无法判读的格子数：>0 表示整帧不可信，调用方须回退模型 */
        val uncertainCells: Int,
    )

    private val pieceCore = Array(Piece.BZU + 1) { Array(MAX_VARIANTS) { FloatArray(CellFeatureExtractor.CORE * CellFeatureExtractor.CORE) } }
    private val pieceRed = Array(Piece.BZU + 1) { FloatArray(MAX_VARIANTS) }
    private val pieceCoreMean = Array(Piece.BZU + 1) { FloatArray(MAX_VARIANTS) }
    private val pieceCoreFlat = Array(Piece.BZU + 1) { BooleanArray(MAX_VARIANTS) }
    private val pieceCount = IntArray(Piece.BZU + 1)
    private val pieceCursor = IntArray(Piece.BZU + 1)

    private val bgCore = Array(FastCellSampler.CELLS) { FloatArray(CellFeatureExtractor.CORE * CellFeatureExtractor.CORE) }
    private val bgRed = FloatArray(FastCellSampler.CELLS)
    private val bgMean = FloatArray(FastCellSampler.CELLS)
    private val bgFlat = BooleanArray(FastCellSampler.CELLS)
    private val bgKnown = BooleanArray(FastCellSampler.CELLS)

    /** 模板库是否可用（至少学到过一个兵种） */
    var active = false
        private set

    /** 丢掉全部模板（几何变化/换引擎/识别自愈时调用） */
    fun clear() {
        active = false
        pieceCount.fill(0)
        pieceCursor.fill(0)
        bgKnown.fill(false)
    }

    /**
     * 用"已确认的棋盘 + 同一帧的逐格特征"学习模板。
     *
     * 空格 → 更新该格背景模板（棋盘底色本身不变，逐格学习最稳）；
     * 棋子 → 追加兵种变体（与已有变体太像则跳过，最多 [MAX_VARIANTS] 个轮转）。
     */
    fun learn(board: Array<IntArray>, features: Array<CellFeature>) {
        for (row in 0 until 10) {
            for (col in 0 until 9) {
                val cell = row * 9 + col
                val f = features[cell]
                val piece = board[row][col]
                if (piece == Piece.EMPTY) {
                    f.coreAll.copyInto(bgCore[cell])
                    bgRed[cell] = f.red
                    bgMean[cell] = f.coreAllMean
                    bgFlat[cell] = f.coreAllFlat
                    bgKnown[cell] = true
                } else if (piece in 1..Piece.BZU) {
                    addVariant(piece, f)
                }
            }
        }
        active = pieceCount.any { it > 0 }
    }

    private fun addVariant(piece: Int, f: CellFeature) {
        val count = pieceCount[piece]
        for (k in 0 until count) {
            val s = similarity(
                f.core, f.coreFlat, f.coreMean,
                pieceCore[piece][k], pieceCoreFlat[piece][k], pieceCoreMean[piece][k],
            )
            if (s >= VARIANT_DEDUP) return
        }
        val slot = if (count < MAX_VARIANTS) count else pieceCursor[piece]
        f.core.copyInto(pieceCore[piece][slot])
        pieceRed[piece][slot] = f.red
        pieceCoreMean[piece][slot] = f.coreMean
        pieceCoreFlat[piece][slot] = f.coreFlat
        if (count < MAX_VARIANTS) pieceCount[piece] = count + 1
        pieceCursor[piece] = (slot + 1) % MAX_VARIANTS
    }

    fun match(features: Array<CellFeature>): Match? {
        if (!active) return null
        val raw = Array(10) { IntArray(9) }
        var scoreSum = 0.0
        var pieces = 0
        var uncertain = 0
        for (row in 0 until 10) {
            for (col in 0 until 9) {
                val cell = row * 9 + col
                val f = features[cell]
                val known = bgKnown[cell]
                val bgScore = if (known) {
                    similarity(f.coreAll, f.coreAllFlat, f.coreAllMean,
                        bgCore[cell], bgFlat[cell], bgMean[cell]) -
                        colorPenalty(f.red, bgRed[cell])
                } else NEG
                val emptyByInk = !known && f.ink < EMPTY_INK_MAX

                var bestPiece = Piece.EMPTY
                var bestScore = NEG
                var secondScore = NEG
                for (piece in 1..Piece.BZU) {
                    val count = pieceCount[piece]
                    if (count == 0) continue
                    var score = NEG
                    for (k in 0 until count) {
                        val s = similarity(
                            f.core, f.coreFlat, f.coreMean,
                            pieceCore[piece][k], pieceCoreFlat[piece][k], pieceCoreMean[piece][k],
                        ) - colorPenalty(f.red, pieceRed[piece][k])
                        if (s > score) score = s
                    }
                    if (score > bestScore) {
                        secondScore = bestScore
                        bestScore = score
                        bestPiece = piece
                    } else if (score > secondScore) {
                        secondScore = score
                    }
                }

                val pieceConfident = bestScore >= MIN_SCORE && bestScore - secondScore >= MARGIN
                val emptyConfident = bgScore >= MIN_SCORE
                val chosenPiece: Int
                val chosenScore: Float
                when {
                    emptyByInk && !pieceConfident -> {
                        chosenPiece = Piece.EMPTY; chosenScore = 1f
                    }
                    emptyConfident && (!pieceConfident || bgScore >= bestScore + MARGIN) -> {
                        chosenPiece = Piece.EMPTY; chosenScore = bgScore
                    }
                    pieceConfident && (!emptyConfident || bestScore >= bgScore + MARGIN) -> {
                        chosenPiece = bestPiece; chosenScore = bestScore
                    }
                    else -> {
                        // 判不出来：整帧不可信，调用方回退模型；raw 内容不参与下游
                        chosenPiece = Piece.EMPTY; chosenScore = 0f
                        uncertain++
                    }
                }
                raw[row][col] = chosenPiece
                if (chosenPiece != Piece.EMPTY) pieces++
                scoreSum += chosenScore
            }
        }
        if (uncertain > 0) {
            return Match(raw, 0.0, pieces, uncertain)
        }
        return Match(raw, scoreSum / FastCellSampler.CELLS, pieces, 0)
    }

    /** 零均值单位范数描述子的相关性（归一化互相关） */
    private fun ncc(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    /**
     * 带平坦图处理的相似度：两格都平坦（纯色）时按亮度均值接近程度给分，
     * 一平一有纹理视为不像（平盘面没有格线，NCC 恒 0 会误判）；其余走 NCC。
     */
    private fun similarity(
        a: FloatArray, aFlat: Boolean, aMean: Float,
        b: FloatArray, bFlat: Boolean, bMean: Float,
    ): Float {
        if (aFlat || bFlat) {
            if (!aFlat || !bFlat) return 0f
            return (1f - abs(aMean - bMean) / 96f).coerceAtLeast(0f)
        }
        return ncc(a, b)
    }

    private fun colorPenalty(ra: Float, rb: Float): Float {
        val d = abs(ra - rb) - COLOR_TOL
        if (d <= 0f) return 0f
        return minOf(COLOR_MAX_PENALTY, d / COLOR_SCALE)
    }
}

/**
 * 快路径增量合理性（纯 JVM，可单测）：快路径只负责"同一局内的帧间跟踪"。
 * 象棋没有升变/易位，一步棋必然改变**恰好 2 格**（起点清空 + 终点落子；吃子时终点
 * 还换了子）或 0 格（局面未变），子数只减不增且一次最多少 1（吃子）。
 * 其余形态（单格凭空增减、三格以上跳变）都只可能是换局/角点漂移/误读，调用方回退模型。
 */
object FastBoardDelta {
    const val MOVE_CHANGED_CELLS = 2

    fun plausible(prev: Array<IntArray>?, raw: Array<IntArray>): Boolean {
        if (prev == null) return true
        if (prev.size != raw.size) return false
        var changed = 0
        var prevCount = 0
        var nowCount = 0
        for (row in raw.indices) {
            if (prev[row].size != raw[row].size) return false
            for (col in raw[row].indices) {
                val a = prev[row][col]
                val b = raw[row][col]
                if (a != Piece.EMPTY) prevCount++
                if (b != Piece.EMPTY) nowCount++
                if (a != b) changed++
            }
        }
        val lost = prevCount - nowCount
        return (changed == 0 || changed == MOVE_CHANGED_CELLS) && lost in 0..1
    }
}
