package com.jono.githubwidget

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.math.min

/**
 * The Update chip: a small card over the home screen that downloads the repo's latest APK and
 * installs it. Android asks to confirm the first time Repos updates an app; after that, updates
 * of that app (by tap or in the background) go straight through.
 */
class UpdateActivity : Activity() {
    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var bar: ProgressBar
    private lateinit var action: Button
    private var repo: Store.Repo? = null
    private var busy = false
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val width = min(resources.displayMetrics.widthPixels - (48 * dp).toInt(), (360 * dp).toInt())

        val root = FrameLayout(this).apply { setOnClickListener { if (!busy) finish() } }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setBackgroundResource(R.drawable.widget_bg)
            val pad = (20 * dp).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val icon = ImageView(this)
        head.addView(icon, LinearLayout.LayoutParams((36 * dp).toInt(), (36 * dp).toInt()).apply { marginEnd = (12 * dp).toInt() })
        title = TextView(this).apply { textSize = 17f; setTextColor(getColor(R.color.widget_text)) }
        head.addView(title)
        card.addView(head)
        status = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.widget_subtext))
            setPadding(0, (12 * dp).toInt(), 0, (8 * dp).toInt())
        }
        card.addView(status)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; isIndeterminate = true }
        card.addView(bar)
        action = Button(this).apply { visibility = View.GONE }
        card.addView(action)
        root.addView(card, FrameLayout.LayoutParams(width, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        setContentView(root)

        if (intent.action == ACTION_STATUS) {
            // The installer's result arrived after this card was closed: show it in a fresh one.
            started = true
            title.text = "Update"
            onNewIntent(intent)
            return
        }
        repo = findRepo(intent)
        val r = repo
        if (r == null) {
            fail("Couldn't tell which repo to update.")
            return
        }
        title.text = "Updating ${r.name}"
        Apps.installed(this, r)?.let { app ->
            try { icon.setImageDrawable(packageManager.getApplicationIcon(app.pkg)) } catch (e: Exception) {}
        }
    }

    override fun onResume() {
        super.onResume()
        if (started || repo == null) return
        if (!Updater.canInstall(this)) {
            // Android's one-time "Install unknown apps" switch for Repos. Coming back retries.
            status.text = "First, let Repos install apps: turn on \"Allow from this source\", then come back."
            bar.visibility = View.GONE
            showAction("Open setting") {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
            return
        }
        start(repo!!)
    }

    private fun start(r: Store.Repo) {
        started = true
        busy = true
        action.visibility = View.GONE
        bar.visibility = View.VISIBLE
        status.text = "Checking the latest release…"
        val pkg = Apps.pkgFor(r)
        Thread {
            try {
                val rel = Updater.latestRelease(this, r)
                runOnUiThread { status.text = "Downloading build ${rel.build}…" }
                val apk = Updater.download(this, r, rel) { f ->
                    runOnUiThread {
                        if (f < 0) bar.isIndeterminate = true
                        else { bar.isIndeterminate = false; bar.progress = (f * 100).toInt() }
                    }
                }
                runOnUiThread { status.text = "Installing build ${rel.build}…"; bar.isIndeterminate = true }
                Updater.install(this, pkg, apk) { id ->
                    PendingIntent.getActivity(
                        this, id,
                        Intent(this, UpdateActivity::class.java)
                            .setAction(ACTION_STATUS)
                            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            .putExtra(Updater.EXTRA_PKG, pkg)
                            .putExtra(Updater.EXTRA_BUILD, rel.build),
                        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ).intentSender
                }
            } catch (e: Exception) {
                runOnUiThread { fail(e.message ?: "Update failed") }
            }
        }.start()
    }

    /** Installer results come back here (singleTop). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action != ACTION_STATUS) return
        val pkg = intent.getStringExtra(Updater.EXTRA_PKG) ?: return
        val build = intent.getLongExtra(Updater.EXTRA_BUILD, 0)
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                status.text = "Confirm the update…"
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.let { startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                busy = false
                Store.clearSkip(this, pkg)
                status.text = "Updated to build $build. Next time it'll update by itself."
                bar.visibility = View.GONE
                Thread { WidgetRenderer.renderAll(applicationContext) }.start()
                status.postDelayed({ finish() }, 1500)
            }
            else -> fail(intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Install failed")
        }
    }

    private fun fail(msg: String) {
        busy = false
        bar.visibility = View.GONE
        status.text = "⚠ $msg"
        repo?.let { r -> showAction("Download in browser instead") { Apps.start(this, Apps.browserIntent(this, r.releasesUrl)); finish() } }
    }

    private fun showAction(text: String, onClick: () -> Unit) {
        action.text = text
        action.visibility = View.VISIBLE
        action.setOnClickListener { onClick() }
    }

    /** The repo, from its full name or any github.com/<owner>/<repo>/… link. */
    private fun findRepo(i: Intent): Store.Repo? {
        val full = i.getStringExtra(EXTRA_REPO) ?: i.data?.pathSegments?.takeIf { it.size >= 2 }?.let { "${it[0]}/${it[1]}" }
        return Store.repos(this).firstOrNull { it.fullName.equals(full, ignoreCase = true) }
    }

    companion object {
        const val ACTION_STATUS = "com.jono.githubwidget.INSTALL_STATUS"
        const val EXTRA_REPO = "repo"

        fun intent(ctx: android.content.Context, releasesUrl: String) =
            Intent(ctx, UpdateActivity::class.java).setData(Uri.parse(releasesUrl))
    }
}
