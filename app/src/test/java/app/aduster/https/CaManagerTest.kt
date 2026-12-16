package app.aduster.https

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyStoreException

/** The certificate: the trust check, what it is remembered for, and its files. */
class CaManagerTest {
    /**
     * An error reading the store keeps the last known answer: read as "not trusted", it would
     * stop HTTPS filtering until the next check, up to 30 minutes.
     */
    @Test
    fun storeErrorKeepsTheLastKnownState() {
        val busy: () -> Boolean = { throw KeyStoreException("store busy") }
        assertTrue(CaManager.trustState("AA:01") { true })
        assertTrue("an error after trusted", CaManager.trustState("AA:01", busy))
        assertFalse(CaManager.trustState("AA:01") { false })
        assertFalse("an error after not trusted", CaManager.trustState("AA:01", busy))
    }

    /** A remembered "trusted" is not carried over to a new certificate when the store fails to answer for it. */
    @Test
    fun aStoreErrorForANewCertificateIsNotTrusted() {
        val busy: () -> Boolean = { throw KeyStoreException("store busy") }
        assertTrue(CaManager.trustState("AA:01") { true })
        assertFalse("a new certificate", CaManager.trustState("BB:02", busy))
        assertTrue("the old one again", CaManager.trustState("AA:01", busy))
        assertFalse("nothing known for a certificate never read", CaManager.trustState("CC:03", busy))
    }

    /** A trust store stand-in: user certificates by alias. */
    private class FakeStore(val certs: MutableMap<String, ByteArray> = linkedMapOf()) : CaManager.CertStore {
        var lookups = 0
        override fun userAliases() = certs.keys.asSequence()
        override fun certAt(alias: String): ByteArray? {
            lookups++
            return certs[alias]
        }
    }

    /**
     * The cheap re-check looks at the alias found last time, but only for the certificate it was
     * found for: a new certificate (the old one removed, the new one at another alias), or the
     * same one under a new alias, is looked for in the whole store before it is called missing.
     */
    @Test
    fun theCheapRecheckScansWhenItsAliasDoesNotHoldOurCertificate() {
        val one = "certificate one".encodeToByteArray()
        val two = "certificate two".encodeToByteArray()
        val store = FakeStore(linkedMapOf("user:h.0" to one))
        assertTrue(CaManager.installed(one, full = true, store))
        assertTrue("alias still holds it", CaManager.installed(one, full = false, store))

        // The old certificate is removed and a new one installed: alias .0 is gone, .1 holds ours.
        store.certs.clear()
        store.certs["user:h.1"] = two
        assertTrue("a new certificate under another alias", CaManager.installed(two, full = false, store))
        // That alias is remembered: the next check looks at it alone.
        store.lookups = 0
        assertTrue(CaManager.installed(two, full = false, store))
        assertEquals(1, store.lookups)

        // The same certificate re-indexed under another alias.
        store.certs.clear()
        store.certs["user:h.0"] = "another".encodeToByteArray()
        store.certs["user:h.2"] = two
        assertTrue("moved to another alias", CaManager.installed(two, full = false, store))

        // Really removed: not installed, and the answer is that.
        store.certs.clear()
        assertFalse(CaManager.installed(two, full = false, store))
        store.certs["user:h.3"] = two
        assertTrue("installed again", CaManager.installed(two, full = false, store))
    }

    /** Two processes copying the same file at once each write their own temporary file; the result is whole. */
    @Test
    fun concurrentCopiesLeaveOneWholeFile() {
        val dir = java.nio.file.Files.createTempDirectory("copy-test").toFile()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            val f = java.io.File(dir, "res.json")
            val body = ByteArray(2_000_000) { (it % 251).toByte() }
            val jobs = (1..16).map { pool.submit { app.aduster.filters.FilterStore.copyWhole({ java.io.ByteArrayInputStream(body) }, f) } }
            jobs.forEach { it.get() }
            assertTrue(f.readBytes().contentEquals(body))
            assertEquals(listOf("res.json"), dir.list()!!.toList())
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }

