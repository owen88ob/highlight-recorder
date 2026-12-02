package com.highlightrecorder.upload

/**
 * App 端转码档位阶梯(与服务端 ladder.ts 同规则:只降不升,生成顺序 480p→…→orig)。
 * 服务端不再转码后,由 App 依此决定产出哪些档,保证两端 label 集合一致。
 */
data class TranscodeTier(
    val label: String,
    /** 目标短边;orig 为 null(保持源分辨率) */
    val targetShortSide: Int?,
    /** 帧率上限;orig 为 null(保持源帧率) */
    val fpsCap: Int?,
    val crf: Int,
)

object TranscodeLadder {
    val MAX_SHORT_SIDES = listOf(480, 720, 1080, 1440, 2160)
    val MAX_FRAME_RATES = listOf(30, 60, 90, 120, 144, 165, 185)

    private val LADDER = listOf(
        TranscodeTier("480p", 480, 30, 25),
        TranscodeTier("720p", 720, 60, 23),
        TranscodeTier("1080p", 1080, 60, 21),
        TranscodeTier("2k", 1440, 60, 20),
        TranscodeTier("4k", 2160, 60, 20),
    )
    private val ORIG = TranscodeTier("orig", null, null, 18)

    /** 短边≥门槛才出档;orig 永远生成;maxShortSide/maxFps 只降不升。 */
    fun decideRenditions(
        width: Int,
        height: Int,
        maxShortSide: Int? = null,
        maxFps: Int? = null,
    ): List<TranscodeTier> {
        val sourceShort = minOf(width, height)
        val short = minOf(sourceShort, maxShortSide ?: Int.MAX_VALUE)
        val tiers = LADDER.filter { short >= (it.targetShortSide ?: 0) }
        val orig = ORIG.copy(targetShortSide = if (short < sourceShort) short else null)
        return (tiers + orig).map { t ->
            t.copy(fpsCap = if (maxFps == null) t.fpsCap else minOf(t.fpsCap ?: Int.MAX_VALUE, maxFps))
        }
    }

    /** 缩放后输出尺寸(保持宽高比,长边取偶)。 */
    fun scaledSize(srcW: Int, srcH: Int, tier: TranscodeTier): Pair<Int, Int> {
        if (tier.targetShortSide == null) return srcW to srcH
        val landscape = srcW >= srcH
        val scale = tier.targetShortSide.toDouble() / minOf(srcW, srcH)
        val even = { n: Int -> maxOf(2, Math.round(n / 2.0).toInt() * 2) }
        return if (landscape) even((srcW * scale).toInt()) to tier.targetShortSide
        else tier.targetShortSide to even((srcH * scale).toInt())
    }

    fun cappedFps(sourceFps: Double, tier: TranscodeTier): Int {
        val cap = tier.fpsCap ?: return Math.round(sourceFps).toInt().coerceAtLeast(1)
        return minOf(sourceFps, cap.toDouble()).let { Math.round(it).toInt().coerceAtLeast(1) }
    }
}
