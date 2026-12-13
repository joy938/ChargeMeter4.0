package com.joy.chargemeter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import java.util.Locale

class ChargeMonitorService : Service() {

    companion object {
        const val ACTION_START_SYNC = "com.joy.chargemeter.START_SYNC"
        const val ACTION_STOP_MONITOR = "com.joy.chargemeter.STOP_MONITOR"
        const val ACTION_STOP_ALARM = "com.joy.chargemeter.STOP_ALARM"

        private const val CH_LIVE = "cm_live_channel"
        private const val CH_ALARM = "cm_alarm_channel"
        private const val NOTIF_LIVE_ID = 2001
        private const val NOTIF_ALARM_ID = 2002

        @Volatile
        var isAlarmRinging = false
            private set

        fun sync(ctx: Context) {
            val shouldRun = BatteryStore.shouldRunService(ctx)
            val i = Intent(ctx, ChargeMonitorService::class.java).apply {
                action = if (shouldRun) ACTION_START_SYNC else ACTION_STOP_MONITOR
            }
            if (shouldRun) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
            } else {
                ctx.stopService(i)
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var ringtone: Ringtone? = null
    private var chargeAlarmFiredForPlug = false
    private var tempAlarmFired = false

    private var sessionActive = false
    private var sessionStartPct = 0
    private var sessionStartTime = 0L
    private var sessionSumMa = 0L
    private var sessionCount = 0
    private var sessionPeakMa = 0

    private val tick = object : Runnable {
        override fun run() {
            updateOnce()
            handler.postDelayed(this, 2500L)
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateOnce(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannels()
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(batteryReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(batteryReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ALARM -> {
                stopAlarmSound()
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(NOTIF_ALARM_ID)
                if (!BatteryStore.shouldRunService(this)) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
            ACTION_STOP_MONITOR -> {
                BatteryStore.setLiveNotifOn(this, false)
                BatteryStore.setChargeAlarmOn(this, false)
                BatteryStore.setTempAlarmOn(this, false)
                stopAlarmSound()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val initialNotif = buildLiveNotification(null)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_LIVE_ID, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_LIVE_ID, initialNotif)
        }

        handler.removeCallbacks(tick)
        handler.post(tick)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        stopAlarmSound()
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun updateOnce(sticky: Intent? = null) {
        val intent = sticky ?: registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val snap = BatteryStore.readSnapshot(this, intent)

        if (snap.isCharging) {
            if (!sessionActive) {
                sessionActive = true
                sessionStartPct = snap.pct
                sessionStartTime = System.currentTimeMillis()
                sessionSumMa = 0L
                sessionCount = 0
                sessionPeakMa = 0
            }
            if (snap.ma > 0) {
                sessionSumMa += snap.ma
                sessionCount++
                if (snap.ma > sessionPeakMa) sessionPeakMa = snap.ma
            }
        } else {
            if (sessionActive) {
                val durMin = ((System.currentTimeMillis() - sessionStartTime) / 60_000L).toInt()
                val avg = if (sessionCount > 0) (sessionSumMa / sessionCount).toInt() else 0
                BatteryStore.saveSession(this, sessionStartPct, snap.pct, durMin, avg, sessionPeakMa)
                sessionActive = false
            }
            chargeAlarmFiredForPlug = false
            if (BatteryStore.isLiveNotifOn(this) && BatteryStore.isAutoStopOnUnplug(this)) {
                BatteryStore.setLiveNotifOn(this, false)
                if (!BatteryStore.shouldRunService(this)) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return
                }
            }
        }

        if (BatteryStore.isChargeAlarmOn(this) && snap.isCharging) {
            val limit = BatteryStore.getChargeLimit(this)
            if (snap.pct >= limit && !chargeAlarmFiredForPlug) {
                chargeAlarmFiredForPlug = true
                triggerAlarm(
                    "চার্জ ${snap.pct}% পূর্ণ হয়েছে!",
                    "ব্যাটারি সুরক্ষার জন্য চার্জার খুলে ফেলুন (লিমিট: $limit%)।"
                )
            }
        }

        if (BatteryStore.isTempAlarmOn(this)) {
            val tempLimit = BatteryStore.getTempLimit(this).toFloat()
            if (snap.tempC >= tempLimit && !tempAlarmFired) {
                tempAlarmFired = true
                triggerAlarm(
                    String.format(Locale.US, "ব্যাটারি অতিরিক্ত গরম (%.1f°C)!", snap.tempC),
                    "ফোন ঠান্ডা হতে দিন বা চার্জার খুলে রাখুন।"
                )
            } else if (snap.tempC < tempLimit - 2f) {
                tempAlarmFired = false
            }
        }

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_LIVE_ID, buildLiveNotification(snap))
    }

    private fun triggerAlarm(title: String, body: String) {
        isAlarmRinging = true
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ringtone?.stop()
            ringtone = RingtoneManager.getRingtone(this, uri)?.apply {
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                play()
            }
        } catch (_: Exception) {
        }

        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            vib.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 450, 250, 450, 250, 450), -1))
        } catch (_: Exception) {
        }

        val stopIntent = Intent(this, ChargeMonitorService::class.java).apply { action = ACTION_STOP_ALARM }
        val stopPi = PendingIntent.getService(
            this, 10, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openPi = PendingIntent.getActivity(
            this, 11, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = Notification.Builder(this, CH_ALARM)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "অ্যালার্ম বন্ধ করুন", stopPi).build())
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ALARM_ID, notif)
    }

    private fun stopAlarmSound() {
        isAlarmRinging = false
        try {
            ringtone?.stop()
        } catch (_: Exception) {
        }
        ringtone = null
    }

    private fun buildLiveNotification(snap: BatterySnap?): Notification {
        val openPi = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 2,
            Intent(this, ChargeMonitorService::class.java).apply { action = ACTION_STOP_MONITOR },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title: String
        val text: String
        if (snap == null) {
            title = "ChargeMeter মনিটর চালু আছে"
            text = "ব্যাটারির তথ্য পড়া হচ্ছে..."
        } else {
            val sign = if (snap.ma > 0) "+" else ""
            val avg = if (sessionCount > 0) (sessionSumMa / sessionCount).toInt() else snap.ma
            val eta = BatteryStore.formatEta(this, snap, avg, BatteryStore.getChargeLimit(this))
            title = String.format(Locale.US, "%s%d mA  •  %.1f W  •  %.1f°C  (%d%%)", sign, snap.ma, snap.watts, snap.tempC, snap.pct)
            text = if (BatteryStore.isLiveNotifOn(this)) eta else "চার্জ/হিট অ্যালার্ম সক্রিয় আছে"
        }

        return Notification.Builder(this, CH_LIVE)
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "বন্ধ করুন", stopPi).build())
            .build()
    }

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val liveCh = NotificationChannel(CH_LIVE, "লাইভ চার্জ মনিটর", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        }
        val alarmCh = NotificationChannel(CH_ALARM, "চার্জ ও তাপমাত্রা অ্যালার্ম", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
        }
        nm.createNotificationChannel(liveCh)
        nm.createNotificationChannel(alarmCh)
    }
}
