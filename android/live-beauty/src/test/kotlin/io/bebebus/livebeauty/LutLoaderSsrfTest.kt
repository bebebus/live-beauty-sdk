package io.bebebus.livebeauty

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

class LutLoaderSsrfTest {

    @Test
    fun blocksNonCanonicalIpv4AndIpv6TransitionPrefixes() {
        val blockedUrls = listOf(
            "https://127.0.0.1/lut.png",
            "https://127.1/lut.png",
            "https://2130706433/lut.png",
            "https://0x7f000001/lut.png",
            "https://0x7f.0.0.1/lut.png",
            "https://0177.0.0.1/lut.png",
            "https://012.0.0.1/lut.png",
            "https://198.18.0.1/lut.png",
            "https://localhost./lut.png",
            "https://metadata.google.internal./lut.png",
            "https://[::1]/lut.png",
            "https://[::127.0.0.1]/lut.png",
            "https://[::ffff:127.0.0.1]/lut.png",
            "https://[::ffff:0:169.254.169.254]/lut.png",
            "https://[64:ff9b::169.254.169.254]/lut.png",
            "https://[64:ff9b:1::10.0.0.1]/lut.png",
            "https://[2002:7f00:0001::1]/lut.png",
            "https://[2001:0000:4136:e378:8000:63bf:3fff:fdd2]/lut.png",
            "https://[fec0::1]/lut.png",
            // v3.10.4 (#29): Malformed numeric hosts & IPv6 Zone IDs rejected locally without DNS lookup.
            "https://1.2.3.4.5/lut.png",
            "https://999.999.999.999/lut.png",
            "https://[fe80::1%25en0]/lut.png",
            "https://[::1%25lo0]/lut.png",
            "https://[not:a:valid:ipv6]/lut.png",
        )
        for (url in blockedUrls) {
            assertFalse("Expected SSRF URL to be blocked: $url", LutLoader.isSafeRemoteUrl(url))
        }
        assertFalse(LutLoader.isPublicAddress(InetAddress.getByName("64:ff9b::169.254.169.254")))
        assertFalse(LutLoader.isPublicAddress(InetAddress.getByName("2002:7f00:1::1")))
        assertFalse(LutLoader.isPublicAddress(InetAddress.getByName("198.18.0.1")))

        assertTrue(LutLoader.isSafeRemoteUrl("https://cdn.example.com/luts/natural.png"))
        assertTrue(LutLoader.isSafeRemoteUrl("https://8.8.8.8/luts/natural.png"))
        assertTrue(LutLoader.isSafeRemoteUrl("https://[2606:4700:4700::1111]/luts/natural.png"))
    }

    @Test
    fun sslSocketFactoryRejectsLoopbackSocketBeforeTlsHandshake() {
        val factory = LutLoader.PublicAddressSslSocketFactory()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val raw = Socket("127.0.0.1", server.localPort)
            try {
                factory.createSocket(raw, "example.com", server.localPort, true)
                fail("Expected IOException when wrapping loopback socket")
            } catch (_: IOException) {
                assertTrue(raw.isClosed)
            } finally {
                try { raw.close() } catch (_: Exception) {}
            }
        }
    }
}
