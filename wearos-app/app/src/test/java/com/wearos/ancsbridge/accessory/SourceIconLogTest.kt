package com.wearos.ancsbridge.accessory

import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourceIconLogTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun appendsEntriesToTheSameFile() {
        val directory = temp.root.resolve("WearBridgeLogs")
        SourceIconLog.append(directory, "first entry\n")
        SourceIconLog.append(directory, "second entry\n")
        assertEquals("first entry\nsecond entry\n", directory.resolve("source-icons.log").readText())
    }

    @Test
    fun rotatesAFullFileAndReplacesThePreviousArchive() {
        val directory = temp.root
        val current = directory.resolve("source-icons.log")
        val previous = directory.resolve("source-icons.previous.log")
        previous.writeText("old archive\n")
        current.writeText("most recent archive\n")
        RandomAccessFile(current, "rw").use { it.setLength(1024 * 1024L) }

        SourceIconLog.append(directory, "new entry\n")

        assertEquals("new entry\n", current.readText())
        assertEquals(1024 * 1024L, previous.length())
        assertEquals("most recent archive", previous.bufferedReader().use { it.readLine() })
    }
}
