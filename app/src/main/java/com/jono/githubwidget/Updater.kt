package com.jono.githubwidget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Downloads an app's latest release APK (tag build-N, N = versionCode) and installs it with
 * Android's installer. Once Repos has installed an app, Android lets it update that app again
 * without a confirm screen, which is what makes background auto-updates possible.
 */
object Updater {
    class Target(val repo: Store.Repo, val pkg: String, val installed: Long, val build: Int)
    class Release(val build: Long, val assetId: Long, val name: String)

    /** Installed apps from your repos with a newer successful build on GitHub. */
    fun pending(ctx: Context): List<Target> = Store.repos(ctx).mapNotNull { r ->
        val build = r.lastBuild ?: return@mapNotNull null
        val app = Apps.installed(ctx, r) ?: return@mapNotNull null
        if (build > app.build) Target(r, app.pkg, app.build, build) else null
    }

    /** Pending updates auto-update should try: not one that already failed or needed a tap at this build. */
    fun autoPending(ctx: Context) = pending(ctx).filter { Store.skipBuild(ctx, it.pkg) < it.build }

    fun canInstall(ctx: Context) = ctx.packageManager.canRequestPackageInstalls()

    /** Blocking. The repo's latest release and its APK. */
    fun latestRelease(ctx: Context, repo: Store.Repo): Release {
        val token = Store.token(ctx) ?: throw IOException("No GitHub token")
        val j = JSONObject(GitHubApi.get(token, "/repos/${repo.fullName}/releases/latest"))
        val tag = j.getString("tag_name")
        val build = tag.removePrefix("build-").toLongOrNull() ?: throw IOException("Unexpected release tag \"$tag\"")
        val assets = j.getJSONArray("assets")
        val apks = (0 until assets.length()).map { assets.getJSONObject(it) }
            .filter { it.getString("name").endsWith(".apk", ignoreCase = true) }
        val pick = apks.firstOrNull { it.getString("name").removeSuffix(".apk").equals(repo.name, true) }
            ?: apks.firstOrNull() ?: throw IOException("Release $tag has no APK")
        return Release(build, pick.getLong("id"), pick.getString("name"))
    }

    /** Blocking. Downloads the APK into the cache, reporting progress 0..1 (or -1 if unknown). */
    fun download(ctx: Context, repo: Store.Repo, r: Release, progress: (Float) -> Unit = {}): File {
        val token = Store.token(ctx) ?: throw IOException("No GitHub token")
        val conn = URL("https://api.github.com/repos/${repo.fullName}/releases/assets/${r.assetId}")
            .openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("Accept", "application/octet-stream")
        conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        conn.setRequestProperty("User-Agent", "repos-android-widget")
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = false
        val out = File(File(ctx.cacheDir, "apks").apply { mkdirs() }, "${repo.name}.apk")
        try {
            // GitHub redirects to a signed download URL, which must be fetched without the token.
            val (stream, length) = when (val code = conn.responseCode) {
                200 -> conn.inputStream to conn.contentLengthLong
                301, 302, 303, 307, 308 -> {
                    val location = conn.getHeaderField("Location") ?: throw IOException("Download redirect had no URL")
                    val file = URL(location).openConnection() as HttpURLConnection
                    file.setRequestProperty("User-Agent", "repos-android-widget")
                    file.connectTimeout = 20_000
                    file.readTimeout = 30_000
                    if (file.responseCode != 200) throw IOException("Download failed (${file.responseCode})")
                    file.inputStream to file.contentLengthLong
                }
                else -> throw IOException("Download failed ($code)")
            }
            copy(stream, out, length, progress)
        } finally {
            conn.disconnect()
        }
        return out
    }

    /** Hands the APK to Android's installer; the result goes to [status]. */
    fun install(ctx: Context, pkg: String, apk: File, status: (sessionId: Int) -> IntentSender) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            session.commit(status(id))
        }
        apk.delete()
    }

    // --- Background auto-update ---

    /** Installs still waiting for a result, so Repos updates itself only after the others land. */
    private val waiting = ConcurrentHashMap<String, CountDownLatch>()

    fun done(pkg: String) { waiting.remove(pkg)?.countDown() }

    /** Blocking. Updates every app that's behind, Repos itself last. Never shows a screen. */
    fun runAuto(ctx: Context) {
        if (!Store.autoUpdate(ctx) || !canInstall(ctx) || Store.token(ctx) == null) return
        val targets = autoPending(ctx).sortedBy { it.pkg == ctx.packageName }
        for (t in targets) {
            if (t.pkg == ctx.packageName) {
                // Installing Repos ends this process, so let the other installs report first.
                waiting.values.toList().forEach { it.await(90, TimeUnit.SECONDS) }
            }
            try {
                val rel = latestRelease(ctx, t.repo)
                if (rel.build <= t.installed) continue
                val apk = download(ctx, t.repo, rel)
                waiting[t.pkg] = CountDownLatch(1)
                install(ctx, t.pkg, apk) { id ->
                    PendingIntent.getBroadcast(
                        ctx, id,
                        Intent(ctx, AutoInstallReceiver::class.java)
                            .putExtra(EXTRA_PKG, t.pkg)
                            .putExtra(EXTRA_NAME, t.repo.name)
                            .putExtra(EXTRA_BUILD, rel.build),
                        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ).intentSender
                }
            } catch (e: Exception) {
                done(t.pkg)
                Store.setSkip(ctx, t.pkg, t.build.toLong(), "${t.repo.name}: ${e.message ?: "update failed"}")
            }
        }
        waiting.values.toList().forEach { it.await(90, TimeUnit.SECONDS) }
    }

    const val EXTRA_PKG = "pkg"
    const val EXTRA_NAME = "name"
    const val EXTRA_BUILD = "build"

    private fun copy(input: InputStream, out: File, length: Long, progress: (Float) -> Unit) {
        input.use { src ->
            out.outputStream().use { dst ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                var last = -1
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    dst.write(buf, 0, n)
                    total += n
                    val pct = if (length > 0) (total * 100 / length).toInt() else -1
                    if (pct != last) {
                        last = pct
                        progress(if (pct >= 0) pct / 100f else -1f)
                    }
                }
            }
        }
    }
}
