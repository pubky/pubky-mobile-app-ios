package app.pubky.rustadapter.testhooks

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509CRL
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/**
 * X.509 certificates and CRLs for the loopback TLS tests, made at run time: ECDSA P-256 keys from the platform, the DER
 * written here (Android has no public certificate builder, and this adds no dependency). Each run makes fresh ones
 * valid from an hour ago, so nothing committed can expire and break CI.
 */
internal class TestCa(commonName: String) {
    val keyPair: KeyPair = newKeyPair()
    private val name = Der.name(commonName)
    val certificate: X509Certificate = sign(
        keyPair,
        Der.tbsCertificate(
            issuer = name,
            subject = name,
            publicKey = keyPair.public.encoded,
            notBefore = Instant.now() - 1.hours,
            notAfter = Instant.now() + 1.days,
            extensions = listOf(
                Der.extension(BASIC_CONSTRAINTS, critical = true, Der.sequence(Der.boolean(true))),
                // keyCertSign and cRLSign.
                Der.extension(KEY_USAGE, critical = true, Der.bitString(byteArrayOf(0x06), unusedBits = 1)),
            ),
        ),
    ).let(::parseCertificate)

    /**
     * A TLS server certificate for [dnsNames] and [ipAddresses], issued by this CA. [crlUrl] and [caIssuersUrl] give
     * it the shape of a Let's Encrypt certificate since 2025: a CRL distribution point and a CA issuers URL, and no
     * OCSP responder.
     */
    fun issue(
        dnsNames: List<String>,
        ipAddresses: List<InetAddress> = emptyList(),
        validFrom: Duration = (-1).hours,
        validFor: Duration = 1.days,
        crlUrl: String? = null,
        caIssuersUrl: String? = null,
    ): Leaf {
        val leafKeys = newKeyPair()
        val altNames = dnsNames.map { Der.tlv(0x82, it.toByteArray(Charsets.US_ASCII)) } +
            ipAddresses.map { Der.tlv(0x87, it.address) }
        val extensions = buildList {
            add(Der.extension(BASIC_CONSTRAINTS, critical = true, Der.sequence()))
            // digitalSignature.
            add(Der.extension(KEY_USAGE, critical = true, Der.bitString(byteArrayOf(0x80.toByte()), unusedBits = 7)))
            add(Der.extension(EXTENDED_KEY_USAGE, critical = false, Der.sequence(Der.oid(SERVER_AUTH))))
            add(Der.extension(SUBJECT_ALT_NAME, critical = false, Der.sequence(*altNames.toTypedArray())))
            if (crlUrl != null) {
                // DistributionPoint { distributionPoint [0] { fullName [0] { uniformResourceIdentifier [6] } } }
                val uri = Der.tlv(0x86, crlUrl.toByteArray(Charsets.US_ASCII))
                add(Der.extension(CRL_DISTRIBUTION_POINTS, critical = false, Der.sequence(Der.sequence(Der.tlv(0xA0, Der.tlv(0xA0, uri))))))
            }
            if (caIssuersUrl != null) {
                val uri = Der.tlv(0x86, caIssuersUrl.toByteArray(Charsets.US_ASCII))
                add(Der.extension(AUTHORITY_INFO_ACCESS, critical = false, Der.sequence(Der.sequence(Der.oid(CA_ISSUERS), uri))))
            }
        }
        val certificate = sign(
            keyPair,
            Der.tbsCertificate(
                issuer = name,
                subject = Der.name(dnsNames.firstOrNull() ?: "loopback"),
                publicKey = leafKeys.public.encoded,
                notBefore = Instant.now() + validFrom,
                notAfter = Instant.now() + validFrom + validFor,
                extensions = extensions,
            ),
        ).let(::parseCertificate)
        return Leaf(leafKeys, listOf(certificate, this.certificate))
    }

    /** An empty CRL from this CA (nothing revoked), valid from an hour ago for a day. */
    fun emptyCrl(): X509CRL {
        val tbs = Der.sequence(
            Der.integer(BigInteger.ONE), // v2
            Der.sequence(Der.oid(ECDSA_WITH_SHA256)),
            name,
            Der.time(Instant.now() - 1.hours),
            Der.time(Instant.now() + 1.days),
            Der.tlv(0xA0, Der.sequence(Der.extension(CRL_NUMBER, critical = false, Der.integer(BigInteger.ONE)))),
        )
        return CertificateFactory.getInstance("X.509")
            .generateCRL(ByteArrayInputStream(sign(keyPair, tbs))) as X509CRL
    }

