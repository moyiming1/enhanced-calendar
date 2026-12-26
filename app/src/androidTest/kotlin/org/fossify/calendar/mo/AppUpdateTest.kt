package org.fossify.calendar.mo

import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.ResponseBody.Companion.toResponseBody
import org.fossify.calendar.BuildConfig
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class AppUpdateTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val data = """{"versionCode":50,"versionName":"1.12.2-mo26","size":3,"sha256":"$digest"}"""
    private val release = CalendarRelease.parse(data)

    @Test fun onlyUseVersionedAssetsFromThePublicRepo() {
        assertEquals("v26", release.tag)
        assertEquals("https://github.com/moyiming1/enhanced-calendar/releases/download/v26/EnhancedCalendar-v26.apk", release.url)
        val injected = data.dropLast(1) + ""","url":"https://example.invalid/other.apk"}"""
        assertEquals(release, CalendarRelease.parse(injected))
        for (bad in listOf(data.replace("mo26", "mo26/.."), data.replace(":3,", ":999999999,"),
            data.replace(digest, "no"), data.replace(":50,", ":0,"), "{}")) {
            assertTrue(runCatching { CalendarRelease.parse(bad) }.isFailure)
        }
    }

    @Test fun fullPayloadRequiredBeforeHandingOffToInstaller() {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val temp = File.createTempFile("sample", ".apk", dir)
        try {
            var percent = 0
            copyUpdate("abc".toResponseBody(), temp, release) { percent = it }
            assertEquals("abc", temp.readText())
            assertEquals(100, percent)
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".provider", temp)
            assertEquals("content", uri.scheme)
            assertEquals("abc", ctx.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
            for (text in listOf("ab", "abd", "abcd")) {
                assertTrue(runCatching { copyUpdate(text.toResponseBody(), temp, release) {} }.isFailure)
            }
            assertTrue(runCatching { verifyUpdate(ctx, temp, release) }.isFailure)
        } finally {
            temp.delete()
        }
    }

    @Test fun sameVersionCannotBeInstalledEvenIfManifestClaimsAnUpgrade() {
        val current = File(ctx.applicationInfo.sourceDir)
        val claims = release.copy(version = BuildConfig.VERSION_NAME, code = BuildConfig.VERSION_CODE)
        assertTrue(runCatching { verifyUpdate(ctx, current, claims) }.isFailure)
        assertTrue(runCatching { verifyUpdate(ctx, current, claims.copy(code = claims.code + 1)) }.isFailure)
    }
}
