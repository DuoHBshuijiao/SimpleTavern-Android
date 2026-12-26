package com.simpletavern.app.ui

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

class LocalFontTest {
    @get:Rule val folder = TemporaryFolder()
    private val target get() = File(folder.root, "reading-font.sfnt")
    private val store get() = ReadingFontFile(target)

    // Only the SFNT directory is synthetic. The tests supply the platform decoder's result.
    private fun directory(tag: Int) = ByteBuffer.allocate(28).putInt(tag).putShort(1).array()

    @Test fun ttfAndOtfReplaceOnlyThePrivateCopyAndCanBeRemoved() {
        assertNull(store.load { it.readBytes() })
        for (tag in listOf(0x00010000, 0x4f54544f)) {
            val input = directory(tag)
            val installed = store.install(input.inputStream()) { it.readBytes() }
            assertArrayEquals(input, installed)
            assertArrayEquals(input, store.load { it.readBytes() })
            assertEquals(listOf(target), folder.root.listFiles()!!.toList())
        }
        store.remove()
        assertNull(store.load { it.readBytes() })
    }

    @Test fun badSignatureIncompleteDirectoryAndFailedDecodePreserveTheExistingCopy() {
        val old = directory(0x00010000)
        target.writeBytes(old)
        for (bad in listOf(directory(0x74746366), directory(0x774f4646), old.copyOf(16), ByteArray(0))) {
            assertThrows(IOException::class.java) {
                store.install<String>(bad.inputStream()) { error("Invalid data reached the platform decoder") }
            }
        }
        assertThrows(IOException::class.java) {
            store.install<String>(directory(0x4f54544f).inputStream()) { null }
        }
        assertArrayEquals(old, target.readBytes())
        assertEquals(listOf(target), folder.root.listFiles()!!.toList())
    }

    @Test fun oversizedStreamStopsEarlyAndClosesWithoutLosingPreviousFont() {
        val old = directory(0x00010000)
        target.writeBytes(old)
        val source = object : InputStream() {
            var closed = false
            var total = 0
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                total += len
                check(total < 34 * 1024 * 1024)
                return len
            }
            override fun close() { closed = true }
        }
        assertThrows(IOException::class.java) { store.install<Long>(source) { it.length() } }
        assertTrue(source.closed)
        assertTrue(source.total > 32 * 1024 * 1024)
        assertArrayEquals(old, target.readBytes())
        assertEquals(listOf(target), folder.root.listFiles()!!.toList())
    }
}
