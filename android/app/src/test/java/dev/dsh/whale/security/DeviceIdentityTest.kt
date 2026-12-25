package dev.dsh.whale.security

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class DeviceIdentityTest {
    @Test fun derSignatureBecomesRawP256() {
        val der = byteArrayOf(0x30, 0x45, 0x02, 0x21, 0x00) +
            ByteArray(31) { 1 } + byteArrayOf(0x02, 0x20) + ByteArray(32) { 2 }
        val raw = DeviceIdentity.derToRawP256(der)
        assertArrayEquals(ByteArray(32) { 1 } + ByteArray(32) { 2 }, raw)
    }
}
