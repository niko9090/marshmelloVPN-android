package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdatesTest {
    @Test
    fun `versioni dai tag`() {
        assertEquals(AppVersion(1, 2, 3), AppVersion.parse("v1.2.3"))
        assertEquals(AppVersion(1, 2, 0), AppVersion.parse("1.2"))
        assertEquals(AppVersion(2, 0, 0), AppVersion.parse("V2.0.0-beta1"))
        assertEquals(AppVersion(1, 0, 1), AppVersion.parse("1.0.1.7"))
        assertNull(AppVersion.parse("ultima"))
        assertNull(AppVersion.parse(""))
        assertNull(AppVersion.parse("1..2"))
        assertNull(AppVersion.parse("1.2.3.4.5"))
    }

    @Test
    fun `confronto e versionCode`() {
        assertTrue(AppVersion(1, 0, 1) > AppVersion(1, 0, 0))
        assertTrue(AppVersion(1, 10, 0) > AppVersion(1, 9, 9))
        assertTrue(AppVersion(2, 0, 0) > AppVersion(1, 99, 99))
        assertEquals(10000, AppVersion(1, 0, 0).code)
        assertEquals(10203, AppVersion(1, 2, 3).code)
        assertEquals("1.2.3", AppVersion(1, 2, 3).toString())
    }

    private val release = """{"tag_name":"v1.0.1","name":"marshmelloVPN 1.0.1","html_url":"https://github.com/niko9090/marshmelloVPN-android/releases/tag/v1.0.1",
        "draft":false,"prerelease":false,"body":"**Novità**\n- tutto","assets":[
        {"name":"marshmelloVPN-1.0.1.apk","browser_download_url":"https://github.com/x/marshmelloVPN-1.0.1.apk","size":123},
        {"name":"SHA256SUMS.txt","browser_download_url":"https://github.com/x/SHA256SUMS.txt","size":90},
        {"name":"strano","browser_download_url":"http://insicuro/x","size":1}]}"""

    @Test
    fun `release più recente`() {
        val r = UpdateChecker.parseLatestRelease(release)!!
        assertEquals(AppVersion(1, 0, 1), r.version)
        assertEquals("**Novità**\n- tutto", r.notes)
        assertEquals(2, r.assets.size) // l'allegato http si scarta
        assertEquals("marshmelloVPN-1.0.1.apk", r.apkAsset!!.name)
        assertEquals("SHA256SUMS.txt", r.checksumsAsset!!.name)
        assertEquals(UpdateCheckStatus.NewerAvailable, UpdateChecker.evaluate(r, AppVersion(1, 0, 0)).status)
        assertEquals(UpdateCheckStatus.UpToDate, UpdateChecker.evaluate(r, AppVersion(1, 0, 1)).status)
        assertEquals(UpdateCheckStatus.Unavailable, UpdateChecker.evaluate(null, AppVersion(1, 0, 1)).status)
    }

    @Test
    fun `bozze, prerelease e risposte strane`() {
        assertNull(UpdateChecker.parseLatestRelease(release.replace("\"draft\":false", "\"draft\":true")))
        assertNull(UpdateChecker.parseLatestRelease(release.replace("\"prerelease\":false", "\"prerelease\":true")))
        assertNull(UpdateChecker.parseLatestRelease("""{"tag_name":"ultima","html_url":"https://x"}"""))
        assertNull(UpdateChecker.parseLatestRelease("""{"tag_name":"v1.0.0","html_url":"http://x"}"""))
        assertNull(UpdateChecker.parseLatestRelease("[]"))
        assertNull(UpdateChecker.parseLatestRelease("non json"))
    }

    @Test
    fun `l'APK si riconosce dal nome`() {
        fun info(vararg names: String) = ReleaseInfo("v1.0.2", AppVersion(1, 0, 2), "https://x", null,
            names.map { ReleaseAsset(it, "https://x/$it", 1) })
        assertEquals("marshmelloVPN-1.0.2.apk", info("marshmelloVPN-1.0.2.apk", "marshmelloVPN-1.0.1.apk").apkAsset!!.name)
        assertEquals("MarshmelloVPN-1.0.1.apk", info("MarshmelloVPN-1.0.1.apk").apkAsset!!.name)
        assertNull(info("altro.apk").apkAsset)
        assertNull(info("marshmelloVPN-1.0.0.apk", "marshmelloVPN-1.0.1.apk").apkAsset)
        assertEquals("marshmelloVPN-1.0.2.apk", ReleaseInfo.apkName(AppVersion(1, 0, 2)))
    }

    @Test
    fun `SHA256SUMS - lettura e verifica`() {
        val hash = "a".repeat(64)
        val text = "﻿# commento\r\n$hash  marshmelloVPN-1.0.1.apk\r\n${"B".repeat(64)} *dist/SHA256SUMS-altro.txt\nriga sbagliata\n${"z".repeat(64)}  x\n"
        val sums = Sha256Sums.parse(text)
        assertEquals(2, sums.size)
        assertEquals(hash, sums["MARSHMELLOVPN-1.0.1.APK"])
        assertEquals("b".repeat(64), sums["SHA256SUMS-altro.txt"])
        assertEquals("$hash  a.apk\n", Sha256Sums.format(listOf("a.apk" to hash.uppercase())))

        val file = File.createTempFile("marshmello", ".bin")
        try {
            file.writeBytes("abc".toByteArray())
            val abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            assertEquals(abc, Sha256Sums.computeHex(file))
            assertTrue(Sha256Sums.verify(file, abc.uppercase()))
            assertFalse(Sha256Sums.verify(file, "0".repeat(64)))
            assertFalse(Sha256Sums.verify(file, "corto"))
            assertFalse(Sha256Sums.verify(file, null))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `traffico in chiaro solo verso gli IP privati`() {
        assertNull(ServerUrl.cleartextProblem("https://vpn.example.com:8443/"))
        assertNull(ServerUrl.cleartextProblem("http://10.66.0.1:8787/"))
        assertNull(ServerUrl.cleartextProblem("http://172.16.4.2/"))
        assertNull(ServerUrl.cleartextProblem("http://192.168.1.10:8787/"))
        assertTrue(ServerUrl.cleartextProblem("http://vpn.example.com:8080/")!!.contains("https://"))
        assertTrue(ServerUrl.cleartextProblem("http://nas:8787/")!!.contains("«nas»"))
        assertTrue(ServerUrl.cleartextProblem("http://172.32.0.1/") != null)
        assertTrue(ServerUrl.cleartextProblem("http://8.8.8.8/") != null)
        assertEquals("http://10.66.0.1:8787/", ServerUrl.requireAllowed("10.66.0.1:8787"))
        try {
            ServerUrl.requireAllowed("http://vpn.example.com:8080")
            org.junit.Assert.fail()
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.startsWith("Per sicurezza"))
        }
    }

    @Test
    fun `indirizzo del server scritto a mano`() {
        assertEquals("https://vpn.example.com:8443/", ServerUrl.normalize("vpn.example.com:8443"))
        assertEquals("https://vpn.example.com:8443/", ServerUrl.normalize("http://vpn.example.com:8443/api/"))
        assertEquals("https://vpn.example.com/", ServerUrl.normalize("https://VPN.example.com:443/v1"))
        assertEquals("http://10.66.0.1:8787/", ServerUrl.normalize("10.66.0.1:8787"))
        assertEquals("http://nas:8787/", ServerUrl.normalize("nas:8787"))
        assertEquals("http://nas.local/", ServerUrl.normalize("nas.local"))
        assertEquals("https://example.com/sync/", ServerUrl.normalize("https://example.com/sync/v1/"))
        assertFalse(ServerUrl.isValid(""))
        assertFalse(ServerUrl.isValid("ftp://x"))
        assertFalse(ServerUrl.isValid("https://"))
    }
}
