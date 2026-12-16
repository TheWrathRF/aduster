package app.aduster.https

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.aduster.core.NativeCore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The filtering CA. Generated on the device; its private key is stored encrypted with a
 * hardware-backed Android Keystore key and never leaves the app. Only the public certificate is
 * exported, for the user to install.
 */
object CaManager {
    private const val WRAP_ALIAS = "aduster-ca-wrap"
    private const val EXPORT_NAME = "Aduster_CA.crt"
    private const val PREFS = "ca"
    private const val SAVED_NAME = "saved_name"

    data class Ca(val certPem: String, val keyPem: String)

    /**
     * Only the public certificate is kept in memory. The private key is unwrapped (a Keystore
     * binder call) when the core needs it, which is only when the proxy starts or its config
     * changes, and dropped right after.
     */
    @Volatile
    private var cachedCert: Pair<Long, String>? = null

    /** The fingerprint of our certificate and the AndroidCAStore alias under which it was last found. */
    @Volatile
    private var alias: Pair<String, String>? = null

    private fun dir(ctx: Context) = File(ctx.filesDir, "ca").apply { mkdirs() }
    private fun certFile(ctx: Context) = File(dir(ctx), "ca.pem")
    private fun keyFile(ctx: Context) = File(dir(ctx), "ca.key.enc")

    fun exists(ctx: Context) = certFile(ctx).exists() && keyFile(ctx).exists()

    /**
     * The CA, created on first use. An existing certificate is never replaced here, even when
     * its key cannot be read (Keystore error, a device-to-device transfer): the user installed
     * that certificate, and a silent new one would leave browsers trusting the wrong one. Null
     * then; [needsNew] says so and [recreate] is the explicit way out.
     */
    @Synchronized
    fun ensure(ctx: Context): Ca? {
        load(ctx)?.let { return it }
        if (certFile(ctx).exists()) return null
        return generate(ctx)
    }

    /**
     * A certificate exists that cannot be used: its private key cannot be decrypted, or the key
     * is not the certificate's own (a write cut short). Only a new pair helps ([recreate]).
     */
    fun needsNew(ctx: Context): Boolean = certFile(ctx).exists() && needsNew(true, load(ctx))

    internal fun needsNew(certExists: Boolean, ca: Ca?): Boolean = certExists && (ca == null || !keyMatches(ca))

    /**
     * A remembered answer of the trust store for the certificate whose fingerprint is [current]:
     * null when it was read for another certificate (a new one is not trusted until installed)
     * or there is none.
     */
    fun rememberedTrust(remembered: Pair<String, Boolean>?, current: String?): Boolean? =
        remembered?.takeIf { current != null && it.first == current }?.second

    /**
     * The user asked for a new certificate: a new pair replaces the old files. When it cannot be
     * made the old files stay, so the screen still offers a new one (they were deleted first, and
     * a failure left neither the certificate nor the button).
     */
    @Synchronized
    fun recreate(ctx: Context): Ca? {
        val ca = generate(ctx) ?: return null
        alias = null
        lastTrusted = null
        // The file saved before is the old certificate's: Page filtering must not point at it.
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(SAVED_NAME).apply()
        return ca
    }

    private fun generate(ctx: Context): Ca? {
        val o = runCatching { Json.parseToJsonElement(NativeCore.nativeGenerateCa()).jsonObject }.getOrNull() ?: return null
        val cert = o["cert"]?.jsonPrimitive?.content ?: return null
        val key = o["key"]?.jsonPrimitive?.content ?: return null
        // The key that wraps the stored pair (named in its file), or the first one.
        val current = runCatching { aliasOf(keyFile(ctx).readBytes()).first }.getOrNull() ?: WRAP_ALIAS
        if (!writePair(certFile(ctx), keyFile(ctx), cert, key, KeystoreWrap(current))) return null
        cachedCert = null
        return Ca(cert, key)
    }

    /** The key that encrypts the CA's private key on disk: an Android Keystore key, or a stand-in in tests. */
    internal interface Wrap {
        fun encrypt(plain: ByteArray): ByteArray
        fun decrypt(blob: ByteArray): ByteArray
        /** A new key under a name of its own; this one stays until [retire]. */
        fun renewed(): Wrap
        /** Deletes this key. */
        fun retire()
    }

    /** The Keystore key [name]; the file it wraps names it (the first key, [WRAP_ALIAS], is named by none). */
    private class KeystoreWrap(private val name: String) : Wrap {
        override fun encrypt(plain: ByteArray) = withAlias(name, CaManager.encrypt(plain, name))
        override fun decrypt(blob: ByteArray) = unwrap(blob)
        override fun renewed(): Wrap = KeystoreWrap("$WRAP_ALIAS-${System.currentTimeMillis()}")
        override fun retire() {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(name)
        }
    }

    private val ALIAS_MAGIC = "ADW1".encodeToByteArray()

    /**
     * [blob] as stored for the Keystore key [name]: the first key's as it is (the files of
     * earlier versions), another's after a header that names it.
     */
    internal fun withAlias(name: String, blob: ByteArray): ByteArray {
        if (name == WRAP_ALIAS) return blob
        val n = name.encodeToByteArray()
        return ALIAS_MAGIC + byteArrayOf(n.size.toByte()) + n + blob
    }

