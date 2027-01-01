package io.github.gcbond.openhc.wifi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdbHelperTest {

    @Test
    fun rootHelperRunsThroughSu() {
        val command = "start:5745:/data/user/0/example/no_backup/group.json"
        val helper = AdbHelper("example.Main", "H", setOf(command), root = true)
        val line = helper.line("/data/app/example/base apk/base.apk", command)
        assertTrue(line.startsWith("su 0 sh -c "), line)
        assertTrue(line.contains("app_process /system/bin example.Main $command"), line)
        assertTrue(line.contains("CLASSPATH="), line)
    }

    @Test
    fun nonRootHelperDoesNotUseSu() {
        val helper = AdbHelper("example.Main", "H", setOf("start"))
        val line = helper.line("/data/app/example/base.apk", "start")
        assertTrue(line.startsWith("CLASSPATH="), line)
    }

    @Test
    fun parsesStatusLine() {
        val helper = AdbHelper("example.Main", "H", setOf("start"))
        assertEquals(AdbSwitchResult.DONE, helper.parse("noise\nH|DONE|iface\n"))
        assertEquals(AdbSwitchResult.DENIED, helper.parse("H|DENIED|not root"))
        assertEquals(AdbSwitchResult.FAILED, helper.parse("H|FAILED|no group"))
    }
}
