package dev.dsh.whale.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrimaryClosePolicyTest {
    @Test fun transportClosuresCanKeepAnAuthenticatedAlternatePath() {
        listOf(null, 1000, 1001, 1012, 1013, 4001, 4002).forEach {
            assertTrue("close $it should permit an alternate path", primaryCloseAllowsAlternatePath(it))
        }
    }

    @Test fun protocolAndPolicyClosuresAlwaysEndTheSession() {
        listOf(1002, 1003, 1007, 1008, 1009, 1010, 1011, 1015, 3000).forEach {
            assertFalse("close $it should end the session", primaryCloseAllowsAlternatePath(it))
        }
    }
}
