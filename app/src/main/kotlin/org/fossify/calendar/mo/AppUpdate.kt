package org.fossify.calendar.mo

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.fossify.calendar.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal const val RELEASES = "https://github.com/moyiming1/enhanced-calendar/releases"
private const val MAX_BYTES = 64L * 1024 * 1024

// Only version numbers, sizes and checksums come from the manifest. Never accept
// an arbitrary installation URL, package name or signing identity from the network.
internal data class CalendarRelease(val code: Int, val version: String, val bytes: Long, val sha256: String) {
    val tag = "v" + version.substringAfterLast("-mo")
    val fileName = "EnhancedCalendar-$tag.apk"
    val url = "$RELEASES/download/$tag/$fileName"

    companion object {
        fun parse(text: String): CalendarRelease {
            val json = JSONObject(text)
            return CalendarRelease(
                json.getInt("versionCode"), json.getString("versionName"),
                json.getLong("size"), json.getString("sha256")
            ).also {
                require(it.code > 0 && it.bytes in 1..MAX_BYTES)
                require(it.version.matches(Regex("""[0-9]+\.[0-9]+\.[0-9]+-mo[1-9][0-9]{0,7}""")))
                require(it.sha256.matches(Regex("[a-f0-9]{64}")))
            }
        }
    }
}

private val updateClient by lazy {
    // Separate from CalDAV, no accounts, cookies or authentication headers.
    OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.MINUTES).retryOnConnectionFailure(false).followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val url = chain.request().url
            if (!url.isHttps || (url.host != "github.com" && !url.host.endsWith(".githubusercontent.com"))) {
                throw IOException("Unexpected release host")
            }
            chain.proceed(chain.request())
        }.build()
}

@Suppress("DEPRECATION")
private fun PackageInfo.signers() = if (Build.VERSION.SDK_INT >= 28)
    signingInfo?.apkContentsSigners?.toSet() else signatures?.toSet()

@Suppress("DEPRECATION")
internal fun verifyUpdate(ctx: Context, file: File, release: CalendarRelease) {
    val pm = ctx.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val installed = pm.getPackageInfo(ctx.packageName, flags)
    val apk = requireNotNull(pm.getPackageArchiveInfo(file.absolutePath, flags))
    require(apk.packageName == installed.packageName && apk.versionName == release.version)
    require(PackageInfoCompat.getLongVersionCode(apk) == release.code.toLong())
    require(release.code > PackageInfoCompat.getLongVersionCode(installed))
    val expected = installed.signers()
    require(!expected.isNullOrEmpty() && apk.signers() == expected)
}

internal fun copyUpdate(body: ResponseBody, temp: File, release: CalendarRelease, progress: (Int) -> Unit) {
    require(body.contentLength() == -1L || body.contentLength() == release.bytes)
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(32 * 1024)
    var count = 0L
    var last = -1
    body.byteStream().use { input ->
        temp.outputStream().buffered().use { output ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                require(count <= release.bytes)
                digest.update(buffer, 0, n)
                output.write(buffer, 0, n)
                val percent = (100 * count / release.bytes).toInt()
                if (percent != last) {
                    progress(percent)
                    last = percent
                }
            }
        }
    }
    require(count == release.bytes && digest.digest().joinToString("") { "%02x".format(it) } == release.sha256)
}

internal class AppUpdate(private val ctx: Context) {
    @Volatile private var active: okhttp3.Call? = null
    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        active?.cancel()
    }

    private fun <T> get(url: String, read: (ResponseBody) -> T): T {
        val request = Request.Builder().url(url).header("Cache-Control", "no-cache").build()
        val call = updateClient.newCall(request)
        active = call
        if (cancelled) throw IOException("Cancelled")
        return call.execute().use {
            if (it.code != 200) throw IOException("GitHub HTTP ${it.code}")
            read(requireNotNull(it.body))
        }
    }

    fun fetch(progress: (String) -> Unit): File? {
        val release = get("$RELEASES/latest/download/update.json") { body ->
            val source = body.source()
            require(!source.request(16_385L))
            CalendarRelease.parse(source.readUtf8())
        }
        if (release.code <= BuildConfig.VERSION_CODE) return null
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val temp = File.createTempFile("download-", ".apk", dir)
        try {
            progress("正在下载${release.tag}")
            get(release.url) { body ->
                copyUpdate(body, temp, release) { progress("正在下载${release.tag} · $it%") }
            }
            progress("正在验证安装包")
            verifyUpdate(ctx, temp, release)
            val target = File(dir, release.fileName)
            if (cancelled || !temp.renameTo(target)) throw IOException("Cannot save APK")
            dir.listFiles()?.filter { it != target && it.name.startsWith("EnhancedCalendar-v") }?.forEach { it.delete() }
            return target
        } finally {
            temp.delete()
        }
    }
}
