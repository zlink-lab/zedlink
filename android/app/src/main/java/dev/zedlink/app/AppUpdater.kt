package dev.zedlink.app

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Self-update from GitHub Releases, outside any store: check → «Обновить» → download, verify (SHA-256,
 * package, version, same signing key) → PackageInstaller. Android shows its own confirmation unless it
 * lets an app update itself silently (Android 12+, after the first in-app update).
 */
class AppUpdater(private val context: Context, private val scope: CoroutineScope) {
    enum class Busy { CHECKING, DOWNLOADING, INSTALLING }

    var available by mutableStateOf<AvailableUpdate?>(null); private set
    var busy by mutableStateOf<Busy?>(null); private set
    var progress by mutableStateOf(0f); private set
    var message by mutableStateOf(""); private set
    /** The «вышла новая версия» dialog. */
    var prompt by mutableStateOf(false); private set
    var lastChecked by mutableStateOf(0L); private set

    private val preferences = context.getSharedPreferences("zlink-updates", 0)
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    private var job: Job? = null
    private var resumeAfterPermission = false
    /** Set by the first check after the process started: every start looks for a new version once. */
    private var checkedThisRun = false

    init { lastChecked = preferences.getLong("checkedAt", 0) }

    val installedVersionName: String get() = BuildConfig.VERSION_NAME
    val installedVersionCode: Int get() = BuildConfig.VERSION_CODE

    /** Activity start: periodic check (release builds only) and resume after the «unknown apps» permission. */
    fun onForeground(activity: Activity) {
        InstallStatus.message.takeIf { it.isNotBlank() }?.let { message = it; InstallStatus.message = ""; if (busy == Busy.INSTALLING) busy = null }
        if (resumeAfterPermission && canInstall()) { resumeAfterPermission = false; install(activity); return }
        if (UpdateFeed.shouldCheck(BuildConfig.DEBUG, System.currentTimeMillis(), lastChecked, checkedThisRun, CHECK_INTERVAL_MS)) check(manual = false)
    }

