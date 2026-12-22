package com.hulicode.feature.agent.domain.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DangerousCommandDetectorTest {

    @Test
    fun detectsDangerousCommandsIncludingWrappers() {
        assertTrue(DangerousCommandDetector.containsDangerousCommand("rm -rf /"))
        assertTrue(DangerousCommandDetector.containsDangerousCommand("sudo rm -rf /"))
        assertTrue(DangerousCommandDetector.containsDangerousCommand("bash -c 'rm -rf /'"))
        assertTrue(DangerousCommandDetector.containsDangerousCommand("mkfs.ext4 /dev/block/sda"))
        assertTrue(DangerousCommandDetector.containsDangerousCommand("dd if=/dev/zero of=/dev/sda"))
        assertTrue(DangerousCommandDetector.containsDangerousCommand("chmod 777 /data/local"))
        assertTrue(DangerousCommandDetector.containsDangerousCommand("git reset --hard HEAD~1"))
        assertTrue(DangerousCommandDetector.containsDangerousCommand("find . -delete"))
    }

    @Test
    fun ignoresDangerousWordsInArgumentsAndOutput() {
        assertFalse(DangerousCommandDetector.containsDangerousCommand("grep \"rm -rf\" file"))
        assertFalse(DangerousCommandDetector.containsDangerousCommand("echo rm -rf /"))
        assertFalse(DangerousCommandDetector.containsDangerousCommand("rm file"))
        assertFalse(DangerousCommandDetector.containsDangerousCommand("ls -la"))
    }

    @Test
    fun rangesHighlightOnlyDangerousLines() {
        val text = "safe\n\$ rm -rf /\ncommand: git reset --hard\n"
        val ranges = DangerousCommandDetector.dangerousRanges(text)
        assertEquals(2, ranges.size)
        assertEquals("\$ rm -rf /", text.substring(ranges[0].first, ranges[0].last + 1))
        assertEquals(
            "command: git reset --hard",
            text.substring(ranges[1].first, ranges[1].last + 1)
        )
    }
}
