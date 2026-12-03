package app.lianxu.independent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicateModelNameTest {
    @Test fun firstCopyKeepsTheOriginalName() {
        assertEquals("聊天 · 副本", duplicateModelName("聊天", listOf("聊天")))
    }

    @Test fun copiesUseTheFirstAvailableNumber() {
        val names = mutableListOf("聊天", "聊天 · 副本")
        assertEquals("聊天 · 副本 2", duplicateModelName("聊天", names))
        names.add("聊天 · 副本 2")
        assertEquals("聊天 · 副本 3", duplicateModelName("聊天", names))
    }

    @Test fun copyingACopyUsesTheSameRoot() {
        val names = listOf("聊天 · 副本", "聊天 · 副本 2")
        for (source in names) assertEquals("聊天 · 副本 3", duplicateModelName(source, names))
    }

    @Test fun longNamesKeepTheEntireDistinctSuffix() {
        for (root in listOf("叙".repeat(60), "a".repeat(60), "🌟".repeat(30))) {
            val names = mutableListOf(root)
            for (i in 1..12) {
                val copy = duplicateModelName(root, names)
                val suffix = if (i == 1) " · 副本" else " · 副本 $i"
                assertTrue(copy.length <= 60 && copy.endsWith(suffix) && copy !in names)
                assertTrue(root.startsWith(copy.removeSuffix(suffix)))
                names.add(copy)
            }
        }
    }
}