    /**
     * A move that fails is an error unless the file there already holds the new bytes (a copy
     * that won the race): the old version's file left in place is not taken for the new one.
     */
    @Test
    fun aFailedMoveOverAnOldFileIsAnError() {
        val dir = java.nio.file.Files.createTempDirectory("copy-fail").toFile()
        try {
            val f = java.io.File(dir, "res.json")
            f.writeText("old")
            val refuse = { _: java.nio.file.Path, _: java.nio.file.Path -> throw java.io.IOException("refused") }
            val thrown = runCatching { app.aduster.filters.FilterStore.copyWhole({ "new".byteInputStream() }, f, refuse) }.exceptionOrNull()
            assertTrue("an old file kept silently", thrown is java.io.IOException)
            assertEquals("old", f.readText())
            f.writeText("new")
            app.aduster.filters.FilterStore.copyWhole({ "new".byteInputStream() }, f, refuse)
            assertEquals(listOf("res.json"), dir.list()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * A remembered "trusted" holds for the certificate it was read for: a new certificate (made
     * after the old key became unreadable, not installed yet) is looked up in the store again,
     * so page filtering never starts with a certificate the browsers do not trust.
     */
    @Test
    fun trustIsRememberedPerCertificate() {
        assertNull(CaManager.rememberedTrust(null, "AA:01"))
        assertEquals(true, CaManager.rememberedTrust("AA:01" to true, "AA:01"))
        assertEquals(false, CaManager.rememberedTrust("AA:01" to false, "AA:01"))
        assertNull("another certificate", CaManager.rememberedTrust("AA:01" to true, "BB:02"))
        assertNull("no certificate", CaManager.rememberedTrust("AA:01" to true, null))
    }

    /** A certificate whose key cannot be read, or whose key is not its own, offers a new one. */
    @Test
    fun aBrokenPairOffersANewCertificate() {
        assertFalse("nothing made yet", CaManager.needsNew(certExists = false, ca = null))
        assertTrue("the key cannot be read", CaManager.needsNew(certExists = true, ca = null))
        val cut = CaManager.Ca("a certificate cut off mid-write", "a key")
        assertTrue("a pair that does not match", CaManager.needsNew(certExists = true, ca = cut))
    }

    /**
     * A certificate and its own key are a pair, with or without the armour lines and with either
     * line ending; the same certificate with another key is not. Both are built here at run time.
     */
    @Test
    fun aCertificateMatchesOnlyItsOwnKey() {
        val gen = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }
        val own = gen.generateKeyPair()
        val other = gen.generateKeyPair()
        val cert = selfSigned(own)
        for (eol in listOf("\n", "\r\n")) {
            for (label in listOf(null, "CERTIFICATE")) {
                val certText = armoured(cert, label, eol)
                val keyText = armoured(own.private.encoded, label?.let { "PRIVATE KEY" }, eol)
                assertTrue("own key, eol ${eol.length}, label $label", CaManager.keyMatches(CaManager.Ca(certText, keyText)))
                assertFalse("own key", CaManager.needsNew(certExists = true, ca = CaManager.Ca(certText, keyText)))
            }
            val mismatched = CaManager.Ca(armoured(cert, null, eol), armoured(other.private.encoded, null, eol))
            assertFalse("another valid key", CaManager.keyMatches(mismatched))
            assertTrue("another valid key", CaManager.needsNew(certExists = true, ca = mismatched))
        }
    }

    /** [der] as Base64 in 64-character lines, between armour lines named [label] when there is one. */
    private fun armoured(der: ByteArray, label: String?, eol: String): String {
        val body = java.util.Base64.getEncoder().encodeToString(der).chunked(64)
        val dashes = "-".repeat(5)
        val lines = if (label == null) body else listOf("${dashes}BEGIN $label$dashes") + body + "${dashes}END $label$dashes"
        return lines.joinToString(eol, postfix = eol)
    }

    /** A minimal self-signed X.509 v3 certificate for [pair], signed with ECDSA and SHA-256. */
    private fun selfSigned(pair: java.security.KeyPair): ByteArray {
        val ecdsaSha256 = der(0x30, der(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)))
        val name = der(0x30, der(0x31, der(0x30, der(0x06, byteArrayOf(0x55, 0x04, 0x03)) + der(0x0C, "test".encodeToByteArray()))))
        val validity = der(0x30, der(0x17, "250101000000Z".encodeToByteArray()) + der(0x17, "350101000000Z".encodeToByteArray()))
        val tbs = der(
            0x30,
            der(0xA0, der(0x02, byteArrayOf(2))) + der(0x02, byteArrayOf(1)) + ecdsaSha256 + name + validity + name + pair.public.encoded,
        )
        val sig = java.security.Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(tbs); sign() }
        return der(0x30, tbs + ecdsaSha256 + der(0x03, byteArrayOf(0) + sig))
    }

    /** One DER element: [tag], its length, [body]. */
    private fun der(tag: Int, body: ByteArray): ByteArray {
        val n = body.size
        val len = when {
            n < 0x80 -> byteArrayOf(n.toByte())
            n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
            else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        }
        return byteArrayOf(tag.toByte()) + len + body
    }

