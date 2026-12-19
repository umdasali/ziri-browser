package com.ziribrowser.adblock

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Checks that a rules file was signed with the project's key (ECDSA P-256 with SHA-256). Only the public half of the key is in the app. */
object RulesSignature {
    /** The public key (X.509, base64) matching the private key kept outside the repository. Replacing it means shipping a new app. */
    const val PUBLIC_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEcxBxMZbLFf4uUfbA5rMzoTuv9Gt0y/75nmJmqPYCHjyMgMH5O3V3u5OM4DAl7WmeEzlUFgVDWnh8BrlqzIfbzQ=="

    /** True only if [signatureB64] is a valid signature of exactly [data] by the key [publicKeyB64]. Anything malformed is simply false. */
    fun verify(data: ByteArray, signatureB64: String, publicKeyB64: String = PUBLIC_KEY): Boolean = try {
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyB64.trim())))
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initVerify(key)
        sig.update(data)
        sig.verify(Base64.getDecoder().decode(signatureB64.trim()))
    } catch (e: Exception) {
        false
    }
}

/**
 * Rules the project publishes between app releases: one filter list ([FILE_URL]) plus its signature. The list uses the same syntax as the
 * others (network rules, element hiding, script rules) and goes through the same parser, so it can do nothing a built-in list can't.
 *
 * Nothing is used unless all of this holds: the signature verifies, the file is small and well formed, and its version is newer than
 * the one already saved (so an old signed file can't be served again). Anything else keeps what the phone already has.
 */
class RemoteRules(
    private val dir: File,
    private val baseUrl: String = BASE_URL,
    private val publicKey: String = RulesSignature.PUBLIC_KEY,
    /** Only tests turn this off. */
    private val requireHttps: Boolean = true,
) {
    sealed interface Outcome {
        data class Updated(val version: Int) : Outcome
        data object Unchanged : Outcome
        data class Rejected(val reason: String) : Outcome
    }

    private val bundle get() = File(dir, "ziri-rules.bundle")

    /** The saved rules, if they are still correctly signed, else null. The first line of the saved file is the signature. */
    fun cached(): String? = runCatching {
        val raw = bundle.takeIf { it.isFile }?.readBytes() ?: return null
        val nl = raw.indexOf('\n'.code.toByte())
        if (nl < 0) return null
        val sig = String(raw, 0, nl, Charsets.US_ASCII)
        val body = raw.copyOfRange(nl + 1, raw.size)
        if (!RulesSignature.verify(body, sig, publicKey) || problem(String(body, Charsets.UTF_8)) != null) return null
        String(body, Charsets.UTF_8)
    }.getOrNull()

    fun cachedVersion(): Int = cached()?.let { versionOf(it) } ?: 0

    /** Downloads the rules and signature, and saves them if they pass every check. Never throws; network trouble is a [Outcome.Rejected]. */
    fun refresh(http: OkHttpClient): Outcome = try {
        if (requireHttps && !baseUrl.startsWith("https://")) return Outcome.Rejected("not https")
        val body = download(http, "$baseUrl/ziri-rules.txt", MAX_BYTES)
        val sig = String(download(http, "$baseUrl/ziri-rules.txt.sig", MAX_SIG_BYTES), Charsets.US_ASCII).trim()
        accept(body, sig)
    } catch (e: Exception) {
        Outcome.Rejected(e.message ?: "download failed")
    }

    /** Checks and saves a downloaded file. Split out so every rule above can be tested without a network. */
    internal fun accept(body: ByteArray, signatureB64: String): Outcome {
        if (!RulesSignature.verify(body, signatureB64, publicKey)) return Outcome.Rejected("bad signature")
        val text = String(body, Charsets.UTF_8)
        problem(text)?.let { return Outcome.Rejected(it) }
        val version = versionOf(text) ?: return Outcome.Rejected("no version")
        val have = cachedVersion()
        if (version < have) return Outcome.Rejected("older than the saved rules")
        if (version == have) return Outcome.Unchanged
        dir.mkdirs()
        val tmp = File(dir, "ziri-rules.bundle.tmp")
        tmp.outputStream().use { it.write(signatureB64.toByteArray(Charsets.US_ASCII)); it.write('\n'.code); it.write(body) }
        if (!tmp.renameTo(bundle)) { tmp.delete(); return Outcome.Rejected("could not save") }
        return Outcome.Updated(version)
    }

    private fun download(http: OkHttpClient, url: String, max: Int): ByteArray {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            r.body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > max) throw IOException("too large")
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        }
    }

    companion object {
        const val BASE_URL = "https://raw.githubusercontent.com/umdasali/ziri-browser/main/rules"
        const val MAX_BYTES = 256 * 1024
        private const val MAX_SIG_BYTES = 1024
        private const val MAX_LINES = 5000
        private const val MAX_LINE = 1000

        fun versionOf(text: String): Int? {
            for (l in text.lineSequence().take(20)) {
                if (l.startsWith("! Version:")) return l.removePrefix("! Version:").trim().toIntOrNull()?.takeIf { it > 0 }
            }
            return null
        }

        /** Why [text] is not an acceptable rules file, or null if it is. */
        internal fun problem(text: String): String? {
            if (text.length > MAX_BYTES) return "too large"
            if ('\u0000' in text) return "binary content"
            if (versionOf(text) == null) return "no version"
            var n = 0
            for (l in text.lineSequence()) {
                if (++n > MAX_LINES) return "too many lines"
                if (l.length > MAX_LINE) return "line too long"
            }
            return null
        }
    }
}
