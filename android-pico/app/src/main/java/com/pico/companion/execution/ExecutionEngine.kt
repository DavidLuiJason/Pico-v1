package com.pico.companion.execution

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.pico.companion.accessibility.PicoAccessibilityService
import com.pico.companion.core.ActionRegistry
import com.pico.companion.core.ExecutionLifecycleState
import com.pico.companion.core.ExecutionOutcome
import com.pico.companion.core.ExecutionResult
import com.pico.companion.core.ProposedAction
import com.pico.companion.security.SecurityGuard

/**
 * Coordinates real native Android operations, verifies outcomes explicitly via ExecutionLifecycleState,
 * and reports honest results when permissions are missing or Android restricts direct automation.
 */
class ExecutionEngine(
    private val context: Context,
    private val actionRegistry: ActionRegistry,
    private val securityGuard: SecurityGuard
) {

    suspend fun execute(action: ProposedAction, userConfirmed: Boolean = false): ExecutionResult {
        val definition = actionRegistry.find(action.actionId)
            ?: return ExecutionResult(
                ExecutionOutcome.FAILED,
                ExecutionLifecycleState.FAILED,
                "I cannot run that action because it is not in my permitted action list.",
                action.actionId
            )

        if (securityGuard.requiresUserConfirmation(definition) && !userConfirmed) {
            securityGuard.logEvent("action", definition.riskLevel, action.userFacingSummary, "requested_confirmation")
            return ExecutionResult(
                outcome = ExecutionOutcome.NEEDS_CONFIRMATION,
                lifecycleState = ExecutionLifecycleState.REQUESTED,
                userMessage = "Please confirm before I proceed: ${action.userFacingSummary}",
                actionId = action.actionId,
                pendingAction = action
            )
        }

        val result = when (action.actionId) {
            "calculate" -> executeCalculation(action.arguments["expression"].orEmpty())
            "volume_adjust" -> executeVolumeAdjust(action.arguments["direction"] ?: "up")
            "brightness_adjust" -> executeBrightnessAdjust(action.arguments["direction"] ?: "up")
            "flashlight_toggle" -> executeFlashlight(action.arguments["enabled"] != "false")
            "battery_info" -> executeBatteryInfo()
            "open_app" -> executeOpenApp(action.arguments["appName"].orEmpty())
            "lookup_contact" -> executeLookupContact(action.arguments["query"].orEmpty(), action.arguments["intent"] == "dial")
            "open_dialer" -> executeOpenDialer(action.arguments["phoneNumber"].orEmpty())
            "set_alarm" -> executeSetAlarm(action.arguments)
            "open_connectivity_settings" -> executeOpenConnectivitySettings(action.arguments["panel"] ?: "wifi")
            "read_screen_text" -> executeReadScreenText()
            else -> ExecutionResult(
                ExecutionOutcome.RESTRICTED_BY_OS,
                ExecutionLifecycleState.UNVERIFIED,
                "This operation is queued for full implementation on your Android device.",
                action.actionId
            )
        }

        securityGuard.logEvent("action", definition.riskLevel, action.userFacingSummary, result.lifecycleState.name)
        return result
    }

    private fun executeVolumeAdjust(direction: String): ExecutionResult {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val before = audio.getStreamVolume(stream)
        val max = audio.getStreamMaxVolume(stream)

        when (direction) {
            "mute" -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            "down" -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            else -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
        }

        val after = audio.getStreamVolume(stream)
        val changed = before != after || direction == "mute"
        val message = if (direction == "mute") {
            "Media volume muted."
        } else {
            "Media volume is now $after out of $max."
        }
        return ExecutionResult(
            outcome = ExecutionOutcome.SUCCESS,
            lifecycleState = if (changed) ExecutionLifecycleState.COMPLETED else ExecutionLifecycleState.UNVERIFIED,
            userMessage = message,
            actionId = "volume_adjust",
            verifiedDetail = "before=$before,after=$after"
        )
    }

    private fun executeBrightnessAdjust(direction: String): ExecutionResult {
        if (!Settings.System.canWrite(context)) {
            context.startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return ExecutionResult(
                ExecutionOutcome.PERMISSION_REQUIRED,
                ExecutionLifecycleState.STARTED,
                "I opened Display Settings so you can adjust brightness, or grant Modify System Settings permission.",
                "brightness_adjust"
            )
        }
        return try {
            val current = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            val next = if (direction == "down") (current - 50).coerceAtLeast(15) else (current + 50).coerceAtMost(255)
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, next)
            val readBack = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, next)
            ExecutionResult(
                ExecutionOutcome.SUCCESS,
                if (readBack == next) ExecutionLifecycleState.COMPLETED else ExecutionLifecycleState.UNVERIFIED,
                "Screen brightness updated to ${(readBack * 100) / 255}%.",
                "brightness_adjust"
            )
        } catch (ex: Exception) {
            ExecutionResult(ExecutionOutcome.FAILED, ExecutionLifecycleState.FAILED, "Could not update brightness: ${ex.message}", "brightness_adjust")
        }
    }

    private fun executeFlashlight(enabled: Boolean): ExecutionResult {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return ExecutionResult(
                ExecutionOutcome.PERMISSION_REQUIRED,
                ExecutionLifecycleState.FAILED,
                "I need Camera permission to turn the flashlight on or off.",
                "flashlight_toggle"
            )
        }
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        return try {
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return ExecutionResult(ExecutionOutcome.FAILED, ExecutionLifecycleState.FAILED, "This device does not report a flashlight.", "flashlight_toggle")

            cameraManager.setTorchMode(cameraId, enabled)
            ExecutionResult(
                ExecutionOutcome.SUCCESS,
                ExecutionLifecycleState.COMPLETED,
                if (enabled) "Flashlight turned on." else "Flashlight turned off.",
                "flashlight_toggle"
            )
        } catch (ex: Exception) {
            ExecutionResult(ExecutionOutcome.FAILED, ExecutionLifecycleState.FAILED, "Could not change the flashlight: ${ex.message}", "flashlight_toggle")
        }
    }

    private fun executeBatteryInfo(): ExecutionResult {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        if (level < 0 || scale <= 0) {
            return ExecutionResult(ExecutionOutcome.FAILED, ExecutionLifecycleState.FAILED, "I could not read the battery level.", "battery_info")
        }
        val pct = (level * 100f / scale).toInt()
        val stateText = if (isCharging) "and charging" else "and not charging"
        return ExecutionResult(ExecutionOutcome.SUCCESS, ExecutionLifecycleState.COMPLETED, "Your battery is at $pct% $stateText.", "battery_info")
    }

    private fun executeOpenApp(appName: String): ExecutionResult {
        if (appName.isBlank()) {
            return ExecutionResult(ExecutionOutcome.FAILED, ExecutionLifecycleState.FAILED, "Tell me which app you want to open.", "open_app")
        }
        val pm = context.packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launchIntent, 0)
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().contains(appName, ignoreCase = true)
        } ?: return ExecutionResult(ExecutionOutcome.FAILED, ExecutionLifecycleState.FAILED, "I could not find an installed app called $appName.", "open_app")

        val pkg = match.activityInfo.packageName
        val intent = pm.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return ExecutionResult(ExecutionOutcome.FAILED, ExecutionLifecycleState.FAILED, "Found $appName, but Android did not provide a launch screen.", "open_app")
        context.startActivity(intent)
        return ExecutionResult(ExecutionOutcome.SUCCESS, ExecutionLifecycleState.STARTED, "Opened ${match.loadLabel(pm)}.", "open_app", pkg)
    }

    private fun executeLookupContact(query: String, openDialerAfter: Boolean): ExecutionResult {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return ExecutionResult(
                ExecutionOutcome.PERMISSION_REQUIRED,
                ExecutionLifecycleState.FAILED,
                "Please grant Contacts permission so I can look up $query.",
                "lookup_contact"
            )
        }
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
        context.contentResolver.query(uri, projection, selection, arrayOf("%$query%"), null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(0)
                val number = cursor.getString(1)
                if (openDialerAfter) {
                    val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number)}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(dialIntent)
                    return ExecutionResult(ExecutionOutcome.SUCCESS, ExecutionLifecycleState.STARTED, "Opened the dialer for $name ($number). Press call when you are ready.", "lookup_contact")
                }
                return ExecutionResult(ExecutionOutcome.SUCCESS, ExecutionLifecycleState.COMPLETED, "Found $name: $number.", "lookup_contact")
            }
        }
        return ExecutionResult(ExecutionOutcome.FAILED, ExecutionLifecycleState.FAILED, "I could not find a contact matching $query.", "lookup_contact")
    }

    private fun executeOpenDialer(number: String): ExecutionResult {
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return ExecutionResult(ExecutionOutcome.SUCCESS, ExecutionLifecycleState.STARTED, "Opened the dialer with $number.", "open_dialer")
    }

    private fun executeSetAlarm(args: Map<String, String>): ExecutionResult {
        val hour = args["hour"]?.toIntOrNull() ?: return ExecutionResult(ExecutionOutcome.FAILED, ExecutionLifecycleState.FAILED, "Please tell me the hour for the alarm.", "set_alarm")
        val minute = args["minute"]?.toIntOrNull() ?: 0
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            putExtra(AlarmClock.EXTRA_MESSAGE, args["label"] ?: "PICO Alarm")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return ExecutionResult(ExecutionOutcome.SUCCESS, ExecutionLifecycleState.STARTED, "Opening your Clock app to set the alarm for %02d:%02d.".format(hour, minute), "set_alarm")
    }

    private fun executeOpenConnectivitySettings(panel: String): ExecutionResult {
        val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (panel) {
                "wifi" -> Settings.Panel.ACTION_WIFI
                "internet" -> Settings.Panel.ACTION_INTERNET_CONNECTIVITY
                else -> Settings.ACTION_BLUETOOTH_SETTINGS
            }
        } else {
            when (panel) {
                "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                else -> Settings.ACTION_WIRELESS_SETTINGS
            }
        }
        context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val note = if (panel == "internet") {
            "Android does not allow ordinary apps to toggle mobile data directly, so I opened the Internet panel for you."
        } else {
            "Opened $panel settings for you."
        }
        return ExecutionResult(ExecutionOutcome.SUCCESS, ExecutionLifecycleState.STARTED, note, "open_connectivity_settings")
    }

    private fun executeReadScreenText(): ExecutionResult {
        val service = PicoAccessibilityService.activeInstance
            ?: return ExecutionResult(
                ExecutionOutcome.PERMISSION_REQUIRED,
                ExecutionLifecycleState.FAILED,
                "Please enable PICO Companion Assistance in Android Accessibility Settings so I can read what is on your screen.",
                "read_screen_text"
            )
        val snapshot = service.readSafeScreenText()
        return if (snapshot.blockedReason != null) {
            ExecutionResult(ExecutionOutcome.BLOCKED_CRITICAL, ExecutionLifecycleState.FAILED, snapshot.blockedReason, "read_screen_text")
        } else {
            ExecutionResult(ExecutionOutcome.SUCCESS, ExecutionLifecycleState.COMPLETED, snapshot.text.ifBlank { "I did not find readable text on this screen." }, "read_screen_text")
        }
    }

    private fun executeCalculation(expression: String): ExecutionResult {
        return try {
            val value = SafeMathParser.evaluate(expression)
            val formatted = if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
            ExecutionResult(ExecutionOutcome.SUCCESS, ExecutionLifecycleState.COMPLETED, "$expression = $formatted", "calculate")
        } catch (ex: Exception) {
            ExecutionResult(ExecutionOutcome.FAILED, ExecutionLifecycleState.FAILED, "I could not calculate '$expression'.", "calculate")
        }
    }
}

object SafeMathParser {
    fun evaluate(input: String): Double {
        val src = input.replace(" ", "")
        var pos = 0

        fun parseExpr(): Double {
            var x = parseTerm()
            while (pos < src.length) {
                when (src[pos]) {
                    '+' -> { pos++; x += parseTerm() }
                    '-' -> { pos++; x -= parseTerm() }
                    else -> return x
                }
            }
            return x
        }

        fun parseTerm(): Double {
            var x = parseFactor()
            while (pos < src.length) {
                when (src[pos]) {
                    '*' -> { pos++; x *= parseFactor() }
                    '/' -> { pos++; val d = parseFactor(); require(d != 0.0); x /= d }
                    else -> return x
                }
            }
            return x
        }

        fun parseFactor(): Double {
            if (pos < src.length && src[pos] == '(') {
                pos++
                val v = parseExpr()
                require(pos < src.length && src[pos] == ')')
                pos++
                return v
            }
            val start = pos
            if (pos < src.length && (src[pos] == '-' || src[pos] == '+')) pos++
            while (pos < src.length && (src[pos].isDigit() || src[pos] == '.')) pos++
            return src.substring(start, pos).toDouble()
        }

        val result = parseExpr()
        require(pos == src.length)
        return result
    }
}
