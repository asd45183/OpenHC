package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** 立体声麦克风采集混成单声道：左右取平均、单声道原样复制、范围检查。 */
class PcmDownmixTest {

    @Test
    fun stereoChannelsAreAveraged() {
        val input = shortArrayOf(100, 200, -300, -400, 32767, 32767)
        val mono = ShortArray(3)
        assertEquals(3, PcmDownmix.toMono(input, 3, 2, mono))
        assertContentEquals(shortArrayOf(150, -350, 32767), mono)
    }

    @Test
    fun monoIsCopiedAsIs() {
        val input = shortArrayOf(1000, -2000)
        val mono = ShortArray(2)
        assertEquals(2, PcmDownmix.toMono(input, 2, 1, mono))
        assertContentEquals(input, mono)
    }

    @Test
    fun extremeStereoValuesDoNotOverflow() {
        val input = shortArrayOf(-32768, -32768, 32767, 32767)
        val mono = ShortArray(2)
        PcmDownmix.toMono(input, 2, 2, mono)
        assertContentEquals(shortArrayOf(-32768, 32767), mono)
    }

    @Test
    fun rejectsInvalidArguments() {
        assertFailsWith<IllegalArgumentException> { PcmDownmix.toMono(ShortArray(4), 1, 3, ShortArray(1)) }
        assertFailsWith<IllegalArgumentException> { PcmDownmix.toMono(ShortArray(3), 2, 2, ShortArray(2)) }
        assertFailsWith<IllegalArgumentException> { PcmDownmix.toMono(ShortArray(4), 2, 1, ShortArray(1)) }
    }
}
