package com.highlightrecorder.buffer

/**
 * 一帧编码后的数据（视频 NAL 单元或 AAC 帧）。
 * [data] 为编码器输出的原始字节（不含 SPS/PPS 时由封装层另行处理）。
 * 编码器交出所有权后不得再修改 data;快照与时间戳重定基复用这些字节。
 * [durationUs] 为已知的采样时长,未知为 0,封装时用相邻 PTS/帧率补足末包时长。
 */
class EncodedPacket(
    val data: ByteArray,
    val ptsUs: Long,
    val isKeyFrame: Boolean = false,
    val durationUs: Long = 0L,
) {
    val size: Int get() = data.size
}
