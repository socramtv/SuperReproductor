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

    /** Pantalla de la VPN: estado y acciones. [prepare]: lanza el permiso del sistema; [pick]: abre el selector de archivos. */
    fun show(a: Activity, prepare: (Intent) -> Unit, pick: () -> Unit) {
        val up = isUp(a)
        val has = hasConfig(a)
        val status = when {
            up -> a.getString(R.string.wg_status_on)
            has -> a.getString(R.string.wg_status_off)
            else -> a.getString(R.string.wg_status_none)
        }
        val scope = a.getString(if (onlyApp(a)) R.string.wg_scope_app else R.string.wg_scope_all)
        val labels = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        if (has) {
            if (up) { labels.add(a.getString(R.string.wg_disconnect)); acts.add { disconnect(a) } }
            else { labels.add(a.getString(R.string.wg_connect)); acts.add { connect(a, prepare) } }
        }
        labels.add(a.getString(R.string.wg_import)); acts.add { pick() }
        labels.add(a.getString(R.string.wg_paste)); acts.add { pasteDialog(a) }
        labels.add(a.getString(R.string.wg_toggle_scope, scope)); acts.add {
            setOnlyApp(a, !onlyApp(a))
            Toast.makeText(a, if (onlyApp(a)) R.string.wg_scope_app else R.string.wg_scope_all, Toast.LENGTH_SHORT).show()
            if (isUp(a)) Toast.makeText(a, R.string.wg_reconnect_needed, Toast.LENGTH_LONG).show()
        }
        if (has) { labels.add(a.getString(R.string.wg_delete)); acts.add { if (isUp(a)) disconnect(a); file(a).delete(); Toast.makeText(a, R.string.wg_deleted, Toast.LENGTH_SHORT).show() } }
        labels.add(a.getString(R.string.wg_other_app)); acts.add { VpnHelper.open(a) }
        // Con setMessage() Android no enseña la lista de opciones: el estado va en un título propio.
        val d = a.resources.displayMetrics.density
        val header = android.widget.LinearLayout(a).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((24 * d).toInt(), (20 * d).toInt(), (24 * d).toInt(), (8 * d).toInt())
            addView(android.widget.TextView(a).apply {
                setText(R.string.wg_title)
                textSize = 20f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            addView(android.widget.TextView(a).apply {
                text = a.getString(R.string.wg_status, status, scope)
                textSize = 14f
                setPadding(0, (8 * d).toInt(), 0, 0)
            })
        }
        AlertDialog.Builder(a)
            .setCustomTitle(header)
            .setItems(labels.toTypedArray()) { _, i -> acts[i]() }
            .setNegativeButton(R.string.channel_check_close, null)
            .show()
    }

    private fun pasteDialog(a: Activity) {
        val et = EditText(a).apply {
            hint = a.getString(R.string.wg_paste_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 6
        }
        AlertDialog.Builder(a)
            .setTitle(R.string.wg_paste)
            .setView(et)
            .setPositiveButton(R.string.notice_send_ok) { _, _ ->
                val err = saveConfig(a, et.text.toString())
                Toast.makeText(a, if (err == null) a.getString(R.string.wg_saved) else a.getString(R.string.wg_bad_config, err), Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
