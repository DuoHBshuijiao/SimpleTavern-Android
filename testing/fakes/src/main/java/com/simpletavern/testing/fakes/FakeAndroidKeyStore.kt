package com.simpletavern.testing.fakes

import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGenerator

/**
 * An in-memory stand-in for Android's "AndroidKeyStore" provider, which Robolectric lacks, so the backend's
 * CredentialStore (EncryptedSharedPreferences) works in JVM tests. Only what security-crypto and Tink use:
 * secret-key entries by alias. The JVM refuses unsigned providers for javax.crypto services, so nothing is
 * generated through it: [install] files security-crypto's master key up front, and MasterKey finds it there
 * instead of generating one. Call it before anything touches a credential. Never used on a device.
 */
object FakeAndroidKeyStore {
    private val keys = ConcurrentHashMap<String, Key>()

    fun install() {
        if (Security.getProvider(NAME) == null) Security.addProvider(Store())
        keys.getOrPut(MASTER_KEY_ALIAS) { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }
    }

    private const val NAME = "AndroidKeyStore"
    /** MasterKey.DEFAULT_MASTER_KEY_ALIAS. */
    private const val MASTER_KEY_ALIAS = "_androidx_security_master_key_"

    private class Store : Provider(NAME, 1.0, "test stand-in for AndroidKeyStore") {
        init {
            put("KeyStore.$NAME", Spi::class.java.name)
        }
    }

    class Spi : KeyStoreSpi() {
        override fun engineGetKey(alias: String, password: CharArray?): Key? = keys[alias]
        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCreationDate(alias: String?): Date = Date()
        override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<out Certificate>?) { keys[alias] = key }
        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = throw UnsupportedOperationException()
        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = throw UnsupportedOperationException()
        override fun engineDeleteEntry(alias: String) { keys.remove(alias) }
        override fun engineAliases(): Enumeration<String> = Collections.enumeration(keys.keys.toList())
        override fun engineContainsAlias(alias: String): Boolean = keys.containsKey(alias)
        override fun engineSize(): Int = keys.size
        override fun engineIsKeyEntry(alias: String): Boolean = keys.containsKey(alias)
        override fun engineIsCertificateEntry(alias: String?): Boolean = false
        override fun engineGetCertificateAlias(cert: Certificate?): String? = null
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
    }

    /** Lets a test check that KeyStore lookups go through here. */
    fun keyStore(): KeyStore = KeyStore.getInstance(NAME).apply { load(null) }
}
