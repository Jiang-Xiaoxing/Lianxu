package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class DeviceMediaStoreTest {
    @Test fun permissionSetsAreVersionAware() {
        assertEquals(listOf("android.permission.READ_EXTERNAL_STORAGE"), DeviceMediaStore.defaultPermissions(26).toList())
        assertEquals(listOf("android.permission.READ_EXTERNAL_STORAGE"), DeviceMediaStore.defaultPermissions(32).toList())
        assertEquals(
            listOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO"),
            DeviceMediaStore.defaultPermissions(33).toList(),
        )
        assertEquals(
            listOf(
                "android.permission.READ_MEDIA_IMAGES",
                "android.permission.READ_MEDIA_VIDEO",
                "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
            ),
            DeviceMediaStore.defaultPermissions(34).toList(),
        )
    }

    @Test fun partialAccessIsOnlyReportedForVisualUserSelectedGrant() {
        val visual = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        val p = DeviceMediaStore.accessFor(34) { it == visual }
        assertTrue(p.partial && p.images && p.videos && p.any && !p.full)
        val both = DeviceMediaStore.accessFor(34) {
            it == "android.permission.READ_MEDIA_IMAGES" || it == "android.permission.READ_MEDIA_VIDEO"
        }
        assertFalse(both.partial)
        assertTrue(both.full)
        assertFalse(DeviceMediaStore.accessFor(33) { it == visual }.any)
        assertFalse(DeviceMediaStore.accessFor(26) { false }.any)
    }

    @Test fun originalThresholdAndShapeEstimatesMatchImagePolicy() {
        val over = listOf(
            ChatPhotoDrawerRules.BatchShape(video = false, sizeBytes = ImagePolicy.ORIGINAL_LIMIT + 1L),
            ChatPhotoDrawerRules.BatchShape(video = false, sizeBytes = ImagePolicy.HD_SOFT_LIMIT.toLong()),
        )
        assertFalse(ChatPhotoDrawerRules.batchTooLargeOfShapes(over, false))
        assertTrue(ChatPhotoDrawerRules.batchTooLargeOfShapes(List(9) { ChatPhotoDrawerRules.BatchShape(false, 4_000_000) }, true))
        assertFalse(ChatPhotoDrawerRules.batchTooLargeOfShapes(List(9) { ChatPhotoDrawerRules.BatchShape(false, 4_000_000) }, false))
    }

    @Test fun durationBadgeUsesCompactMinuteSecondFormat() {
        assertEquals("0:00", formatVideoDuration(0))
        assertEquals("0:09", formatVideoDuration(9_999))
        assertEquals("2:05", formatVideoDuration(125_000))
    }

    private fun media(id: Long, kind: MediaKind = MediaKind.IMAGE, date: Long = id) = DeviceMediaItem(
        id = id, uriString = "content://media/$id", mime = if (kind == MediaKind.IMAGE) "image/jpeg" else "video/mp4",
        kind = kind, sizeBytes = 1000, dateModified = date,
    )

    @Test fun singleKindAlbumWith81PhotosReportsHasMoreAndExposesThe81st() {
        val images = (1L..81L).map { media(it) }
        val first = mergeDeviceMediaPage(images, emptyList(), 0, 80)
        assertEquals(80, first.items.size)
        assertTrue("81st photo must be signalled by hasMore", first.hasMore)
        assertEquals(81L, first.items.first().id)
        assertEquals(2L, first.items.last().id)
        val second = mergeDeviceMediaPage(images, emptyList(), 80, 80)
        assertEquals(1, second.items.size)
        assertEquals(1L, second.items.single().id)
        assertFalse(second.hasMore)
    }

    @Test fun mixedMediaPageKeepsGlobalOrderAndBoundaryFlag() {
        val images = listOf(media(10, MediaKind.IMAGE, 100), media(11, MediaKind.IMAGE, 80))
        val videos = listOf(media(20, MediaKind.VIDEO, 90), media(21, MediaKind.VIDEO, 70))
        val first = mergeDeviceMediaPage(images, videos, 0, 2)
        assertEquals(listOf(10L, 20L), first.items.map { it.id })
        assertTrue(first.hasMore)
        val second = mergeDeviceMediaPage(images, videos, 2, 2)
        assertEquals(listOf(11L, 21L), second.items.map { it.id })
        assertFalse(second.hasMore)
        assertEquals(emptyList<DeviceMediaItem>(), mergeDeviceMediaPage(images, videos, 4, 2).items)
    }

    @Test fun legacyPreviewSampleSizeBoundsEdgeAndPixels() {
        assertEquals(1, previewSampleSize(1600, 1600))
        assertEquals(2, previewSampleSize(1601, 100))
        assertEquals(2, previewSampleSize(100, 1601))
        assertEquals(4, previewSampleSize(4000, 3000))
        val sample = previewSampleSize(12000, 9000)
        assertEquals(8, sample)
        assertTrue(12000 / sample <= 1600 && 9000 / sample <= 1600)
        assertTrue((12000 / sample).toLong() * (9000 / sample).toLong() <= 1600L * 1600L)
        assertEquals(1, previewSampleSize(0, 500))
        assertEquals(1, previewSampleSize(500, -1))
    }

    @Test fun legacyPreviewReopensFreshStreamForSampledDecodeWithoutThumbnailFallback() {
        val opened = mutableListOf<Int>()
        val closed = mutableListOf<Int>()
        var opens = 0
        fun open(): InputStream {
            val id = ++opens
            opened += id
            return object : ByteArrayInputStream(byteArrayOf(9, 8, 7, 6)) {
                override fun close() {
                    closed += id
                    super.close()
                }
            }
        }
        val samples = mutableListOf<Int>()
        val decoded = legacyPreviewTwoPass(
            open = ::open,
            readBounds = { stream -> stream.read(); 4000 to 3000 },
            decodeSampled = { stream, sample ->
                samples += sample
                stream.readAllBytes().size
            },
        )
        assertEquals("bounds probe must open stream #1 and sampled decode must reopen stream #2", listOf(1, 2), opened)
        assertEquals("both the bounds stream and sampled stream must be closed", listOf(1, 2), closed)
        assertEquals("4000x3000 must decode with inSampleSize=4", listOf(4), samples)
        assertEquals("sampled decode result must be returned instead of thumbnail fallback", 4, decoded)
    }

    @Test fun lateCancelledImportCannotClearNewerImportOwner() {
        val lifecycle = ChatPhotoImportGeneration()
        val a = lifecycle.next()
        assertTrue(lifecycle.isCurrent(a))
        lifecycle.cancel()
        val b = lifecycle.next()
        assertFalse("A's late finally must not own B", lifecycle.isCurrent(a))
        assertTrue(lifecycle.isCurrent(b))
        lifecycle.cancel()
        assertFalse(lifecycle.isCurrent(b))
        assertTrue("new import after cancel is current again", lifecycle.isCurrent(lifecycle.next()))
    }
}
