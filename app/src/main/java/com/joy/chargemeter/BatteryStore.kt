package com.joy.chargemeter

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

data class BatterySnap(
    val pct: Int,
    val status: Int,
    val plugged: Int,
    val isCharging: Boolean,
    val ma: Int,
    val absMa: Int,
    val avgPropMa: Int,
    val watts: Float,
    val voltMv: Int,
    val tempC: Float,
    val healthInt: Int,
    val chargeCounterMah: Float,
    val osChargeTimeMs: Long
)

object BatteryStore {
    private const val PREF = "chargemeter_prefs"

    const val KEY_CHARGE_ALARM_ON = "charge_alarm_on"
    const val KEY_CHARGE_LIMIT = "charge_limit"
    const val KEY_TEMP_ALARM_ON = "temp_alarm_on"
    const val KEY_TEMP_LIMIT = "temp_limit"
    const val KEY_LIVE_NOTIF_ON = "live_notif_on"
    const val KEY_AUTO_STOP_UNPLUG = "auto_stop_unplug"
    const val KEY_DESIGN_MAH = "design_mah"
    const val KEY_BENCHMARKS = "benchmarks_json"
    const val KEY_SESSIONS = "sessions_json"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun isChargeAlarmOn(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_CHARGE_ALARM_ON, false)
    fun setChargeAlarmOn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean(KEY_CHARGE_ALARM_ON, v).apply()

    fun getChargeLimit(ctx: Context): Int = prefs(ctx).getInt(KEY_CHARGE_LIMIT, 85)
    fun setChargeLimit(ctx: Context, v: Int) = prefs(ctx).edit().putInt(KEY_CHARGE_LIMIT, v).apply()

    // Default false so opening the app does NOT force a sticky foreground notification
    fun isTempAlarmOn(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_TEMP_ALARM_ON, false)
    fun setTempAlarmOn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean(KEY_TEMP_ALARM_ON, v).apply()

    fun getTempLimit(ctx: Context): Int = prefs(ctx).getInt(KEY_TEMP_LIMIT, 43)
    fun setTempLimit(ctx: Context, v: Int) = prefs(ctx).edit().putInt(KEY_TEMP_LIMIT, v).apply()

    fun isLiveNotifOn(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_LIVE_NOTIF_ON, false)
    fun setLiveNotifOn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean(KEY_LIVE_NOTIF_ON, v).apply()

    fun isAutoStopOnUnplug(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_AUTO_STOP_UNPLUG, true)
    fun setAutoStopOnUnplug(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean(KEY_AUTO_STOP_UNPLUG, v).apply()

    fun getDesignMah(ctx: Context): Int = prefs(ctx).getInt(KEY_DESIGN_MAH, 5000)
    fun setDesignMah(ctx: Context, v: Int) = prefs(ctx).edit().putInt(KEY_DESIGN_MAH, v.coerceIn(1000, 15000)).apply()

    fun shouldRunService(ctx: Context): Boolean =
        isLiveNotifOn(ctx) || isChargeAlarmOn(ctx) || isTempAlarmOn(ctx)

    fun readSnapshot(ctx: Context, intent: Intent): BatterySnap {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val pct = ((level * 100) / scale).coerceIn(0, 100)

        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val tempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
        val voltMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        val healthInt = intent.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)

        val rawNow = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        var ma = if (abs(rawNow) > 10_000) rawNow / 1000 else rawNow
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || plugged != 0
        if (isCharging && ma < 0) ma = -ma
        if (!isCharging && ma > 0) ma = -ma

        val rawAvg = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
        var avgPropMa = if (abs(rawAvg) > 10_000) rawAvg / 1000 else rawAvg
        if (avgPropMa == Int.MIN_VALUE || abs(avgPropMa) > 15_000) avgPropMa = 0

        val absMa = abs(ma)
        val watts = (absMa * (voltMv / 1000f)) / 1000f

        val chargeCounterMicro = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        val chargeCounterMah = if (chargeCounterMicro > 0) chargeCounterMicro / 1000f else 0f

        val osChargeTimeMs = try {
            bm.computeChargeTimeRemaining()
        } catch (_: Exception) {
            -1L
        }

        return BatterySnap(
            pct = pct,
            status = status,
            plugged = plugged,
            isCharging = isCharging,
            ma = ma,
            absMa = absMa,
            avgPropMa = avgPropMa,
            watts = watts,
            voltMv = voltMv,
            tempC = tempC,
            healthInt = healthInt,
            chargeCounterMah = chargeCounterMah,
            osChargeTimeMs = osChargeTimeMs
        )
    }

