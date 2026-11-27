package uk.nktnet.webviewkiosk.managers

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import java.util.Calendar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundCommandMessage
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundLockCommand
import uk.nktnet.webviewkiosk.config.remote.inbound.InboundUnlockCommand

/**
 * Keeps the kiosk lock aligned with configured daily time windows.
 *
 * Windows are expressed in local wall-clock minutes. A window whose end is before
 * its start wraps past midnight. The lock is only driven while at least one window
 * exists.
 */
object AccessSchedule {
    private const val TAG = "AccessSchedule"
    private const val PREFS_NAME = "access_schedule"
    private const val KEY_WINDOWS = "windows"
    private const val TICK_MILLIS = 20_000L

    private var prefs: SharedPreferences? = null
    private var scope: CoroutineScope? = null
    private var job: Job? = null

    @Volatile private var lastLocked: Boolean? = null

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) {
            return
        }
        val app = context.applicationContext
        prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val tickerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = tickerScope
        job = tickerScope.launch {
            while (isActive) {
                tick(app)
                delay(TICK_MILLIS)
            }
        }
    }

    @Synchronized
    fun windows(): List<Pair<Int, Int>> {
        val raw = prefs?.getString(KEY_WINDOWS, null)
        if (raw.isNullOrBlank()) {
            return emptyList()
        }
        return try {
            val array = JSONArray(raw)
            val windows = mutableListOf<Pair<Int, Int>>()
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val start = item.optInt("start", -1)
                val end = item.optInt("end", -1)
                if (start in 0..1440 && end in 0..1440 && start != end) {
                    windows.add(start to end)
                }
            }
            windows
        } catch (e: Exception) {
            Log.w(TAG, "invalid schedule: ${e.message}")
            emptyList()
        }
    }

    @Synchronized
    fun setWindows(windows: List<Pair<Int, Int>>) {
        val store = prefs ?: return
        val array = JSONArray()
        for ((start, end) in windows) {
            array.put(JSONObject().put("start", start).put("end", end))
        }
        store.edit { putString(KEY_WINDOWS, array.toString()) }
        lastLocked = null
    }

    fun snapshot(): JSONArray {
        val array = JSONArray()
        for ((start, end) in windows()) {
            array.put(
                JSONObject()
                    .put("start", formatMinutes(start))
                    .put("end", formatMinutes(end))
            )
        }
        return array
    }

    fun isWithinNow(): Boolean {
        val calendar = Calendar.getInstance()
        val minutes =
            calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        return isWithin(minutes, windows())
    }

    fun isWithin(minutes: Int, windows: List<Pair<Int, Int>>): Boolean =
        windows.any { (start, end) ->
            if (start < end) {
                minutes >= start && minutes < end
            } else {
                minutes >= start || minutes < end
            }
        }

    fun formatMinutes(minutes: Int): String =
        String.format(
            java.util.Locale.US,
            "%02d:%02d",
            (minutes / 60) % 24,
            minutes % 60,
        )

    fun parseMinutes(value: String): Int? {
        val parts = value.trim().split(":")
        if (parts.size != 2) {
            return null
        }
        val hour = parts[0].toIntOrNull() ?: return null
        val minute = parts[1].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) {
            return null
        }
        return hour * 60 + minute
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        scope = null
    }

    private fun tick(context: Context) {
        val windows = windows()
        if (windows.isEmpty()) {
            lastLocked = null
            return
        }
        val shouldLock = isWithinNow()
        if (lastLocked == shouldLock) {
            return
        }
        lastLocked = shouldLock
        val command: InboundCommandMessage =
            if (shouldLock) {
                InboundLockCommand()
            } else {
                InboundUnlockCommand()
            }
        RemoteMessageManager.emitCommand(
            command,
            RemoteMessageManager.RemoteMessage.Source.HTTP,
            context,
        )
    }
}
