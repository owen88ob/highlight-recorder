package com.highlightrecorder

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.highlightrecorder.data.MaterialStore
import com.highlightrecorder.data.TagRepository
import com.highlightrecorder.data.VideoRepository
import kotlinx.coroutines.runBlocking

/** Debug-only checks on a caller-selected synthetic private material, never on album history. */
class DebugMaterialProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getLongExtra("material_id", Long.MIN_VALUE)
        val delete = intent.getBooleanExtra("delete", false)
        Thread {
            runCatching {
                runBlocking {
                    val store = MaterialStore.get(applicationContext)
                    val repository = VideoRepository(applicationContext)
                    val item = store.getById(id)?.takeIf { it.sourceKey == "123188ef-5aea-436c-905c-ade610542e45" }
                        ?: error("not the synthetic material")
                    val exported = store.exportedUri(item.sourceKey)
                    val exportSize = exported?.let { uri ->
                        contentResolver.query(uri, arrayOf(android.provider.MediaStore.Video.Media.SIZE), null, null, null)
                            ?.use { if (it.moveToFirst()) it.getLong(0) else null }
                    }
                    val uri = repository.contentUri(item)
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes().size } ?: -1
                    val tags = TagRepository(applicationContext)
                    tags.addTag(item.id, "material-e2e")
                    val tagged = tags.tagsFor(item.id).contains("material-e2e")
                    val trashed = repository.moveToTrash(item)
                    val stillPrivate = store.get(item.sourceKey)?.uri == item.uri
                    val restored = repository.restore(item)
                    tags.removeTag(item.id, "material-e2e")
                    val deleted = if (delete) repository.delete(item) else false
                    val exportExistsAfter = exported?.let { uri ->
                        contentResolver.query(uri, arrayOf(android.provider.MediaStore.Video.Media._ID), null, null, null)
                            ?.use { it.moveToFirst() } == true
                    }
                    Log.i("DebugMaterialProbe", "id=$id uri=$uri bytes=$bytes tagged=$tagged trashed=$trashed " +
                        "stillPrivate=$stillPrivate restored=$restored deleted=$deleted export=$exported " +
                        "exportSize=$exportSize exportExistsAfter=$exportExistsAfter sourceExists=${store.get(item.sourceKey) != null}")
                }
            }.onFailure { Log.e("DebugMaterialProbe", "probe failed id=$id", it) }
            finish()
        }.start()
    }
}
