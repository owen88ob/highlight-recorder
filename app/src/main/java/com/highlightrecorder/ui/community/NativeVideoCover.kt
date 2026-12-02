package com.highlightrecorder.ui.community

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.ImageView
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

// 封面是接口签发的对象存储 URL,不附带 API JWT 或 Cookie。
private val coverClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

@Composable
internal fun NativeVideoCover(url: String?, title: String, modifier: Modifier = Modifier.fillMaxWidth().height(160.dp)) {
    var image by remember(url) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(url) {
        if (url.isNullOrBlank()) return@LaunchedEffect
        image = withContext(Dispatchers.IO) {
            runCatching {
                coverClient.newCall(Request.Builder().url(url).build()).execute().use responseUse@ { response ->
                    if (!response.isSuccessful) return@responseUse null
                    val bytes = response.body?.byteStream()?.use streamUse@ { stream ->
                        // 封面做大小限制,解码后最长边约 1k,避免完整源图占用过多内存。
                        val buffer = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(8192)
                        while (true) {
                            val read = stream.read(chunk)
                            if (read < 0) break
                            if (buffer.size() + read > 4 * 1024 * 1024) return@streamUse null
                            buffer.write(chunk, 0, read)
                        }
                        buffer.toByteArray()
                    } ?: return@responseUse null
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = 1
                        while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > 1024) inSampleSize *= 2
                    }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                }
            }.getOrNull()
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (image == null) Text("暂无封面", style = MaterialTheme.typography.bodySmall)
        else AndroidView(
            factory = { context -> ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP } },
            update = { it.contentDescription = title; it.setImageBitmap(image) },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

internal fun sharePublishedVideo(context: android.content.Context, baseUrl: String, videoId: Int) {
    val share = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, "${baseUrl.trimEnd('/')}/videos/$videoId")
    }
    runCatching { context.startActivity(Intent.createChooser(share, "分享高光链接")) }
        .onFailure { Toast.makeText(context, "没有可分享的应用", Toast.LENGTH_SHORT).show() }
}
