package com.example.superplayer.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.example.superplayer.telegram.TelegramAccountFactory
import java.io.File

/** «Borrar datos descargados»: caché de la app y archivos que Telegram ha ido bajando. No toca sesión, listas, favoritos ni ajustes. */
object StorageCleaner {
    private fun tdFiles(ctx: Context) = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "tdlib_files")

    private fun cacheChildren(ctx: Context): List<File> {
        val out = ArrayList<File>()
        for (root in listOfNotNull(ctx.cacheDir, ctx.externalCacheDir)) {
            root.listFiles()?.forEach { if (it.name != "timeshift") out.add(it) } // el buffer de pausa en directo puede estar en uso
        }
        return out
    }

    fun size(f: File): Long {
        if (!f.exists()) return 0L
        if (f.isFile) return f.length()
        var n = 0L
        f.listFiles()?.forEach { n += size(it) }
        return n
    }

    /** Bytes que se liberarían (llamar fuera del hilo principal). */
    fun usedBytes(ctx: Context): Long = cacheChildren(ctx).sumOf { size(it) } + size(tdFiles(ctx))

    /** Desglose para el diálogo (llamar fuera del hilo principal): lo que se borra y lo que no. */
    fun report(ctx: Context): String {
        val files = size(tdFiles(ctx))
        val cache = cacheChildren(ctx).sumOf { size(it) }
        val db = size(File(ctx.filesDir, "tdlib"))
        var code = 0L
        try {
            code += File(ctx.applicationInfo.sourceDir).length()
            ctx.applicationInfo.nativeLibraryDir?.let { code += size(File(it)) }
        } catch (e: Exception) { }
        val other = (size(ctx.filesDir) - db).coerceAtLeast(0L)
        return "Se borra:\n• Descargas de Telegram: ${format(files)}\n• Caché de la app: ${format(cache)}\n\n" +
            "No se borra:\n• Base de datos de Telegram (chats y sesión): ${format(db)}\n• La app y sus librerías: ${format(code)}\n• Otros datos de la app: ${format(other)}"
    }

    fun format(bytes: Long): String =
        if (bytes >= 1L shl 30) String.format(java.util.Locale.US, "%.1f GB", bytes / 1073741824.0)
        else String.format(java.util.Locale.US, "%.0f MB", bytes / 1048576.0)

    /** Borra todo y avisa con los bytes liberados (en el hilo principal). */
    fun clear(ctx: Context, onDone: (Long) -> Unit) {
        val app = ctx.applicationContext
        Thread {
            val before = usedBytes(app)
            cacheChildren(app).forEach { try { it.deleteRecursively() } catch (e: Exception) { } }
            try { TelegramAccountFactory.create(app)?.cleanCache(true) } catch (e: Throwable) { }
            // TDLib borra en segundo plano: se mide un poco después.
            try { Thread.sleep(2500) } catch (e: InterruptedException) { }
            val freed = (before - usedBytes(app)).coerceAtLeast(0L)
            Handler(Looper.getMainLooper()).post { onDone(freed) }
        }.start()
    }
}
