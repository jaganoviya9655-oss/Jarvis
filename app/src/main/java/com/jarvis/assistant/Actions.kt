package com.jarvis.assistant

import android.Manifest
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/** Executes the tools Gemini can call. Every method returns a short result string for the model. */
class Actions(private val ctx: Context) {

    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val pm = ctx.packageManager

    fun execute(name: String, args: JSONObject): String = try {
        when (name) {
            "open_app" -> openApp(args.getString("app_name"))
            "make_call" -> makeCall(args.optString("contact_name"), args.optString("phone_number"))
            "send_sms" -> sendSms(args.optString("contact_name"), args.optString("phone_number"), args.optString("message"))
            "media_control" -> mediaControl(args.getString("action"))
            "play_media" -> playMedia(args.getString("query"), args.optString("app"))
            "navigate" -> navigate(args.getString("destination"), args.optString("mode"))
            "web_search" -> webSearch(args.getString("query"))
            "open_url" -> openUrl(args.getString("url"))
            "set_alarm" -> setAlarm(args.getInt("hour"), args.optInt("minute", 0), args.optString("label"))
            "set_timer" -> setTimer(args.getInt("seconds"), args.optString("label"))
            "volume" -> volume(args.getString("action"), args.optInt("level", -1))
            "flashlight" -> flashlight(args.getBoolean("on"))
            "open_settings" -> openSettings(args.getString("page"))
            "device_info" -> deviceInfo()
            else -> "Unknown tool $name"
        }
    } catch (e: ActivityNotFoundException) {
        "No app available to do that."
    } catch (e: SecurityException) {
        "Permission missing: ${e.message}"
    } catch (e: Exception) {
        "Failed: ${e.message}"
    }

