package com.highlightrecorder

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.highlightrecorder.data.MaterialStore
import kotlinx.coroutines.runBlocking

/** Debug-only direct invocation of one known private material ID. */
class DebugExportProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getLongExtra("material_id", Long.MIN_VALUE)
        Thread {
            val result = runCatching {
                runBlocking {
                    val item = MaterialStore.get(applicationContext).getById(id)
                    if (item == null) null else MaterialStore.get(applicationContext).exportToAlbum(item)
                }
            }.getOrElse {
                Log.e("DebugExportProbe", "export failed id=$id", it)
                null
            }
            Log.i("DebugExportProbe", "result id=$id uri=${result?.uri}")
            finish()
        }.start()
    }
}
