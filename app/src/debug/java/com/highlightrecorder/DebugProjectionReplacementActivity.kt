package com.highlightrecorder

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log

/** Debug-only second projection consent to exercise revocation of the recorder's grant. */
class DebugProjectionReplacementActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 71)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 71) return
        if (resultCode == RESULT_OK && data != null) {
            startForegroundService(Intent(this, DebugProjectionReplacementService::class.java).apply {
                putExtra("grant", data)
            })
        }
        finish()
    }
}

class DebugProjectionReplacementService : android.app.Service() {
    private var projection: MediaProjection? = null
    private var imageReader: android.media.ImageReader? = null
    private var display: android.hardware.display.VirtualDisplay? = null
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(android.app.NotificationManager::class.java)
        manager.createNotificationChannel(android.app.NotificationChannel("debug-projection", "投影撤销测试", android.app.NotificationManager.IMPORTANCE_LOW))
        startForeground(1701, android.app.Notification.Builder(this, "debug-projection")
            .setContentTitle("投影撤销测试")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .build())
        @Suppress("DEPRECATION")
        val grant = intent?.getParcelableExtra<Intent>("grant")
        if (grant != null) {
            projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, grant)
            projection?.registerCallback(object : MediaProjection.Callback() {}, Handler(Looper.getMainLooper()))
            imageReader = android.media.ImageReader.newInstance(64, 64, android.graphics.PixelFormat.RGBA_8888, 2)
            display = projection?.createVirtualDisplay(
                "DebugReplacement", 64, 64, resources.displayMetrics.densityDpi,
                android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface, null, null,
            )
            Log.i("DebugProjection", "replacement projection capturing")
        }
        Handler(Looper.getMainLooper()).postDelayed({
            projection?.stop()
            projection = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }, 500)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        display?.release()
        display = null
        imageReader?.close()
        imageReader = null
        projection?.stop()
        projection = null
        super.onDestroy()
    }
}