    private fun start(intent: Intent) {
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun has(permission: String) =
        ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED

    // ---------- apps ----------

    private data class AppEntry(val label: String, val pkg: String)

    private fun launcherApps(): List<AppEntry> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0).map {
            AppEntry(it.loadLabel(pm).toString(), it.activityInfo.packageName)
        }.distinctBy { it.pkg }
    }

    private fun findApp(query: String): AppEntry? {
        val variants = listOf(
            query,
            query.replace("youtube music", "yt music", true),
            query.replace("yt music", "youtube music", true)
        )
        val flat = Fuzzy.norm(query).replace(" ", "")
        return launcherApps().map { app ->
            var s = variants.maxOf { Fuzzy.score(it, app.label) }
            if (flat.length >= 4 && app.pkg.replace(".", "").contains(flat)) s = maxOf(s, 0.88)
            app to s
        }.filter { it.second >= 0.62 }.maxByOrNull { it.second }?.first
    }

    private fun openApp(name: String): String {
        val app = findApp(name) ?: return "I couldn't find an app called $name."
        val intent = pm.getLaunchIntentForPackage(app.pkg) ?: return "Can't launch ${app.label}."
        start(intent)
        return "Opened ${app.label}."
    }

    // ---------- contacts, calls, sms ----------

    private data class Contact(val name: String, val number: String)

    private fun contacts(): List<Contact> {
        if (!has(Manifest.permission.READ_CONTACTS)) return emptyList()
        data class Row(val name: String, val number: String, val rank: Int)
        val rows = mutableListOf<Row>()
        ctx.contentResolver.query(
            Phone.CONTENT_URI,
            arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER, Phone.IS_PRIMARY, Phone.TYPE),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                val number = c.getString(1) ?: continue
                val rank = (if (c.getInt(2) != 0) 2 else 0) + (if (c.getInt(3) == Phone.TYPE_MOBILE) 1 else 0)
                rows += Row(name, number, rank)
            }
        }
        return rows.groupBy { it.name }.map { (n, r) -> Contact(n, r.maxBy { it.rank }.number) }
    }

    private sealed class Lookup {
        data class Found(val c: Contact) : Lookup()
        data class Ambiguous(val names: List<String>) : Lookup()
        object None : Lookup()
    }

    private fun findContact(query: String): Lookup {
        if (!has(Manifest.permission.READ_CONTACTS)) return Lookup.None
        val scored = contacts().map { it to Fuzzy.score(query, it.name) }
            .filter { it.second >= 0.6 }.sortedByDescending { it.second }
        if (scored.isEmpty()) return Lookup.None
        val best = scored.first().second
        val top = scored.filter { best - it.second < 0.05 }
        if (best < 1.0 && top.size > 1) return Lookup.Ambiguous(top.take(4).map { it.first.name })
        return Lookup.Found(scored.first().first)
    }

    private fun resolveNumber(name: String, number: String): Pair<String?, String> {
        if (number.isNotBlank()) return number to number
        if (name.isBlank()) return null to "Tell me who."
        if (!has(Manifest.permission.READ_CONTACTS)) return null to "Contacts permission is not granted."
        return when (val r = findContact(name)) {
            is Lookup.Found -> r.c.number to r.c.name
            is Lookup.Ambiguous -> null to "Multiple contacts match: ${r.names.joinToString(", ")}. Ask which one."
            Lookup.None -> null to "No contact matching $name."
        }
    }

    private fun makeCall(name: String, number: String): String {
        val (num, label) = resolveNumber(name, number)
        if (num == null) return label
        if (!has(Manifest.permission.CALL_PHONE)) return "Phone permission is not granted."
        start(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", num, null)))
        return "Calling $label."
    }

    private fun sendSms(name: String, number: String, message: String): String {
        val (num, label) = resolveNumber(name, number)
        if (num == null) return label
        start(Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", num, null)).putExtra("sms_body", message))
        return "Opened message to $label with your text. Tap send to deliver it."
    }

    // ---------- media ----------

    private fun mediaControl(action: String): String {
        val key = when (action.lowercase()) {
            "play", "resume" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            "forward" -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
            "rewind" -> KeyEvent.KEYCODE_MEDIA_REWIND
            else -> return "Unknown media action $action."
        }
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        return "Done: $action."
    }

    private fun mediaPackage(app: String): String? {
        val a = Fuzzy.norm(app)
        return when {
            a.isBlank() || "music" in a && "youtube" in a || a == "yt music" ->
                "com.google.android.apps.youtube.music".takeIf { installed(it) }
            a == "youtube" -> "com.google.android.youtube".takeIf { installed(it) }
            "spotify" in a -> "com.spotify.music".takeIf { installed(it) }
            else -> findApp(app)?.pkg
        }
    }

    private fun installed(pkg: String) = pm.getLaunchIntentForPackage(pkg) != null

    private fun playMedia(query: String, app: String): String {
        val pkg = mediaPackage(app) ?: mediaPackage("youtube") ?: return "No music app found."
        val playIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .setPackage(pkg)
            .putExtra(SearchManager.QUERY, query)
            .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        if (playIntent.resolveActivity(pm) != null) {
            start(playIntent)
        } else {
            val url = when (pkg) {
                "com.google.android.apps.youtube.music" -> "https://music.youtube.com/search?q=${Uri.encode(query)}"
                "com.google.android.youtube" -> "https://www.youtube.com/results?search_query=${Uri.encode(query)}"
                else -> return "That app can't play by search."
            }
            start(Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(pkg))
        }
        return "Playing $query."
    }

    private fun volume(action: String, level: Int): String {
        val s = AudioManager.STREAM_MUSIC
        when (action.lowercase()) {
            "up" -> audio.adjustStreamVolume(s, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "down" -> audio.adjustStreamVolume(s, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "mute" -> audio.adjustStreamVolume(s, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            "unmute" -> audio.adjustStreamVolume(s, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            "set" -> {
                if (level !in 0..100) return "Give a level from 0 to 100."
                audio.setStreamVolume(s, audio.getStreamMaxVolume(s) * level / 100, AudioManager.FLAG_SHOW_UI)
            }
            else -> return "Unknown volume action."
        }
        return "Volume $action."
    }

    // ---------- navigation, web ----------

    private fun navigate(dest: String, mode: String): String {
        val m = when (mode.lowercase()) { "walking" -> "w"; "bicycling" -> "b"; "two_wheeler" -> "l"; else -> "d" }
        val uri = Uri.parse("google.navigation:q=${Uri.encode(dest)}&mode=$m")
        try {
            start(Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.apps.maps"))
        } catch (e: ActivityNotFoundException) {
            start(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(dest)}")))
        }
        return "Navigating to $dest."
    }

    private fun webSearch(query: String): String {
        try {
            start(Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, query))
        } catch (e: ActivityNotFoundException) {
            start(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=${Uri.encode(query)}")))
        }
        return "Searching for $query."
    }

    private fun openUrl(url: String): String {
        val u = if (url.contains("://")) url else "https://$url"
        start(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
        return "Opened $u."
    }

    // ---------- clock, device ----------

    private fun setAlarm(hour: Int, minute: Int, label: String): String {
        start(
            Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        )
        return "Alarm set for %02d:%02d.".format(hour, minute)
    }

    private fun setTimer(seconds: Int, label: String): String {
        start(
            Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        )
        return "Timer set for $seconds seconds."
    }

    private fun flashlight(on: Boolean): String {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull {
            val ch = cm.getCameraCharacteristics(it)
            ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return "No flashlight on this device."
        cm.setTorchMode(id, on)
        return "Flashlight ${if (on) "on" else "off"}."
    }

    private fun openSettings(page: String): String {
        val action = when (page.lowercase()) {
            "wifi", "internet" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display", "brightness" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound", "volume" -> Settings.ACTION_SOUND_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "nfc" -> Settings.ACTION_NFC_SETTINGS
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "date" -> Settings.ACTION_DATE_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        start(Intent(action))
        return "Opened $page settings."
    }

    private fun deviceInfo(): String {
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = bm.isCharging
        val now = DateFormat.getDateTimeInstance(DateFormat.FULL, DateFormat.SHORT).format(Date())
        return "Battery $pct%${if (charging) " (charging)" else ""}. Now: $now."
    }
}
