package com.example.superplayer.data

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * ¿Hay una versión más nueva que la instalada? Mira dos sitios y se queda con el build más alto:
 *  - la última «Release» del repositorio en GitHub (la crea el workflow con el APK suelto, ver .github/workflows/build.yml);
 *  - el aviso "update" del archivo remoto de acceso (ver Notices / «Avisar de versión nueva»).
 */
object UpdateChecker {
    const val REPO = "socramtv/SuperReproductor"
    /** Enlace fijo: siempre baja el APK de la última release. */
    const val APK_URL = "https://github.com/$REPO/releases/latest/download/SocramTV.apk"

    class Info(val build: Int, val url: String, val text: String)

    fun current(): Int = com.example.superplayer.BuildConfig.VERSION_CODE

    /** Bloquea: hilo de fondo. Devuelve la versión más nueva que la instalada, o null. */
    fun latest(c: Context): Info? {
        var best: Info? = null
        try {
            val conn = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 8_000
                conn.readTimeout = 8_000
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.setRequestProperty("User-Agent", "SocramTV")
                if (conn.responseCode in 200..299) {
                    val o = JSONObject(conn.inputStream.bufferedReader().readText())
                    val build = o.optString("tag_name").filter { it.isDigit() }.toIntOrNull() ?: 0
                    var url = ""
                    val assets = o.optJSONArray("assets")
                    if (assets != null) for (i in 0 until assets.length()) {
                        val u = assets.optJSONObject(i)?.optString("browser_download_url").orEmpty()
                        if (u.endsWith(".apk", true)) { url = u; break }
                    }
                    if (build > 0) best = Info(build, url.ifBlank { APK_URL }, "")
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) { }
        try {
            val u = JSONObject(AccessControl.cachedText(c) ?: "{}").optJSONObject("update")
            val b = u?.optInt("build", 0) ?: 0
            if (u != null && b > (best?.build ?: 0)) best = Info(b, u.optString("url").ifBlank { APK_URL }, u.optString("text"))
        } catch (e: Exception) { }
        return best?.takeIf { it.build > current() }
    }
}
