package com.highlightrecorder.data

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MaterialStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Storage : MaterialIndexStorage {
        var bytes: ByteArray? = null
        var fail = false
        var failOnAssociation = false
        var failFinalDelete = false
        override fun read(): ByteArray? = bytes
        override fun write(bytes: ByteArray) {
            val finalDelete = failFinalDelete && org.json.JSONObject(String(bytes)).getJSONArray("items").length() == 0
            if (finalDelete) failFinalDelete = false
            if (fail || finalDelete || (failOnAssociation && String(bytes).contains("\"exportedUri\""))) {
                throw IOException("injected finalDelete=$finalDelete flag=$failFinalDelete json=${String(bytes)}")
            }
            this.bytes = bytes
        }
    }

    private class Exports : MaterialExportTarget {
        val targets = LinkedHashMap<Uri, PendingExport>()
        val copied = mutableListOf<Uri>()
        val deleted = mutableListOf<Uri>()
        var copies = 0
        var failCopy = false
        override fun exists(uri: Uri) = uri in targets
        override fun find(name: String, relativePath: String) = targets.values.lastOrNull()
        override fun create(name: String, relativePath: String): Uri {
            val uri = Uri.parse("content://media/external/video/media/${++copies}")
            targets[uri] = PendingExport(uri, true, 0)
            return uri
        }
        override fun copy(source: File, uri: Uri) {
            if (failCopy) throw IOException("interrupted copy")
            copied += uri
        }
        override fun publish(uri: Uri, expectedBytes: Long) {
            targets[uri] = PendingExport(uri, false, expectedBytes)
        }
        override fun delete(uri: Uri) { deleted += uri; targets.remove(uri) }
    }

    private lateinit var fixtureExports: Exports

    private fun fixture(): Triple<MaterialStore, Storage, File> {
        org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java, "SDK_INT", 35)
        val root = temporary.newFolder("material-test")
        val storage = Storage()
        val index = MaterialIndex(root, storage)
        val app = RuntimeEnvironment.getApplication()
        val context = object : ContextWrapper(app) {
            override fun getFilesDir(): File = root
        }
        fixtureExports = Exports()
        return Triple(MaterialStore(context, index, fixtureExports), storage, root)
    }

    private fun add(store: MaterialStore, root: File): VideoItem {
        val record = MaterialRecord(
            UUID.randomUUID().toString(), store.index.allocateId(), "", "synthetic", 100, 4, 100,
        ).let { it.copy(filename = "${it.key}.mp4") }
        val media = File(root, "material-box/media").apply { mkdirs() }
        File(media, record.filename).writeBytes(byteArrayOf(1, 2, 3, 4))
        store.index.put(record)
        return checkNotNull(store.get(record.key))
    }

    @Test fun `index failure after publishing retains the export for retry`() = runTest {
        val (store, storage, root) = fixture()
        val source = add(store, root)
        val exports = Exports()
        val exporting = MaterialStore(storeContext(root), store.index, exports)
        storage.failOnAssociation = true
        assertNull(exporting.exportToAlbum(source))
        assertTrue(exports.targets.size == 1)
        assertTrue(exports.deleted.isEmpty())
        assertNotNull(store.index.get(source.sourceKey)?.exportOperation)
        storage.failOnAssociation = false
        val result = exporting.exportToAlbum(source)
        assertEquals(source.id, result?.id)
        assertEquals(source.uri, result?.uri)
        assertEquals(1, exports.copies)
        assertEquals(1, exports.copied.size)
        assertTrue(store.hasExport(exports.targets.keys.single()))
    }

    @Test fun `interrupted copy only removes its own pending row and retry copies once`() = runTest {
        val (store, _, root) = fixture()
        org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java, "SDK_INT", 35)
        val source = add(store, root)
        val exports = Exports().apply { failCopy = true }
        val exporting = MaterialStore(storeContext(root), store.index, exports)
        assertNull(exporting.exportToAlbum(source))
        assertEquals(1, exports.deleted.size)
        assertTrue(exports.targets.isEmpty())
        assertTrue(File(source.filePath!!).isFile)
        exports.failCopy = false
        assertEquals(source.uri, exporting.exportToAlbum(source)?.uri)
        assertEquals(source.uri, exporting.exportToAlbum(source)?.uri)
        assertEquals(2, exports.copies) // Failed new row was removed; retry allocates one replacement.
    }

    @Test fun `process interruption retains pending target and retry resumes it`() = runTest {
        val (store, _, root) = fixture()
        org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build.VERSION::class.java, "SDK_INT", 35)
        val source = add(store, root)
        val exports = Exports()
        val operation = UUID.randomUUID().toString()
        store.index.update(source.sourceKey) { it.copy(exportOperation = operation) }
        exports.create("高光_$operation.mp4", "Movies/高光回录")
        // Process disappears here: no catch or cleanup has a chance to run.
        val restarted = MaterialStore(storeContext(root), store.index, exports)
        assertEquals(source.uri, restarted.exportToAlbum(source)?.uri)
        assertEquals(1, exports.copies)
        assertEquals(1, exports.copied.size)
        assertTrue(File(source.filePath!!).isFile)
    }

    @Test fun `album copy remains permanently tracked and independent while private original is in trash or deleted`() {
        val (store, _, root) = fixture()
        val source = add(store, root)
        val album = Uri.parse("content://media/external/video/media/900")
        store.index.update(source.sourceKey) { it.copy(exportedUri = album.toString()) }
        assertTrue(store.hasExport(album))
        store.removeToTrash(source)
        // 关键防护：私有素材移入回收站后，相册导出记录依然有效，绝对不能把相册副本倒灌回列表诱导误删
        assertTrue(store.hasExport(album))
        store.restore(source)
        assertTrue(store.hasExport(album))
        store.deletePermanently(source)
        // 彻底删除私有原片后，相册副本依然永久独立受保护
        assertTrue(store.hasExport(album))
    }

    @Test fun `interrupted permanent deletion completes on restart and orphan parts are reclaimed`() {
        val (store, storage, root) = fixture()
        val source = add(store, root)
        fixtureExports.create("album-copy", "Movies/高光回录")
        val part = File(root, "material-box/media/.${UUID.randomUUID()}.part").apply { writeText("unfinished") }
        store.index.update(source.sourceKey) { it.copy(deleting = true) }
        storage.failFinalDelete = true
        assertTrue(!store.deletePermanently(source))
        assertNull(store.get(source.sourceKey))
        assertTrue(store.index.get(source.sourceKey)!!.deleting)
        assertTrue(!File(source.filePath!!).exists())
        storage.failFinalDelete = false
        val restored = MaterialStore(storeContext(root), MaterialIndex(root, storage), Exports())
        assertNull(restored.get(source.sourceKey))
        assertTrue(restored.index.snapshot().isEmpty())
        assertTrue(fixtureExports.deleted.isEmpty())
        TransientCacheCleaner().cleanMedia(part.parentFile!!.canonicalFile) { restored.index.snapshot().map { it.filename }.toSet() }
        assertTrue(!part.exists())
    }

    @Test fun `unexported expired materials are purged automatically while exported materials are preserved`() = runTest {
        val (store, _, root) = fixture()
        val item1 = add(store, root)
        val item2 = add(store, root)
        val item3 = add(store, root)

        val now = System.currentTimeMillis()
        val thirtyOneDaysAgo = now - 31 * 86_400_000L

        store.index.update(item1.sourceKey) { it.copy(createdAtMs = thirtyOneDaysAgo) }
        store.index.update(item2.sourceKey) {
            it.copy(createdAtMs = thirtyOneDaysAgo, exportedUri = "content://media/external/video/media/12345")
        }
        store.index.update(item3.sourceKey) { it.copy(createdAtMs = now) }

        val purged = store.purgeUnexportedExpired(30)
        assertEquals("Should purge exactly 1 expired unexported material", 1, purged)
        assertNull(store.index.get(item1.sourceKey))
        assertNotNull(store.index.get(item2.sourceKey))
        assertNotNull(store.index.get(item3.sourceKey))
    }

    private fun storeContext(root: File): Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getFilesDir(): File = root
    }
}