    /** The key a stored blob names (null: the first key) and the encrypted bytes after the name. */
    internal fun aliasOf(stored: ByteArray): Pair<String?, ByteArray> {
        val m = ALIAS_MAGIC.size
        if (stored.size > m + 1 && stored.copyOfRange(0, m).contentEquals(ALIAS_MAGIC)) {
            val len = stored[m].toInt() and 0xFF
            if (stored.size > m + 1 + len) {
                val name = stored.copyOfRange(m + 1, m + 1 + len).decodeToString()
                if (name.startsWith("$WRAP_ALIAS-")) return name to stored.copyOfRange(m + 1 + len, stored.size)
            }
        }
        return null to stored
    }

    /** The private key from a stored blob, by the key it names. */
    private fun unwrap(stored: ByteArray): ByteArray {
        val (name, blob) = aliasOf(stored)
        return decrypt(blob, name ?: WRAP_ALIAS)
    }

    /**
     * Writes a new pair: [keyPem] encrypted by [wrap] (the key of the stored pair) into [keyFile],
     * then [certPem] into [certFile], each replacing the old file whole. The encrypted key must
     * decrypt again first. A key the Keystore cannot use (for good after a system update or a
     * reset secure element, or for the moment) gives way to a new key under a new name, and is
     * deleted only once the new pair is written: a failure leaves the old files and their key as
     * they were (deleted first, a working certificate broke on a Keystore error for the moment).
     * False when no key wraps.
     */
    internal fun writePair(certFile: File, keyFile: File, certPem: String, keyPem: String, wrap: Wrap): Boolean {
        val plain = keyPem.encodeToByteArray()
        fun sealedBy(w: Wrap): ByteArray? = runCatching { w.encrypt(plain).takeIf { w.decrypt(it).contentEquals(plain) } }.getOrNull()
        var used = wrap
        val blob = sealedBy(wrap) ?: run {
            val next = runCatching { wrap.renewed() }.getOrNull() ?: return false
            sealedBy(next)?.also { used = next } ?: run {
                runCatching { next.retire() }
                return false
            }
        }
        // Key first: a certificate is only ever on disk with its key next to it. Each file whole
        // or not at all; a kill between the two leaves a pair that does not match, which
        // [needsNew] sees.
        writeWhole(keyFile, blob)
        writeWhole(certFile, certPem.encodeToByteArray())
        if (used !== wrap) runCatching { wrap.retire() }
        return true
    }

    /** [bytes] as [f]'s new content, through a synced temporary file renamed over it. */
    internal fun writeWhole(f: File, bytes: ByteArray) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.outputStream().use {
            it.write(bytes)
            it.fd.sync()
        }
        java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    /** The certificate and its private key, read together from disk; the caller must not keep the key. */
    fun load(ctx: Context): Ca? {
        if (!exists(ctx)) return null
        val cert = runCatching { certFile(ctx).readText() }.getOrNull() ?: return null
        return runCatching { Ca(cert, unwrap(keyFile(ctx).readBytes()).decodeToString()) }.getOrNull()
    }

    /** The public certificate (PEM), cached per file version (a new certificate is read again). */
    fun certPem(ctx: Context): String? {
        if (!exists(ctx)) return null
        val f = certFile(ctx)
        val stamp = f.lastModified() xor f.length()
        cachedCert?.let { (s, pem) -> if (s == stamp) return pem }
        return runCatching { f.readText() }.getOrNull()?.also { cachedCert = stamp to it }
    }

    /**
     * Whether [ca]'s key belongs to its certificate: a test signature made with the key must
     * verify with the certificate's public key. A mismatch must never reach the proxy (every
     * leaf would fail in the browser).
     */
    fun keyMatches(ca: Ca): Boolean = runCatching {
        val b64 = ca.keyPem.lines().filterNot { it.startsWith("-----") }.joinToString("")
        val der = Base64.getDecoder().decode(b64)
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(pemToDer(ca.certPem).inputStream()) as X509Certificate
        val alg = cert.publicKey.algorithm
        val key = java.security.KeyFactory.getInstance(alg).generatePrivate(java.security.spec.PKCS8EncodedKeySpec(der))
        val sigAlg = if (alg == "EC") "SHA256withECDSA" else "SHA256withRSA"
        val data = "aduster-ca-check".encodeToByteArray()
        val sig = java.security.Signature.getInstance(sigAlg).run { initSign(key); update(data); sign() }
        java.security.Signature.getInstance(sigAlg).run { initVerify(cert.publicKey); update(data); verify(sig) }
    }.getOrDefault(false)

    private fun pemToDer(pem: String): ByteArray = Base64.getDecoder().decode(pem.lines().filterNot { it.startsWith("-----") }.joinToString(""))

    private fun certDer(ctx: Context): ByteArray? {
        val pem = runCatching { certFile(ctx).readText() }.getOrNull() ?: return null
        val b64 = pem.lines().filterNot { it.startsWith("-----") }.joinToString("")
        return runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
    }

