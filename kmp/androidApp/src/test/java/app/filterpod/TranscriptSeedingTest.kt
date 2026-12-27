package app.filterpod

import app.filterpod.shared.data.DEFAULT_PROFILES
import app.filterpod.shared.model.Episode
import app.filterpod.shared.model.TranscriptRef
import app.filterpod.shared.model.WordOverride
import app.filterpod.shared.net.Http
import app.filterpod.shared.net.HttpResponse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What a publisher's transcript is allowed to vouch for. */
class TranscriptSeedingTest {

    private fun seed(json: String) = runBlocking {
        val http = object : Http {
            override suspend fun get(url: String, headers: Map<String, String>) =
                HttpResponse(200, emptyMap(), json.encodeToByteArray())
        }
        assertNotNull(
            TranscriptSeeding(http).seed(
                Episode(
                    id = "e", podcastId = "p", guid = "g", title = "t", audioUrl = "https://x/a.mp3",
                    transcripts = listOf(TranscriptRef("https://x/t.json", "application/json")),
                ),
                DEFAULT_PROFILES.first { it.id == "family" },
                listOf(WordOverride("frak", WordOverride.ACTION_BLOCK)),
                durationSec = 60.0,
            ),
        )
    }

    private fun json(body: String) =
        """{"segments":[{"startTime":10,"endTime":14,"body":"$body"},{"startTime":14,"endTime":60,"body":"and so on"}]}"""

    @Test
    fun aFlaggedWordInsideASentenceIsNotDeclaredClean() {
        val seed = seed(json("well frak that then"))
        assertFalse(seed.complete)
        // The sentence is left for the recognizer to look at.
        assertFalse(SpanMath.isAnalyzed(seed.ranges.map { it.toEngine() }, 12.0))
    }

    @Test
    fun aCleanTranscriptCoversPastTheDeclaredEnd() {
        val seed = seed(json("a perfectly nice sentence"))
        assertTrue(seed.complete)
        assertTrue(SpanMath.isAnalyzed(seed.ranges.map { it.toEngine() }, 300.0))
    }

    @Test
    fun selfCensoredWordsAreCaughtWithTheirPunctuation() {
        val compiled = WordMatcher.Compiled(emptyMap(), emptyList(), emptySet(), emptySet())
        fun hits(word: String) = WordMatcher.matchWords(listOf(TimedWord(word, 0.0, 1.0)), compiled).size
        for (word in listOf("f***", "f***,", "f***.", "\"f***\"")) assertEquals(1, hits(word), word)
        for (word in listOf("a,", "I", "f.", "well...")) assertEquals(0, hits(word), word)
    }
}
