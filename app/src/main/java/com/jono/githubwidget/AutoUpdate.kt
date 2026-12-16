package com.jono.githubwidget

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

/** Installs pending updates in the background, on Wi-Fi (unmetered) only. */
class AutoUpdateJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val ctx = applicationContext
        Thread {
            try {
                Updater.runAuto(ctx)
            } catch (e: Exception) {
                Crash.record(ctx, e, fatal = false)
            } finally {
                WidgetRenderer.renderAll(ctx)
                jobFinished(params, false)
            }
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters) = true

    companion object {
        private const val ID = 3

        /** Called after each refresh: queues a run when something is waiting to be installed. */
        fun scheduleIfNeeded(ctx: Context) {
            if (!Store.autoUpdate(ctx) || !Updater.canInstall(ctx)) return
            if (Updater.autoPending(ctx).isEmpty()) return
            val js = ctx.getSystemService(JobScheduler::class.java)
            if (js.getPendingJob(ID) != null) return
            js.schedule(
                JobInfo.Builder(ID, ComponentName(ctx, AutoUpdateJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setRequiresStorageNotLow(true)
                    .build()
            )
        }
    }
}

/** Results of background installs. It never opens a screen: an app that needs a tap keeps its Update chip. */
class AutoInstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pkg = intent.getStringExtra(Updater.EXTRA_PKG) ?: return
        val name = intent.getStringExtra(Updater.EXTRA_NAME) ?: pkg
        val build = intent.getLongExtra(Updater.EXTRA_BUILD, 0)
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS -> {
                Store.clearSkip(ctx, pkg)
                Store.logAuto(ctx, "$name → build $build")
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Android wants a confirm tap (first update since it was installed from the browser).
                val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
                if (id >= 0) try { ctx.packageManager.packageInstaller.abandonSession(id) } catch (e: Exception) {}
                Store.setSkip(ctx, pkg, build, "$name: needs one tap on Update, then it updates by itself")
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "install failed"
                Store.setSkip(ctx, pkg, build, "$name: $msg")
            }
        }
        Updater.done(pkg)
        WidgetRenderer.renderAll(ctx)
    }
}