    /** The store's last answer (see [trustState]) and the certificate (fingerprint) it was for; null until one was read. */
    @Volatile
    private var lastTrusted: Pair<String, Boolean>? = null

    /**
     * [read]'s answer for the certificate [fingerprint], remembered. An error reading the store
     * (busy or failing for a moment) keeps the last known answer for that certificate: as "not
     * trusted" it would stop HTTPS filtering until the next check, up to 30 minutes. Not trusted
     * when nothing was known yet, or only for another certificate (a new one is not installed).
     */
    internal fun trustState(fingerprint: String, read: () -> Boolean): Boolean = try {
        read().also { lastTrusted = fingerprint to it }
    } catch (_: Exception) {
        rememberedTrust(lastTrusted, fingerprint) ?: false
    }

    /** The trust store's user certificates, as [installed] reads them (the system's, or a stand-in in tests). */
    internal interface CertStore {
        fun userAliases(): Sequence<String>
        fun certAt(alias: String): ByteArray?
    }

    private object SystemStore : CertStore {
        private val ks by lazy { KeyStore.getInstance("AndroidCAStore").apply { load(null) } }
        override fun userAliases() = ks.aliases().asSequence().filter { it.startsWith("user:") }
        override fun certAt(alias: String) = (ks.getCertificate(alias) as? X509Certificate)?.encoded
    }

    /**
     * Whether [ours] (DER) is in [store]: [full] scans every user certificate, otherwise the
     * alias found last time is looked at first, and only when it was found for this certificate.
     * An alias that does not hold it (a new certificate, or the store numbered its certificates
     * again) is looked for in the whole store before the certificate is called missing.
     * Remembers the alias, and the answer for the certificate's fingerprint (see [trustState]).
     */
    internal fun installed(ours: ByteArray, full: Boolean, store: CertStore): Boolean {
        val fp = fingerprintOf(ours)
        return trustState(fp) {
            val known = if (full) null else alias?.takeIf { it.first == fp }?.second
            val found = known?.takeIf { store.certAt(it)?.contentEquals(ours) == true }
                ?: store.userAliases().firstOrNull { store.certAt(it)?.contentEquals(ours) == true }
            alias = found?.let { fp to it }
            found != null
        }
    }

    /** True once the user has installed our certificate as a trusted user CA (full scan). */
    fun isInstalled(ctx: Context): Boolean {
        val ours = certDer(ctx) ?: return false
        return installed(ours, full = true, SystemStore)
    }

    /** Cheap re-check: looks only at the alias found last time (falls back to a full scan). */
    fun stillInstalled(ctx: Context): Boolean {
        val ours = certDer(ctx) ?: return false
        return installed(ours, full = false, SystemStore)
    }

    /**
     * Saves the public certificate to Downloads for installation from system settings. Null when
     * it could not be made or written (Keystore or storage errors are said, never a crash); a
     * half-written file is removed.
     */
    fun exportToDownloads(ctx: Context): Uri? {
        val der = runCatching { certDer(ctx) ?: ensure(ctx)?.let { certDer(ctx) } }.getOrNull() ?: return null
        val resolver = ctx.contentResolver
        var uri: Uri? = null
        return try {
            resolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.Downloads.DISPLAY_NAME}=?",
                arrayOf(EXPORT_NAME),
            )
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, EXPORT_NAME)
                put(MediaStore.Downloads.MIME_TYPE, "application/x-x509-ca-cert")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { it.write(der) } ?: error("no output stream")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (_: Exception) {
            uri?.let { runCatching { resolver.delete(it, null, null) } }
            null
        }
    }

    /**
     * The name the saved file got in Downloads: a file left by an earlier install of
     * the app is not this install's to delete, so the new one can be "Aduster_CA (1).crt", and
     * the user must pick that one. Kept, so the install step names it on every visit.
     */
    fun savedName(ctx: Context, uri: Uri): String {
        val name = try {
            ctx.contentResolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        } ?: EXPORT_NAME
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(SAVED_NAME, name).apply()
        return name
    }

    /** The name the certificate was last saved under, or null if it was never saved. */
    fun lastSavedName(ctx: Context): String? = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(SAVED_NAME, null)

    fun fingerprint(ctx: Context): String? {
        val der = certDer(ctx) ?: return null
        return fingerprintOf(der)
    }

    /** The certificate's SHA-256, whole and in the form Android's certificate details show it. */
    fun fingerprintOf(der: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(der).joinToString(":") { "%02X".format(it) }

    /** The Keystore key [name], made when [create] and it is not there yet. */
    private fun wrapKey(name: String, create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(name, null) as? SecretKey)?.let { return it }
        if (!create) throw java.security.KeyStoreException("no key $name")
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: ByteArray, name: String): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, wrapKey(name, create = true))
        return c.iv + c.doFinal(plain)
    }

    private fun decrypt(blob: ByteArray, name: String): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, wrapKey(name, create = false), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        return c.doFinal(blob, 12, blob.size - 12)
    }
}
