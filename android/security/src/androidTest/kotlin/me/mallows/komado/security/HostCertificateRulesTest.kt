package me.mallows.komado.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class HostCertificateRulesTest {
    private val key = generateKey()

    @Test fun acceptsAPinnedSelfSignedServerCertificate() {
        accept(certificate())
        accept(certificate(extensions = listOf(keyUsage(DIGITAL_SIGNATURE), extendedKeyUsage(SERVER_AUTH))))
        val day = TimeUnit.DAYS.toMillis(1)
        accept(certificate(notBefore = Date(System.currentTimeMillis() - 10 * day), notAfter = Date(System.currentTimeMillis() - day)))
    }

    @Test fun rejectsChainsThatAreNotASingleCertificate() {
        val host = certificate()
        val trust = HostCertificateTrustManager(fingerprint(host))
        for (chain in listOf(arrayOf(host, certificate(key = generateKey(), name = "CN=Other")), arrayOf(certificate(name = "CN=Other"), host), emptyArray())) {
            assertThrows(CertificateException::class.java) { trust.checkServerTrusted(chain, AUTH_TYPE) }
        }
        assertThrows(CertificateException::class.java) { trust.checkServerTrusted(null, AUTH_TYPE) }
        assertThrows(CertificateException::class.java) { trust.checkServerTrusted(arrayOf(host), " ") }
    }

    @Test fun rejectsPinnedCertificatesThatAreNotSelfSignedServerCertificates() {
        reject(certificate(extensions = listOf(caBasicConstraints())))
        reject(certificate(extensions = listOf(keyUsage(KEY_CERT_SIGN))))
        reject(certificate(extensions = listOf(extendedKeyUsage(CLIENT_AUTH))))
        reject(certificate(issuer = "CN=Another issuer"))
        reject(certificate(signer = generateKey()))
    }

    @Test fun rejectsClientCertificates() {
        val host = certificate()
        assertThrows(CertificateException::class.java) {
            HostCertificateTrustManager(fingerprint(host)).checkClientTrusted(arrayOf(host), AUTH_TYPE)
        }
    }

    private fun accept(certificate: X509Certificate) =
        HostCertificateTrustManager(fingerprint(certificate)).checkServerTrusted(arrayOf(certificate), AUTH_TYPE)

    private fun reject(certificate: X509Certificate) {
        assertThrows(CertificateException::class.java) { accept(certificate) }
    }

    private fun fingerprint(certificate: X509Certificate) = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)

    private fun certificate(
        key: KeyPair = this.key,
        name: String = "CN=Komado test",
        issuer: String = name,
        signer: KeyPair = key,
        notBefore: Date = Date(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)),
        notAfter: Date = Date(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1)),
        extensions: List<ByteArray> = emptyList(),
    ): X509Certificate {
        val algorithm = sequence(oid(ECDSA_WITH_SHA256))
        val fields = mutableListOf(
            element(0xa0, integer(BigInteger.valueOf(2))), integer(BigInteger.valueOf(System.nanoTime())), algorithm,
            name(issuer), sequence(time(notBefore), time(notAfter)), name(name), key.public.encoded,
        )
        if (extensions.isNotEmpty()) fields += element(0xa3, sequence(*extensions.toTypedArray()))
        val body = sequence(*fields.toTypedArray())
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(signer.private)
            update(body)
            sign()
        }
        val encoded = sequence(body, algorithm, bitString(signature))
        return CertificateFactory.getInstance("X.509").generateCertificate(encoded.inputStream()) as X509Certificate
    }

    private fun name(commonName: String) =
        sequence(set(sequence(oid("2.5.4.3"), element(0x0c, commonName.removePrefix("CN=").toByteArray()))))

    private fun time(date: Date) = element(0x17, SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(date).toByteArray())

    private fun extension(id: String, value: ByteArray, critical: Boolean = false): ByteArray =
        if (critical) sequence(oid(id), element(0x01, byteArrayOf(-1)), element(0x04, value))
        else sequence(oid(id), element(0x04, value))

    private fun caBasicConstraints() = extension("2.5.29.19", sequence(element(0x01, byteArrayOf(-1))), critical = true)

    private fun keyUsage(bits: Int) = extension("2.5.29.15", element(0x03, byteArrayOf(Integer.numberOfTrailingZeros(bits).toByte(), bits.toByte())), critical = true)

    private fun extendedKeyUsage(purpose: String) = extension("2.5.29.37", sequence(oid(purpose)))

    private fun sequence(vararg items: ByteArray) = element(0x30, items.fold(ByteArray(0)) { all, item -> all + item })

    private fun set(vararg items: ByteArray) = element(0x31, items.fold(ByteArray(0)) { all, item -> all + item })

    private fun integer(value: BigInteger) = element(0x02, value.toByteArray())

    private fun bitString(bytes: ByteArray) = element(0x03, byteArrayOf(0) + bytes)

    private fun oid(id: String): ByteArray {
        val parts = id.split('.').map(String::toLong)
        val out = ByteArrayOutputStream()
        out.write((parts[0] * 40 + parts[1]).toInt())
        for (part in parts.drop(2)) {
            val groups = generateSequence(part) { it shr 7 }.takeWhile { it > 0 }.map { (it and 0x7f).toInt() }.toList().ifEmpty { listOf(0) }
            groups.asReversed().forEachIndexed { index, group -> out.write(if (index < groups.size - 1) group or 0x80 else group) }
        }
        return element(0x06, out.toByteArray())
    }

    private fun element(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        if (content.size < 0x80) {
            out.write(content.size)
        } else {
            val length = BigInteger.valueOf(content.size.toLong()).toByteArray().dropWhile { it == 0.toByte() }
            out.write(0x80 or length.size)
            length.forEach { out.write(it.toInt()) }
        }
        out.write(content)
        return out.toByteArray()
    }

    private companion object {
        const val AUTH_TYPE = "ECDHE_ECDSA"
        const val ECDSA_WITH_SHA256 = "1.2.840.10045.4.3.2"
        const val SERVER_AUTH = "1.3.6.1.5.5.7.3.1"
        const val CLIENT_AUTH = "1.3.6.1.5.5.7.3.2"
        // KeyUsageのBIT STRINGは先頭ビットがdigitalSignatureになる。
        const val DIGITAL_SIGNATURE = 0x80
        const val KEY_CERT_SIGN = 0x04

        fun generateKey(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    }
}
