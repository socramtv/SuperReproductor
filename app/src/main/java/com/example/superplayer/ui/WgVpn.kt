package com.example.superplayer.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.example.superplayer.R
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * VPN integrada con WireGuard (sirve el perfil de Cloudflare WARP generado con wgcf, o cualquier .conf de WireGuard).
 * La configuración se importa desde un archivo o se pega, y se guarda solo en este dispositivo (carpeta privada de la app, fuera de copias de seguridad):
 * NO va en el código ni en el repositorio. Por defecto el túnel solo afecta a esta app («Solo Socram TV+»), no al resto del dispositivo.
 */
object WgVpn {
    private const val PREFS = "wg_vpn"
    private const val K_ONLY_APP = "only_app"

    private class T : Tunnel {
        override fun getName(): String = "SocramVPN"
        override fun onStateChange(newState: Tunnel.State) { }
    }

    private val tunnel = T()
    @Volatile private var backend: GoBackend? = null

    private fun backend(c: Context): GoBackend =
        backend ?: synchronized(this) { backend ?: GoBackend(c.applicationContext).also { backend = it } }

    private fun file(c: Context) = File(c.applicationContext.noBackupFilesDir, "wg.conf")

    fun hasConfig(c: Context) = file(c).exists()

    private fun onlyApp(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(K_ONLY_APP, true)

    private fun setOnlyApp(c: Context, v: Boolean) {
        c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(K_ONLY_APP, v).apply()
    }

    fun isUp(c: Context): Boolean = try { backend(c).getState(tunnel) == Tunnel.State.UP } catch (e: Throwable) { false }

    /** Añade (o quita) «IncludedApplications» para que el túnel solo lo use esta app. */
    private fun withScope(c: Context, raw: String): String {
        val lines = raw.lines().filterNot {
            val k = it.substringBefore('=').trim().lowercase()
            k == "includedapplications" || k == "excludedapplications"
        }.toMutableList()
        if (onlyApp(c)) {
            val i = lines.indexOfFirst { it.trim().equals("[Interface]", true) }
            if (i >= 0) lines.add(i + 1, "IncludedApplications = " + c.packageName)
        }
        return lines.joinToString("\n")
    }

    /** Valida y guarda la configuración. Devuelve null si va bien, o el motivo del error. */
    fun saveConfig(c: Context, raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return c.getString(R.string.wg_empty)
        try {
            Config.parse(ByteArrayInputStream(withScope(c, text).toByteArray(Charsets.UTF_8)))
        } catch (e: Exception) {
            return e.message ?: e.javaClass.simpleName
        }
        file(c).writeText(text)
        return null
    }

    fun importUri(a: Activity, uri: Uri) {
        val text = try { a.contentResolver.openInputStream(uri)?.bufferedReader()?.readText() } catch (e: Exception) { null }
        if (text == null) { Toast.makeText(a, R.string.wg_read_fail, Toast.LENGTH_LONG).show(); return }
        val err = saveConfig(a, text)
        Toast.makeText(a, if (err == null) a.getString(R.string.wg_saved) else a.getString(R.string.wg_bad_config, err), Toast.LENGTH_LONG).show()
    }

    /** Conecta (en segundo plano). [prepare] lanza el permiso de VPN del sistema si hace falta; al aceptarlo hay que volver a llamar a [connect]. */
    fun connect(a: Activity, prepare: (Intent) -> Unit) {
        val consent = VpnService.prepare(a)
        if (consent != null) { prepare(consent); return }
        val f = file(a)
        if (!f.exists()) { Toast.makeText(a, R.string.wg_no_config, Toast.LENGTH_LONG).show(); return }
        val app = a.applicationContext
        Toast.makeText(a, R.string.wg_connecting, Toast.LENGTH_SHORT).show()
        Thread {
            val msg = try {
                val cfg = Config.parse(ByteArrayInputStream(withScope(app, f.readText()).toByteArray(Charsets.UTF_8)))
                backend(app).setState(tunnel, Tunnel.State.UP, cfg)
                app.getString(R.string.wg_connected)
            } catch (e: Throwable) {
                app.getString(R.string.wg_connect_fail, e.message ?: e.javaClass.simpleName)
            }
            a.runOnUiThread { Toast.makeText(app, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }

    /** Registra una cuenta gratuita NUEVA de Cloudflare WARP para este dispositivo (clave propia, generada aquí), la guarda y conecta. */
    fun createWarp(a: Activity, prepare: (Intent) -> Unit) {
        val app = a.applicationContext
        Toast.makeText(a, R.string.wg_creating, Toast.LENGTH_SHORT).show()
        Thread {
            var conf: String? = null
            var error: String? = null
            try { conf = WarpRegistration.create() } catch (e: Throwable) { error = e.message ?: e.javaClass.simpleName }
            a.runOnUiThread {
                val c = conf
                if (c == null) {
                    Toast.makeText(app, app.getString(R.string.wg_create_fail, error ?: ""), Toast.LENGTH_LONG).show()
                } else {
                    val err = saveConfig(app, c)
                    if (err != null) Toast.makeText(app, app.getString(R.string.wg_bad_config, err), Toast.LENGTH_LONG).show()
                    else { Toast.makeText(app, R.string.wg_created, Toast.LENGTH_SHORT).show(); connect(a, prepare) }
                }
            }
        }.start()
    }

    fun disconnect(a: Activity) {
        val app = a.applicationContext
        Thread {
            val msg = try {
                backend(app).setState(tunnel, Tunnel.State.DOWN, null)
                app.getString(R.string.wg_disconnected)
            } catch (e: Throwable) {
                app.getString(R.string.wg_connect_fail, e.message ?: e.javaClass.simpleName)
            }
            a.runOnUiThread { Toast.makeText(app, msg, Toast.LENGTH_SHORT).show() }
        }.start()
    }

    private val GREEN = 0xFF2E9E4F.toInt()
    private val RED = 0xFFE53935.toInt()

    /** Pantalla de la VPN: un interruptor verde/rojo. [prepare]: lanza el permiso del sistema; [pick]: abre el selector de archivos. */
    fun show(a: Activity, prepare: (Intent) -> Unit, pick: () -> Unit, dns: () -> Unit) {
        val d = a.resources.displayMetrics.density
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var updating = false

        val title = android.widget.TextView(a).apply {
            setText(R.string.wg_title)
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val status = android.widget.TextView(a).apply { textSize = 16f; setPadding(0, (4 * d).toInt(), 0, 0) }
        val hint = android.widget.TextView(a).apply { textSize = 13f; setPadding(0, (2 * d).toInt(), 0, 0) }
        val sw = androidx.appcompat.widget.SwitchCompat(a).apply {
            thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
            trackTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(GREEN, RED)
            )
            scaleX = 1.3f; scaleY = 1.3f
        }
        val row = android.widget.LinearLayout(a).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, (16 * d).toInt(), (8 * d).toInt(), (8 * d).toInt())
            val col = android.widget.LinearLayout(a).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(status); addView(hint)
            }
            addView(col, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            addView(sw)
        }
        val box = android.widget.LinearLayout(a).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((24 * d).toInt(), (20 * d).toInt(), (24 * d).toInt(), (4 * d).toInt())
            addView(title); addView(row)
        }

        fun refresh() {
            updating = true
            val up = isUp(a)
            sw.isChecked = up
            status.text = a.getString(if (up) R.string.wg_status_on_big else R.string.wg_status_off_big)
            status.setTextColor(if (up) GREEN else RED)
            hint.text = when {
                up -> a.getString(R.string.wg_hint_scope, a.getString(if (onlyApp(a)) R.string.wg_scope_app else R.string.wg_scope_all))
                hasConfig(a) -> a.getString(R.string.wg_hint_tap_connect)
                else -> a.getString(R.string.wg_hint_create)
            }
            updating = false
        }
        refresh()
        sw.setOnCheckedChangeListener { _, on ->
            if (updating) return@setOnCheckedChangeListener
            if (on) { if (hasConfig(a)) connect(a, prepare) else createWarp(a, prepare) } else disconnect(a)
            // Conectar/desconectar tarda un poco: se vuelve a leer el estado varias veces.
            for (t in longArrayOf(1200, 3000, 6000, 10000)) main.postDelayed({ refresh() }, t)
        }

        AlertDialog.Builder(a)
            .setView(box)
            .setNeutralButton(R.string.wg_more) { _, _ -> showMore(a, prepare, pick, dns) }
            .setNegativeButton(R.string.channel_check_close, null)
            .show()
            .setOnDismissListener { main.removeCallbacksAndMessages(null) }
    }

    /** Segunda ventana: otras formas de conectar y ajustes. */
    private fun showMore(a: Activity, prepare: (Intent) -> Unit, pick: () -> Unit, dns: () -> Unit) {
        val labels = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        // El DNS de los canales solo se usa con la VPN apagada (con la VPN encendida manda el DNS del túnel).
        if (!isUp(a)) { labels.add(a.getString(R.string.action_dns)); acts.add { dns() } }
        labels.add(a.getString(R.string.wg_other_app)); acts.add { VpnHelper.open(a) }
        labels.add(a.getString(R.string.wg_import)); acts.add { pick() }
        labels.add(a.getString(R.string.wg_toggle_scope, a.getString(if (onlyApp(a)) R.string.wg_scope_app else R.string.wg_scope_all))); acts.add {
            setOnlyApp(a, !onlyApp(a))
            Toast.makeText(a, if (onlyApp(a)) R.string.wg_scope_app else R.string.wg_scope_all, Toast.LENGTH_SHORT).show()
            if (isUp(a)) Toast.makeText(a, R.string.wg_reconnect_needed, Toast.LENGTH_LONG).show()
        }
        if (hasConfig(a)) { labels.add(a.getString(R.string.wg_delete)); acts.add { if (isUp(a)) disconnect(a); file(a).delete(); Toast.makeText(a, R.string.wg_deleted, Toast.LENGTH_SHORT).show() } }
        AlertDialog.Builder(a)
            .setTitle(R.string.wg_more_title)
            .setItems(labels.toTypedArray()) { _, i -> acts[i]() }
            .setNegativeButton(R.string.channel_check_close, null)
            .show()
    }
}

/**
 * Registro de una cuenta gratuita de Cloudflare WARP (lo mismo que hace la herramienta «wgcf»): la clave privada se genera en este
 * dispositivo y nunca sale de él; a Cloudflare solo se le manda la clave pública. API no oficial: puede cambiar.
 */
object WarpRegistration {
    private val VERSIONS = listOf("v0a2158", "v0a1922")

