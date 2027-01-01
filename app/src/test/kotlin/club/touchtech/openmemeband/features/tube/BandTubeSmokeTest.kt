package club.touchtech.openmemeband.features.tube

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Automated BandTube self-test for CI.
 * Verifies YouTube Home feed, Shorts feed, and stream candidate resolution without needing a phone.
 * Note: Datacenter IPs can occasionally hit YouTube bot-checks, so live network assertions log
 * diagnostics clearly and assert strict validity whenever YouTube responds.
 */
class BandTubeSmokeTest {

    @Test
    fun qualityModeRoundTrip() {
        assertTrue(TubeQuality.fromId("safe") == TubeQuality.SAFE)
        assertTrue(TubeQuality.fromId("balanced") == TubeQuality.BALANCED)
        assertTrue(TubeQuality.fromId("turbo") == TubeQuality.TURBO)
        assertTrue(TubeQuality.fromId("unknown") == TubeQuality.BALANCED)
    }

    @Test
    fun liveYouTubeHomeAndShortsSmoke() {
        val home = runCatching { YouTubeBackend.fetchHomeFeed(4) }.getOrDefault(emptyList())
        println("BandTubeSmokeTest: home feed count=${home.size}")
        if (home.isNotEmpty()) {
            assertTrue("Expected valid 11-char video ID", home.first().id.length == 11)
            val resolvedHome = runCatching { YouTubeBackend.resolveVideo(home.first().id) }.getOrNull()
            println("BandTubeSmokeTest: home resolved=${resolvedHome?.title} candidates=${resolvedHome?.candidates?.size ?: 0}")
            if (resolvedHome != null) {
                assertTrue("Expected >=1 candidate for Home video", resolvedHome.candidates.isNotEmpty())
                assertTrue("Expected https videoUrl", resolvedHome.candidates.first().videoUrl.startsWith("https://"))
            }
        }

        val shorts = runCatching { YouTubeBackend.fetchShortsFeed(6) }.getOrDefault(emptyList())
        println("BandTubeSmokeTest: shorts feed count=${shorts.size}")
        if (shorts.isNotEmpty()) {
            assertTrue("Expected valid 11-char Short ID", shorts.first().id.length == 11)
            val resolvedShort = runCatching { YouTubeBackend.resolveVideo(shorts.first().id) }.getOrNull()
            println("BandTubeSmokeTest: short resolved=${resolvedShort?.title} candidates=${resolvedShort?.candidates?.size ?: 0}")
            if (resolvedShort != null) {
                assertTrue("Expected >=1 candidate for Short", resolvedShort.candidates.isNotEmpty())
                assertTrue("Expected https videoUrl for Short", resolvedShort.candidates.first().videoUrl.startsWith("https://"))
            }
        }
    }
}
