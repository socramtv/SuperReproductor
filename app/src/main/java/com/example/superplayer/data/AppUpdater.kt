package com.example.superplayer.data

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import com.example.superplayer.R
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Actualización dentro de la app (sin navegador, vale también en TV): baja el APK a la caché y lo instala con PackageInstaller.
 * Android siempre pide una confirmación del sistema («¿Quieres actualizar esta app?»); una instalación totalmente silenciosa
 * solo es posible con permisos de sistema o root.
 */
object AppUpdater {
    const val ACTION_RESULT = "com.example.superplayer.INSTALL_RESULT"

    /** ¿Puede esta app instalar APK? Si no, abre el ajuste del sistema para permitirlo y devuelve false. */
    fun ensureCanInstall(c: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()) return true
        try {
            c.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + c.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) { }
        return false
    }

    /** Descarga [url] a la caché. [progress] (0..1, o -1 si no se sabe) se llama desde el hilo de descarga; [cancelled] se consulta a menudo. Bloquea. */
    fun download(c: Context, url: String, progress: (Float) -> Unit, cancelled: () -> Boolean): File {
        val dir = File(c.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "SocramTV.apk")
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "SocramTV")
            if (conn.responseCode !in 200..299) throw java.io.IOException("HTTP " + conn.responseCode)
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = 0L
                    while (true) {
                        if (cancelled()) throw java.io.IOException("cancelado")
                        val n = input.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - last > 200) { last = now; progress(if (total > 0) done.toFloat() / total else -1f) }
                    }
                }
            }
            progress(1f)
        } finally {
            conn.disconnect()
        }
        if (out.length() < 1_000_000L) throw java.io.IOException("archivo incompleto")
        return out
    }

    /** Entrega el APK al instalador del sistema; el resultado llega a [InstallResultReceiver]. */
    fun install(c: Context, apk: File) {
        val app = c.applicationContext
        val pi = app.packageManager.packageInstaller
        val id = pi.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        pi.openSession(id).use { s ->
            apk.inputStream().use { i ->
                s.openWrite("SocramTV", 0, apk.length()).use { o ->
                    i.copyTo(o)
                    s.fsync(o)
                }
            }
            val intent = Intent(app, InstallResultReceiver::class.java).setAction(ACTION_RESULT)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pend = PendingIntent.getBroadcast(app, id, intent, flags)
            s.commit(pend.intentSender)
        }
    }
}

/** Recibe el resultado de la instalación: pide la confirmación al usuario o avisa del error. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) try { c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { }
            }
            PackageInstaller.STATUS_SUCCESS -> { }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                Toast.makeText(c, c.getString(R.string.update_install_fail, msg), Toast.LENGTH_LONG).show()
            }
        }
    }
}
