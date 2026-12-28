package com.shushino.voicediary

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.shushino.voicediary.data.SettingsDataStore
import com.shushino.voicediary.data.manager.NotificationHelper
import com.shushino.voicediary.data.manager.ReminderScheduler
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class DiaryApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var notificationHelper: NotificationHelper

    @Inject
    lateinit var settingsDataStore: SettingsDataStore

    @Inject
    lateinit var reminderScheduler: ReminderScheduler

    @Inject lateinit var drafts: com.shushino.voicediary.data.manager.DraftManager

    @Inject lateinit var storage: com.shushino.voicediary.data.manager.PrivateFiles
    @Inject lateinit var database: dagger.Lazy<com.shushino.voicediary.data.local.database.DiaryDatabase>

    override fun onCreate() {
        super.onCreate()
        notificationHelper.createChannels()
        reconcileReminders()
        val started = System.currentTimeMillis()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { drafts.migrate() }.onFailure { android.util.Log.w("VoiceDiary", "Draft upgrade deferred") }
            // Only reconcile pre-launch files. Snapshot candidates before reading Room so
            // a concurrent import cannot introduce a new path into this sweep.
            runCatching {
                val candidates = listOf("photos", "voicenotes").flatMap {
                    filesDir.resolve(it).listFiles().orEmpty().filter { file ->
                        file.isFile && file.lastModified() in 1 until started
                    }
                }
                val db = database.get()
                val referenced = db.photoDao().allPaths().toSet() + db.voiceNoteDao().allPaths()
                reconcileMedia(candidates, referenced)
            }.onFailure { android.util.Log.w("VoiceDiary", "Media cleanup deferred") }
            for (folder in listOf("photos", "voicenotes")) {
                filesDir.resolve(folder).listFiles()?.forEach { file ->
                    if (file.isFile && !file.name.startsWith(".")) {
                        runCatching { storage.upgrade(file) }.onFailure {
                            android.util.Log.w("VoiceDiary", "Media upgrade deferred")
                        }
                    }
                }
            }
        }
    }

    /**
     * WorkManager jobs can be lost (force-stop, some OEM "battery cleaners") while the
     * stored "reminders on" flag survives. Re-schedule on every start if the flag says
     * reminders should be on — the unique-name enqueues make this idempotent.
     */
    private fun reconcileReminders() {
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                val enabled = settingsDataStore.reminderEnabled.first()
                if (enabled) {
                    val hour = settingsDataStore.reminderHour.first()
                    val minute = settingsDataStore.reminderMinute.first()
                    reminderScheduler.scheduleDailyReminder(hour, minute)
                    reminderScheduler.scheduleWeeklySummary()
                }
            } catch (_: Exception) {
                // Never block startup on reminder reconciliation.
            }
        }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()
}

// The directory entry is the durable record of pending cleanup. Never touch
// unrelated files or media still referenced by a deleted note or trashed entry.
internal fun reconcileMedia(candidates: List<java.io.File>, referenced: Set<String>) {
    val managed = Regex("""(?:(?:audio|photo)_[a-fA-F0-9-]{36}_.+|(?:photo|rec|import)_[0-9]{13}\..+|\.sealed.*\.tmp)""")
    candidates.filter { it.absolutePath !in referenced && managed.matches(it.name) }
        .forEach { it.delete() }
}
