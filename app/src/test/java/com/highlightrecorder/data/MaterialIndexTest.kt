package com.highlightrecorder.data

import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MaterialIndexTest {
    private class MemoryStorage : MaterialIndexStorage {
        var bytes: ByteArray? = null
        var failWrites = false
        override fun read(): ByteArray? = bytes?.copyOf()
        override fun write(bytes: ByteArray) {
            if (failWrites) throw java.io.IOException("injected index write failure")
            this.bytes = bytes.copyOf()
        }
    }

    private fun record(key: String = UUID.randomUUID().toString(), id: Long = -1L) = MaterialRecord(
        key = key, id = id, filename = "$key.mp4", name = "synthetic.mp4",
        durationMs = 1000, sizeBytes = 128, createdAtMs = 100,
    )

    @Test fun `every failed mutation leaves memory and disk at previous snapshot`() {
        val storage = MemoryStorage()
        val index = MaterialIndex(File("unused"), storage)
        val original = record()
        index.put(original)
        index.update(original.key) { it.copy(exportOperation = "operation-1") }
        val persisted = storage.bytes!!.copyOf()
        storage.failWrites = true

        assertThrows(java.io.IOException::class.java) { index.update(original.key) { it.copy(trashedAtMs = 99) } }
        assertEquals(0L, index.get(original.key)!!.trashedAtMs)
        assertThrows(java.io.IOException::class.java) { index.remove(original.key) }
        assertEquals(0L, index.get(original.key)!!.trashedAtMs)
        assertThrows(java.io.IOException::class.java) { index.put(record(id = -2L)) }
        assertEquals(1, index.snapshot().size)
        assertThrows(java.io.IOException::class.java) { index.deletePermanently(original.key) }
        assertTrue(index.get(original.key) != null)
        assertThrows(java.io.IOException::class.java) { index.allocateId() }
        assertTrue(storage.bytes!!.contentEquals(persisted))
        storage.failWrites = false
        assertEquals(-1L, index.allocateId())
        assertEquals(-2L, index.allocateId())
    }

    @Test fun `reload preserves durable identity and interrupted operations`() {
        val storage = MemoryStorage()
        val first = MaterialIndex(File("unused"), storage)
        val original = record()
        first.put(original.copy(exportOperation = "resume-me"))
        assertEquals(-1L, first.allocateId())
        val reloaded = MaterialIndex(File("unused"), storage)
        assertEquals("resume-me", reloaded.get(original.key)!!.exportOperation)
        assertEquals(-2L, reloaded.allocateId())
    }

    @Test fun `corrupt or newer data never becomes an empty library`() {
        val corrupt = MemoryStorage().apply { bytes = "{bad".toByteArray() }
        assertThrows(IllegalStateException::class.java) { MaterialIndex(File("unused"), corrupt).snapshot() }
        val newer = MemoryStorage().apply { bytes = """{"version":2,"items":[]}""".toByteArray() }
        assertThrows(IllegalStateException::class.java) { MaterialIndex(File("unused"), newer).snapshot() }
    }

    @Test fun `identity cannot change and duplicate aliases are rejected`() {
        val index = MaterialIndex(File("unused"), MemoryStorage())
        val original = record()
        index.put(original)
        assertThrows(IllegalArgumentException::class.java) {
            index.update(original.key) { it.copy(id = -2L) }
        }
        assertThrows(IllegalArgumentException::class.java) { index.put(record(id = original.id)) }
        assertThrows(IllegalArgumentException::class.java) { index.put(original.copy(filename = "../escape.mp4")) }
    }

    @Test fun `only app export media identifiers are accepted as associations`() {
        val uuid = UUID.randomUUID().toString()
        assertTrue(MaterialIndex.isOwnedMediaUri("content://media/external/video/media/123"))
        assertTrue(MaterialIndex.isOwnedMediaUri("file:///storage/emulated/0/Movies/高光回录/高光_$uuid.mp4"))
        assertTrue(MaterialIndex.isOwnedMediaUri("file:///storage/emulated/0/Movies/高光回录/回收站/高光_$uuid.mp4"))
        assertFalse(MaterialIndex.isOwnedMediaUri("content://other/external/video/media/123"))
        assertFalse(MaterialIndex.isOwnedMediaUri("file:///storage/emulated/0/Movies/其他/高光_$uuid.mp4"))
        assertFalse(MaterialIndex.isOwnedMediaUri("file:///storage/emulated/0/Movies/高光回录/other.mp4"))
        assertFalse(MaterialIndex.isOwnedMediaUri("not a uri"))
    }
}
