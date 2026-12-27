package ca.sekhrit.timetracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Updates and reboots stop [UsageTrackerService]; start it again without opening the app. */
class TrackerRestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED && intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!UsageLogImporter.hasUsageAccess(context)) return
        try {
            UsageTrackerService.start(context, appVisible = false)
        } catch (e: IllegalStateException) {
            Log.w("TrackerRestart", "Could not restart tracking after ${intent.action}", e)
        }
    }
}
