package com.example.superplayer.player

import com.example.superplayer.ui.YoutubeActivity
import android.Manifest
import android.app.PictureInPictureParams
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Rational
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TrackSelectionDialogBuilder
import coil.load
import com.example.superplayer.R
import com.example.superplayer.ui.showTimeShiftDialog
import com.example.superplayer.data.AppPrefs
import com.example.superplayer.data.ContinueWatching
import com.example.superplayer.data.EpgFormat
import com.example.superplayer.data.EpgRepository
import com.example.superplayer.databinding.ActivityPlayerBinding
import com.example.superplayer.model.Stream
import com.example.superplayer.model.streamFromJson
import com.example.superplayer.ui.MiniGuideAdapter
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.common.util.concurrent.ListenableFuture
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pantalla de reproducción. Ya no crea el ExoPlayer aquí: se conecta como
 * MediaController a la sesión que publica PlaybackService (así la
 * reproducción puede seguir sonando en segundo plano / pantalla de
 * bloqueo). Sigue resolviendo aquí lo que ya resolvía antes de construir
 * el reproductor: si el canal trae tokenUrl, primero se pide un token (en
 * un hilo aparte, mandando las cabeceras propias del canal) y se sustituye
 * "{token}" en la URL; el tipo (DASH/HLS/progresivo), las cabeceras HTTP y
 * el DRM ClearKey viajan dentro del MediaItem (ver StreamMediaExtras) para
 * que PlaybackService pueda construir el MediaSource real.
 *
 * Si el canal no tiene pista de vídeo (radio), se detecta solo a partir de
 * las pistas reales del stream y se muestra el logo + "ahora suena" en vez
 * del hueco negro del vídeo; ese es también el único caso en que dejamos
 * la reproducción seguir cuando la pantalla se bloquea o se cambia de app.
 *
 * Cambio de canal tocando la pantalla: si este canal viene de una lista
 * (categoría, favoritos o resultados de búsqueda; ver companion.pendingChannelList),
 * tocar (sin arrastrar) el tercio izquierdo/derecho de la pantalla pasa al
 * canal anterior/siguiente de esa misma lista (dando la vuelta al llegar a
 * un extremo), sin recrear la pantalla; el tercio central sigue mostrando/
 * ocultando los controles, como antes (ver playerTapGestureDetector).
 * Deslizar el dedo en vez de solo tocar (en cualquier zona) adelanta o
 * retrasa el vídeo si el canal actual lo permite (un directo puro no
 * tiene nada que avanzar/retroceder); toque y arrastre no se pisan porque
 * son gestos distintos (ver onScroll en playerTapGestureDetector). En el
 * mando de TV pasa algo parecido: izquierda/derecha cambia de canal solo
 * mientras los controles están ocultos; en cuanto se abren, esas mismas
 * teclas pasan a hacer lo de siempre en Media3 (mover el foco, o avanzar/
 * retroceder si el foco está en la barra de progreso; ver dispatchKeyEvent).
 *
 * Arrastrar verticalmente sube/baja el volumen en la mitad derecha de la
 * pantalla (igual que YouTube) o el brillo en la mitad izquierda, cada uno
 * con su propio indicador (el del sistema para volumen, uno propio que se
 * oculta solo para brillo); ver handleVolumeDrag/handleBrightnessDrag/
 * handleSeekDrag, repartidos desde onScroll según a qué se decida que
 * corresponde el gesto la primera vez que se reconoce como arrastre.
 *
 * Imagen en imagen (PiP): para canales de vídeo (la radio no lo necesita,
 * ya sigue sonando en segundo plano sin más), tocar el botón de PiP o
 * salir de la app (Inicio, cambiar de app) mete el vídeo en una ventana
 * flotante en vez de pausarlo (ver maybeEnterPictureInPicture,
 * onUserLeaveHint). Desactivado del todo en Android TV (ver isTvDevice):
 * ahí no se comportaba bien y además interfería con cambiar de canal con
 * el mando.
 *
 * Reconexión automática: si el canal se corta del todo (no un simple
 * corte de red puntual, que ExoPlayer ya reintenta por su cuenta) salta
 * onPlayerError; en vez de solo avisar con un Toast como antes, se
 * reintenta solo unas pocas veces con una espera creciente entre cada
 * una, y solo si se agotan los reintentos se avisa del error (ver
 * scheduleAutoReconnectOrShowError).
 *
 * Chromecast: el botón de "enviar" (castButton, arriba a la derecha, junto
 * al de PiP) lo monta CastButtonFactory sobre un MediaRouteButton normal;
 * la propia librería se encarga de buscar dispositivos y de mandar
 * play/pausa/buscar al que se elija, porque PlaybackService publica un
 * CastPlayer que envuelve el ExoPlayer local (ver su comentario) y esta
 * pantalla sigue hablando con la MISMA MediaSession de siempre a través de
 * su MediaController, sin enterarse de cuál de los dos hay detrás en cada
 * momento. Lo único que sí hace falta llevar aquí a mano es la parte
 * visual: mientras se esté enviando (ver registerCastSessionListener/
 * onCastSessionChanged) no hay vídeo propio que pintar en el teléfono -el
 * de verdad se ve en el Chromecast-, así que se reutiliza el mismo overlay
 * negro de "radio" con un aviso de "Enviando a <dispositivo>", y el botón
 * de PiP se oculta (no tiene sentido flotar una ventana sin vídeo propio).
 * Oculto del todo en Android TV (igual que PiP: no tiene sentido "enviar"
 * desde la propia TV) y si el dispositivo no tiene Google Play Services
 * (ver isCastButtonUsable).
 *
 * LIMITACIÓN CONOCIDA (ver README): el Chromecast recibe la URL del canal
 * directamente desde el receptor multimedia genérico de Google, sin pasar
 * por StreamMediaSourceFactory; un canal con cabeceras HTTP propias
 * (headers/Referer) o con DRM ClearKey puede no reproducirse ahí aunque
 * funcione perfectamente en el reproductor local de esta app.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding

    private var currentStream: Stream? = null
    private var pendingMediaItem: MediaItem? = null
    private var playbackStarted = false
    private var isCurrentStreamRadio = false
    // Direcciones de la lista de Radio (hueco 5): la pantalla de radio (carrusel, controles, vertical) solo es para ellas.
    @Volatile private var radioUrls: Set<String> = emptySet()
    private val radioUi: Boolean get() = isCurrentStreamRadio && currentStream?.url?.let { it in radioUrls } == true
    // Radio en móvil: pantalla vertical fija; el botón ⟳ de los controles de radio la gira a horizontal y de vuelta.
    private var radioLandscape = false
    private var lastOrientationRadio: Boolean? = null

    // Lista de canales de la categoría/favoritos/búsqueda desde la que se
    // abrió este canal (ver companion.pendingChannelList) y la posición de
    // currentStream dentro de ella; permiten "canal siguiente/anterior" al
    // tocar los lados de la pantalla (ver playerTapGestureDetector). Si el
    // canal no viene de ninguna lista, o la lista solo tiene un canal,
    // quedan vacíos/-1 y esos toques laterales no hacen nada especial (solo
    // el tercio central sigue mostrando/ocultando los controles).
    private var channelList: List<Stream> = emptyList()
    private var currentIndex: Int = -1

    private var controller: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null

    // -----------------------------------------------------------------
    // Pausa en directo (ver TimeShiftSession): mientras timeShiftActive, el
    // reproductor ve el buffer local en vez del canal; tsItemStartTime es el
    // instante de contenido en que empezó el MediaItem actual (con él y la
    // posición del reproductor se sabe cuánto va por detrás del directo).
    // -----------------------------------------------------------------
    private var timeShift: TimeShiftSession? = null
    private var timeShiftActive = false
    private var tsItemStartTime = 0L
    // Órdenes del móvil-mando (ver remote/RemoteServer): siempre llegan en el hilo principal.
    private val remoteCommands = object : com.example.superplayer.remote.RemoteServer.PlayerCommands {
        override fun next() = switchChannel(1)
        override fun previous() = switchChannel(-1)
        override fun playPause() {
            val ctrl = controller ?: return
            if (ctrl.playWhenReady) ctrl.pause() else ctrl.play()
        }
        override fun seek(deltaMs: Long) {
            if (timeShiftActive) {
                timeShiftSeek(deltaMs)
                return
            }
            val ctrl = controller ?: return
            if (ctrl.isCurrentMediaItemSeekable) ctrl.seekTo((ctrl.currentPosition + deltaMs).coerceAtLeast(0L))
        }
        override fun open(stream: Stream) = openRemoteStream(stream)
        override fun status(): String {
            val current = currentStream
            val json = org.json.JSONObject()
                .put("title", current?.name ?: "")
                .put("logo", current?.icon ?: "")
                .put("now", EpgRepository.currentTitle(current?.tvgId) ?: "")
                .put("playing", controller?.playWhenReady == true)
                .put("timeshift", timeShiftActive)
                .put("tvNow", System.currentTimeMillis())
            try {
                val sched = EpgRepository.schedule(current?.tvgId)
                val now = sched.now
                if (now != null) {
                    val d = now.details
                    json.put("epg", org.json.JSONObject()
                        .put("title", EpgRepository.fullTitle(now))
                        .put("start", now.startMillis)
                        .put("stop", now.stopMillis)
                        .put("meta", EpgRepository.metaLine(d))
                        .put("desc", d?.desc ?: "")
                        .put("category", d?.category ?: "")
                        .put("country", d?.country ?: "")
                        .put("cast", d?.cast ?: "")
                        .put("poster", now.iconUrl ?: ""))
                }
                val from = now?.stopMillis ?: System.currentTimeMillis()
                val later = org.json.JSONArray()
                for (e in EpgRepository.entriesInRange(current?.tvgId, from, from + 8 * 3_600_000L).take(4)) {
                    later.put(org.json.JSONObject().put("title", EpgRepository.fullTitle(e)).put("start", e.startMillis).put("stop", e.stopMillis))
                }
                json.put("later", later)
            } catch (e: Exception) { }
            return json.toString()
        }
    }

    /** Abre en este reproductor un canal mandado desde el móvil-mando (si no está en la lista actual, se añade al final). */
    private fun openRemoteStream(stream: Stream) {
        if (stream.id == currentStream?.id) return
        val existing = channelList.indexOfFirst { it.id == stream.id }
        if (existing >= 0) {
            switchToIndex(existing)
            return
        }
        channelList = channelList + stream
        switchToIndex(channelList.size - 1)
    }

    // Mini marcador flotante: se actualiza cada minuto mientras la pantalla está visible.
    private val scoreHandler = Handler(Looper.getMainLooper())
    private val scoreRunnable = object : Runnable {
        override fun run() {
            refreshFloatingScore()
            scoreHandler.postDelayed(this, 60_000L)
        }
    }

    private var floatingScoreReady = false

    /** Marcador flotante: se arrastra con el dedo (recuerda dónde lo dejas) y, al tocarlo, va al canal del partido. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingScore() {
        val v = binding.floatingScore
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false
        v.setOnTouchListener { view, ev ->
            val parent = view.parent as? View ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = view.x
                    startY = view.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && (Math.abs(dx) > slop || Math.abs(dy) > slop)) dragging = true
                    if (dragging) {
                        view.x = (startX + dx).coerceIn(0f, (parent.width - view.width).toFloat().coerceAtLeast(0f))
                        view.y = (startY + dy).coerceIn(0f, (parent.height - view.height).toFloat().coerceAtLeast(0f))
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        if (parent.width > 0 && parent.height > 0) {
                            AppPrefs.setFloatingScorePos(this, view.x / parent.width, view.y / parent.height)
                        }
                    } else {
                        openFloatingMatch()
                    }
                    true
                }
                else -> true
            }
        }
        floatingScoreReady = true
    }

    /** Pone el marcador donde lo dejó el usuario (si lo movió). */
    private fun restoreFloatingScorePos() {
        val (fx, fy) = AppPrefs.getFloatingScorePos(this)
        if (fx < 0f || fy < 0f) return
        val v = binding.floatingScore
        val parent = v.parent as? View ?: return
        v.post {
            if (parent.width > 0 && parent.height > 0) {
                v.x = (fx * parent.width).coerceIn(0f, (parent.width - v.width).toFloat().coerceAtLeast(0f))
                v.y = (fy * parent.height).coerceIn(0f, (parent.height - v.height).toFloat().coerceAtLeast(0f))
            }
        }
    }

    /** Toque en el marcador: va al canal que emite ese partido (en esta lista, o buscando en toda la guía). */
    private fun openFloatingMatch() {
        val teams = com.example.superplayer.sports.GoalAlerts.getTeams(this)
        val live = com.example.superplayer.sports.MatchCache.liveFor(teams).take(2)
        if (live.isEmpty()) return
        if (live.size == 1) {
            goToMatch(live[0])
        } else {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setItems(live.map { "${it.home} ${it.homeScore}-${it.awayScore} ${it.away}" }.toTypedArray()) { _, which -> goToMatch(live[which]) }
                .show()
        }
    }

    private fun goToMatch(m: com.example.superplayer.sports.MatchFeed.Match) {
        val inList = channelList.indexOfFirst { st ->
            val t = EpgRepository.schedule(st.tvgId).now?.title ?: return@indexOfFirst false
            com.example.superplayer.sports.GoalAlerts.titleHasMatch(m.home, m.away, t)
        }
        when {
            inList >= 0 && inList == currentIndex -> Toast.makeText(this, R.string.floating_score_already, Toast.LENGTH_SHORT).show()
            inList >= 0 -> switchToIndex(inList)
            else -> {
                // No está en esta lista: la pantalla principal busca en todos los canales (ver MainActivity.openMatchChannel).
                startActivity(Intent(this, com.example.superplayer.ui.MainActivity::class.java).apply {
                    putExtra(com.example.superplayer.sports.GoalAlerts.EXTRA_HOME, m.home)
                    putExtra(com.example.superplayer.sports.GoalAlerts.EXTRA_AWAY, m.away)
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                })
            }
        }
    }

    private fun refreshFloatingScore() {
        if (!floatingScoreReady) {
            setupFloatingScore()
            restoreFloatingScorePos()
        }
        val teams = com.example.superplayer.sports.GoalAlerts.getTeams(this)
        if (!AppPrefs.isFloatingScore(this) || teams.isEmpty() || isInPictureInPictureMode) {
            binding.floatingScore.visibility = View.GONE
            return
        }
        com.example.superplayer.sports.MatchCache.refresh {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val live = com.example.superplayer.sports.MatchCache.liveFor(teams)
                if (live.isEmpty()) {
                    binding.floatingScore.visibility = View.GONE
                } else {
                    binding.floatingScore.text = live.take(2).joinToString("\n") { m ->
                        "${m.home} ${m.homeScore}-${m.awayScore} ${m.away}" +
                            (if (m.clock.isNotBlank()) " · ${m.clock}" else "")
                    }
                    binding.floatingScore.visibility = View.VISIBLE
                }
            }
        }
    }

    private val tsHandler = Handler(Looper.getMainLooper())
    private val tsUiRunnable = object : Runnable {
        override fun run() {
            updateTimeShiftUi()
            tsHandler.postDelayed(this, 1000L)
        }
    }

    // Título dinámico ICY/ID3 (si el propio stream lo trae); se guarda aparte
    // del de EPG porque, cuando hay uno, siempre gana sobre el de la guía.
    private var lastDynamicTitle: String? = null

    // -----------------------------------------------------------------
    // Chromecast (ver el comentario de la clase, arriba, y PlaybackService):
    // isCastButtonUsable se decide una vez en onCreate (false si el
    // dispositivo no tiene Google Play Services o el framework de Cast no
    // está bien montado: ver applyControlsVisibility, que oculta el botón
    // del todo en ese caso). isCastingRemote/castDeviceName los mantiene al
    // día registerCastSessionListener mientras la pantalla está visible.
    // -----------------------------------------------------------------
    private var isCastButtonUsable = false
    private var isCastingRemote = false
    private var castDeviceName: String? = null
    private var castSessionManagerListener: SessionManagerListener<CastSession>? = null

    private val epgHandler = Handler(Looper.getMainLooper())
    private val epgRefreshRunnable = object : Runnable {
        override fun run() {
            refreshNowPlayingDisplay()
            epgHandler.postDelayed(this, EPG_REFRESH_INTERVAL_MS)
        }
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* da igual el resultado */ }

    // -----------------------------------------------------------------
    // Reconexión automática: cuenta de reintentos ya hechos para el canal
    // actual (se reinicia en switchChannel y en cuanto onIsPlayingChanged
    // confirma que de verdad está sonando/viéndose) y el Runnable
    // pendiente, si hay uno, para poder cancelarlo (cambio de canal,
    // onStop/onDestroy) y que no reaparezca un canal viejo de golpe.
    // -----------------------------------------------------------------
    private var autoReconnectAttempts = 0
    private val reconnectHandler = Handler(Looper.getMainLooper())
    private var pendingReconnectRunnable: Runnable? = null

    private fun cancelPendingReconnect() {
        pendingReconnectRunnable?.let { reconnectHandler.removeCallbacks(it) }
        pendingReconnectRunnable = null
    }

    // -----------------------------------------------------------------
    // Aviso «si el canal no carga, prueba la VPN»: solo en canales cuya dirección es un .php. Sale arriba tras varios intentos
    // fallidos y lleva dentro el interruptor verde/rojo de la VPN integrada; al conectarse, el canal se vuelve a pedir solo.
    // -----------------------------------------------------------------
    private var vpnHintView: android.view.View? = null
    private val vpnHintHandler = Handler(Looper.getMainLooper())

    private val vpnPrepareLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            if (r.resultCode == RESULT_OK) com.example.superplayer.ui.WgVpn.connect(this) { }
            watchVpnUp()
        }

    private fun isPhpChannel(): Boolean {
        val st = currentStream ?: return false
        // Se mira la casilla «extension»/«type» (llega como stream.type) y también la dirección, por fiabilidad.
        if (st.type.trim().trimStart('.').equals("php", ignoreCase = true)) return true
        return st.url.substringBefore('?').substringBefore('#').lowercase().let { it.endsWith(".php") || it.contains(".php/") }
    }

    private fun showVpnHint() {
        if (isFinishing || isDestroyed || vpnHintView != null || !isPhpChannel()) return
        if (com.example.superplayer.ui.WgVpn.isUp(this)) return
        val d = resources.displayMetrics.density
        val green = 0xFF2E9E4F.toInt()
        val red = 0xFFE53935.toInt()
        val text = android.widget.TextView(this).apply {
            setText(R.string.vpn_hint_php)
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
        }
        val sw = androidx.appcompat.widget.SwitchCompat(this).apply {
            thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
            trackTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(green, red)
            )
            isFocusable = true
            setOnCheckedChangeListener { _, on ->
                if (!on) return@setOnCheckedChangeListener
                if (com.example.superplayer.ui.WgVpn.hasConfig(this@PlayerActivity)) {
                    com.example.superplayer.ui.WgVpn.connect(this@PlayerActivity) { vpnPrepareLauncher.launch(it) }
                } else {
                    com.example.superplayer.ui.WgVpn.createWarp(this@PlayerActivity) { vpnPrepareLauncher.launch(it) }
                }
                watchVpnUp()
            }
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding((16 * d).toInt(), (10 * d).toInt(), (16 * d).toInt(), (10 * d).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xE6202020.toInt()); cornerRadius = 14 * d
            }
            addView(text, android.widget.LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (12 * d).toInt() })
            addView(sw)
        }
        val lp = android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = (12 * d).toInt(); marginStart = (64 * d).toInt(); marginEnd = (64 * d).toInt() }
        (binding.root as android.widget.FrameLayout).addView(box, lp)
        vpnHintView = box
        if (com.example.superplayer.data.UpdateChecker.isTv(this)) sw.requestFocus()
    }

    private fun hideVpnHint() {
        vpnHintHandler.removeCallbacksAndMessages(null)
        vpnHintView?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        vpnHintView = null
    }

    /** Espera a que la VPN quede conectada (tarda unos segundos); al conseguirlo, quita el aviso y vuelve a pedir el canal. */
    private fun watchVpnUp() {
        vpnHintHandler.removeCallbacksAndMessages(null)
        for (t in longArrayOf(1500, 3000, 5000, 8000, 12000, 20000)) {
            vpnHintHandler.postDelayed({
                if (isFinishing || isDestroyed || vpnHintView == null) return@postDelayed
                if (com.example.superplayer.ui.WgVpn.isUp(this)) {
                    hideVpnHint()
                    cancelPendingReconnect()
                    autoReconnectAttempts = 0
                    reconnectNow()
                }
            }, t)
        }
    }

    private var externalOfferShown = false

    private val stallHandler = Handler(Looper.getMainLooper())
    private val stallRunnable = Runnable {
        val c = controller
        if (c == null || isFinishing || isDestroyed || currentStream == null) return@Runnable
        val live = c.isCurrentMediaItemLive || c.duration == C.TIME_UNSET
        if (live && c.playWhenReady && c.playbackState == Player.STATE_BUFFERING) {
            showVpnHint()
            cancelPendingReconnect()
            reconnectNow()
        }
    }

    // Enlaces que dicen ser HLS (.m3u8) pero entregan vídeo MPEG-TS directo: se recuerdan (sin el token) para abrirlos así desde el principio.
    private val tsPrefs get() = getSharedPreferences("ts_direct", MODE_PRIVATE)
    private var tsPlayingKey: String? = null
    private var tsFromMemory = false

    private fun tsKey(url: String) = url.substringBefore('?').take(200)

    private fun applyTsMemory(s: Stream): Stream {
        if (s.type.trim().uppercase() == "TS" && tsPlayingKey != null) return s // reintento ya convertido: se conserva lo que se está probando
        if (s.drm != null || s.type.trim().uppercase() !in setOf("HLS", "M3U8")) { tsPlayingKey = null; tsFromMemory = false; return s }
        val k = tsKey(s.url)
        if (!tsPrefs.contains(k)) { tsPlayingKey = null; tsFromMemory = false; return s }
        tsPlayingKey = k
        tsFromMemory = true
        return s.copy(type = "TS")
    }

    private fun rememberTs() {
        val k = tsPlayingKey ?: return
        tsPlayingKey = null
        val p = tsPrefs
        if (p.all.size >= 300) p.edit().clear().apply()
        p.edit().putBoolean(k, true).apply()
    }

    private fun scheduleAutoReconnectOrShowError(error: PlaybackException) {
        val stream = currentStream
        if (stream == null || isFinishing || isDestroyed) return
        // Un enlace recordado como TS directo que falla sin haber llegado a reproducir: se olvida y se vuelve a probar como HLS.
        if (tsFromMemory && tsPlayingKey != null) {
            tsPrefs.edit().remove(tsPlayingKey).apply()
            tsPlayingKey = null
            tsFromMemory = false
        }
        // Enlace que dice ser HLS (.m3u8) pero que, tras las redirecciones, entrega vídeo MPEG-TS directo (típico de IPTV tipo Xtream):
        // el manifiesto sale «mal formado»; se vuelve a abrir como vídeo continuo, sin lista HLS.
        if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED &&
            stream.type.trim().uppercase() in setOf("HLS", "M3U8") && stream.drm == null) {
            tsPlayingKey = tsKey(stream.url)
            tsFromMemory = false
            currentStream = stream.copy(type = "TS")
            autoReconnectAttempts = 0
            reconnectNow()
            return
        }
        // Formato que ExoPlayer no sabe leer (típico del .avi/.wmv de Telegram): reintentar no sirve; se ofrece otra app (VLC, MX Player…).
        val unsupported = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
        if (unsupported && stream.url.startsWith("http://127.0.0.1")) {
            if (!externalOfferShown) {
                externalOfferShown = true
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(R.string.player_ext_title)
                    .setMessage(R.string.player_ext_msg)
                    .setPositiveButton(R.string.player_ext_open) { _, _ ->
                        try {
                            startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(stream.url), "video/*"), stream.name))
                        } catch (e: Exception) {
                            Toast.makeText(this, getString(R.string.player_error, "no hay ninguna app de vídeo"), Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            return
        }
        // Servidor de vídeo de una ficha que falla: se apunta como malo y se pasa al siguiente servidor.
        if (PageStreamResolver.isHosterStream(stream)) {
            com.example.superplayer.data.HosterStats.bad(this, stream.url)
            if (tryNextAlternate()) return
        }
        // Canal de página que se cae: se prueba el mismo canal en otros servidores del grupo (cdn6 → cdn7…) antes de reconectar.
        val lr = lastPageResult
        if (!failoverSkipOnce && !failoverBusy && lr != null && PageStreamResolver.needsResolve(stream) && !PageStreamResolver.isHosterStream(stream)) {
            PageStreamResolver.markBadHost(lr.url)
            failoverBusy = true
            Thread {
                val ua = lr.ua ?: PageStreamResolver.UA
                val alt = PageStreamResolver.siblingUrls(lr.url).firstOrNull { !PageStreamResolver.isBadHost(it) && PageStreamResolver.alive(it, lr.referer, ua) }
                runOnUiThread {
                    failoverBusy = false
                    if (isFinishing || isDestroyed || currentStream?.id != stream.id) return@runOnUiThread
                    if (alt != null) {
                        Toast.makeText(this, getString(R.string.player_try_cdn, try { Uri.parse(alt).host ?: "" } catch (e: Exception) { "" }), Toast.LENGTH_LONG).show()
                        val res = PageStreamResolver.Result(alt, lr.referer, lr.ua, lr.type)
                        lastPageResult = res
                        lastPageResolvedUrl = alt
                        resolveAndPlay(PageStreamResolver.toStream(stream, res).copy(tokenUrl = stream.tokenUrl), resolved = true)
                    } else {
                        failoverSkipOnce = true
                        scheduleAutoReconnectOrShowError(error)
                    }
                }
            }.start()
            return
        }
        failoverSkipOnce = false
        // Canal sacado de una página: el servidor que falló se descarta para que al resolver otra vez salga otro.
        if (PageStreamResolver.needsResolve(stream)) lastPageResolvedUrl?.let { PageStreamResolver.markBadHost(it) }
        if (autoReconnectAttempts >= RECONNECT_DELAYS_MS.size) {
            showVpnHint()
            Toast.makeText(
                this,
                getString(R.string.player_error, error.message ?: error.errorCodeName),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (autoReconnectAttempts == 0 && error.errorCodeName.contains("MALFORMED")) probeServerResponse(stream.url)
        val delayMs = RECONNECT_DELAYS_MS[autoReconnectAttempts]
        autoReconnectAttempts++
        // Los dos primeros reintentos son silenciosos (casi siempre es un corte de un segundo): el aviso solo sale si sigue sin ir.
        if (autoReconnectAttempts > 2) {
            showVpnHint()
            Toast.makeText(this, getString(R.string.player_reconnecting) + "\n" + error.errorCodeName + (error.message?.let { " · " + it.take(120) } ?: ""), Toast.LENGTH_LONG).show()
        }
        val runnable = Runnable {
            pendingReconnectRunnable = null
            reconnectNow()
        }
        pendingReconnectRunnable = runnable
        reconnectHandler.postDelayed(runnable, delayMs)
    }

    /** Diagnóstico de «manifiesto mal formado»: pide la URL aparte y muestra qué contesta el servidor (código, tipo y primeros caracteres). */
    private fun probeServerResponse(url: String) {
        Thread {
            val msg = try {
                var cur = url
                val chain = StringBuilder()
                var result = ""
                for (hop in 0 until 6) {
                    val c = java.net.URL(cur).openConnection() as java.net.HttpURLConnection
                    c.instanceFollowRedirects = false
                    c.connectTimeout = 10_000
                    c.readTimeout = 15_000
                    c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                    val code = c.responseCode
                    val loc = c.getHeaderField("Location")
                    if (code in 300..399 && loc != null) {
                        val next = java.net.URL(java.net.URL(cur), loc).toString()
                        chain.append("$code → ").append(next.substringBefore('?').take(70)).append("\n")
                        c.disconnect()
                        cur = next
                        continue
                    }
                    val type = c.contentType.orEmpty()
                    // Solo los primeros bytes: la respuesta puede ser un flujo de vídeo sin fin.
                    val buf = ByteArray(160)
                    var n = 0
                    (if (code >= 400) c.errorStream else c.inputStream)?.use { ins ->
                        while (n < buf.size) { val r = ins.read(buf, n, buf.size - n); if (r <= 0) break; n += r }
                    }
                    val printable = n > 0 && (0 until n).count { buf[it] in 32..126 || buf[it] == 10.toByte() || buf[it] == 13.toByte() } > n * 0.9
                    val text = when {
                        n == 0 -> "(vacío)"
                        printable -> String(buf, 0, n, Charsets.UTF_8).replace(Regex("\\s+"), " ").trim().take(100)
                        buf[0] == 0x47.toByte() -> "vídeo MPEG-TS directo (no es una lista HLS)"
                        else -> "datos binarios " + (0 until minOf(n, 8)).joinToString(" ") { "%02x".format(buf[it]) }
                    }
                    c.disconnect()
                    result = "Final: HTTP $code · $type\n$text"
                    break
                }
                chain.toString() + result
            } catch (e: Exception) {
                "Servidor: ${e.javaClass.simpleName} ${e.message.orEmpty().take(80)}"
            }
            runOnUiThread { if (!isFinishing && !isDestroyed) Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }

    /** Vuelve a pedir el canal ya (se relee currentStream por si ha cambiado de canal mientras se esperaba). */
    private fun reconnectNow() {
        if (isFinishing || isDestroyed) return
        val freshStream = currentStream ?: return
        lastReconnectAt = SystemClock.elapsedRealtime()
        playbackStarted = false
        pendingMediaItem = null
        resolveAndPlay(freshStream)
    }

    private var lastReconnectAt = 0L
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    /**
     * Si el canal se cortó por falta de red y vuelve la wifi o los datos, se reconecta al instante
     * en vez de esperar al siguiente reintento programado.
     */
    private fun registerNetworkReconnect() {
        try {
            val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed || autoReconnectAttempts == 0) return@runOnUiThread
                        if (controller?.isPlaying == true) return@runOnUiThread
                        if (SystemClock.elapsedRealtime() - lastReconnectAt < 3_000L) return@runOnUiThread
                        cancelPendingReconnect()
                        reconnectNow()
                    }
                }
            }
            networkCallback = cb
            cm.registerDefaultNetworkCallback(cb)
        } catch (e: Exception) {
        }
    }

    // -----------------------------------------------------------------
    // Controles "pegados" tras cambiar de canal: visto solo en Android TV
    // (en el móvil no pasa) -la barra de arriba (engranaje de ajustes,
    // Chromecast) y el cartel de "ahora suena" se quedan en pantalla
    // aunque el canal ya esté sonando/viéndose de verdad, en vez de
    // ocultarse solos a los pocos segundos como de costumbre; antes solo
    // se quitaban pausando y volviendo a dar a play a mano. Mostrarlos un
    // momento al cambiar de canal es normal -PlayerView los saca solo con
    // cada cambio de estado del reproductor (controllerAutoShow, de
    // serie)-, lo que falla es que luego no se ocultan solos. No se ha
    // podido reproducir este fallo en este entorno para dar con la causa
    // exacta (lo más probable es algún aviso de cambio de estado que no le
    // llega a tiempo a PlayerView en ese dispositivo en concreto), así que
    // esto es una red de seguridad en vez de una corrección del origen:
    // bastante después de cuando ya deberían haberse ocultado solos (ver
    // STUCK_CONTROLS_FIRST_CHECK_DELAY_MS, por encima de los 5s de margen
    // normales de Media3 sin tocar nada en activity_player.xml), comprueba
    // si el reproductor ya está reproduciendo de verdad (isPlaying)
    // mientras los controles siguen visibles, y si es así, los oculta a
    // mano (hideController) en vez de esperar a que se ocurran ellos
    // solos. De paso, misma idea con el círculo de carga (por si acaso):
    // si se diera el caso de quedarse visible con el canal ya sonando,
    // fuerza a PlayerView a releer el estado actual desde cero (soltarle
    // el controller y devolvérselo). Si todo va bien (el caso normal, y
    // siempre visto en el móvil), ninguno de los dos llega a actuar.
    // -----------------------------------------------------------------
    private val stuckControlsWatchdogHandler = Handler(Looper.getMainLooper())
    private var stuckControlsWatchdogRunnable: Runnable? = null

    private fun cancelStuckControlsWatchdog() {
        stuckControlsWatchdogRunnable?.let { stuckControlsWatchdogHandler.removeCallbacks(it) }
        stuckControlsWatchdogRunnable = null
    }

    private fun startStuckControlsWatchdog() {
        cancelStuckControlsWatchdog()
        var attempts = 0
        val runnable = object : Runnable {
            override fun run() {
                attempts++
                val ctrl = controller
                if (ctrl != null && ctrl.isPlaying) {
                    // Red de seguridad para los botones propios (vídeo/audio, PiP,
                    // cartel de "ahora suena"): deben seguir el estado real de
                    // los controles; si con los controles ya ocultos alguno se
                    // ha quedado visible, se esconden.
                    if (!binding.playerView.isControllerFullyVisible && binding.trackSelectionButton.visibility == View.VISIBLE) {
                        applyControlsVisibility(View.GONE)
                    }
                    val controlsStuck = binding.playerView.isControllerFullyVisible
                    val bufferingView = binding.playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_buffering)
                    val bufferingStuck = bufferingView != null && bufferingView.visibility == View.VISIBLE
                    if (controlsStuck || bufferingStuck) {
                        if (controlsStuck) {
                            binding.playerView.hideController()
                        }
                        if (bufferingStuck) {
                            binding.playerView.player = null
                            binding.playerView.player = ctrl
                        }
                        stuckControlsWatchdogRunnable = null
                        return
                    }
                }
                if (attempts < STUCK_CONTROLS_MAX_ATTEMPTS) {
                    stuckControlsWatchdogHandler.postDelayed(this, STUCK_CONTROLS_CHECK_INTERVAL_MS)
                } else {
                    stuckControlsWatchdogRunnable = null
                }
            }
        }
        stuckControlsWatchdogRunnable = runnable
        stuckControlsWatchdogHandler.postDelayed(runnable, STUCK_CONTROLS_FIRST_CHECK_DELAY_MS)
    }

    // -----------------------------------------------------------------
    // Saltar intro (vídeos de Telegram): en los primeros minutos sale un botón «Saltar intro». Salta 85 s;
    // en una serie recuerda dónde acabó la intro y en los siguientes capítulos salta directo a ese punto.
    // -----------------------------------------------------------------

    private val skipIntroHandler = Handler(Looper.getMainLooper())
    private var skipIntroShown = false
    private var skipIntroUrl: String? = null   // capítulo para el que ya se ofreció el botón (una sola vez)
    private val skipIntroTick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || !::binding.isInitialized) return
            updateSkipIntro()
            skipIntroHandler.postDelayed(this, 500)
        }
    }

    private fun skipIntroMs(): Long {
        val url = currentStream?.url ?: return SKIP_INTRO_MS
        val series = com.example.superplayer.telegram.TgResume.keyFor(url)?.let { com.example.superplayer.telegram.TgResume.seriesOf(it) }
        val sec = if (series != null) com.example.superplayer.telegram.TgResume.introSeconds(this, series)
        else com.example.superplayer.telegram.TgResume.DEFAULT_INTRO_SECONDS
        return sec * 1000L
    }

    private fun hideSkipIntro() {
        skipIntroShown = false
        binding.skipIntroButton.visibility = View.GONE
    }

    private fun updateSkipIntro() {
        val ctrl = controller ?: return
        val url = currentStream?.url ?: return
        // Solo en series (capítulos «Serie 1x02»); las películas no llevan el botón.
        val key = com.example.superplayer.telegram.TgResume.keyFor(url) ?: return
        if (com.example.superplayer.telegram.TgResume.seriesOf(key) == null) return
        if (skipIntroShown) {
            // Solo en los 5 primeros segundos del vídeo: pasados, se quita.
            if (ctrl.currentPosition > SKIP_INTRO_SHOW_MS) hideSkipIntro()
            return
        }
        if (skipIntroUrl == url) return // ya se ofreció en este capítulo
        if (!ctrl.isPlaying || ctrl.duration == C.TIME_UNSET || ctrl.duration < 10 * 60_000L || ctrl.currentPosition > SKIP_INTRO_SHOW_MS) return
        skipIntroUrl = url
        skipIntroShown = true
        binding.skipIntroButton.visibility = View.VISIBLE
        binding.skipIntroButton.setOnClickListener {
            val c = controller ?: return@setOnClickListener
            c.seekTo((c.currentPosition + skipIntroMs()).coerceAtMost(c.duration - 5_000L))
            hideSkipIntro()
        }
        binding.skipIntroButton.requestFocus()
    }

    private fun startSkipIntroWatcher() {
        skipIntroHandler.removeCallbacksAndMessages(null)
        skipIntroShown = false
        skipIntroHandler.postDelayed(skipIntroTick, 500)
    }

    // -----------------------------------------------------------------
    // Siguiente capítulo automático: al acabar un capítulo de una serie de
    // Telegram (la lista de canales trae los capítulos en orden), cuenta
    // atrás de 10 s y salta al siguiente. "Cancelar" lo deja como está.
    // -----------------------------------------------------------------

    private val nextEpisodeHandler = Handler(Looper.getMainLooper())
    private var nextEpisodeSeconds = 0
    private val nextEpisodeTick = object : Runnable {
        override fun run() {
            nextEpisodeSeconds--
            if (nextEpisodeSeconds <= 0) {
                playNextEpisodeNow()
            } else {
                updateNextEpisodeText()
                nextEpisodeHandler.postDelayed(this, 1000)
            }
        }
    }

    private fun nextEpisodeStream(): Stream? {
        val s = currentStream ?: return null
        if (s.category != "Telegram" || currentIndex < 0) return null
        return channelList.getOrNull(currentIndex + 1)
    }

    private fun updateNextEpisodeText() {
        val next = nextEpisodeStream() ?: return
        binding.nextEpisodeText.text = getString(R.string.player_next_text, next.name, nextEpisodeSeconds)
    }

    private fun startNextEpisodeCountdown() {
        if (nextEpisodeStream() == null || binding.nextEpisodeBox.visibility == View.VISIBLE) return
        nextEpisodeSeconds = 10
        updateNextEpisodeText()
        binding.nextEpisodeBox.visibility = View.VISIBLE
        binding.nextEpisodeNow.setOnClickListener { playNextEpisodeNow() }
        binding.nextEpisodeCancel.setOnClickListener { cancelNextEpisode() }
        binding.nextEpisodeNow.requestFocus()
        nextEpisodeHandler.removeCallbacks(nextEpisodeTick)
        nextEpisodeHandler.postDelayed(nextEpisodeTick, 1000)
    }

    private fun cancelNextEpisode() {
        nextEpisodeHandler.removeCallbacks(nextEpisodeTick)
        if (::binding.isInitialized) binding.nextEpisodeBox.visibility = View.GONE
    }

    private fun playNextEpisodeNow() {
        cancelNextEpisode()
        if (nextEpisodeStream() != null) switchToIndex(currentIndex + 1)
    }

    private val playerListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            scheduleAutoReconnectOrShowError(error)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            // Imagen parada en «cargando» sin que llegue ningún error: pasados 25 s se reconecta solo.
            stallHandler.removeCallbacks(stallRunnable)
            if (playbackState == Player.STATE_BUFFERING) stallHandler.postDelayed(stallRunnable, 25_000L)
            if (playbackState == Player.STATE_READY) { tsFromMemory = false; rememberTs() }
            if (playbackState == Player.STATE_ENDED) {
                currentStream?.let { com.example.superplayer.telegram.TgWatched.onEnded(this@PlayerActivity, it.url) }
                startNextEpisodeCountdown()
            } else cancelNextEpisode()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updateRadioControls()
            // De verdad está sonando/viéndose: lo que sea que haya fallado
            // antes se ha recuperado, así que el canal actual vuelve a tener
            // su cupo completo de reintentos para la próxima vez que se corte.
            if (isPlaying) {
                autoReconnectAttempts = 0; hideVpnHint()
                failoverSkipOnce = false
                currentStream?.let { s ->
                    if (PageStreamResolver.isHosterStream(s) && statsRecordedFor != s.url) {
                        statsRecordedFor = s.url
                        com.example.superplayer.data.HosterStats.good(this@PlayerActivity, s.url)
                    }
                }
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val hasVideo = tracks.groups.any { it.type == C.TRACK_TYPE_VIDEO && it.length > 0 }
            isCurrentStreamRadio = !hasVideo
            // Con las pistas aún vacías (arranque) no se sabe si es radio: no tocar la orientación todavía.
            if (tracks.groups.isNotEmpty()) applyRadioOrientation(radioUi)
            updateNowPlayingOverlayVisibility()
            updateRadioControls()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            updateRadioControls()
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            val stationName = currentStream?.name
            val dynamic = mediaMetadata.title?.toString()?.trim()
            lastDynamicTitle = dynamic.takeIf { !it.isNullOrBlank() && !it.equals(stationName, ignoreCase = true) }
            refreshNowPlayingDisplay()
        }
    }

    // -----------------------------------------------------------------
    // Toques en la pantalla del reproductor: tercio izquierdo -> canal
    // anterior, tercio derecho -> canal siguiente, tercio central -> mostrar/
    // ocultar controles. Se implementa entero aquí, en vez de dejar que
    // PlayerView siga gestionando también el toque central por su cuenta,
    // porque PlayerView necesita ver el gesto completo (bajada Y subida)
    // para reconocer su propio toque; si esta app solo decidiera "esto no es
    // lateral, que lo procese PlayerView" al llegar la subida, a PlayerView
    // le llegaría un gesto incompleto (sin la bajada) y no lo detectaría.
    // Por eso onDown() devuelve siempre true (nos quedamos el gesto entero)
    // y el tercio central se resuelve aquí mismo, con los mismos métodos
    // (isControllerFullyVisible/showController/hideController) que usa
    // PlayerView internamente para lo mismo.
    //
    // onScroll (arrastrar el dedo, no solo tocar) se reparte entre dos
    // gestos posibles, decidido una sola vez por gesto (al primer
    // movimiento ya reconocido como arrastre) y fijado a partir de ahí
    // -aunque el dedo tuerza a mitad de camino- para que no cambie de uno a
    // otro mientras se está arrastrando:
    //   - predominantemente horizontal, en cualquier zona -> avanzar/
    //     retroceder el vídeo (handleSeekDrag). No hace falta acertar en la
    //     barra de progreso nativa de Media3 (fina, y solo pintada ahí con
    //     los controles ya abiertos).
    //   - predominantemente vertical, empezando en la mitad derecha ->
    //     subir/bajar el volumen (handleVolumeDrag), como YouTube. Empezando
    //     en la mitad izquierda -> subir/bajar el brillo (handleBrightnessDrag).
    // GestureDetector ya distingue por su cuenta un toque de un arrastre
    // (onScroll solo se dispara si el dedo se movió más del umbral normal
    // de gesto de Android), así que ninguno de los dos compite con el
    // cambio de canal de onSingleTapUp: cada gesto acaba siendo uno u otro,
    // nunca dos a la vez.
    // -----------------------------------------------------------------

    private enum class DragMode { NONE, SEEK, VOLUME, BRIGHTNESS }
    private var dragMode = DragMode.NONE
    private var seekStartCaptured = false
    private var seekDragStartPositionMs = 0L
    private var volumeStartCaptured = false
    private var volumeDragStartLevel = 0
    private var brightnessStartCaptured = false
    private var brightnessDragStartLevel = 0f

    private val audioManager: AudioManager by lazy { getSystemService(AudioManager::class.java) }

    // Brillo: a diferencia del volumen (que reutiliza el indicador del
    // propio sistema vía FLAG_SHOW_UI), no hay ningún indicador del sistema
    // para un brillo de ventana a medida, así que se muestra uno propio
    // (brightnessIndicator) y se oculta solo un rato después del último
    // cambio, con el mismo patrón Handler.postDelayed que ya usan EPG y la
    // reconexión automática en esta misma clase.
    private val brightnessHandler = Handler(Looper.getMainLooper())
    private val hideBrightnessIndicatorRunnable = Runnable {
        binding.brightnessIndicator.visibility = View.GONE
    }

    private fun handleSeekDrag(totalDx: Float): Boolean {
        val ctrl = controller ?: return true
        if (!ctrl.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) return true
        val duration = ctrl.duration
        if (duration <= 0 || duration == C.TIME_UNSET) return true // directo puro: nada que avanzar/retroceder

        if (!seekStartCaptured) {
            seekStartCaptured = true
            seekDragStartPositionMs = ctrl.currentPosition
        }
        val width = binding.playerView.width
        if (width <= 0) return true
        val targetMs = (seekDragStartPositionMs + (totalDx / width) * duration)
            .toLong()
            .coerceIn(0, duration)
        ctrl.seekTo(targetMs)
        binding.playerView.showController()
        return true
    }

    private fun handleVolumeDrag(totalDy: Float): Boolean {
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (maxVolume <= 0) return true
        if (!volumeStartCaptured) {
            volumeStartCaptured = true
            volumeDragStartLevel = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        }
        val height = binding.playerView.height
        if (height <= 0) return true
        // totalDy negativo = ha deslizado hacia arriba = sube el volumen.
        val target = Math.round(volumeDragStartLevel - (totalDy / height) * maxVolume)
            .coerceIn(0, maxVolume)
        // FLAG_SHOW_UI: reutiliza el propio indicador de volumen del
        // sistema (el mismo que sale con los botones físicos) en vez de
        // montar uno a medida aquí.
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
        return true
    }

    /**
     * Brillo actual de la ventana: si ya hay un valor propio aplicado antes
     * (0f a 1f), se usa ese; si todavía no hay ninguno (BRIGHTNESS_OVERRIDE_NONE,
     * -1f: se está mostrando con el brillo normal del sistema), se lee el
     * brillo real del sistema para partir de ahí, y no dar un salto brusco
     * en el primer arrastre.
     */
    private fun currentScreenBrightness(): Float {
        val override = window.attributes.screenBrightness
        if (override in 0f..1f) return override
        return try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS)
                .coerceIn(0, 255) / 255f
        } catch (e: Settings.SettingNotFoundException) {
            0.5f
        }
    }

    private fun showBrightnessIndicator(level: Float) {
        binding.brightnessIndicator.text = getString(R.string.brightness_percent, Math.round(level * 100))
        binding.brightnessIndicator.visibility = View.VISIBLE
        brightnessHandler.removeCallbacks(hideBrightnessIndicatorRunnable)
        brightnessHandler.postDelayed(hideBrightnessIndicatorRunnable, BRIGHTNESS_INDICATOR_HIDE_DELAY_MS)
    }

    private fun handleBrightnessDrag(totalDy: Float): Boolean {
        val height = binding.playerView.height
        if (height <= 0) return true
        if (!brightnessStartCaptured) {
            brightnessStartCaptured = true
            brightnessDragStartLevel = currentScreenBrightness()
        }
        // totalDy negativo = ha deslizado hacia arriba = sube el brillo;
        // recorrer toda la altura de la pantalla equivale al rango de
        // brillo completo, igual que con el volumen.
        val target = (brightnessDragStartLevel - totalDy / height).coerceIn(MIN_SCREEN_BRIGHTNESS, 1f)
        val params = window.attributes
        params.screenBrightness = target
        window.attributes = params
        showBrightnessIndicator(target)
        return true
    }

    private val playerTapGestureDetector by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                dragMode = DragMode.NONE
                seekStartCaptured = false
                volumeStartCaptured = false
                brightnessStartCaptured = false
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                val start = e1 ?: return false
                val totalDx = e2.x - start.x
                val totalDy = e2.y - start.y

                if (dragMode == DragMode.NONE) {
                    dragMode = when {
                        Math.abs(totalDx) > Math.abs(totalDy) -> DragMode.SEEK
                        start.x > binding.playerView.width / 2f -> DragMode.VOLUME
                        else -> DragMode.BRIGHTNESS
                    }
                }
                return when (dragMode) {
                    DragMode.SEEK -> handleSeekDrag(totalDx)
                    DragMode.VOLUME -> handleVolumeDrag(totalDy)
                    DragMode.BRIGHTNESS -> handleBrightnessDrag(totalDy)
                    DragMode.NONE -> false
                }
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val width = binding.playerView.width
                val height = binding.playerView.height

                // Franja de abajo: ahí es donde Media3 pone la barra de
                // progreso (llega hasta 100dp desde el borde inferior) y,
                // encima, la fila de ajustes/subtítulos/pantalla completa
                // (60dp) -las dos a lo ancho de TODA la pantalla-, así que
                // esa franja se deja siempre para esos controles nativos,
                // aunque en ese momento no haya ninguno pintado ahí. 120dp
                // deja un margen de sobra sobre esos 100dp reales.
                val bottomControlsPx = BOTTOM_CONTROLS_DP * resources.displayMetrics.density
                val inBottomControlsBand = height > 0 && e.y > height - bottomControlsPx

                if (!inBottomControlsBand) {
                    val canSwitchChannel = currentIndex >= 0 && channelList.size > 1 && width > 0
                    if (canSwitchChannel) {
                        when {
                            e.x < width * SIDE_ZONE_FRACTION -> {
                                switchChannel(-1)
                                return true
                            }
                            e.x > width * (1 - SIDE_ZONE_FRACTION) -> {
                                switchChannel(1)
                                return true
                            }
                        }
                    }
                }
                toggleController()
                return true
            }
        })
    }

    private fun toggleController() {
        if (binding.playerView.isControllerFullyVisible) {
            binding.playerView.hideController()
        } else {
            binding.playerView.showController()
        }
    }

    /**
     * Visibilidad de los botones/carteles que aparecen y desaparecen junto
     * con los controles nativos de Media3 (llamada tanto desde el
     * ControllerVisibilityListener de onCreate como desde
     * onCastSessionChanged: empezar o acabar de enviar a un Chromecast
     * puede cambiar qué debe verse sin que los controles hayan cambiado de
     * visibilidad por su cuenta).
     */
    private fun applyControlsVisibility(visibility: Int) {
        binding.trackSelectionButton.visibility = visibility
        binding.subtitlesButton.visibility = if (isCastingRemote) View.GONE else visibility
        binding.sleepTimerButton.visibility = visibility
        binding.radioMixButton.visibility = if (isCurrentStreamRadio || isCastingRemote) View.GONE else visibility
        binding.guideButton.visibility = if (channelList.size > 1) visibility else View.GONE
        // El formato de pantalla (ajustar/estirar/zoom) solo tiene sentido con
        // vídeo propio en pantalla: ni en radio ni al enviar a Chromecast.
        binding.videoFormatButton.visibility = if (isCurrentStreamRadio || isCastingRemote) View.GONE else visibility
        // En Android TV, o si el framework de Cast no está disponible en
        // este dispositivo, el botón se queda oculto del todo (ver
        // isCastButtonUsable).
        binding.castButton.visibility = if (isTvDevice || !isCastButtonUsable || (radioUi && !isCastingRemote)) View.GONE else visibility
        // PiP no tiene sentido para radio (ya suena en segundo plano sola),
        // en Android TV (ver isTvDevice), ni mientras se envía a un
        // Chromecast (no hay vídeo propio del teléfono que flotar: el de
        // verdad se ve en el Chromecast).
        binding.pipButton.visibility = if (isCurrentStreamRadio || isTvDevice || isCastingRemote) View.GONE else visibility
        binding.videoNowPlayingBar.visibility = if (isCurrentStreamRadio || isCastingRemote) View.GONE else visibility
        if (visibility == View.VISIBLE) refreshNowPlayingDisplay()
        binding.timeShiftBar.visibility = if (timeShiftActive && !isCastingRemote) visibility else View.GONE
    }

    /**
     * Cambia al canal en `currentIndex + direction` dentro de channelList
     * (da la vuelta al llegar a un extremo: siguiente desde el último vuelve
     * al primero, y viceversa) y lo reproduce ahí mismo, sin recrear la
     * pantalla. Reutiliza resolveAndPlay/onStreamResolved -los mismos que
     * usa onCreate() para el canal inicial-, así que el token, el tipo, las
     * cabeceras y el DRM del nuevo canal se resuelven exactamente igual.
     */
    private fun switchChannel(direction: Int) {
        val size = channelList.size
        if (size <= 1 || currentIndex < 0) return
        switchToIndex(((currentIndex + direction) % size + size) % size)
    }

    /** Cambia al canal [newIndex] de channelList (lo usan el cambio con gestos/mando y la mini-guía). */
    private fun switchToIndex(newIndex: Int) {
        if (newIndex !in channelList.indices || newIndex == currentIndex) return
        val newStream = channelList[newIndex]
        cancelNextEpisode()
        saveContinueWatching() // posición del canal/película que se deja
        currentIndex = newIndex

        cancelPendingReconnect()
        cancelStuckControlsWatchdog()
        autoReconnectAttempts = 0; hideVpnHint()
        playbackStarted = false
        pendingMediaItem = null
        lastDynamicTitle = null
        currentStream = newStream

        title = newStream.name
        binding.nowPlayingTitle.text = newStream.name
        binding.nowPlayingLogo.load(newStream.icon) {
            placeholder(R.drawable.ic_radio)
            error(R.drawable.ic_radio)
        }
        refreshNowPlayingDisplay()
        if (binding.radioCarousel.visibility == View.VISIBLE) refreshRadioCarousel()
        stopTimeShift()
        resolveAndPlay(newStream)
    }

    // -----------------------------------------------------------------
    // Mando de TV: izquierda/derecha del D-pad (y, si el mando los trae,
    // canal- /canal+, o anterior/siguiente de pista) cambian de canal igual
    // que tocar los lados en el móvil. No es un toque (MotionEvent), es una
    // pulsación de tecla física (KeyEvent), así que se coge aparte aquí.
    // dispatchKeyEvent() de la Activity es el primer sitio por el que pasa
    // cualquier tecla, antes de que le llegue a ningún botón de dentro de
    // PlayerView; así nos aseguramos de quedarnos la tecla nosotros primero.
    // Si no hay ninguna lista por la que moverse, no se consume la tecla y
    // se deja que el sistema haga lo que hiciera por defecto (por ejemplo,
    // mover el foco entre los botones de los controles).
    //
    // Excepción: con los controles ya abiertos, izquierda/derecha NO se
    // cogen aquí, se dejan pasar tal cual (super.dispatchKeyEvent). Así,
    // si el foco está en la barra de progreso, Media3 la mueve él solo
    // (DefaultTimeBar.onKeyDown ya sabe responder a izquierda/derecha
    // avanzando/retrocediendo, y de hecho no hace nada si el canal actual
    // no admite avance/retroceso -un directo puro-, todo esto de serie, sin
    // tocar nada aquí); y si el foco está en otro control, las mismas
    // teclas mueven el foco entre ellos, como es normal. O sea: con los
    // controles ocultos (el caso normal viendo la tele) izquierda/derecha
    // cambian de canal; en cuanto se abren los controles, pasan a hacer lo
    // de siempre en Media3.
    // -----------------------------------------------------------------

    private var vodSeekLastAt = 0L
    private var vodSeekHoldStart = 0L

    private fun isVodSeekable(): Boolean {
        val c = controller ?: return false
        return !timeShiftActive && c.isCurrentMediaItemSeekable && !c.isCurrentMediaItemLive && c.duration > 0
    }

    /**
     * Avance/retroceso en películas y vídeos: una pulsación = 10 s; si se mantiene, salta cada 0,25 s con pasos
     * que crecen poco a poco (10 s, luego 20, 30 y 60). Devuelve false si no aplica (directo, sin duración…).
     */
    private fun handleVodSeekKey(event: KeyEvent): Boolean {
        val dir = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> 1
            else -> return false
        }
        if (!isVodSeekable()) return false
        val ctrl = controller ?: return false
        if (event.action != KeyEvent.ACTION_DOWN) return true
        val now = SystemClock.elapsedRealtime()
        val step: Long
        if (event.repeatCount == 0) {
            vodSeekHoldStart = now
            vodSeekLastAt = now
            step = 10_000L
        } else {
            if (now - vodSeekLastAt < 250L) return true
            vodSeekLastAt = now
            val held = now - vodSeekHoldStart
            step = when {
                held < 1500L -> 10_000L
                held < 3500L -> 20_000L
                held < 6000L -> 30_000L
                else -> 60_000L
            }
        }
        ctrl.seekTo((ctrl.currentPosition + dir * step).coerceIn(0L, ctrl.duration))
        binding.playerView.showController()
        return true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) lastUserInputAt = SystemClock.elapsedRealtime()
        // Tecla GUÍA del mando, o MENÚ (el botón de las tres rayas del mando
        // de Fire TV): abre/cierra la mini-guía.
        if ((event.keyCode == KeyEvent.KEYCODE_GUIDE || event.keyCode == KeyEvent.KEYCODE_MENU) && channelList.size > 1) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) toggleMiniGuide()
            return true
        }
        // Con la mini-guía abierta, las flechas mueven el foco por su lista
        // (no cambian de canal): se deja pasar todo tal cual.
        if (binding.miniGuidePanel.visibility == View.VISIBLE) {
            return super.dispatchKeyEvent(event)
        }
        // Pausa en directo: las teclas de rebobinar / avanzar del mando mueven 30 s por el buffer.
        if (timeShiftActive && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
                timeShiftSeek(-30_000L)
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
                timeShiftSeek(30_000L)
                return true
            }
        }
        // Películas/vídeos (no directos): avanzar/retroceder de 10 en 10 s; manteniendo pulsado, cada vez más deprisa.
        val dpadLR = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        val mediaFfRew = event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND
        val ctrlVisible = binding.playerView.isControllerFullyVisible
        val onTimeBar = ctrlVisible && currentFocus?.id == androidx.media3.ui.R.id.exo_progress
        if (mediaFfRew || (dpadLR && (onTimeBar || (!ctrlVisible && channelList.size <= 1)))) {
            if (handleVodSeekKey(event)) return true
        }
        val isDpadLeftRight = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        if (isDpadLeftRight && binding.playerView.isControllerFullyVisible) {
            return super.dispatchKeyEvent(event)
        }

        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_CHANNEL_DOWN,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_CHANNEL_UP,
            KeyEvent.KEYCODE_MEDIA_NEXT -> 1
            else -> 0
        }
        val canSwitchChannel = direction != 0 && currentIndex >= 0 && channelList.size > 1
        if (canSwitchChannel) {
            // Se consume tanto la bajada como la subida de la tecla (para
            // que no le llegue nada suelto a ningún botón con el foco),
            // pero solo se cambia de canal una vez, en la bajada.
            if (event.action == KeyEvent.ACTION_DOWN) {
                switchChannel(direction)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Barra de progreso con el mando: 10 s por pulsación (antes, 1/20 de la duración = minutos en una película).
        (binding.playerView.findViewById<View>(androidx.media3.ui.R.id.exo_progress) as? androidx.media3.ui.DefaultTimeBar)
            ?.setKeyTimeIncrement(10_000L)

        val stream = pendingStream ?: readStreamFromShortcutIntent()
        if (stream == null) {
            Toast.makeText(this, getString(R.string.player_error, "canal no encontrado"), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        if (stream.type.equals("YOUTUBE", ignoreCase = true) || YoutubeActivity.isYoutubeUrl(stream.url)) {
            // Un enlace de YouTube no es un stream que ExoPlayer pueda reproducir directamente:
            // se reproduce en la pantalla de YouTube de la app (ver YoutubeActivity) y se cierra esta.
            YoutubeActivity.start(this, stream.url)
            finish()
            return
        }
        title = stream.name
        currentStream = stream
        channelList = pendingChannelList
        currentIndex = channelList.indexOfFirst { it.id == stream.id }
        alternates.clear(); alternates.addAll(pendingAlternates); pendingAlternates = emptyList()

        binding.nowPlayingTitle.text = stream.name
        binding.nowPlayingLogo.load(stream.icon) {
            placeholder(R.drawable.ic_radio)
            error(R.drawable.ic_radio)
        }

        binding.trackSelectionButton.setOnClickListener { anchor -> showTrackSelectionMenu(anchor) }
        binding.subtitlesButton.setOnClickListener { showSubtitlesDialog() }
        binding.videoFormatButton.setOnClickListener { cycleVideoFormat() }
        binding.sleepTimerButton.setOnClickListener { showSleepTimerDialog() }
        binding.guideButton.setOnClickListener { toggleMiniGuide() }
        binding.multiViewButton.setOnClickListener { openMultiView() }
        binding.radioMixButton.setOnClickListener { showRadioMixDialog() }
        binding.tsBack5.setOnClickListener { timeShiftSeek(-5 * 60_000L) }
        binding.tsBack30.setOnClickListener { timeShiftSeek(-30_000L) }
        binding.tsFwd30.setOnClickListener { timeShiftSeek(30_000L) }
        binding.tsLive.setOnClickListener { timeShiftGoLive() }
        onBackPressedDispatcher.addCallback(this, miniGuideBackCallback)
        updateSleepTimerButton()
        moveActionButtonsIntoControlsBar()
        binding.pipButton.setOnClickListener { maybeEnterPictureInPicture() }

        // Chromecast: en Android TV ni se intenta montar el botón (no tiene
        // sentido "enviar" desde la propia TV; ver el comentario de la
        // clase). CastButtonFactory puede lanzar si el dispositivo no tiene
        // Google Play Services o el framework de Cast no está bien montado
        // -se captura para que, en ese caso, el resto de la pantalla
        // funcione exactamente igual, solo sin esta opción (ver
        // applyControlsVisibility, que oculta el botón del todo si
        // isCastButtonUsable queda en false).
        isCastButtonUsable = if (isTvDevice) {
            false
        } else {
            try {
                CastButtonFactory.setUpMediaRouteButton(this, binding.castButton)
                true
            } catch (e: Exception) {
                false
            }
        }

        binding.playerView.setControllerVisibilityListener(
            // Tipo explícito: PlayerView tiene dos overloads de este método
            // (el actual ControllerVisibilityListener y el antiguo, obsoleto,
            // PlayerControlView.VisibilityListener), y ambos son interfaces de
            // un solo método con la misma forma (Int) -> Unit, así que una
            // lambda suelta es ambigua para el compilador ("overload
            // resolution ambiguity"); hay que decir cuál de las dos es.
            PlayerView.ControllerVisibilityListener { visibility -> applyControlsVisibility(visibility) }
        )
        // Estado inicial: en activity_player.xml el engranaje y el botón de PiP
        // empiezan visibles, y el listener de arriba solo se entera de los
        // CAMBIOS de visibilidad de los controles. Si al entrar en un canal los
        // controles nunca llegan a mostrarse (o a ocultarse) por ese camino
        // -visto en TV-, los botones se quedaban pegados en pantalla hasta
        // pausar y dar a play. Sincronizados desde el principio con el estado
        // real de los controles (ocultos al abrir), eso ya no puede pasar.
        applyControlsVisibility(if (binding.playerView.isControllerFullyVisible) View.VISIBLE else View.GONE)
        applyVideoFormat()
        setupRadioControls()
        loadRadioUrls()
        registerNetworkReconnect()
        setupRadioCarousel()
        fitRadioOverlay()
        binding.playerView.keepScreenOn = true
        binding.playerView.setOnTouchListener { _, event -> playerTapGestureDetector.onTouchEvent(event) }

        ensureNotificationPermission()
        resolveAndPlay(stream)
    }

    /**
     * Si esta pantalla se abrió desde un acceso directo del icono de la app
     * (ver ShortcutsHelper) en vez de desde dentro de la propia app
     * (MainActivity/StreamListActivity/EpgGridActivity, que rellenan
     * pendingStream justo antes de abrir esta pantalla): el Stream completo
     * viaja en el propio Intent, porque un acceso directo puede abrirse con
     * el proceso recién arrancado, sin ninguna lista cargada todavía de la
     * que sacarlo por id. null si esta pantalla no se abrió así (el Intent
     * no trae ese extra), que es lo normal cuando sí hay pendingStream.
     */
    private fun readStreamFromShortcutIntent(): Stream? {
        val json = intent.getStringExtra(ShortcutsHelper.EXTRA_SHORTCUT_STREAM_JSON) ?: return null
        return streamFromJson(json)
    }

    /** Abre `stream.url` fuera de la app (YouTube, o el navegador si no está instalada) y cierra esta pantalla. */
    private fun openExternally(stream: Stream) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(stream.url)))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(
                this,
                getString(R.string.player_error, "no hay ninguna app que pueda abrir ${stream.url}"),
                Toast.LENGTH_LONG
            ).show()
        }
        finish()
    }

    private var launchingMultiView = false
    private var resumeAfterMultiView = false

    /** Botón "Dos canales a la vez": abre la multivista con el canal actual y la lista de canales de la categoría. */
    private fun openMultiView() {
        val stream = currentStream ?: return
        MultiViewActivity.pendingFirst = stream
        MultiViewActivity.pendingCandidates = channelList
        launchingMultiView = true
        startActivity(Intent(this, MultiViewActivity::class.java))
    }

    override fun onStart() {
        super.onStart()
        launchingMultiView = false
        if (currentStream == null) return // canal no válido, o ya redirigido a una app externa (ver onCreate)
        activeInstance = this
        com.example.superplayer.remote.RemoteServer.player = remoteCommands
        com.example.superplayer.remote.RemoteServer.ensureStarted(applicationContext)
        scoreHandler.removeCallbacks(scoreRunnable)
        scoreHandler.post(scoreRunnable)
        epgHandler.removeCallbacks(epgRefreshRunnable)
        epgHandler.postDelayed(epgRefreshRunnable, EPG_REFRESH_INTERVAL_MS)
        SleepTimer.activityListener = {
            if (!isFinishing && !isDestroyed) {
                Toast.makeText(this, getString(R.string.sleep_timer_fired), Toast.LENGTH_LONG).show()
                finish()
            }
        }
        updateSleepTimerButton()
        val sessionToken = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, sessionToken).buildAsync()
        controllerFuture = future
        future.addListener(
            {
                if (future.isDone && !future.isCancelled) {
                    try {
                        onControllerConnected(future.get())
                    } catch (e: Exception) {
                        Toast.makeText(this, getString(R.string.player_error, e.message ?: ""), Toast.LENGTH_LONG).show()
                    }
                }
            },
            ContextCompat.getMainExecutor(this)
        )
        registerCastSessionListener()
    }

    // -----------------------------------------------------------------
    // Imagen en imagen (PiP): onUserLeaveHint salta justo antes de salir de
    // esta pantalla por Inicio o al cambiar de app (NO con el botón Atrás,
    // que sigue cerrando el reproductor como siempre); es el punto de
    // entrada que recomienda la propia documentación de Android para PiP
    // automático. El resto de la lógica (comprobaciones, construcción de
    // PictureInPictureParams, ocultar/mostrar los controles propios de esta
    // pantalla) vive junto a onPictureInPictureModeChanged, más abajo.
    // -----------------------------------------------------------------

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        maybeEnterPictureInPicture()
    }

    override fun onStop() {
        super.onStop()
        scoreHandler.removeCallbacks(scoreRunnable)
        if (com.example.superplayer.remote.RemoteServer.player === remoteCommands) {
            com.example.superplayer.remote.RemoteServer.player = null
        }
        unregisterCastSessionListener()
        SleepTimer.activityListener = null
        epgHandler.removeCallbacks(epgRefreshRunnable)
        tsHandler.removeCallbacks(tsUiRunnable)
        cancelPendingReconnect()
        cancelStuckControlsWatchdog()
        autoReconnectAttempts = 0; hideVpnHint()
        saveContinueWatching()
        cancelAutoPlayGuard()
        val ctrl = controller
        stopRadioMix(announce = false)
        val otherActive = activeInstance.let { it != null && it !== this }
        if (activeInstance === this) activeInstance = null
        if (ctrl != null) {
            if (otherActive) {
                // Otra pantalla de reproducción ya está al frente y usa el mismo reproductor: no se toca
                // (si no, esta, al detenerse tarde, pausaría el canal que acaba de abrirse).
            } else if (launchingMultiView) {
                // Se abre la multivista (dos reproductores propios): este se pausa para que no suenen dos
                // cosas a la vez, y se reanuda solo al volver (ver onControllerConnected).
                ctrl.pause()
                resumeAfterMultiView = true
            } else if (isFinishing) {
                // Salimos de verdad hacia la lista de canales: paramos del todo.
                ctrl.stop()
                ctrl.clearMediaItems()
                playbackStarted = false
                stopTimeShift()
                SleepTimer.cancel()
            } else if (isTvDevice && !isCastingRemote) {
                // En Android TV, al salir de la app (Inicio, otra app, apagar la tele) se para todo:
                // ni radio ni "audio en segundo plano" siguen sonando (en la tele no hay bloqueo de pantalla).
                ctrl.pause()
            } else if (!isCurrentStreamRadio && !isCastingRemote) {
                if (AppPrefs.isBackgroundAudio(this) && !isInPictureInPictureMode) {
                    // Vídeo/TV en segundo plano (bloqueo, Home...) con
                    // "Audio en segundo plano" activado: sigue sonando solo
                    // el audio (como una radio) y se desactiva la pista de
                    // vídeo para no gastar batería decodificando imagen que
                    // no se ve. Se reactiva al volver (onControllerConnected).
                    // Si ya estaba en pausa, se queda en pausa.
                    ctrl.trackSelectionParameters = ctrl.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                        .build()
                } else {
                    // Sin esa opción (o si se cerró la ventana PiP): se
                    // pausa, igual que antes.
                    ctrl.pause()
                }
            }
            // Radio, o enviando a un Chromecast, + no isFinishing (p. ej. se
            // bloqueó la pantalla): se deja sonando/enviando; la reproducción
            // (local o remota) es independiente de que esta pantalla esté en
            // primer plano, igual que ya pasaba con la radio.
        }
        ctrl?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        controller = null
        binding.playerView.player = null
    }

    override fun onDestroy() {
        super.onDestroy()
        vpnHintHandler.removeCallbacksAndMessages(null)
        radioPlayer?.release()
        radioPlayer = null
        cancelAutoPlayGuard()
        networkCallback?.let {
            try { (getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).unregisterNetworkCallback(it) } catch (e: Exception) { }
        }
        networkCallback = null
        if (activeInstance === this) activeInstance = null
        tsHandler.removeCallbacks(tsUiRunnable)
        nextEpisodeHandler.removeCallbacks(nextEpisodeTick)
        skipIntroHandler.removeCallbacksAndMessages(null)
        if (isFinishing) {
            stopTimeShift()
            currentStream?.url?.let { com.example.superplayer.telegram.TgStreamServer.release(it) }
        }
        pendingStream = null
        pendingChannelList = emptyList()
        pendingAlternates = emptyList()
    }

    // -----------------------------------------------------------------
    // Imagen en imagen (PiP): comprobaciones y construcción de los
    // parámetros antes de entrar (maybeEnterPictureInPicture, llamada tanto
    // desde pipButton como desde onUserLeaveHint, arriba), y ocultar/mostrar
    // a mano los controles propios de esta pantalla al entrar/salir, ya que
    // el sistema solo oculta los controles nativos de PlayerView (a través
    // de useController), no las vistas propias de esta app.
    // -----------------------------------------------------------------

    // PiP se desactiva del todo en Android TV: en el dispositivo de pruebas
    // del usuario no se comportaba bien (ventana rota) y además interfería
    // con cambiar de canal con el D-pad; en TV tampoco aporta gran cosa (no
    // hay "cambiar de app" en primer plano igual que en móvil). Se detecta
    // con la misma característica que ya declara el manifiesto para
    // Android TV (android.software.leanback), así que en TV ni se muestra
    // el botón (ver el ControllerVisibilityListener en onCreate) ni se
    // entra solo al salir de la app.
    private val isTvDevice: Boolean by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private fun maybeEnterPictureInPicture() {
        if (isCurrentStreamRadio) return // la radio ya sigue sonando en segundo plano sin PiP
        if (isTvDevice) return
        if (controller == null) return
        if (isInPictureInPictureMode) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(currentVideoAspectRatio())
            .build()
        try {
            enterPictureInPictureMode(params)
        } catch (e: IllegalStateException) {
            // El sistema puede negarse (p. ej. políticas del dispositivo o
            // del fabricante); no hay nada que hacer salvo seguir en
            // pantalla completa normal.
        }
    }

    /**
     * Relación de ancho/alto del vídeo actual para la ventana de PiP,
     * recortada al rango que admite Android (ver MAX_PIP_ASPECT_RATIO /
     * MIN_PIP_ASPECT_RATIO: fuera de ese rango, setAspectRatio lanza
     * IllegalArgumentException). Si todavía no se conoce el tamaño real del
     * vídeo (p. ej. justo al entrar, antes del primer fotograma), se usa
     * 16:9 como valor por defecto razonable.
     */
    private fun currentVideoAspectRatio(): Rational {
        val videoSize = controller?.videoSize
        val width = videoSize?.width ?: 0
        val height = videoSize?.height ?: 0
        if (width <= 0 || height <= 0) return Rational(16, 9)
        val ratio = width.toFloat() / height.toFloat()
        return when {
            ratio > MAX_PIP_ASPECT_RATIO -> Rational(239, 100)
            ratio < MIN_PIP_ASPECT_RATIO -> Rational(100, 239)
            else -> Rational(width, height)
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            // Los controles nativos de PlayerView y los botones propios de
            // esta pantalla no caben ni hacen falta en la ventana flotante
            // (el sistema ya pone encima sus propios botones de cerrar/
            // expandir). useController=false, además de ocultarlos, evita
            // que un toque los vuelva a sacar mientras se está en PiP.
            binding.playerView.useController = false
            binding.trackSelectionButton.visibility = View.GONE
            binding.subtitlesButton.visibility = View.GONE
            binding.videoFormatButton.visibility = View.GONE
            binding.sleepTimerButton.visibility = View.GONE
            binding.radioMixButton.visibility = View.GONE
            binding.guideButton.visibility = View.GONE
            hideMiniGuide()
            binding.castButton.visibility = View.GONE
            binding.pipButton.visibility = View.GONE
            binding.videoNowPlayingBar.visibility = View.GONE
            binding.timeShiftBar.visibility = View.GONE
            binding.floatingScore.visibility = View.GONE
        } else {
            // Al volver a pantalla completa se restauran los controles
            // nativos y se muestran los propios otra vez a través del mismo
            // ControllerVisibilityListener de siempre (ver onCreate), que ya
            // sabe qué le toca a cada uno según si el canal es de radio.
            binding.playerView.useController = true
            binding.playerView.showController()
        }
    }

    // -----------------------------------------------------------------
    // Chromecast: CastButtonFactory (ver onCreate) ya se encarga solo de
    // buscar dispositivos y de mandar los comandos de reproducción al sitio
    // correcto (local o remoto, a través del CastPlayer que publica
    // PlaybackService). Lo único que hace falta llevar aquí a mano es
    // enterarse de CUÁNDO se empieza/acaba de enviar -para la parte visual
    // de esta pantalla (ver applyControlsVisibility/
    // updateNowPlayingOverlayVisibility)-, y eso se consigue con un
    // SessionManagerListener clásico del SDK de Cast, no con el propio
    // CastPlayer: así se puede leer el nombre del dispositivo
    // (CastDevice.friendlyName) para el aviso en pantalla.
    // -----------------------------------------------------------------

    private fun registerCastSessionListener() {
        if (!isCastButtonUsable) return
        try {
            val sessionManager = CastContext.getSharedInstance(this).sessionManager
            val listener = object : SessionManagerListener<CastSession> {
                override fun onSessionStarted(session: CastSession, sessionId: String) = onCastSessionChanged(session)
                override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = onCastSessionChanged(session)
                override fun onSessionEnded(session: CastSession, error: Int) = onCastSessionChanged(null)
                override fun onSessionSuspended(session: CastSession, reason: Int) = onCastSessionChanged(null)
                override fun onSessionStarting(session: CastSession) {}
                override fun onSessionStartFailed(session: CastSession, error: Int) {}
                override fun onSessionEnding(session: CastSession) {}
                override fun onSessionResuming(session: CastSession, sessionId: String) {}
                override fun onSessionResumeFailed(session: CastSession, error: Int) {}
            }
            sessionManager.addSessionManagerListener(listener, CastSession::class.java)
            castSessionManagerListener = listener
            // Por si ya había una sesión activa de antes (p. ej. se vuelve a
            // esta pantalla con el móvil ya conectado a un Chromecast de una
            // vez anterior): refleja el estado actual ya mismo, sin esperar
            // a que cambie.
            onCastSessionChanged(sessionManager.currentCastSession)
        } catch (e: Exception) {
            // Sin esto no hay ni Cast que listar (ver isCastButtonUsable,
            // que ya habría evitado llegar aquí en la mayoría de los casos).
        }
    }

    private fun unregisterCastSessionListener() {
        val listener = castSessionManagerListener ?: return
        castSessionManagerListener = null
        try {
            CastContext.getSharedInstance(this).sessionManager
                .removeSessionManagerListener(listener, CastSession::class.java)
        } catch (e: Exception) {
            // Nada que limpiar si ni siquiera había Cast disponible.
        }
    }

    private fun onCastSessionChanged(session: CastSession?) {
        isCastingRemote = session?.isConnected == true
        castDeviceName = session?.castDevice?.friendlyName
        if (isCastingRemote && timeShiftActive) {
            // El Chromecast no puede ver el buffer local del móvil: se envía el canal normal.
            restartCurrentChannel()
        }
        updateNowPlayingOverlayVisibility()
        refreshNowPlayingDisplay()
        applyControlsVisibility(if (binding.playerView.isControllerFullyVisible) View.VISIBLE else View.GONE)
    }

    /** Radio: vertical (y sin girar sola); vídeo: horizontal como siempre. En la tele no se toca. */
    private fun applyRadioOrientation(radio: Boolean) {
        if (isTvDevice) return
        val before = lastOrientationRadio
        if (before == radio) return
        lastOrientationRadio = radio
        // Un canal de TV (nunca fue radio) se queda como lo deja el manifiesto: tocar la orientación en tiempo de ejecución
        // reorganizaba la ventana y dejaba una línea blanca en el borde izquierdo hasta tocar la pantalla.
        if (!radio && before != true) return
        requestedOrientation = when {
            !radio -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
            radioLandscape -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
            else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun toggleRadioRotation() {
        if (isTvDevice) return
        radioLandscape = !radioLandscape
        requestedOrientation = if (radioLandscape) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE
            else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    }

    /** Icono de play/pausa y botón de calidad (solo si el stream ofrece varias pistas de audio). */
    private fun updateRadioControls() {
        if (!::binding.isInitialized) return
        val ctrl = controller ?: return
        binding.radioPlayPause.text = if (ctrl.playWhenReady) "⏸" else "▶"
        val audioTracks = ctrl.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.sumOf { it.length }
        binding.radioQualityBtn.visibility = if (audioTracks > 1) View.VISIBLE else View.GONE
    }

    /** En horizontal el logo de la radio se hace más pequeño para dejar sitio al carrusel de arriba y a los botones de abajo. */
    private fun fitRadioOverlay() {
        val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val d = resources.displayMetrics.density
        val size = ((if (land) 80 else 160) * d).toInt()
        binding.nowPlayingLogo.layoutParams = binding.nowPlayingLogo.layoutParams.apply { width = size; height = size }
        binding.radioCarousel.layoutParams = (binding.radioCarousel.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
            topMargin = ((if (land) 8 else 40) * d).toInt()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        fitRadioOverlay()
        if (binding.radioCarousel.visibility == View.VISIBLE) refreshRadioCarousel()
    }

    private var radioCarouselAdapter: RadioCarouselAdapter? = null

    /** Carrusel de emisoras: se crea una vez (la lista de canales no cambia mientras esta pantalla vive). */
    private fun setupRadioCarousel() {
        val rv = binding.radioCarousel
        rv.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false)
        val adapter = RadioCarouselAdapter(channelList, { currentStream?.id }) { index -> switchToIndex(index) }
        radioCarouselAdapter = adapter
        rv.adapter = adapter
        // La emisora que queda en el centro es la que suena: se gira el carrusel y, al soltarlo, se cambia sola.
        val snap = androidx.recyclerview.widget.LinearSnapHelper()
        snap.attachToRecyclerView(rv)
        rv.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: androidx.recyclerview.widget.RecyclerView, newState: Int) {
                if (newState != androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE) return
                val lm = recyclerView.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager ?: return
                val centered = snap.findSnapView(lm) ?: return
                val pos = lm.getPosition(centered)
                if (pos in channelList.indices && pos != currentIndex) switchToIndex(pos)
            }
        })
        // Márgenes laterales para que la primera y la última emisora también puedan quedar en el centro.
        rv.addOnLayoutChangeListener { v, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL) {
                val itemW = (92 * resources.displayMetrics.density).toInt()
                val pad = ((r - l - itemW) / 2).coerceAtLeast(0)
                if (v.paddingStart != pad) v.setPaddingRelative(pad, v.paddingTop, pad, v.paddingBottom)
            }
        }
    }

    /** Marca la emisora actual y la centra en el carrusel. */
    private fun refreshRadioCarousel() {
        val rv = binding.radioCarousel
        radioCarouselAdapter?.notifyDataSetChanged()
        val idx = currentIndex
        if (idx < 0) return
        rv.post {
            val lm = rv.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager ?: return@post
            val itemW = (92 * resources.displayMetrics.density).toInt()
            val pad = ((rv.width - itemW) / 2).coerceAtLeast(0)
            if (rv.paddingStart != pad) rv.setPaddingRelative(pad, rv.paddingTop, pad, rv.paddingBottom)
            lm.scrollToPositionWithOffset(idx, 0)
        }
    }

    /** Carga (sin red: solo la copia guardada) las direcciones de la lista de Radio para saber si lo que suena es de ahí. */
    private fun loadRadioUrls() {
        Thread {
            val urls = try {
                val raw = com.example.superplayer.data.PlaylistCache.load(this, 5)
                if (raw == null) emptySet() else com.example.superplayer.data.PlaylistRepository.parse(raw).categories
                    .flatMap { c -> c.streams.map { it.url } }.toHashSet()
            } catch (e: Exception) { emptySet<String>() }
            radioUrls = urls
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (isCurrentStreamRadio) applyRadioOrientation(radioUi)
                updateNowPlayingOverlayVisibility()
                updateRadioControls()
            }
        }.start()
    }

    private fun setupRadioControls() {
        binding.radioPlayPause.setOnClickListener {
            val ctrl = controller ?: return@setOnClickListener
            if (ctrl.playWhenReady) ctrl.pause() else ctrl.play()
            updateRadioControls()
        }
        binding.radioRotateBtn.setOnClickListener { toggleRadioRotation() }
        if (isTvDevice) binding.radioRotateBtn.visibility = View.GONE
        binding.radioQualityBtn.setOnClickListener {
            val ctrl = controller ?: return@setOnClickListener
            TrackSelectionDialogBuilder(this, getString(R.string.radio_quality_title), ctrl, C.TRACK_TYPE_AUDIO).build().show()
        }
    }

    /**
     * El overlay negro de "radio" (logo + texto centrado) también sirve
     * para avisar de que se está enviando a un Chromecast: en los dos casos
     * no hay vídeo propio que mostrar en esta pantalla (ver el comentario
     * de la clase). El texto en sí lo decide refreshNowPlayingDisplay.
     */
    private fun updateNowPlayingOverlayVisibility() {
        // El logo ya lo carga onCreate()/switchChannel() cada vez que
        // cambia el canal; aquí solo hace falta decidir si el overlay se ve
        // o no (el texto de dentro lo decide refreshNowPlayingDisplay).
        binding.nowPlayingOverlay.visibility = if (isCurrentStreamRadio || isCastingRemote) View.VISIBLE else View.GONE
        binding.radioControls.visibility = if (radioUi && !isInPictureInPictureMode) View.VISIBLE else View.GONE
        binding.radioCarousel.visibility = if (radioUi && !isInPictureInPictureMode && channelList.size > 1) View.VISIBLE else View.GONE
        if (binding.radioCarousel.visibility == View.VISIBLE) refreshRadioCarousel()
        if (radioUi && !isCastingRemote) binding.castButton.visibility = View.GONE
    }

    // -----------------------------------------------------------------
    // Conexión con PlaybackService a través de MediaController
    // -----------------------------------------------------------------

    private fun onControllerConnected(mediaController: MediaController) {
        controller = mediaController
        // Por si se desactivó el vídeo al pasar a segundo plano (ver onStop):
        // el reproductor vive en el servicio y conserva ese ajuste.
        mediaController.trackSelectionParameters = mediaController.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
            .build()
        binding.playerView.player = mediaController
        mediaController.addListener(playerListener)
        maybeStartPlayback()
        if (timeShiftActive) {
            tsHandler.removeCallbacks(tsUiRunnable)
            tsHandler.post(tsUiRunnable)
        }
        if (resumeAfterMultiView) {
            resumeAfterMultiView = false
            mediaController.play()
        }
    }

    private fun maybeStartPlayback() {
        val item = pendingMediaItem ?: return
        val ctrl = controller ?: return
        if (playbackStarted) return
        playbackStarted = true
        // "Continuar viendo": si es una película/vídeo que se dejó a medias,
        // se reanuda donde se quedó (unos segundos antes, para situarse).
        val resumeAt = currentStream?.let { ContinueWatching.positionFor(this, it.id) ?: com.example.superplayer.telegram.TgResume.positionFor(this, it.url) }
        if (resumeAt != null) {
            val start = (resumeAt - 5_000L).coerceAtLeast(0L)
            ctrl.setMediaItem(item, start)
            Toast.makeText(
                this,
                getString(R.string.continue_resuming, ContinueWatching.formatClock(start)),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            ctrl.setMediaItem(item)
        }
        ctrl.playWhenReady = true
        ctrl.prepare()
        startStuckControlsWatchdog()
        startAutoPlayGuard()
        startSkipIntroWatcher()
    }

    // -----------------------------------------------------------------
    // Red de seguridad de arranque: al abrir un canal debe sonar solo. Si en los primeros
    // segundos el reproductor queda en pausa (o parado) sin que el usuario haya tocado nada
    // (p. ej. porque otra instancia lo pausó, o un cambio de estado perdido), se le da a play.
    // -----------------------------------------------------------------
    private var lastUserInputAt = 0L
    private val autoPlayHandler = Handler(Looper.getMainLooper())
    private var autoPlayRunnable: Runnable? = null

    private fun cancelAutoPlayGuard() {
        autoPlayRunnable?.let { autoPlayHandler.removeCallbacks(it) }
        autoPlayRunnable = null
    }

    private fun startAutoPlayGuard() {
        cancelAutoPlayGuard()
        val startedAt = SystemClock.elapsedRealtime()
        val r = object : Runnable {
            override fun run() {
                val ctrl = controller ?: return
                if (ctrl.isPlaying || isFinishing || isDestroyed) return
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val userTouched = lastUserInputAt > startedAt
                if (!userTouched && !isCastingRemote && pendingReconnectRunnable == null && ctrl.mediaItemCount > 0) {
                    if (ctrl.playbackState == Player.STATE_IDLE) ctrl.prepare()
                    if (!ctrl.playWhenReady && ctrl.playbackState != Player.STATE_ENDED) ctrl.play()
                }
                if (elapsed < 12_000L && !userTouched) autoPlayHandler.postDelayed(this, 1000L)
            }
        }
        autoPlayRunnable = r
        autoPlayHandler.postDelayed(r, 1500L)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_DOWN) lastUserInputAt = SystemClock.elapsedRealtime()
        return super.dispatchTouchEvent(ev)
    }

    // -----------------------------------------------------------------
    // Token + construcción del MediaItem (tipo, cabeceras, DRM viajan en
    // las extras: ver StreamMediaExtras)
    // -----------------------------------------------------------------

    private var lastPageResolvedUrl: String? = null
    private var lastPageResult: PageStreamResolver.Result? = null
    private val alternates = ArrayList<Stream>()
    private var failoverBusy = false
    private var failoverSkipOnce = false
    private var statsRecordedFor: String? = null

    /** Pasa al siguiente servidor de la ficha (si queda alguno). */
    private fun tryNextAlternate(): Boolean {
        if (alternates.isEmpty() || isFinishing || isDestroyed) return false
        val next = alternates.removeAt(0)
        Toast.makeText(this, getString(R.string.player_try_next, next.name), Toast.LENGTH_LONG).show()
        cancelPendingReconnect()
        currentStream = next
        title = next.name
        binding.nowPlayingTitle.text = next.name
        autoReconnectAttempts = 0; hideVpnHint()
        playbackStarted = false
        pendingMediaItem = null
        resolveAndPlay(next)
        return true
    }

    private fun resolveAndPlay(stream: Stream, resolved: Boolean = false) {
        // Si la «dirección» es una página web con un reproductor dentro, se saca de ella el vídeo real: primero leyendo su
        // código y, si no sale, cargándola en un navegador invisible hasta que pida el .m3u8/.mpd (todo dentro del reproductor).
        if (!resolved && PageStreamResolver.needsResolve(stream)) {
            Toast.makeText(this, R.string.page_resolving, Toast.LENGTH_SHORT).show()
            fun play(res: PageStreamResolver.Result) {
                if (isFinishing || isDestroyed || currentStream?.id != stream.id) return
                lastPageResolvedUrl = res.url
                lastPageResult = res
                resolveAndPlay(PageStreamResolver.toStream(stream, res).copy(tokenUrl = stream.tokenUrl), resolved = true)
            }
            Thread {
                val res = try { PageStreamResolver.resolve(stream.url, stream.headers) } catch (e: Exception) { null }
                runOnUiThread {
                    if (isFinishing || isDestroyed || currentStream?.id != stream.id) return@runOnUiThread
                    if (res != null) {
                        play(res)
                    } else {
                        HiddenWebResolver.resolve(this, stream.url, stream.headers, progressive = PageStreamResolver.isHosterStream(stream)) { hidden ->
                            if (isFinishing || isDestroyed || currentStream?.id != stream.id) return@resolve
                            if (hidden != null) play(hidden)
                            else {
                                if (PageStreamResolver.isHosterStream(stream)) com.example.superplayer.data.HosterStats.bad(this, stream.url)
                                if (!tryNextAlternate()) { Toast.makeText(this, R.string.page_resolve_failed, Toast.LENGTH_LONG).show(); showVpnHint() }
                            }
                        }
                    }
                }
            }.start()
            return
        }
        val tokenUrl = stream.tokenUrl
        if (tokenUrl.isNullOrBlank()) {
            onStreamResolved(stream)
            return
        }
        Thread {
            val token = try {
                fetchToken(tokenUrl, stream.headers)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (token.isNullOrBlank()) {
                    Toast.makeText(
                        this,
                        getString(R.string.player_error, "no se pudo obtener el token de $tokenUrl"),
                        Toast.LENGTH_LONG
                    ).show()
                    onStreamResolved(stream)
                } else {
                    onStreamResolved(stream.copy(url = stream.url.replace("{token}", token)))
                }
            }
        }.start()
    }

    private fun fetchToken(tokenUrl: String, headers: Map<String, String>): String {
        val connection = URL(tokenUrl).openConnection() as HttpURLConnection
        return try {
            headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.inputStream.bufferedReader().readText().trim()
        } finally {
            connection.disconnect()
        }
    }

    private fun onStreamResolved(stream0: Stream) {
        if (YoutubeActivity.isYoutubeUrl(stream0.url)) {
            // Canal de YouTube al cambiar de canal dentro del reproductor: se abre su pantalla encima (Atrás vuelve aquí).
            try { controller?.pause() } catch (e: Exception) { }
            YoutubeActivity.start(this, stream0.url)
            return
        }
        val stream = applyTsMemory(stream0)
        val minutes = AppPrefs.getTimeShiftMinutes(this)
        timeShiftActive = false
        binding.timeShiftBar.visibility = View.GONE
        tsHandler.removeCallbacks(tsUiRunnable)
        if (minutes > 0 && !isCastingRemote && TimeShiftSession.isEligible(stream)) {
            // Se empieza a guardar el directo y se reproduce desde ese buffer en cuanto hay algo
            // (si no se puede -formato raro, sin espacio...- se reproduce el canal normal).
            val session = TimeShiftSession.create(applicationContext, stream, minutes)
            timeShift = session
            session.start(
                onReady = { s -> tsHandler.post { onTimeShiftReady(stream, s) } },
                onFail = { s -> tsHandler.post { onTimeShiftFailed(stream, s) } }
            )
            return
        }
        stopTimeShift()
        queueMediaItem(stream, null)
    }

    private fun onTimeShiftReady(stream: Stream, session: TimeShiftSession) {
        if (timeShift !== session || session.isStopped() || isFinishing || isDestroyed) return
        if (currentStream?.id != stream.id) return
        timeShiftActive = true
        tsItemStartTime = session.timeAtOffset(0L)
        pendingMediaItem = buildMediaItem(stream, session.uri(0L), true)
        maybeStartPlayback()
        tsHandler.removeCallbacks(tsUiRunnable)
        tsHandler.post(tsUiRunnable)
        applyControlsVisibility(if (binding.playerView.isControllerFullyVisible) View.VISIBLE else View.GONE)
    }

    private fun onTimeShiftFailed(stream: Stream, session: TimeShiftSession) {
        if (timeShift !== session) return
        timeShift = null
        timeShiftActive = false
        if (isFinishing || isDestroyed || currentStream?.id != stream.id) return
        queueMediaItem(stream, null)
    }

    private fun stopTimeShift() {
        timeShift = null
        timeShiftActive = false
        tsHandler.removeCallbacks(tsUiRunnable)
        TimeShiftSession.stopCurrent()
        binding.timeShiftBar.visibility = View.GONE
    }

    /** Vuelve a abrir el canal actual desde cero (p. ej. tras cambiar el ajuste de pausa en directo). */
    private fun restartCurrentChannel() {
        val stream = currentStream ?: return
        cancelPendingReconnect()
        stopTimeShift()
        playbackStarted = false
        pendingMediaItem = null
        resolveAndPlay(stream)
    }

    /** Empieza a ver el buffer desde [offset] (retroceder, adelantar o volver al directo). */
    private fun playTimeShiftFrom(offset: Long) {
        val ts = timeShift ?: return
        val ctrl = controller ?: return
        val stream = currentStream ?: return
        tsItemStartTime = ts.timeAtOffset(offset)
        ctrl.setMediaItem(buildMediaItem(stream, ts.uri(offset), true))
        ctrl.prepare()
        binding.playerView.showController()
        updateTimeShiftUi()
    }

    private fun timeShiftSeek(deltaMs: Long) {
        val ts = timeShift ?: return
        val ctrl = controller ?: return
        if (!timeShiftActive) return
        val target = tsItemStartTime + ctrl.currentPosition + deltaMs
        if (deltaMs > 0 && target >= ts.liveTimeMs() - ts.liveSlackMs) {
            playTimeShiftFrom(ts.liveOffset())
            return
        }
        playTimeShiftFrom(ts.offsetAtTime(target.coerceAtLeast(ts.oldestTimeMs())))
    }

    private fun timeShiftGoLive() {
        val ts = timeShift ?: return
        if (!timeShiftActive) return
        playTimeShiftFrom(ts.liveOffset())
    }

    private fun updateTimeShiftUi() {
        val ts = timeShift ?: return
        val ctrl = controller ?: return
        if (!timeShiftActive) return
        val lag = ts.liveTimeMs() - (tsItemStartTime + ctrl.currentPosition)
        val behind = (lag - ts.liveSlackMs / 2).coerceAtLeast(0L)
        binding.timeShiftStatus.text = if (lag <= ts.liveSlackMs) {
            getString(R.string.timeshift_live)
        } else {
            getString(R.string.timeshift_behind, ContinueWatching.formatClock(behind))
        }
    }

    private fun queueMediaItem(stream: Stream, proxyUri: String?) {
        pendingMediaItem = buildMediaItem(stream, proxyUri ?: stream.url, proxyUri != null)
        maybeStartPlayback()
    }

    /**
     * El MediaItem de [stream] con la [uri] dada. Si [proxied], la uri es la
     * del buffer local (TS sin cabeceras ni tipo propios: ya son cosa del
     * descargador, ver TimeShiftSession).
     */
    private fun buildMediaItem(stream: Stream, uri: String, proxied: Boolean): MediaItem {
        val playStream = if (proxied) stream.copy(type = "", headers = emptyMap()) else stream
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(stream.name)
            .setExtras(StreamMediaExtras.build(playStream))

        // Logo del canal en la notificación / pantalla de bloqueo: sin esto,
        // el MediaMetadata no lleva ninguna imagen y el sistema pinta el
        // icono genérico de "música" en vez del logo. PlaybackService no
        // configura ningún BitmapLoader propio, así que usa el que trae
        // Media3 por defecto (un DataSourceBitmapLoader sobre
        // DefaultDataSource.Factory, confirmado en el fuente real de
        // Media3): ese ya sabe descargar una URL http/https igual que
        // cualquier otra petición de red de la app, así que basta con pasar
        // la URL del logo, sin montar nada aparte aquí ni en PlaybackService.
        stream.icon?.takeIf { it.isNotBlank() }?.let { icon ->
            metadataBuilder.setArtworkUri(Uri.parse(icon))
        }
        val metadata = metadataBuilder.build()

        return MediaItem.Builder()
            .setMediaId(stream.id)
            .setUri(uri)
            .setMimeType(if (proxied) MimeTypes.VIDEO_MP2T else guessMimeTypeForCast(stream))
            .setMediaMetadata(metadata)
            .build()
    }

    /**
     * Solo le interesa a Chromecast: el reproductor local resuelve el tipo
     * real por su cuenta a partir de StreamMediaExtras (ver
     * StreamMediaSourceFactory), pero el receptor multimedia genérico de
     * Google necesita que el propio MediaItem declare el tipo de contenido
     * para saber qué hacer con la URL en vez de adivinarlo. Misma lógica que
     * ya usa StreamMediaSourceFactory a partir de stream.type (DASH/MPD,
     * HLS/M3U8); si el canal no trae ese dato, se mira la extensión de la
     * URL como última opción antes de dejarlo sin tipo declarado.
     */
    private fun guessMimeTypeForCast(stream: Stream): String? {
        val explicit = when (stream.type.trim().uppercase()) {
            "DASH", "MPD" -> MimeTypes.APPLICATION_MPD
            "HLS", "M3U8" -> MimeTypes.APPLICATION_M3U8
            else -> null
        }
        if (explicit != null) return explicit
        val path = Uri.parse(stream.url).path.orEmpty().lowercase()
        return when {
            path.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            else -> null
        }
    }

    // -----------------------------------------------------------------
    // Texto de "ahora suena": por prioridad, (1) el título dinámico ICY/ID3
    // que el propio stream de radio trae (Media3 lo fusiona solo en
    // onMediaMetadataChanged), (2) si no hay, el programa que marca la
    // guía EPG ahora mismo para el tvg-id de este canal (si la lista trae
    // EPG y hay coincidencia), y si no hay ninguno de los dos, (3) el
    // nombre fijo del canal. epgRefreshRunnable llama a esto cada minuto
    // mientras la pantalla está abierta, porque el programa de la guía
    // puede cambiar sin que llegue ningún onMediaMetadataChanged nuevo.
    // -----------------------------------------------------------------

    private fun refreshNowPlayingDisplay() {
        val stationName = currentStream?.name ?: getString(R.string.now_playing_fallback)

        // Enviando a un Chromecast: no hay vídeo propio que mostrar en esta
        // pantalla (el de verdad se ve en el Chromecast), así que este
        // aviso gana sobre el "ahora suena"/EPG normal, para que quede
        // claro que se está enviando y a dónde.
        val castingTo = castDeviceName
        if (isCastingRemote && castingTo != null) {
            val castText = getString(R.string.casting_to_device, castingTo)
            applyNowPlayingText(binding.nowPlayingTitle, binding.nowPlayingSubtitle, stationName, castText)
            applyNowPlayingText(binding.videoNowPlayingTitle, binding.videoNowPlayingSubtitle, stationName, castText)
            return
        }

        val dynamic = lastDynamicTitle
        val epgTitle = EpgRepository.currentTitle(currentStream?.tvgId)
            ?.takeIf { !it.equals(stationName, ignoreCase = true) }

        val nowTitle = dynamic ?: epgTitle
        // Mismo texto en las dos vistas: el overlay permanente de radio, y
        // el cartel de vídeo que aparece/desaparece con los controles.
        applyNowPlayingText(binding.nowPlayingTitle, binding.nowPlayingSubtitle, stationName, nowTitle)
        applyNowPlayingText(binding.videoNowPlayingTitle, binding.videoNowPlayingSubtitle, stationName, nowTitle)
        applyEpgDetail()
    }

    /** Subtítulo/episodio en el título y, debajo, año | edad | estrellas, sinopsis y país/reparto del programa en emisión (si la guía los trae). */
    private fun applyEpgExtra(now: EpgRepository.EpgEntry?) {
        val det = now?.details
        if (now != null && det != null && lastDynamicTitle == null &&
            binding.videoNowPlayingTitle.text.toString().equals(now.title, ignoreCase = true)) {
            val extra = listOfNotNull(det.episode, det.subTitle?.takeIf { !it.equals(now.title, ignoreCase = true) })
            if (extra.isNotEmpty()) binding.videoNowPlayingTitle.text = now.title + " · " + extra.joinToString(" · ")
        }
        val meta = ArrayList<String>()
        det?.year?.let { meta.add(it) }
        det?.rating?.let { meta.add("[$it]") }
        det?.stars?.let { meta.add("★".repeat(it) + "☆".repeat(5 - it)) }
        binding.videoNowPlayingMeta.text = meta.joinToString(" | ")
        binding.videoNowPlayingMeta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
        val body = listOfNotNull(det?.category, det?.desc).joinToString(" · ")
        binding.videoNowPlayingDesc.text = EpgFormat.spanned(body, true) // la barra va sobre vídeo oscuro
        binding.videoNowPlayingDesc.visibility = if (body.isEmpty()) View.GONE else View.VISIBLE
        val extraLine = listOfNotNull(
            det?.country?.let { getString(R.string.epg_country, it) },
            det?.cast?.let { getString(R.string.epg_cast, it) }
        ).joinToString(" · ")
        binding.videoNowPlayingExtra.text = extraLine
        binding.videoNowPlayingExtra.visibility = if (extraLine.isEmpty()) View.GONE else View.VISIBLE
    }

    /** Horario del programa en emisión con barra de progreso y, debajo, el siguiente (solo si la guía EPG los trae). */
    private fun applyEpgDetail() {
        // En horizontal la barra de navegación puede quedar a un lado y tapar el póster: se deja ese margen.
        run {
            val bar = binding.videoNowPlayingBar
            val d = resources.displayMetrics.density
            val ins = androidx.core.view.ViewCompat.getRootWindowInsets(bar)?.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            bar.setPadding((20 * d).toInt() + (ins?.left ?: 0), bar.paddingTop, (20 * d).toInt() + (ins?.right ?: 0), bar.paddingBottom)
        }
        val sched = EpgRepository.schedule(currentStream?.tvgId)
        val now = sched.now
        if (now == null || now.stopMillis <= now.startMillis) {
            binding.videoNowPlayingTimeRow.visibility = View.GONE
        } else {
            val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            binding.videoNowPlayingStart.text = fmt.format(java.util.Date(now.startMillis))
            binding.videoNowPlayingEnd.text = fmt.format(java.util.Date(now.stopMillis))
            val frac = (System.currentTimeMillis() - now.startMillis).toDouble() / (now.stopMillis - now.startMillis)
            binding.videoNowPlayingProgress.progress = (frac * 1000).toInt().coerceIn(0, 1000)
            binding.videoNowPlayingTimeRow.visibility = View.VISIBLE
        }
        applyEpgExtra(now)
        val poster = now?.iconUrl
        if (poster.isNullOrBlank()) {
            binding.videoNowPlayingPoster.visibility = View.GONE
        } else {
            binding.videoNowPlayingPoster.visibility = View.VISIBLE
            if (binding.videoNowPlayingPoster.tag != poster) {
                binding.videoNowPlayingPoster.tag = poster
                binding.videoNowPlayingPoster.load(poster) {
                    listener(onError = { _, _ -> binding.videoNowPlayingPoster.visibility = View.GONE })
                }
            }
        }
        val next = sched.next
        if (next == null) {
            binding.videoNextPlaying.visibility = View.GONE
        } else {
            binding.videoNextPlaying.text = getString(R.string.epg_next_detail, EpgRepository.formatRange(next), next.title)
            binding.videoNextPlaying.visibility = View.VISIBLE
        }
    }

    private fun applyNowPlayingText(titleView: TextView, subtitleView: TextView, stationName: String, nowTitle: String?) {
        if (!nowTitle.isNullOrBlank()) {
            titleView.text = nowTitle
            subtitleView.text = stationName
            subtitleView.visibility = View.VISIBLE
        } else {
            titleView.text = stationName
            subtitleView.visibility = View.GONE
        }
    }

    /** Pasa al siguiente formato de pantalla (ajustar -> estirar -> zoom -> ajustar), lo aplica y lo recuerda. */
    private fun cycleVideoFormat() {
        val next = (AppPrefs.getVideoFormat(this) + 1) % 3
        AppPrefs.setVideoFormat(this, next)
        applyVideoFormat()
        Toast.makeText(this, getString(R.string.video_format_changed, videoFormatName(next)), Toast.LENGTH_SHORT).show()
    }

    private fun applyVideoFormat() {
        binding.playerView.resizeMode = when (AppPrefs.getVideoFormat(this)) {
            1 -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
            2 -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    private fun videoFormatName(format: Int): String = getString(
        when (format) {
            1 -> R.string.video_format_fill
            2 -> R.string.video_format_zoom
            else -> R.string.video_format_fit
        }
    )

    /**
     * Mueve los cuatro botones de acción (vídeo+audio, subtítulos, formato,
     * PiP) a la fila de abajo de los controles de Media3 -la de la hora y el
     * engranaje, justo debajo de la barra de progreso-, a la izquierda del
     * engranaje. Así quedan alineados con esa fila y aparecen/desaparecen
     * con los controles. Si esa fila no se encuentra (cambio de versión de
     * Media3), se quedan donde están en el layout (abajo a la derecha).
     */
    private fun moveActionButtonsIntoControlsBar() {
        val id = resources.getIdentifier("exo_basic_controls", "id", packageName)
        if (id == 0) return
        val bar = binding.playerView.findViewById<android.view.ViewGroup?>(id) ?: return
        val buttons = listOf(
            binding.trackSelectionButton,
            binding.subtitlesButton,
            binding.videoFormatButton,
            binding.guideButton,
            binding.multiViewButton,
            binding.radioMixButton,
            binding.sleepTimerButton,
            binding.pipButton
        )
        for ((index, button) in buttons.withIndex()) {
            (button.parent as? android.view.ViewGroup)?.removeView(button)
            bar.addView(button, index)
        }
        // Separación del borde derecho: el engranaje de velocidad y el resto
        // quedaban pegados al borde, sobre la franja negra de los lados del
        // vídeo, y parecían escondidos. Mismo margen que el botón de
        // Chromecast de arriba.
        val extraEnd = (88 * resources.displayMetrics.density).toInt()
        bar.setPadding(bar.paddingLeft, bar.paddingTop, bar.paddingRight + extraEnd, bar.paddingBottom)
        binding.playerActionsFallback.visibility = View.GONE
    }

    /** Botón "Vídeo y audio": un solo botón con Vídeo, Audio y el ajuste de audio en segundo plano. */
    private fun showTrackSelectionMenu(anchor: View) {
        val ctrl = controller ?: return
        val popup = PopupMenu(this, anchor)
        if (!isCurrentStreamRadio) popup.menu.add(0, MENU_ID_VIDEO, 0, getString(R.string.track_video))
        popup.menu.add(0, MENU_ID_AUDIO, 1, getString(R.string.track_audio))
        popup.menu.add(0, MENU_ID_BG_AUDIO, 2, getString(
            if (AppPrefs.isBackgroundAudio(this)) R.string.background_audio_on else R.string.background_audio_off
        ))
        popup.menu.add(0, MENU_ID_TIMESHIFT, 3, getString(R.string.timeshift_menu_item))
        popup.menu.add(0, MENU_ID_SCORE, 4, getString(
            if (AppPrefs.isFloatingScore(this)) R.string.floating_score_on else R.string.floating_score_off
        ))
        popup.setOnMenuItemClickListener { item ->
            if (item.itemId == MENU_ID_SCORE) {
                val enabled = !AppPrefs.isFloatingScore(this)
                AppPrefs.setFloatingScore(this, enabled)
                if (enabled && com.example.superplayer.sports.GoalAlerts.getTeams(this).isEmpty()) {
                    Toast.makeText(this, R.string.floating_score_no_teams, Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(
                        this,
                        getString(if (enabled) R.string.floating_score_on else R.string.floating_score_off),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                refreshFloatingScore()
                return@setOnMenuItemClickListener true
            }
            if (item.itemId == MENU_ID_TIMESHIFT) {
                showTimeShiftDialog(this) { restartCurrentChannel() }
                return@setOnMenuItemClickListener true
            }
            if (item.itemId == MENU_ID_BG_AUDIO) {
                val enabled = !AppPrefs.isBackgroundAudio(this)
                AppPrefs.setBackgroundAudio(this, enabled)
                Toast.makeText(
                    this,
                    getString(if (enabled) R.string.background_audio_on else R.string.background_audio_off),
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnMenuItemClickListener true
            }
            val trackType = if (item.itemId == MENU_ID_VIDEO) C.TRACK_TYPE_VIDEO else C.TRACK_TYPE_AUDIO
            TrackSelectionDialogBuilder(this, item.title ?: "", ctrl, trackType)
                .build()
                .show()
            true
        }
        popup.show()
    }

    /**
     * "Continuar viendo": guarda dónde se queda una película/vídeo (no un
     * canal en directo: esos son "dinámicos" o no tienen duración). Se
     * llama al salir de la pantalla y al cambiar de canal. Si se vio casi
     * entero o apenas se empezó, ContinueWatching.save lo quita de la lista.
     */
    private fun saveContinueWatching() {
        val ctrl = controller ?: return
        val stream = currentStream ?: return
        if (isCastingRemote) return
        if (ctrl.currentMediaItem?.mediaId != stream.id) return
        if (ctrl.playbackState == Player.STATE_IDLE) return
        if (ctrl.isCurrentMediaItemDynamic || ctrl.isCurrentMediaItemLive) return
        val duration = ctrl.duration
        if (duration == C.TIME_UNSET || duration < MIN_VOD_DURATION_MS) return
        com.example.superplayer.telegram.TgWatched.onProgress(this, stream.url, ctrl.currentPosition, duration)
        com.example.superplayer.telegram.TgResume.onProgress(this, stream.url, ctrl.currentPosition, duration)
        ContinueWatching.save(this, stream, ctrl.currentPosition, duration)
    }

    // -----------------------------------------------------------------
    // Mini-guía: panel de la derecha con los canales de la lista actual,
    // su programa de ahora (con barra de progreso) y el siguiente.
    // -----------------------------------------------------------------

    private var miniGuideAdapter: MiniGuideAdapter? = null

    private val miniGuideBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            hideMiniGuide()
        }
    }

    private fun toggleMiniGuide() {
        if (binding.miniGuidePanel.visibility == View.VISIBLE) hideMiniGuide() else showMiniGuide()
    }

    private fun showMiniGuide() {
        if (channelList.size <= 1) return
        var adapter = miniGuideAdapter
        if (adapter == null) {
            adapter = MiniGuideAdapter(
                channels = channelList,
                currentIdProvider = { currentStream?.id },
                onPick = { index ->
                    hideMiniGuide()
                    switchToIndex(index)
                }
            )
            miniGuideAdapter = adapter
            binding.miniGuideList.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
            binding.miniGuideList.adapter = adapter
        } else {
            adapter.notifyDataSetChanged() // refresca "ahora"/"después" y el canal resaltado
        }
        binding.playerView.hideController()
        binding.miniGuidePanel.visibility = View.VISIBLE
        miniGuideBackCallback.isEnabled = true
        val index = currentIndex.coerceAtLeast(0)
        (binding.miniGuideList.layoutManager as androidx.recyclerview.widget.LinearLayoutManager)
            .scrollToPositionWithOffset(index, 120)
        // Mando de TV: el foco empieza en el canal que se está viendo.
        binding.miniGuideList.post {
            binding.miniGuideList.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
        }
    }

    private fun hideMiniGuide() {
        binding.miniGuidePanel.visibility = View.GONE
        miniGuideBackCallback.isEnabled = false
    }

    /** Botón del temporizador de apagado: 30/60/90/120 minutos (o desactivarlo si ya hay uno en marcha). */
    // -----------------------------------------------------------------
    // Radio con la TV: se deja la TV en silencio (el vídeo sigue) y suena una emisora de la lista de Radio.
    // Segundo reproductor propio de esta pantalla, sin gestionar el foco de audio (si no, pausaría la TV).
    // Al salir de la pantalla se quita sola y el sonido vuelve a la TV.
    // -----------------------------------------------------------------

    private var radioPlayer: androidx.media3.exoplayer.ExoPlayer? = null
    private var radioStream: Stream? = null

    private fun updateRadioMixButton() {
        val color = if (radioPlayer != null) ContextCompat.getColor(this, R.color.primary) else android.graphics.Color.WHITE
        binding.radioMixButton.imageTintList = android.content.res.ColorStateList.valueOf(color)
    }

    private fun setTvMuted(muted: Boolean) {
        val c = controller ?: return
        if (c.isCommandAvailable(Player.COMMAND_SET_VOLUME)) c.volume = if (muted) 0f else 1f
    }

    private val radioHandler = Handler(Looper.getMainLooper())

    private fun radioDelaySec(): Int = getSharedPreferences("radio_mix", MODE_PRIVATE).getInt("delay", 0).coerceIn(0, 90)

    private fun setRadioDelaySec(v: Int) {
        getSharedPreferences("radio_mix", MODE_PRIVATE).edit().putInt("delay", v.coerceIn(0, 90)).apply()
    }

    /**
     * La radio suele ir por delante de la TV. Para retrasarla se prepara la emisora en pausa: el reproductor sigue
     * descargando (búfer de retraso + 20 s) y a los N segundos empieza a sonar desde el principio de ese búfer,
     * así queda N segundos por detrás del directo. La TV sigue sonando hasta ese momento y entonces se silencia.
     */
    @OptIn(UnstableApi::class)
    private fun startRadioMix(stream: Stream) {
        radioHandler.removeCallbacksAndMessages(null)
        radioPlayer?.release()
        val delaySec = radioDelaySec()
        val bufMs = (delaySec + 20) * 1000
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(bufMs, bufMs, 1_500, 3_000)
            .setTargetBufferBytes(16 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val p = androidx.media3.exoplayer.ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(StreamMediaSourceFactory(this))
            .build()
        p.setAudioAttributes(
            androidx.media3.common.AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            false
        )
        var pendingStart = true
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (radioPlayer === p) {
                    Toast.makeText(this@PlayerActivity, R.string.radio_mix_error, Toast.LENGTH_LONG).show()
                    stopRadioMix(announce = false)
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (radioPlayer !== p || state != Player.STATE_READY || !pendingStart) return
                pendingStart = false
                if (delaySec <= 0) beginRadioAudio(p, stream)
                else radioHandler.postDelayed({ if (radioPlayer === p) beginRadioAudio(p, stream) }, delaySec * 1000L)
            }
        })
        p.setMediaItem(
            MediaItem.Builder()
                .setUri(stream.url)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(stream.name).setExtras(StreamMediaExtras.build(stream)).build())
                .build()
        )
        p.playWhenReady = false
        p.prepare()
        radioPlayer = p
        radioStream = stream
        updateRadioMixButton()
        if (delaySec > 0) Toast.makeText(this, getString(R.string.radio_mix_waiting, stream.name, delaySec), Toast.LENGTH_SHORT).show()
    }

    private fun beginRadioAudio(p: androidx.media3.exoplayer.ExoPlayer, stream: Stream) {
        p.playWhenReady = true
        setTvMuted(true)
        Toast.makeText(this, getString(R.string.radio_mix_on, stream.name), Toast.LENGTH_SHORT).show()
    }

    private fun stopRadioMix(announce: Boolean) {
        val p = radioPlayer ?: return
        radioHandler.removeCallbacksAndMessages(null)
        radioPlayer = null
        radioStream = null
        p.release()
        setTvMuted(false)
        updateRadioMixButton()
        if (announce) Toast.makeText(this, R.string.radio_mix_off, Toast.LENGTH_SHORT).show()
    }

    /** Emisoras de la lista del apartado Radio (copia guardada; si no hay, se descarga de su dirección). */
    private fun loadRadioStreams(onDone: (List<Stream>) -> Unit) {
        Thread {
            var list: List<Stream> = emptyList()
            try {
                var raw = com.example.superplayer.data.PlaylistCache.load(this, 5)
                if (raw == null) {
                    val url = AppPrefs.getListUrl(this, 5)
                    if (!url.isNullOrBlank()) raw = com.example.superplayer.data.PlaylistRepository.downloadRaw(url)
                }
                if (raw != null) {
                    list = com.example.superplayer.data.PlaylistRepository.parse(raw).categories
                        .flatMap { c -> c.streams.map { if (it.category.isBlank()) it.copy(category = c.name) else it } }
                }
            } catch (e: Exception) {
            }
            runOnUiThread { if (!isFinishing && !isDestroyed) onDone(list) }
        }.start()
    }

    private fun showRadioMixDialog() {
        Toast.makeText(this, R.string.radio_mix_loading, Toast.LENGTH_SHORT).show()
        loadRadioStreams { all ->
            if (all.isEmpty()) {
                Toast.makeText(this, R.string.radio_mix_none, Toast.LENGTH_LONG).show()
                return@loadRadioStreams
            }
            val d = resources.displayMetrics.density
            // En horizontal (poca altura, p. ej. el móvil tumbado) los controles van a la izquierda y la lista a la derecha;
            // en vertical, los controles arriba y la lista debajo. Todos los controles son botones normales (se enfocan con el mando).
            val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val screenH = resources.displayMetrics.heightPixels
            val MATCH = android.view.ViewGroup.LayoutParams.MATCH_PARENT
            val WRAP = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            val col = android.widget.LinearLayout(this).apply {
                orientation = if (land) android.widget.LinearLayout.HORIZONTAL else android.widget.LinearLayout.VERTICAL
                setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), 0)
            }
            val controls = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
            // Retraso de la radio respecto a la TV (la radio suele ir por delante): se aplica al cerrar el cuadro.
            var delay = radioDelaySec()
            val startDelay = delay
            val delayLabel = android.widget.TextView(this).apply { textSize = 14f }
            fun showDelay() { delayLabel.text = getString(R.string.radio_mix_delay, delay) }
            showDelay()
            controls.addView(delayLabel)
            val delayRow = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
            for (step in intArrayOf(-5, -1, 1, 5)) {
                delayRow.addView(android.widget.Button(this).apply {
                    text = if (step > 0) "+$step" else "$step"
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(0, 0, 0, 0)
                    setOnClickListener { delay = (delay + step).coerceIn(0, 90); setRadioDelaySec(delay); showDelay() }
                }, android.widget.LinearLayout.LayoutParams(0, (44 * d).toInt(), 1f))
            }
            controls.addView(delayRow)
            val filter = android.widget.EditText(this).apply { hint = getString(R.string.radio_mix_hint); setSingleLine() }
            val list = android.widget.ListView(this)
            // Solo las radios marcadas como favoritas (los favoritos son los mismos de la lista principal).
            val store = com.example.superplayer.data.FavoritesStore(this)
            val favs = all.filter { store.isFavorite(it) }
            var onlyFavs = false
            val favToggle = android.widget.Button(this).apply {
                textSize = 13f
                isAllCaps = false
            }
            fun showFavToggle() { favToggle.text = getString(if (onlyFavs) R.string.radio_mix_favs_on else R.string.radio_mix_favs_off, favs.size) }
            showFavToggle()
            var shown: List<Stream> = all
            val adapter = android.widget.ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, ArrayList())
            fun refresh() {
                val q = filter.text.toString().trim().lowercase()
                val base = if (onlyFavs) favs else all
                shown = if (q.isEmpty()) base else base.filter { it.name.lowercase().contains(q) || it.category.lowercase().contains(q) }
                adapter.clear()
                adapter.addAll(shown.take(300).map { if (it.category.isNotBlank()) "${it.name}  ·  ${it.category}" else it.name })
                adapter.notifyDataSetChanged()
            }
            favToggle.setOnClickListener {
                if (!onlyFavs && favs.isEmpty()) {
                    Toast.makeText(this, R.string.radio_mix_no_favs, Toast.LENGTH_SHORT).show()
                } else {
                    onlyFavs = !onlyFavs
                    showFavToggle()
                    refresh()
                }
            }
            controls.addView(favToggle, android.widget.LinearLayout.LayoutParams(MATCH, WRAP))
            controls.addView(filter, android.widget.LinearLayout.LayoutParams(MATCH, WRAP))
            if (land) {
                col.addView(controls, android.widget.LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = (12 * d).toInt() })
                col.addView(list, android.widget.LinearLayout.LayoutParams(0, (screenH * 0.55f).toInt(), 1.2f))
            } else {
                col.addView(controls, android.widget.LinearLayout.LayoutParams(MATCH, WRAP))
                col.addView(list, android.widget.LinearLayout.LayoutParams(MATCH, (screenH * 0.33f).toInt()))
            }
            list.adapter = adapter
            refresh()
            filter.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(a: CharSequence?, st: Int, c: Int, af: Int) {}
                override fun onTextChanged(a: CharSequence?, st: Int, b: Int, c: Int) { refresh() }
                override fun afterTextChanged(e: android.text.Editable?) {}
            })
            val b = androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.radio_mix_title)
                .setView(col)
                .setNegativeButton(android.R.string.cancel, null)
            if (radioPlayer != null) b.setNeutralButton(R.string.radio_mix_stop) { _, _ -> stopRadioMix(announce = true) }
            val dialog = b.create()
            var chose = false
            list.setOnItemClickListener { _, _, pos, _ ->
                shown.getOrNull(pos)?.let { chose = true; startRadioMix(it) }
                dialog.dismiss()
            }
            dialog.setOnDismissListener {
                // Si solo se cambió el retraso con una radio en marcha, se reinicia con el nuevo.
                val cur = radioStream
                if (!chose && delay != startDelay && cur != null && radioPlayer != null) startRadioMix(cur)
            }
            dialog.show()
            if (isTvDevice) favToggle.requestFocus()
        }
    }

    private fun showSleepTimerDialog() {
        val options = ArrayList<Int>()
        val labels = ArrayList<String>()
        val active = SleepTimer.isActive()
        if (active) labels.add(getString(R.string.sleep_timer_off))
        for (m in SLEEP_TIMER_MINUTES) {
            options.add(m)
            labels.add(getString(R.string.sleep_timer_option, m))
        }
        val title = if (active) getString(R.string.sleep_timer_title_active, SleepTimer.remainingMinutes())
        else getString(R.string.sleep_timer_title)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, which ->
                val offset = if (active) 1 else 0
                if (active && which == 0) {
                    SleepTimer.cancel()
                    Toast.makeText(this, getString(R.string.sleep_timer_cancelled), Toast.LENGTH_SHORT).show()
                } else {
                    val minutes = options[which - offset]
                    SleepTimer.start(minutes)
                    Toast.makeText(this, getString(R.string.sleep_timer_set, minutes), Toast.LENGTH_SHORT).show()
                }
                updateSleepTimerButton()
            }
            .show()
    }

    /** El icono del temporizador se pinta del color de la app mientras hay uno en marcha. */
    private fun updateSleepTimerButton() {
        val color = if (SleepTimer.isActive()) ContextCompat.getColor(this, R.color.primary)
        else android.graphics.Color.WHITE
        binding.sleepTimerButton.imageTintList = android.content.res.ColorStateList.valueOf(color)
    }

    /** Botón de subtítulos: abre el selector de pistas de texto, o avisa si el canal no trae ninguna. */
    private fun showSubtitlesDialog() {
        val ctrl = controller ?: return
        if (ctrl.currentTracks.groups.none { it.type == C.TRACK_TYPE_TEXT }) {
            Toast.makeText(this, getString(R.string.no_subtitles), Toast.LENGTH_SHORT).show()
            return
        }
        TrackSelectionDialogBuilder(this, getString(R.string.track_subtitles), ctrl, C.TRACK_TYPE_TEXT)
            .build()
            .show()
    }

    // -----------------------------------------------------------------
    // Permiso de notificaciones (Android 13+): sin él, el servicio sigue
    // reproduciendo igual, pero no se ven los controles en la pantalla de
    // bloqueo / notificación.
    // -----------------------------------------------------------------

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    companion object {
        /** Pantalla de reproducción que está al frente: una instancia vieja que se detiene tarde no debe pausar el canal nuevo. */
        @Volatile private var activeInstance: PlayerActivity? = null

        var pendingStream: Stream? = null

        /** Otros servidores del mismo vídeo (los otros botones de la ficha): si uno falla se pasa al siguiente solo. */
        var pendingAlternates: List<Stream> = emptyList()

        // Lista de canales de la categoría/favoritos/búsqueda desde la que
        // se abre pendingStream; la rellenan MainActivity y StreamListActivity
        // justo antes de lanzar esta pantalla (mismo patrón que pendingStream:
        // propiedad estática en vez de extra del Intent, para no toparse con
        // el límite de tamaño de Binder en playlists grandes).
        var pendingChannelList: List<Stream> = emptyList()

        // Menos que esto no se considera película/vídeo "para continuar" (clips, avances...).
        private const val MIN_VOD_DURATION_MS = 5 * 60_000L
        private const val SKIP_INTRO_MS = 85_000L
        private const val SKIP_INTRO_SHOW_MS = 5_000L
        private val SLEEP_TIMER_MINUTES = listOf(30, 60, 90, 120)
        private const val MENU_ID_VIDEO = 1
        private const val MENU_ID_AUDIO = 2
        private const val MENU_ID_BG_AUDIO = 5
        private const val MENU_ID_TIMESHIFT = 6
        private const val MENU_ID_SCORE = 7
        private const val EPG_REFRESH_INTERVAL_MS = 60_000L

        // Ancho de las zonas laterales de toque (izquierda/derecha), como
        // fracción del ancho de PlayerView: con 1/3, el tercio izquierdo pasa
        // al canal anterior, el tercio derecho al siguiente, y el tercio
        // central de en medio muestra/oculta los controles.
        private const val SIDE_ZONE_FRACTION = 1f / 3f

        // Alto (en dp) de la franja inferior reservada para los controles
        // nativos de Media3 (barra de progreso + fila de ajustes), a todo
        // lo ancho de la pantalla: ver el comentario en onSingleTapUp.
        private const val BOTTOM_CONTROLS_DP = 120f

        // Reconexión automática: espera (en ms) antes de cada reintento tras
        // un corte total del canal; creciente para no machacar un servidor
        // que ya está teniendo problemas. El número de reintentos antes de
        // rendirse y mostrar el error es RECONNECT_DELAYS_MS.size (ver
        // scheduleAutoReconnectOrShowError).
        private val RECONNECT_DELAYS_MS = longArrayOf(700L, 2_000L, 4_000L, 7_000L, 10_000L, 15_000L)

        // "¿Se han quedado pegados los controles tras cambiar de canal?"
        // (ver startStuckControlsWatchdog): cuánto se espera antes de la
        // primera comprobación (por encima del timeout de 5s de serie de
        // Media3, para no pisar el aviso normal de controles al cambiar de
        // canal), cada cuánto se repite si hace falta reintentar, y cuántas
        // veces lo intenta antes de rendirse.
        private const val STUCK_CONTROLS_FIRST_CHECK_DELAY_MS = 6_500L
        private const val STUCK_CONTROLS_CHECK_INTERVAL_MS = 1_000L
        private const val STUCK_CONTROLS_MAX_ATTEMPTS = 6

        // Imagen en imagen: relación de aspecto máxima/mínima que admite
        // Android (documentado por la propia PictureInPictureParams.Builder.
        // setAspectRatio); fuera de este rango lanza IllegalArgumentException,
        // así que currentVideoAspectRatio() recorta a este rango antes de
        // construir los parámetros de PiP.
        private const val MAX_PIP_ASPECT_RATIO = 2.39f
        private const val MIN_PIP_ASPECT_RATIO = 1f / 2.39f

        // Gesto de brillo: nunca se deja a 0 del todo (una pantalla
        // totalmente negra sería difícil de recuperar a ciegas), y el
        // indicador en pantalla se oculta solo un rato después del último
        // cambio (ver showBrightnessIndicator).
        private const val MIN_SCREEN_BRIGHTNESS = 0.02f
        private const val BRIGHTNESS_INDICATOR_HIDE_DELAY_MS = 800L
    }
}