    fun create(): String {
        val keys = com.wireguard.crypto.KeyPair()
        val priv = keys.privateKey.toBase64()
        val pub = keys.publicKey.toBase64()
        var last: Throwable? = null
        for (v in VERSIONS) {
            try { return register(v, priv, pub) } catch (e: Throwable) { last = e }
        }
        throw last ?: java.io.IOException("sin respuesta")
    }

    private fun register(version: String, priv: String, pub: String): String {
        val tos = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date())
        val body = JSONObject().put("key", pub).put("install_id", "").put("fcm_token", "").put("tos", tos)
            .put("model", "Android").put("serial_number", "").put("locale", "es_ES").toString()
        val conn = URL("https://api.cloudflareclient.com/$version/reg").openConnection() as HttpURLConnection
        val text = try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 12_000
            conn.readTimeout = 15_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", "okhttp/3.12.1")
            conn.setRequestProperty("CF-Client-Version", "a-6.3-1922")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) throw java.io.IOException("Cloudflare respondió HTTP " + conn.responseCode)
            conn.inputStream.bufferedReader().readText()
        } finally {
            conn.disconnect()
        }
        val o = JSONObject(text)
        val cfg = o.getJSONObject("config")
        val peer = cfg.getJSONArray("peers").getJSONObject(0)
        val addr = cfg.getJSONObject("interface").getJSONObject("addresses")
        val v4 = addr.optString("v4")
        val v6 = addr.optString("v6")
        if (v4.isEmpty()) throw java.io.IOException("respuesta incompleta")
        // Activa WARP en la cuenta nueva (si falla no pasa nada: la mayoría de cuentas ya vienen activas).
        try {
            val p = URL("https://api.cloudflareclient.com/$version/reg/" + o.getString("id")).openConnection() as HttpURLConnection
            try {
                p.requestMethod = "POST"
                p.setRequestProperty("X-HTTP-Method-Override", "PATCH")
                p.connectTimeout = 8_000; p.readTimeout = 8_000
                p.doOutput = true
                p.setRequestProperty("Content-Type", "application/json")
                p.setRequestProperty("User-Agent", "okhttp/3.12.1")
                p.setRequestProperty("CF-Client-Version", "a-6.3-1922")
                p.setRequestProperty("Authorization", "Bearer " + o.optString("token"))
                p.outputStream.use { it.write("{\"warp_enabled\":true}".toByteArray()) }
                p.responseCode
            } finally { p.disconnect() }
        } catch (e: Exception) { }
        val address = if (v6.isNotEmpty()) "$v4/32, $v6/128" else "$v4/32"
        return "[Interface]\n" +
            "PrivateKey = $priv\n" +
            "Address = $address\n" +
            "DNS = 1.1.1.1, 1.0.0.1, 2606:4700:4700::1111, 2606:4700:4700::1001\n" +
            "MTU = 1280\n" +
            "[Peer]\n" +
            "PublicKey = ${peer.getString("public_key")}\n" +
            "AllowedIPs = 0.0.0.0/0, ::/0\n" +
            "Endpoint = engage.cloudflareclient.com:2408\n"
    }
}