    fun check(manual: Boolean = true) {
        if (busy != null) return
        busy = Busy.CHECKING
        checkedThisRun = true
        if (manual) message = ""
        job = scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { fetchUpdate() } }
            busy = null
            lastChecked = System.currentTimeMillis()
            preferences.edit().putLong("checkedAt", lastChecked).apply()
            result.onSuccess { update ->
                available = update
                if (update == null) { if (manual) message = "Установлена последняя версия." }
                else if (manual || preferences.getInt("dismissed", 0) != update.versionCode) prompt = true
            }.onFailure { if (manual) message = "Не удалось проверить обновления: ${it.message ?: it.javaClass.simpleName}" }
        }
    }

    fun showPrompt() { if (available != null) prompt = true }

    /** «Позже»: no automatic prompt for this version again; Settings still offers it. */
    fun later() {
        prompt = false
        available?.let { preferences.edit().putInt("dismissed", it.versionCode).apply() }
    }

    fun cancel() {
        job?.cancel(); job = null
        if (busy != Busy.INSTALLING) busy = null
    }

    fun install(activity: Activity) {
        val update = available ?: return
        if (busy != null) return
        prompt = false
        message = ""
        val installed = installedSigner()
        if (update.manifest.signer.isNotBlank() && installed != null && update.manifest.signer != installed) {
            message = "Эта сборка подписана другим ключом, Android не обновит её поверх. Один раз удалите ZLink и поставьте APK из релиза вручную, дальше обновления пойдут сами."
            return
        }
        if (!canInstall()) {
            resumeAfterPermission = true
            message = "Разрешите ZLink устанавливать приложения и вернитесь — обновление продолжится."
            runCatching { activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))) }
                .onFailure { message = "Откройте Настройки → Приложения → ZLink → «Установка неизвестных приложений» и разрешите." }
            return
        }
        busy = Busy.DOWNLOADING
        progress = 0f
        job = scope.launch {
            val result = runCatching {
                val apk = withContext(Dispatchers.IO) { download(update) }
                withContext(Dispatchers.IO) { verify(apk, update) }
                busy = Busy.INSTALLING
                withContext(Dispatchers.IO) { commit(apk, update) }
            }
            result.onFailure {
                busy = null
                if (it !is kotlinx.coroutines.CancellationException) message = "Обновление не установлено: ${it.message ?: it.javaClass.simpleName}"
            }
        }
    }

    fun openReleasePage(activity: Activity) {
        val url = available?.release?.pageUrl?.takeIf { it.isNotBlank() } ?: "https://github.com/${UpdateFeed.REPOSITORY}/releases"
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    private fun canInstall() = Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    private fun get(url: String, limit: Long): String {
        http.newCall(request(url)).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("GitHub ответил ${response.code}")
            val body = response.body ?: throw IllegalStateException("пустой ответ")
            if (body.contentLength() > limit) throw IllegalStateException("слишком большой ответ")
            return body.string()
        }
    }

    private fun request(url: String) = Request.Builder().url(url)
        .header("User-Agent", "ZLink-Android/${BuildConfig.VERSION_NAME}")
        .header("Accept", if (url.startsWith("https://api.github.com/")) "application/vnd.github+json" else "*/*")
        .build()

    private fun fetchUpdate(): AvailableUpdate? {
        val release = UpdateFeed.newestRelease(get(UpdateFeed.RELEASES_URL, 16L shl 20)) ?: return null
        val manifest = UpdateFeed.manifest(get(release.manifestUrl, 64L shl 10))
        return UpdateFeed.offer(release, manifest, installedVersionCode, Build.VERSION.SDK_INT)
    }

    private fun download(update: AvailableUpdate): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.filter { it.name != "${update.versionCode}.apk" }?.forEach { it.delete() }
        val target = File(dir, "${update.versionCode}.apk")
        if (target.length() == update.manifest.size && sha256(target) == update.manifest.sha256) { progress = 1f; return target }
        val partial = File(dir, "${update.versionCode}.part")
        http.newCall(request(update.apkUrl)).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("загрузка: HTTP ${response.code}")
            val body = response.body ?: throw IllegalStateException("пустой APK")
            val total = update.manifest.size
            body.byteStream().use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        done += read
                        if (done > total) throw IllegalStateException("APK больше, чем в update.json")
                        progress = done.toFloat() / total
                        if (job?.isActive == false) throw kotlinx.coroutines.CancellationException()
                    }
                }
            }
        }
        if (!partial.renameTo(target)) throw IllegalStateException("не удалось сохранить APK")
        return target
    }

    private fun verify(apk: File, update: AvailableUpdate) {
        if (apk.length() != update.manifest.size) { apk.delete(); throw IllegalStateException("размер APK не совпал") }
        if (sha256(apk) != update.manifest.sha256) { apk.delete(); throw IllegalStateException("контрольная сумма APK не совпала") }
        val info = archiveInfo(apk) ?: throw IllegalStateException("Android не смог прочитать APK")
        if (info.packageName != context.packageName) throw IllegalStateException("APK другого приложения (${info.packageName})")
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        if (code != update.versionCode.toLong()) throw IllegalStateException("версия APK $code вместо ${update.versionCode}")
        val signer = signers(info)
        val installed = installedSigner()
        if (signer != null && installed != null && signer != installed)
            throw IllegalStateException("APK подписан другим ключом")
    }

    private fun commit(apk: File, update: AvailableUpdate) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("zlink.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
                val callback = Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName)
                    .putExtra(EXTRA_VERSION, update.versionName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                session.commit(PendingIntent.getBroadcast(context, sessionId, callback, flags).intentSender)
            }
        } catch (error: Throwable) {
            runCatching { installer.abandonSession(sessionId) }
            throw error
        }
    }

    private fun archiveInfo(apk: File): PackageInfo? {
        val pm = context.packageManager
        return if (Build.VERSION.SDK_INT >= 28)
            pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES)?.takeIf { it.signingInfo != null }
                ?: @Suppress("DEPRECATION") pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES)
        else @Suppress("DEPRECATION") pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES)
    }

    /** SHA-256 of the installed app's signing certificate (lowercase hex), null if unknown. */
    fun installedSigner(): String? = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= 28) pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        else @Suppress("DEPRECATION") pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        signers(info)
    }.getOrNull()

    private fun signers(info: PackageInfo): String? {
        val certs = if (Build.VERSION.SDK_INT >= 28 && info.signingInfo != null) {
            val signing = info.signingInfo!!
            if (signing.hasMultipleSigners()) signing.apkContentsSigners else signing.signingCertificateHistory?.takeLast(1)?.toTypedArray()
        } else @Suppress("DEPRECATION") info.signatures
        val list = certs?.map { UpdateFeed.hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }?.sorted()
        return list?.takeIf { it.isNotEmpty() }?.joinToString(",")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val read = input.read(buffer); if (read < 0) break; digest.update(buffer, 0, read) }
        }
        return UpdateFeed.hex(digest.digest())
    }

    /** Process-wide: the install result arrives in a receiver, possibly while no screen is showing. */
    internal object InstallStatus { @Volatile var message: String = "" }

    companion object {
        const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
        const val EXTRA_VERSION = "zlink.update.version"
        const val CHANNEL = "zlink-updates"
    }
}

/** PackageInstaller session result: shows Android's confirmation, or records why the install failed. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                if (confirm == null) AppUpdater.InstallStatus.message = "Android не показал подтверждение установки."
                else runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { AppUpdater.InstallStatus.message = "Не удалось открыть подтверждение установки: ${it.message}" }
            }
            PackageInstaller.STATUS_SUCCESS -> Unit // this process is replaced; UpdatedReceiver greets the new one
            PackageInstaller.STATUS_FAILURE_ABORTED -> AppUpdater.InstallStatus.message = "Установка отменена."
            else -> AppUpdater.InstallStatus.message = "Android не установил обновление (код $status): " +
                (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "без пояснения")
        }
    }
}

/** After an update replaced the app (its process is killed), a notification brings it back with one tap. */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (Build.VERSION.SDK_INT >= 26) context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(AppUpdater.CHANNEL, "Обновления ZLink", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, AppUpdater.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("ZLink обновлён до ${BuildConfig.VERSION_NAME}")
            .setContentText("Нажмите, чтобы открыть.")
            .setContentIntent(open).setAutoCancel(true).build()
        try { manager.notify(4711, notification) } catch (_: SecurityException) {}
    }
}
