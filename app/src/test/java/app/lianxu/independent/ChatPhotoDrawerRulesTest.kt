package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class ChatPhotoDrawerRulesTest {
    private fun item(id: Long, kind: MediaKind = MediaKind.IMAGE, size: Long = 1_000_000, duration: Long = 0) =
        DeviceMediaItem(
            id = id, uriString = "content://media/$id", mime = if (kind == MediaKind.VIDEO) "video/mp4" else "image/jpeg",
            kind = kind, sizeBytes = size, durationMillis = duration, bucketId = "b", bucketName = "相机",
        )

    private fun mapOfItems(vararg items: DeviceMediaItem) = items.associateBy { it.key }

    @Test fun multiSelectCapsAtNineAndNumbersShiftAfterMiddleRemoval() {
        val items = (1L..12L).map { item(it) }
        val lookup = items.associateBy { it.key }
        var selected = emptyList<String>()
        for (i in 1..9) selected = ChatPhotoDrawerRules.toggle(selected, lookup, items[i - 1].key)
        assertEquals(9, selected.size)
        assertEquals(1, ChatPhotoDrawerRules.order(selected, items[0].key))
        assertEquals(5, ChatPhotoDrawerRules.order(selected, items[4].key))
        assertEquals(9, ChatPhotoDrawerRules.order(selected, items[8].key))
        // 10th is rejected while full.
        selected = ChatPhotoDrawerRules.toggle(selected, lookup, items[9].key)
        assertEquals(9, selected.size)
        // Cancel #5: following items automatically shift down.
        selected = ChatPhotoDrawerRules.toggle(selected, lookup, items[4].key)
        assertEquals(8, selected.size)
        assertEquals(4, ChatPhotoDrawerRules.order(selected, items[3].key))
        assertEquals(5, ChatPhotoDrawerRules.order(selected, items[5].key))
        assertEquals(8, ChatPhotoDrawerRules.order(selected, items[8].key))
        assertNull(ChatPhotoDrawerRules.order(selected, items[4].key))
        // Remaining slot can take the rejected 10th item.
        selected = ChatPhotoDrawerRules.toggle(selected, lookup, items[9].key)
        assertEquals(9, selected.size)
        assertEquals(9, ChatPhotoDrawerRules.order(selected, items[9].key))
    }

    @Test fun videoAndImagesAreMutuallyExclusiveAndLimitSupportsReserveSlots() {
        val img = item(1)
        val img2 = item(2)
        val video = item(3, MediaKind.VIDEO, duration = 9_000)
        val lookup = mapOfItems(img, img2, video)
        var selected = listOf(img.key)
        assertFalse(ChatPhotoDrawerRules.selectable(selected, lookup, video.key))
        assertEquals(selected, ChatPhotoDrawerRules.toggle(selected, lookup, video.key))
        selected = ChatPhotoDrawerRules.toggle(selected, lookup, video.key)
        assertEquals(listOf(img.key), selected)
        // Video selected: images unavailable, video still deselectable.
        var withVideo = listOf(video.key)
        assertFalse(ChatPhotoDrawerRules.selectable(withVideo, lookup, img.key))
        assertEquals(withVideo, ChatPhotoDrawerRules.toggle(withVideo, lookup, img.key))
        assertEquals(emptyList<String>(), ChatPhotoDrawerRules.toggle(withVideo, lookup, video.key))
        withVideo = emptyList()
        // Reserve limit (e.g. composer already has 7 photos -> 2 slots left).
        var limited = emptyList<String>()
        limited = ChatPhotoDrawerRules.toggle(limited, lookup, img.key, limit = 2)
        assertTrue(ChatPhotoDrawerRules.selectable(limited, lookup, img2.key, limit = 2))
        limited = ChatPhotoDrawerRules.toggle(limited, lookup, img2.key, limit = 2)
        assertEquals(2, limited.size)
        assertFalse("at reserved limit", ChatPhotoDrawerRules.selectable(limited, lookup, video.key, limit = 2))
        assertEquals(limited, ChatPhotoDrawerRules.toggle(limited, lookup, video.key, limit = 2))
        assertEquals(emptyList<String>(), ChatPhotoDrawerRules.toggle(emptyList(), lookup, img.key, limit = 0))
    }

    @Test fun labelsAndSizeFormattingFollowFinalCopy() {
        assertEquals("预览", ChatPhotoDrawerRules.previewLabel(0))
        assertEquals("预览", ChatPhotoDrawerRules.previewLabel(1))
        assertEquals("预览 (3)", ChatPhotoDrawerRules.previewLabel(3))
        assertEquals("完成", ChatPhotoDrawerRules.completeLabel(0))
        assertEquals("完成 (2)", ChatPhotoDrawerRules.completeLabel(2))
        assertEquals("2.4M", ChatPhotoDrawerRules.formatSize(2_400_000))
        assertEquals("680K", ChatPhotoDrawerRules.formatSize(680_000))
        assertEquals("512B", ChatPhotoDrawerRules.formatSize(512))
        assertEquals("5.3M", ChatPhotoDrawerRules.formatSize(5_300_000))
        assertEquals("0:09", formatVideoDuration(9_000))
        assertEquals("1:01", formatVideoDuration(61_000))
    }

    @Test fun originalLabelHandlesImagesVideoAndEmptySelection() {
        val img1 = item(1, size = 2_400_000)
        val img2 = item(2, size = 2_900_000)
        val video = item(3, MediaKind.VIDEO, size = 6_200_000)
        val lookup = mapOfItems(img1, img2, video)
        assertEquals("原图", ChatPhotoDrawerRules.originalLabel(emptyList(), lookup, false))
        assertFalse(ChatPhotoDrawerRules.originalEnabled(emptyList(), lookup))
        assertTrue(ChatPhotoDrawerRules.originalEnabled(listOf(img1.key), lookup))
        assertEquals("原图", ChatPhotoDrawerRules.originalLabel(listOf(img1.key), lookup, false))
        assertEquals("原图 2.4M", ChatPhotoDrawerRules.originalLabel(listOf(img1.key), lookup, true))
        assertEquals("原图 5.3M", ChatPhotoDrawerRules.originalLabel(listOf(img1.key, img2.key), lookup, true))
        assertFalse(ChatPhotoDrawerRules.originalEnabled(listOf(video.key), lookup))
        assertEquals("6.2M", ChatPhotoDrawerRules.originalLabel(listOf(video.key), lookup, true))
        assertEquals("原图 2.4M", ChatPhotoDrawerRules.previewOriginalLabel(listOf(img1.key, img2.key), lookup, true, img1.key))
    }

    @Test fun batchLimitAndOriginalFallbackNotifyWithoutDroppingDraft() {
        val big = item(1, size = 25_000_000)
        val slight = item(2, size = 20_000_001)
        val ok = item(3, size = 20_000_000)
        val video = item(4, MediaKind.VIDEO, size = 99_000_000)
        assertNull(ChatPhotoDrawerRules.originalFallbackNoticeOfItems(listOf(ok), true))
        val notice = ChatPhotoDrawerRules.originalFallbackNoticeOfItems(listOf(big, slight, ok, video), true)
        assertNotNull(notice)
        assertTrue(notice!!.contains("20 MB"))
        assertTrue(notice.contains("2"))
        assertNull(ChatPhotoDrawerRules.originalFallbackNoticeOfItems(listOf(big), false))
        // 9 x 4MB: normal HD fits under 32MiB estimate, original batch exceeds it.
        val fourMeg = (1L..9L).map { item(it, size = 4_000_000) }
        assertFalse(ChatPhotoDrawerRules.batchTooLargeOfItems(fourMeg, false))
        assertTrue(ChatPhotoDrawerRules.batchTooLargeOfItems(fourMeg, true))
        // Video batches never use the image request body ceiling.
        assertFalse(ChatPhotoDrawerRules.batchTooLargeOfItems(listOf(video), true))
    }

    @Test fun batchAndMergeProblemsReturnClearMessages() {
        val small = PendingChatImage("image/jpeg", ByteArray(100), 10, 10)
        val video = PendingChatImage("video/mp4", ByteArray(100), 10, 10)
        try {
            val nine = List(9) { PendingChatImage("image/jpeg", ByteArray(10), 10, 10) }
            try {
                assertNull(ChatPhotoDrawerRules.batchProblem(nine, false))
                assertTrue(ChatPhotoDrawerRules.batchProblem(nine + small, false)!!.contains("9"))
                val mixed = ChatPhotoDrawerRules.batchProblem(listOf(small, video), false)
                assertNotNull(mixed)
                assertTrue(mixed!!.contains("视频"))
                assertNotNull(ChatPhotoDrawerRules.mergeProblem(listOf(small), listOf(video), false))
                assertNull(ChatPhotoDrawerRules.mergeProblem(listOf(small), listOf(small), false))
            } finally {
                nine.forEach { it.close() }
            }
        } finally {
            small.close(); video.close()
        }
    }

    @Test fun accessMappingCoversAndroid8To16AndPartialGrant() {
        val legacy = DeviceMediaStore.accessFor(32) { it == "android.permission.READ_EXTERNAL_STORAGE" }
        assertEquals(DeviceMediaAccess(true, true, false), legacy)
        assertTrue(legacy.full)
        val api33ImagesOnly = DeviceMediaStore.accessFor(33) { it == "android.permission.READ_MEDIA_IMAGES" }
        assertEquals(DeviceMediaAccess(true, false, false), api33ImagesOnly)
        assertFalse(api33ImagesOnly.partial)
        val api33VideosOnly = DeviceMediaStore.accessFor(33) { it == "android.permission.READ_MEDIA_VIDEO" }
        assertEquals(DeviceMediaAccess(false, true, false), api33VideosOnly)
        val partial = DeviceMediaStore.accessFor(34) { it == "android.permission.READ_MEDIA_VISUAL_USER_SELECTED" }
        assertEquals(DeviceMediaAccess(true, true, true), partial)
        assertTrue(partial.any)
        assertFalse(partial.full)
        val full34 = DeviceMediaStore.accessFor(34) {
            it == "android.permission.READ_MEDIA_IMAGES" || it == "android.permission.READ_MEDIA_VIDEO" ||
                it == "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        }
        assertEquals(DeviceMediaAccess(true, true, false), full34)
        val none = DeviceMediaStore.accessFor(34) { false }
        assertEquals(DeviceMediaAccess(false, false, false), none)
        assertFalse(none.any)
        assertEquals(3, DeviceMediaStore.defaultPermissions(34).size)
        assertEquals(2, DeviceMediaStore.defaultPermissions(33).size)
        assertEquals(1, DeviceMediaStore.defaultPermissions(26).size)
        assertEquals(80, ChatPhotoDrawerRules.PAGE_SIZE)
    }
}
