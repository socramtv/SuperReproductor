package com.example.superplayer.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.WorkManager
import com.example.superplayer.R
import com.example.superplayer.ui.MainActivity
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Avisos a todos los usuarios, sin servidor de notificaciones: viajan dentro del mismo archivo remoto del control de acceso,
 * en una lista "notices":
 *   "notices": [ {"id":"n1735000000000","title":"Nueva lista","text":"Ya está la lista de invierno","until":"2026-12-31","from":"2026-12-25"} ]
 * La app baja el archivo al abrirse y cada ~30 min en segundo plano ([NoticeWorker]); cada aviso sale una sola vez en este dispositivo
 * (se recuerda por "id") y solo mientras no pase su fecha "until". Se envían desde Ajustes de acceso → «Enviar aviso».
 */
object Notices {
    private const val PREFS = "notices"
    private const val K_SEEN = "seen"
    private const val CHANNEL = "avisos"

    private fun day(text: String, endOfDay: Boolean): Long? {
        if (text.isBlank()) return null
        return try {
            val f = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            val d = f.parse(text.trim().take(10)) ?: return null
            d.time + if (endOfDay) 86_399_000L else 0L
        } catch (e: Exception) { null }
    }

    private fun canNotify(c: Context): Boolean =
        (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(c, android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            NotificationManagerCompat.from(c).areNotificationsEnabled()

    /** Enseña los avisos nuevos del archivo [text] (los ya vistos o caducados no). Se puede llamar desde cualquier hilo. */
    fun process(c: Context, text: String) {
        val app = c.applicationContext
        val arr = try { JSONObject(text).optJSONArray("notices") } catch (e: Exception) { null } ?: return
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = HashSet(p.getStringSet(K_SEEN, emptySet()) ?: emptySet())
        val now = System.currentTimeMillis()
        var shown = 0
        var changed = false
        for (i in arr.length() - 1 downTo 0) { // del más nuevo al más viejo
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank() || id in seen) continue
            val until = day(o.optString("until"), true)
            val from = day(o.optString("from"), false)
            if (until != null && now > until) { seen.add(id); changed = true; continue }
            if (from != null && now < from) continue
            if (shown >= 3) { seen.add(id); changed = true; continue } // no se llena la barra: solo los 3 más nuevos
            if (!canNotify(app)) break // sin permiso no se marcan como vistos: saldrán cuando se conceda
            show(app, o.optString("title").ifBlank { app.getString(R.string.app_name) }, o.optString("text"), id)
            seen.add(id); changed = true; shown++
        }
        if (changed) {
            // La lista de vistos no crece sin fin: solo se guardan los que siguen en el archivo.
            val inFile = HashSet<String>()
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.optString("id")?.let { inFile.add(it) }
            p.edit().putStringSet(K_SEEN, seen.filter { it in inFile }.toSet()).apply()
        }
    }

    private fun show(c: Context, title: String, text: String, id: String) {
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, c.getString(R.string.notice_channel), NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(
            c, id.hashCode(),
            Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_timer)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        try { NotificationManagerCompat.from(c).notify(("notice" + id).hashCode(), n) } catch (e: SecurityException) { }
    }

    /** Comprueba cada ~30 min, con la app cerrada, si hay avisos nuevos (solo si hay archivo remoto configurado y con red). */
    fun schedule(c: Context) {
        try {
            val req = PeriodicWorkRequestBuilder<NoticeWorker>(30, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(c.applicationContext).enqueueUniquePeriodicWork("avisos", ExistingPeriodicWorkPolicy.KEEP, req)
        } catch (e: Exception) { }
    }
}

class NoticeWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        try { AccessControl.refreshSync(applicationContext) } catch (e: Exception) { }
        return Result.success()
    }
}
