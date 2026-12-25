package com.example.superplayer

import android.app.Application
import android.content.Intent
import android.os.Process
import androidx.appcompat.app.AppCompatDelegate
import com.example.superplayer.data.AppPrefs
import kotlin.system.exitProcess

/**
 * Si algo lanza una excepción no controlada en cualquier punto de la app,
 * en vez de simplemente "cerrarse sola" (que es lo que hace Android por
 * defecto y no deja rastro visible en el teléfono), abrimos una pantalla
 * sencilla con el motivo exacto para poder hacerle una captura y arreglarlo.
 */
class SuperPlayerApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // El control remoto necesita saber qué pantalla está al frente para moverse por ella con la cruceta.
        com.example.superplayer.remote.RemoteServer.trackActivities(this)

        // Modo claro/oscuro (ver MainActivity.toggleTheme y
        // Storage.kt/AppPrefs.isDarkMode): hay que fijarlo aquí, antes de
        // crear ninguna pantalla, para que la app arranque ya en el modo
        // guardado desde el primer fotograma, sin un parpadeo del modo por
        // defecto antes de cambiar al elegido.
        AppCompatDelegate.setDefaultNightMode(
            if (AppPrefs.isDarkMode(this)) AppCompatDelegate.MODE_NIGHT_YES
            else AppCompatDelegate.MODE_NIGHT_NO
        )

        // Tareas de arranque que no hacen falta para pintar la primera pantalla: en segundo plano,
        // para que la app abra antes (antes se hacían todas aquí, bloqueando el arranque).
        Thread({
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) } catch (e: Exception) { }
            // Control de acceso: baja el archivo de PIN si hay uno configurado.
            try { com.example.superplayer.data.AccessControl.refreshAsync(this, force = true) } catch (e: Exception) { }
            // Avisos del administrador: comprobación cada ~30 min con la app cerrada.
            try { com.example.superplayer.data.Notices.schedule(this) } catch (e: Exception) { }
            // Recordatorios de la guía EPG: se vuelven a programar por si el
            // sistema perdió las alarmas (reinicio, "forzar detención"...).
            try {
                com.example.superplayer.reminder.ReminderManager.rescheduleAll(this)
            } catch (e: Exception) {
                // Nunca debe impedir que arranque la app.
            }

            // Avisos de goles: si están activados, se asegura de que haya una alarma pendiente.
            try {
                com.example.superplayer.sports.GoalAlerts.ensureScheduled(this)
            } catch (e: Exception) {
                // Nunca debe impedir que arranque la app.
            }

            // Fila "Continuar viendo" del inicio de Android TV al día (solo hace algo en TV).
            try {
                com.example.superplayer.tv.WatchNextSync.sync(this)
            } catch (e: Exception) {
                // Nunca debe impedir que arranque la app.
            }

            // Restos del buffer de pausa en directo si la app se cerró a la fuerza.
            try {
                com.example.superplayer.player.TimeShiftSession.cleanupLeftovers(this)
            } catch (e: Exception) {
                // Nunca debe impedir que arranque la app.
            }

        }, "app-init").start()

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val trace = throwable.stackTraceToString()
                val intent = Intent(this, CrashActivity::class.java).apply {
                    putExtra(CrashActivity.EXTRA_TRACE, trace)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                startActivity(intent)
            } catch (inner: Throwable) {
                previousHandler?.uncaughtException(thread, throwable)
            }
            Process.killProcess(Process.myPid())
            exitProcess(1)
        }
    }
}
