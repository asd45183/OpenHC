package io.github.gcbond.openhc.platform.media

/**
 * 把麦克风采集到的交错 PCM 混成单声道（纯逻辑，可在电脑上测）。
 *
 * 有的车机内置麦克风只声明立体声输入，[MicCapture] 会改用双声道采集，再在这里混成手机要的单声道。
 */
object PcmDownmix {
    /**
     * 把 [input] 里前 [frames] 帧（每帧 [channels] 个采样，交错）混成单声道，写进 [mono] 开头。
     * 单声道原样复制；双声道左右取平均。返回写出的帧数。
     */
    fun toMono(input: ShortArray, frames: Int, channels: Int, mono: ShortArray): Int {
        require(channels in 1..2) { "只支持单声道和双声道: $channels" }
        require(frames >= 0 && frames * channels <= input.size) { "帧数超出范围: $frames" }
        require(mono.size >= frames) { "单声道缓冲太小" }
        if (channels == 1) {
            System.arraycopy(input, 0, mono, 0, frames)
        } else {
            for (i in 0 until frames) {
                val left = input[i * 2].toInt()
                val right = input[i * 2 + 1].toInt()
                mono[i] = ((left + right) / 2).toShort()
            }
        }
        return frames
    }
}