    fun formatEta(ctx: Context, snap: BatterySnap, smoothMa: Int, targetPct: Int): String {
        val capMah = getDesignMah(ctx).toFloat()

        if (snap.isCharging) {
            if (snap.pct >= targetPct) return "টার্গেট ($targetPct%) পূর্ণ হয়েছে"

            // 1. Prefer Android OS calibrated charge time remaining when available
            if (snap.osChargeTimeMs > 0L) {
                val fullRemMin = (snap.osChargeTimeMs / 60_000f)
                val ratio = if (snap.pct < 100 && targetPct < 100) {
                    ((targetPct - snap.pct).toFloat() / (100 - snap.pct).toFloat()).coerceIn(0.05f, 1f)
                } else 1f
                val adjMin = (fullRemMin * ratio).toInt().coerceAtLeast(1)
                return "~${formatMinutes(adjMin)} বাকি ($targetPct%)"
            }

            // 2. Fallback: smoothed charging mA with CV taper factor above 80%
            val effectiveMa = if (smoothMa > 60) smoothMa else snap.ma
            if (effectiveMa <= 60) return "চার্জিং সময় হিসাব হচ্ছে..."
            val remMah = capMah * ((targetPct - snap.pct) / 100f)
            val cvFactor = if (targetPct > 80) 1.15f else 1.0f
            val totalMin = (((remMah / effectiveMa) * 60f) * cvFactor).toInt().coerceAtLeast(1)
            return "~${formatMinutes(totalMin)} বাকি ($targetPct%)"
        } else {
            // Discharging: use smoothed discharge mA and label clearly as active screen-on estimate
            val drainMa = when {
                smoothMa < -60 -> abs(smoothMa)
                snap.avgPropMa != 0 -> abs(snap.avgPropMa)
                else -> abs(snap.ma)
            }
            if (drainMa <= 60) return "ডিসচার্জ সময় হিসাব হচ্ছে..."
            val remMah = capMah * (snap.pct / 100f)
            val totalMin = ((remMah / drainMa) * 60f).toInt().coerceAtLeast(1)
            return "একটানা ব্যবহারে ~${formatMinutes(totalMin)} চলবে"
        }
    }

    fun formatMinutes(totalMin: Int): String {
        val h = totalMin / 60
        val m = totalMin % 60
        return if (h > 0) "${h} ঘণ্টা ${m} মি." else "${m} মিনিট"
    }

    fun saveBenchmark(ctx: Context, avgMa: Int, peakMa: Int, avgWatts: Float, voltDropMv: Int, rating: String) {
        val arr = JSONArray(prefs(ctx).getString(KEY_BENCHMARKS, "[]"))
        val obj = JSONObject().apply {
            put("time", SimpleDateFormat("dd MMM, hh:mm a", Locale.US).format(Date()))
            put("avgMa", avgMa)
            put("peakMa", peakMa)
            put("watts", String.format(Locale.US, "%.1f", avgWatts))
            put("voltDrop", voltDropMv)
            put("rating", rating)
        }
        val next = JSONArray()
        next.put(obj)
        for (i in 0 until minOf(arr.length(), 4)) {
            next.put(arr.getJSONObject(i))
        }
        prefs(ctx).edit().putString(KEY_BENCHMARKS, next.toString()).apply()
    }

    fun getBenchmarks(ctx: Context): List<JSONObject> {
        val arr = JSONArray(prefs(ctx).getString(KEY_BENCHMARKS, "[]"))
        val list = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) list.add(arr.getJSONObject(i))
        return list
    }

    fun clearBenchmarks(ctx: Context) {
        prefs(ctx).edit().remove(KEY_BENCHMARKS).apply()
    }

    fun saveSession(ctx: Context, startPct: Int, endPct: Int, durationMin: Int, avgMa: Int, peakMa: Int) {
        if (durationMin < 1 && endPct <= startPct) return
        val arr = JSONArray(prefs(ctx).getString(KEY_SESSIONS, "[]"))
        val obj = JSONObject().apply {
            put("time", SimpleDateFormat("dd MMM, hh:mm a", Locale.US).format(Date()))
            put("startPct", startPct)
            put("endPct", endPct)
            put("durMin", durationMin.coerceAtLeast(1))
            put("avgMa", avgMa)
            put("peakMa", peakMa)
        }
        val next = JSONArray()
        next.put(obj)
        for (i in 0 until minOf(arr.length(), 19)) {
            next.put(arr.getJSONObject(i))
        }
        prefs(ctx).edit().putString(KEY_SESSIONS, next.toString()).apply()
    }

    fun getSessions(ctx: Context): List<JSONObject> {
        val arr = JSONArray(prefs(ctx).getString(KEY_SESSIONS, "[]"))
        val list = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) list.add(arr.getJSONObject(i))
        return list
    }

    fun clearSessions(ctx: Context) {
        prefs(ctx).edit().remove(KEY_SESSIONS).apply()
    }
}
