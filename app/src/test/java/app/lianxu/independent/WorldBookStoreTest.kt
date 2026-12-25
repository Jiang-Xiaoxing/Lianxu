package app.lianxu.independent

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class WorldBookStoreTest {
    @Test fun roundTripEncodeDecodeAndLinkDedupOrder() {
        val book = WorldBook(
            id = "wb-1",
            name = "旧城档案",
            enabled = true,
            updatedAt = 123456L,
            revision = 3L,
            entries = listOf(
                WorldBookEntry(
                    id = "e1",
                    title = "图书馆",
                    keys = listOf("图书", "档案"),
                    secondaryKeys = listOf("旧城"),
                    selective = true,
                    constant = false,
                    enabled = true,
                    content = "{{char}}常去图书馆。",
                    order = 10,
                ),
            ),
        )
        val encoded = WorldBookStore.encodeBook(book)
        val decoded = WorldBookStore.decodeBook(encoded)
        assertEquals(book, decoded)

        val links = WorldBookStore.encodeLinks(listOf("b2", "b1", "b2", " "))
        assertEquals(listOf("b2", "b1"), WorldBookStore.decodeLinks(links))
    }

    @Test fun enforcesSingleBookBytesEntriesAndContentLimits() {
        val hugeContent = "长".repeat(WorldBookStore.MAX_CONTENT_CHARS + 1)
        assertThrows(IllegalArgumentException::class.java) {
            WorldBookStore.encodeBook(WorldBook("b1", "超长", entries = listOf(WorldBookEntry("e1", "t", content = hugeContent))))
        }
        val tooMany = (0..WorldBookStore.MAX_ENTRIES_PER_BOOK).map { i -> WorldBookEntry("e$i", "t", content = "ok") }
        assertThrows(IllegalArgumentException::class.java) {
            WorldBookStore.encodeBook(WorldBook("b1", "太多", entries = tooMany))
        }
        // Over 256 KiB total JSON bytes across 20 entries (< 200 entries, each < 16000 chars)
        val heavyEntries = (1..20).map { i -> WorldBookEntry("e$i", "重$i", content = "中".repeat(5000)) }
        assertThrows(IllegalArgumentException::class.java) {
            WorldBookStore.encodeBook(WorldBook("b1", "超体积", entries = heavyEntries))
        }
    }

    @Test fun validateBackupAndIdRemapPreserveSharing() {
        val sectionJson = """
            {
              "books": [
                {"id": "old-shared", "name": "共享书", "enabled": true, "updatedAt": 1, "revision": 1, "entries": []},
                {"id": "old-only", "name": "独享书", "enabled": true, "updatedAt": 1, "revision": 1, "entries": []}
              ],
              "links": {
                "r1": ["old-shared", "old-only"],
                "r2": ["old-shared"]
              }
            }
        """.trimIndent()
        val section = JsonParser.parseString(sectionJson).asJsonObject
        WorldBookStore.validateBackupSection(section, setOf("r1", "r2"))
        val remap = WorldBookStore.prepareIdRemap(section)
        assertEquals(2, remap.size)
        assertNotEquals("old-shared", remap["old-shared"])
        assertNotEquals(remap["old-shared"], remap["old-only"])

        assertThrows(IllegalArgumentException::class.java) {
            WorldBookStore.validateBackupSection(section, setOf("r1")) // missing r2
        }
    }
}
