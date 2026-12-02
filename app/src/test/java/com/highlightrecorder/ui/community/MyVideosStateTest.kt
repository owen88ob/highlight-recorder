package com.highlightrecorder.ui.community

import com.highlightrecorder.network.MyVideoDto
import com.highlightrecorder.network.MyVideosRes
import com.highlightrecorder.network.MyVideosQuery
import com.highlightrecorder.network.VideoSearchField
import com.highlightrecorder.network.PlayInfoRes
import com.highlightrecorder.network.PlayQualityDto
import com.highlightrecorder.network.RenditionStatusDto
import org.junit.Assert.*
import org.junit.Test

class MyVideosStateTest {
    @Test fun `interaction notification types use clear Chinese labels`() {
        assertEquals("收到点赞", notificationTypeLabel("video_liked"))
        assertEquals("收到评分", notificationTypeLabel("video_rated"))
        assertEquals("收到评论", notificationTypeLabel("video_commented"))
        assertEquals("收到回复", notificationTypeLabel("comment_replied"))
        assertEquals("审核未通过", notificationTypeLabel("video_rejected"))
    }

    @Test fun `switching accounts rejects previous request even when same user logs in again`() {
        val gate = VideoRequestGate()
        gate.switchOwner(VideoAccountKey(1, 1))
        val first = gate.next()
        assertTrue(gate.accepts(first))
        gate.switchOwner(VideoAccountKey(2, 2))
        assertFalse(gate.accepts(first))
        val second = gate.next()
        gate.switchOwner(VideoAccountKey(1, 3))
        assertFalse(gate.accepts(first))
        assertFalse(gate.accepts(second))
    }

    @Test fun `refresh and deletion invalidate older pagination`() {
        val gate = VideoRequestGate()
        gate.switchOwner(VideoAccountKey(1, 1))
        val olderPage = gate.next()
        val refresh = gate.next()
        assertFalse(gate.accepts(olderPage))
        assertTrue(gate.accepts(refresh))
        gate.invalidate()
        assertFalse(gate.accepts(refresh))
    }

    @Test fun `pages merge without duplicates and refresh replaces all pages`() {
        fun item(id: Int) = MyVideoDto(id, "标题$id", "published")
        val page1 = MyVideosRes(listOf(item(4), item(3)), 4, 1, 2)
        val page2 = MyVideosRes(listOf(item(3), item(2)), 4, 2, 2)
        val merged = mergeMyVideos(page1, page2)
        assertEquals(listOf(4, 3, 2), merged.items.map { it.id })
        assertEquals(2, merged.page)
        val refreshed = page1.copy(items = listOf(item(3), item(2)), total = 3)
        assertEquals(refreshed, mergeMyVideos(merged, refreshed))
        assertEquals(page1, mergeMyVideos(page1, page2.copy(page = 3)))
    }

    @Test fun `search survives refresh failure retry and pagination and clearing restarts page one`() {
        val query = MyVideosQuery(" 五杀 ", VideoSearchField.TAGS)
        val searching = MyVideosUiState().forQuery(query)
        assertEquals(MyVideosQuery("五杀", VideoSearchField.TAGS), searching.query)
        assertNull(searching.data)
        val first = MyVideosRes(listOf(MyVideoDto(1, "第一条", "published")), 3, 1, 1)
        val loaded = searching.loaded(first, refresh = true)
        val failed = loaded.copy(loading = false, error = "网络异常", failedPage = 2)
        val second = first.copy(items = listOf(MyVideoDto(2, "第二条", "published")), page = 2)
        val paged = failed.loaded(second, refresh = false)
        assertEquals(searching.query, paged.query)
        assertEquals(listOf(1, 2), paged.data!!.items.map { it.id })
        assertNull(paged.error)
        assertNull(paged.failedPage)
        val refreshed = paged.loaded(first, refresh = true)
        assertEquals(searching.query, refreshed.query)
        assertEquals(listOf(1), refreshed.data!!.items.map { it.id })
        assertEquals(refreshed, refreshed.forQuery(query))
        val cleared = refreshed.forQuery(MyVideosQuery("", VideoSearchField.TAGS))
        assertEquals("", cleared.query.q)
        assertEquals(VideoSearchField.TAGS, cleared.query.searchField)
        assertNull(cleared.data)
        val changedField = refreshed.forQuery(MyVideosQuery("五杀", VideoSearchField.TITLE))
        assertNull(changedField.data)
        assertEquals(VideoSearchField.TITLE, changedField.query.searchField)
    }

    @Test fun `changing search rejects previous pages without weakening account generations`() {
        val gate = VideoRequestGate()
        gate.switchOwner(VideoAccountKey(7, 4))
        val oldPage = gate.next()
        gate.invalidate()
        val newSearch = gate.next()
        assertFalse(gate.accepts(oldPage))
        assertTrue(gate.accepts(newSearch))
        gate.switchOwner(VideoAccountKey(7, 5))
        assertFalse(gate.accepts(newSearch))
    }

    @Test fun `first ready rendition uses expected labels as denominator`() {
        val video = MyVideoDto(42, "转码中", "transcoding",
            renditions = listOf(RenditionStatusDto("480p", "ready")),
            expectedLabels = listOf("480p", "720p", "1080p"))
        assertEquals("1/3 档就绪", video.readyProgressText())
        assertEquals("1 档就绪", video.copy(expectedLabels = emptyList()).readyProgressText())
        assertEquals("1 档就绪", video.copy(expectedLabels = null).readyProgressText())
    }

    @Test fun `processing videos trigger auto refresh and terminal states stop it`() {
        listOf("uploading", "transcoding", "moderating", "pending_review").forEach {
            assertTrue("应视为处理中: $it", isProcessingVideoStatus(it))
        }
        listOf("published", "failed", "rejected", "takedown", "taken_down").forEach {
            assertFalse("应为终态: $it", isProcessingVideoStatus(it))
        }
        fun page(vararg statuses: String) =
            MyVideosRes(statuses.mapIndexed { i, s -> MyVideoDto(i, "标题$i", s) }, statuses.size, 1, 12)
        assertTrue(page("published", "transcoding").hasProcessingVideos())
        assertTrue(page("moderating").hasProcessingVideos())
        assertFalse(page("published", "failed", "rejected").hasProcessingVideos())
        assertFalse(MyVideosRes(emptyList(), 0, 1, 12).hasProcessingVideos())
    }

    @Test fun `quality selection preserves available quality and falls back only to playable urls`() {
        val info = PlayInfoRes(42, "moderating", "1080p", qualities = listOf(
            PlayQualityDto("480p", url = "https://media.example/480.mp4?signature=test"),
            PlayQualityDto("1080p", url = null),
            PlayQualityDto("1440p", url = "https://media.example/1440.mp4?signature=test"),
        ))
        assertEquals("1440p", info.preferredQuality("1440p"))
        assertEquals("480p", info.preferredQuality("1080p"))
        assertEquals(2, info.playableQualities().size)
        assertNull(info.copy(qualities = emptyList()).preferredQuality(null))
    }
}
