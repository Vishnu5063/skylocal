package com.skylocal.s24

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Battery-friendly background research monitor powered by Android WorkManager.
 * Periodically checks the user's followed topics, saves fresh digests in LocalMemory,
 * and posts a concise notification briefing whenever updates are fetched.
 */
class ResearchBriefingWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        if (!prefs.researchAlertsEnabled) return Result.success()
        val memory = LocalMemory(applicationContext)
        val topics = memory.getTopics().take(4)
        if (topics.isEmpty()) return Result.success()

        val updates = mutableListOf<String>()
        for (topic in topics) {
            try {
                val res = WebResearch.researchAndSummarize(applicationContext, prefs, "latest updates $topic", deepRead = false)
                if (res.sources.isNotEmpty()) {
                    memory.saveDigest(topic, res.summary)
                    updates.add("$topic: ${res.summary.take(90)}")
                }
            } catch (_: Exception) {}
        }

        if (updates.isNotEmpty()) {
            postNotification(applicationContext, updates.joinToString("\n"))
        }
        return Result.success()
    }

    private fun postNotification(ctx: Context, body: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val chId = "skylocal_briefings_ch"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(chId, "SkyLocal Research Briefings", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val open = PendingIntent.getActivity(
            ctx, 2402,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(ctx, chId)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("SkyLocal Research Briefing")
            .setContentText(body.lines().firstOrNull().orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(2402, notif)
        } catch (_: SecurityException) {}
    }

    companion object {
        private const val WORK_NAME = "skylocal_research_briefing"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<ResearchBriefingWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }

        fun runNow(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<ResearchBriefingWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueue(req)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