    /** A private key and its chain, leaf first, then the CA. */
    class Leaf(val keyPair: KeyPair, val chain: List<X509Certificate>)

    private companion object {
        const val BASIC_CONSTRAINTS = "2.5.29.19"
        const val KEY_USAGE = "2.5.29.15"
        const val EXTENDED_KEY_USAGE = "2.5.29.37"
        const val SUBJECT_ALT_NAME = "2.5.29.17"
        const val CRL_DISTRIBUTION_POINTS = "2.5.29.31"
        const val CRL_NUMBER = "2.5.29.20"
        const val AUTHORITY_INFO_ACCESS = "1.3.6.1.5.5.7.1.1"
        const val CA_ISSUERS = "1.3.6.1.5.5.7.48.2"
        const val SERVER_AUTH = "1.3.6.1.5.5.7.3.1"
        const val ECDSA_WITH_SHA256 = "1.2.840.10045.4.3.2"

        fun newKeyPair(): KeyPair =
            KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

        /** A signed structure: `SEQUENCE { tbs, ecdsa-with-SHA256, BIT STRING signature }`. */
        fun sign(signer: KeyPair, tbs: ByteArray): ByteArray {
            val signature = Signature.getInstance("SHA256withECDSA").run {
                initSign(signer.private)
                update(tbs)
                sign()
            }
            return Der.sequence(tbs, Der.sequence(Der.oid(ECDSA_WITH_SHA256)), Der.bitString(signature))
        }

        fun parseCertificate(der: ByteArray): X509Certificate =
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }
}

/** The few DER encodings the certificates above need (X.690). */
internal object Der {
    private val random = SecureRandom()
    private val utcTime = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)

    fun tlv(tag: Int, content: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(tag)
        if (content.size < 0x80) {
            write(content.size)
        } else {
            val length = BigInteger.valueOf(content.size.toLong()).toByteArray().dropWhile { it == 0.toByte() }
            write(0x80 or length.size)
            write(length.toByteArray())
        }
        write(content)
    }.toByteArray()

    fun sequence(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { all, part -> all + part })

    fun integer(value: BigInteger) = tlv(0x02, value.toByteArray())

    fun boolean(value: Boolean) = tlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0))

    fun bitString(bytes: ByteArray, unusedBits: Int = 0) = tlv(0x03, byteArrayOf(unusedBits.toByte()) + bytes)

    fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        val body = ByteArrayOutputStream()
        body.write((arcs[0] * 40 + arcs[1]).toInt())
        for (arc in arcs.drop(2)) {
            val groups = generateSequence(arc) { (it shr 7).takeIf { rest -> rest > 0 } }.map { (it and 0x7F).toInt() }
                .toList().reversed()
            groups.forEachIndexed { index, group -> body.write(if (index < groups.lastIndex) group or 0x80 else group) }
        }
        return tlv(0x06, body.toByteArray())
    }

    /** UTCTime, which RFC 5280 requires for every date before 2050. */
    fun time(instant: Instant) = tlv(0x17, utcTime.format(instant).toByteArray(Charsets.US_ASCII))

    /** `Name` with one common name, as a UTF8String. */
    fun name(commonName: String) =
        sequence(tlv(0x31, sequence(oid("2.5.4.3"), tlv(0x0C, commonName.toByteArray(Charsets.UTF_8)))))

    fun extension(oid: String, critical: Boolean, value: ByteArray) =
        if (critical) sequence(oid(oid), boolean(true), tlv(0x04, value)) else sequence(oid(oid), tlv(0x04, value))

    fun tbsCertificate(
        issuer: ByteArray,
        subject: ByteArray,
        publicKey: ByteArray,
        notBefore: Instant,
        notAfter: Instant,
        extensions: List<ByteArray>,
    ) = sequence(
        tlv(0xA0, integer(BigInteger.valueOf(2))), // v3
        integer(BigInteger(127, random) + BigInteger.ONE),
        sequence(oid("1.2.840.10045.4.3.2")),
        issuer,
        sequence(time(notBefore), time(notAfter)),
        subject,
        publicKey, // already a SubjectPublicKeyInfo
        tlv(0xA3, sequence(*extensions.toTypedArray())),
    )
}

private operator fun Instant.plus(duration: Duration): Instant = plusMillis(duration.inWholeMilliseconds)

private operator fun Instant.minus(duration: Duration): Instant = minusMillis(duration.inWholeMilliseconds)
