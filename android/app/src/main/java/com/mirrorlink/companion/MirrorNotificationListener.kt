package com.mirrorlink.companion

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONObject

class MirrorNotificationListener : NotificationListenerService() {

    private val lastSentPerPkg = mutableMapOf<String, Pair<String, Long>>()

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return

        val prefs = getSharedPreferences("mirrorlink", MODE_PRIVATE)
        val skipOngoing = prefs.getBoolean("skip_ongoing_notifs", true)
        val onlySelected = prefs.getBoolean("filter_apps_only", false)
        val allowedPkgs = prefs.getStringSet("allowed_notif_pkgs", emptySet()) ?: emptySet()

        if (onlySelected && !allowedPkgs.contains(pkg)) return

        val notif = sbn.notification
        val flags = notif.flags
        if (skipOngoing) {
            if (sbn.isOngoing ||
                (flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
                (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0 ||
                (flags and Notification.FLAG_GROUP_SUMMARY) != 0
            ) {
                return
            }
        }

        val extras = notif.extras
        val title = extras.getCharSequence("android.title")?.toString()?.trim() ?: ""
        val text = extras.getCharSequence("android.text")?.toString()?.trim() ?: ""
        if (title.isEmpty() && text.isEmpty()) return

        // Always suppress hotspot/tethering byte-counter spam when ongoing filtering is on
        if (skipOngoing) {
            val combined = "$title $text".lowercase()
            if (combined.contains("hotspot") ||
                combined.contains("tethering") ||
                combined.contains("personal hotspot") ||
                combined.contains("connected device")
            ) {
                return
            }
        }

        val signature = "$title|$text"
        val now = System.currentTimeMillis()
        val prev = lastSentPerPkg[pkg]
        if (prev != null) {
            // Skip duplicate or ultra-rapid updates from the same app
            if (prev.first == signature && now - prev.second < 10_000L) return
            if (now - prev.second < 2_000L) return
        }
        lastSentPerPkg[pkg] = Pair(signature, now)

        val appName = try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            pkg
        }

        BridgeService.sendJson(JSONObject().apply {
            put("type", "notification")
            put("package", pkg)
            put("app", appName)
            put("title", title)
            put("text", text)
        })
    }
}
