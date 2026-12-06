package io.github.niko9090.marshmellovpn.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest

/** Indirizzi del progetto per gli aggiornamenti. */
object AppInfo {
    const val REPOSITORY_OWNER = "niko9090"
    const val REPOSITORY_NAME = "marshmelloVPN-android"
    const val REPOSITORY_URL = "https://github.com/$REPOSITORY_OWNER/$REPOSITORY_NAME"
    const val RELEASES_URL = "$REPOSITORY_URL/releases"
    const val LATEST_RELEASE_API_URL = "https://api.github.com/repos/$REPOSITORY_OWNER/$REPOSITORY_NAME/releases/latest"

    /** Ogni quanto si controlla con l'app aperta. */
    const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
}

/** Versione a tre numeri, confrontabile. */
data class AppVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int =
        compareValuesBy(this, other, AppVersion::major, AppVersion::minor, AppVersion::patch)

    override fun toString(): String = "$major.$minor.$patch"

    /** Il versionCode di Android: major*10000 + minor*100 + patch. */
    val code: Int get() = major * 10000 + minor * 100 + patch

    companion object {
        /** "v1.2.3", "1.2", "v2.0.0-beta1" → 1.2.3 / 1.2.0 / 2.0.0; null se non è una versione. */
        fun parse(tag: String?): AppVersion? {
            if (tag.isNullOrBlank()) return null
            var text = tag.trim()
            if (text.startsWith("v") || text.startsWith("V")) text = text.substring(1)
            val cut = text.indexOfFirst { it == '-' || it == '+' || it == ' ' }
            if (cut >= 0) text = text.substring(0, cut)
            val parts = text.split('.')
            if (parts.isEmpty() || parts.size > 4) return null
            val numbers = IntArray(3)
            for (i in parts.indices) {
                val p = parts[i]
                if (p.isEmpty() || !p.all { it in '0'..'9' }) return null
                val n = p.toIntOrNull() ?: return null
                if (i < 3) numbers[i] = n
            }
            return AppVersion(numbers[0], numbers[1], numbers[2])
        }
    }
}

/** File allegato a una release. */
data class ReleaseAsset(val name: String, val downloadUrl: String, val size: Long)

/** Dati essenziali di una release GitHub ([notes] = la sezione del CHANGELOG). */
data class ReleaseInfo(
    val tag: String,
    val version: AppVersion,
    val pageUrl: String,
    val name: String?,
    val assets: List<ReleaseAsset> = emptyList(),
    val notes: String = "",
) {
    /** L'APK della release: «marshmelloVPN-x.y.z.apk» (senza badare alle maiuscole), altrimenti l'unico «marshmelloVPN-*.apk». */
    val apkAsset: ReleaseAsset?
        get() = assets.firstOrNull { it.name.equals(apkName(version), ignoreCase = true) }
            ?: assets.filter { APK_PATTERN.matches(it.name) }.singleOrNull()

    val checksumsAsset: ReleaseAsset? get() = assets.firstOrNull { it.name.equals(Sha256Sums.FILE_NAME, ignoreCase = true) }

    companion object {
        private val APK_PATTERN = Regex("(?i)^marshmelloVPN-[0-9][0-9.]*\\.apk$")
        fun apkName(version: AppVersion): String = "marshmelloVPN-$version.apk"
    }
}

enum class UpdateCheckStatus { UpToDate, NewerAvailable, Unavailable }

data class UpdateCheckResult(val status: UpdateCheckStatus, val release: ReleaseInfo? = null)

/** Lettura della release più recente su GitHub (solo lettura: non scarica e non installa). */
object UpdateChecker {
    private val json = Json { ignoreUnknownKeys = true }

    /** La risposta di /releases/latest. Bozze, prerelease e tag non numerici → null. */
    fun parseLatestRelease(text: String): ReleaseInfo? = try {
        val root = json.parseToJsonElement(text) as? JsonObject
        when {
            root == null -> null
            root.bool("draft") || root.bool("prerelease") -> null
            else -> {
                val tag = root.str("tag_name")
                val url = root.str("html_url")
                val version = AppVersion.parse(tag)
                if (tag == null || version == null || url == null || !isHttps(url)) null
                else ReleaseInfo(tag, version, url, root.str("name"), parseAssets(root), root.str("body") ?: "")
            }
        }
    } catch (_: Exception) {
        null
    }

    fun evaluate(latest: ReleaseInfo?, current: AppVersion): UpdateCheckResult = when {
        latest == null -> UpdateCheckResult(UpdateCheckStatus.Unavailable)
        latest.version > current -> UpdateCheckResult(UpdateCheckStatus.NewerAvailable, latest)
        else -> UpdateCheckResult(UpdateCheckStatus.UpToDate)
    }

    private fun parseAssets(root: JsonObject): List<ReleaseAsset> {
        val assets = root["assets"] as? JsonArray ?: return emptyList()
        return assets.mapNotNull { el ->
            val a = el as? JsonObject ?: return@mapNotNull null
            val name = a.str("name")
            val url = a.str("browser_download_url")
            if (name.isNullOrBlank() || url == null || !isHttps(url)) return@mapNotNull null
            ReleaseAsset(name, url, (a["size"] as? JsonPrimitive)?.longOrNull ?: 0)
        }
    }

    private fun isHttps(url: String): Boolean = try {
        URI(url).let { it.scheme.equals("https", ignoreCase = true) && !it.host.isNullOrEmpty() }
    } catch (_: Exception) {
        false
    }

    private fun JsonObject.bool(name: String): Boolean = (this[name] as? JsonPrimitive)?.let { !it.isString && it.content == "true" } ?: false
}

/**
 * SHA256SUMS.txt allegato alle release: una riga per file, «<sha256 esadecimale>  <nome>» (formato di sha256sum; accettati
 * anche «*nome» e un solo spazio). Righe vuote e «#» si ignorano.
 */
object Sha256Sums {
    const val FILE_NAME = "SHA256SUMS.txt"

    /** Nome del file (senza badare alle maiuscole) → hash in esadecimale minuscolo. */
    fun parse(text: String?): Map<String, String> {
        val result = java.util.TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
        for (raw in (text ?: "").replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            val line = raw.trim().trimStart('\uFEFF')
            if (line.isEmpty() || line.startsWith("#")) continue
            val space = line.indexOfFirst { it == ' ' || it == '\t' }
            if (space != 64) continue
            val hash = line.substring(0, 64)
            val name = line.substring(space).trim().trimStart('*').trim()
            if (name.isEmpty() || !hash.all { it.isHex() }) continue
            result[name.substringAfterLast('/').substringAfterLast('\\')] = hash.lowercase()
        }
        return result
    }

    fun format(files: List<Pair<String, String>>): String = files.joinToString("") { (name, hash) -> "${hash.lowercase()}  $name\n" }

    fun computeHex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    fun computeHex(file: File): String = file.inputStream().use { computeHex(it) }

    /** Vero se il file ha esattamente l'hash atteso (confronto a tempo costante). */
    fun verify(file: File, expectedHex: String?): Boolean {
        val expected = expectedHex?.trim() ?: return false
        if (expected.length != 64 || !expected.all { it.isHex() }) return false
        return MessageDigest.isEqual(hexToBytes(computeHex(file)), hexToBytes(expected.lowercase()))
    }

    private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun Char.isHex(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
