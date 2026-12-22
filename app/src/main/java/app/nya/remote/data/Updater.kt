package app.nya.remote.data

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

enum class UpdateChannel(val value: String) {
    STABLE("stable"),
    BETA("beta");

    companion object {
        fun parse(raw: String?): UpdateChannel? = when (raw?.trim()?.lowercase()) {
            "stable" -> STABLE
            "beta" -> BETA
            else -> null
        }

        /** Smart default when not explicitly set: pre-release builds default to BETA, else STABLE. */
        fun defaultForVersion(version: String): UpdateChannel =
            if (Updater.isPrerelease(version)) BETA else STABLE

        fun resolve(configured: String?, currentVersion: String): UpdateChannel =
            parse(configured) ?: defaultForVersion(currentVersion)
    }
}

/**
 * Updates from GitHub Releases (the release workflow publishes the signed
 * APK and its .sha256). Downloaded into the cache, checked, then handed to
 * the system installer (the user confirms).
 */
object Updater {
    const val REPO = "NyaToriStudio/NyaRemoteControl-android"

    data class Release(val version: String, val apkUrl: String, val sha256Url: String?, val notes: String, val page: String = "")

    private data class ParsedVersion(val major: Long, val minor: Long, val patch: Long, val pre: String?)

    private fun parseVersion(raw: String): ParsedVersion? {
        val v = raw.trim().removePrefix("v").substringBefore('+')
        val dash = v.indexOf('-')
        val core = if (dash >= 0) v.substring(0, dash) else v
        val pre = if (dash >= 0) v.substring(dash + 1) else null
        if (pre != null && pre.isEmpty()) return null
        val parts = core.split('.')
        if (parts.size != 3) return null
        val maj = parts[0].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val min = parts[1].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val pat = parts[2].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return ParsedVersion(maj, min, pat, pre)
    }

    /** True if [version] has a valid SemVer pre-release suffix (e.g. `0.5.6-beta.1`). */
    fun isPrerelease(version: String): Boolean = parseVersion(version)?.pre != null

    /**
     * SemVer 2.0.0 comparison of `MAJOR.MINOR.PATCH[-PRE][+BUILD]`.
     * Returns negative if a < b, 0 if equal, positive if a > b, or null if either is invalid.
     */
    fun compareVersions(a: String, b: String): Int? {
        val pa = parseVersion(a) ?: return null
        val pb = parseVersion(b) ?: return null
        if (pa.major != pb.major) return pa.major.compareTo(pb.major)
        if (pa.minor != pb.minor) return pa.minor.compareTo(pb.minor)
        if (pa.patch != pb.patch) return pa.patch.compareTo(pb.patch)
        val preA = pa.pre
        val preB = pb.pre
        if (preA == null && preB == null) return 0
        if (preA == null) return 1
        if (preB == null) return -1
        val idsA = preA.split('.')
        val idsB = preB.split('.')
        val common = minOf(idsA.size, idsB.size)
        for (i in 0 until common) {
            val x = idsA[i]
            val y = idsB[i]
            if (x == y) continue
            val nx = x.toLongOrNull()
            val ny = y.toLongOrNull()
            return when {
                nx != null && ny != null -> nx.compareTo(ny)
                nx != null -> -1 // numeric identifiers always have lower precedence than non-numeric
                ny != null -> 1
                else -> x.compareTo(y)
            }
        }
        return idsA.size.compareTo(idsB.size)
    }

    /** a > b per SemVer 2.0.0 (`MAJOR.MINOR.PATCH[-pre]`; prerelease sorts before its release). */
    fun newer(a: String, b: String): Boolean = (compareVersions(a, b) ?: return false) > 0

    private fun parseReleaseObject(o: JsonObject, allowPrerelease: Boolean): Release? {
        if (o["draft"]?.jsonPrimitive?.booleanOrNull == true) return null
        val tag = o["tag_name"]?.jsonPrimitive?.contentOrNull ?: return null
        val version = tag.trim().removePrefix("v")
        val parsed = parseVersion(version) ?: return null
        val isPre = o["prerelease"]?.jsonPrimitive?.booleanOrNull == true || parsed.pre != null
        if (!allowPrerelease && isPre) return null
        val assets = o["assets"]?.jsonArray?.map { it.jsonObject } ?: return null
        fun url(suffix: String) = assets.firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull?.endsWith(suffix) == true }
            ?.get("browser_download_url")?.jsonPrimitive?.contentOrNull
        val apk = url(".apk") ?: return null
        return Release(
            version,
            apk,
            url(".apk.sha256"),
            o["body"]?.jsonPrimitive?.contentOrNull ?: "",
            o["html_url"]?.jsonPrimitive?.contentOrNull ?: "",
        )
    }

    /** Parse a single GitHub release JSON object. */
    fun parseRelease(jsonText: String, allowPrerelease: Boolean = false): Release? {
        val o = runCatching { Json.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return null
        return parseReleaseObject(o, allowPrerelease)
    }

    /** Parse GitHub `/releases?per_page=30` array and pick the highest SemVer non-draft APK release. */
    fun parseLatestForBeta(jsonText: String): Release? {
        val arr = runCatching { Json.parseToJsonElement(jsonText).jsonArray }.getOrNull() ?: return null
        var best: Release? = null
        for (el in arr) {
            val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
            val candidate = parseReleaseObject(obj, allowPrerelease = true) ?: continue
            if (best == null || newer(candidate.version, best.version)) {
                best = candidate
            }
        }
        return best
    }

    /** Latest release on [channel], or null (offline, none yet). Blocking: call off the main thread. */
    fun latest(channel: UpdateChannel = UpdateChannel.STABLE): Release? {
        val url = when (channel) {
            UpdateChannel.STABLE -> "https://api.github.com/repos/$REPO/releases/latest"
            UpdateChannel.BETA -> "https://api.github.com/repos/$REPO/releases?per_page=30"
        }
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        try {
            if (c.responseCode != 200) return null
            val text = c.inputStream.bufferedReader().readText()
            return when (channel) {
                UpdateChannel.STABLE -> parseRelease(text, allowPrerelease = false)
                UpdateChannel.BETA -> parseLatestForBeta(text)
            }
        } finally {
            c.disconnect()
        }
    }

    /** Download and verify; returns the APK. Blocking. */
    fun download(context: Context, r: Release, progress: (Long, Long) -> Unit): File {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val apk = File(dir, "NyaRemoteControl-Android_${r.version}.apk")
        val c = URL(r.apkUrl).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        val total = c.contentLengthLong
        val digest = MessageDigest.getInstance("SHA-256")
        c.inputStream.use { input ->
            apk.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var done = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                    done += n
                    progress(done, total)
                }
            }
        }
        r.sha256Url?.let { u ->
            val want = URL(u).readText().trim().substringBefore(' ').lowercase()
            val got = digest.digest().joinToString("") { "%02x".format(it) }
            if (want != got) {
                apk.delete()
                throw IllegalStateException("下载的安装包校验失败")
            }
        }
        return apk
    }

    /** Open the system installer for [apk]. */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