    /** A file is replaced whole or not at all: a kill mid-write leaves the old one. */
    @Test
    fun filesAreReplacedWhole() {
        val dir = java.nio.file.Files.createTempDirectory("ca-test").toFile()
        try {
            val f = java.io.File(dir, "ca.pem")
            f.writeText("old")
            CaManager.writeWhole(f, "new".encodeToByteArray())
            assertEquals("new", f.readText())
            assertEquals(listOf("ca.pem"), dir.list()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    /** The whole SHA-256, as Android's certificate details show it, so the two can be compared. */
    @Test
    fun fingerprintIsTheWholeSha256() {
        val f = CaManager.fingerprintOf("abc".encodeToByteArray())
        assertEquals(32, f.split(':').size)
        // SHA-256 of "abc" (FIPS 180-2's example), in pairs.
        val sha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(sha.uppercase().chunked(2).joinToString(":"), f)
    }

    /** Keys a [FakeWrap] made and deleted. */
    private class FakeKeys {
        val retired = mutableListOf<String>()
        var made = 0
    }

    /** A Keystore key stand-in: [broken] keys throw; [renewed] makes a key under a new name, [nextBroken] or not. */
    private class FakeWrap(val name: String, val broken: Boolean, val keys: FakeKeys, val nextBroken: Boolean = false, val decryptsWrong: Boolean = false) : CaManager.Wrap {
        override fun encrypt(plain: ByteArray): ByteArray = if (broken) throw java.security.InvalidKeyException("key invalidated") else name.encodeToByteArray() + plain.reversedArray()
        override fun decrypt(blob: ByteArray): ByteArray = when {
            broken -> throw java.security.InvalidKeyException("key invalidated")
            decryptsWrong -> blob
            else -> blob.copyOfRange(name.length, blob.size).reversedArray()
        }
        override fun renewed(): CaManager.Wrap {
            keys.made++
            return FakeWrap("$name+", nextBroken, keys)
        }
        override fun retire() {
            keys.retired += name
        }
    }

    private fun pairIn(dir: java.io.File): Pair<java.io.File, java.io.File> {
        val cert = java.io.File(dir, "ca.pem").apply { writeText("old certificate") }
        val key = java.io.File(dir, "ca.key.enc").apply { writeText("old key") }
        return cert to key
    }

    private fun withDir(block: (java.io.File) -> Unit) {
        val dir = java.nio.file.Files.createTempDirectory("aduster-ca").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * A wrap key the Keystore can no longer use (a system update, a reset secure element) is
     * replaced by a key under a new name when a new certificate is made, and only then deleted:
     * "Create a new certificate" deleted the files, then failed on that key every time, and the
     * button went with the certificate.
     */
    @Test
    fun aNewCertificateReplacesABrokenWrapKey() = withDir { dir ->
        val (cert, key) = pairIn(dir)
        val keys = FakeKeys()
        assertTrue(CaManager.writePair(cert, key, "new certificate", "new key", FakeWrap("k1", broken = true, keys)))
        assertEquals(listOf("k1"), keys.retired)
        assertEquals("new certificate", cert.readText())
        assertEquals("new key", FakeWrap("k1+", false, keys).decrypt(key.readBytes()).decodeToString())
        // A key that encrypts but cannot give the key back is replaced too.
        val (c2, k2) = pairIn(dir)
        val wrong = FakeKeys()
        assertTrue(CaManager.writePair(c2, k2, "new certificate", "new key", FakeWrap("k2", broken = false, wrong, decryptsWrong = true)))
        assertEquals(listOf("k2"), wrong.retired)
        // A working key stays: nothing made, nothing deleted.
        val (c3, k3) = pairIn(dir)
        val fine = FakeKeys()
        assertTrue(CaManager.writePair(c3, k3, "new certificate", "new key", FakeWrap("k3", broken = false, fine)))
        assertEquals(0, fine.made)
        assertEquals(emptyList<String>(), fine.retired)
    }

    /**
     * A Keystore that cannot wrap at all (failing for good, or for the moment) leaves the old
     * pair and its key as they were: a working certificate keeps working, a broken one is still
     * offered a new one. Only the new key that did not work is deleted.
     */
    @Test
    fun aKeystoreThatCannotWrapLeavesTheOldPair() = withDir { dir ->
        val (cert, key) = pairIn(dir)
        val keys = FakeKeys()
        assertFalse(CaManager.writePair(cert, key, "new certificate", "new key", FakeWrap("k1", broken = true, keys, nextBroken = true)))
        assertEquals("old certificate", cert.readText())
        assertEquals("old key", key.readText())
        assertEquals("the old key kept", listOf("k1+"), keys.retired)
        assertTrue(CaManager.needsNew(cert.exists(), null))
    }

    /** The key file names the Keystore key that wraps it; a file of an earlier version names none (the first key). */
    @Test
    fun aKeyFileNamesItsWrapKey() {
        val blob = CaManager.withAlias("aduster-ca-wrap-1734300000000", byteArrayOf(1, 2, 3))
        assertEquals("aduster-ca-wrap-1734300000000" to listOf<Byte>(1, 2, 3), CaManager.aliasOf(blob).let { it.first to it.second.toList() })
        val old = ByteArray(40) { it.toByte() }
        assertEquals(null, CaManager.aliasOf(old).first)
        assertTrue(CaManager.aliasOf(old).second.contentEquals(old))
    }
}
