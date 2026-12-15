package me.mallows.komado

import me.mallows.komado.network.DeviceAuthenticationRejected
import me.mallows.komado.network.HostSessionInactiveException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

class ConnectionFailureTest {
    @Test fun preservesCertificateRejectionAcrossSavedAndDiscoveredAddresses() {
        val certificate = SSLHandshakeException("handshake").apply { initCause(CertificateException()) }
        val transport = SocketTimeoutException()
        val handshake = SSLHandshakeException("missing handshake")
        assertSame(transport, transport.preferredOver(null))
        assertSame(certificate, certificate.preferredOver(transport))
        assertSame(certificate, transport.preferredOver(certificate))
        assertSame(certificate, handshake.preferredOver(certificate))
        assertSame(certificate, certificate.preferredOver(handshake))
        assertSame(handshake, handshake.preferredOver(transport))
        assertSame(handshake, transport.preferredOver(handshake))
    }

    @Test fun classifiesConnectionLossWithoutRetryingUnexpectedRepliesOrRejectedIdentity() {
        val rejected = SSLHandshakeException("handshake").apply { initCause(CertificateException()) }
        assertTrue(rejected.isHostCertificateRejected())
        for (error in listOf(EOFException(), SocketException(), SocketTimeoutException(), UnknownHostException(), SSLException("closed"))) {
            assertTrue(error.isConnectionFailure())
            assertFalse(error.isHostCertificateRejected())
        }
        for (error in listOf(rejected, IOException("Unexpected message"), DeviceAuthenticationRejected(), HostSessionInactiveException())) {
            assertFalse(error.isConnectionFailure())
        }
    }
}
