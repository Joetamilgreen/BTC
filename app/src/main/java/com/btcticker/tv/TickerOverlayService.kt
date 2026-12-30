package com.btcticker.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

class TickerOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var overlayController: OverlayController
    private lateinit var priceRepository: PriceRepository

    private var settingsJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        overlayController = OverlayController(this, serviceScope)
        priceRepository = PriceRepository(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            Log.i(TAG, "Stopping TickerOverlayService on request")
            stopOverlayAndSelf()
            return START_NOT_STICKY
        }

        promoteToForeground()

        if (!TickerPrefs.canDrawOverlays(this)) {
            Log.w(TAG, "Overlay permission missing; stopping TickerOverlayService")
            TickerPrefs.update(this) { it.copy(enabled = false) }
            stopOverlayAndSelf()
            return START_NOT_STICKY
        }

        val settings = TickerPrefs.load(this)
        if (!settings.enabled) {
            TickerPrefs.update(this) { it.copy(enabled = true) }
        }
        val activeSettings = TickerPrefs.load(this)

        if (!overlayController.attach(activeSettings)) {
            stopOverlayAndSelf()
            return START_NOT_STICKY
        }

        priceRepository.start(activeSettings)
        observeSettingsUpdates()

        return START_STICKY
    }

    override fun onDestroy() {
        settingsJob?.cancel()
        overlayController.detach()
        priceRepository.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun observeSettingsUpdates() {
        if (settingsJob != null) return
        settingsJob = serviceScope.launch {
            TickerPrefs.settingsFlow
                .filterNotNull()
                .collectLatest { updated ->
                    if (!updated.enabled) {
                        stopOverlayAndSelf()
                    } else {
                        priceRepository.updateSettings(updated)
                        overlayController.applySettings(updated)
                    }
                }
        }
    }

    private fun promoteToForeground() {
        val launchIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(R.drawable.ic_ticker_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

        startForeground(NOTIFICATION_ID, notification)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun stopOverlayAndSelf() {
        overlayController.detach()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val TAG = "TickerOverlayService"
        private const val CHANNEL_ID = "btc_tv_ticker_channel"
        private const val NOTIFICATION_ID = 1042
        const val ACTION_STOP = "com.btcticker.tv.action.STOP"
    }
}
