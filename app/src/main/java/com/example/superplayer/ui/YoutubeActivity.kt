package com.example.superplayer.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.example.superplayer.R
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.PlayerConstants
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.YouTubePlayer
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.listeners.AbstractYouTubePlayerListener
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.options.IFramePlayerOptions
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.views.YouTubePlayerView

/**
 * Reproduce un enlace de YouTube de una lista (JSON/M3U) a pantalla completa, con el mismo reproductor
 * integrado (IFrame) que usan las fichas de Telegram. Vídeos, shorts y directos con su ID.
 * Mando/teclado: OK = pausa/reproducir, ←/→ = ∓10 s, Atrás = salir.
 * Si no se puede reproducir aquí (sin ID en el enlace, o el dueño no permite incrustarlo), se abre en el navegador interno.
 */
class YoutubeActivity : AppCompatActivity() {

    private var ytv: YouTubePlayerView? = null
    private var player: YouTubePlayer? = null
    private var playing = false
    private var curSec = 0f
    private var fellBack = false
    private lateinit var url: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        url = intent.getStringExtra(EXTRA_URL).orEmpty()
        val id = videoId(url)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        setContentView(root)
        hideSystemBars()
        this.root = root
        if (id != null) { startPlayer(id); return }
        if (isLivePage(url)) {
            // Canal/«@usuario»/live: no lleva ID de vídeo; se pregunta a YouTube cuál es el directo de ahora.
            Toast.makeText(this, R.string.yt_finding_live, Toast.LENGTH_SHORT).show()
            Thread {
                val live = try { resolveLive(url) } catch (e: Exception) { null }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (live != null) startPlayer(live) else openInBrowser()
                }
            }.start()
            return
        }
        openInBrowser()
    }

    private var root: FrameLayout? = null

    private fun startPlayer(id: String) {
        val root = root ?: return
        val view = try { YouTubePlayerView(this) } catch (e: Throwable) { openInBrowser(); return }
        ytv = view
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        lifecycle.addObserver(view)
        view.enableAutomaticInitialization = false
        val opts = IFramePlayerOptions.Builder(this).controls(1).rel(0).build()
        view.initialize(object : AbstractYouTubePlayerListener() {
            override fun onReady(youTubePlayer: YouTubePlayer) {
                player = youTubePlayer
                youTubePlayer.loadVideo(id, 0f)
            }
            override fun onStateChange(youTubePlayer: YouTubePlayer, state: PlayerConstants.PlayerState) {
                playing = state == PlayerConstants.PlayerState.PLAYING || state == PlayerConstants.PlayerState.BUFFERING
            }
            override fun onCurrentSecond(youTubePlayer: YouTubePlayer, second: Float) { curSec = second }
            override fun onError(youTubePlayer: YouTubePlayer, error: PlayerConstants.PlayerError) {
                // 101/150: el dueño no permite verlo fuera de YouTube → navegador interno.
                openInBrowser()
            }
        }, opts)
    }

    private fun hideSystemBars() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun openInBrowser() {
        if (fellBack) return
        fellBack = true
        Toast.makeText(this, R.string.yt_open_browser, Toast.LENGTH_SHORT).show()
        try { startActivity(Intent(this, WebActivity::class.java).setData(Uri.parse(url))) } catch (e: Exception) { }
        finish()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val p = player
        if (p != null && event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    if (playing) p.pause() else p.play()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { p.play(); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { p.pause(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { p.seekTo(curSec + 10f); return true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { p.seekTo((curSec - 10f).coerceAtLeast(0f)); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        try { ytv?.release() } catch (e: Throwable) { }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "yt_url"

        private val ID_RE = Regex("^[A-Za-z0-9_-]{11}$")

        fun isYoutubeUrl(url: String): Boolean {
            val host = try { Uri.parse(url.trim()).host?.lowercase() } catch (e: Exception) { null } ?: return false
            return host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com")
        }

        /** ID del vídeo en watch?v=, youtu.be/, /shorts/, /embed/, /live/ y /v/. null si el enlace no lleva ID (canal, lista…). */
        fun videoId(url: String): String? {
            val u = try { Uri.parse(url.trim()) } catch (e: Exception) { return null }
            if (!isYoutubeUrl(url)) return null
            val host = u.host?.lowercase().orEmpty()
            val segs = u.pathSegments
            val cand = when {
                host == "youtu.be" -> segs.firstOrNull()
                segs.firstOrNull() in setOf("shorts", "embed", "live", "v") -> segs.getOrNull(1)
                else -> u.getQueryParameter("v")
            }
            return cand?.takeIf { ID_RE.matches(it) }
        }

        /** ¿Es una página «…/live» de un canal (sin ID de vídeo)? */
        fun isLivePage(url: String): Boolean {
            if (!isYoutubeUrl(url)) return false
            return Uri.parse(url.trim()).pathSegments.lastOrNull().equals("live", true) && videoId(url) == null
        }

        /** Pide la página del directo y saca el ID del vídeo en emisión (null si el canal no está en directo). Bloquea: hilo de fondo. */
        fun resolveLive(url: String): String? {
            var u = url.trim().replace("m.youtube.com", "www.youtube.com")
            val conn = java.net.URL(u).openConnection() as java.net.HttpURLConnection
            try {
                conn.connectTimeout = 10_000
                conn.readTimeout = 12_000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36")
                conn.setRequestProperty("Accept-Language", "es-ES,es;q=0.9")
                conn.setRequestProperty("Cookie", "CONSENT=YES+1; SOCS=CAI")
                if (conn.responseCode !in 200..299) return null
                // Solo hace falta el principio de la página (el <link rel="canonical"> va en la cabecera).
                val buf = ByteArray(400_000)
                var n = 0
                conn.inputStream.use { i -> while (n < buf.size) { val r = i.read(buf, n, buf.size - n); if (r < 0) break; n += r } }
                val html = String(buf, 0, n, Charsets.UTF_8)
                val canon = Regex("<link[^>]+rel=\"canonical\"[^>]+href=\"([^\"]+)\"").find(html)?.groupValues?.get(1)
                canon?.let { videoId(it) }?.let { return it }
                // Respaldo: «isLiveNow» + ID del vídeo en los datos de la página.
                if (html.contains("\"isLiveNow\":true")) {
                    Regex("\"videoId\":\"([A-Za-z0-9_-]{11})\"").find(html)?.groupValues?.get(1)?.let { return it }
                }
                return null
            } finally {
                conn.disconnect()
            }
        }

        fun start(c: Context, url: String) {
            c.startActivity(Intent(c, YoutubeActivity::class.java).putExtra(EXTRA_URL, url))
        }
    }
}
