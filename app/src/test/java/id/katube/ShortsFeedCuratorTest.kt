package id.katube

import id.katube.data.model.VideoItem
import id.katube.ui.shorts.ShortsFeedCurator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortsFeedCuratorTest {

    private fun shortItem(
        id: String,
        durationSeconds: Long = 35L,
        isShort: Boolean = true,
        isLive: Boolean = false,
        isMix: Boolean = false,
        url: String = "https://www.youtube.com/shorts/$id",
    ) = VideoItem(
        id = id,
        url = url,
        title = "Shorts $id",
        uploaderName = "Creator $id",
        durationSeconds = durationSeconds,
        isShort = isShort,
        isLive = isLive,
        isMix = isMix,
    )

    @Test
    fun `isGenuineShortCandidate keeps short clips and rejects long videos live streams and mixes`() {
        assertTrue(ShortsFeedCurator.isGenuineShortCandidate(shortItem("sh01", durationSeconds = 45L, isShort = true)))
        assertTrue(
            ShortsFeedCurator.isGenuineShortCandidate(
                shortItem("sh02", durationSeconds = 58L, isShort = false, url = "https://www.youtube.com/watch?v=sh02")
            )
        )
        assertFalse(
            ShortsFeedCurator.isGenuineShortCandidate(
                shortItem("long01", durationSeconds = 600L, isShort = false, url = "https://www.youtube.com/watch?v=long01")
            )
        )
        assertFalse(ShortsFeedCurator.isGenuineShortCandidate(shortItem("live01", durationSeconds = 0L, isLive = true)))
        assertFalse(ShortsFeedCurator.isGenuineShortCandidate(shortItem("mix01", durationSeconds = 30L, isMix = true)))
    }

    @Test
    fun `interleaveTopicBatches rotates across topics and deduplicates IDs`() {
        val topicA = listOf(shortItem("a1"), shortItem("a2"), shortItem("dup1"))
        val topicB = listOf(shortItem("b1"), shortItem("dup1"), shortItem("b2"))
        val topicC = listOf(shortItem("c1"))

        val interleaved = ShortsFeedCurator.interleaveTopicBatches(listOf(topicA, topicB, topicC))

        assertEquals(listOf("a1", "b1", "c1", "a2", "dup1", "b2"), interleaved.map { it.id })
    }

    @Test
    fun `curateShortsBatch removes seen and existing shorts while interleaving fresh topics`() {
        val batchNewest = listOf(shortItem("seen1"), shortItem("newA1"), shortItem("exist1"), shortItem("newA2"))
        val batchVaried = listOf(shortItem("newB1"), shortItem("longVid", durationSeconds = 420L, isShort = false), shortItem("newB2"))

        val curated = ShortsFeedCurator.curateShortsBatch(
            batches = listOf(batchNewest, batchVaried),
            existingIds = setOf("exist1"),
            seenShortIds = setOf("seen1"),
        )

        assertEquals(listOf("newA1", "newB1", "newA2", "newB2"), curated.map { it.id })
        assertFalse(curated.any { it.id == "seen1" })
        assertFalse(curated.any { it.id == "exist1" })
        assertFalse(curated.any { it.id == "longVid" })
    }
}
