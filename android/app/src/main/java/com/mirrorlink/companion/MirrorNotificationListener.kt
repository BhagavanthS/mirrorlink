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
        val isOngoing = sbn.isOngoing ||
            (flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0

        val extras = notif.extras
        val title = extras.getCharSequence("android.title")?.toString()?.trim() ?: ""
        val text = extras.getCharSequence("android.text")?.toString()?.trim() ?: ""
        if (title.isEmpty() && text.isEmpty()) return

        // Always suppress hotspot/tethering byte-counter spam
        val combined = "$title $text".lowercase()
        val isHotspotSpam = combined.contains("hotspot") ||
            combined.contains("tethering") ||
            combined.contains("personal hotspot") ||
            combined.contains("connected device")
        if (isHotspotSpam) return

        // Emit ongoing media / timer / delivery updates as Mac menu bar Live Activities
        if (isOngoing && (flags and Notification.FLAG_GROUP_SUMMARY) == 0) {
            val nowLive = System.currentTimeMillis()
            val prevLive = lastSentPerPkg["live:$pkg"]
            val liveSig = "$title|$text"
            if (prevLive == null || (prevLive.first != liveSig && nowLive - prevLive.second >= 2_500L)) {
                lastSentPerPkg["live:$pkg"] = Pair(liveSig, nowLive)
                val appName = try {
                    val info = packageManager.getApplicationInfo(pkg, 0)
                    packageManager.getApplicationLabel(info).toString()
                } catch (_: Exception) {
                    pkg
                }
                BridgeService.sendJson(JSONObject().apply {
                    put("type", "live_activity")
                    put("package", pkg)
                    put("app", appName)
                    put("title", title)
                    put("text", text)
                    put("active", true)
                })
            }
            if (skipOngoing) return
        }

        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0 && skipOngoing) return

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
