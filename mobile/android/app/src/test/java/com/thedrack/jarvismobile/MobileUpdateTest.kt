package com.thedrack.jarvismobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileUpdateTest {

    private val sha = "c550689eb9dc61c65b3cd3364dc627b7755d26b01258e75f3ab2f0257da7f26f"

    private fun releaseJson(
        tag: String = "mobile-build-315",
        assetName: String = "jarvis-mobile.apk",
        url: String =
            "https://github.com/TheDrack/Jarvis_Xerife/releases/download/$tag/jarvis-mobile.apk",
        size: Long = 86_547_731L,
        digest: String? = "sha256:$sha",
        draft: Boolean = false,
        prerelease: Boolean = false,
        extraAsset: Boolean = false
    ): String {
        val digestField = if (digest == null) "" else ""","digest":"$digest""""
        val extra = if (extraAsset) {
            """{"name":"notas.txt","size":10,"browser_download_url":"https://example.invalid/notas.txt"},"""
        } else {
            ""
        }
        return """{"tag_name":"$tag","draft":$draft,"prerelease":$prerelease,""" +
            """"assets":[$extra{"name":"$assetName","size":$size,""" +
            """"browser_download_url":"$url"$digestField}]}"""
    }

    private fun ok(json: String): MobileUpdateOffer {
        val parsed = MobileUpdateLogic.parseLatestMobileRelease("[$json]")
        assertTrue("esperava Ok, veio $parsed", parsed is MobileReleaseParse.Ok)
        return (parsed as MobileReleaseParse.Ok).offer
    }

    private fun rejected(json: String): String {
        val parsed = MobileUpdateLogic.parseLatestMobileRelease("[$json]")
        assertTrue("esperava Rejected, veio $parsed", parsed is MobileReleaseParse.Rejected)
        return (parsed as MobileReleaseParse.Rejected).reason
    }

    @Test
    fun parseBuildFromTagAcceptsOnlyMobileBuildTags() {
        assertEquals(314, MobileUpdateLogic.parseBuildFromTag("mobile-build-314"))
        assertEquals(1, MobileUpdateLogic.parseBuildFromTag("mobile-build-1"))
        assertNull(MobileUpdateLogic.parseBuildFromTag("mobile-build-0"))
        assertNull(MobileUpdateLogic.parseBuildFromTag("mobile-build-"))
        assertNull(MobileUpdateLogic.parseBuildFromTag("mobile-build-31a"))
        assertNull(MobileUpdateLogic.parseBuildFromTag("v1.2.3"))
        assertNull(MobileUpdateLogic.parseBuildFromTag("mobile-build-1234567890"))
        assertNull(MobileUpdateLogic.parseBuildFromTag(""))
        assertNull(MobileUpdateLogic.parseBuildFromTag(null))
    }

    @Test
    fun parseLatestReleaseAcceptsRealShape() {
        val offer = ok(releaseJson(extraAsset = true))
        assertEquals(315, offer.build)
        assertEquals("mobile-build-315", offer.tag)
        assertEquals(86_547_731L, offer.bytes)
        assertEquals(sha, offer.sha256)
        assertEquals(
            "https://github.com/TheDrack/Jarvis_Xerife/releases/download/" +
                "mobile-build-315/jarvis-mobile.apk",
            offer.downloadUrl
        )
    }

    @Test
    fun parseLatestReleaseWithoutDigestKeepsSizeCheckOnly() {
        val offer = ok(releaseJson(digest = null))
        assertNull(offer.sha256)
        assertNull(MobileUpdateLogic.verifyDownload(offer, offer.bytes, null))
    }

    @Test
    fun parseLatestReleaseRejectsWrongTagDraftAndPrerelease() {
        assertTrue(rejected(releaseJson(tag = "v9")).contains("nenhuma release"))
        assertTrue(rejected(releaseJson(draft = true)).contains("nenhuma release"))
        assertTrue(
            rejected(releaseJson(prerelease = true)).contains("nenhuma release")
        )
    }

    @Test
    fun parseLatestReleaseRejectsMissingOrWrongAsset() {
        assertTrue(
            rejected(releaseJson(assetName = "outro.apk"))
                .contains("sem asset jarvis-mobile.apk")
        )
        assertTrue(rejected("""{"tag_name":"mobile-build-315"}""").contains("sem assets"))
        // org.json é leniente com string sem aspas em array; "{" quebra de verdade.
        assertTrue(rejected("{").contains("lista de releases"))
        assertTrue(rejected("não é json").contains("nenhuma release"))
    }

    @Test
    fun parseLatestReleaseRejectsForeignOrMismatchedUrl() {
        assertTrue(
            rejected(
                releaseJson(
                    url = "https://evil.example/Jarvis_Xerife/releases/" +
                        "download/mobile-build-315/jarvis-mobile.apk"
                )
            ).contains("URL de download")
        )
        // URL canônica, mas de outra tag: não casa com a release anunciada.
        assertTrue(
            rejected(
                releaseJson(
                    url = "https://github.com/TheDrack/Jarvis_Xerife/releases/" +
                        "download/mobile-build-999/jarvis-mobile.apk"
                )
            ).contains("URL de download")
        )
        assertTrue(
            rejected(
                releaseJson(
                    url = "http://github.com/TheDrack/Jarvis_Xerife/releases/" +
                        "download/mobile-build-315/jarvis-mobile.apk"
                )
            ).contains("URL de download")
        )
    }

    @Test
    fun parseLatestReleaseRejectsImplausibleSizeAndBadDigest() {
        assertTrue(rejected(releaseJson(size = 10)).contains("tamanho"))
        assertTrue(
            rejected(releaseJson(size = 500L * 1024 * 1024)).contains("tamanho")
        )
        assertTrue(
            rejected(releaseJson(digest = "sha256:xyz")).contains("digest")
        )
        assertTrue(
            rejected(releaseJson(digest = "md5:$sha")).contains("digest")
        )
    }

    @Test
    fun isNewerComparesBuildNumbers() {
        val offer = ok(releaseJson())
        assertTrue(MobileUpdateLogic.isNewer(offer, 314))
        assertFalse(MobileUpdateLogic.isNewer(offer, 315))
        assertFalse(MobileUpdateLogic.isNewer(offer, 316))
    }

    @Test
    fun verifyDownloadChecksSizeAndSha256() {
        val offer = ok(releaseJson())
        assertNull(MobileUpdateLogic.verifyDownload(offer, offer.bytes, sha))
        assertNull(
            MobileUpdateLogic.verifyDownload(offer, offer.bytes, sha.uppercase())
        )
        assertTrue(
            MobileUpdateLogic.verifyDownload(offer, offer.bytes - 1, sha)!!
                .contains("tamanho")
        )
        assertTrue(
            MobileUpdateLogic.verifyDownload(offer, offer.bytes, "0".repeat(64))!!
                .contains("SHA-256")
        )
        assertTrue(
            MobileUpdateLogic.verifyDownload(offer, offer.bytes, null)!!
                .contains("SHA-256")
        )
    }

    @Test
    fun labelsDeclareCurrentAvailableAndUpToDate() {
        val offer = ok(releaseJson())
        assertEquals(
            "⬆ Atualizar Mobile para build 315",
            MobileUpdateLogic.buttonLabel(offer, 314)
        )
        assertEquals("Atualizar Mobile", MobileUpdateLogic.buttonLabel(offer, 315))
        assertEquals("Atualizar Mobile", MobileUpdateLogic.buttonLabel(null, 314))
        assertTrue(MobileUpdateLogic.statusLabel(offer, 314).contains("315"))
        assertTrue(MobileUpdateLogic.statusLabel(offer, 314).contains("314"))
        assertTrue(
            MobileUpdateLogic.statusLabel(offer, 315).contains("já é o mais novo")
        )
        assertEquals(
            "jarvis-mobile-build-315.apk",
            MobileUpdateLogic.fileName(offer)
        )
    }

    @Test
    fun parseLatestMobileReleasePicksHighestMobileBuild() {
        val list = "[" +
            releaseJson(tag = "mobile-build-314") + "," +
            releaseJson(tag = "v9.9.9") + "," +
            releaseJson(tag = "mobile-build-320", draft = true) + "," +
            releaseJson(tag = "mobile-build-316") + "]"
        val parsed = MobileUpdateLogic.parseLatestMobileRelease(list)
        assertTrue(parsed is MobileReleaseParse.Ok)
        assertEquals(316, (parsed as MobileReleaseParse.Ok).offer.build)
    }

    @Test
    fun parseLatestMobileReleaseRejectsMalformedHighestInsteadOfFallingBack() {
        val list = "[" +
            releaseJson(tag = "mobile-build-314") + "," +
            releaseJson(tag = "mobile-build-316", size = 10) + "]"
        val parsed = MobileUpdateLogic.parseLatestMobileRelease(list)
        assertTrue(parsed is MobileReleaseParse.Rejected)
        assertTrue(
            (parsed as MobileReleaseParse.Rejected).reason.contains("tamanho")
        )
    }
}
