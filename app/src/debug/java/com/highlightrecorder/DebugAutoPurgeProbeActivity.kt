package com.highlightrecorder

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.highlightrecorder.data.MaterialRecord
import com.highlightrecorder.data.MaterialStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking

/** Debug-only verification of auto-cleanup for expired unexported materials on real hardware. */
class DebugAutoPurgeProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread {
            runCatching {
                runBlocking {
                    val store = MaterialStore.get(applicationContext)
                    val root = File(filesDir, "material-box/media").apply { mkdirs() }
                    val now = System.currentTimeMillis()
                    val thirtyOneDaysAgo = now - 31 * 86_400_000L

                    // 1. Create a synthetic expired unexported item
                    val unexportedKey = UUID.randomUUID().toString()
                    val unexportedId = store.index.allocateId()
                    val unexportedFile = File(root, "$unexportedKey.mp4").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
                    store.index.put(MaterialRecord(
                        key = unexportedKey,
                        id = unexportedId,
                        filename = "$unexportedKey.mp4",
                        name = "synthetic_expired_unexported.mp4",
                        durationMs = 1000,
                        sizeBytes = 4,
                        createdAtMs = thirtyOneDaysAgo,
                    ))

                    // 2. Create a synthetic fresh item
                    val freshKey = UUID.randomUUID().toString()
                    val freshId = store.index.allocateId()
                    val freshFile = File(root, "$freshKey.mp4").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }
                    store.index.put(MaterialRecord(
                        key = freshKey,
                        id = freshId,
                        filename = "$freshKey.mp4",
                        name = "synthetic_fresh.mp4",
                        durationMs = 1000,
                        sizeBytes = 4,
                        createdAtMs = now,
                    ))

                    val beforeSize = store.index.snapshot().size
                    val purgedCount = store.purgeUnexportedExpired(30)
                    val unexportedDeleted = store.index.get(unexportedKey) == null && !unexportedFile.exists()
                    val freshRetained = store.index.get(freshKey) != null && freshFile.exists()

                    // Cleanup synthetic fresh item so we leave no traces
                    store.deletePermanently(store.get(freshKey)!!)

                    Log.i("DebugAutoPurgeProbe", "purgedCount=$purgedCount unexportedDeleted=$unexportedDeleted freshRetained=$freshRetained beforeSize=$beforeSize")
                }
            }.onFailure { Log.e("DebugAutoPurgeProbe", "probe failed", it) }
            finish()
        }.start()
    }
}
