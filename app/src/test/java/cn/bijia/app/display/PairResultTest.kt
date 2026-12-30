package cn.bijia.app.display

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyStoreException
import javax.net.ssl.SSLException

class PairResultTest {
    private val local=InetSocketAddress(InetAddress.getLoopbackAddress(),40001)

    @Test fun lostWindowDoesNotEvenCreateAnIdentityOrTryTheCode() {
        var used=false
        val result=performPairing("012345",{null},{used=true}) { _,_,_ -> used=true }
        assertEquals(PairResult.NoWindow,result)
        assertTrue(result.message.contains("保持弹窗打开"))
        assertFalse(used)
    }

    @Test fun setupFailuresRemainDistinctFromAnUnverifiedCode() {
        val blocked=performPairing("012345",{throw SecurityException()},{Unit}) { _,_,_ -> fail() }
        assertEquals(PairResult.DiscoveryBlocked,blocked)
        val identity=performPairing("012345",{local},{throw KeyStoreException()}) { _,_,_ -> fail() }
        assertEquals(PairResult.Identity,identity)
        val invalid=performPairing("12345",{fail();local},{Unit}) { _,_,_ -> fail() }
        assertEquals(PairResult.Failed,invalid)
    }

    @Test fun onlyCompletedExchangeSucceedsAndItsCodeBufferIsClearedInEveryCase() {
        for((issue,expected) in listOf(
            null to PairResult.Paired,
            SSLException("secret") to PairResult.Handshake,
            ConnectException("secret") to PairResult.Unreachable,
            IOException("secret") to PairResult.Exchange
        )) {
            var bytes:ByteArray?=null
            val result=performPairing("012345",{local},{Unit}) { address,_,buffer ->
                bytes=buffer
                assertEquals(local,address)
                assertEquals("012345",buffer.toString(Charsets.US_ASCII))
                if(issue!=null) throw issue
            }
            assertEquals(expected,result)
            assertArrayEquals(ByteArray(6),bytes)
            assertFalse(result.message.contains("secret") || result.message.contains("012345"))
        }
    }

    @Test fun unknownWorkerStatusIsNeverSuccess() {
        for(result in PairResult.entries) assertEquals(result,PairResult.fromWire(result.wire))
        assertEquals(PairResult.Failed,PairResult.fromWire(Int.MIN_VALUE))
    }

    @Test fun separatesTlsFailuresWithoutDisplayingPlatformMessages() {
        val marker="REDACT_THIS"
        fun handshake()=javax.net.ssl.SSLHandshakeException(marker)
        val failures=listOf(
            handshake().apply { initCause(java.security.InvalidKeyException(marker)) } to PairResult.Signing,
            handshake().apply { initCause(java.security.SignatureException(marker)) } to PairResult.Signing,
            IOException(handshake().apply { initCause(java.security.cert.CertificateException(marker)) }) to PairResult.Certificate,
            java.security.NoSuchAlgorithmException(marker) to PairResult.Provider,
            java.security.ProviderException(marker) to PairResult.Provider,
            handshake() to PairResult.Negotiation,
            SSLException(NoSuchMethodException(marker)) to PairResult.Session,
            javax.net.ssl.SSLProtocolException(marker) to PairResult.Protocol
        )
        for((failure,expected) in failures) {
            val result=exchangeFailure(failure)
            assertEquals(expected,result)
            assertFalse(result.message.contains(marker))
        }
    }
}
