package dev.aaa1115910.bv.kaze

import dev.aaa1115910.biliapi.entity.video.Subtitle
import dev.aaa1115910.biliapi.entity.video.SubtitleAiStatus
import dev.aaa1115910.biliapi.entity.video.SubtitleAiType
import dev.aaa1115910.biliapi.entity.video.SubtitleType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KazeOptionsTest {
    private fun options(
        mode: String = "both", source: String = "auto", target: String = "zh-CN",
        address: String = "wss://sub.example.org/kaze"
    ) = KazeOptions(address, "test-token", source, target, mode)

    private fun track(lang: String, id: Long = 1L, url: String = "track") =
        Subtitle(id, lang, lang, url, SubtitleType.CC, SubtitleAiType.Normal, SubtitleAiStatus.None)

    @Test
    fun serviceAddressesShareTheSameVodEndpoint() {
        val base = "wss://sub.example.org/kaze"
        for (path in listOf("", "/", "/ws/vod", "/ws/translate/")) {
            val config = options(address = base + path)
            assertNull(config.problem())
            assertEquals("$base/ws/vod", config.endpoint)
        }
        assertNotNull(options(address = "$base?token=unsafe").problem())
        assertNotNull(options(address = "ws://sub.example.org").problem())
    }

    @Test
    fun onlyUsableTracksInTheRequestedLanguageSuppressAutomaticTranslation() {
        val tracks = listOf(track("zh", id = -1), track("zh-CN", url = ""), track("ai-en"))
        assertTrue(options().needsCaptions(tracks))
        assertFalse(options().needsCaptions(tracks + track("zh-Hant")))
        assertFalse(options("target", target = "en").needsCaptions(tracks))
        assertTrue(options(target = "ja").needsCaptions(tracks))
    }

    @Test
    fun transcriptionUsesAudioLanguageOrAnyAvailableTrackWhenUnknown() {
        val tracks = listOf(track("ja-JP"))
        assertFalse(options("source").needsCaptions(tracks))
        assertFalse(options("source", "ja").needsCaptions(tracks))
        assertTrue(options("source", "en").needsCaptions(tracks))
        assertTrue(options("source").needsCaptions(emptyList()))
    }
}
