package com.guny90.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun library() = Library(tmp.root.resolve("library"), MemoryPrefs())

    private fun Library.addBook(hash: String, title: String, pdf: Boolean = false) =
        fileFor(hash, pdf).also { it.writeText(hash); add(it, title) }

    @Test fun newestFirst() {
        val lib = library()
        lib.addBook("a", "A")
        lib.addBook("b", "B", pdf = true)
        assertEquals(listOf("B", "A"), lib.entries().map { it.title })
        assertTrue(lib.entries()[0].isPdf)
    }

    @Test fun addingAgainMovesToTopWithoutDuplicate() {
        val lib = library()
        lib.addBook("a", "A")
        lib.addBook("b", "B")
        lib.touch(lib.entries()[1])
        assertEquals(listOf("A", "B"), lib.entries().map { it.title })
        lib.addBook("b", "B")
        assertEquals(listOf("B", "A"), lib.entries().map { it.title })
    }

    @Test fun keepsTenAndDeletesTheOldestFile() {
        val lib = library()
        val first = lib.addBook("h0", "Book 0")
        for (i in 1..10) lib.addBook("h$i", "Book $i")
        assertEquals(Library.MAX_BOOKS, lib.entries().size)
        assertEquals("Book 10", lib.entries().first().title)
        assertEquals("Book 1", lib.entries().last().title)
        assertFalse(first.exists())
    }

    @Test fun skipsBooksWhoseFileIsGone() {
        val lib = library()
        lib.addBook("a", "A").delete()
        lib.addBook("b", "B")
        assertEquals(listOf("B"), lib.entries().map { it.title })
    }

    @Test fun removeDeletesTheFile() {
        val lib = library()
        val a = lib.addBook("a", "A")
        lib.addBook("b", "B")
        lib.remove(lib.entries()[1])
        assertEquals(listOf("B"), lib.entries().map { it.title })
        assertFalse(a.exists())
    }
}
