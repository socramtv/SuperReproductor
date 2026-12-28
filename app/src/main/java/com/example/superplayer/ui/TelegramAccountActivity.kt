package com.example.superplayer.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.SearchView
import coil.load
import coil.transform.CircleCropTransformation
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.superplayer.R
import android.widget.TextView
import com.example.superplayer.data.MovieInfo
import com.example.superplayer.data.PlaylistRepository
import com.example.superplayer.databinding.ActivityTelegramBinding
import com.example.superplayer.databinding.ItemTelegramBinding
import com.example.superplayer.databinding.ItemTgBubbleBinding
import com.example.superplayer.databinding.ItemTgLoadmoreBinding
import com.example.superplayer.databinding.ItemTgMediaBinding
import com.example.superplayer.model.Stream
import com.example.superplayer.model.toJson
import com.example.superplayer.player.PlayerActivity
import com.example.superplayer.telegram.TelegramAccountFactory
import com.example.superplayer.telegram.TelegramAccountPrefs
import com.example.superplayer.telegram.TgAccountBackend
import com.example.superplayer.telegram.TgAuthState
import com.example.superplayer.telegram.TgStreamServer
import com.example.superplayer.telegram.TgWatched
import com.example.superplayer.telegram.TgResume
import com.example.superplayer.telegram.MusicArchive
import com.example.superplayer.telegram.RarVideo
import com.example.superplayer.telegram.RarVolumes
import com.example.superplayer.telegram.TgChat
import com.example.superplayer.telegram.TgFolder
import com.example.superplayer.telegram.TgLibrary
import com.example.superplayer.telegram.TgLinkSpan
import com.example.superplayer.telegram.TgMessage
import com.example.superplayer.telegram.TgTopic
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * Telegram con tu cuenta (TDLib): inicio de sesión con número, código y
 * contraseña de dos pasos si la tienes; luego tus canales y grupos con sus
 * vídeos, audios, listas y enlaces. Los archivos se descargan al móvil antes
 * de reproducirlos.
 */
class TelegramAccountActivity : AppCompatActivity() {

    private class Row(
        val title: String,
        val subtitle: String,
        val star: Boolean? = null,
        val onStar: (() -> Unit)? = null,
        val onLong: (() -> Unit)? = null,
        val thumbFileId: Int = 0,
        val circle: Boolean = false,
        /** Mensaje que representa la fila (para la selección múltiple); null si no es un mensaje. */
        val msg: TgMessage? = null,
        val onClick: () -> Unit
    )

    /** Una miniatura de la galería: foto, vídeo, lista o enlace de Telegram. */
    private class MediaItem(
        val key: String = "",
        val caption: String,
        val meta: String = "",
        val thumbFileId: Int = 0,
        val iconRes: Int = 0,
        val badge: String = "",
        val link: String? = null,
        val loadMore: Boolean = false,
        val messageId: Long = 0L,
        /** Título limpio para buscar la película en TMDb (vacío = no es una película). */
        val query: String = "",
        /** Todas las versiones del mismo vídeo (mp4, mkv…); vacío si no es un vídeo. */
        val options: List<TgMessage> = emptyList(),
        /** true si la miniatura es una imagen del chat (esa gana sobre la carátula de TMDb). */
        val pairedImage: Boolean = false,
        /** Mensajes que se eligen al seleccionar esta miniatura (selección múltiple). */
        val select: List<TgMessage> = emptyList(),
        /** Fondo de la miniatura cuando no hay imagen (listas y enlaces). */
        val tileRes: Int = 0,
        val onLong: (() -> Unit)? = null,
        val onClick: () -> Unit
    )

    /** Un paso atrás al saltar por un enlace a otro chat: dónde estabas. */
    private class NavEntry(val chat: TgChat, val topic: TgTopic?, val anchor: Long)

    private val navStack = ArrayList<NavEntry>()

    private lateinit var binding: ActivityTelegramBinding
    private lateinit var adapter: RowAdapter
    private lateinit var chatAdapter: ChatAdapter
    private var kbHidden = false
    private lateinit var backCallback: OnBackPressedCallback
    private var imeWasVisible = false
    private var imeHiddenAt = 0L
    private var backend: TgAccountBackend? = null
    private var state = TgAuthState.STARTING
    private var chats: List<TgChat> = emptyList()
    private var currentChat: TgChat? = null
    private val messages = ArrayList<TgMessage>()
    private var lastBatchFull = false
    private var downloadDialog: AlertDialog? = null
    private var searchResults: List<TgMessage>? = null
    private var searchQuery = ""
    private var searchCovers = true
    private var searching = false
    /** Búsqueda global: [SM_ALL] = todo a la vez (chats y mensajes), [SM_NAMES] = solo chats/canales/bots, [SM_MSGS] = solo mensajes. */
    private var searchMode = SM_ALL
    /** La búsqueda se abrió en la pestaña Biblioteca: busca solo en la biblioteca (no en todo Telegram). */
    private var searchInLib = false
    /** Filtro de tipo de archivo del buscador: "" (todo), "video", "audio", "document", "photo" o "url". */
    private var searchType = ""
    /** Filtro de formato (extensión en minúsculas, p. ej. "mkv"); "" = todos. */
    private var searchFormat = ""
    private var searchSeq = 0
    /** @usuario o nombre de la cuenta, para el título de la pantalla. */
    private var accountTitle: String? = null
    private var searchChatResults: List<TgChat> = emptyList()
    private var replyTo: TgMessage? = null
    private var scrollToEnd = true
    private var searchItem: MenuItem? = null
    private var suppressExit = false
    private var pendingScroll = -1
    private var currentTopic: TgTopic? = null
    private var showingTopics = false
    private var initialFrom = 0L
    private var jumpTarget = 0L
    private val thumbPaths = HashMap<Int, String>()
    private val thumbRequested = HashSet<Int>()
    private lateinit var mediaAdapter: MediaAdapter
    /** true = galería de fotos, vídeos, listas y enlaces (sin mensajes de texto); false = todos los mensajes. */
    private var mediaMode = true
    private var usingGrid = false
    private var autoLoads = 0
    private val linkChats = HashMap<String, TgChat>()
    private val linkRequested = HashSet<String>()
    private var searchView: SearchView? = null
    private var menuRef: Menu? = null
    private val searchDebounce = Runnable { runSearchNow() }
    private val attachLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) sendAttachment(uri)
    }
    /** Pestaña de la lista de chats: 0 favoritos, 1 todos, 2 canales, 3 grupos, 4 bots, 5 personas. */
    private var chatFilter = 1
    private val VIDEO_TAB = 7
    private val FOLDER_TAB = 8
    private val LIB_TAB = 9
    /** Biblioteca: índice en memoria (mensaje + miniatura), filtro (0 todo, 1 series, 2 películas) y estado de la lectura. */
    private var libEntries: List<Pair<TgMessage, Int>>? = null
    private var libFilter = 0
    private var libScanning = false
    private var libAutoTried = false
    /** Filtros de género (vacío = todos) y novedades (0 todo, 1 hoy, 2 semana, 3 mes); valen en biblioteca, galería de chat y buscador. */
    private var filterGenre = ""
    private var filterNov = 0
    private var filterYear = ""
    private var filterTheme = ""
    /** Títulos (para buscar su ficha) de lo que hay en pantalla antes de filtrar: de ahí salen los géneros del diálogo. */
    private var filterPool: List<String> = emptyList()
    private val filterRerun = Runnable {
        if (!isFinishing && !isDestroyed) { if (filterGenre.isNotEmpty() || filterTheme.isNotEmpty()) rerenderFiltered() else updateFilterRow() }
    }
    /** Pestaña Carpetas: carpetas de chats de Telegram; null = la lista de carpetas, otra = sus chats. */
    private var tgFolders: List<TgFolder> = emptyList()
    private var openFolder: TgFolder? = null
    private var folderChats: List<TgChat> = emptyList()
    private var folderLoading = false
    private var returnUntil = 0L
    /** Pestaña Vídeos: null = lista de carpetas, "" = favoritos, otro = carpeta propia. */
    private var videoFolder: String? = null
    private val reloadRunnable = Runnable { refreshNow() }

    /** Vuelve a pedir lo que se está viendo: chats, temas o mensajes (también lo usa el botón de actualizar). */
    private fun refreshNow() {
        if (searching || isFinishing || isDestroyed || state != TgAuthState.READY) return
        val chat = currentChat
        when {
            chat == null -> loadChatList()
            showingTopics -> showTopics(chat)
            else -> refreshLatest(chat)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTelegramBinding.inflate(layoutInflater)
        setContentView(binding.root)
        com.example.superplayer.data.AccessControl.guardActivity(this, com.example.superplayer.data.AccessControl.S_TELEGRAM)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        applySystemBarInsets(top = binding.toolbar, bottom = binding.recyclerView)
        title = rootTitle()

        // Abierto desde el widget con un vídeo favorito: se reproduce en cuanto la sesión esté lista.
        val playChat = intent.getLongExtra(EXTRA_PLAY_CHAT, 0L)
        val playMsg = intent.getLongExtra(EXTRA_PLAY_MSG, 0L)
        if (playChat != 0L) {
            pendingPlay = TelegramAccountPrefs.videoFavorites(this)
                .firstOrNull { it.optLong("c") == playChat && it.optLong("m") == playMsg }
                ?.let { TgMessage.fromJson(it) }
            // Mandado desde un móvil («Reproducir en TV» → desde Telegram en la tele): se busca el mensaje en ESTA sesión.
            if (pendingPlay == null && intent.getBooleanExtra(EXTRA_PLAY_REMOTE, false)) {
                remotePlay = Triple(playChat, playMsg, intent.getStringExtra(EXTRA_PLAY_TITLE).orEmpty())
            }
        }
        adapter = RowAdapter()
        chatAdapter = ChatAdapter()
        mediaAdapter = MediaAdapter()
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
        binding.emptyView.setOnClickListener { promptForState() }
        setupTabs()

        // Seguimiento del teclado: al ocultarlo con «atrás» no se debe cerrar también la búsqueda.
        binding.root.viewTreeObserver.addOnGlobalLayoutListener {
            val visible = ViewCompat.getRootWindowInsets(binding.root)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            if (imeWasVisible && !visible) imeHiddenAt = System.currentTimeMillis()
            imeWasVisible = visible
        }
        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (selectionMode != null) {
                    selectionMode?.finish()
                    return
                }
                if (searching) {
                    val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    val recentlyHidden = System.currentTimeMillis() - imeHiddenAt < 800L
                    if (imeWasVisible || recentlyHidden) {
                        // Primer «atrás»: solo esconde el teclado y deja ver los resultados.
                        imm.hideSoftInputFromWindow(binding.root.windowToken, 0)
                        searchView?.clearFocus()
                        return
                    }
                }
                goBack()
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)

        val basePad = binding.inputBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.inputBar) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, basePad + bars.bottom)
            insets
        }
        binding.tgSend.setOnClickListener { sendTyped() }
        binding.tgCmds.setOnClickListener { showBotCommands() }
        binding.tgToLast.setOnClickListener {
            val rv = binding.recyclerView
            val n = rv.adapter?.itemCount ?: 0
            if (n > 0) rv.scrollToPosition(if (rv.adapter === chatAdapter) n - 1 else 0)
            binding.tgToLast.visibility = View.GONE
        }
        binding.recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) { updateToLast() }
        })
        binding.tgAttach.setOnClickListener { attachLauncher.launch("*/*") }
        binding.tgKbdToggle.setOnClickListener {
            kbHidden = !kbHidden
            updateKeyboard()
        }
        binding.tgReplyLabel.setOnClickListener { setReply(null) }
        setupSearchTabs()

        val b = TelegramAccountFactory.create(this)
        backend = b
        if (b == null) {
            showMessage(getString(R.string.tgacc_unavailable))
            return
        }
        if (!TelegramAccountPrefs.hasApi(this)) {
            showMessage(getString(R.string.tgacc_need_api))
            showApiDialog()
        } else {
            startBackend()
        }
    }

    override fun onDestroy() {
        // Al salir de Telegram se borra lo descargado (la caché de Telegram crece muy rápido).
        if (isFinishing && state == TgAuthState.READY) backend?.cleanCache()
        super.onDestroy()
    }

    // -----------------------------------------------------------------
    // Navegación con mando (TV): el foco no se pierde al refrescar y se ve dónde está
    // -----------------------------------------------------------------

    private val isTvDevice by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }
    private var returnToChatId = 0L
    private var pendingPlay: TgMessage? = null
    private var remotePlay: Triple<Long, Long, String>? = null

    companion object {
        private const val SM_ALL = 0
        private const val SM_NAMES = 1
        private const val SM_MSGS = 2
        const val EXTRA_PLAY_CHAT = "play_chat"
        const val EXTRA_PLAY_MSG = "play_msg"
        const val EXTRA_PLAY_TITLE = "play_title"
        const val EXTRA_PLAY_REMOTE = "play_remote"
    }

    /** Cambia el contenido de la lista y devuelve el foco a la misma posición (si no, el mando salta arriba del todo). */
    private fun keepFocus(change: () -> Unit) {
        val rv = binding.recyclerView
        val focused = rv.focusedChild
        val pos = if (focused != null) rv.getChildAdapterPosition(focused) else RecyclerView.NO_POSITION
        change()
        if (pos == RecyclerView.NO_POSITION) return
        rv.post {
            val count = rv.adapter?.itemCount ?: 0
            if (count == 0) return@post
            val target = pos.coerceAtMost(count - 1)
            val holder = rv.findViewHolderForAdapterPosition(target)
            if (holder != null) {
                holder.itemView.requestFocus()
            } else {
                rv.scrollToPosition(target)
                rv.post { rv.findViewHolderForAdapterPosition(target)?.itemView?.requestFocus() }
            }
        }
    }

    /** En TV, si tras pintar la lista no hay nada con foco, se lo da al primer (o último) elemento. */
    private fun focusItemIfTv(last: Boolean = false) {
        if (!isTvDevice) return
        val rv = binding.recyclerView
        rv.post {
            if (currentFocus != null || rv.childCount == 0) return@post
            val child = if (last) rv.getChildAt(rv.childCount - 1) else rv.getChildAt(0)
            child?.requestFocus()
        }
    }

    private fun isAtBottom(): Boolean {
        val lm = binding.recyclerView.layoutManager as? LinearLayoutManager ?: return false
        val count = binding.recyclerView.adapter?.itemCount ?: 0
        return count == 0 || lm.findLastCompletelyVisibleItemPosition() >= count - 2
    }

    /** Pide solo los mensajes más recientes y los mezcla con los ya cargados: la lista no salta ni pierde lo que ya bajaste. */
    private fun refreshLatest(chat: TgChat) {
        val topic = currentTopic
        if (messages.isEmpty()) {
            scrollToEnd = true
            autoLoads = 0
            loadMore()
            return
        }
        val atEnd = !mediaMode && isAtBottom()
        val onBatch: (List<TgMessage>) -> Unit = { batch ->
            runOnUiThread {
                val stale = isFinishing || isDestroyed || currentChat?.id != chat.id || currentTopic?.id != topic?.id ||
                    searching || showingTopics
                if (!stale && batch.isNotEmpty()) {
                    val oldest = batch.last().messageId
                    val kept = messages.filter { it.messageId < oldest }
                    messages.clear()
                    messages.addAll(batch)
                    messages.addAll(kept)
                    scrollToEnd = atEnd
                    renderMessages()
                }
            }
        }
        if (topic != null) {
            backend?.loadTopicHistory(chat.id, chat.title, topic.id, 0L, onBatch)
        } else {
            backend?.loadHistory(chat.id, chat.title, 0L, 0, onBatch)
        }
    }

    private fun useList() {
        if (!usingGrid && binding.recyclerView.adapter === adapter) return
        usingGrid = false
        binding.recyclerView.background = null
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
    }

    /** Conversación como burbujas, igual que en Telegram. */
    private fun useChat() {
        if (!usingGrid && binding.recyclerView.adapter === chatAdapter) return
        usingGrid = false
        binding.recyclerView.setBackgroundResource(R.color.tg_chat_bg)
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = chatAdapter
    }

    private fun useGrid() {
        if (usingGrid && binding.recyclerView.adapter === mediaAdapter) return
        usingGrid = true
        binding.recyclerView.background = null
        val dp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val span = (dp / 170f).toInt().coerceIn(2, 6)
        val lm = GridLayoutManager(this, span)
        lm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) = if (mediaAdapter.isFull(position)) span else 1
        }
        binding.recyclerView.layoutManager = lm
        binding.recyclerView.adapter = mediaAdapter
    }

    private fun showMessage(text: String) {
        useList()
        setFilterRowsVisible(false)
        adapter.submit(emptyList())
        binding.emptyView.text = text
        binding.emptyView.visibility = View.VISIBLE
    }

    private fun startBackend() {
        backend?.start(object : TgAccountBackend.Listener {
            override fun onState(state: TgAuthState) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    this@TelegramAccountActivity.state = state
                    promptForState()
                }
            }

            override fun onNewMessage(chatId: Long) {
                runOnUiThread {
                    if (isFinishing || isDestroyed || searching) return@runOnUiThread
                    val open = currentChat
                    if (open == null) {
                        scheduleReload(2000)
                    } else if (open.id == chatId) {
                        scheduleReload(600)
                    }
                }
            }

            override fun onError(message: String) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this@TelegramAccountActivity, message, Toast.LENGTH_LONG).show()
                    if (state == TgAuthState.WAIT_PHONE || state == TgAuthState.WAIT_CODE || state == TgAuthState.WAIT_PASSWORD) {
                        promptForState()
                    }
                }
            }
        })
    }

    private fun promptForState() {
        val b = backend ?: return
        when (state) {
            TgAuthState.STARTING -> showMessage(getString(R.string.tgacc_connecting))
            TgAuthState.WAIT_PHONE -> {
                showMessage(getString(R.string.tgacc_tap_to_login))
                askText(R.string.tgacc_phone_title, R.string.tgacc_phone_hint, InputType.TYPE_CLASS_PHONE, qrButton = true) { b.sendPhone(it) }
            }
            TgAuthState.WAIT_QR -> {
                showMessage(getString(R.string.tgacc_tap_to_login))
                showQrDialog(b)
            }
            TgAuthState.WAIT_CODE -> {
                showMessage(getString(R.string.tgacc_tap_to_login))
                // Teclado de texto: el código puede llevar letras además de números (también se aceptan espacios, que se quitan).
                askText(
                    R.string.tgacc_code_title, R.string.tgacc_code_hint,
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                ) { b.sendCode(it.filter { c -> !c.isWhitespace() }) }
            }
            TgAuthState.WAIT_PASSWORD -> {
                showMessage(getString(R.string.tgacc_tap_to_login))
                askText(
                    R.string.tgacc_password_title, R.string.tgacc_password_hint,
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                ) { b.sendPassword(it) }
            }
            TgAuthState.READY -> {
                if (!cacheCleaned) {
                    cacheCleaned = true
                    b.cleanCache()
                }
                loadChatList()
                loadAccountTitle()
                pendingPlay?.let {
                    pendingPlay = null
                    playVideo(it)
                }
                remotePlay?.let { (c, mid, t) ->
                    remotePlay = null
                    b.loadHistory(c, t, mid, -1) { list ->
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            val found = list.firstOrNull { it.messageId == mid }
                            if (found != null) playVideo(found)
                            else Toast.makeText(this, R.string.tgtv_not_found, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            TgAuthState.CLOSED -> showMessage(getString(R.string.tgacc_closed))
        }
    }

    private var openDialog: AlertDialog? = null
    private var cacheCleaned = false

    private var qrImage: android.widget.ImageView? = null
    private var qrCancelled = false

    private fun qrBitmap(text: String, size: Int = 640): android.graphics.Bitmap {
        val m = com.google.zxing.qrcode.QRCodeWriter().encode(
            text, com.google.zxing.BarcodeFormat.QR_CODE, size, size,
            mapOf(com.google.zxing.EncodeHintType.MARGIN to 2)
        )
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (m.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        return android.graphics.Bitmap.createBitmap(px, size, size, android.graphics.Bitmap.Config.ARGB_8888)
    }

    /** Inicio de sesión con código QR: se escanea con Telegram en otro móvil (Ajustes → Dispositivos → Añadir dispositivo). El QR se renueva solo. */
    private fun showQrDialog(b: TgAccountBackend) {
        if (qrCancelled) return
        val link = b.qrLink() ?: return
        val bmp = try { qrBitmap(link) } catch (e: Exception) { null } ?: return
        val shown = qrImage
        if (shown != null && openDialog?.isShowing == true) { shown.setImageBitmap(bmp); return }
        openDialog?.dismiss()
        val density = resources.displayMetrics.density
        val img = android.widget.ImageView(this).apply {
            setImageBitmap(bmp)
            setBackgroundColor(0xFFFFFFFF.toInt())
            setPadding((8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt())
        }
        qrImage = img
        val txt = TextView(this).apply {
            text = getString(R.string.tgacc_qr_help)
            textSize = 15f
            gravity = android.view.Gravity.CENTER
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        val side = minOf((resources.displayMetrics.widthPixels * 0.6f).toInt(), (resources.displayMetrics.heightPixels * 0.5f).toInt(), (320 * density).toInt())
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            val pad = (20 * density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(img, LinearLayout.LayoutParams(side, side))
            addView(txt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        openDialog = AlertDialog.Builder(this)
            .setTitle(R.string.tgacc_qr_title)
            .setView(box)
            .setPositiveButton(R.string.tgacc_qr_open) { _, _ ->
                // En el mismo móvil no se puede escanear: se abre el enlace en la app de Telegram, que pide confirmar.
                val l = b.qrLink()
                try { if (l != null) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(l))) }
                catch (e: Exception) { Toast.makeText(this, R.string.tgacc_qr_noapp, Toast.LENGTH_LONG).show() }
            }
            .setNeutralButton(R.string.tgacc_qr_phone) { _, _ -> qrCancelled = true; state = TgAuthState.WAIT_PHONE; promptForState() }
            .setNegativeButton(android.R.string.cancel) { _, _ -> qrCancelled = true }
            .setOnCancelListener { qrCancelled = true }
            .show()
    }

    private fun askText(titleRes: Int, hintRes: Int, inputType: Int, qrButton: Boolean = false, onOk: (String) -> Unit) {
        openDialog?.dismiss()
        val input = EditText(this).apply {
            hint = getString(hintRes)
            this.inputType = inputType
            setSingleLine(true)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        openDialog = AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val text = input.text.toString()
                if (text.isNotBlank()) onOk(text)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .apply { if (qrButton) setNeutralButton(R.string.tgacc_qr_use) { _, _ -> qrCancelled = false; backend?.requestQr() } }
            .show()
    }

    private fun showApiDialog() {
        val idInput = EditText(this).apply {
            hint = "api_id"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            val current = TelegramAccountPrefs.apiId(this@TelegramAccountActivity)
            if (current != 0) setText(current.toString())
        }
        val hashInput = EditText(this).apply {
            hint = "api_hash"
            setSingleLine(true)
            setText(TelegramAccountPrefs.apiHash(this@TelegramAccountActivity))
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(idInput, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(hashInput, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.tgacc_api_title)
            .setMessage(R.string.tgacc_api_help)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val id = idInput.text.toString().trim().toIntOrNull() ?: 0
                val hash = hashInput.text.toString().trim()
                if (id != 0 && hash.isNotEmpty()) {
                    TelegramAccountPrefs.setApi(this, id, hash)
                    Toast.makeText(this, R.string.tgacc_api_saved, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_telegram_account, menu)
        menuRef = menu
        val item = menu.findItem(R.id.action_tgacc_search)
        searchItem = item
        val sv = item?.actionView as? SearchView
        searchView = sv
        sv?.maxWidth = Int.MAX_VALUE
        sv?.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                searchQuery = query.orEmpty().trim()
                binding.root.removeCallbacks(searchDebounce)
                runSearchNow()
                sv.clearFocus()
                return true
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                searchQuery = newText.orEmpty().trim()
                if (searching) {
                    binding.root.removeCallbacks(searchDebounce)
                    binding.root.postDelayed(searchDebounce, if (searchMode != SM_MSGS && currentChat == null) 400L else 700L)
                }
                return true
            }
        })
        item?.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem): Boolean {
                if (state != TgAuthState.READY) return false
                searching = true
                enterSearchUi()
                return true
            }

            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                if (suppressExit) return true
                searching = false
                exitSearchUi()
                return true
            }
        })
        return true
    }

    /** Muestra/oculta los botones del menú sin reconstruirlo (reconstruirlo cerraría la búsqueda). */
    private fun updateMenuItems() {
        menuRef?.let { onPrepareOptionsMenu(it) }
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val chat = currentChat
        val inChat = chat != null && !searching
        menu.findItem(R.id.action_tgacc_refresh)?.isVisible = !searching && state == TgAuthState.READY
        menu.findItem(R.id.action_tgacc_account)?.isVisible = !TelegramAccountPrefs.hasBuiltInApi() || state == TgAuthState.READY
        menu.findItem(R.id.action_tgacc_home)?.isVisible = !searching
        menu.findItem(R.id.action_tgacc_searchview)?.let {
            it.isVisible = searching && !searchInLib
            it.title = getString(if (searchCovers) R.string.tgacc_view_files else R.string.tgacc_view_covers)
        }
        menu.findItem(R.id.action_tgacc_view)?.let {
            it.isVisible = inChat && !showingTopics
            it.title = getString(if (mediaMode) R.string.tgacc_view_all else R.string.tgacc_view_media)
        }
        val onLib = chat == null && !searching && chatFilter == LIB_TAB && state == TgAuthState.READY
        menu.findItem(R.id.action_tglib_scan)?.isVisible = onLib
        menu.findItem(R.id.action_tglib_sources)?.isVisible = onLib
        menu.findItem(R.id.action_tglib_filter)?.isVisible = state == TgAuthState.READY &&
            (onLib || (inChat && mediaMode && !showingTopics) || searching)
        menu.findItem(R.id.action_tglib_dups)?.isVisible = onLib
        menu.findItem(R.id.action_tglib_wish)?.isVisible = onLib
        menu.findItem(R.id.action_tgacc_fav)?.isVisible = inChat
        menu.findItem(R.id.action_tgacc_select)?.isVisible = inChat && !showingTopics && selectionMode == null
        menu.findItem(R.id.action_tgacc_cmds)?.isVisible = inChat && chat?.kind == "bot"
        menu.findItem(R.id.action_tgacc_kbd)?.isVisible = inChat && chat?.kind == "bot"
        menu.findItem(R.id.action_tgacc_live)?.isVisible = inChat && chat?.live == true
        menu.findItem(R.id.action_tgacc_watch)?.isVisible = inChat && (chat?.live == true || chat?.kind == "channel" || chat?.kind == "group" || chat?.kind == "forum")
        menu.findItem(R.id.action_tgacc_read)?.isVisible = inChat && !showingTopics
        menu.findItem(R.id.action_tgacc_leave)?.isVisible = inChat && (chat?.kind == "channel" || chat?.kind == "group" || chat?.kind == "forum")
        menu.findItem(R.id.action_tgacc_join)?.isVisible = inChat && (chat?.kind == "channel" || chat?.kind == "group" || chat?.kind == "forum")
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> {
                goBack()
                return true
            }
            R.id.action_tglib_scan -> {
                libScan()
                return true
            }
            R.id.action_tglib_sources -> {
                showLibSources()
                return true
            }
            R.id.action_tglib_filter -> {
                showFilterDialog()
                return true
            }
            R.id.action_tglib_dups -> {
                showDuplicates()
                return true
            }
            R.id.action_tglib_wish -> {
                showWishlist()
                return true
            }
            R.id.action_tgacc_select -> {
                startSelection()
                return true
            }
            R.id.action_tgacc_view -> {
                mediaMode = !mediaMode
                autoLoads = 0
                invalidateOptionsMenu()
                if (currentChat != null && !showingTopics && !searching) renderMessages()
                return true
            }
            R.id.action_tgacc_searchview -> {
                searchCovers = !searchCovers
                invalidateOptionsMenu()
                renderSearch()
                return true
            }
            R.id.action_tgacc_home -> {
                // A la pantalla principal de la app de una vez, cierre lo que cierre por el camino.
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                return true
            }
            R.id.action_tgacc_refresh -> {
                Toast.makeText(this, R.string.tgacc_refreshing, Toast.LENGTH_SHORT).show()
                refreshNow()
                return true
            }
            R.id.action_tgacc_fav -> {
                currentChat?.let {
                    val nowFav = TelegramAccountPrefs.toggleFavorite(this, it.id, it)
                    Toast.makeText(this, if (nowFav) R.string.tgacc_fav_added else R.string.tgacc_fav_removed, Toast.LENGTH_SHORT).show()
                }
                return true
            }
            R.id.action_tgacc_cmds -> {
                showBotCommands()
                return true
            }
            R.id.action_tgacc_kbd -> {
                showBotKeyboard()
                return true
            }
            R.id.action_tgacc_join -> {
                val chat = currentChat ?: return true
                backend?.joinChat(chat.id) { ok ->
                    runOnUiThread {
                        Toast.makeText(this, if (ok) R.string.tgacc_joined else R.string.tgacc_join_error, Toast.LENGTH_SHORT).show()
                    }
                }
                return true
            }
            R.id.action_tgacc_watch -> {
                currentChat?.let {
                    startActivity(Intent(this, LiveActivity::class.java).putExtra("chatId", it.id).putExtra("title", it.title))
                }
                return true
            }
            R.id.action_tgacc_live -> {
                currentChat?.let { openLiveInTelegram(it) }
                return true
            }
            R.id.action_tgacc_read -> {
                val chat = currentChat ?: return true
                backend?.markRead(chat.id) { ok ->
                    runOnUiThread { Toast.makeText(this, if (ok) R.string.tgacc_marked_read else R.string.tgacc_action_error, Toast.LENGTH_SHORT).show() }
                }
                return true
            }
            R.id.action_tgacc_leave -> {
                val chat = currentChat ?: return true
                AlertDialog.Builder(this)
                    .setMessage(getString(R.string.tgacc_leave_confirm, chat.title))
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        backend?.leaveChat(chat.id) { ok ->
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                Toast.makeText(this, if (ok) R.string.tgacc_left else R.string.tgacc_action_error, Toast.LENGTH_SHORT).show()
                                if (ok) closeChat()
                            }
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                return true
            }
            R.id.action_tgacc_account -> {
                // Credenciales API: solo si la app no las lleva ya incluidas. Cerrar sesión: solo con sesión iniciada.
                // Cerrar sesión sale de ESA cuenta de Telegram; las credenciales API no se tocan (se vuelve a entrar con el teléfono).
                val labels = ArrayList<String>()
                val acts = ArrayList<() -> Unit>()
                if (!TelegramAccountPrefs.hasBuiltInApi()) { labels.add(getString(R.string.tgacc_menu_api)); acts.add { showApiDialog() } }
                if (state == TgAuthState.READY) {
                    labels.add(getString(R.string.tgacc_menu_logout))
                    acts.add {
                        AlertDialog.Builder(this)
                            .setMessage(R.string.tgacc_logout_confirm)
                            .setPositiveButton(android.R.string.ok) { _, _ -> backend?.logOut() }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                }
                if (acts.size == 1) acts[0]()
                else if (acts.size > 1) AlertDialog.Builder(this)
                    .setTitle(R.string.tgacc_menu_account)
                    .setItems(labels.toTypedArray()) { _, i -> acts[i]() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                return true
            }
        }
        return super.onOptionsItemSelected(item)
    }

    // -----------------------------------------------------------------
    // Chats y mensajes
    // -----------------------------------------------------------------

    private fun loadChatList() {
        backend?.loadChats { list ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val favs = TelegramAccountPrefs.favoriteChats(this)
                val have = list.map { it.id }.toHashSet()
                val info = TelegramAccountPrefs.favoriteChatInfo(this)
                // Favoritos que Telegram no ha traído en la lista: se muestran con la ficha guardada y se piden aparte.
                val extra = favs.filter { it !in have }.mapNotNull { info[it] }
                for (c in list) if (c.id in favs) TelegramAccountPrefs.saveChatInfo(this, c)
                chats = list + extra
                for (id in favs) {
                    if (id in have) continue
                    backend?.loadChat(id) { c ->
                        if (c == null) return@loadChat
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            TelegramAccountPrefs.saveChatInfo(this, c)
                            chats = chats.filter { it.id != c.id } + c
                            if (!searching && currentChat == null) renderChats()
                        }
                    }
                }
                if (searching || currentChat != null) return@runOnUiThread
                renderChats()
            }
        }
    }

    private fun kindLabel(kind: String) = when (kind) {
        "channel" -> getString(R.string.tgacc_kind_channel)
        "group" -> getString(R.string.tgacc_kind_group)
        "forum" -> getString(R.string.tgacc_kind_forum)
        "bot" -> getString(R.string.tgacc_kind_bot)
        else -> getString(R.string.tgacc_kind_private)
    }

    private fun updateBack() {
        backCallback.isEnabled = selectionMode != null || searching || currentChat != null || (chatFilter == VIDEO_TAB && videoFolder != null) ||
            (chatFilter == FOLDER_TAB && openFolder != null)
    }

    private fun goBack() {
        if (searching) {
            searchItem?.collapseActionView()
        } else if (navStack.isNotEmpty()) {
            val e = navStack.removeAt(navStack.size - 1)
            openChat(e.chat, e.anchor, keepStack = true)
            val t = e.topic
            if (t != null) openTopic(e.chat, t)
        } else if (currentTopic != null) {
            currentChat?.let { showTopics(it) }
        } else if (currentChat != null) {
            closeChat()
        } else if (chatFilter == VIDEO_TAB && videoFolder != null) {
            videoFolder = null
            renderChats()
        } else if (chatFilter == FOLDER_TAB && openFolder != null) {
            openFolder = null
            folderChats = emptyList()
            renderChats()
        } else {
            finish()
        }
    }

    private fun setupTabs() {
        val labels = listOf(
            R.string.tgacc_tab_fav, R.string.tgacc_tab_all, R.string.tgacc_tab_channels,
            R.string.tgacc_tab_groups, R.string.tgacc_tab_forums, R.string.tgacc_tab_bots, R.string.tgacc_tab_people,
            R.string.tgvid_tab, R.string.tgacc_tab_folders, R.string.tglib_tab
        )
        if (TelegramAccountPrefs.favoriteChats(this).isNotEmpty()) chatFilter = 0
        for ((i, res) in labels.withIndex()) {
            binding.tgTabs.addTab(binding.tgTabs.newTab().setText(res), i == chatFilter)
        }
        binding.tgTabs.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab) {
                if (chatFilter != tab.position) {
                    chatFilter = tab.position
                    videoFolder = null
                    openFolder = null
                    folderChats = emptyList()
                    if (tab.position == FOLDER_TAB) refreshFolders()
                    if (currentChat == null && !searching) renderChats()
                }
            }

            override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab) {}
            override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab) {}
        })
    }

    private fun scheduleReload(delayMs: Long) {
        binding.root.removeCallbacks(reloadRunnable)
        binding.root.postDelayed(reloadRunnable, delayMs)
    }

    private fun renderChats() {
        if (chatFilter != VIDEO_TAB && chatFilter != LIB_TAB) { useList(); setFilterRowsVisible(false) }
        title = rootTitle()
        searchResults = null
        binding.inputBar.visibility = View.GONE
        binding.tgTabs.visibility = View.VISIBLE
        hideSearchTabs()
        updateBack()
        invalidateOptionsMenu()
        if (chatFilter == VIDEO_TAB) {
            setFilterRowsVisible(false)
            renderVideoFavs()
            return
        }
        if (chatFilter == LIB_TAB) {
            renderLibrary()
            return
        }
        if (chatFilter == FOLDER_TAB && openFolder == null) {
            renderFolders()
            return
        }
        if (chatFilter == FOLDER_TAB) title = openFolder?.name ?: rootTitle()
        val favs = TelegramAccountPrefs.favoriteChats(this)
        val df = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        val source = if (chatFilter == FOLDER_TAB) folderChats else chats
        val shown0 = source.filter { chat ->
            when (chatFilter) {
                0 -> chat.id in favs
                2 -> chat.kind == "channel"
                3 -> chat.kind == "group"
                4 -> chat.kind == "forum"
                5 -> chat.kind == "bot"
                6 -> chat.kind == "private"
                else -> true
            }
        }
        val favIndex = if (chatFilter == 0) TelegramAccountPrefs.favoriteOrder(this).withIndex().associate { it.value to it.index } else emptyMap()
        val shown = if (chatFilter == 0) shown0.sortedBy { favIndex[it.id] ?: Int.MAX_VALUE } else shown0
        val rows = shown.map { chat ->
            val sub = (if (chat.live) getString(R.string.tgacc_live_badge) + " · " else "") + kindLabel(chat.kind) +
                (if (chat.unread > 0) " · " + getString(R.string.tgacc_unread, chat.unread) else "") +
                (if (chat.lastDate > 0) " · " + df.format(Date(chat.lastDate * 1000L)) else "")
            Row(chat.title, sub, chat.id in favs, {
                val nowFav = TelegramAccountPrefs.toggleFavorite(this, chat.id, chat)
                Toast.makeText(this, if (nowFav) R.string.tgacc_fav_added else R.string.tgacc_fav_removed, Toast.LENGTH_SHORT).show()
                renderChats()
            }, onLong = if (chatFilter == 0) ({ showFavMenu(chat, shown.map { it.id }) }) else null,
                thumbFileId = chat.photoId, circle = true) { openChat(chat) }
        }
        adapter.submit(rows)
        // Al volver de un chat (o mover un favorito) el foco vuelve a esa misma fila, no a la lupa de arriba.
        val back = if (System.currentTimeMillis() < returnUntil) returnToChatId else 0L
        val backIdx = if (back != 0L) shown.indexOfFirst { it.id == back } else -1
        if (backIdx >= 0) {
            focusRowAt(backIdx)
        } else {
            focusItemIfTv()
        }
        binding.emptyView.text = getString(
            when {
                chatFilter == FOLDER_TAB && folderLoading -> R.string.tgacc_loading
                chatFilter == 0 -> R.string.tgacc_no_favs
                else -> R.string.tgacc_no_chats
            }
        )
        binding.emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    /** Lleva el foco a una fila, reintentando hasta que la lista esté pintada (si no, el mando salta a la lupa). */
    private fun focusRowAt(idx: Int, tries: Int = 0) {
        val rv = binding.recyclerView
        rv.scrollToPosition(idx)
        rv.postDelayed({
            val h = rv.findViewHolderForAdapterPosition(idx)
            if (h != null) h.itemView.requestFocus() else if (tries < 6) focusRowAt(idx, tries + 1)
        }, if (tries == 0) 40L else 120L)
    }

    /** Mover un favorito (pulsación larga): arriba, abajo, al principio o al final. */
    private fun showFavMenu(chat: TgChat, order: List<Long>) {
        val i = order.indexOf(chat.id)
        if (i < 0) return
        val labels = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        if (i > 0) {
            labels.add(getString(R.string.tgacc_fav_up)); acts.add { moveFavorite(order, i, i - 1, chat.id) }
            labels.add(getString(R.string.tgacc_fav_top)); acts.add { moveFavorite(order, i, 0, chat.id) }
        }
        if (i < order.size - 1) {
            labels.add(getString(R.string.tgacc_fav_down)); acts.add { moveFavorite(order, i, i + 1, chat.id) }
            labels.add(getString(R.string.tgacc_fav_bottom)); acts.add { moveFavorite(order, i, order.size - 1, chat.id) }
        }
        labels.add(getString(R.string.tgacc_fav_remove))
        acts.add {
            TelegramAccountPrefs.toggleFavorite(this, chat.id, chat)
            Toast.makeText(this, R.string.tgacc_fav_removed, Toast.LENGTH_SHORT).show()
            renderChats()
        }
        AlertDialog.Builder(this).setTitle(chat.title).setItems(labels.toTypedArray()) { _, w -> acts[w]() }.show()
    }

    private fun moveFavorite(order: List<Long>, from: Int, to: Int, id: Long) {
        val l = order.toMutableList()
        val x = l.removeAt(from)
        l.add(to, x)
        TelegramAccountPrefs.setFavoriteOrder(this, l)
        returnToChatId = id
        returnUntil = System.currentTimeMillis() + 3000
        renderChats()
    }

    // ---- Carpetas de Telegram (las compartidas, primero) ----

    private fun refreshFolders() {
        backend?.loadFolders { list ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                tgFolders = list
                if (currentChat == null && !searching && chatFilter == FOLDER_TAB && openFolder == null) renderChats()
            }
        }
    }

    private fun renderFolders() {
        val rows = tgFolders.sortedByDescending { it.shared }.map { f ->
            Row(f.name, getString(if (f.shared) R.string.tgacc_folder_shared else R.string.tgacc_folder_own), circle = true) { openTgFolder(f) }
        }
        adapter.submit(rows)
        binding.emptyView.text = getString(R.string.tgacc_no_folders)
        binding.emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        focusItemIfTv()
    }

    private fun openTgFolder(f: TgFolder) {
        openFolder = f
        folderChats = emptyList()
        folderLoading = true
        renderChats()
        backend?.loadFolderChats(f.id) { list ->
            runOnUiThread {
                if (isFinishing || isDestroyed || openFolder?.id != f.id) return@runOnUiThread
                folderChats = list
                folderLoading = false
                if (currentChat == null && !searching && chatFilter == FOLDER_TAB) renderChats()
            }
        }
    }

    private fun openChat(chat: TgChat, messageId: Long = 0L, startParam: String = "", keepStack: Boolean = false) {
        if (!keepStack) navStack.clear()
        if (searching) {
            suppressExit = true
            searchItem?.collapseActionView()
            suppressExit = false
            searching = false
        }
        hideSearchTabs()
        currentChat = chat
        currentTopic = null
        showingTopics = false
        messages.clear()
        lastBatchFull = false
        scrollToEnd = messageId == 0L
        mediaMode = chat.kind == "channel" || chat.kind == "group" || chat.kind == "forum"
        autoLoads = 0
        jumpTarget = messageId
        initialFrom = messageId
        setReply(null)
        kbHidden = false
        updateKeyboard()
        title = chat.title
        searchResults = null
        if (startParam.isNotEmpty()) binding.tgInput.setText("/start $startParam")
        updateBack()
        invalidateOptionsMenu()
        if (chat.kind == "forum") {
            showTopics(chat)
            return
        }
        binding.inputBar.visibility = View.VISIBLE
        binding.tgTabs.visibility = View.GONE
        adapter.submit(emptyList())
        binding.emptyView.text = getString(R.string.tg_loading)
        binding.emptyView.visibility = View.VISIBLE
        loadMore()
        refreshLive()
    }

    /** Lista de temas de un supergrupo con temas (foro). */
    private fun showTopics(chat: TgChat) {
        useList()
        currentTopic = null
        showingTopics = true
        title = chat.title
        binding.inputBar.visibility = View.GONE
        binding.tgTabs.visibility = View.GONE
        hideSearchTabs()
        updateBack()
        invalidateOptionsMenu()
        adapter.submit(emptyList())
        binding.emptyView.text = getString(R.string.tg_loading)
        binding.emptyView.visibility = View.VISIBLE
        backend?.loadTopics(chat.id) { list ->
            runOnUiThread {
                if (isFinishing || isDestroyed || currentChat?.id != chat.id || !showingTopics || searching) return@runOnUiThread
                val df = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                val rows = list.sortedByDescending { it.lastDate }.map { t ->
                    val sub = (if (t.unread > 0) getString(R.string.tgacc_unread, t.unread) + " · " else "") +
                        (if (t.lastDate > 0) df.format(Date(t.lastDate * 1000L)) else "")
                    Row("💬 " + t.name, sub) { openTopic(chat, t) }
                }
                adapter.submit(rows)
                focusItemIfTv()
                binding.emptyView.text = getString(R.string.tgacc_topics_empty)
                binding.emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun openTopic(chat: TgChat, topic: TgTopic) {
        currentTopic = topic
        showingTopics = false
        messages.clear()
        lastBatchFull = false
        scrollToEnd = true
        initialFrom = 0L
        jumpTarget = 0L
        autoLoads = 0
        setReply(null)
        title = chat.title + " › " + topic.name
        binding.inputBar.visibility = View.VISIBLE
        updateBack()
        invalidateOptionsMenu()
        adapter.submit(emptyList())
        binding.emptyView.text = getString(R.string.tg_loading)
        binding.emptyView.visibility = View.VISIBLE
        loadMore()
    }

    /** Id del primer mensaje visible, para volver justo ahí después de saltar a otro chat. */
    private fun currentAnchor(): Long {
        val lm = binding.recyclerView.layoutManager as? LinearLayoutManager ?: return 0L
        val pos = lm.findFirstVisibleItemPosition()
        if (pos < 0) return 0L
        if (mediaMode) return mediaAdapter.messageIdAt(pos)
        val idx = pos - (if (lastBatchFull) 1 else 0)
        val list = messages.reversed()
        return list.getOrNull(idx)?.messageId ?: 0L
    }

    /** Aviso rojo «Directo en vivo · Unirme» arriba del chat, como en Telegram. */
    private fun updateLiveBanner() {
        val chat = currentChat
        val show = chat != null && !searching && chat.live
        val wasVisible = binding.tgLiveBanner.visibility == View.VISIBLE
        binding.tgLiveBanner.visibility = if (show) View.VISIBLE else View.GONE
        // En TV (mando) el foco va directo al aviso para poder unirse con OK.
        if (show && !wasVisible) binding.tgLiveBanner.post { binding.tgLiveBanner.requestFocus() }
        if (show) {
            binding.tgLiveBanner.setOnClickListener {
                currentChat?.let {
                    startActivity(Intent(this, LiveActivity::class.java).putExtra("chatId", it.id).putExtra("title", it.title))
                }
            }
        }
    }

    /** Vuelve a consultar si el chat abierto tiene un directo activo. */
    private fun refreshLive() {
        val chat = currentChat ?: return
        backend?.loadChat(chat.id) { c ->
            runOnUiThread {
                val cur = currentChat
                if (c != null && cur != null && cur.id == chat.id && c.live != cur.live) {
                    currentChat = cur.copy(live = c.live)
                    updateLiveBanner()
                    invalidateOptionsMenu()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Tras un rato sin usar Telegram la conexión de TDLib puede haberse quedado dormida: se despierta.
        backend?.refreshConnection(true)
        refreshLive()
        // Al volver del reproductor: repinta las marcas de «visto» si cambiaron.
        if (TgWatched.version != seenVersion || TgResume.version != resumeVersion) {
            seenVersion = TgWatched.version
            resumeVersion = TgResume.version
            if (state == TgAuthState.READY && !searching) {
                if (currentChat == null && chatFilter == LIB_TAB) renderLibrary()
                else if (currentChat != null && mediaMode && !showingTopics) renderMedia(auto = false)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (isFinishing) backend?.refreshConnection(false)
    }

    private fun closeChat() {
        navStack.clear()
        returnToChatId = currentChat?.id ?: 0L
        returnUntil = System.currentTimeMillis() + 4000
        currentChat = null
        updateLiveBanner()
        currentTopic = null
        showingTopics = false
        binding.root.removeCallbacks(reloadRunnable)
        renderChats()
        loadChatList()
    }

    private fun loadMore() {
        val chat = currentChat ?: return
        val topic = currentTopic
        val firstLoad = messages.isEmpty()
        val from = messages.lastOrNull()?.messageId ?: initialFrom
        val offset = if (firstLoad && initialFrom != 0L) -20 else 0
        val onBatch: (List<TgMessage>) -> Unit = { batch ->
            runOnUiThread {
                if (!(isFinishing || isDestroyed || currentChat?.id != chat.id || currentTopic?.id != topic?.id)) {
                    if (!firstLoad) pendingScroll = batch.size
                    initialFrom = 0L
                    messages.addAll(batch)
                    lastBatchFull = batch.size >= 5
                    if (!searching) renderMessages()
                }
            }
        }
        if (topic != null) {
            backend?.loadTopicHistory(chat.id, chat.title, topic.id, from, onBatch)
        } else {
            backend?.loadHistory(chat.id, chat.title, from, offset, onBatch)
        }
    }

    private fun renderMessages() {
        binding.inputBar.visibility = View.VISIBLE
        updateKeyboard()
        hideSearchTabs()
        updateBack()
        if (mediaMode) {
            renderMedia()
            return
        }
        useChat()
        updateFilterRow()
        // Como en Telegram: lo más antiguo arriba y lo más nuevo abajo.
        val ordered = messages.reversed()
        keepFocus { chatAdapter.submit(ordered, lastBatchFull) }
        binding.emptyView.text = getString(R.string.tg_empty_chat)
        binding.emptyView.visibility = if (ordered.isEmpty() && !lastBatchFull) View.VISIBLE else View.GONE
        val last = ordered.size + (if (lastBatchFull) 1 else 0) - 1
        val jump = jumpTarget
        if (jump != 0L && last >= 0) {
            val idx = messages.reversed().indexOfFirst { it.messageId == jump }
            val target = if (idx >= 0) idx + (if (lastBatchFull) 1 else 0) else last
            binding.recyclerView.post { binding.recyclerView.scrollToPosition(target) }
            jumpTarget = 0L
            scrollToEnd = false
        } else if (scrollToEnd && last >= 0) {
            binding.recyclerView.post { binding.recyclerView.scrollToPosition(last) }
        } else if (pendingScroll > 0 && last >= 0) {
            val target = pendingScroll.coerceAtMost(last)
            binding.recyclerView.post { binding.recyclerView.scrollToPosition(target) }
        }
        scrollToEnd = false
        pendingScroll = -1
        focusItemIfTv(last = true)
    }

    private val reNumPrefix = Regex("^\\s*\\d{1,5}\\s*[-.)]\\s*")
    private val reExtSuffix = Regex("(?i)[\\s.-]+(mkv|mp4|avi|mov|m4v|webm|ts|jpg|jpeg|png|webp)\\s*$")
    private val reUrlSuffix = Regex("(?i)\\s*\\burl\\s*=\\s*\\d+\\s*$")
    private val reImgNumber = Regex("""(?im)^\s*url\s*=\s*(\d{1,6})\s*$""")
    private val reVidNumber = Regex("""(?m)^\s*(\d{1,6})\s*[-–.)]""")
    private val reYearOpen = Regex("\\(((?:19|20)\\d{2})[^)]*$")

    /** "253-Peli (2025-mkv" y "Peli (2025-" -> "Peli (2025)": el mismo nombre para el vídeo y su imagen. */
    private val reSpaces = Regex("\\s+")
    /** Etiquetas entre corchetes de bots y subidas: [513.4MB] [1080P] [spa] [BDRip…]; no se tocan títulos como «[REC]». */
    private val reTagBracket = Regex("(?i)\\[\\s*(?:\\d+(?:[.,]\\d+)?\\s*[KMGT]i?B|\\d{3,4}p|4k|uhd|hd\\w*|spa\\w*|esp\\w*|lat\\w*|cast\\w*|dual|vose|sub\\w*|ing\\w*|eng\\w*|bdrip|webrip|web-?dl|dvdrip|brrip)[^\\]]*\\]")
    /** Calidad al principio del nombre: «1080p - El vecino». */
    private val reLeadQuality = Regex("(?i)^(?:[\\s\\-_.|:]*\\b(?:\\d{3,4}p|4k|uhd|hd|dual|mkv|mp4)\\b)+[\\s\\-_.|:]*")
    private val reEmoji = Regex("[\\p{So}\\p{Sk}\\u200D\\uFE0F\\u20E3]")

    private val reSizeParen = Regex("(?i)\\(\\s*\\d+(?:[.,]\\d+)?\\s*(?:[KMGT]i?B|bytes?)\\s*\\)")
    private val reExtAny = Regex("(?i)\\.(mkv|mp4|avi|mov|m4v|webm|ts|mpe?g|wmv|flv)\\b")
    private val reHyphenYear = Regex("(?<=\\p{L})[-_.]((?:19|20)\\d{2})\\b")

    private fun cleanName(raw: String): String {
        var t = MovieInfo.stripGenres(raw.replace(reEmoji, " ").replace(reTagBracket, " ").replace(reEmptyBr, " ").replace(reSizeParen, " ").replace(reExtAny, " "))
            .replace(reSpaces, " ").trim()
        t = t.replace(reLeadQuality, "")
        // «Sabrina_y_sus_amores-1995»: sin espacios es un nombre de archivo, no un título.
        if (!t.contains(' ')) t = t.replace('_', ' ').replace('.', ' ')
        t = t.replace(reHyphenYear, " ($1)").replace(reNumPrefix, "")
        t = t.replace(reUrlSuffix, "")
        t = t.replace(reExtSuffix, "")
        t = t.replace(reYearOpen) { "(" + it.groupValues[1] + ")" }
        return t.trim(' ', '-', '_', '.')
    }

    // Sin \b: con «Serie_S01E02_Título» el guion bajo cuenta como letra y no habría límite.
    private val reEpisode = Regex("(?i)(?<![\\p{L}\\d])S(\\d{1,2})\\s*E(\\d{1,3})(?!\\d)|(?<![\\p{L}\\d])(\\d{1,2})\\s*[x×]\\s*(\\d{1,3})(?!\\d)|(?<![\\p{L}\\d])T(?:emporada)?\\s*(\\d{1,2})\\s*[ .-]*(?:E|Cap(?:itulo|ítulo)?\\.?)\\s*(\\d{1,3})(?!\\d)")
    /** «Temporada 2» / «Season 2» y «Cap.205» / «Episodio 5» por separado (p. ej. «Serie - Temporada 2 [Cap.205]»). */
    private val reSeasonWord = Regex("(?i)(?<![\\p{L}\\d])(?:temporada|temp\\.?|season)\\s*(\\d{1,2})(?!\\d)")
    private val reCapWord = Regex("(?i)(?<![\\p{L}\\d])(?:cap(?:[ií]tulo)?|ep(?:isodio|isode)?)\\.?\\s*(\\d{1,3})(?!\\d)")
    private val reYearWord = Regex("\\b(?:19|20)\\d{2}\\b")

    /** Capítulo de una serie: temporada, número y nombre de la serie ("Serie 1x02", "Serie S01E02", "Serie T1 E02"). */
    private class EpInfo(val season: Int, val episode: Int, val series: String)

    private fun parseEpisode(raw: String): EpInfo? {
        val t = raw.trim().replace(reNumPrefix, "").replace(reExtSuffix, "")
        val seps = charArrayOf(' ', '-', '_', '.', ':', '|')
        val m = reEpisode.find(t)
        if (m != null) {
            val g = m.groupValues
            val season = (g[1].ifEmpty { g[3].ifEmpty { g[5] } }).toIntOrNull() ?: return null
            val episode = (g[2].ifEmpty { g[4].ifEmpty { g[6] } }).toIntOrNull() ?: return null
            var series = t.substring(0, m.range.first).trim(*seps)
            if (series.length < 2) series = t.substring(m.range.last + 1).trim(*seps)
            series = cleanName(series)
            if (series.length < 2) return null
            return EpInfo(season, episode, series)
        }
        val sw = reSeasonWord.find(t)
        val cw = reCapWord.find(t)
        if (sw == null && cw == null) return null
        var season = sw?.groupValues?.get(1)?.toIntOrNull()
        var episode = 0
        if (cw != null) {
            val d = cw.groupValues[1]
            if (d.length == 3 && season == null) { season = d.substring(0, 1).toInt(); episode = d.substring(1).toInt() }
            else if (d.length == 3 && d.startsWith(season.toString())) episode = d.substring(season.toString().length).toInt()
            else episode = d.toIntOrNull() ?: 0
        }
        if (season == null) season = 1
        val cut = listOfNotNull(sw?.range?.first, cw?.range?.first).min()
        val series = cleanName(t.substring(0, cut).trim(*seps))
        if (series.length < 2) return null
        return EpInfo(season, episode, series)
    }

    private fun noYear(key: String) = key.replace(reYearWord, " ").replace(Regex("\\s+"), " ").trim()

    private fun nameKey(raw: String): String =
        java.text.Normalizer.normalize(cleanName(raw).lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9]+"), " ").trim()

    /** Claves de nombre de un título: completo, sin el paréntesis ("Serie (Original)" -> "Serie") y el nombre entre paréntesis ("Original"). */
    private fun nameVariants(title: String): List<String> {
        val out = LinkedHashSet<String>()
        out.add(nameKey(title))
        val noParen = title.replace(Regex("\\((?!\\s*(?:19|20)\\d{2})[^)]*\\)"), " ").trim()
        if (noParen != title) out.add(nameKey(noParen))
        Regex("\\((?!\\s*(?:19|20)\\d{2})([^)]{2,})\\)").findAll(title).forEach { out.add(nameKey(it.groupValues[1])) }
        return out.toList()
    }

    private fun isImageMsg(m: TgMessage) = m.kind == "photo" || (m.kind == "document" && (m.mime ?: "").startsWith("image/"))

    /** Un .m3u subido como documento suele llegar con tipo "audio/…": hay que mirarlo antes de darlo por audio/vídeo. */
    private fun isListMsg(m: TgMessage) = m.kind == "document" && looksLikePlaylist(m)

    /** Libro: un PDF o un EPUB enviado como archivo. */
    private fun isBookMsg(m: TgMessage): Boolean {
        if (m.kind != "document" || m.fileId == null) return false
        val name = (m.fileName ?: "").lowercase()
        val mime = (m.mime ?: "").lowercase()
        return name.endsWith(".pdf") || name.endsWith(".epub") || mime == "application/pdf" || mime == "application/epub+zip"
    }

    private fun bookTitle(m: TgMessage): String =
        (m.fileName ?: m.text.lineSequence().firstOrNull { it.isNotBlank() } ?: "Libro")
            .replace(Regex("(?i)\\.(pdf|epub)$"), "").replace('_', ' ').trim()

    private fun openBook(m: TgMessage) {
        download(m) { path ->
            startActivity(Intent(this, BookReaderActivity::class.java)
                .putExtra(BookReaderActivity.EXTRA_PATH, path)
                .putExtra(BookReaderActivity.EXTRA_TITLE, bookTitle(m))
                .putExtra(BookReaderActivity.EXTRA_KEY, "${m.chatId}_${m.messageId}"))
        }
    }

    private fun isVideoMsg(m: TgMessage) =
        !isListMsg(m) && (m.kind == "video" || m.kind == "linkvideo" || m.kind == "animation" || (m.kind == "document" && looksLikeMedia(m)))

    private fun isMovieFile(m: TgMessage): Boolean {
        if (m.kind == "animation") return false
        if (m.kind == "linkvideo") return true
        val mime = (m.mime ?: "").lowercase()
        val name = (m.fileName ?: "").lowercase()
        return m.kind == "video" || mime.startsWith("video/") ||
            listOf(".mp4", ".mkv", ".avi", ".mov", ".webm", ".ts", ".m4v").any { name.endsWith(it) }
    }

    /** Parte de un vídeo en RAR (nombre.part1.rar…) que no es ya un vídeo normal. */
    private fun isRarPart(m: TgMessage) =
        m.kind == "document" && m.size > 0 && m.fileId != null && RarVolumes.isRar(m.fileName) && !isListMsg(m)

    /** Paréntesis o corchetes vacíos que quedan al quitar etiquetas: «Serie 1x02 ( )», «Serie [ ]». */
    private val reEmptyBr = Regex("\\(\\s*\\)|\\[\\s*\\]")

    private val reRarNoise = Regex(
        "(?i)\\b(web\\s*dl|webrip|blu\\s*ray|brrip|bdrip|hdtv|dvdrip|remux|uhd|hdr10|hdr|dolby\\s*vision|dolby|atmos|" +
            "4k|2160p|1080p|720p|480p|x264|x265|h\\s*264|h\\s*265|hevc|aac|ac3|eac3|dts|ddp?\\d?|5\\s*1|7\\s*1|rar)\\b"
    )

    /** Título legible de un vídeo en RAR: nombre del archivo sin «.partN.rar», sin guiones bajos ni etiquetas de calidad (WEB-DL, 4K, HDR…). */
    private fun rarTitle(m: TgMessage): String {
        val base = RarVolumes.baseName(m.fileName.orEmpty()).replace('_', ' ').replace('.', ' ').replace('-', ' ')
        return base.replace(reRarNoise, " ").replace(reEmptyBr, " ").replace(Regex("[+]+"), " ").replace(Regex("\\s+"), " ").trim()
    }

    /** Primera línea con texto (sin enlaces) o, si no hay, el nombre del archivo. */
    private fun titleOf(m: TgMessage): String {
        manualMovieTitle(m)?.let { return it }
        return titleOfRaw(m)
    }

    private fun titleOfRaw(m: TgMessage): String =
        m.text.lineSequence().map { it.replace(reUrlInText, "").trim() }.firstOrNull { it.isNotEmpty() } ?: m.fileName.orEmpty()

    // ---- Series de bots que responden «por lotes»: escribes el nombre al bot y te manda todos los capítulos ----

    private var batchKey = ""
    private var batchMap: Map<Long, EpInfo> = emptyMap()

    /**
     * Cada mensaje tuyo (texto, sin comando) abre un lote que llega hasta tu siguiente mensaje: ahí van el «Enviando…»,
     * los capítulos y el «Envío completado». Los capítulos que solo traen «2x01» o «Temporada 1 Capítulo 181» (sin el
     * nombre de la serie) se asignan a la serie del lote: la que más se repite entre los capítulos con nombre o,
     * si ninguno lo trae, el nombre que escribiste al bot.
     */
    private fun batchOverrides(): Map<Long, EpInfo> {
        val key = "${messages.size}:${messages.firstOrNull()?.messageId}:${messages.lastOrNull()?.messageId}"
        if (key == batchKey) return batchMap
        val asc = messages.distinctBy { it.chatId to it.messageId }.sortedBy { it.messageId }
        val out = HashMap<Long, EpInfo>()
        var i = 0
        while (i < asc.size) {
            val q = asc[i]
            val isQuery = q.outgoing && q.fileId == null && q.text.isNotBlank() && !q.text.trim().startsWith("/") && parseMarker(q.text) == null
            if (!isQuery) { i++; continue }
            var j = i + 1
            val vids = ArrayList<TgMessage>()
            while (j < asc.size && !asc[j].outgoing) {
                if (isVideoMsg(asc[j])) vids.add(asc[j])
                j++
            }
            val named = vids.mapNotNull { parseEpisode(epText(it))?.series }
            val name = named.groupingBy { nameKey(it) }.eachCount().maxByOrNull { it.value }?.key
                ?.let { k -> named.first { nameKey(it) == k } }
                ?: cleanName(q.text.trim())
            if (name.length >= 2) {
                for (v in vids) {
                    if (parseEpisode(epText(v)) != null) continue
                    val m = reEpisode.find(epText(v)) ?: continue
                    val g = m.groupValues
                    val season = (g[1].ifEmpty { g[3].ifEmpty { g[5] } }).toIntOrNull() ?: continue
                    val episode = (g[2].ifEmpty { g[4].ifEmpty { g[6] } }).toIntOrNull() ?: continue
                    out[v.messageId] = EpInfo(season, episode, name)
                }
            }
            i = j
        }
        // Marcadores manuales: mandan sobre todo lo demás.
        var changed = false
        for (idx in asc.indices) {
            val mk0 = asc[idx]
            if (!mk0.outgoing || mk0.fileId != null) continue
            val mk = parseMarker(mk0.text) ?: continue
            val vids = ArrayList<TgMessage>()
            var steps = 0
            if (mk.back) {
                var j = idx - 1
                while (j >= 0 && vids.size < mk.count && steps < 400) {
                    val x = asc[j]
                    if (x.outgoing && x.fileId == null && parseMarker(x.text) != null) break
                    if (isVideoMsg(x)) vids.add(0, x)
                    j--; steps++
                }
            } else {
                var j = idx + 1
                while (j < asc.size && vids.size < mk.count && steps < 400) {
                    val x = asc[j]
                    if (x.outgoing && x.fileId == null && parseMarker(x.text) != null) break
                    if (isVideoMsg(x)) vids.add(x)
                    j++; steps++
                }
            }
            vids.forEachIndexed { k, v ->
                val sk = "${v.chatId}:${v.messageId}"
                val value: String
                if (mk.movie) {
                    value = "${mk.title}\t0\t0\tm"
                } else {
                    val em = reEpisode.find(epText(v))
                    val g = em?.groupValues
                    val season = g?.let { (it[1].ifEmpty { it[3].ifEmpty { it[5] } }).toIntOrNull() } ?: 1
                    val episode = g?.let { (it[2].ifEmpty { it[4].ifEmpty { it[6] } }).toIntOrNull() } ?: (k + 1)
                    value = "${mk.title}\t$season\t$episode\ts"
                    out[v.messageId] = EpInfo(season, episode, mk.title)
                }
                if (manualStore[sk] != value) { manualStore[sk] = value; changed = true }
            }
        }
        if (changed) saveManualStore()
        batchKey = key
        batchMap = out
        return out
    }

    // ---- Marcador manual: un mensaje tuyo que dice cómo coger los capítulos ----
    //   Serie (o Película)
    //   Nombre: 1992
    //   Año: 2024
    //   Capítulos: 6 atrás      (los 6 vídeos anteriores)   ·   Capítulos: 6 siguientes   (los 6 vídeos que van después; por defecto)

    private val reMkName = Regex("(?im)^\\s*(?:nombre|t[ií]tulo|name)\\s*[:=]\\s*(.+?)\\s*$")
    private val reMkYear = Regex("(?im)^\\s*(?:a[nñ]o|year)\\s*[:=]\\s*((?:19|20)\\d{2})")
    private val reMkCaps = Regex("(?im)^\\s*(?:cap[ií]tulos?|episodios?)\\s*[:=]\\s*(\\d{1,3})(.*)$")
    private val reMkBack = Regex("(?i)atr[aá]s|anteriores|antes|previos")
    private val reMkMovie = Regex("(?i)pel[ií]cula|movie")
    private val reMkSerie = Regex("(?i)\\bserie\\b")

    private class Marker(val title: String, val count: Int, val back: Boolean, val movie: Boolean)

    private fun parseMarker(text: String): Marker? {
        val name = reMkName.find(text)?.groupValues?.get(1)?.trim().orEmpty()
        if (name.length < 1) return null
        val caps = reMkCaps.find(text)
        val hasMovie = reMkMovie.containsMatchIn(text)
        val hasSerie = reMkSerie.containsMatchIn(text)
        if (caps == null && !hasMovie && !hasSerie) return null // sin «Capítulos» ni «Serie/Película» no es un marcador
        val count = caps?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val year = reMkYear.find(text)?.groupValues?.get(1).orEmpty()
        val movie = if (hasMovie && !hasSerie) true else if (hasSerie && !hasMovie) false else count <= 1
        val back = reMkBack.containsMatchIn(caps?.groupValues?.get(2).orEmpty())
        return Marker(if (year.isEmpty()) name else "$name ($year)", count.coerceIn(1, 300), back, movie)
    }

    /** Lo que dicen tus marcadores, guardado («chat:mensaje» -> «título\ttemporada\tcapítulo\ts|m»), para que también valga en la biblioteca. */
    private val manualStore: HashMap<String, String> by lazy {
        val map = HashMap<String, String>()
        try {
            val o = org.json.JSONObject(getSharedPreferences("tg_manual", MODE_PRIVATE).getString("map", "{}") ?: "{}")
            for (k in o.keys()) map[k] = o.getString(k)
        } catch (e: Exception) {
        }
        map
    }

    private fun saveManualStore() {
        try {
            if (manualStore.size > 4000) {
                val drop = manualStore.keys.take(manualStore.size - 4000)
                for (k in drop) manualStore.remove(k)
            }
            val o = org.json.JSONObject()
            for ((k, v) in manualStore) o.put(k, v)
            getSharedPreferences("tg_manual", MODE_PRIVATE).edit().putString("map", o.toString()).apply()
        } catch (e: Exception) {
        }
    }

    private fun manualEntry(m: TgMessage): List<String>? =
        if (manualStore.isEmpty()) null else manualStore["${m.chatId}:${m.messageId}"]?.split('\t')?.takeIf { it.size >= 4 }

    private fun manualMovieTitle(m: TgMessage): String? = manualEntry(m)?.takeIf { it[3] == "m" }?.get(0)

    private fun manualEp(m: TgMessage): EpInfo? {
        val e = manualEntry(m) ?: return null
        if (e[3] != "s") return null
        return EpInfo(e[1].toIntOrNull() ?: 1, e[2].toIntOrNull() ?: 0, e[0])
    }

    /** Capítulo de un mensaje: el que se lee en su texto o, si solo trae «2x01», el de la serie de su lote. */
    private fun epOf(m: TgMessage): EpInfo? = batchOverrides()[m.messageId] ?: manualEp(m) ?: parseEpisode(epText(m))

    /** Texto del que sale el capítulo: en un vídeo en RAR, el nombre del archivo sin «.part1.rar» y sin etiquetas. */
    private fun epText(m: TgMessage): String = if (isRarPart(m)) rarTitle(m) else titleOf(m)

    /** Galería: solo fotos, vídeos, listas (archivos y enlaces) y enlaces de Telegram, en miniaturas con su texto debajo. */
    private fun renderMedia(auto: Boolean = true) {
        useGrid()
        val df = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        val items = ArrayList<MediaItem>()
        val seenLinks = HashSet<String>()
        val source = withLinkVideos(messages)
        // Imagen y vídeo con el mismo nombre: la imagen es la miniatura del vídeo y no se repite aparte.
        val imageByName = HashMap<String, TgMessage>()
        for (m in source) {
            if (!isImageMsg(m)) continue
            for (k in nameVariants(titleOf(m))) if (k.length >= 2) imageByName.putIfAbsent(k, m)
        }
        // Varias versiones del mismo vídeo (mismo nombre) o todos los capítulos de una serie: una sola miniatura.
        val imageNoYear = HashMap<String, TgMessage>()
        for ((k, img) in imageByName) imageNoYear.putIfAbsent(noYear(k), img)
        fun findImage(k: String): TgMessage? = imageByName[k] ?: imageNoYear[noYear(k)]?.takeIf { noYear(k).length >= 2 }
        val groups = LinkedHashMap<String, MutableList<TgMessage>>()
        val groupName = HashMap<String, String>() // clave del grupo -> nombre para buscar en TMDb
        val rarEp = HashMap<Long, EpInfo>() // partes RAR cuyo nombre es un capítulo de serie
        for (m in source) {
            val rar = isRarPart(m)
            if (!isVideoMsg(m) && !rar) continue
            val ep = if (rar) null else epOf(m)
            val rep = if (rar) parseEpisode(rarTitle(m)) else null // capítulo suelto en RAR: «Serie 1x07»
            if (rep != null) rarEp[m.messageId] = rep
            val base = if (rep != null) nameKey(rep.series) else if (rar) nameKey(rarTitle(m)) else if (ep != null) nameKey(ep.series) else nameKey(titleOf(m))
            val k = if (base.length >= 2) (if (rar) "r:$base" else if (ep != null) "s:$base" else base) else "id${m.messageId}"
            groups.getOrPut(k) { ArrayList() }.add(m)
            if (ep != null) groupName.putIfAbsent(k, ep.series)
            if (rep != null) groupName.putIfAbsent(k, rep.series)
        }
        val pairedByLeader = HashMap<Long, TgMessage>() // id del vídeo principal -> su imagen
        val usedImages = HashSet<Long>()
        // Canales que numeran cada estreno: la foto lleva «url=116» y el vídeo «116-🎬 Título…» (títulos distintos, mismo número).
        run {
            val imageById = HashMap<String, TgMessage>()
            for (m in source) {
                if (!isImageMsg(m)) continue
                val n = reImgNumber.find(m.text)?.groupValues?.get(1) ?: continue
                imageById.putIfAbsent("${m.chatId}:$n", m)
            }
            if (imageById.isEmpty()) return@run
            for ((_, list) in groups) {
                for (v in list) {
                    val n = reVidNumber.find(v.text)?.groupValues?.get(1) ?: continue
                    val img = imageById["${v.chatId}:$n"] ?: continue
                    if (usedImages.add(img.messageId)) { pairedByLeader[list[0].messageId] = img; break }
                }
            }
        }
        for ((k, list) in groups) {
            if (pairedByLeader.containsKey(list[0].messageId)) continue
            val img = findImage(k.removePrefix("s:").removePrefix("r:")) ?: continue
            if (usedImages.add(img.messageId)) pairedByLeader[list[0].messageId] = img
        }
        // Pósters con otro título (p. ej. "Hijos de la anarquía (Sons of Anarchy)" y los capítulos "Hijos de la Anarquía - 1x01"):
        // si una serie sigue sin imagen, se usa el póster más cercano publicado justo antes de sus capítulos.
        val srcPos = HashMap<Long, Int>()
        source.forEachIndexed { i, x -> srcPos[x.messageId] = i }
        for ((k, list) in groups) {
            if (!k.startsWith("s:") || list.size < 2 || list.any { pairedByLeader.containsKey(it.messageId) }) continue
            val oldest = srcPos[list.last().messageId] ?: continue
            var found: TgMessage? = null
            var i = oldest + 1
            while (i < source.size && i <= oldest + 12 && found == null) {
                val c = source[i]
                if (isImageMsg(c) && c.messageId !in usedImages) found = c
                i++
            }
            val img = found ?: continue
            if (usedImages.add(img.messageId)) pairedByLeader[list[0].messageId] = img
        }
        // Vídeos en RAR sin imagen del mismo nombre (p. ej. imagen «Video Proof» y archivo «la prueba de video.part1.rar»,
        // en otro idioma): se usa la imagen más cercana, publicada justo antes de la parte 1 (o justo después de la última),
        // sin ningún otro vídeo por medio.
        fun otherVideo(c: TgMessage, list: List<TgMessage>) =
            (isVideoMsg(c) || isRarPart(c)) && list.none { it.messageId == c.messageId }
        for ((k, list) in groups) {
            if (!k.startsWith("r:") || pairedByLeader.containsKey(list[0].messageId)) continue
            val oldest = srcPos[list.last().messageId] ?: continue
            val newest = srcPos[list[0].messageId] ?: continue
            var found: TgMessage? = null
            var i = oldest + 1
            while (i < source.size && i <= oldest + 12 && found == null) {
                val c = source[i]
                if (isImageMsg(c) && c.messageId !in usedImages) found = c
                else if (otherVideo(c, list)) break
                i++
            }
            i = newest - 1
            while (found == null && i >= 0 && i >= newest - 3) {
                val c = source[i]
                if (isImageMsg(c) && c.messageId !in usedImages) found = c
                else if (otherVideo(c, list)) break
                i--
            }
            val img = found ?: continue
            if (usedImages.add(img.messageId)) pairedByLeader[list[0].messageId] = img
        }
        // Foto con «Play: enlace» (título distinto al del vídeo) publicada justo antes del vídeo: se le asigna como portada.
        for ((k, list) in groups) {
            if (k.startsWith("r:") || pairedByLeader.containsKey(list[0].messageId) || list.size != 1) continue
            val pos = srcPos[list[0].messageId] ?: continue
            for (j in listOf(pos + 1, pos + 2, pos - 1)) {
                val c = source.getOrNull(j) ?: continue
                if (c.chatId != list[0].chatId) continue
                if (isImageMsg(c) && c.messageId !in usedImages && c.links.any { isTgMessageLink(it) }) {
                    usedImages.add(c.messageId); pairedByLeader[list[0].messageId] = c
                    break
                }
                if (isVideoMsg(c) || isRarPart(c)) break
            }
        }
        // Listas (.m3u…) con su imagen del mismo nombre.
        val listImage = HashMap<Long, TgMessage>()
        for (m in source) {
            if (!isListMsg(m)) continue
            val img = imageByName[nameKey(titleOf(m))] ?: continue
            if (usedImages.add(img.messageId)) listImage[m.messageId] = img
        }
        val groupOf = HashMap<Long, String>()
        for ((k, list) in groups) for (v in list) groupOf[v.messageId] = k
        // Fotos que abren un álbum de música (la siguiente cosa del chat son pistas de audio): una ficha «Álbum» que lo abre directo.
        val albumImgs = HashSet<Long>()
        run {
            val asc = messages.distinctBy { it.chatId to it.messageId }.sortedBy { it.messageId }
            for (i in asc.indices) {
                val x = asc[i]
                if (isImageMsg(x) && i + 1 < asc.size && isAudioMsg(asc[i + 1])) albumImgs.add(x.messageId)
            }
        }
        // Libros de un bot: la foto con la ficha (título, info) que va justo antes del archivo es su portada.
        val bookCover = HashMap<Long, TgMessage>()
        run {
            val asc = messages.distinctBy { it.chatId to it.messageId }.sortedBy { it.messageId }
            for (i in asc.indices) {
                val x = asc[i]
                if (!isBookMsg(x)) continue
                for (j in i - 1 downTo maxOf(0, i - 4)) {
                    val c = asc[j]
                    if (c.chatId != x.chatId) break
                    if (isBookMsg(c)) break
                    if (isImageMsg(c) && c.text.isNotBlank()) { bookCover[x.messageId] = c; usedImages.add(c.messageId); break }
                }
            }
        }
        for (m in source) { // de más nuevo a más antiguo
            val caption = m.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val date = df.format(Date(m.date * 1000L))
            val isImage = isImageMsg(m)
            val isVideo = isVideoMsg(m) || isRarPart(m)
            if (isImage) {
                if (m.messageId in usedImages) continue
                // Foto con un enlace de Telegram (p. ej. «Ver AQUÍ» de un bot): una sola ficha, la foto con el enlace; no se repite el enlace aparte.
                val tgLink = m.links.firstOrNull { isTgLink(it) && !isTgMessageLink(it) }
                if (m.messageId in albumImgs && currentChat != null) {
                    val alb = reAlbumTitle.find(m.text)?.groupValues?.get(1)?.trim().orEmpty()
                    items.add(MediaItem(key = "${m.messageId}:img", select = listOf(m), caption = alb.ifEmpty { caption.ifEmpty { getString(R.string.music_chat_default) } }, meta = date, thumbFileId = m.thumbId,
                        badge = getString(R.string.tgacc_badge_album), messageId = m.messageId,
                        onLong = { onMessageLong(m) }) { openChatAlbum(m) })
                } else if (tgLink != null) {
                    for (l in m.links) if (isTgLink(l) && !isTgMessageLink(l)) seenLinks.add(l)
                    items.add(MediaItem(key = "${m.messageId}:img", select = listOf(m), caption = caption.ifEmpty { m.fileName.orEmpty() }, meta = date, thumbFileId = m.thumbId,
                        badge = getString(R.string.tgacc_badge_link), messageId = m.messageId, // sin link=: eso cambiaría la foto y el título por los del bot
                        onLong = { onMessageLong(m) }) { openTgLink(tgLink) })
                } else
                items.add(MediaItem(key = "${m.messageId}:img", select = listOf(m), caption = caption.ifEmpty { m.fileName.orEmpty() }, meta = date, thumbFileId = m.thumbId,
                    messageId = m.messageId, onLong = { onMessageLong(m) }) { onMessageClick(m) })
            } else if (isVideo) {
                val k = groupOf[m.messageId]
                val list = if (k != null) groups[k].orEmpty() else listOf(m)
                if (list.isNotEmpty() && list[0].messageId != m.messageId) continue // ya salió con su grupo
                val isSeries = k != null && k.startsWith("s:")
                val isRarGroup = isRarPart(m)
                if (isRarGroup && list.any { rarEp.containsKey(it.messageId) }) {
                    // Serie con capítulos en RAR: una sola ficha; al pulsar se elige el capítulo (cada uno con sus partes).
                    val eps = list.groupBy { (rarEp[it.messageId]?.season ?: 0) * 1000 + (rarEp[it.messageId]?.episode ?: 0) }
                        .toSortedMap().values.map { g -> g.sortedBy { RarVolumes.index(it.fileName.orEmpty()) } }
                    val name = (k?.let { groupName[it] } ?: rarTitle(list[0])).ifEmpty { list[0].fileName.orEmpty() }
                    val rimg = pairedByLeader[m.messageId]
                    val rthumb = rimg?.thumbId?.takeIf { it != 0 } ?: 0
                    val label = { g: List<TgMessage> ->
                        val e = rarEp[g[0].messageId]
                        (if (e != null) "${e.season}x${"%02d".format(e.episode)}" else rarTitle(g[0])) + (if (g.size > 1) "  (${g.size} partes)" else "")
                    }
                    val reps = eps.map { it[0] } // un mensaje (parte 1) por capítulo: la ficha los lista y reproduce con playRar
                    items.add(MediaItem(key = "${m.messageId}:rar", select = list, caption = name, meta = date, thumbFileId = rthumb,
                        badge = "▶ RAR · ${eps.size} cap.", messageId = m.messageId,
                        query = name.takeIf { it.length >= 2 }.orEmpty(), options = reps, pairedImage = rimg != null,
                        onLong = { onMessageLong(list[0]) }) {
                        val q = name.takeIf { it.length >= 2 }.orEmpty()
                        if (reps.size == 1 && (q.isEmpty() || MovieInfo.peek(this, q) == null)) playRar(reps[0])
                        else onVideoClick(reps, q, rthumb)
                    })
                    continue
                }
                if (isRarGroup) {
                    val parts = list.sortedBy { RarVolumes.index(it.fileName.orEmpty()) }
                    val first = parts.first()
                    val rimg = pairedByLeader[m.messageId]
                    val rthumb = rimg?.thumbId?.takeIf { it != 0 } ?: 0
                    val title = rarTitle(first)
                    items.add(MediaItem(key = "${m.messageId}:rar", select = parts, caption = title.ifEmpty { first.fileName.orEmpty() }, meta = date, thumbFileId = rthumb,
                        badge = "▶ RAR" + (if (parts.size > 1) " ×${parts.size}" else ""), messageId = m.messageId,
                        query = title.takeIf { it.length >= 2 }.orEmpty(), options = parts, pairedImage = rimg != null,
                        onLong = { onMessageLong(first) }) {
                        val q = title.takeIf { it.length >= 2 }.orEmpty()
                        if (q.isNotEmpty() && MovieInfo.peek(this, q) != null) showMovieInfo(listOf(first), q, rthumb) else playRar(first)
                    })
                    continue
                }
                val options = if (isSeries) {
                    list.sortedWith(compareBy({ epOf(it)?.season ?: 0 }, { epOf(it)?.episode ?: 0 }, { it.messageId }))
                } else list.sortedBy { it.messageId }
                val img = pairedByLeader[m.messageId]
                val thumb = img?.thumbId?.takeIf { it != 0 } ?: m.thumbId
                val q = if (options.any { isMovieFile(it) }) withLink((k?.let { groupName[it] } ?: cleanName(titleOf(m))), m).takeIf { it.length >= 2 }.orEmpty() else ""
                val fav = options.any { TelegramAccountPrefs.isVideoFavorite(this, it.chatId, it.messageId) }
                val badge = (if (options.size > 1) "▶ ×${options.size}" else "▶") + (if (fav) " ★" else "") + (if (options.all { isSeen(it) }) " ✓" else "")
                items.add(MediaItem(key = "${m.messageId}:vid", select = options, caption = (if (q.isNotEmpty()) q else caption.ifEmpty { m.fileName.orEmpty() }), meta = date, thumbFileId = thumb,
                    badge = badge, messageId = m.messageId, query = q, options = options, pairedImage = img != null,
                    onLong = { toggleVideoFav(options, q, thumb) }) { onVideoClick(options, q, thumb) })
            } else if (isListMsg(m)) {
                val img = listImage[m.messageId]
                val name = m.fileName ?: caption
                items.add(MediaItem(key = "${m.messageId}:file", select = listOf(m), caption = cleanName(caption.ifEmpty { name }), meta = date, thumbFileId = img?.thumbId ?: 0,
                    iconRes = R.drawable.ic_tg_list, tileRes = R.drawable.bg_tg_tile_list,
                    badge = getString(R.string.tgacc_badge_list), messageId = m.messageId,
                    onLong = { onMessageLong(m) }) { onMessageClick(m) })
            } else if (isBookMsg(m)) {
                val isEpub = (m.fileName ?: "").lowercase().endsWith(".epub") || (m.mime ?: "").contains("epub")
                val cov = bookCover[m.messageId]
                val covTitle = cov?.text?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                items.add(MediaItem(key = "${m.messageId}:book", select = if (cov != null) listOf(cov, m) else listOf(m), caption = covTitle.ifEmpty { bookTitle(m) },
                    meta = date + (if (m.size > 0) String.format(java.util.Locale.US, " · %.1f MB", m.size / 1048576.0) else ""),
                    thumbFileId = cov?.thumbId ?: 0,
                    iconRes = if (cov != null) 0 else R.drawable.ic_tg_book, tileRes = if (cov != null) 0 else R.drawable.bg_tg_tile_book,
                    badge = if (isEpub) "EPUB" else "PDF", messageId = m.messageId,
                    onLong = { onMessageLong(m) }) { if (cov != null) showBookFicha(cov, m) else openBook(m) })
            }
            for (link in m.links) {
                if (!seenLinks.add(link)) continue
                if (isTgMessageLink(link)) continue // enlace a un vídeo: ya sale como vídeo
                val shortLink = link.removePrefix("https://").removePrefix("http://")
                if (isTgLink(link)) {
                    items.add(MediaItem(key = "${m.messageId}:tg:$link", caption = shortLink, meta = date, iconRes = R.drawable.ic_tg_link,
                        tileRes = R.drawable.bg_tg_tile_link,
                        badge = getString(R.string.tgacc_badge_link), link = link, messageId = m.messageId,
                        onLong = { onMessageLong(m) }) { openTgLink(link) })
                } else if (TelegramImport.looksLikeListUrl(link)) {
                    items.add(MediaItem(key = "${m.messageId}:l:$link", caption = shortLink, meta = date, iconRes = R.drawable.ic_tg_list,
                        tileRes = R.drawable.bg_tg_tile_list,
                        badge = getString(R.string.tgacc_badge_list), messageId = m.messageId,
                        onLong = { onMessageLong(m) }) { onMessageClick(m) })
                }
            }
        }
        filterPool = items.map { it.query }.filter { it.length >= 2 }.distinct()
        prefetchInfo(filterPool)
        if (filtersActive()) {
            val dateById = source.associate { it.messageId to it.date }
            items.retainAll { passesFilters(it.query, dateById[it.messageId] ?: 0L) }
        }
        val real = items.size
        if (lastBatchFull) items.add(MediaItem(key = "more", caption = getString(R.string.tgacc_load_more), loadMore = true) { loadMore() })
        mediaAdapter.submit(items)
        updateFilterRow()
        binding.emptyView.text = getString(R.string.tgacc_media_empty)
        binding.emptyView.visibility = if (real == 0 && !lastBatchFull) View.VISIBLE else View.GONE
        val jump = jumpTarget
        if (jump != 0L && items.isNotEmpty()) {
            val idx = items.indexOfFirst { it.messageId == jump }.coerceAtLeast(0)
            binding.recyclerView.post { binding.recyclerView.scrollToPosition(idx) }
            jumpTarget = 0L
        } else if (scrollToEnd && items.isNotEmpty()) {
            binding.recyclerView.post { binding.recyclerView.scrollToPosition(0) }
        }
        scrollToEnd = false
        pendingScroll = -1
        focusItemIfTv()
        // Pocos medios en esta tanda: sigue cargando mensajes más antiguos (con tope).
        if (auto && lastBatchFull && real < 12 && autoLoads < 6) {
            autoLoads++
            loadMore()
        }
    }

    private fun requestThumb(id: Int) {
        if (id == 0 || !thumbRequested.add(id)) return
        backend?.download(id, { _, _ -> }, { done ->
            if (done != null) {
                runOnUiThread {
                    thumbPaths[id] = done
                    adapter.thumbLoaded(id)
                    chatAdapter.thumbLoaded(id)
                    mediaAdapter.thumbLoaded(id)
                }
            }
        })
    }

    /** Resuelve un enlace de Telegram para mostrar el nombre y la foto del canal, grupo o bot al que lleva. */
    private fun requestLink(link: String) {
        if (linkRequested.size >= 80 || !linkRequested.add(link)) return
        backend?.resolveLink(link, false) { target ->
            if (target != null) {
                runOnUiThread {
                    linkChats[link] = target.chat
                    mediaAdapter.linkResolved(link)
                }
            }
        }
    }

    private fun kindIcon(m: TgMessage) = when (m.kind) {
        "video", "animation" -> "🎬"
        "audio", "voice" -> "🎵"
        "document" -> "📄"
        "photo" -> "🖼"
        "other" -> ""
        else -> "💬"
    }

    private fun messageTitle(m: TgMessage): String {
        val base = m.fileName ?: m.text.lineSequence().firstOrNull { it.isNotBlank() } ?: m.links.firstOrNull() ?: "(sin texto)"
        val icon = kindIcon(m)
        return if (icon.isEmpty()) base else "$icon $base"
    }

    private fun messageSubtitle(m: TgMessage, df: DateFormat): String {
        val parts = ArrayList<String>()
        val who = if (m.outgoing) getString(R.string.tgacc_me) else m.sender
        if (who.isNotEmpty()) parts.add(who)
        parts.add(df.format(Date(m.date * 1000L)))
        if (m.size > 0) parts.add(String.format(java.util.Locale.US, "%.1f MB", m.size / 1048576.0))
        if (m.links.isNotEmpty()) parts.add(getString(R.string.tg_links_count, m.links.size))
        return parts.joinToString(" · ")
    }

    // -----------------------------------------------------------------
    // Búsqueda y escribir
    // -----------------------------------------------------------------

    private fun normalize(text: String): String =
        java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    private fun rootTitle(): String = accountTitle ?: getString(R.string.tgacc_title)

    /** Pide el @usuario (o nombre) de la cuenta una vez y lo pone como título. */
    private fun loadAccountTitle() {
        if (accountTitle != null) return
        backend?.accountName { name ->
            runOnUiThread {
                if (isFinishing || isDestroyed || name.isNullOrBlank()) return@runOnUiThread
                accountTitle = name
                val atRoot = currentChat == null && !searching && !(chatFilter == FOLDER_TAB && openFolder != null)
                if (atRoot) title = name
            }
        }
    }

    private fun hideSearchTabs() {
        binding.tgSearchTabs.visibility = View.GONE
        binding.tgSearchFilters.visibility = View.GONE
    }

    private fun setupSearchTabs() {
        binding.tgSearchTabs.addTab(binding.tgSearchTabs.newTab().setText(R.string.tgacc_search_tab_all), true)
        binding.tgSearchTabs.addTab(binding.tgSearchTabs.newTab().setText(R.string.tgacc_search_tab_names), false)
        binding.tgSearchTabs.addTab(binding.tgSearchTabs.newTab().setText(R.string.tgacc_search_tab_messages), false)
        binding.tgSearchTabs.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab) {
                if (searchMode != tab.position) {
                    searchMode = tab.position
                    if (searching) {
                        updateSearchHint()
                        updateSearchFilters()
                        runSearchNow()
                    }
                }
            }

            override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab) {}
            override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab) {}
        })
    }

    private fun searchPromptText(): String = getString(
        when {
            searchInLib -> R.string.tgacc_search_prompt_lib
            currentChat != null || searchMode == SM_MSGS -> R.string.tgacc_search_prompt_messages
            searchMode == SM_NAMES -> R.string.tgacc_search_prompt_names
            else -> R.string.tgacc_search_prompt_all
        }
    )

    private fun updateSearchHint() {
        val inChat = currentChat != null
        searchView?.queryHint = getString(
            when {
                searchInLib -> R.string.tgacc_search_hint_lib
                inChat || searchMode == SM_MSGS -> R.string.tgacc_search_hint_messages
                searchMode == SM_NAMES -> R.string.tgacc_search_hint_names
                else -> R.string.tgacc_search_hint_all
            }
        )
    }

    private fun typeLabel(type: String): String = getString(
        when (type) {
            "video" -> R.string.tgacc_f_video
            "audio" -> R.string.tgacc_f_audio
            "document" -> R.string.tgacc_f_doc
            "photo" -> R.string.tgacc_f_photo
            "url" -> R.string.tgacc_f_link
            else -> R.string.tgacc_f_all
        }
    )

    /** Formatos que se ofrecen según el tipo elegido. */
    private fun formatsFor(type: String): List<String> = when (type) {
        "video" -> listOf("mp4", "mkv", "avi", "ts", "mov", "webm", "rar")
        "audio" -> listOf("mp3", "flac", "m4a", "ogg", "wav")
        "document" -> listOf("pdf", "zip", "rar", "epub", "m3u", "apk")
        else -> emptyList()
    }

    private fun makeChip(label: String, selected: Boolean, onClick: () -> Unit): android.widget.TextView {
        val d = resources.displayMetrics.density
        return android.widget.TextView(this).apply {
            text = label
            textSize = 14f
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundResource(R.drawable.bg_search_chip)
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
            isSelected = selected
            isFocusable = true
            isClickable = true
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (8 * d).toInt() }
            setOnClickListener { onClick() }
        }
    }

    /** Dibuja las filas de filtros (tipo y formato) del buscador y las muestra u oculta. */
    private fun updateSearchFilters() {
        val msgMode = currentChat != null || searchMode != SM_NAMES
        if (!searching || !msgMode) {
            binding.tgSearchFilters.visibility = View.GONE
            return
        }
        binding.tgSearchFilters.visibility = View.VISIBLE
        binding.tgTypeChips.removeAllViews()
        for (t in listOf("", "video", "audio", "document", "photo", "url")) {
            binding.tgTypeChips.addView(makeChip(typeLabel(t), searchType == t) {
                if (searchType != t) {
                    searchType = t
                    searchFormat = ""
                    updateSearchFilters()
                    runSearchNow()
                }
            })
        }
        val formats = formatsFor(searchType)
        binding.tgFormatChips.removeAllViews()
        if (formats.isEmpty()) {
            binding.tgFormatScroll.visibility = View.GONE
        } else {
            binding.tgFormatScroll.visibility = View.VISIBLE
            binding.tgFormatChips.addView(makeChip(getString(R.string.tgacc_f_fmt_all), searchFormat.isEmpty()) {
                searchFormat = ""
                updateSearchFilters()
                runSearchNow()
            })
            for (f in formats) {
                binding.tgFormatChips.addView(makeChip(f.uppercase(), searchFormat == f) {
                    searchFormat = if (searchFormat == f) "" else f
                    updateSearchFilters()
                    runSearchNow()
                })
            }
        }
    }

    private fun enterSearchUi() {
        searchInLib = currentChat == null && chatFilter == LIB_TAB
        searchResults = null
        searchChatResults = emptyList()
        searchQuery = ""
        searchType = ""
        searchFormat = ""
        binding.inputBar.visibility = View.GONE
        binding.tgTabs.visibility = View.GONE
        binding.tgSearchTabs.visibility = if (currentChat == null && !searchInLib) View.VISIBLE else View.GONE // en una biblioteca/chat se busca solo ahí
        updateSearchHint()
        updateSearchFilters()
        showMessage(searchPromptText())
        updateBack()
        updateMenuItems()
    }

    private fun exitSearchUi() {
        binding.root.removeCallbacks(searchDebounce)
        searchSeq++
        hideSearchTabs()
        searchResults = null
        searchChatResults = emptyList()
        val open = currentChat
        if (open != null) {
            if (showingTopics) {
                showTopics(open)
            } else {
                title = currentTopic?.let { open.title + " › " + it.name } ?: open.title
                renderMessages()
            }
        } else {
            renderChats()
        }
        updateBack()
        invalidateOptionsMenu()
    }

    /** Extensión (minúsculas) del archivo del mensaje: del nombre o, si no, del tipo MIME. */
    private fun extOf(m: TgMessage): String {
        val byName = m.fileName?.substringAfterLast('.', "")?.lowercase().orEmpty()
        if (byName.length in 1..5) return byName
        val sub = (m.mime ?: "").substringAfter('/', "").lowercase()
        return when {
            sub.contains("matroska") -> "mkv"
            sub.contains("x-msvideo") -> "avi"
            sub.contains("mp2t") -> "ts"
            sub.contains("quicktime") -> "mov"
            sub == "mpeg" && (m.mime ?: "").startsWith("audio") -> "mp3"
            sub.contains("mpegurl") -> "m3u"
            else -> sub
        }
    }

    private val videoExts = setOf("mp4", "mkv", "avi", "ts", "mov", "webm", "m4v", "wmv", "flv", "mpg", "mpeg", "3gp")
    private val audioExts = setOf("mp3", "flac", "m4a", "ogg", "wav", "opus", "aac", "wma")

    private fun matchesSearchFilter(m: TgMessage, type: String, format: String): Boolean {
        val ext = extOf(m)
        val mime = m.mime ?: ""
        val okType = when (type) {
            "video" -> m.kind == "video" || (m.kind == "document" && (mime.startsWith("video/") || ext in videoExts)) ||
                (m.kind == "document" && RarVolumes.isRar(m.fileName) && RarVolumes.index(m.fileName!!) <= 1)
            "audio" -> m.kind == "audio" || (m.kind == "document" && (mime.startsWith("audio/") || ext in audioExts))
            "document" -> m.kind == "document"
            "photo" -> m.kind == "photo"
            "url" -> m.links.isNotEmpty()
            else -> true
        }
        return okType && (format.isEmpty() || ext == format)
    }

    /**
     * Busca mensajes de un tipo. Los vídeos y la música también llegan como «documento» (.mkv,
     * .avi, .flac…), así que en esos tipos se piden dos listas y se unen, ordenadas por fecha.
     */
    private fun fetchMessages(b: TgAccountBackend, q: String, chatId: Long, type: String, format: String, onDone: (List<TgMessage>) -> Unit) {
        val filters = when (type) {
            "video" -> listOf("video", "document")
            "audio" -> listOf("audio", "document")
            "" -> listOf("")
            else -> listOf(type)
        }
        val query = if (q.isEmpty() && format.isNotEmpty()) format else q
        val acc = ArrayList<TgMessage>()
        var pending = filters.size
        for (f in filters) {
            b.searchMessages(query, chatId, f) { list ->
                var finished = false
                synchronized(acc) {
                    acc.addAll(list)
                    pending--
                    finished = pending == 0
                }
                if (finished) {
                    val out = synchronized(acc) { acc.toList() }
                        .distinctBy { it.chatId to it.messageId }
                        .filter { matchesSearchFilter(it, type, format) }
                        .sortedByDescending { it.date }
                    onDone(out)
                }
            }
        }
    }

    private fun runSearchNow() {
        val b = backend ?: return
        if (!searching) return
        val q = searchQuery.trim()
        val chat = currentChat
        if (searchInLib) { // Biblioteca: solo lo que hay en ella (título, serie o nombre de archivo), con carátulas
            searchSeq++
            if (q.isEmpty()) {
                showMessage(searchPromptText())
                return
            }
            renderLibSearch()
            return
        }
        val msgMode = chat != null || searchMode != SM_NAMES
        // Con un tipo de archivo elegido se puede buscar sin escribir nada (lo más reciente de ese tipo).
        if (q.isEmpty() && !(msgMode && searchType.isNotEmpty())) {
            searchSeq++
            showMessage(searchPromptText())
            return
        }
        val seq = ++searchSeq
        val type = searchType
        val format = searchFormat
        val wantChats = chat == null && searchMode != SM_MSGS && q.isNotEmpty() && type.isEmpty()
        val wantMsgs = msgMode
        var pending = (if (wantChats) 1 else 0) + (if (wantMsgs) 1 else 0)
        var chatRes: List<TgChat> = emptyList()
        var msgRes: List<TgMessage>? = null
        showMessage(getString(R.string.tgacc_searching))
        fun stale() = isFinishing || isDestroyed || !searching || seq != searchSeq
        fun part() {
            pending--
            if (pending == 0) {
                searchChatResults = chatRes
                searchResults = msgRes
                renderSearch()
            }
        }
        if (wantChats) {
            b.searchChats(q) { list ->
                runOnUiThread {
                    if (stale()) return@runOnUiThread
                    val nq = normalize(q)
                    val own = chats.filter { normalize(it.title).contains(nq) }
                    chatRes = (own + list).distinctBy { it.id }
                    part()
                }
            }
        }
        if (wantMsgs) {
            fetchMessages(b, q, chat?.id ?: 0L, type, format) { list ->
                runOnUiThread {
                    if (stale()) return@runOnUiThread
                    msgRes = list
                    part()
                }
            }
        }
    }

    /** Resultados de la búsqueda dentro de la biblioteca: las mismas fichas con carátula, solo las que encajan. */
    private fun renderLibSearch() {
        val q = searchQuery.trim()
        if (q.isEmpty()) return
        val seq = ++searchSeq
        title = getString(R.string.tgacc_search_results, q)
        Thread {
            var res: LibResult? = null
            try {
                res = buildLibrary(0, q)
            } catch (e: Exception) {
            } catch (e: OutOfMemoryError) {
            }
            val r = res
            runOnUiThread {
                if (isFinishing || isDestroyed || !searching || seq != searchSeq || !searchInLib) return@runOnUiThread
                useGrid()
                binding.recyclerView.visibility = View.VISIBLE
                mediaAdapter.submit(r?.items.orEmpty())
                binding.emptyView.text = getString(R.string.tgacc_search_none)
                binding.emptyView.visibility = if (r == null || r.items.isEmpty()) View.VISIBLE else View.GONE
                if (r != null) prefetchInfo(r.pool.take(100))
                focusItemIfTv()
            }
        }.start()
    }

    /** Resultados de vídeo como carátulas (agrupando versiones del mismo título). */
    private fun renderSearchCovers(): Boolean {
        val vids = searchResults.orEmpty().filter { isVideoMsg(it) && isMovieFile(it) && (!filtersActive() || passesFilters(searchTitle(it), it.date)) }
        if (vids.isEmpty()) return false
        useGrid()
        title = getString(R.string.tgacc_search_results, searchQuery)
        val df = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        val groups = LinkedHashMap<String, MutableList<TgMessage>>()
        for (m in vids) {
            val ep = epOf(m)
            val base = nameKey(ep?.series ?: searchTitle(m))
            val k = if (base.length >= 2) (if (ep != null) "s:$base" else base) else "id${m.messageId}"
            groups.getOrPut(k) { ArrayList() }.add(m)
        }
        val items = ArrayList<MediaItem>()
        val pool = ArrayList<String>()
        for ((k, list) in groups) {
            val lead = list.first()
            val isSeries = k.startsWith("s:")
            val options = if (isSeries) list.sortedWith(compareBy({ epOf(it)?.season ?: 0 }, { epOf(it)?.episode ?: 0 }, { it.messageId }))
            else list.sortedBy { it.messageId }
            val q = (epOf(lead)?.series ?: searchTitle(lead)).takeIf { it.length >= 2 }.orEmpty()
            if (q.isNotEmpty()) pool.add(q)
            val th = lead.thumbId
            val badge = (if (isSeries) "📺 ×${options.size}" else if (options.size > 1) "▶ ×${options.size}" else "▶") +
                (if (options.all { isSeen(it) }) " ✓" else "")
            val chat = if (currentChat == null && lead.chatTitle.isNotEmpty()) lead.chatTitle + " · " else ""
            items.add(MediaItem(key = "sr:$k", select = options, caption = q.ifEmpty { titleOf(lead) }, meta = chat + df.format(java.util.Date(lead.date * 1000L)),
                thumbFileId = th, badge = badge, messageId = lead.messageId, query = q, options = options, pairedImage = false,
                onLong = { toggleVideoFav(options, q, th) }) { onVideoClick(options, q, th) })
        }
        binding.recyclerView.visibility = View.VISIBLE
        mediaAdapter.submit(items)
        updateFilterRow()
        binding.emptyView.visibility = View.GONE
        prefetchInfo(pool.take(100))
        focusItemIfTv()
        return true
    }

    private fun renderSearch() {
        if (searchInLib) { renderLibSearch(); return }
        if (searchCovers && renderSearchCovers()) return
        useList()
        title = if (searchQuery.isNotEmpty()) getString(R.string.tgacc_search_results, searchQuery)
        else typeLabel(searchType) + (if (searchFormat.isNotEmpty()) " · " + searchFormat.uppercase() else "")
        val df = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        val favs = TelegramAccountPrefs.favoriteChats(this)
        val rows = ArrayList<Row>()
        val filtering = filtersActive()
        if (filtering) {
            filterPool = searchResults.orEmpty().filter { isVideoMsg(it) && isMovieFile(it) }.map { searchTitle(it) }.filter { it.length >= 2 }.distinct()
            if (filterGenre.isNotEmpty()) prefetchInfo(filterPool)
        }
        (if (filtering) emptyList() else searchChatResults).forEach { chat ->
            val sub = kindLabel(chat.kind) + (if (chat.unread > 0) " · " + getString(R.string.tgacc_unread, chat.unread) else "")
            rows.add(Row(chat.title, sub, chat.id in favs, {
                TelegramAccountPrefs.toggleFavorite(this, chat.id, chat)
                renderSearch()
            }, thumbFileId = chat.photoId, circle = true) { openChat(chat) })
        }
        val global = currentChat == null
        searchResults?.forEach { m ->
            if (filtering && !(isVideoMsg(m) && isMovieFile(m) && passesFilters(searchTitle(m), m.date))) return@forEach
            val prefix = if (global && m.chatTitle.isNotEmpty()) m.chatTitle + " · " else ""
            rows.add(Row(messageTitle(m), prefix + messageSubtitle(m, df), null, null, { onMessageLong(m) }, m.thumbId, msg = m) { onMessageClick(m) })
        }
        adapter.submit(rows)
        updateFilterRow()
        binding.emptyView.text = getString(R.string.tgacc_search_none)
        binding.emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun sendTyped() {
        val chat = currentChat ?: return
        val text = binding.tgInput.text.toString().trim()
        if (text.isEmpty()) return
        binding.tgSend.isEnabled = false
        val reply = replyTo?.messageId ?: 0L
        backend?.sendText(chat.id, text, reply, currentTopic?.id ?: 0L) { ok ->
            runOnUiThread {
                binding.tgSend.isEnabled = true
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (ok) {
                    binding.tgInput.setText("")
                    setReply(null)
                    scrollToEnd = true
                    if (currentChat?.id == chat.id && !searching) scheduleReload(300)
                } else {
                    Toast.makeText(this, R.string.tgacc_send_error, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun setReply(m: TgMessage?) {
        replyTo = m
        if (m == null) {
            binding.tgReplyLabel.visibility = View.GONE
        } else {
            val who = if (m.outgoing) getString(R.string.tgacc_me) else m.sender.ifEmpty { m.chatTitle }
            binding.tgReplyLabel.text = getString(R.string.tgacc_reply_to, who)
            binding.tgReplyLabel.visibility = View.VISIBLE
        }
    }

    private val infoRequested = HashSet<String>()

    /** Pide los datos de TMDb de una película (una vez) y, al llegar, refresca las miniaturas sin mover la lista. */
    private fun requestInfo(query: String) {
        if (query.isEmpty() || !infoRequested.add(query)) return
        if (!MovieInfo.needsFetch(this, query)) return
        MovieInfo.request(this, query) { found ->
            // También sin resultado: la ficha pasa a mostrar el aviso ✎ para elegir carátula y nombre a mano.
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                mediaAdapter.infoLoaded(query)
                if (found != null) chatAdapter.infoLoaded(query)
            }
        }
    }

    /** Título para buscar la ficha de un vídeo dentro de la conversación: el nombre de la serie o el título limpio de la película ("" si no es un vídeo). */
    private fun bubbleQuery(m: TgMessage): String {
        if (m.kind != "video" && !(m.kind == "document" && looksLikeMedia(m))) return ""
        if (!isVideoMsg(m) || !isMovieFile(m)) return ""
        val q = withLink(epOf(m)?.series ?: libTitle(m), m)
        return q.takeIf { it.length >= 2 }.orEmpty()
    }

    private fun infoMeta(info: MovieInfo.Info): String = listOfNotNull(
        info.rating.takeIf { it > 0.0 }?.let { "★ " + String.format(java.util.Locale.US, "%.1f", it) },
        info.genre
    ).joinToString(" · ")

    private val reQualityTag = Regex("(?i)\\b(4K|2160p|1080p|720p|480p|UHD|HDR|HEVC|x265|x264|DUAL|CAST|LAT|VOSE|MULTI)\\b")

    private fun formatSize(bytes: Long): String =
        if (bytes >= 1_000_000_000L) String.format(java.util.Locale.US, "%.1f GB", bytes / 1_000_000_000.0)
        else (bytes / 1_000_000L).toString() + " MB"

    /** "MP4 · 1080p · 1.4 GB": formato, calidad (si el nombre la trae) y tamaño de una versión del vídeo. */
    private fun optionInfo(m: TgMessage): String {
        val ext = m.fileName?.substringAfterLast('.', "")?.takeIf { it.length in 2..4 }?.uppercase()
            ?: (m.mime ?: "").substringAfter('/', "").let {
                when {
                    it.contains("matroska") -> "MKV"
                    it.contains("mp4") -> "MP4"
                    it.isNotBlank() -> it.uppercase().take(5)
                    else -> null
                }
            }
        val quality = reQualityTag.find(titleOf(m) + " " + (m.fileName ?: ""))?.value
        return listOfNotNull(ext, quality, m.size.takeIf { it > 0 }?.let { formatSize(it) }).joinToString(" · ")
    }

    private fun optionLabel(m: TgMessage, n: Int, multiple: Boolean): String {
        val base = if (multiple) getString(R.string.tgvid_option, n) else getString(R.string.tgvid_watch)
        val info = optionInfo(m)
        return if (info.isEmpty()) base else "$base · $info"
    }

    /** ¿Son los capítulos de una serie? (varios con temporada y número). */
    private fun isSeriesGroup(options: List<TgMessage>): Boolean =
        options.count { epOf(it) != null } >= 2

    /**
     * Ficha de la película o serie (diseño tipo plataforma): cabecera con fondo y título, datos y géneros en píldoras,
     * botón grande de Reproducir, tráiler/favoritos/visto/más, sinopsis y, en series, temporadas en desplegable con sus capítulos.
     */
    private fun showMovieInfo(options: List<TgMessage>, query: String, thumbId: Int, startSeason: Int? = null) {
        val info = MovieInfo.peek(this, query)
        val series = isSeriesGroup(options)
        if (info == null && !series) {
            chooseVideoOption(options, query)
            return
        }
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val cBg = 0xFF12121C.toInt()
        val cCard = 0xFF222232.toInt()
        val cText = 0xFFFFFFFF.toInt()
        val cMuted = 0xFFB4B4C6.toInt()
        val accent = androidx.core.content.ContextCompat.getColor(this, R.color.primary)
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)

        fun shape(fill: Int, radius: Int, stroke: Int = 0, strokeColor: Int = 0) = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(radius).toFloat()
            setColor(fill)
            if (stroke > 0) setStroke(dp(stroke), strokeColor)
        }
        /** Fondo con borde blanco al tener el foco (mando de la TV). */
        fun focusBg(fill: Int, radius: Int, stroke: Int = 0, strokeColor: Int = 0) = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(fill, radius, 3, cText))
            addState(intArrayOf(android.R.attr.state_pressed), shape(fill, radius, 3, cText))
            addState(intArrayOf(), shape(fill, radius, stroke, strokeColor))
        }
        fun pill(text: String, fill: Int, textColor: Int = cText, sizeSp: Float = 15f, heightDp: Int = 46, stroke: Int = 0, strokeColor: Int = 0, onClick: () -> Unit) =
            TextView(this).apply {
                this.text = text
                textSize = sizeSp
                setTextColor(textColor)
                gravity = android.view.Gravity.CENTER
                typeface = android.graphics.Typeface.create(typeface, android.graphics.Typeface.BOLD)
                background = focusBg(fill, heightDp / 2, stroke, strokeColor)
                setPadding(dp(14), 0, dp(14), 0)
                minHeight = dp(heightDp)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                isFocusable = true
                isClickable = true
                setOnClickListener { onClick() }
            }
        fun lp(w: Int, h: Int, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
            android.widget.LinearLayout.LayoutParams(w, h).apply { setMargins(dp(l), dp(t), dp(r), dp(b)) }
        val MATCH = android.view.ViewGroup.LayoutParams.MATCH_PARENT
        val WRAP = android.view.ViewGroup.LayoutParams.WRAP_CONTENT

        val col = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }

        // ---- Cabecera: fondo (o carátula) con degradado y el título encima ----
        val localThumb = if (thumbId != 0) thumbPaths[thumbId] else null
        val headerUrl = info?.backdropUrl?.takeIf { it.isNotBlank() } ?: info?.posterUrl
        val header = android.widget.FrameLayout(this)
        val img = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(cCard)
        }
        if (headerUrl != null) img.load(headerUrl) else if (localThumb != null) img.load(File(localThumb))
        header.addView(img, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        header.addView(android.view.View(this).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, cBg)
            )
        }, android.widget.FrameLayout.LayoutParams(MATCH, dp(130), android.view.Gravity.BOTTOM))
        if (query.isNotEmpty()) img.setOnClickListener {
            dialog.dismiss()
            showChangeCover(query) { showMovieInfo(options, query, thumbId, startSeason) }
        }
        col.addView(header, lp(MATCH, dp(240)))

        val titleTv = TextView(this).apply {
            text = info?.title ?: query
            textSize = 24f
            setTextColor(cText)
            gravity = android.view.Gravity.CENTER
            typeface = android.graphics.Typeface.create(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(20), 0, dp(20), 0)
        }
        col.addView(titleTv, lp(MATCH, WRAP, t = -34))
        val logoIv = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            visibility = View.GONE
        }
        col.addView(logoIv, lp(MATCH, dp(88), l = 40, t = -44, r = 40))

        // ---- Datos: nota, año, duración, clasificación ----
        if (info != null) {
            val facts = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER
            }
            if (info.rating > 0.0) facts.addView(TextView(this).apply {
                text = "★ " + String.format(java.util.Locale.US, "%.1f", info.rating)
                textSize = 14f
                setTextColor(0xFFFFC107.toInt())
                typeface = android.graphics.Typeface.create(typeface, android.graphics.Typeface.BOLD)
                background = shape(0x33FFC107, 14)
                setPadding(dp(10), dp(3), dp(10), dp(3))
            }, lp(WRAP, WRAP, r = 8))
            val rest = listOfNotNull(
                info.year,
                info.runtimeMin.takeIf { it > 0 }?.let { if (it >= 60) "${it / 60} h ${it % 60} min" else "$it min" },
                info.certification?.takeIf { it.isNotBlank() }
            ).joinToString("  ·  ")
            if (rest.isNotEmpty()) facts.addView(TextView(this).apply { text = rest; textSize = 14f; setTextColor(cMuted) })
            col.addView(facts, lp(MATCH, WRAP, t = 8))

            val genres = info.genre?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            if (genres.isNotEmpty()) {
                // Géneros en varias líneas centradas (sin perderse por los lados).
                val avail = resources.displayMetrics.widthPixels * 0.95f - dp(36)
                val paint = android.graphics.Paint().apply { textSize = 13f * resources.displayMetrics.scaledDensity }
                val gbox = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL }
                var line: android.widget.LinearLayout? = null
                var used = 0f
                for (g in genres) {
                    val w = paint.measureText(g) + dp(28) + dp(8)
                    if (line == null || used + w > avail) {
                        line = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER }
                        gbox.addView(line, lp(WRAP, WRAP, t = 6))
                        used = 0f
                    }
                    line!!.addView(TextView(this).apply {
                        text = g
                        textSize = 13f
                        setTextColor(cText)
                        maxLines = 1
                        background = shape(0x1AFFFFFF, 16, 1, 0x40FFFFFF)
                        setPadding(dp(14), dp(6), dp(14), dp(6))
                    }, lp(WRAP, WRAP, l = 4, r = 4))
                    used += w
                }
                col.addView(gbox, lp(MATCH, WRAP, t = 6))
            }
        }

        // ---- Qué se reproduce con el botón grande ----
        val eps = if (series) options.mapNotNull { m -> epOf(m)?.let { Triple(it.season, it.episode, m) } } else emptyList()
        val others = if (series) options.filter { epOf(it) == null } else emptyList()
        val ordered = eps.sortedWith(compareBy({ it.first }, { it.second }))
        val nextUnseen = ordered.firstOrNull { !isSeen(it.third) }
        val seenCount = ordered.map { watchKey(it.third) }.distinct().count { TgWatched.isWatched(this, it) }
        val totalCount = ordered.map { watchKey(it.third) }.distinct().size

        fun queueFor(m: TgMessage): List<TgMessage> {
            if (!series) return emptyList()
            val byEp = options.mapNotNull { x -> epOf(x)?.let { Triple(it.season, it.episode, x) } }
                .groupBy { it.first to it.second }
            return byEp.toSortedMap(compareBy<Pair<Int, Int>>({ it.first }, { it.second }))
                .map { (_, v) -> v.firstOrNull { it.third.messageId == m.messageId }?.third ?: v.first().third }
        }
        fun play(m: TgMessage) {
            dialog.dismiss()
            playVideo(m, queueFor(m))
        }
        var season = startSeason ?: (nextUnseen ?: ordered.firstOrNull())?.first ?: 0

        val playTarget: Triple<Int, Int, TgMessage>? = if (series) (nextUnseen ?: ordered.firstOrNull()) else null
        val playLabel = when {
            playTarget != null && seenCount > 0 && nextUnseen != null ->
                getString(R.string.info_continue, playTarget.first, playTarget.second)
            playTarget != null -> getString(R.string.info_play_ep, playTarget.first, playTarget.second)
            else -> getString(R.string.info_play)
        }
        /** Elige qué mensaje se reproduce (el siguiente capítulo, la única versión o la que se escoja) y le aplica [run]. */
        fun pickAndRun(run: (TgMessage) -> Unit) {
            when {
                playTarget != null -> run(playTarget.third)
                series && others.isNotEmpty() -> run(others[0])
                options.size == 1 -> run(options[0])
                else -> {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.info_pick_version)
                        .setItems(options.mapIndexed { i, m -> optionLabel(m, i + 1, true) }.toTypedArray()) { _, which -> run(options[which]) }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
        }
        val playBtn = pill(playLabel, accent, 0xFFFFFFFF.toInt(), sizeSp = 16f, heightDp = 46) { pickAndRun { play(it) } }
        col.addView(playBtn, lp(MATCH, dp(46), l = 28, t = 16, r = 28))
        // «Reproducir en TV»: el móvil emite el vídeo por la wifi y la tele (con la app abierta) lo reproduce.
        if (!isTvDevice) {
            val tvBtn = pill(getString(R.string.tgtv_play_btn), 0x1FFFFFFF, sizeSp = 15f, heightDp = 44, stroke = 1, strokeColor = 0x40FFFFFF) {
                pickAndRun { sendToTv(it) }
            }
            col.addView(tvBtn, lp(MATCH, dp(44), l = 28, t = 8, r = 28))
        }

        // ---- Botones en cuadrícula de dos columnas ----
        val trailerKey = info?.trailerKey
        fun tile(text: String, onClick: () -> Unit) =
            pill(text, 0x1FFFFFFF, sizeSp = 14f, heightDp = 48, stroke = 1, strokeColor = 0x40FFFFFF, onClick = onClick)
                .also { it.background = focusBg(0x1FFFFFFF, 14, 1, 0x40FFFFFF) }
        fun openMore() {
            val labels = ArrayList<String>()
            val acts = ArrayList<() -> Unit>()
            if (series) {
                val sk = TgResume.seriesOf(watchKey(options[0]))
                if (sk != null) {
                    labels.add(getString(R.string.tg_intro_set, TgResume.introSeconds(this, sk)))
                    acts.add {
                        val et = android.widget.EditText(this).apply {
                            inputType = android.text.InputType.TYPE_CLASS_NUMBER
                            setText(TgResume.introSeconds(this@TelegramAccountActivity, sk).toString())
                            selectAll()
                        }
                        AlertDialog.Builder(this).setTitle(R.string.tg_intro_title).setMessage(R.string.tg_intro_msg).setView(et)
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                val sec = et.text.toString().trim().toIntOrNull()
                                if (sec != null) TgResume.setIntroSeconds(this, sk, sec)
                            }
                            .setNegativeButton(android.R.string.cancel, null).show()
                    }
                }
            }
            if (series && totalCount > 0) {
                labels.add(if (seenCount >= totalCount) getString(R.string.tgw_clear_all) else getString(R.string.tgw_mark_all, seenCount, totalCount))
                acts.add {
                    TgWatched.setAll(this, ordered.map { watchKey(it.third) }, seenCount < totalCount)
                    dialog.dismiss()
                    showMovieInfo(options, query, thumbId, season)
                    if (!isFinishing) rerenderMarks()
                }
            }
            if (query.isNotEmpty()) {
                labels.add(getString(R.string.tgcover_btn))
                acts.add { dialog.dismiss(); showChangeCover(query) { showMovieInfo(options, query, thumbId, season) } }
            }
            labels.add(getString(R.string.tile_prev_toggle, getString(if (previewOn()) R.string.tile_yes else R.string.tile_no)))
            acts.add {
                getSharedPreferences("tg_ficha", MODE_PRIVATE).edit().putBoolean("preview", !previewOn()).apply()
                Toast.makeText(this, if (previewOn()) R.string.tile_prev_now_on else R.string.tile_prev_now_off, Toast.LENGTH_SHORT).show()
            }
            labels.add(getString(R.string.tile_pending_list, pendingTitles().size)); acts.add { showPendingList() }
            labels.add(getString(R.string.tgfwd_action)); acts.add { forwardVideoOptions(options, query) }
            labels.add(getString(R.string.tgfold_add_btn)); acts.add { addToFolder(options, query, thumbId) }
            AlertDialog.Builder(this).setItems(labels.toTypedArray()) { _, which -> acts[which]() }.show()
        }
        fun isFavNow() = options.any { TelegramAccountPrefs.isVideoFavorite(this, it.chatId, it.messageId) }
        val tiles = ArrayList<TextView>()
        if (!trailerKey.isNullOrBlank()) tiles.add(tile(getString(R.string.tile_trailer)) {
            try {
                startActivity(Intent(this, WebActivity::class.java).setData(Uri.parse("https://m.youtube.com/watch?v=$trailerKey")))
            } catch (e: Exception) {
                Toast.makeText(this, R.string.cine_trailer_error, Toast.LENGTH_SHORT).show()
            }
        })
        lateinit var favBtn: TextView
        favBtn = tile(getString(if (isFavNow()) R.string.tile_fav_on else R.string.tile_fav_add)) {
            toggleVideoFav(options, query, thumbId)
            favBtn.text = getString(if (isFavNow()) R.string.tile_fav_on else R.string.tile_fav_add)
        }
        tiles.add(favBtn)
        val pendKey = query.ifEmpty { titleOf(options[0]) }
        lateinit var pendBtn: TextView
        pendBtn = tile(getString(if (isPending(pendKey)) R.string.tile_pending_on else R.string.tile_pending_add)) {
            togglePending(pendKey)
            pendBtn.text = getString(if (isPending(pendKey)) R.string.tile_pending_on else R.string.tile_pending_add)
        }
        tiles.add(pendBtn)
        if (!series) {
            val allSeen = options.all { isSeen(it) }
            tiles.add(tile(getString(if (allSeen) R.string.tile_seen_on else R.string.tile_seen_off)) {
                TgWatched.setAll(this, options.map { watchKey(it) }, !allSeen)
                dialog.dismiss()
                showMovieInfo(options, query, thumbId, startSeason)
                rerenderMarks()
            })
        } else if (totalCount > 0) {
            tiles.add(tile(getString(if (seenCount >= totalCount) R.string.tile_seen_on else R.string.tile_seen_off)) {
                TgWatched.setAll(this, ordered.map { watchKey(it.third) }, seenCount < totalCount)
                dialog.dismiss()
                showMovieInfo(options, query, thumbId, season)
                if (!isFinishing) rerenderMarks()
            })
        }
        tiles.add(tile(getString(R.string.tile_more)) { openMore() })
        var gi = 0
        while (gi < tiles.size) {
            val grow = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
            if (gi + 1 < tiles.size) {
                grow.addView(tiles[gi], android.widget.LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(0, 0, dp(5), 0) })
                grow.addView(tiles[gi + 1], android.widget.LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(5), 0, 0, 0) })
            } else {
                grow.addView(tiles[gi], android.widget.LinearLayout.LayoutParams(0, dp(48), 1f))
            }
            col.addView(grow, lp(MATCH, dp(48), l = 28, t = if (gi == 0) 12 else 10, r = 28))
            gi += 2
        }

        // ---- Sinopsis ----
        if (info != null) {
            info.tagline?.takeIf { it.isNotBlank() }?.let { tg ->
                col.addView(TextView(this).apply {
                    text = "“$tg”"
                    textSize = 15f
                    setTextColor(cText)
                    typeface = android.graphics.Typeface.create(typeface, android.graphics.Typeface.ITALIC)
                    gravity = android.view.Gravity.CENTER
                }, lp(MATCH, WRAP, l = 24, t = 18, r = 24))
            }
            col.addView(TextView(this).apply {
                text = info.overview?.takeIf { it.isNotBlank() } ?: getString(R.string.cine_no_synopsis)
                textSize = 15f
                setTextColor(cMuted)
                setLineSpacing(0f, 1.25f)
            }, lp(MATCH, WRAP, l = 24, t = 14, r = 24))
            val people = info.people.mapNotNull { e -> e.split("\t").takeIf { it.size >= 4 } }
            if (people.isNotEmpty()) {
                col.addView(TextView(this).apply {
                    text = getString(R.string.info_cast_title)
                    textSize = 17f
                    setTextColor(cText)
                    typeface = android.graphics.Typeface.create(typeface, android.graphics.Typeface.BOLD)
                }, lp(MATCH, WRAP, l = 24, t = 20))
                val hs = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
                val strip = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    setPadding(dp(16), dp(8), dp(16), 0)
                }
                for (p in people) {
                    val isDir = p[0] == "D"
                    val ring = if (isDir) 0xFFFFC107.toInt() else 0xFF3A3A4E.toInt()
                    val cell = android.widget.LinearLayout(this).apply {
                        orientation = android.widget.LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL
                        // Pulsar a una persona: sus otras películas y series (las de tu biblioteca, primero).
                        isClickable = true
                        setOnClickListener { showPersonTitles(p[1], p.getOrNull(4)?.toIntOrNull() ?: 0) { dialog.dismiss() } }
                    }
                    val frame = android.widget.FrameLayout(this).apply {
                        background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(cCard); setStroke(dp(2), ring) }
                        setPadding(dp(3), dp(3), dp(3), dp(3))
                    }
                    val face = android.widget.ImageView(this).apply {
                        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                        clipToOutline = true
                        outlineProvider = object : android.view.ViewOutlineProvider() {
                            override fun getOutline(v: android.view.View, o: android.graphics.Outline) { o.setOval(0, 0, v.width, v.height) }
                        }
                        setImageResource(android.R.drawable.ic_menu_myplaces)
                        setColorFilter(0xFF6B6B80.toInt())
                    }
                    if (p[3].isNotEmpty()) { face.clearColorFilter(); face.load(p[3]) }
                    frame.addView(face, android.widget.FrameLayout.LayoutParams(dp(68), dp(68)))
                    cell.addView(frame, lp(WRAP, WRAP))
                    cell.addView(TextView(this).apply {
                        text = p[1]; textSize = 13f; setTextColor(cText); gravity = android.view.Gravity.CENTER; maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }, lp(dp(88), WRAP, t = 6))
                    val sub = if (isDir) getString(R.string.info_director_label) else p[2]
                    if (sub.isNotEmpty()) cell.addView(TextView(this).apply {
                        text = sub; textSize = 11f; gravity = android.view.Gravity.CENTER; maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setTextColor(if (isDir) 0xFFFFC107.toInt() else cMuted)
                        if (isDir) typeface = android.graphics.Typeface.create(typeface, android.graphics.Typeface.BOLD)
                    }, lp(dp(88), WRAP, t = 1))
                    strip.addView(cell, lp(WRAP, WRAP, l = 4, r = 4))
                }
                hs.addView(strip)
                col.addView(hs, lp(MATCH, WRAP))
            }
            val credits = StringBuilder()
            if (people.isEmpty()) info.director?.takeIf { it.isNotBlank() }?.let {
                credits.append(getString(if (info.isTv) R.string.cine_creator else R.string.cine_director)).append(": ").append(it)
            }
            if (people.isEmpty() && info.cast.isNotEmpty()) {
                if (credits.isNotEmpty()) credits.append("\n\n")
                credits.append(getString(R.string.cine_cast)).append(": ").append(info.cast.joinToString(", "))
            }
            if (credits.isNotEmpty()) col.addView(TextView(this).apply {
                text = credits.toString()
                textSize = 13f
                setTextColor(cMuted)
                setLineSpacing(0f, 1.2f)
            }, lp(MATCH, WRAP, l = 24, t = 14, r = 24))
        }

        // ---- Serie: temporadas en desplegable + capítulos de la temporada elegida ----
        if (series) {
            val seasons = eps.groupBy { it.first }.toSortedMap()
            val epsBox = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
            lateinit var seasonBtn: TextView
            fun seasonLabel(s: Int): String =
                getString(R.string.info_season_btn, s, seasons[s]?.map { watchKey(it.third) }?.distinct()?.size ?: 0)
            fun fillEpisodes() {
                epsBox.removeAllViews()
                val list = seasons[season].orEmpty().sortedBy { it.second }
                val grid = android.widget.GridLayout(this).apply { columnCount = 5 }
                for ((_, ep, m) in list) {
                    val seen = isSeen(m)
                    val isNext = nextUnseen != null && nextUnseen.third.messageId == m.messageId
                    val b = pill(
                        String.format(java.util.Locale.US, "%02d", ep) + (if (seen) " ✓" else ""),
                        if (isNext) 0x33000000 or (accent and 0x00FFFFFF) else cCard,
                        if (seen) cMuted else cText, sizeSp = 14f, heightDp = 44,
                        stroke = if (isNext) 2 else 0, strokeColor = accent
                    ) { play(m) }
                    b.alpha = if (seen) 0.6f else 1f
                    b.setPadding(0, 0, 0, 0)
                    b.setOnLongClickListener {
                        val now = !isSeen(m)
                        TgWatched.set(this, watchKey(m), now)
                        Toast.makeText(this, if (now) R.string.tgw_marked else R.string.tgw_unmarked, Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                        showMovieInfo(options, query, thumbId, season)
                        rerenderMarks()
                        true
                    }
                    val glp = android.widget.GridLayout.LayoutParams(
                        android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f),
                        android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
                    ).apply { width = 0; height = dp(44); setMargins(dp(3), dp(3), dp(3), dp(3)) }
                    grid.addView(b, glp)
                }
                epsBox.addView(grid, lp(MATCH, WRAP))
            }
            if (seasons.isNotEmpty()) {
                seasonBtn = pill(seasonLabel(season) + "  ▾", cCard, stroke = 1, strokeColor = 0x40FFFFFF, sizeSp = 15f, heightDp = 48) {
                    val keys = seasons.keys.toList()
                    val names = keys.map { seasonLabel(it).removeSuffix(" ▾") }
                    AlertDialog.Builder(this)
                        .setTitle(R.string.info_seasons)
                        .setSingleChoiceItems(names.toTypedArray(), keys.indexOf(season).coerceAtLeast(0)) { d, which ->
                            season = keys[which]
                            seasonBtn.text = seasonLabel(season) + "  ▾"
                            fillEpisodes()
                            d.dismiss()
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
                col.addView(seasonBtn, lp(MATCH, dp(48), l = 20, t = 22, r = 20))
                col.addView(epsBox, lp(MATCH, WRAP, l = 17, t = 10, r = 17))
                fillEpisodes()
            }
            for ((i, m) in others.withIndex()) col.addView(
                pill(optionLabel(m, i + 1, others.size > 1), cCard, sizeSp = 14f, heightDp = 46) { play(m) },
                lp(MATCH, dp(46), l = 20, t = 8, r = 20)
            )
        }
        col.addView(android.view.View(this), lp(MATCH, dp(28)))

        val scroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(col)
        }
        val root = android.widget.FrameLayout(this).apply {
            background = shape(cBg, 22)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            addView(scroll, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
            addView(TextView(this@TelegramAccountActivity).apply {
                text = "✕"
                textSize = 18f
                setTextColor(cText)
                gravity = android.view.Gravity.CENTER
                background = focusBg(0x99000000.toInt(), 20)
                isFocusable = true
                isClickable = true
                setOnClickListener { dialog.dismiss() }
            }, android.widget.FrameLayout.LayoutParams(dp(40), dp(40), android.view.Gravity.TOP or android.view.Gravity.END).apply { setMargins(0, dp(12), dp(12), 0) })
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0x00000000))
            setLayout((resources.displayMetrics.widthPixels * 0.95f).toInt(), (resources.displayMetrics.heightPixels * 0.92f).toInt())
            setDimAmount(0.75f)
        }
        dialog.show()
        playBtn.requestFocus()
        val fallbackPreview = { attachPreview(header, dialog, playTarget?.third ?: options.firstOrNull { it.fileId != null && it.size > 0 }) }
        if (isTvDevice && info != null) attachImdbPreview(header, dialog, info, fallbackPreview)
        else if (!trailerKey.isNullOrBlank()) attachTrailerPreview(header, dialog, trailerKey, fallbackPreview) else fallbackPreview()
        applyLogo(info?.title ?: query, info?.year, if (info != null) info.isTv else null, titleTv, logoIv, dialog)
    }

    private fun optionButton(m: TgMessage, n: Int, multiple: Boolean, onClick: () -> Unit): android.widget.Button {
        val density = resources.displayMetrics.density
        return android.widget.Button(this).apply {
            text = optionLabel(m, n, multiple)
            isAllCaps = false
            setOnClickListener { onClick() }
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins((16 * density).toInt(), (4 * density).toInt(), (16 * density).toInt(), (4 * density).toInt()) }
        }
    }

    /** Sin ficha de TMDb: una sola versión se reproduce directa; si hay varias, se elige cuál ver. */
    private fun chooseVideoOption(options: List<TgMessage>, query: String, thumbId: Int = 0) {
        if (options.size <= 1) {
            options.firstOrNull()?.let { playVideo(it) }
            return
        }
        val b = AlertDialog.Builder(this)
            .setTitle(query.ifEmpty { titleOf(options[0]) })
            .setItems(options.mapIndexed { i, m -> optionLabel(m, i + 1, true) }.toTypedArray()) { _, which -> playVideo(options[which]) }
            .setNeutralButton(R.string.tgfwd_action) { _, _ -> forwardVideoOptions(options, query) }
        if (query.isNotEmpty()) {
            b.setNegativeButton(R.string.tgcover_btn) { _, _ ->
                showChangeCover(query) { onVideoClick(options, query, thumbId) }
            }
        }
        b.show()
    }

    /**
     * Cambiar la carátula, el nombre y el año de un vídeo a mano: se puede corregir el nombre y el año
     * para buscar de nuevo, y al tocar una de las opciones encontradas queda fijada. [after] se llama al cerrar.
     */
    private fun showChangeCover(query: String, after: () -> Unit) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val (cleanName, cleanYear) = MovieInfo.cleanTitle(query)
        val col = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val nameEt = android.widget.EditText(this).apply {
            hint = getString(R.string.tgcover_name)
            setText(cleanName)
            setSingleLine()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        val yearEt = android.widget.EditText(this).apply {
            hint = getString(R.string.tgcover_year)
            setText(cleanYear ?: "")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(android.text.InputFilter.LengthFilter(4))
            setSingleLine()
        }
        val searchBtn = android.widget.Button(this).apply {
            text = getString(R.string.tgcover_search)
            isAllCaps = false
        }
        val status = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(8), 0, dp(4))
        }
        val results = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        val resetBtn = android.widget.Button(this).apply {
            text = getString(R.string.tgcover_reset)
            isAllCaps = false
        }
        col.addView(resetBtn)
        col.addView(nameEt)
        col.addView(yearEt)
        col.addView(searchBtn)
        col.addView(status)
        col.addView(results)
        var dialog: AlertDialog? = null
        var seq = 0
        var finished = false
        fun closeWith() {
            if (finished) return
            finished = true
            after()
        }
        fun search() {
            val name = nameEt.text.toString().trim()
            if (name.isEmpty()) return
            val year = yearEt.text.toString().trim().takeIf { it.length == 4 }
            val mine = ++seq
            results.removeAllViews()
            status.text = getString(R.string.tgcover_searching)
            MovieInfo.candidates(this, name, year) { list ->
                runOnUiThread {
                    if (isFinishing || isDestroyed || mine != seq || dialog?.isShowing != true) return@runOnUiThread
                    status.text = if (list.isEmpty()) getString(R.string.tgcover_none) else getString(R.string.tgcover_pick)
                    for (c in list) {
                        val row = android.widget.LinearLayout(this).apply {
                            orientation = android.widget.LinearLayout.HORIZONTAL
                            setPadding(0, dp(6), 0, dp(6))
                            isClickable = true
                            isFocusable = true
                            setBackgroundResource(android.R.drawable.list_selector_background)
                        }
                        val img = android.widget.ImageView(this).apply {
                            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                            setBackgroundColor(0xFF222222.toInt())
                            layoutParams = android.widget.LinearLayout.LayoutParams(dp(64), dp(96))
                        }
                        c.info.posterUrl?.let { img.load(it) }
                        val tv = TextView(this).apply {
                            val head = c.info.title + (c.info.year?.let { " ($it)" } ?: "")
                            val kind = getString(if (c.info.isTv) R.string.tgcover_kind_tv else R.string.tgcover_kind_movie)
                            val over = c.info.overview?.take(110)?.let { "\n$it…" } ?: ""
                            text = "$head\n$kind$over"
                            textSize = 13f
                            setPadding(dp(12), 0, 0, 0)
                            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        row.addView(img)
                        row.addView(tv)
                        row.setOnClickListener {
                            row.isEnabled = false
                            MovieInfo.applyChoice(this, query, c) {
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    mediaAdapter.infoLoaded(query)
                                    chatAdapter.infoLoaded(query)
                                    Toast.makeText(this, R.string.tgcover_done, Toast.LENGTH_SHORT).show()
                                    dialog?.dismiss()
                                }
                            }
                        }
                        results.addView(row)
                    }
                }
            }
        }
        searchBtn.setOnClickListener { search() }
        resetBtn.setOnClickListener {
            resetBtn.isEnabled = false
            infoRequested.remove(query)
            MovieInfo.reset(this, query) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    mediaAdapter.infoLoaded(query)
                    chatAdapter.infoLoaded(query)
                    Toast.makeText(this, R.string.tgcover_reset_done, Toast.LENGTH_SHORT).show()
                    dialog?.dismiss()
                }
            }
        }
        nameEt.setOnEditorActionListener { _, _, _ -> search(); true }
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.tgcover_title)
            .setView(android.widget.ScrollView(this).apply { addView(col) })
            .setNegativeButton(R.string.channel_check_close, null)
            .setOnDismissListener { closeWith() }
            .show()
        search()
    }

    /** Reenviar un vídeo: si tiene varias versiones, primero se elige cuál. */
    private fun forwardVideoOptions(options: List<TgMessage>, query: String) {
        if (options.size <= 1) {
            options.firstOrNull()?.let { forwardMessage(it) }
            return
        }
        AlertDialog.Builder(this)
            .setTitle(query.ifEmpty { titleOf(options[0]) })
            .setItems(options.mapIndexed { i, m -> optionLabel(m, i + 1, true) }.toTypedArray()) { _, which -> forwardMessage(options[which]) }
            .show()
    }

    /** Reproduce siempre directamente (sin descargar antes). */
    private fun playVideo(m: TgMessage, queue: List<TgMessage> = emptyList()) {
        when {
            isRarPart(m) -> playRar(m) // vídeo en RAR: lee todas las partes y lo reproduce como uno
            m.kind == "linkvideo" -> m.links.firstOrNull()?.let { playLinkVideo(it) }
            m.fileId == null -> Toast.makeText(this, R.string.tg_nothing_to_play, Toast.LENGTH_SHORT).show()
            m.size > 0 -> streamPlay(m, queue)
            else -> downloadAndPlay(m) // Telegram no dio el tamaño: no se puede emitir, se descarga solo en este caso
        }
    }

    /**
     * Filmografía de una persona: primero lo que tienes en la biblioteca (pulsar abre su ficha),
     * después el resto de sus obras conocidas.
     */
    private fun showPersonTitles(name: String, personId: Int, closeSheet: () -> Unit) {
        Toast.makeText(this, getString(R.string.person_loading, name), Toast.LENGTH_SHORT).show()
        MovieInfo.filmography(this, personId, name) { credits ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (credits.isEmpty()) {
                    Toast.makeText(this, R.string.person_none, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val groups = libraryMessages().groupBy { nameKey(searchTitle(it)) }
                val mine = ArrayList<Pair<MovieInfo.Credit, List<TgMessage>>>()
                val other = ArrayList<MovieInfo.Credit>()
                for (c in credits) {
                    val k = nameKey(c.title)
                    val opts = if (k.length >= 2) groups[k] else null
                    if (opts != null) mine.add(c to opts) else other.add(c)
                }
                fun label(c: MovieInfo.Credit) = c.title + (c.year?.let { " ($it)" } ?: "") + (if (c.isTv) "  📺" else "")
                val labels = ArrayList<String>()
                mine.forEach { labels.add("▶ " + label(it.first)) }
                other.forEach { labels.add("· " + label(it)) }
                val title = if (mine.isEmpty()) getString(R.string.person_title_none, name)
                else getString(R.string.person_title, name, mine.size)
                AlertDialog.Builder(this)
                    .setTitle(title)
                    .setItems(labels.toTypedArray()) { _, which ->
                        if (which < mine.size) {
                            val (c, opts) = mine[which]
                            closeSheet()
                            val th = opts.firstOrNull { it.thumbId != 0 }?.thumbId ?: 0
                            onVideoClick(opts, searchTitle(opts[0]), th)
                        } else {
                            Toast.makeText(this, R.string.person_not_in_lib, Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton(R.string.channel_check_close, null)
                    .show()
            }
        }
    }

    /** Pulsar un vídeo: con información, ficha con carátula y "Ver"; sin ella, se reproduce directamente (o se elige versión). */
    private fun onVideoClick(options: List<TgMessage>, query: String, thumbId: Int) {
        if ((query.isNotEmpty() && MovieInfo.peek(this, query) != null) || isSeriesGroup(options)) showMovieInfo(options, query, thumbId)
        else chooseVideoOption(options, query, thumbId)
    }

    /** Pulsación larga: guarda o quita el vídeo (con todas sus versiones) de la carpeta "Vídeos". */
    private fun toggleVideoFav(options: List<TgMessage>, query: String, thumbId: Int) {
        val wasFav = options.any { TelegramAccountPrefs.isVideoFavorite(this, it.chatId, it.messageId) }
        for (m in options) {
            val isFav = TelegramAccountPrefs.isVideoFavorite(this, m.chatId, m.messageId)
            if (isFav == wasFav) TelegramAccountPrefs.toggleVideoFavorite(this, m, query, thumbId)
        }
        Toast.makeText(this, if (!wasFav) R.string.tgvid_fav_added else R.string.tgvid_fav_removed, Toast.LENGTH_SHORT).show()
        com.example.superplayer.widget.HomeWidgetProvider.refreshAll(this)
        if (currentChat == null && chatFilter == VIDEO_TAB && !searching) renderVideoFavs()
        else if (currentChat == null && chatFilter == LIB_TAB && !searching) renderLibrary()
        else if (mediaMode && currentChat != null && !searching) renderMedia(auto = false)
    }

    /** Pestaña "Vídeos": solo los vídeos marcados como favoritos, en miniaturas (versiones del mismo vídeo juntas). */
    private fun renderVideoFavs() {
        val f = videoFolder
        updateBack()
        if (f == null) renderVideoFolders() else renderVideoCollection(f)
    }

    /** Inicio de la pestaña Vídeos: favoritos, tus carpetas y "nueva carpeta". */
    private fun renderVideoFolders() {
        useList()
        val rows = ArrayList<Row>()
        val favCount = TelegramAccountPrefs.videoFavorites(this).size
        rows.add(Row(getString(R.string.tgfold_favs), getString(R.string.tgfold_count, favCount)) {
            videoFolder = ""
            renderVideoFavs()
        })
        for (name in TelegramAccountPrefs.videoFolders(this)) {
            val n = TelegramAccountPrefs.folderVideos(this, name).size
            rows.add(Row("📁 $name", getString(R.string.tgfold_count, n), null, null, { manageFolder(name) }) {
                videoFolder = name
                renderVideoFavs()
            })
        }
        rows.add(Row(getString(R.string.tgfold_new), getString(R.string.tgfold_new_hint)) {
            promptNewFolder { }
        })
        adapter.submit(rows)
        binding.emptyView.visibility = View.GONE
        focusItemIfTv()
    }

    /** Miniaturas de los vídeos de favoritos ([folder] == "") o de una carpeta propia. */
    private fun renderVideoCollection(folder: String) {
        useGrid()
        val isFav = folder.isEmpty()
        title = if (isFav) getString(R.string.tgfold_favs) else "📁 $folder"
        val entries = if (isFav) TelegramAccountPrefs.videoFavorites(this) else TelegramAccountPrefs.folderVideos(this, folder)
        val items = ArrayList<MediaItem>()
        val groups = LinkedHashMap<String, MutableList<Triple<TgMessage, Int, String>>>()
        for (o in entries) {
            val m = TgMessage.fromJson(o)
            val q = o.optString("q")
            val name = q.ifEmpty { titleOf(m).ifEmpty { m.chatTitle } }
            val k = nameKey(name).ifEmpty { "id${m.messageId}" }
            groups.getOrPut(k) { ArrayList() }.add(Triple(m, o.optInt("th", 0), q))
        }
        for ((k, list) in groups) {
            val options = list.map { it.first }.sortedBy { it.messageId }
            val th = list.firstOrNull { it.second != 0 }?.second ?: 0
            val q = list[0].third
            val lead = list[0].first
            val name = q.ifEmpty { titleOf(lead).ifEmpty { lead.chatTitle } }
            val mark = if (isFav) "★" else "📁"
            items.add(MediaItem(key = "fav:$folder:$k", caption = name, meta = lead.chatTitle, thumbFileId = th,
                badge = if (options.size > 1) "▶ ×${options.size} $mark" else "▶ $mark", messageId = lead.messageId, query = q,
                options = options, pairedImage = th != 0 && q.isEmpty(), // con título: manda la carátula de TMDb (igual que la ficha)
                onLong = { if (isFav) toggleVideoFav(options, q, th) else removeFromFolder(folder, options, q, th) }) { onVideoClick(options, q, th) })
        }
        mediaAdapter.submit(items)
        binding.emptyView.text = getString(R.string.tgvid_empty)
        binding.emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        focusItemIfTv()
    }

    /** Clave de «visto»: el capítulo (serie + temporada + número) o la película, igual para todas sus copias y versiones. */
    private fun watchKey(m: TgMessage): String {
        val ep = epOf(m)
        return if (ep != null) "s:${nameKey(ep.series)}:${ep.season}x${ep.episode}"
        else "m:" + nameKey(libTitle(m)).ifEmpty { "${m.chatId}:${m.messageId}" }
    }

    private fun isSeen(m: TgMessage) = TgWatched.isWatched(this, watchKey(m))

    private var seenVersion = TgWatched.version
    private var resumeVersion = TgResume.version

    /** Título legible de un vídeo para la biblioteca: sin extensión, puntos/guiones bajos ni etiquetas de calidad (1080p, WEB-DL…). */
    private fun libTitle(m: TgMessage): String {
        if (isRarPart(m)) return rarTitle(m)
        val raw = cleanName(titleOf(m)).replace('_', ' ').replace('.', ' ')
        return raw.replace(reRarNoise, " ").replace(reSpaces, " ").trim(' ', '-')
    }

    /**
     * Pestaña Biblioteca: los vídeos de las fuentes elegidas, de todos los canales juntos. Las series se agrupan
     * por nombre (todos sus capítulos en una sola miniatura, con temporadas y capítulos en su ficha) y las
     * películas por título (las versiones del mismo título también se juntan). La carátula sale de TMDb.
     */
    private var libRenderSeq = 0

    /** Una entrada de la biblioteca con lo que cuesta calcular (episodio, título, clave de visto) hecho una sola vez. */
    private class LibRow(val m: TgMessage, val th: Int, val ep: EpInfo?, val name: String, val key: String, val seenKey: String)

    private class LibResult(val items: List<MediaItem>, val pool: List<String>)

    /**
     * Pestaña Biblioteca: los vídeos de las fuentes elegidas, de todos los canales juntos. Las series se agrupan
     * por nombre y las películas por título (versiones juntas); la carátula sale de TMDb. Con miles de vídeos el
     * trabajo (leer el índice, agrupar, filtrar) se hace en segundo plano y la pantalla solo recibe el resultado.
     */
    private fun renderLibrary() {
        useGrid()
        title = rootTitle() + (if (filtersActive()) " · " + getString(R.string.tglib_f_active) else "")
        val seq = ++libRenderSeq
        if (libEntries == null) {
            binding.emptyView.text = getString(R.string.tgacc_loading)
            binding.emptyView.visibility = View.VISIBLE
        }
        val type = libFilter
        Thread {
            var result: LibResult? = null
            try {
                result = buildLibrary(type)
            } catch (e: Exception) {
                // se deja la pantalla como estaba
            } catch (e: OutOfMemoryError) {
                libEntries = null
            }
            val res = result
            runOnUiThread {
                if (isFinishing || isDestroyed || seq != libRenderSeq) return@runOnUiThread
                if (!(currentChat == null && chatFilter == LIB_TAB && !searching)) return@runOnUiThread
                if (res == null) {
                    binding.emptyView.text = getString(R.string.tglib_empty)
                    binding.emptyView.visibility = View.VISIBLE
                    return@runOnUiThread
                }
                filterPool = res.pool
                prefetchInfo(res.pool.take(200))
                mediaAdapter.submit(res.items)
                binding.emptyView.text = getString(R.string.tglib_empty)
                binding.emptyView.visibility = if (res.items.isEmpty() && !libScanning) View.VISIBLE else View.GONE
                updateFilterRow()
                focusItemIfTv()
                notifyWishFound() // al abrir la biblioteca: avisa de lo de la lista que ya esté
                if (!libAutoTried && !libScanning && TgLibrary.sources(this).isNotEmpty() && TgLibrary.isStale(this)) {
                    libAutoTried = true
                    libScan()
                }
            }
        }.start()
    }

    private fun buildLibrary(type: Int, query: String = ""): LibResult {
        val nquery = if (query.isEmpty()) "" else normalize(query)
        val entries = libEntries ?: TgLibrary.load(this).also { libEntries = it }
        val hidden = TgLibrary.hidden(this)
        val favKeys = HashSet<Pair<Long, Long>>()
        for (o in TelegramAccountPrefs.videoFavorites(this)) favKeys.add(o.optLong("c") to o.optLong("m"))
        val seenSet = HashSet<String>()
        val rows = ArrayList<LibRow>(entries.size)
        // Los RAR: de cada vídeo se queda solo la parte 1 (o la de número más bajo).
        fun rarKey(m: TgMessage) = m.chatId.toString() + "|" + RarVolumes.baseName(m.fileName.orEmpty()).lowercase()
        val rarMin = HashMap<String, Int>()
        for (e in entries) if (isRarPart(e.first)) {
            val k = rarKey(e.first)
            val i = RarVolumes.index(e.first.fileName.orEmpty())
            rarMin[k] = minOf(rarMin[k] ?: Int.MAX_VALUE, i)
        }
        for (e in entries.sortedByDescending { it.first.date }) {
            val m = e.first
            if (!((isVideoMsg(m) && isMovieFile(m)) || isRarPart(m)) || TgLibrary.keyOf(m) in hidden) continue
            if (isRarPart(m) && RarVolumes.index(m.fileName.orEmpty()) != rarMin[rarKey(m)]) continue
            val ep = epOf(m)
            val key: String
            val name: String
            val seenKey: String
            if (ep != null) {
                val nk = nameKey(ep.series)
                key = "s:$nk"
                name = ep.series
                seenKey = "s:$nk:${ep.season}x${ep.episode}"
            } else {
                val t = withLink(libTitle(m), m)
                val nk = nameKey(t)
                key = if (nk.length >= 2) "m:$nk" else "id${m.chatId}:${m.messageId}"
                name = t
                seenKey = "m:" + nk.ifEmpty { "${m.chatId}:${m.messageId}" }
            }
            if (nquery.isNotEmpty() && !normalize(name + " " + titleOf(m) + " " + m.fileName.orEmpty()).contains(nquery)) continue
            if (TgWatched.isWatched(this, seenKey)) seenSet.add(seenKey)
            rows.add(LibRow(m, e.second, ep, name, key, seenKey))
        }
        val groups = LinkedHashMap<String, MutableList<LibRow>>()
        for (r in rows) groups.getOrPut(r.key) { ArrayList() }.add(r)
        val pool = ArrayList<String>(groups.size)
        for ((_, list) in groups) list[0].name.takeIf { it.length >= 2 }?.let { pool.add(it) }
        val items = ArrayList<MediaItem>()
        // «Seguir viendo»: lo que se dejó a medias, lo último primero y por delante de todo.
        if (type == 0 && !filtersActive() && query.isEmpty()) {
            for (e in TgResume.getAll(this).take(12)) {
                val m = e.message
                val ep = epOf(m)
                val name = if (ep != null) "${ep.series} ${ep.season}x${"%02d".format(ep.episode)}" else libTitle(m).ifEmpty { titleOf(m) }
                val q = withLink(ep?.series ?: libTitle(m), m).takeIf { it.length >= 2 }.orEmpty() // para la carátula de TMDb, como en la ficha
                val epTag = if (ep != null) "${ep.season}x${"%02d".format(ep.episode)} · " else ""
                items.add(MediaItem(key = "cont:${e.key}", select = listOf(m), caption = name,
                    meta = epTag + getString(R.string.tg_continue_label), thumbFileId = e.thumb,
                    badge = getString(R.string.tg_continue_badge, formatClock(e.posMs), formatClock(e.durMs)),
                    messageId = m.messageId, query = q, pairedImage = false,
                    onLong = {
                        AlertDialog.Builder(this).setTitle(name)
                            .setItems(arrayOf(getString(R.string.tg_continue_remove))) { _, _ ->
                                TgResume.remove(this, e.key)
                                renderLibrary()
                            }.show()
                    }) { streamPlay(m) })
            }
        }
        for ((k, list) in groups) {
            val isSeries = k.startsWith("s:")
            if ((type == 1 && !isSeries) || (type == 2 && isSeries)) continue
            val q = list[0].name.takeIf { it.length >= 2 }.orEmpty()
            if (!passesFilters(q, list[0].m.date)) continue
            val sorted = if (isSeries) list.sortedWith(compareBy({ it.ep?.season ?: 0 }, { it.ep?.episode ?: 0 }, { it.m.messageId }))
            else list.sortedBy { it.m.messageId }
            val options = sorted.map { it.m }
            val th = list.firstOrNull { it.th != 0 }?.th ?: 0
            val lead = list[0].m
            val fav = options.any { (it.chatId to it.messageId) in favKeys }
            val episodes = list.distinctBy { it.seenKey }.size
            val allSeen = list.all { it.seenKey in seenSet }
            val badge = (if (isSeries) "📺 " + getString(R.string.tglib_eps, episodes) else if (options.size > 1) "▶ ×${options.size}" else "▶") +
                (if (fav) " ★" else "") + (if (allSeen) " ✓" else "")
            val chatNames = list.map { it.m.chatTitle }.filter { it.isNotEmpty() }.distinct()
            val meta = chatNames.firstOrNull().orEmpty() + (if (chatNames.size > 1) " +${chatNames.size - 1}" else "")
            items.add(MediaItem(key = "lib:$k", select = options, caption = q.ifEmpty { titleOf(lead) }, meta = meta, thumbFileId = th,
                badge = badge, messageId = lead.messageId, query = q, options = options, pairedImage = false,
                onLong = { toggleVideoFav(options, q, th) }) { onVideoClick(options, q, th) })
        }
        return LibResult(items, pool)
    }

    /** Elegir de qué canales y grupos se alimenta la biblioteca: con buscador y un botón para ver solo los favoritos. */
    private fun showLibSources() {
        val all = chats.filter { it.kind == "channel" || it.kind == "group" || it.kind == "forum" }.sortedBy { normalize(it.title) }
        if (all.isEmpty()) {
            Toast.makeText(this, R.string.tglib_sources_none, Toast.LENGTH_SHORT).show()
            return
        }
        val sel = TgLibrary.sources(this).toMutableSet()
        val favs = TelegramAccountPrefs.favoriteChats(this)
        var onlyFavs = false
        var shown: List<TgChat> = all
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val search = android.widget.EditText(this).apply {
            hint = getString(R.string.tglib_src_search)
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val favBtn = android.widget.Button(this).apply {
            text = getString(R.string.tglib_src_favs)
            isAllCaps = false
        }
        val count = TextView(this).apply {
            setPadding(dp(4), dp(2), dp(4), dp(2))
            textSize = 12f
        }
        val list = android.widget.ListView(this).apply {
            choiceMode = android.widget.ListView.CHOICE_MODE_MULTIPLE
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(360)
            )
        }
        fun rebuild() {
            val q = normalize(search.text.toString().trim())
            shown = all.filter { (!onlyFavs || it.id in favs) && (q.isEmpty() || normalize(it.title).contains(q)) }
            list.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, shown.map { it.title })
            shown.forEachIndexed { i, c -> list.setItemChecked(i, c.id in sel) }
            count.text = getString(R.string.tglib_src_count, sel.size)
            favBtn.alpha = if (onlyFavs) 1f else 0.6f
        }
        list.setOnItemClickListener { _, _, pos, _ ->
            val c = shown.getOrNull(pos) ?: return@setOnItemClickListener
            if (list.isItemChecked(pos)) sel.add(c.id) else sel.remove(c.id)
            count.text = getString(R.string.tglib_src_count, sel.size)
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) { rebuild() }
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
        })
        favBtn.setOnClickListener {
            if (!onlyFavs && favs.isEmpty()) {
                Toast.makeText(this, R.string.tgacc_no_favs, Toast.LENGTH_SHORT).show()
            } else {
                onlyFavs = !onlyFavs
                rebuild()
            }
        }
        val top = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(search)
            addView(favBtn)
        }
        val col = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(top)
            addView(count)
            addView(list)
        }
        rebuild()
        AlertDialog.Builder(this)
            .setTitle(R.string.tglib_sources_title)
            .setView(col)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                TgLibrary.setSources(this, sel)
                libAutoTried = true
                libScan()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---- Filtros (género y novedades), comunes a la biblioteca, la galería de un chat y el buscador ----

    private fun filtersActive() = filterGenre.isNotEmpty() || filterNov != 0 || filterYear.isNotEmpty() || filterTheme.isNotEmpty()

    private fun setFilterRowsVisible(v: Boolean) {
        val vis = if (v) View.VISIBLE else View.GONE
        binding.tgGenreScroll.visibility = vis
        binding.tgThemeScroll.visibility = View.GONE
    }

    /** Año de estreno: el de la ficha si ya se conoce; si no, el que trae el propio título. */
    private fun yearOf(title: String): String? = MovieInfo.peek(this, title)?.year?.takeIf { it.length == 4 } ?: MovieInfo.cleanTitle(title).second

    /** Épocas del año / temáticas: palabra clave -> expresión que se busca en el título, la sinopsis y el género. */
    private val themes: List<Pair<String, Regex>> by lazy {
        fun r(p: String) = Regex("(?i)($p)")
        listOf(
            "🎃 " + getString(R.string.tglib_t_halloween) to r("halloween|bruj|vampir|zombi|fantasm|monstru|demoni|diablo|exorcis|maldici|embrujad|pose[ií]d|terror|miedo|sobrenatural|witch|ghost|haunt|monster|demon|horror|slasher|[^a-z]orco"),
            "🎄 " + getString(R.string.tglib_t_xmas) to r("navidad|navide[ñn]|pap[aá] noel|santa claus|reyes magos|christmas|nochebuena|grinch|trineo|elfo|nochevieja|invierno m[aá]gico"),
            "💘 " + getString(R.string.tglib_t_valentine) to r("san valent[ií]n|valentine|enamorad|romance|boda|noviazgo|historia de amor|comedia rom[aá]ntica"),
            "🏖 " + getString(R.string.tglib_t_summer) to r("verano|playa|vacaciones|summer|beach|surf|crucero|isla"),
            "✝ " + getString(R.string.tglib_t_easter) to r("semana santa|pascua|jes[uú]s|resurrecci|biblia|b[ií]blic|mois[eé]s|easter|nazaret|apostol|pasi[oó]n de cristo"),
            "🎖 " + getString(R.string.tglib_t_ww2) to r("segunda guerra|guerra mundial|nazi|holocausto|world war|wwii|hitler|d-day|normand[ií]a|1939|1940|1941|1942|1943|1944|1945"),
            "🏰 " + getString(R.string.tglib_t_medieval) to r("medieval|edad media|rey arturo|caballero|knight|vikingo|viking|castillo|cruzad|templari|robin hood|dragones|drag[oó]n"),
            "🤠 " + getString(R.string.tglib_t_western) to r("western|far west|oeste|vaquero|cowboy|sheriff|sheri[ff]|pistolero|apache")
        )
    }

    private fun themeMatches(theme: String, title: String): Boolean {
        val re = themes.firstOrNull { it.first == theme }?.second ?: return false
        val info = MovieInfo.peek(this, title)
        if (re.containsMatchIn(title)) return true
        if (info == null) return false
        return re.containsMatchIn(info.title + " " + (info.genre ?: "") + " " + (info.overview ?: "") + " " + (info.tagline ?: ""))
    }

    /** Título para buscar la ficha de un vídeo del buscador: nombre de la serie o título limpio de la película. */
    private fun searchTitle(m: TgMessage): String = withLink(epOf(m)?.series ?: libTitle(m), m)

    /**
     * Si el mensaje trae un enlace de IMDb o TMDb, se apunta para que la ficha salga de ese enlace y no de buscar por título.
     * Si el vídeo no tiene un título útil (por ejemplo, solo el enlace), el propio identificador del enlace hace de título.
     */
    private fun withLink(title: String, m: TgMessage): String {
        val t = m.text
        val hasLink = m.links.isNotEmpty() || m.linkSpans.isNotEmpty() || t.contains("imdb.com", true) || t.contains("themoviedb.org", true)
        if (!hasLink) return title
        val all = StringBuilder(t)
        for (l in m.links) all.append(' ').append(l)
        for (sp in m.linkSpans) all.append(' ').append(sp.url)
        val text = all.toString()
        val token = MovieInfo.hintFromText(text) ?: return title
        val use = if (title.trim().length < 2) token else title
        MovieInfo.noteLink(use, text)
        return use
    }

    /** ¿Encaja este título (con la fecha de su mensaje más reciente, en segundos) con los filtros activos? */
    private fun passesFilters(title: String, dateSec: Long): Boolean {
        if (filterNov != 0 && dateSec > 0) {
            val limit = when (filterNov) { 1 -> 86_400L; 2 -> 7 * 86_400L; else -> 30 * 86_400L }
            if (System.currentTimeMillis() / 1000 - dateSec > limit) return false
        }
        if (filterYear.isNotEmpty()) {
            val y = yearOf(title)?.toIntOrNull() ?: return false
            val ok = if (filterYear.endsWith("s")) y / 10 * 10 == filterYear.dropLast(1).toIntOrNull() else y == filterYear.toIntOrNull()
            if (!ok) return false
        }
        if (filterTheme.isNotEmpty()) {
            if (title.isEmpty() || !themeMatches(filterTheme, title)) return false
        }
        if (filterGenre.isNotEmpty()) {
            if (title.isEmpty()) return false
            val g = MovieInfo.peek(this, title)?.genre ?: return false
            if (g.split(",").none { it.trim().equals(filterGenre, ignoreCase = true) }) return false
        }
        return true
    }

    /** Pide las fichas (con su género) de estos títulos en segundo plano y repinta, sin saltos, según llegan. */
    private fun prefetchInfo(titles: List<String>) {
        var n = 0
        for (t in titles) {
            if (n >= 200) break
            if (t.isEmpty() || !infoRequested.add(t)) continue
            if (!MovieInfo.needsFetch(this, t)) continue
            n++
            MovieInfo.request(this, t) { found ->
                if (found != null) runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    mediaAdapter.infoLoaded(t)
                    binding.root.removeCallbacks(filterRerun)
                    binding.root.postDelayed(filterRerun, 700)
                }
            }
        }
    }

    private fun filterRowVisible(): Boolean = state == TgAuthState.READY && (
        (currentChat == null && !searching && chatFilter == LIB_TAB) ||
            (currentChat != null && mediaMode && !showingTopics && !searching) ||
            (searching && searchResults.orEmpty().any { isVideoMsg(it) && isMovieFile(it) })
        )

    /** Elige una opción de una lista (la marcada lleva ✓); [onPick] recibe el índice. */
    private fun pickFrom(title: String, labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val shown = labels.mapIndexed { i, l -> if (i == selected) "✓  $l" else "      $l" }.toTypedArray()
        AlertDialog.Builder(this).setTitle(title).setItems(shown) { _, which -> onPick(which) }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    /** Una sola fila de botones desplegables: tipo (biblioteca), fecha y años, género y otras categorías (épocas). */
    private fun updateFilterRow() {
        if (!filterRowVisible()) {
            setFilterRowsVisible(false)
            return
        }
        val inLib = currentChat == null && !searching
        val box = binding.tgGenreChips
        val keepX = binding.tgGenreScroll.scrollX
        box.removeAllViews()
        fun chip(label: String, sel: Boolean, onClick: () -> Unit) = box.addView(makeChip(label, sel, onClick))
        if (filtersActive()) chip(getString(R.string.tglib_f_clear_chip), false) {
            libFilter = 0
            filterGenre = ""
            filterNov = 0
            filterYear = ""
            filterTheme = ""
            rerenderFiltered()
        }
        if (inLib) {
            val typeNames = listOf(getString(R.string.tglib_f_all), getString(R.string.tglib_f_series), getString(R.string.tglib_f_movies))
            chip("🎞 " + (if (libFilter == 0) getString(R.string.tglib_f_type) else typeNames[libFilter]) + " ▾", libFilter != 0) {
                pickFrom(getString(R.string.tglib_f_type), typeNames, libFilter) { libFilter = it; rerenderFiltered() }
            }
        }
        // Fecha: novedades + décadas + años, todo en un desplegable.
        val yc = HashMap<String, Int>()
        for (t in filterPool.take(800)) yearOf(t)?.toIntOrNull()?.let { yc[it.toString()] = (yc[it.toString()] ?: 0) + 1 }
        val decs = yc.keys.map { (it.toInt() / 10 * 10).toString() + "s" }.distinct().sortedDescending()
        val years = yc.keys.sortedDescending().take(80)
        val novNames = listOf(R.string.tglib_n_day, R.string.tglib_n_week, R.string.tglib_n_month).map { getString(it) }
        val dateLabel = listOfNotNull(
            if (filterNov in 1..3) novNames[filterNov - 1] else null,
            filterYear.ifEmpty { null }
        ).joinToString(" · ").ifEmpty { getString(R.string.tglib_f_date) }
        chip("📅 $dateLabel ▾", filterNov != 0 || filterYear.isNotEmpty()) {
            val labels = ArrayList<String>()
            val acts = ArrayList<() -> Unit>()
            labels.add(getString(R.string.tglib_n_all)); acts.add { filterNov = 0; filterYear = "" }
            novNames.forEachIndexed { i, n -> labels.add("🆕 $n"); acts.add { filterNov = i + 1 } }
            for (d in decs) { labels.add("📅 $d"); acts.add { filterYear = d } }
            for (y in years) { labels.add(y); acts.add { filterYear = y } }
            val cur = when {
                filterYear.isNotEmpty() -> labels.indexOf(if (filterYear.endsWith("s")) "📅 $filterYear" else filterYear)
                filterNov in 1..3 -> filterNov
                else -> 0
            }
            pickFrom(getString(R.string.tglib_f_date), labels, cur) { acts[it](); rerenderFiltered() }
        }
        // Género
        prefetchInfo(filterPool)
        val count = HashMap<String, Int>()
        for (t in filterPool.take(600)) MovieInfo.peek(this, t)?.genre?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()
            ?.forEach { count[it] = (count[it] ?: 0) + 1 }
        if (filterGenre.isNotEmpty()) count.putIfAbsent(filterGenre, 0)
        val genres = count.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { normalize(it.key) }).map { it.key }
        chip("🎭 " + (filterGenre.ifEmpty { getString(R.string.tglib_f_genre) }) + " ▾", filterGenre.isNotEmpty()) {
            val labels = listOf(getString(R.string.tglib_g_any)) + genres.map { "$it (${count[it] ?: 0})" }
            val cur = if (filterGenre.isEmpty()) 0 else genres.indexOfFirst { it.equals(filterGenre, true) } + 1
            pickFrom(getString(R.string.tglib_f_genre), labels, cur) { filterGenre = if (it == 0) "" else genres[it - 1]; rerenderFiltered() }
        }
        // Otras categorías: épocas del año y temáticas (van las últimas).
        chip("✨ " + (filterTheme.ifEmpty { getString(R.string.tglib_f_other) }) + " ▾", filterTheme.isNotEmpty()) {
            val labels = listOf(getString(R.string.tglib_g_all_cats)) + themes.map { it.first }
            val cur = if (filterTheme.isEmpty()) 0 else themes.indexOfFirst { it.first == filterTheme } + 1
            pickFrom(getString(R.string.tglib_f_other), labels, cur) { filterTheme = if (it == 0) "" else themes[it - 1].first; rerenderFiltered() }
        }
        setFilterRowsVisible(true)
        box.post { binding.tgGenreScroll.scrollTo(keepX, 0) }
    }

    /** Repinta la galería/biblioteca (sin tocar filtros) para que se vean las marcas de «visto» nuevas. */
    private fun rerenderMarks() {
        seenVersion = TgWatched.version
        if (searching || state != TgAuthState.READY) return
        if (currentChat == null && chatFilter == LIB_TAB) renderLibrary()
        else if (currentChat != null && mediaMode && !showingTopics) renderMedia(auto = false)
    }

    private fun rerenderFiltered() {
        when {
            searching -> renderSearch()
            currentChat == null && chatFilter == LIB_TAB -> renderLibrary()
            currentChat != null && mediaMode && !showingTopics -> renderMedia(auto = false)
        }
    }

    private fun showFilterDialog() {
        val inLib = currentChat == null && !searching
        prefetchInfo(filterPool)
        val genres = HashSet<String>()
        for (t in filterPool) MovieInfo.peek(this, t)?.genre?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.let { genres.addAll(it) }
        if (filterGenre.isNotEmpty()) genres.add(filterGenre)
        val genreOpts = listOf(getString(R.string.tglib_g_any)) + genres.sortedBy { normalize(it) }
        val novOpts = listOf(R.string.tglib_n_all, R.string.tglib_n_day, R.string.tglib_n_week, R.string.tglib_n_month).map { getString(it) }
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        fun spinner(opts: List<String>, sel: Int) = android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(this@TelegramAccountActivity, android.R.layout.simple_spinner_dropdown_item, opts)
            setSelection(sel.coerceAtLeast(0))
        }
        val col = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        fun label(res: Int) = TextView(this).apply {
            text = getString(res)
            textSize = 13f
            setPadding(0, dp(12), 0, dp(2))
        }
        var typeSp: android.widget.Spinner? = null
        if (inLib) {
            col.addView(label(R.string.tglib_f_type))
            typeSp = spinner(listOf(R.string.tglib_f_all, R.string.tglib_f_series, R.string.tglib_f_movies).map { getString(it) }, libFilter)
            col.addView(typeSp)
        }
        col.addView(label(R.string.tglib_f_genre))
        val genreSp = spinner(genreOpts, genreOpts.indexOf(filterGenre))
        col.addView(genreSp)
        col.addView(label(R.string.tglib_f_new))
        val novSp = spinner(novOpts, filterNov)
        col.addView(novSp)
        col.addView(TextView(this).apply {
            text = getString(R.string.tglib_f_hint)
            textSize = 11f
            setPadding(0, dp(14), 0, dp(4))
        })
        AlertDialog.Builder(this)
            .setTitle(R.string.tglib_filter_title)
            .setView(android.widget.ScrollView(this).apply { addView(col) })
            .setPositiveButton(R.string.tglib_f_apply) { _, _ ->
                typeSp?.let { libFilter = it.selectedItemPosition }
                filterGenre = if (genreSp.selectedItemPosition <= 0) "" else genreOpts[genreSp.selectedItemPosition]
                filterNov = novSp.selectedItemPosition
                rerenderFiltered()
            }
            .setNeutralButton(R.string.tglib_f_clear) { _, _ ->
                libFilter = 0
                filterGenre = ""
                filterNov = 0
                filterYear = ""
                filterTheme = ""
                rerenderFiltered()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---- Detector de duplicados ----

    private class Dup(val title: String, val msgs: List<TgMessage>)

    private fun libraryMessages(): List<TgMessage> =
        (libEntries ?: TgLibrary.load(this).also { libEntries = it }).map { it.first }.filter { isVideoMsg(it) && isMovieFile(it) }

    /** Mismo capítulo o misma película repetidos (en el mismo canal o en varios): la copia más grande, primero. */
    private fun findDuplicates(): List<Dup> {
        val hidden = TgLibrary.hidden(this)
        val map = LinkedHashMap<String, MutableList<TgMessage>>()
        val titles = HashMap<String, String>()
        for (m in libraryMessages()) {
            if (TgLibrary.keyOf(m) in hidden) continue
            val ep = epOf(m)
            val k: String
            if (ep != null) {
                k = "s:" + nameKey(ep.series) + ":${ep.season}x${ep.episode}"
                titles[k] = ep.series + String.format(java.util.Locale.US, " %dx%02d", ep.season, ep.episode)
            } else {
                val t = libTitle(m)
                val nk = nameKey(t)
                if (nk.length < 2) continue
                k = "m:$nk"
                titles.putIfAbsent(k, t)
            }
            map.getOrPut(k) { ArrayList() }.add(m)
        }
        return map.filter { e -> e.value.distinctBy { TgLibrary.keyOf(it) }.size >= 2 }
            .map { Dup(titles[it.key].orEmpty(), it.value.distinctBy { m -> TgLibrary.keyOf(m) }.sortedByDescending { m -> m.size }) }
            .sortedBy { normalize(it.title) }
    }

    private fun hideCopies(keep: List<Pair<TgMessage, List<TgMessage>>>) {
        val hidden = HashSet(TgLibrary.hidden(this))
        var n = 0
        for ((best, all) in keep) for (m in all) if (m.messageId != best.messageId || m.chatId != best.chatId) { if (hidden.add(TgLibrary.keyOf(m))) n++ }
        TgLibrary.setHidden(this, hidden)
        Toast.makeText(this, getString(R.string.tglib_dups_done, n), Toast.LENGTH_SHORT).show()
        if (chatFilter == LIB_TAB && currentChat == null && !searching) renderLibrary()
    }

    private fun showDuplicates() {
        val dups = findDuplicates()
        val hasHidden = TgLibrary.hidden(this).isNotEmpty()
        val b = AlertDialog.Builder(this).setTitle(R.string.tglib_dups_title)
        if (dups.isEmpty()) b.setMessage(R.string.tglib_dups_none)
        else {
            b.setItems(dups.map { it.title + " · " + getString(R.string.tglib_dups_copies, it.msgs.size) }.toTypedArray()) { _, i -> chooseDuplicate(dups[i]) }
            b.setPositiveButton(R.string.tglib_dups_best) { _, _ -> hideCopies(dups.map { it.msgs[0] to it.msgs }) }
        }
        if (hasHidden) b.setNeutralButton(R.string.tglib_dups_restore) { _, _ ->
            TgLibrary.setHidden(this, emptySet())
            Toast.makeText(this, R.string.tglib_dups_restored, Toast.LENGTH_SHORT).show()
            if (chatFilter == LIB_TAB && currentChat == null && !searching) renderLibrary()
        }
        b.setNegativeButton(R.string.channel_check_close, null).show()
    }

    private fun chooseDuplicate(d: Dup) {
        val labels = d.msgs.map { m -> listOf(optionInfo(m), m.chatTitle).filter { it.isNotEmpty() }.joinToString(" · ") }.toTypedArray()
        var pick = 0
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.tglib_dups_keep) + " " + d.title)
            .setSingleChoiceItems(labels, 0) { _, i -> pick = i }
            .setPositiveButton(android.R.string.ok) { _, _ -> hideCopies(listOf(d.msgs[pick] to d.msgs)) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> showDuplicates() }
            .show()
    }

    // ---- Lista de deseos ----

    /** Títulos disponibles para la lista de deseos: vídeos normales y también los que están en RAR. */
    private fun libNameKeys(): Set<String> =
        (libEntries ?: TgLibrary.load(this).also { libEntries = it }).map { it.first }
            .filter { (isVideoMsg(it) && isMovieFile(it)) || isRarPart(it) }
            .map { nameKey(searchTitle(it)) }.filter { it.length >= 2 }.toSet()

    private fun wishAvailable(w: String, keys: Set<String>): Boolean {
        val wk = nameKey(w)
        return wk.length >= 2 && keys.any { " $it ".contains(" $wk ") }
    }

    private fun showWishlist() {
        val list = TgLibrary.wishlist(this)
        val keys = libNameKeys()
        val b = AlertDialog.Builder(this).setTitle(R.string.tglib_wish_title)
        if (list.isEmpty()) b.setMessage(R.string.tglib_wish_empty)
        else b.setItems(list.map { it + (if (wishAvailable(it, keys)) "  " + getString(R.string.tglib_wish_avail) else "") }.toTypedArray()) { _, i ->
            AlertDialog.Builder(this)
                .setMessage(getString(R.string.tglib_wish_remove, list[i]))
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    TgLibrary.setWishlist(this, list.filterIndexed { j, _ -> j != i })
                    showWishlist()
                }
                .setNegativeButton(android.R.string.cancel) { _, _ -> showWishlist() }
                .show()
        }
        b.setPositiveButton(R.string.tglib_wish_add) { _, _ -> promptWish() }
        b.setNegativeButton(R.string.channel_check_close, null).show()
    }

    private fun promptWish() {
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.tglib_wish_hint)
            isSingleLine = true
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.tglib_wish_title)
            .setView(input)
            .setPositiveButton(R.string.tglib_wish_add) { _, _ ->
                val t = input.text.toString().trim()
                val cur = TgLibrary.wishlist(this)
                if (t.length >= 2 && cur.none { nameKey(it) == nameKey(t) }) TgLibrary.setWishlist(this, cur + t)
                // Si ya está en la biblioteca, se avisa en el momento (y sale de la lista); si no, se ve la lista.
                if (!notifyWishFound()) showWishlist()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> showWishlist() }
            .show()
    }

    /** Tras actualizar la biblioteca: avisa de lo que estaba en la lista de deseos y ya ha aparecido, y lo quita de la lista. */
    private fun notifyWishFound(): Boolean {
        val list = TgLibrary.wishlist(this)
        if (list.isEmpty() || isFinishing || isDestroyed) return false
        val keys = libNameKeys()
        val found = list.filter { wishAvailable(it, keys) }
        if (found.isEmpty()) return false
        TgLibrary.setWishlist(this, list - found.toSet())
        AlertDialog.Builder(this)
            .setTitle(R.string.tglib_wish_title)
            .setMessage(getString(R.string.tglib_wish_found, found.joinToString("\n") { "• $it" }))
            .setPositiveButton(android.R.string.ok, null)
            .show()
        return true
    }

    /** Lee los últimos mensajes de cada fuente, uno tras otro, y reconstruye el índice de la biblioteca. */
    private fun libScan() {
        val b = backend ?: return
        if (libScanning) return
        val ids = TgLibrary.sources(this).toList()
        if (ids.isEmpty()) {
            showLibSources()
            return
        }
        libScanning = true
        val titles = chats.associate { it.id to it.title }
        val found = ArrayList<TgMessage>()
        var idx = 0
        fun onLibTab() = chatFilter == LIB_TAB && currentChat == null && !searching
        fun finish() {
            val entries = found.distinctBy { it.chatId to it.messageId }.map { it to it.thumbId }
            TgLibrary.save(applicationContext, entries)
            runOnUiThread {
                libScanning = false
                libEntries = entries
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (onLibTab()) {
                    title = rootTitle()
                    renderLibrary()
                }
                Toast.makeText(this, getString(R.string.tglib_done, entries.size), Toast.LENGTH_SHORT).show()
                notifyWishFound()
            }
        }
        fun nextChat() {
            if (isFinishing || isDestroyed) {
                libScanning = false
                return
            }
            if (idx >= ids.size) {
                finish()
                return
            }
            val id = ids[idx]
            val n = idx + 1
            runOnUiThread { if (onLibTab()) title = getString(R.string.tglib_scanning, n, ids.size) }
            var pages = 0
            fun page(from: Long) {
                b.loadHistory(id, titles[id].orEmpty(), from, 0) { list ->
                    synchronized(found) { found.addAll(list.filter { (isVideoMsg(it) && isMovieFile(it)) || isRarPart(it) }) }
                    pages++
                    if (list.size >= 20 && pages < TgLibrary.PAGES) page(list.minOf { it.messageId })
                    else {
                        idx++
                        nextChat()
                    }
                }
            }
            page(0L)
        }
        nextChat()
    }

    private fun removeFromFolder(folder: String, options: List<TgMessage>, query: String, thumbId: Int) {
        for (m in options) {
            if (TelegramAccountPrefs.isInFolder(this, folder, m.chatId, m.messageId)) {
                TelegramAccountPrefs.toggleInFolder(this, folder, m, query, thumbId)
            }
        }
        Toast.makeText(this, getString(R.string.tgfold_removed, folder), Toast.LENGTH_SHORT).show()
        if (currentChat == null && chatFilter == VIDEO_TAB && !searching) renderVideoFavs()
    }

    private fun promptNewFolder(onCreated: (String) -> Unit) {
        val input = EditText(this).apply {
            hint = getString(R.string.tgfold_name_hint)
            isSingleLine = true
            setPadding(dpPx(20), dpPx(12), dpPx(20), dpPx(12))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.tgfold_new)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                if (TelegramAccountPrefs.createVideoFolder(this, name)) {
                    onCreated(name)
                    if (currentChat == null && chatFilter == VIDEO_TAB && !searching && videoFolder == null) renderVideoFavs()
                } else {
                    Toast.makeText(this, R.string.tgfold_name_error, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun manageFolder(name: String) {
        AlertDialog.Builder(this)
            .setTitle("📁 $name")
            .setItems(arrayOf(getString(R.string.tgfold_rename), getString(R.string.tgfold_delete))) { _, which ->
                if (which == 0) {
                    val input = EditText(this).apply {
                        setText(name)
                        setSelection(text.length)
                        isSingleLine = true
                        setPadding(dpPx(20), dpPx(12), dpPx(20), dpPx(12))
                    }
                    AlertDialog.Builder(this)
                        .setTitle(R.string.tgfold_rename)
                        .setView(input)
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            if (!TelegramAccountPrefs.renameVideoFolder(this, name, input.text.toString())) {
                                Toast.makeText(this, R.string.tgfold_name_error, Toast.LENGTH_LONG).show()
                            }
                            renderVideoFavs()
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                } else {
                    AlertDialog.Builder(this)
                        .setMessage(getString(R.string.tgfold_delete_confirm, name))
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            TelegramAccountPrefs.deleteVideoFolder(this, name)
                            if (videoFolder == name) videoFolder = null
                            renderVideoFavs()
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
            .show()
    }

    /** Elegir en qué carpetas está un vídeo (con todas sus versiones); "Nueva…" crea una y lo mete. */
    private fun addToFolder(options: List<TgMessage>, query: String, thumbId: Int) {
        val folders = TelegramAccountPrefs.videoFolders(this)
        fun setMember(folder: String, member: Boolean) {
            for (m in options) {
                val present = TelegramAccountPrefs.isInFolder(this, folder, m.chatId, m.messageId)
                if (member != present) TelegramAccountPrefs.toggleInFolder(this, folder, m, query, thumbId)
            }
        }
        if (folders.isEmpty()) {
            promptNewFolder { name ->
                setMember(name, true)
                Toast.makeText(this, getString(R.string.tgfold_added, name), Toast.LENGTH_SHORT).show()
            }
            return
        }
        val initial = BooleanArray(folders.size) { i ->
            options.any { TelegramAccountPrefs.isInFolder(this, folders[i], it.chatId, it.messageId) }
        }
        val checked = initial.copyOf()
        AlertDialog.Builder(this)
            .setTitle(R.string.tgfold_add_title)
            .setMultiChoiceItems(folders.toTypedArray(), checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                for (i in folders.indices) if (checked[i] != initial[i]) setMember(folders[i], checked[i])
                Toast.makeText(this, R.string.tgfold_saved, Toast.LENGTH_SHORT).show()
                if (currentChat == null && chatFilter == VIDEO_TAB && !searching) renderVideoFavs()
            }
            .setNeutralButton(R.string.tgfold_new) { _, _ ->
                for (i in folders.indices) if (checked[i] != initial[i]) setMember(folders[i], checked[i])
                promptNewFolder { name ->
                    setMember(name, true)
                    Toast.makeText(this, getString(R.string.tgfold_added, name), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }


    private fun onMessageLong(m: TgMessage) {
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        if (currentChat != null && !searching && (isImageMsg(m) || isAudioMsg(m))) {
            val chatAlbum = findChatAlbum(m)
            if (chatAlbum != null && chatAlbum.tracks.isNotEmpty()) {
                labels.add(getString(R.string.music_chat_open, chatAlbum.tracks.size))
                actions.add { openChatAlbum(m) }
            }
        }
        // Listas: las opciones de siempre (cargar como lista principal / elegir un canal suelto).
        if (m.fileId != null && looksLikePlaylist(m) && !isImageMsg(m)) {
            labels.add(getString(R.string.tg_load_as_main))
            actions.add { loadPlaylistFile(m) { data -> TelegramImport.openInMain(this, data) } }
            labels.add(getString(R.string.tg_open_playlist))
            actions.add { openPlaylist(m) }
        }
        for (link in m.links) {
            if (!isTgLink(link) && TelegramImport.looksLikeListUrl(link)) {
                labels.add(getString(R.string.tg_link_as_list, link.removePrefix("https://").removePrefix("http://").take(40)))
                actions.add { loadPlaylistUrl(link) }
            }
        }
        labels.add(getString(R.string.tgsel_start))
        actions.add { startSelection(listOf(m)) }
        if (isElsewhere(m)) {
            labels.add(getString(R.string.tgacc_go_chat, m.chatTitle.ifEmpty { getString(R.string.tgacc_title) }))
            actions.add { goToMessageChat(m) }
        }
        if (currentChat != null && !searching) {
            labels.add(getString(R.string.tgacc_act_reply))
            actions.add { setReply(m) }
        }
        labels.add(getString(R.string.tgfwd_action))
        actions.add { forwardMessage(m) }
        m.links.firstOrNull { !isTgLink(it) && !isDirectMedia(it) }?.let { link ->
            labels.add(getString(R.string.tgweb_play_link))
            actions.add { playUrl(link, m.text.lineSequence().firstOrNull { it.isNotBlank() } ?: link) }
        }
        if (isVideoMsg(m) && realMessage(m) != null) {
            labels.add(getString(R.string.tgfold_add_btn))
            actions.add { addToFolder(listOf(realMessage(m)!!), cleanName(titleOf(m)), m.thumbId) }
        }
        labels.add(getString(R.string.tgacc_act_link))
        actions.add { copyMessageLink(m) }
        if (m.outgoing && m.fileId == null && m.kind != "other" && currentChat != null && !searching) {
            labels.add(getString(R.string.tgacc_act_edit))
            actions.add { editOwnMessage(m) }
        }
        if (m.text.isNotBlank()) {
            labels.add(getString(R.string.tgacc_act_copy))
            actions.add {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("telegram", m.text))
                Toast.makeText(this, R.string.tgacc_copied, Toast.LENGTH_SHORT).show()
            }
        }
        if (m.outgoing) {
            labels.add(getString(R.string.tgacc_act_delete))
            actions.add {
                backend?.deleteMessage(m.chatId, m.messageId) { ok ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(this, if (ok) R.string.tgacc_deleted else R.string.tgacc_delete_error, Toast.LENGTH_SHORT).show()
                        if (ok && !searching) scheduleReload(300)
                    }
                }
            }
        }
        if (actions.isEmpty()) return
        AlertDialog.Builder(this)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    /** Mensaje real en Telegram (los vídeos "de enlace" son mensajes virtuales: se usa el que ya se resolvió). */
    private fun realMessage(m: TgMessage): TgMessage? =
        if (m.kind == "linkvideo") m.links.firstOrNull()?.let { linkVideoCache[it] } else m

    private fun forwardMessage(m: TgMessage) {
        val real = realMessage(m)
        if (real == null) {
            Toast.makeText(this, R.string.tgfwd_link_first, Toast.LENGTH_LONG).show()
            return
        }
        pickDestination { chat, topicId ->
            backend?.forwardMessage(real.chatId, real.messageId, chat.id, topicId) { ok ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (ok) Toast.makeText(this, getString(R.string.tgfwd_done, chat.title), Toast.LENGTH_LONG).show()
                    else Toast.makeText(this, R.string.tgfwd_error, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun copyMessageLink(m: TgMessage) {
        val real = realMessage(m) ?: return
        backend?.messageLink(real.chatId, real.messageId) { link ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (link == null) {
                    Toast.makeText(this, R.string.tgacc_no_link, Toast.LENGTH_SHORT).show()
                } else {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("telegram", link))
                    Toast.makeText(this, R.string.tgacc_copied, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun editOwnMessage(m: TgMessage) {
        val input = EditText(this).apply {
            setText(m.text)
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.tgacc_act_edit)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val text = input.text.toString().trim()
                if (text.isEmpty() || text == m.text) return@setPositiveButton
                backend?.editMessage(m.chatId, m.messageId, text) { ok ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(this, if (ok) R.string.tgacc_edited else R.string.tgacc_action_error, Toast.LENGTH_SHORT).show()
                        if (ok) scheduleReload(500)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Elegir a qué chat (canal, grupo, foro, persona o bot de tu cuenta) enviar algo. Con un foro pregunta también el tema.
     * Se puede filtrar por tipo, buscar por nombre y, con 3+ letras, buscar también en Telegram.
     */
    private fun pickDestination(onPicked: (TgChat, Long) -> Unit) {
        val favs = TelegramAccountPrefs.favoriteChats(this)
        var filter = 1
        var remote: List<TgChat> = emptyList()
        var shown: List<TgChat> = emptyList()
        val labels = ArrayList<String>()
        val input = EditText(this).apply {
            hint = getString(R.string.tgfwd_search)
            isSingleLine = true
            setPadding(dpPx(20), dpPx(8), dpPx(20), dpPx(8))
        }
        val chipNames = listOf(R.string.tgfwd_f_favs, R.string.tgfwd_f_all, R.string.tgfwd_f_channels, R.string.tgfwd_f_groups, R.string.tgfwd_f_people)
        val chipFilter = listOf(0, 1, 2, 3, 4)
        val chips = ArrayList<TextView>()
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chipScroll = android.widget.HorizontalScrollView(this).apply { addView(chipRow); isHorizontalScrollBarEnabled = false }
        val listView = android.widget.ListView(this)
        val listAdapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        listView.adapter = listAdapter
        fun icon(kind: String) = when (kind) {
            "channel" -> "📢"; "group" -> "👥"; "forum" -> "🗂"; "bot" -> "🤖"; else -> "👤"
        }
        fun refresh() {
            val q = normalize(input.text.toString().trim())
            val base = (chats + remote).distinctBy { it.id }
            shown = base.filter { c ->
                val okType = when (filter) {
                    0 -> c.id in favs
                    2 -> c.kind == "channel"
                    3 -> c.kind == "group" || c.kind == "forum"
                    4 -> c.kind == "private" || c.kind == "bot"
                    else -> true
                }
                okType && (q.isEmpty() || normalize(c.title).contains(q))
            }.sortedWith(compareByDescending<TgChat> { it.id in favs }.thenByDescending { it.lastDate })
            labels.clear()
            labels.addAll(shown.map { icon(it.kind) + " " + it.title + (if (it.id in favs) "  ★" else "") })
            listAdapter.notifyDataSetChanged()
            chips.forEachIndexed { i, t ->
                val sel = chipFilter[i] == filter
                t.setTextColor(androidx.core.content.ContextCompat.getColor(this, if (sel) R.color.primary else R.color.on_background))
                t.setTypeface(null, if (sel) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            }
        }
        for ((i, res) in chipNames.withIndex()) {
            val t = TextView(this).apply {
                setText(res)
                textSize = 14f
                setPadding(dpPx(14), dpPx(10), dpPx(14), dpPx(10))
                isFocusable = true
                isClickable = true
                setBackgroundResource(R.drawable.bg_list_item)
                setOnClickListener {
                    filter = chipFilter[i]
                    refresh()
                }
            }
            chips.add(t)
            chipRow.addView(t)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(input)
            addView(chipScroll)
            addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(320)))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.tgfwd_title)
            .setView(col)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        val debounce = Runnable {
            val q = input.text.toString().trim()
            if (q.length >= 3) {
                backend?.searchChats(q) { found ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                        remote = found
                        refresh()
                    }
                }
            }
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) {
                refresh()
                input.removeCallbacks(debounce)
                input.postDelayed(debounce, 500)
            }
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
        })
        listView.setOnItemClickListener { _, _, position, _ ->
            val chat = shown.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            if (chat.kind == "forum") pickTopic(chat, onPicked) else onPicked(chat, 0L)
        }
        refresh()
    }

    private fun pickTopic(chat: TgChat, onPicked: (TgChat, Long) -> Unit) {
        backend?.loadTopics(chat.id) { topics ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (topics.isEmpty()) {
                    onPicked(chat, 0L)
                    return@runOnUiThread
                }
                val names = listOf(getString(R.string.tgfwd_general)) + topics.map { it.name }
                AlertDialog.Builder(this)
                    .setTitle(chat.title)
                    .setItems(names.toTypedArray()) { _, which -> onPicked(chat, if (which == 0) 0L else topics[which - 1].id) }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun sendAttachment(uri: Uri) {
        val chat = currentChat ?: return
        val caption = binding.tgInput.text.toString().trim()
        val reply = replyTo
        Thread {
            var path: String? = null
            var isImage = false
            try {
                var name = "archivo"
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (i >= 0 && c.moveToFirst()) name = c.getString(i) ?: name
                }
                isImage = (contentResolver.getType(uri) ?: "").startsWith("image/")
                val dir = File(cacheDir, "tg_upload").apply { mkdirs() }
                val out = File(dir, System.currentTimeMillis().toString() + "_" + name.replace('/', '_'))
                contentResolver.openInputStream(uri)?.use { input -> out.outputStream().use { input.copyTo(it) } }
                path = out.absolutePath
            } catch (e: Exception) {
                path = null
            }
            val file = path
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (file == null) {
                    Toast.makeText(this, R.string.tgacc_attach_error, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                backend?.sendFile(chat.id, file, isImage, caption, currentTopic?.id ?: 0L) { ok ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (ok) {
                            binding.tgInput.setText("")
                            if (reply != null) setReply(null)
                            scrollToEnd = true
                            if (currentChat?.id == chat.id && !searching) scheduleReload(600)
                        } else {
                            Toast.makeText(this, R.string.tgacc_attach_error, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }.start()
    }

    private fun viewPhoto(m: TgMessage) {
        download(m) { path ->
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(android.graphics.Color.BLACK)
            }
            img.load(File(path))
            val dialog = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            dialog.setContentView(img)
            img.setOnClickListener { dialog.dismiss() }
            dialog.show()
        }
    }

    // -----------------------------------------------------------------
    // Bots: comandos y botones
    // -----------------------------------------------------------------

    private fun sendToCurrentChat(text: String) {
        val chat = currentChat ?: return
        backend?.sendText(chat.id, text, 0L, currentTopic?.id ?: 0L) { ok ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (ok) scheduleReload(1500) else Toast.makeText(this, R.string.tgacc_send_error, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showBotCommands() {
        val chat = currentChat ?: return
        backend?.loadBotCommands(chat.userId) { list ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val cmds = if (list.isEmpty()) listOf("start" to "", "help" to "", "menu" to "", "cancel" to "") else list
                run {
                    val list = cmds
                    val labels = list.map { "/" + it.first + (if (it.second.isNotEmpty()) " — " + it.second else "") }
                    AlertDialog.Builder(this)
                        .setTitle(R.string.tgacc_cmds_title)
                        .setItems(labels.toTypedArray()) { _, which -> sendToCurrentChat("/" + list[which].first) }
                        .setNegativeButton(R.string.channel_check_close, null)
                        .show()
                }
            }
        }
    }

    /** Teclado de respuesta del bot: los botones del mensaje más reciente que lo traiga. */
    private fun showBotKeyboard() {
        val kb = messages.firstOrNull { m -> m.buttons.any { it.kind == "txt" } }?.buttons?.filter { it.kind == "txt" }
        if (kb.isNullOrEmpty()) {
            Toast.makeText(this, R.string.tgacc_no_keyboard, Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.tgacc_menu_kbd)
            .setItems(kb.map { it.text }.toTypedArray()) { _, which -> sendToCurrentChat(kb[which].data) }
            .setNegativeButton(R.string.channel_check_close, null)
            .show()
    }

    /** Ficha de un bot de películas con el MISMO estilo que la ficha de los vídeos: cabecera con degradado, título, nota, géneros, un botón por servidor y sinopsis. */
    /** Ficha de un libro de un bot: portada, información y botón para leerlo. */
    private fun showBookFicha(cover: TgMessage, book: TgMessage) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val cBg = 0xFF12121C.toInt()
        val cText = 0xFFFFFFFF.toInt()
        val cMuted = 0xFFB4B4C6.toInt()
        val accent = androidx.core.content.ContextCompat.getColor(this, R.color.primary)
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        fun shape(fill: Int, radius: Int, stroke: Int = 0, strokeColor: Int = 0) = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(radius).toFloat()
            setColor(fill)
            if (stroke > 0) setStroke(dp(stroke), strokeColor)
        }
        fun focusBg(fill: Int, radius: Int) = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(fill, radius, 3, cText))
            addState(intArrayOf(android.R.attr.state_pressed), shape(fill, radius, 3, cText))
            addState(intArrayOf(), shape(fill, radius))
        }
        fun pill(text: String, fill: Int, onClick: () -> Unit) = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(cText)
            gravity = android.view.Gravity.CENTER
            typeface = android.graphics.Typeface.create(typeface, android.graphics.Typeface.BOLD)
            background = focusBg(fill, 23)
            minHeight = dp(46)
            isFocusable = true
            isClickable = true
            setOnClickListener { onClick() }
        }
        val MATCH = android.view.ViewGroup.LayoutParams.MATCH_PARENT
        val WRAP = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        fun lp(w: Int, h: Int, l: Int = 0, t: Int = 0, r: Int = 0) =
            android.widget.LinearLayout.LayoutParams(w, h).apply { setMargins(dp(l), dp(t), dp(r), 0) }

        val lines = cover.text.lines().map { it.trim() }
        val title = lines.firstOrNull { it.isNotEmpty() }.orEmpty().ifEmpty { bookTitle(book) }
        val info = lines.dropWhile { it.isEmpty() }.drop(1).joinToString("\n").trim()
        val col = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        val img = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF000000.toInt())
        }
        thumbPaths[cover.thumbId]?.let { img.load(File(it)) }
        col.addView(img, lp(MATCH, dp(340)))
        col.addView(TextView(this).apply {
            text = title
            textSize = 20f
            setTextColor(cText)
            gravity = android.view.Gravity.CENTER
            typeface = android.graphics.Typeface.create(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(20), 0, dp(20), 0)
        }, lp(MATCH, WRAP, t = 14))
        val isEpub = (book.fileName ?: "").lowercase().endsWith(".epub") || (book.mime ?: "").contains("epub")
        val meta = (if (isEpub) "EPUB" else "PDF") + (if (book.size > 0) String.format(java.util.Locale.US, " · %.1f MB", book.size / 1048576.0) else "")
        col.addView(TextView(this).apply {
            text = meta
            textSize = 13f
            setTextColor(cMuted)
            gravity = android.view.Gravity.CENTER
        }, lp(MATCH, WRAP, t = 4))
        val read = pill("📖  " + getString(R.string.book_read), accent) { dialog.dismiss(); openBook(book) }
        col.addView(read, lp(MATCH, dp(46), l = 28, t = 14, r = 28))
        if (info.isNotEmpty()) col.addView(TextView(this).apply {
            text = info
            textSize = 15f
            setTextColor(cMuted)
            setLineSpacing(0f, 1.25f)
            setPadding(dp(24), 0, dp(24), 0)
        }, lp(MATCH, WRAP, t = 16))
        col.addView(android.view.View(this), lp(MATCH, dp(28)))
        val scroll = android.widget.ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(col) }
        val root = android.widget.FrameLayout(this).apply {
            background = shape(cBg, 22)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            addView(scroll, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
            addView(TextView(this@TelegramAccountActivity).apply {
                text = "✕"
                textSize = 18f
                setTextColor(cText)
                gravity = android.view.Gravity.CENTER
                background = focusBg(0x99000000.toInt(), 20)
                isFocusable = true
                isClickable = true
                setOnClickListener { dialog.dismiss() }
            }, android.widget.FrameLayout.LayoutParams(dp(40), dp(40), android.view.Gravity.TOP or android.view.Gravity.END).apply { setMargins(0, dp(12), dp(12), 0) })
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0x00000000))
            setLayout((resources.displayMetrics.widthPixels * 0.95f).toInt(), (resources.displayMetrics.heightPixels * 0.92f).toInt())
            setDimAmount(0.75f)
        }
        dialog.show()
        read.requestFocus()
        if (cover.fileId != null && thumbPaths[cover.thumbId] == null) download(cover) { path -> if (!isFinishing && !isDestroyed && dialog.isShowing) img.load(File(path)) }
    }

    private fun showBotFicha(m: TgMessage) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val cBg = 0xFF12121C.toInt()
        val cCard = 0xFF222232.toInt()
        val cText = 0xFFFFFFFF.toInt()
        val cMuted = 0xFFB4B4C6.toInt()
        val accent = androidx.core.content.ContextCompat.getColor(this, R.color.primary)
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        fun shape(fill: Int, radius: Int, stroke: Int = 0, strokeColor: Int = 0) = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = dp(radius).toFloat()
            setColor(fill)
            if (stroke > 0) setStroke(dp(stroke), strokeColor)
        }
        fun focusBg(fill: Int, radius: Int, stroke: Int = 0, strokeColor: Int = 0) = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(fill, radius, 3, cText))
            addState(intArrayOf(android.R.attr.state_pressed), shape(fill, radius, 3, cText))
            addState(intArrayOf(), shape(fill, radius, stroke, strokeColor))
        }
        fun pill(text: String, fill: Int, sizeSp: Float = 15f, heightDp: Int = 46, stroke: Int = 0, strokeColor: Int = 0, onClick: () -> Unit) =
            TextView(this).apply {
                this.text = text
                textSize = sizeSp
                setTextColor(cText)
                gravity = android.view.Gravity.CENTER
                typeface = android.graphics.Typeface.create(typeface, android.graphics.Typeface.BOLD)
                background = focusBg(fill, heightDp / 2, stroke, strokeColor)
                setPadding(dp(14), 0, dp(14), 0)
                minHeight = dp(heightDp)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                isFocusable = true
                isClickable = true
                setOnClickListener { onClick() }
            }
        fun lp(w: Int, h: Int, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
            android.widget.LinearLayout.LayoutParams(w, h).apply { setMargins(dp(l), dp(t), dp(r), dp(b)) }
        val MATCH = android.view.ViewGroup.LayoutParams.MATCH_PARENT
        val WRAP = android.view.ViewGroup.LayoutParams.WRAP_CONTENT

        // ---- Datos sacados del texto del bot ----
        val lines = m.text.lines().map { it.trim() }
        fun field(vararg keys: String): String? = lines.firstNotNullOfOrNull { l ->
            val clean = l.replace(Regex("^[^\\p{L}\\p{N}]+"), "")
            keys.firstNotNullOfOrNull { k -> if (clean.startsWith(k, true)) clean.substringAfter(':', "").trim().ifEmpty { null } else null }
        }
        val title = lines.map { it.replace(Regex("^[^\\p{L}\\p{N}]+"), "") }.firstOrNull { it.isNotEmpty() } ?: "Vídeo"
        val year = field("Año")
        val genres = field("Géneros", "Genero", "Género")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val minutes = field("Duración")?.let { Regex("\\d+").find(it)?.value?.toIntOrNull() }
        val rating = field("Valoración")?.let { Regex("[0-9]+([.,][0-9]+)?").find(it)?.value?.replace(',', '.')?.toDoubleOrNull() }
        val votes = field("Votos")
        val synopsis = run {
            val idx = lines.indexOfFirst { it.replace(Regex("^[^\\p{L}\\p{N}]+"), "").startsWith("Sinopsis", true) }
            if (idx < 0) "" else lines.drop(idx + 1)
                .takeWhile { !it.replace(Regex("^[^\\p{L}\\p{N}]+"), "").startsWith("Servidores", true) }
                .joinToString("\n").trim()
        }

        val col = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }

        // ---- Cabecera ----
        val header = android.widget.FrameLayout(this)
        val img = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(cCard)
        }
        thumbPaths[m.thumbId]?.let { img.load(File(it)) }
        header.addView(img, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        header.addView(android.view.View(this).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, cBg)
            )
        }, android.widget.FrameLayout.LayoutParams(MATCH, dp(130), android.view.Gravity.BOTTOM))
        col.addView(header, lp(MATCH, dp(300)))

        val titleTv = TextView(this).apply {
            text = title
            textSize = 24f
            setTextColor(cText)
            gravity = android.view.Gravity.CENTER
            typeface = android.graphics.Typeface.create(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(20), 0, dp(20), 0)
        }
        col.addView(titleTv, lp(MATCH, WRAP, t = -34))
        val logoIv = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            visibility = View.GONE
        }
        col.addView(logoIv, lp(MATCH, dp(88), l = 40, t = -44, r = 40))

        // ---- Nota, año, duración ----
        val facts = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
        }
        if (rating != null && rating > 0.0) facts.addView(TextView(this).apply {
            text = "★ " + String.format(java.util.Locale.US, "%.1f", rating)
            textSize = 14f
            setTextColor(0xFFFFC107.toInt())
            typeface = android.graphics.Typeface.create(typeface, android.graphics.Typeface.BOLD)
            background = shape(0x33FFC107, 14)
            setPadding(dp(10), dp(3), dp(10), dp(3))
        }, lp(WRAP, WRAP, r = 8))
        val rest = listOfNotNull(
            year,
            minutes?.let { if (it >= 60) "${it / 60} h ${it % 60} min" else "$it min" },
            votes?.let { "👥 $it" }
        ).joinToString("  ·  ")
        if (rest.isNotEmpty()) facts.addView(TextView(this).apply { text = rest; textSize = 14f; setTextColor(cMuted) })
        col.addView(facts, lp(MATCH, WRAP, t = 8))

        if (genres.isNotEmpty()) {
            val avail = resources.displayMetrics.widthPixels * 0.95f - dp(36)
            val paint = android.graphics.Paint().apply { textSize = 13f * resources.displayMetrics.scaledDensity }
            val gbox = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL }
            var line: android.widget.LinearLayout? = null
            var used = 0f
            for (g in genres) {
                val w = paint.measureText(g) + dp(28) + dp(8)
                if (line == null || used + w > avail) {
                    line = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER }
                    gbox.addView(line, lp(WRAP, WRAP, t = 6))
                    used = 0f
                }
                line!!.addView(TextView(this).apply {
                    text = g
                    textSize = 13f
                    setTextColor(cText)
                    maxLines = 1
                    background = shape(0x1AFFFFFF, 16, 1, 0x40FFFFFF)
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                }, lp(WRAP, WRAP, l = 4, r = 4))
                used += w
            }
            col.addView(gbox, lp(MATCH, WRAP, t = 6))
        }

        // ---- Botones en cuadrícula: tráiler (cuando se encuentra) y pendientes ----
        fun tile(text: String, onClick: () -> Unit) =
            pill(text, 0x1FFFFFFF, sizeSp = 14f, heightDp = 48, stroke = 1, strokeColor = 0x40FFFFFF, onClick = onClick)
                .also { it.background = focusBg(0x1FFFFFFF, 14, 1, 0x40FFFFFF) }
        val tileRow = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
        lateinit var pendBtn: TextView
        pendBtn = tile(getString(if (isPending(title)) R.string.tile_pending_on else R.string.tile_pending_add)) {
            togglePending(title)
            pendBtn.text = getString(if (isPending(title)) R.string.tile_pending_on else R.string.tile_pending_add)
        }
        tileRow.addView(pendBtn, android.widget.LinearLayout.LayoutParams(0, dp(48), 1f))
        col.addView(tileRow, lp(MATCH, dp(48), l = 28, t = 14, r = 28))
        MovieInfo.request(this, if (year != null) "$title ($year)" else title) { info ->
            runOnUiThread {
                if (info == null || isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                val bd = info.backdropUrl?.takeIf { it.isNotBlank() }
                if (bd != null) img.load(bd)
                val tk = info.trailerKey
                if (!tk.isNullOrBlank()) {
                    attachTrailerPreview(header, dialog, tk) { }
                    val tb = tile(getString(R.string.tile_trailer)) {
                        try { startActivity(Intent(this, WebActivity::class.java).setData(Uri.parse("https://m.youtube.com/watch?v=$tk"))) }
                        catch (e: Exception) { Toast.makeText(this, R.string.cine_trailer_error, Toast.LENGTH_SHORT).show() }
                    }
                    tileRow.addView(tb, 0, android.widget.LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(0, 0, dp(5), 0) })
                    (pendBtn.layoutParams as android.widget.LinearLayout.LayoutParams).setMargins(dp(5), 0, 0, 0)
                    tileRow.requestLayout()
                }
            }
        }

        // ---- Servidores: botón grande por cada enlace de vídeo; el resto (TMDB…) en gris ----
        val urls = m.buttons.filter { it.kind == "url" }
        fun clean(t: String) = t.replace(Regex("^[^\\p{L}\\p{N}]+"), "").trim()
        val hosters = orderedHosters(m)
        val others = urls.filter { it !in hosters }
        var first: TextView? = null
        for (b in hosters) {
            val star = if (b === hosters.first() && com.example.superplayer.data.HosterStats.score(this, b.data) > 0) "⭐ " else ""
            val btn = pill("▶  $star" + clean(b.text), accent, sizeSp = 16f, heightDp = 46) { dialog.dismiss(); pressInline(m, b) }
            if (first == null) first = btn
            col.addView(btn, lp(MATCH, dp(46), l = 28, t = if (b === hosters.first()) 16 else 8, r = 28))
        }
        for (b in others) {
            col.addView(pill("↗  " + clean(b.text), 0x1FFFFFFF, sizeSp = 15f, heightDp = 44, stroke = 1, strokeColor = 0x40FFFFFF) { dialog.dismiss(); pressInline(m, b) },
                lp(MATCH, dp(44), l = 28, t = if (hosters.isEmpty() && b === others.first()) 16 else 8, r = 28))
        }
        if (m.buttons.size > urls.size) col.addView(pill("⋯  " + getString(R.string.tgacc_buttons, m.buttons.size), 0x1FFFFFFF, sizeSp = 14f, heightDp = 44, stroke = 1, strokeColor = 0x40FFFFFF) {
            dialog.dismiss(); showButtons(m)
        }, lp(MATCH, dp(44), l = 28, t = 8, r = 28))

        // ---- Sinopsis ----
        if (synopsis.isNotEmpty()) col.addView(TextView(this).apply {
            text = synopsis
            textSize = 15f
            setTextColor(cMuted)
            setLineSpacing(0f, 1.25f)
            setPadding(dp(24), 0, dp(24), 0)
        }, lp(MATCH, WRAP, t = 20))
        col.addView(android.view.View(this), lp(MATCH, dp(28)))

        val scroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(col)
        }
        val root = android.widget.FrameLayout(this).apply {
            background = shape(cBg, 22)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            addView(scroll, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
            addView(TextView(this@TelegramAccountActivity).apply {
                text = "✕"
                textSize = 18f
                setTextColor(cText)
                gravity = android.view.Gravity.CENTER
                background = focusBg(0x99000000.toInt(), 20)
                isFocusable = true
                isClickable = true
                setOnClickListener { dialog.dismiss() }
            }, android.widget.FrameLayout.LayoutParams(dp(40), dp(40), android.view.Gravity.TOP or android.view.Gravity.END).apply { setMargins(0, dp(12), dp(12), 0) })
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0x00000000))
            setLayout((resources.displayMetrics.widthPixels * 0.95f).toInt(), (resources.displayMetrics.heightPixels * 0.92f).toInt())
            setDimAmount(0.75f)
        }
        dialog.show()
        applyLogo(title, year, null, titleTv, logoIv, dialog)
        first?.requestFocus()
        // La miniatura solo se ve si ya estaba cargada; si no, se descarga la foto.
        if (m.fileId != null && thumbPaths[m.thumbId] == null) download(m) { path -> if (!isFinishing && !isDestroyed && dialog.isShowing) img.load(File(path)) }
    }


    // ---- Fichas: logo del título, vista previa en la cabecera y lista de pendientes ----

    private fun applyLogo(title: String, year: String?, isTv: Boolean?, titleTv: TextView, logoIv: android.widget.ImageView, dialog: android.app.Dialog) {
        MovieInfo.logo(this, title, year, isTv) { url ->
            if (url == null) return@logo
            runOnUiThread {
                if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                logoIv.load(url) {
                    size(900, 300)
                    listener(onSuccess = { _, _ ->
                        titleTv.visibility = View.GONE
                        logoIv.visibility = View.VISIBLE
                    })
                }
            }
        }
    }

    private fun previewOn() = getSharedPreferences("tg_ficha", MODE_PRIVATE).getBoolean("preview", true)

    /** Durante unos 10 s se ve el vídeo (sin sonido) en la cabecera de la ficha, en lugar de la carátula. */
    private fun attachPreview(header: android.widget.FrameLayout, dialog: android.app.Dialog, m: TgMessage?) {
        if (m == null || !previewOn()) return
        if (isRarPart(m) || m.kind == "linkvideo" || m.fileId == null || m.size <= 0) return
        val st = streamFor(m) ?: return
        val exo = try { androidx.media3.exoplayer.ExoPlayer.Builder(this).build() } catch (e: Exception) { return }
        val pv = androidx.media3.ui.PlayerView(this).apply {
            useController = false
            resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            setShutterBackgroundColor(0x00000000)
            alpha = 0f
            player = exo
        }
        header.addView(pv, 1, android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        var released = false
        fun release() {
            if (released) return
            released = true
            h.removeCallbacksAndMessages(null)
            try { exo.release() } catch (e: Exception) { }
        }
        exo.volume = 0f
        exo.setMediaItem(androidx.media3.common.MediaItem.fromUri(st.url))
        exo.addListener(object : androidx.media3.common.Player.Listener {
            override fun onRenderedFirstFrame() {
                pv.animate().alpha(1f).setDuration(500).start()
                h.postDelayed({
                    if (!released) pv.animate().alpha(0f).setDuration(600).withEndAction { release(); pv.visibility = View.GONE }.start()
                }, 10_000)
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) { pv.visibility = View.GONE; release() }
        })
        exo.prepare()
        exo.playWhenReady = true
        h.postDelayed({ release(); pv.visibility = View.GONE }, 40_000)
        dialog.setOnDismissListener { release() }
    }


    /** TV: tráiler de IMDb (vídeo propio, sin WebView) con ExoPlayer, con sonido, ~20 s desde el segundo 3. Si no se consigue, `fallback`. */
    private fun attachImdbPreview(header: android.widget.FrameLayout, dialog: android.app.Dialog, info: MovieInfo.Info, fallback: () -> Unit) {
        if (!previewOn()) { fallback(); return }
        com.example.superplayer.data.ImdbTrailer.resolveWeb(this, listOfNotNull(info.originalTitle, info.title), info.year) { url ->
            runOnUiThread {
                if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                if (url == null) { android.widget.Toast.makeText(this, "Tráiler IMDb: " + com.example.superplayer.data.ImdbTrailer.lastError, android.widget.Toast.LENGTH_LONG).show(); fallback(); return@runOnUiThread }
                val exo = try { androidx.media3.exoplayer.ExoPlayer.Builder(this).build() } catch (e: Exception) { fallback(); return@runOnUiThread }
                val pv = androidx.media3.ui.PlayerView(this).apply {
                    useController = false
                    resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    setShutterBackgroundColor(0x00000000)
                    alpha = 0f
                    player = exo
                }
                header.addView(pv, 1, android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
                val h = android.os.Handler(android.os.Looper.getMainLooper())
                var released = false
                var shown = false
                fun release() {
                    if (released) return
                    released = true
                    h.removeCallbacksAndMessages(null)
                    try { exo.release() } catch (e: Exception) { }
                }
                exo.setMediaItem(androidx.media3.common.MediaItem.fromUri(url))
                exo.addListener(object : androidx.media3.common.Player.Listener {
                    override fun onRenderedFirstFrame() {
                        shown = true
                        pv.animate().alpha(1f).setDuration(500).start()
                        h.postDelayed({
                            if (!released) pv.animate().alpha(0f).setDuration(600).withEndAction { release(); pv.visibility = View.GONE }.start()
                        }, 20_000)
                    }
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        pv.visibility = View.GONE; release()
                        if (!shown && dialog.isShowing) fallback()
                    }
                })
                exo.seekTo(3_000)
                exo.prepare()
                exo.playWhenReady = true
                h.postDelayed({ if (!shown) { release(); pv.visibility = View.GONE; if (dialog.isShowing) fallback() } }, 15_000)
                h.postDelayed({ release(); pv.visibility = View.GONE }, 60_000)
                dialog.setOnDismissListener { release() }
            }
        }
    }

    /** Tráiler de YouTube en la cabecera de la ficha (librería android-youtube-player): ~10 s con sonido desde el segundo 3. Si falla, avisa y usa `fallback`. */
    private fun attachTrailerPreview(header: android.widget.FrameLayout, dialog: android.app.Dialog, key: String, fallback: () -> Unit) {
        // En TV el vídeo del WebView se dibuja en una capa aparte, detrás de la ficha (sale negro y solo se oye):
        // allí se usa el avance de la propia película (ExoPlayer); "Ver tráiler" sigue disponible.
        if (isTvDevice || !previewOn() || !Regex("^[A-Za-z0-9_-]{6,20}$").matches(key)) { fallback(); return }
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        var released = false
        var shown = false
        val ytv = try {
            com.pierfrancescosoffritti.androidyoutubeplayer.core.player.views.YouTubePlayerView(this)
        } catch (e: Throwable) { fallback(); return }
        val wrap = object : android.widget.FrameLayout(this@TelegramAccountActivity) {
            override fun onInterceptTouchEvent(ev: android.view.MotionEvent?): Boolean = true
            override fun onTouchEvent(event: android.view.MotionEvent?): Boolean = false
        }
        wrap.alpha = 0.01f
        wrap.setBackgroundColor(0xFF000000.toInt())
        wrap.addView(ytv, android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.Gravity.CENTER))
        header.addView(wrap, 1, android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        // Vídeo 16:9: se agranda para llenar la cabecera (se recorta lo que sobra).
        header.post {
            val hw = header.width
            val hh = header.height
            if (hw > 0 && hh > 0) {
                // Vídeo 16:9 que cubre la cabecera. Título, logo, compartir y marca de YouTube deben quedar fuera:
                // en cabecera ancha (TV) ya lo hace el recorte vertical; en la alta (móvil) se amplía un 60 %.
                // Sin pasar de ~2000 px: una vista mayor no se dibuja en algunas GPU de TV (sale negro).
                val bw = maxOf(hw, hh * 16 / 9)
                val bh = maxOf(hh, hw * 9 / 16)
                var z = if (hh.toFloat() / bh <= 0.6f) 1f else 1.6f
                z = minOf(z, maxOf(1f, 2000f / maxOf(bw, bh)))
                val w = (bw * z).toInt()
                val hgt = (bh * z).toInt()
                ytv.layoutParams = android.widget.FrameLayout.LayoutParams(w, hgt, android.view.Gravity.CENTER)
            }
        }
        fun release() {
            if (released) return
            released = true
            h.removeCallbacksAndMessages(null)
            try { (wrap.parent as? android.view.ViewGroup)?.removeView(wrap) } catch (e: Exception) { }
            try { ytv.release() } catch (e: Throwable) { }
        }
        fun fail(why: String) {
            if (released) return
            release()
            try {
                (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("trailer", why))
            } catch (e: Exception) { }
            Toast.makeText(this, getString(R.string.tile_trailer_fail, why.take(60)), Toast.LENGTH_LONG).show()
            fallback()
        }
        fun findWv(v: android.view.View): android.webkit.WebView? {
            if (v is android.webkit.WebView) return v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) findWv(v.getChildAt(i))?.let { return it }
            return null
        }
        val hideCss = ".ytp-chrome-top,.ytp-chrome-bottom,.ytp-gradient-top,.ytp-gradient-bottom,.ytp-large-play-button,.ytp-watermark," +
            ".ytp-pause-overlay,.ytp-share-button,.ytp-title,.ytp-title-channel,.ytp-ce-element,.ytp-spinner,.ytp-cards-teaser," +
            ".ytp-youtube-button,.ytp-paid-content-overlay,.ytp-impression-link,.ytp-show-cards-title{display:none!important;opacity:0!important}"
        val hideJs = "(function(){try{var f=document.querySelector('iframe');var d=null;try{d=f&&f.contentDocument}catch(e){}" +
            "if(!d)d=document;if(d.getElementById('tvhide'))return;var s=d.createElement('style');s.id='tvhide';s.innerHTML='" + hideCss +
            "';(d.head||d.documentElement).appendChild(s);}catch(e){}})();"
        fun hideUi() {
            for (t in longArrayOf(0, 300, 800, 1500, 2500, 4000)) h.postDelayed({
                if (!released) try { findWv(ytv)?.evaluateJavascript(hideJs, null) } catch (e: Throwable) { }
            }, t)
        }
        dialog.setOnDismissListener { release() }
        try {
            ytv.enableAutomaticInitialization = false
            val opts = com.pierfrancescosoffritti.androidyoutubeplayer.core.player.options.IFramePlayerOptions.Builder(this)
                .controls(0).rel(0).build()
            ytv.initialize(object : com.pierfrancescosoffritti.androidyoutubeplayer.core.player.listeners.AbstractYouTubePlayerListener() {
                override fun onReady(youTubePlayer: com.pierfrancescosoffritti.androidyoutubeplayer.core.player.YouTubePlayer) {
                    if (!released) { youTubePlayer.loadVideo(key, 3f); hideUi() }
                }
                override fun onStateChange(
                    youTubePlayer: com.pierfrancescosoffritti.androidyoutubeplayer.core.player.YouTubePlayer,
                    state: com.pierfrancescosoffritti.androidyoutubeplayer.core.player.PlayerConstants.PlayerState
                ) {
                    if (released) return
                    if (state == com.pierfrancescosoffritti.androidyoutubeplayer.core.player.PlayerConstants.PlayerState.PLAYING && !shown) {
                        shown = true
                        h.removeCallbacksAndMessages(null)
                        hideUi()
                        wrap.animate().alpha(1f).setDuration(500).start()
                        h.postDelayed({
                            if (!released) wrap.animate().alpha(0f).setDuration(600).withEndAction { release() }.start()
                        }, 20_000)
                    }
                }
                override fun onError(
                    youTubePlayer: com.pierfrancescosoffritti.androidyoutubeplayer.core.player.YouTubePlayer,
                    error: com.pierfrancescosoffritti.androidyoutubeplayer.core.player.PlayerConstants.PlayerError
                ) {
                    fail("YouTube: " + error.name)
                }
            }, opts)
        } catch (e: Throwable) { fail((e.message ?: e.javaClass.simpleName)); return }
        // Si en 20 s no ha empezado a sonar, se da por fallido.
        h.postDelayed({ if (!shown) fail("no arranca") }, 20_000)
    }

    private fun pendingPrefs() = getSharedPreferences("tg_pending", MODE_PRIVATE)

    private fun pendingTitles(): List<String> = try {
        val a = org.json.JSONArray(pendingPrefs().getString("list", "[]"))
        (0 until a.length()).map { a.getString(it) }
    } catch (e: Exception) { emptyList() }

    private fun isPending(t: String) = pendingTitles().any { it.equals(t, true) }

    /** Añade o quita un título de pendientes; devuelve true si queda dentro. */
    private fun togglePending(t: String): Boolean {
        val l = pendingTitles().toMutableList()
        val now = if (l.removeAll { it.equals(t, true) }) false else { l.add(0, t); true }
        pendingPrefs().edit().putString("list", org.json.JSONArray(l).toString()).apply()
        Toast.makeText(this, if (now) R.string.tile_pending_added else R.string.tile_pending_removed, Toast.LENGTH_SHORT).show()
        return now
    }

    private fun showPendingList() {
        val l = pendingTitles()
        if (l.isEmpty()) { Toast.makeText(this, R.string.tile_pending_empty, Toast.LENGTH_LONG).show(); return }
        val dlg = AlertDialog.Builder(this).setTitle(getString(R.string.tile_pending_title, l.size))
            .setItems(l.toTypedArray()) { _, w ->
                val q = l[w]
                val opts = libraryMessages().groupBy { nameKey(searchTitle(it)) }[nameKey(q)]
                if (opts != null) onVideoClick(opts, searchTitle(opts[0]), opts.firstOrNull { it.thumbId != 0 }?.thumbId ?: 0)
                else Toast.makeText(this, R.string.person_not_in_lib, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.channel_check_close, null).create()
        dlg.show()
        dlg.listView.setOnItemLongClickListener { _, _, pos, _ -> togglePending(l[pos]); dlg.dismiss(); showPendingList(); true }
    }

    private fun showButtons(m: TgMessage) {
        val list = m.buttons
        AlertDialog.Builder(this)
            .setTitle(R.string.tgacc_buttons_title)
            .setItems(list.map { it.text }.toTypedArray()) { _, which -> pressInline(m, list[which]) }
            .setNegativeButton(R.string.channel_check_close, null)
            .show()
    }

    /** Pulsa un botón de un bot (en línea bajo el mensaje o de la lista de botones). */
    private fun pressInline(m: TgMessage, b: com.example.superplayer.telegram.TgButton) {
        when (b.kind) {
            "cb" -> backend?.pressButton(m.chatId, m.messageId, b.data) { answer, url ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (url != null) { if (isTgLink(url)) openTgLink(url) else openLink(url) }
                    if (answer != null) Toast.makeText(this, answer, Toast.LENGTH_LONG).show()
                    scheduleReload(1000)
                }
            }
            "url" -> when {
                isTgLink(b.data) -> openTgLink(b.data)
                com.example.superplayer.player.PageStreamResolver.isServerButton(b.text, b.data) -> playHosters(m, b)
                else -> openLink(b.data, hosterName(m, b.text))
            }
            "txt" -> sendToCurrentChat(b.data)
            else -> Toast.makeText(this, R.string.tgacc_btn_unsupported, Toast.LENGTH_SHORT).show()
        }
    }

    private fun dpPx(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun makeBotButton(text: String): android.widget.Button = android.widget.Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 14f
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        minHeight = 0
        minimumHeight = dpPx(40)
        minWidth = 0
        minimumWidth = 0
        setPadding(dpPx(8), dpPx(6), dpPx(8), dpPx(6))
        setTextColor(androidx.core.content.ContextCompat.getColor(context, R.color.on_background))
        setBackgroundResource(R.drawable.bg_tg_inline_btn)
        stateListAnimator = null
        isFocusable = true
    }

    /** Pinta los botones en línea de un mensaje (filas como las manda el bot) debajo de la burbuja. */
    private fun fillInlineButtons(container: LinearLayout, m: TgMessage) {
        container.removeAllViews()
        val inline = m.buttons.filter { it.kind != "txt" }
        if (inline.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        for ((_, rowButtons) in inline.groupBy { it.row }.toSortedMap()) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (b in rowButtons) {
                val label = when (b.kind) {
                    "url" -> "↗ " + b.text
                    else -> b.text
                }
                val btn = makeBotButton(label)
                btn.setOnClickListener { pressInline(m, b) }
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                lp.setMargins(dpPx(2), dpPx(2), dpPx(2), dpPx(2))
                row.addView(btn, lp)
            }
            container.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    /** Botón flotante «ir al último mensaje»: en el chat sale si no estás abajo del todo; en la galería (lo nuevo arriba), si no estás arriba. */
    private fun updateToLast() {
        val rv = binding.recyclerView
        val lm = rv.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager
        val n = rv.adapter?.itemCount ?: 0
        val inChat = currentChat != null && !searching && state == TgAuthState.READY && n > 6
        val show = inChat && lm != null && (
            if (rv.adapter === chatAdapter) lm.findLastVisibleItemPosition() < n - 2 else lm.findFirstVisibleItemPosition() > 4
            )
        binding.tgToLast.text = if (rv.adapter === chatAdapter) "⬇" else "⬆"
        binding.tgToLast.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** Teclado de respuesta del bot, encima de la caja de texto (como en Telegram), con el botón ⌨ para ocultarlo. */
    private fun updateKeyboard() {
        updateLiveBanner()
        val kb = if (currentChat == null || searching) emptyList()
        else messages.take(15).firstOrNull { m -> m.buttons.any { it.kind == "txt" } }?.buttons?.filter { it.kind == "txt" }.orEmpty()
        binding.tgKbdToggle.visibility = if (kb.isEmpty()) View.GONE else View.VISIBLE
        binding.tgCmds.visibility = if (currentChat?.kind == "bot" && !searching) View.VISIBLE else View.GONE
        updateToLast()
        val panel = binding.tgKeyboard
        if (kb.isEmpty() || kbHidden) {
            binding.tgKeyboardScroll.visibility = View.GONE
            panel.removeAllViews()
            return
        }
        panel.removeAllViews()
        val rows = kb.groupBy { it.row }.toSortedMap()
        for ((_, rowButtons) in rows) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (b in rowButtons) {
                val btn = makeBotButton(b.text)
                btn.setOnClickListener {
                    scrollToEnd = true
                    sendToCurrentChat(b.data)
                }
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                lp.setMargins(dpPx(2), dpPx(2), dpPx(2), dpPx(2))
                row.addView(btn, lp)
            }
            panel.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val lp = binding.tgKeyboardScroll.layoutParams
        lp.height = if (rows.size > 4) dpPx(4 * 46) else ViewGroup.LayoutParams.WRAP_CONTENT
        binding.tgKeyboardScroll.layoutParams = lp
        binding.tgKeyboardScroll.visibility = View.VISIBLE
    }

    /** Una web va al apartado Web de la app; los enlaces internos de Telegram (t.me, tg://) siguen con Telegram. */
    private fun openWeb(url: String) {
        startActivity(Intent(this, WebActivity::class.java).setData(Uri.parse(url)))
    }

    private fun isDirectMedia(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return listOf(".m3u8", ".mpd", ".mp4", ".mkv", ".m4v", ".mp3", ".aac", ".ts").any { path.endsWith(it) }
    }

    /** El directo (llamada de vídeo del chat) se ve en la app oficial de Telegram: se abre el chat ahí, donde sale el aviso del directo. */
    private fun openLiveInTelegram(chat: TgChat) {
        val id = chat.id
        val uri = when {
            id <= -1_000_000_000_000L -> "https://t.me/c/${-id - 1_000_000_000_000L}/1"
            id < 0 -> "tg://openmessage?chat_id=${-id}"
            else -> "tg://openmessage?user_id=$id"
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(null))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.tgacc_live_error, Toast.LENGTH_LONG).show()
        }
    }

    /** Botones de servidores de vídeo de la ficha, los que mejor han funcionado primero. */
    private fun orderedHosters(m: TgMessage): List<com.example.superplayer.telegram.TgButton> =
        m.buttons.filter { it.kind == "url" && com.example.superplayer.player.PageStreamResolver.isServerButton(it.text, it.data) }
            .sortedByDescending { com.example.superplayer.data.HosterStats.score(this, it.data) }

    /** Reproduce el servidor elegido y deja los demás de la ficha como relevo por si falla. */
    private fun playHosters(m: TgMessage, chosen: com.example.superplayer.telegram.TgButton) {
        fun st(b: com.example.superplayer.telegram.TgButton) =
            Stream(name = hosterName(m, b.text).take(80), type = "PAGE", url = b.data, icon = null, category = "Telegram")
        PlayerActivity.pendingAlternates = orderedHosters(m).filter { it !== chosen && it.data != chosen.data }.map { st(it) }
        open(st(chosen))
    }

    /** Nombre para el reproductor: título de la ficha (primera línea con letras) + servidor. */
    private fun hosterName(m: TgMessage, server: String): String {
        val title = m.text.lines().map { it.replace(Regex("^[^\\p{L}\\p{N}]+"), "").trim() }.firstOrNull { it.isNotEmpty() } ?: ""
        val srv = server.replace(Regex("^[^\\p{L}\\p{N}]+"), "").trim()
        return (title.take(50) + if (srv.isNotEmpty()) " · $srv" else "").ifEmpty { "Vídeo" }
    }

    private fun openLink(url: String, name: String? = null) {
        // Servidores de vídeo (uqload, streamtape, powvideo…): se busca el vídeo solo y se reproduce dentro de la app.
        if (com.example.superplayer.player.PageStreamResolver.isHoster(url)) {
            playUrl(url, name ?: (try { Uri.parse(url).host } catch (e: Exception) { null } ?: "Vídeo"))
            return
        }
        if (!isTgLink(url) && (url.startsWith("http://", true) || url.startsWith("https://", true))) {
            openWeb(url)
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.cine_trailer_error, Toast.LENGTH_SHORT).show()
        }
    }

    // -----------------------------------------------------------------
    // Acciones
    // -----------------------------------------------------------------

    // ------------------------------------------------------------------
    // Selección múltiple: reenviar o copiar los enlaces de varios mensajes a la vez
    // ------------------------------------------------------------------

    private var selectionMode: androidx.appcompat.view.ActionMode? = null
    private val selected = LinkedHashMap<String, TgMessage>()

    private fun selKey(m: TgMessage) = "${m.chatId}:${m.messageId}"
    private fun isSel(list: List<TgMessage>) = list.isNotEmpty() && list.all { selKey(it) in selected }
    private fun selectionOverlay(on: Boolean): android.graphics.drawable.Drawable? =
        if (on) android.graphics.drawable.ColorDrawable(0x66FF6B4A) else null

    private fun refreshSelectionUi() {
        adapter.refreshSel()
        chatAdapter.refreshSel()
        mediaAdapter.refreshSel()
        selectionMode?.title = getString(R.string.tgsel_count, selected.size)
    }

    private fun toggleSel(list: List<TgMessage>) {
        val allIn = isSel(list)
        for (m in list) if (allIn) selected.remove(selKey(m)) else selected[selKey(m)] = m
        refreshSelectionUi()
    }

    private fun startSelection(initial: List<TgMessage> = emptyList()) {
        if (selectionMode == null) {
            selectionMode = startSupportActionMode(object : androidx.appcompat.view.ActionMode.Callback {
                override fun onCreateActionMode(mode: androidx.appcompat.view.ActionMode, menu: Menu): Boolean {
                    menu.add(0, 1, 0, R.string.tgsel_forward).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    menu.add(0, 2, 1, R.string.tgsel_links).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                    menu.add(0, 4, 2, R.string.tgsel_save).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                    menu.add(0, 3, 3, R.string.tgsel_all).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                    return true
                }

                override fun onPrepareActionMode(mode: androidx.appcompat.view.ActionMode, menu: Menu) = false

                override fun onActionItemClicked(mode: androidx.appcompat.view.ActionMode, item: MenuItem): Boolean {
                    when (item.itemId) {
                        1 -> forwardSelected()
                        2 -> copySelectedLinks()
                        3 -> selectAllVisible()
                        4 -> saveSelectedFiles()
                    }
                    return true
                }

                override fun onDestroyActionMode(mode: androidx.appcompat.view.ActionMode) {
                    selectionMode = null
                    selected.clear()
                    refreshSelectionUi()
                    updateBack()
                }
            })
            updateBack()
        }
        if (initial.isNotEmpty()) toggleSel(initial) else refreshSelectionUi()
    }

    private fun selectAllVisible() {
        val all: List<TgMessage> = when {
            searching -> searchResults.orEmpty()
            currentChat != null && mediaMode -> mediaAdapter.allSelectables()
            else -> messages.toList()
        }
        for (m in all) selected[selKey(m)] = m
        refreshSelectionUi()
    }

    /** Mensajes elegidos, de más antiguo a más nuevo dentro de cada chat (para que lleguen en orden). */
    private fun selectedReal(): List<TgMessage> =
        selected.values.mapNotNull { realMessage(it) }.sortedWith(compareBy({ it.chatId }, { it.messageId }))

    private fun forwardSelected() {
        val msgs = selectedReal()
        if (msgs.isEmpty()) {
            Toast.makeText(this, R.string.tgsel_none, Toast.LENGTH_SHORT).show()
            return
        }
        pickDestination { chat, topicId ->
            var ok = 0
            var i = 0
            fun next() {
                if (i >= msgs.size) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(this, getString(R.string.tgsel_fwd_done, ok, msgs.size, chat.title), Toast.LENGTH_LONG).show()
                        selectionMode?.finish()
                    }
                    return
                }
                val m = msgs[i++]
                val b = backend
                if (b == null) { next(); return }
                b.forwardMessage(m.chatId, m.messageId, chat.id, topicId) { r ->
                    if (r) ok++
                    next()
                }
            }
            next()
        }
    }

    /** Nombre de archivo para guardar un mensaje en el móvil. */
    private fun saveName(m: TgMessage): String {
        val n = m.fileName?.takeIf { it.isNotBlank() }
        val raw = n ?: when (m.kind) {
            "photo" -> "foto_${m.messageId}.jpg"
            "video", "animation" -> "video_${m.messageId}.mp4"
            "audio" -> "audio_${m.messageId}.mp3"
            "voice" -> "nota_${m.messageId}.ogg"
            else -> "archivo_${m.messageId}"
        }
        return raw.replace(Regex("[\\\\/:*?\"<>|]"), "_")
    }

    /** Copia un archivo ya descargado a Descargas/Socram TV (Android 10+) o a la carpeta de la app (antes). */
    private fun copyToDownloads(src: File, name: String, mime: String?): Boolean = try {
        val type = mime ?: java.net.URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val cv = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, type)
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/Socram TV")
            }
            val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
            val out = if (uri != null) contentResolver.openOutputStream(uri) else null
            if (out == null) {
                false
            } else {
                out.use { o -> src.inputStream().use { it.copyTo(o) } }
                true
            }
        } else {
            val dir = File(getExternalFilesDir(null), "Descargas")
            dir.mkdirs()
            src.copyTo(File(dir, name), overwrite = true)
            true
        }
    } catch (e: Exception) {
        false
    }

    /** Descarga los archivos elegidos, uno tras otro, y los copia a Descargas/Socram TV del móvil. */
    private fun saveSelectedFiles() {
        val b = backend ?: return
        val msgs = selectedReal().filter { it.fileId?.toIntOrNull() != null }
        if (msgs.isEmpty()) {
            Toast.makeText(this, R.string.tgsel_nofiles, Toast.LENGTH_SHORT).show()
            return
        }
        var cancelled = false
        var current = 0
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.tgsel_saving)
            .setMessage("0 / ${msgs.size}")
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                cancelled = true
                if (current != 0) b.cancelDownload(current)
            }
            .show()
        var ok = 0
        var i = 0
        fun wrapUp() {
            runOnUiThread {
                dialog.dismiss()
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(this, getString(R.string.tgsel_save_done, ok, msgs.size), Toast.LENGTH_LONG).show()
                if (!cancelled) selectionMode?.finish()
            }
        }
        fun next() {
            if (cancelled || i >= msgs.size) {
                wrapUp()
                return
            }
            val m = msgs[i++]
            val idx = i
            val fileId = m.fileId?.toIntOrNull()
            if (fileId == null) { next(); return }
            current = fileId
            val name = saveName(m)
            b.download(fileId, { done, total ->
                runOnUiThread {
                    val pct = if (total > 0) " " + (done * 100 / total) + " %" else ""
                    dialog.setMessage("$idx / ${msgs.size}  $name$pct")
                }
            }, { path ->
                current = 0
                if (path.isNullOrEmpty()) {
                    next()
                } else {
                    Thread {
                        if (copyToDownloads(File(path), name, m.mime)) ok++
                        next()
                    }.start()
                }
            })
        }
        next()
    }

    private fun copySelectedLinks() {
        val msgs = selectedReal()
        if (msgs.isEmpty()) {
            Toast.makeText(this, R.string.tgsel_none, Toast.LENGTH_SHORT).show()
            return
        }
        val links = ArrayList<String>()
        var i = 0
        fun next() {
            if (i >= msgs.size) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (links.isEmpty()) {
                        Toast.makeText(this, R.string.tgacc_no_link, Toast.LENGTH_SHORT).show()
                    } else {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("telegram", links.joinToString("\n")))
                        Toast.makeText(this, getString(R.string.tgsel_links_done, links.size), Toast.LENGTH_SHORT).show()
                        selectionMode?.finish()
                    }
                }
                return
            }
            val m = msgs[i++]
            val b = backend
            if (b == null) { next(); return }
            b.messageLink(m.chatId, m.messageId) { link ->
                if (link != null) links.add(link)
                next()
            }
        }
        next()
    }

    /** Abre el chat donde está el mensaje y salta hasta él (desde los resultados de búsqueda, favoritos…). */
    private fun goToMessageChat(m: TgMessage) {
        val chat = chats.firstOrNull { it.id == m.chatId }
            ?: folderChats.firstOrNull { it.id == m.chatId }
            ?: TgChat(m.chatId, m.chatTitle.ifEmpty { getString(R.string.tgacc_title) }, m.chatType.ifEmpty { "group" }, 0L)
        openChat(chat, m.messageId)
    }

    /** ¿El mensaje está en otro chat distinto del que se ve ahora (p. ej. un resultado de búsqueda global)? */
    private fun isElsewhere(m: TgMessage) = m.chatId != 0L && currentChat?.id != m.chatId

    private fun onMessageClick(m: TgMessage, withButtons: Boolean = true) {
        // Una lista (archivo .m3u/.w3u/.json…): se abre directa en su ventana; las opciones de siempre, con pulsación larga.
        if (m.fileId != null && looksLikePlaylist(m) && !isImageMsg(m)) {
            openListViewer(m)
            return
        }
        // Un libro (PDF o EPUB): se descarga y se abre en el lector.
        if (isBookMsg(m)) {
            openBook(m)
            return
        }
        // Ficha de un bot de películas (foto + datos + botones de servidores): se ve como una ficha, no como un menú.
        if (withButtons && isImageMsg(m) && m.text.isNotBlank() && m.buttons.any { it.kind == "url" }) {
            showBotFicha(m)
            return
        }
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        if (isElsewhere(m)) {
            labels.add(getString(R.string.tgacc_go_chat, m.chatTitle.ifEmpty { getString(R.string.tgacc_title) }))
            actions.add { goToMessageChat(m) }
        }
        if (withButtons && m.buttons.isNotEmpty()) {
            labels.add(getString(R.string.tgacc_buttons, m.buttons.size))
            actions.add { showButtons(m) }
        }
        if (currentChat != null && !searching && (isImageMsg(m) || isAudioMsg(m))) {
            val chatAlbum = findChatAlbum(m)
            if (chatAlbum != null && chatAlbum.tracks.isNotEmpty()) {
                labels.add(getString(R.string.music_chat_open, chatAlbum.tracks.size))
                actions.add { openChatAlbum(m) }
            }
        }
        if (m.fileId != null) {
            if (m.kind == "photo" || (m.kind == "document" && (m.mime ?: "").startsWith("image/"))) {
                labels.add(getString(R.string.tgacc_view_photo))
                actions.add { viewPhoto(m) }
            } else if (looksLikePlaylist(m)) {
                labels.add(getString(R.string.tg_load_as_main))
                actions.add { loadPlaylistFile(m) { data -> TelegramImport.openInMain(this, data) } }
                labels.add(getString(R.string.tg_open_playlist))
                actions.add { openPlaylist(m) }
            } else if (m.kind == "document" && MusicArchive.isZip(m.fileName) && m.size > 0) {
                labels.add(getString(R.string.music_open))
                actions.add { openMusicAlbum(m) }
            } else if (m.kind == "document" && RarVolumes.isRar(m.fileName) && m.size > 0) {
                labels.add(getString(R.string.tgrar_play))
                actions.add { playRar(m) }
                labels.add(getString(R.string.music_open))
                actions.add { openMusicAlbum(m) }
            } else if (m.kind != "document" || looksLikeMedia(m)) {
                if (m.size > 0) {
                    labels.add(getString(R.string.tgacc_stream_play))
                    actions.add { streamPlay(m) }
                }
                labels.add(getString(R.string.tgacc_download_play))
                actions.add { downloadAndPlay(m) }
            }
        }
        val optUrls = HashSet<String>()
        val opts = linkOptions(m)
        if (opts.isNotEmpty()) {
            optUrls.addAll(opts.map { it.url })
            labels.add(getString(R.string.tg_play_options, opts.size))
            actions.add { showLinkOptions(m) }
        }
        for (link in m.links) {
            if (link in optUrls) continue
            if (isTgLink(link)) {
                labels.add(getString(R.string.tgacc_open_link, link.removePrefix("https://").removePrefix("http://").take(40)))
                actions.add { openTgLink(link) }
                continue
            }
            if (TelegramImport.looksLikeListUrl(link)) {
                labels.add(getString(R.string.tgview_open, link.removePrefix("https://").removePrefix("http://").take(40)))
                actions.add { openListViewerUrl(link) }
            }
            val short = link.removePrefix("https://").removePrefix("http://").take(60)
            if (isDirectMedia(link)) {
                labels.add("▶ $short")
                actions.add { playUrl(link, m.text.lineSequence().firstOrNull { it.isNotBlank() } ?: link) }
            } else {
                // Una página web: se abre en el apartado Web (el reproductor queda en la pulsación larga).
                labels.add(getString(R.string.tgweb_open, short))
                actions.add { openWeb(link) }
            }
        }
        when {
            actions.isEmpty() -> if (m.text.isNotBlank()) {
                AlertDialog.Builder(this)
                    .setMessage(m.text)
                    .setPositiveButton(R.string.channel_check_close, null)
                    .show()
            } else {
                Toast.makeText(this, R.string.tg_nothing_to_play, Toast.LENGTH_SHORT).show()
            }
            actions.size == 1 -> actions[0]()
            else -> AlertDialog.Builder(this)
                .setTitle(messageTitle(m))
                .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
                .show()
        }
    }

    private val reMsgLink = Regex("(?i)t\\.me/(?:c/\\d+/\\d+(?:/\\d+)?|[a-z][a-z0-9_]{3,}/\\d+(?:/\\d+)?)/?(?:\\?.*)?$")
    private val reUrlInText = Regex("https?://\\S+|(?:t|telegram)\\.me/\\S+")

    /** Enlace a un mensaje concreto (t.me/c/<chat>/<mensaje>, t.me/c/<chat>/<tema>/<mensaje>, t.me/nombre/<mensaje>). */
    private fun isTgMessageLink(url: String): Boolean = isTgLink(url) && reMsgLink.containsMatchIn(url.trim())

    /**
     * Mensajes con enlaces a otro mensaje de Telegram (donde está el vídeo de verdad) -p. ej. una imagen con
     * "Peli (2025) https://t.me/c/…/…"-: cada enlace se añade como un "vídeo" más, con el título de su línea,
     * para que se una a su imagen y a sus versiones/capítulos igual que un vídeo normal.
     */
    private fun withLinkVideos(list: List<TgMessage>): List<TgMessage> {
        val out = ArrayList<TgMessage>(list.size)
        for ((idx, m) in list.withIndex()) {
            out.add(m)
            if (isVideoMsg(m)) continue
            val links = m.links.filter { isTgMessageLink(it) }.distinct()
            if (links.isEmpty()) continue
            // Foto con «Play: enlace» y el propio vídeo publicado justo al lado: se queda la foto + el vídeo y se ignora el enlace.
            if (isImageMsg(m) && (maxOf(0, idx - 2)..minOf(list.lastIndex, idx + 2)).any { j ->
                    j != idx && list[j].chatId == m.chatId && isVideoMsg(list[j]) }) continue
            val lines = m.text.lineSequence().filter { it.isNotBlank() }.toList()
            for ((i, link) in links.withIndex()) {
                val own = lines.firstOrNull { it.contains(link) || it.contains(link.removePrefix("https://").removePrefix("http://")) }
                val raw = own?.replace(reUrlInText, "")
                    ?: (if (links.size == lines.size) lines[i] else lines.firstOrNull())
                    ?: ""
                var title = raw.trim().trim('-', ':', '|', ' ', '·')
                if (title.isEmpty()) title = lines.firstOrNull()?.replace(reUrlInText, "")?.trim()?.trim('-', ':', '|', ' ', '·').orEmpty()
                out.add(m.copy(messageId = m.messageId + i + 1, text = title, kind = "linkvideo", fileId = null, fileName = null,
                    mime = null, size = 0L, links = listOf(link), buttons = emptyList(), thumbId = 0))
            }
        }
        return out
    }

    private val linkVideoCache = HashMap<String, TgMessage>()

    /** Busca el vídeo al que lleva un enlace interno de Telegram y lo reproduce. */
    private fun playLinkVideo(link: String) {
        val b = backend ?: return
        val cached = linkVideoCache[link]
        if (cached != null) {
            playVideo(cached)
            return
        }
        Toast.makeText(this, R.string.tgvid_searching, Toast.LENGTH_SHORT).show()
        b.resolveLink(link, false) { target ->
            if (target == null || target.chat.id == 0L || target.messageId == 0L) {
                runOnUiThread { if (!isFinishing && !isDestroyed) Toast.makeText(this, R.string.tgacc_link_error, Toast.LENGTH_LONG).show() }
                return@resolveLink
            }
            // El enlace suele llevar a la ficha (foto + texto) y el vídeo es uno de los mensajes siguientes del mismo chat/tema.
            // La primera petición a un chat sin caché a veces solo devuelve el propio mensaje: se repite hasta 4 veces.
            val isVid = { x: TgMessage -> x.kind != "linkvideo" && !isImageMsg(x) && isVideoMsg(x) && (x.fileId != null || x.kind == "video") }
            fun attempt(n: Int) {
                b.loadHistory(target.chat.id, target.chat.title, target.messageId, -9) { batch ->
                    val exact = batch.firstOrNull { it.messageId == target.messageId }
                    val found = if (exact != null && isVid(exact)) exact
                    else batch.filter { it.chatId == target.chat.id && it.messageId > target.messageId && isVid(it) }
                        .sortedBy { it.messageId }
                        .firstOrNull { v -> batch.count { it.messageId > target.messageId && it.messageId < v.messageId } <= 8 }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (found != null) {
                            linkVideoCache[link] = found
                            playVideo(found)
                        } else if (n < 3) {
                            window.decorView.postDelayed({ attempt(n + 1) }, 900)
                        } else {
                            Toast.makeText(this, getString(R.string.tgvid_link_nofile) + " (" + batch.size + " msg, " +
                                batch.count { it.messageId > target.messageId } + " nuevos)", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            attempt(0)
        }
    }

    private fun isTgLink(url: String): Boolean {
        val u = url.lowercase().removePrefix("https://").removePrefix("http://")
        return u.startsWith("t.me/") || u.startsWith("telegram.me/") || u.startsWith("telegram.dog/") || u.startsWith("tg://")
    }

    /** Abre dentro de la app un enlace interno de Telegram (usuario, canal, grupo, bot, invitación, mensaje). */
    private fun openTgLink(link: String, join: Boolean = false) {
        val b = backend ?: return
        Toast.makeText(this, R.string.tg_loading, Toast.LENGTH_SHORT).show()
        b.resolveLink(link, join) { target ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    target == null -> Toast.makeText(this, R.string.tgacc_link_error, Toast.LENGTH_LONG).show()
                    target.chat.id == 0L -> AlertDialog.Builder(this)
                        .setMessage(getString(R.string.tgacc_join_confirm, target.chat.title))
                        .setPositiveButton(android.R.string.ok) { _, _ -> openTgLink(link, true) }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                    else -> {
                        val here = currentChat
                        if (here != null && !showingTopics) navStack.add(NavEntry(here, currentTopic, currentAnchor()))
                        else if (here != null) navStack.add(NavEntry(here, null, 0L))
                        openChat(target.chat, target.messageId, target.startParam, keepStack = true)
                    }
                }
            }
        }
    }

    private fun looksLikePlaylist(m: TgMessage): Boolean {
        if (m.kind != "document" || m.size > 30_000_000) return false
        return TelegramImport.looksLikeListName(m.fileName) || TelegramImport.looksLikeListMime(m.mime)
    }

    private fun looksLikeMedia(m: TgMessage): Boolean {
        val mime = (m.mime ?: "").lowercase()
        val name = (m.fileName ?: "").lowercase()
        return mime.startsWith("video/") || mime.startsWith("audio/") ||
            listOf(".mp4", ".mkv", ".avi", ".mov", ".webm", ".ts", ".mp3", ".m4a", ".flac", ".ogg").any { name.endsWith(it) }
    }

    /** Descarga el archivo del mensaje mostrando el progreso y llama a [onPath] con la ruta local. */
    private fun download(m: TgMessage, onPath: (String) -> Unit) {
        val fileId = m.fileId?.toIntOrNull() ?: return
        val b = backend ?: return
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.tgacc_downloading)
            .setMessage("0 %")
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> b.cancelDownload(fileId) }
            .show()
        downloadDialog = dialog
        b.download(fileId, { done, total ->
            runOnUiThread {
                val text = if (total > 0) {
                    String.format(java.util.Locale.US, "%d %%  (%.1f / %.1f MB)", done * 100 / total, done / 1048576.0, total / 1048576.0)
                } else {
                    String.format(java.util.Locale.US, "%.1f MB", done / 1048576.0)
                }
                dialog.setMessage(text)
            }
        }, { path ->
            runOnUiThread {
                dialog.dismiss()
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (path.isNullOrEmpty()) {
                    Toast.makeText(this, getString(R.string.tg_file_error, ""), Toast.LENGTH_LONG).show()
                } else {
                    onPath(path)
                }
            }
        })
    }

    /** Reproduce sin descargar el archivo entero: un servidor local pide a TDLib solo los trozos necesarios. */
    /** Stream de reproducción directa de un mensaje con archivo, o null si no se puede emitir (sin id o sin tamaño). */
    private fun streamFor(m: TgMessage): Stream? {
        val b = backend ?: return null
        val fileId = m.fileId?.toIntOrNull() ?: return null
        if (m.size <= 0) return null
        val name = m.fileName ?: m.text.lineSequence().firstOrNull { it.isNotBlank() } ?: m.chatTitle
        val audio = m.kind == "audio" || m.kind == "voice" || (m.mime ?: "").startsWith("audio/")
        val mime = m.mime ?: if (audio) "audio/mpeg" else "video/mp4"
        val url = TgStreamServer.urlFor(b, fileId, m.size, mime)
        if (!audio) {
            TgWatched.register(url, watchKey(m))
            TgResume.register(url, watchKey(m), m, m.thumbId)
        }
        return Stream(name = name, type = if (audio) "MP3" else "MP4", url = url, icon = null, category = "Telegram")
    }

    /** [queue]: los capítulos de la serie en orden; al acabar uno, el reproductor salta al siguiente con cuenta atrás. */
    private fun streamPlay(m: TgMessage, queue: List<TgMessage> = emptyList()) {
        val stream = streamFor(m) ?: return
        val appCtx = applicationContext
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        TgStreamServer.onProblem = { msg ->
            handler.post { android.widget.Toast.makeText(appCtx, "Telegram sin datos: $msg", android.widget.Toast.LENGTH_LONG).show() }
        }
        val list = if (queue.size > 1) queue.mapNotNull { streamFor(it) } else emptyList()
        open(stream, if (list.any { it.id == stream.id }) list else emptyList())
    }

    /**
     * Vídeo en un RAR por partes (nombre.part1.rar, .part2.rar…): busca todas las partes en el chat,
     * lee sus cabeceras y lo reproduce como un solo archivo, sin descomprimir ni descargar todo.
     * Solo vale si el RAR no está comprimido ni tiene contraseña (ver [RarVolumes]).
     */
    private fun playRar(m: TgMessage) {
        val b = backend ?: return
        val name = m.fileName ?: return
        val base = RarVolumes.baseName(name)
        val known = messages.toList()
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.tgrar_reading)
            .setMessage(base)
            .setCancelable(true)
            .show()
        var cancelled = false
        dialog.setOnCancelListener { cancelled = true }
        Thread {
            val latch = java.util.concurrent.CountDownLatch(1)
            var found: List<TgMessage> = emptyList()
            b.searchMessages(base, m.chatId, "document") { found = it; latch.countDown() }
            latch.await(25, java.util.concurrent.TimeUnit.SECONDS)
            val parts = (known + found + m)
                .filter { it.chatId == m.chatId && it.fileId != null && it.size > 0 && RarVolumes.isRar(it.fileName) &&
                    RarVolumes.baseName(it.fileName!!).equals(base, ignoreCase = true) }
                .distinctBy { RarVolumes.index(it.fileName!!) }
                .sortedBy { RarVolumes.index(it.fileName!!) }
            // Partes que faltan (p. ej. hay la 1 y la 3 pero no la 2).
            val idx = parts.map { RarVolumes.index(it.fileName!!) }
            val first = if (idx.firstOrNull() == 0) 0 else 1
            val missing = if (idx.isEmpty()) emptyList() else (first..idx.last()).filter { it !in idx }
            var error: String? = null
            var video: RarVideo? = null
            if (missing.isNotEmpty()) {
                error = getString(R.string.tgrar_err_missing, missing.joinToString(", "))
            } else {
                when (val r = RarVolumes.build(b, parts.map { (it.fileId!!.toInt()) to it.size })) {
                    is RarVolumes.Result.Ok -> video = r.video
                    is RarVolumes.Result.Fail -> error = getString(
                        when (r.code) {
                            "compressed" -> R.string.tgrar_err_compressed
                            "encrypted" -> R.string.tgrar_err_encrypted
                            "novideo" -> R.string.tgrar_err_novideo
                            else -> R.string.tgrar_err_read
                        }
                    )
                }
            }
            runOnUiThread {
                dialog.dismiss()
                if (cancelled || isFinishing || isDestroyed) return@runOnUiThread
                val v = video
                if (v == null) {
                    AlertDialog.Builder(this).setMessage(error ?: getString(R.string.tgrar_err_read))
                        .setPositiveButton(android.R.string.ok, null)
                        .setNeutralButton(R.string.music_open) { _, _ -> openMusicAlbum(m) }
                        .show()
                    return@runOnUiThread
                }
                val appCtx = applicationContext
                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                TgStreamServer.onProblem = { msg ->
                    handler.post { android.widget.Toast.makeText(appCtx, "Telegram sin datos: $msg", android.widget.Toast.LENGTH_LONG).show() }
                }
                val url = TgStreamServer.urlForRar(b, v)
                TgWatched.register(url, watchKey(m)) // al verlo casi entero queda marcado como visto en la ficha
                open(Stream(name = base, type = "MP4", url = url, icon = null, category = "Telegram"))
            }
        }.start()
    }

    /**
     * Álbum de música en un ZIP (o RAR sin comprimir): descarga el archivo, saca las pistas a la caché
     * y abre la pantalla de música. Si ya se abrió antes, entra directo.
     */
    // ---- Álbum desde un chat: «foto con datos del álbum» + pistas de audio seguidas (+ un mensaje «Finished.») ----

    private class ChatAlbum(val image: TgMessage?, val tracks: List<TgMessage>)

    private val reAudioExt = Regex("(?i)\\.(mp3|flac|m4a|aac|ogg|opus|wav|wma)$")
    private val reFinished = Regex("(?i)\\b(finished|terminad[oa]|completad[oa]|finalizad[oa]|done)\\b")
    private val reAlbumTitle = Regex("(?i)(?:album\\s*title|t[ií]tulo(?:\\s*del)?\\s*[aá]lbum|[aá]lbum)\\s*:\\s*([^\\n]+)")
    private val reAlbumArtist = Regex("(?i)(?:artist|artista)\\s*:\\s*([^\\n]+)")

    private fun isAudioMsg(m: TgMessage): Boolean {
        if (m.fileId == null) return false
        if (m.kind == "audio") return true
        return m.kind == "document" && ((m.mime ?: "").startsWith("audio/") || reAudioExt.containsMatchIn(m.fileName.orEmpty()))
    }

    /** El álbum al que pertenece [anchor] (su foto o una de sus pistas) entre los mensajes ya cargados del chat; null si no hay pistas. */
    private fun findChatAlbum(anchor: TgMessage): ChatAlbum? {
        val asc = messages.distinctBy { it.chatId to it.messageId }.sortedBy { it.messageId }
        val i = asc.indexOfFirst { it.chatId == anchor.chatId && it.messageId == anchor.messageId }
        if (i < 0) return null
        var start = i
        if (isAudioMsg(anchor)) {
            // Hacia atrás, hasta la foto que abre el álbum (si no la hay, hasta la primera pista seguida).
            var j = i - 1
            var img = -1
            var firstAudio = i
            var steps = 0
            while (j >= 0 && steps < 80) {
                val x = asc[j]
                if (isImageMsg(x)) { img = j; break }
                if (isAudioMsg(x)) firstAudio = j
                else if (x.fileId == null && reFinished.containsMatchIn(x.text)) break
                j--
                steps++
            }
            start = if (img >= 0) img else firstAudio
        }
        val first = asc[start]
        val image = if (isImageMsg(first)) first else null
        val tracks = ArrayList<TgMessage>()
        var k = if (image != null) start + 1 else start
        var seenAudio = false
        while (k < asc.size && tracks.size < 300) {
            val x = asc[k]
            if (isAudioMsg(x)) { tracks.add(x); seenAudio = true }
            else if (isImageMsg(x) && seenAudio) break
            else if (x.fileId == null && reFinished.containsMatchIn(x.text) && seenAudio) break
            k++
        }
        return if (tracks.isEmpty()) null else ChatAlbum(image, tracks)
    }

    /** Abre el reproductor de música con las pistas del álbum (emitidas desde Telegram, sin bajarlas antes) y la foto como portada. */
    private fun openChatAlbum(anchor: TgMessage) {
        val b = backend ?: return
        val alb = findChatAlbum(anchor)
        if (alb == null) {
            Toast.makeText(this, R.string.music_chat_none, Toast.LENGTH_LONG).show()
            return
        }
        val appCtx = applicationContext
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        TgStreamServer.onProblem = { msg ->
            handler.post { android.widget.Toast.makeText(appCtx, "Telegram sin datos: $msg", android.widget.Toast.LENGTH_LONG).show() }
        }
        val tracks = alb.tracks.mapNotNull { m ->
            streamFor(m)?.let { MusicArchive.Track(MusicArchive.titleOf(m.fileName ?: titleOf(m)), it.url) }
        }
        if (tracks.isEmpty()) {
            Toast.makeText(this, R.string.music_chat_none, Toast.LENGTH_LONG).show()
            return
        }
        val cap = alb.image?.text.orEmpty()
        val title = reAlbumTitle.find(cap)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
        val artist = reAlbumArtist.find(cap)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
        val name = listOfNotNull(title, artist).joinToString(" — ").ifEmpty {
            alb.image?.let { titleOf(it) }?.takeIf { it.isNotBlank() } ?: currentChat?.title ?: getString(R.string.music_chat_default)
        }
        fun go(cover: String?) {
            MusicPlayerActivity.pendingAlbum = MusicArchive.Album(name, tracks, cover)
            startActivity(Intent(this, MusicPlayerActivity::class.java).putExtra(MusicPlayerActivity.EXTRA_PENDING, true))
        }
        val fid = alb.image?.fileId?.toIntOrNull()
        if (fid == null) {
            go(null)
        } else {
            Toast.makeText(this, R.string.music_chat_loading, Toast.LENGTH_SHORT).show()
            b.download(fid, { _, _ -> }, { path ->
                runOnUiThread { if (!isFinishing && !isDestroyed) go(path) }
            })
        }
    }

    private fun openMusicAlbum(m: TgMessage) {
        val root = java.io.File(cacheDir, "tgmusic")
        val dir = java.io.File(root, "${m.chatId}_${m.messageId}")
        if (MusicArchive.cached(dir) != null) {
            dir.setLastModified(System.currentTimeMillis())
            startActivity(MusicPlayerActivity.intent(this, dir))
            return
        }
        val albumName = (m.fileName ?: "Álbum").substringBeforeLast('.').replace('_', ' ')
        download(m) { path ->
            var cancelled = false
            val dialog = AlertDialog.Builder(this)
                .setTitle(R.string.music_preparing)
                .setMessage("")
                .setCancelable(false)
                .setNegativeButton(android.R.string.cancel) { _, _ -> cancelled = true }
                .show()
            Thread {
                val res = MusicArchive.extract(java.io.File(path), dir, albumName, { d, t ->
                    runOnUiThread { dialog.setMessage(getString(R.string.music_extracting, d, t)) }
                }, { cancelled })
                runOnUiThread {
                    dialog.dismiss()
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    when (res) {
                        is MusicArchive.Result.Ok -> {
                            MusicArchive.prune(root, 5)
                            startActivity(MusicPlayerActivity.intent(this, dir))
                        }
                        is MusicArchive.Result.Fail -> if (res.code != "cancel") {
                            val msg = when (res.code) {
                                "encrypted" -> R.string.music_err_encrypted
                                "compressed" -> R.string.music_err_compressed
                                "multipart" -> R.string.music_err_multipart
                                "nomusic" -> R.string.music_err_nomusic
                                else -> R.string.music_err_read
                            }
                            AlertDialog.Builder(this).setMessage(msg).setPositiveButton(android.R.string.ok, null).show()
                        }
                    }
                }
            }.start()
        }
    }

    private fun downloadAndPlay(m: TgMessage) {
        val name = m.fileName ?: m.text.lineSequence().firstOrNull { it.isNotBlank() } ?: m.chatTitle
        val audio = m.kind == "audio" || m.kind == "voice" || (m.mime ?: "").startsWith("audio/")
        download(m) { path ->
            open(Stream(name = name, type = if (audio) "MP3" else "MP4", url = Uri.fromFile(File(path)).toString(), icon = null, category = "Telegram"))
        }
    }

    /** Descarga y analiza una lista enviada como archivo; [onData] se llama en el hilo principal. */
    private fun loadPlaylistFile(m: TgMessage, onData: (com.example.superplayer.model.PlaylistData) -> Unit) {
        download(m) { path ->
            Thread {
                var data: com.example.superplayer.model.PlaylistData? = null
                try {
                    data = PlaylistRepository.parse(File(path).readText())
                } catch (e: Exception) {
                    // se avisa abajo
                }
                val found = data
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (found == null || found.categories.sumOf { it.streams.size } == 0) {
                        Toast.makeText(this, getString(R.string.tg_file_error, getString(R.string.tg_playlist_error)), Toast.LENGTH_LONG).show()
                    } else {
                        onData(found)
                    }
                }
            }.start()
        }
    }

    /** Abre una lista de Telegram (archivo) en su propia ventana: grupos a la izquierda, canales a la derecha. */
    private fun openListViewer(m: TgMessage) {
        val name = (m.fileName ?: titleOf(m)).substringBeforeLast('.').replace('_', ' ').trim()
        loadPlaylistFile(m) { data -> showListViewer(data, name) }
    }

    private fun showListViewer(data: com.example.superplayer.model.PlaylistData, title: String) {
        TelegramListActivity.pending = data
        TelegramListActivity.pendingTitle = title
        startActivity(Intent(this, TelegramListActivity::class.java))
    }

    /** Lo mismo con una lista a la que apunta un enlace. */
    private fun openListViewerUrl(url: String) {
        Toast.makeText(this, R.string.tg_loading, Toast.LENGTH_SHORT).show()
        Thread {
            var data: com.example.superplayer.model.PlaylistData? = null
            try {
                data = PlaylistRepository.loadFromUrl(url)
            } catch (e: Exception) {
                // se avisa abajo
            }
            val found = data
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (found == null || found.categories.sumOf { it.streams.size } == 0) {
                    Toast.makeText(this, getString(R.string.tg_file_error, getString(R.string.tg_playlist_error)), Toast.LENGTH_LONG).show()
                } else {
                    showListViewer(found, url.substringBefore('?').substringAfterLast('/').substringBeforeLast('.'))
                }
            }
        }.start()
    }

    /** Una lista a la que apunta un enlace del chat: se descarga y se carga como lista principal. */
    private fun loadPlaylistUrl(url: String) {
        Toast.makeText(this, R.string.tg_loading, Toast.LENGTH_SHORT).show()
        Thread {
            var data: com.example.superplayer.model.PlaylistData? = null
            try {
                data = PlaylistRepository.loadFromUrl(url)
            } catch (e: Exception) {
                // se avisa abajo
            }
            val found = data
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (found == null || found.categories.sumOf { it.streams.size } == 0) {
                    Toast.makeText(this, getString(R.string.tg_file_error, getString(R.string.tg_playlist_error)), Toast.LENGTH_LONG).show()
                } else {
                    TelegramImport.openInMain(this, found)
                }
            }
        }.start()
    }

    /** Elegir un canal suelto de la lista de un archivo, sin cargarla como lista principal. */
    private fun openPlaylist(m: TgMessage) {
        loadPlaylistFile(m) { data ->
            val found = data.categories.flatMap { it.streams }.take(500)
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.tg_playlist_title, found.size))
                .setItems(found.map { it.name }.toTypedArray()) { _, which ->
                    PlayerActivity.pendingStream = found[which]
                    PlayerActivity.pendingChannelList = found
                    startActivity(Intent(this, PlayerActivity::class.java))
                }
                .setNegativeButton(R.string.channel_check_close, null)
                .show()
        }
    }

    private fun streamTypeOf(url: String): String {
        val full = url.lowercase()
        val lower = full.substringBefore('?')
        return when {
            lower.endsWith(".m3u8") || full.contains(".m3u8") -> "HLS"
            lower.endsWith(".mpd") || full.contains(".mpd") -> "DASH"
            lower.endsWith(".mp3") || lower.endsWith(".aac") -> "MP3"
            else -> "MP4"
        }
    }

    private fun playUrl(url: String, name: String) {
        open(Stream(name = name.take(80), type = streamTypeOf(url), url = url, icon = null, category = "Telegram"))
    }

    // ---- Mensajes de bots con enlaces con texto ("Opción 1 en reproductor"), agrupados por evento ----

    private class LinkOpt(val url: String, val event: String, val option: String, val group: Int, val start: Int)

    private val reDashLine = Regex("^[\\s\\p{Pd}\\u2500-\\u257F_=*~.]+$")
    private val reLeadSymbols = Regex("^[^\\p{L}\\p{N}]+")
    private val reOptionName = Regex("(?i)opci[oó]n\\s*\\d+")

    /** Cada enlace con texto del mensaje (no de Telegram) con el evento (su párrafo) al que pertenece. */
    private fun linkOptions(m: TgMessage): List<LinkOpt> {
        val text = m.text
        val out = ArrayList<LinkOpt>()
        for (sp in m.linkSpans) {
            if (sp.start < 0 || sp.end > text.length || sp.start >= sp.end) continue
            if (isTgLink(sp.url)) continue
            val ps = text.lastIndexOf("\n\n", maxOf(sp.start - 1, 0)).let { if (it < 0) 0 else it + 2 }
            val pe = text.indexOf("\n\n", sp.end).let { if (it < 0) text.length else it }
            val anchors = m.linkSpans.filter { it.start >= ps && it.end <= pe && it.end <= text.length }
                .map { text.substring(it.start, it.end).trim() }.filter { it.isNotEmpty() }
            val title = text.substring(ps, pe).lines().map { it.trim() }
                .filter { it.isNotEmpty() && !reDashLine.matches(it) && !it.contains("📅") && anchors.none { a -> it.contains(a) } }
                .map { it.replace(reLeadSymbols, "") }.filter { it.isNotEmpty() }
                .joinToString(" · ")
            val anchor = text.substring(sp.start, sp.end).trim()
            val option = reOptionName.find(anchor)?.value ?: anchor.replace(reLeadSymbols, "").ifEmpty { anchor }
            out.add(LinkOpt(sp.url, title.ifEmpty { cleanName(titleOf(m)) }, option, ps, sp.start))
        }
        return out
    }

    private fun streamOf(o: LinkOpt) =
        Stream(name = (o.event.take(60) + " · " + o.option).take(80), type = streamTypeOf(o.url), url = o.url, icon = null, category = "Telegram")

    private fun playOption(o: LinkOpt, group: List<LinkOpt>) {
        open(streamOf(o), group.map { streamOf(it) })
    }

    private fun chooseOption(group: List<LinkOpt>) {
        if (group.size == 1) {
            playOption(group[0], group)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(group[0].event.take(70))
            .setItems(group.map { "▶ " + it.option }.toTypedArray()) { _, i -> playOption(group[i], group) }
            .show()
    }

    /** Elegir el evento y, después, la opción: se reproduce en el reproductor principal. */
    private fun showLinkOptions(m: TgMessage) {
        val groups = linkOptions(m).groupBy { it.group }.values.toList()
        when {
            groups.isEmpty() -> {}
            groups.size == 1 -> chooseOption(groups[0])
            else -> AlertDialog.Builder(this)
                .setTitle(R.string.tg_pick_event)
                .setItems(groups.map { it[0].event.take(80) + "  (" + it.size + ")" }.toTypedArray()) { _, i -> chooseOption(groups[i]) }
                .show()
        }
    }

    /** Pulsar un enlace con texto dentro de la burbuja. */
    private val reBotCommand = Regex("(?<![\\w/])/[A-Za-z][A-Za-z0-9_]{1,31}(@[A-Za-z0-9_]{3,})?(?![\\w/])")

    private fun onLinkSpanClick(m: TgMessage, sp: TgLinkSpan) {
        if (sp.url.startsWith("cmd:")) {
            val cmd = sp.url.removePrefix("cmd:")
            val chatId = currentChat?.id ?: m.chatId
            backend?.sendText(chatId, cmd, 0L, currentTopic?.id ?: 0L) { ok ->
                runOnUiThread { Toast.makeText(this, if (ok) "Enviado: $cmd" else getString(R.string.tgacc_send_error), Toast.LENGTH_SHORT).show() }
            }
            return
        }
        if (isTgLink(sp.url)) {
            openTgLink(sp.url)
            return
        }
        val opts = linkOptions(m)
        val o = opts.firstOrNull { it.start == sp.start }
        if (o == null) playUrl(sp.url, cleanName(titleOf(m)).ifEmpty { sp.url }) else playOption(o, opts.filter { it.group == o.group })
    }

    /** Vídeo de este mensaje con una dirección que otro aparato de la wifi pueda abrir (con la clave del servidor local). */
    private fun streamForTv(m: TgMessage): Stream? {
        val b = backend ?: return null
        val fileId = m.fileId?.toIntOrNull() ?: return null
        if (m.size <= 0) return null
        val name = m.fileName ?: m.text.lineSequence().firstOrNull { it.isNotBlank() } ?: m.chatTitle
        val mime = m.mime ?: "video/mp4"
        val url = TgStreamServer.lanUrlFor(b, fileId, m.size, mime) ?: return null
        return Stream(name = name, type = "MP4", url = url, icon = null, category = "Telegram")
    }

    /** «Reproducir en TV»: elige la tele (si hay varias) y cómo se reproduce: desde este móvil o desde el Telegram de la tele. */
    private fun sendToTv(m: TgMessage) {
        val devices = com.example.superplayer.remote.RemoteClient.savedDevices(this)
        if (devices.isEmpty()) {
            Toast.makeText(this, R.string.tgtv_no_tv, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, RemoteActivity::class.java))
            return
        }
        val last = com.example.superplayer.remote.RemoteClient.lastDevice(this)
        val sorted = devices.sortedBy { if (it.key == last?.key) 0 else 1 }
        if (sorted.size == 1) {
            chooseTvMode(sorted[0], m)
        } else {
            AlertDialog.Builder(this)
                .setTitle(R.string.remote_choose_title)
                .setItems(sorted.map { "📺 ${it.name}  ·  ${it.host}" }.toTypedArray()) { _, which -> chooseTvMode(sorted[which], m) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun chooseTvMode(d: com.example.superplayer.remote.RemoteDevice, m: TgMessage) {
        AlertDialog.Builder(this)
            .setTitle(R.string.tgtv_choose_title)
            .setItems(arrayOf(getString(R.string.tgtv_mode_phone), getString(R.string.tgtv_mode_tg))) { _, which ->
                if (which == 0) sendFromPhone(d, m) else sendTelegramToTv(d, m)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** El móvil emite el vídeo por la wifi (hay que dejarlo encendido y con la app viva; un servicio en primer plano ayuda). */
    private fun sendFromPhone(d: com.example.superplayer.remote.RemoteDevice, m: TgMessage) {
        if (isRarPart(m) || m.kind == "linkvideo" || m.fileId == null || m.size <= 0) {
            Toast.makeText(this, R.string.tgtv_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        val stream = streamForTv(m)
        if (stream == null) {
            Toast.makeText(this, R.string.tgtv_no_wifi, Toast.LENGTH_LONG).show()
            return
        }
        doSendToTv(d, stream)
    }

    /** La tele abre el mismo mensaje en SU Telegram (necesita la sesión iniciada y acceso al chat): el móvil ya no hace falta. */
    private fun sendTelegramToTv(d: com.example.superplayer.remote.RemoteDevice, m: TgMessage) {
        if (m.kind == "linkvideo") {
            Toast.makeText(this, R.string.tgtv_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        val body = org.json.JSONObject().put("chat", m.chatId).put("msg", m.messageId).put("title", m.chatTitle).toString()
        Thread {
            val (code, text) = com.example.superplayer.remote.RemoteClient.call(d, "/opentg", body)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val ok = code in 200..299 && try { org.json.JSONObject(text).optBoolean("ok", true) } catch (e: Exception) { true }
                Toast.makeText(
                    this,
                    when {
                        code == 401 -> getString(R.string.remote_wrong_pin)
                        code < 0 -> getString(R.string.remote_unreachable)
                        !ok -> getString(R.string.tgtv_failed)
                        else -> getString(R.string.tgtv_tg_sent, d.name)
                    },
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

    private fun doSendToTv(d: com.example.superplayer.remote.RemoteDevice, stream: Stream) {
        Toast.makeText(this, getString(R.string.tgtv_sending, d.name), Toast.LENGTH_SHORT).show()
        val appCtx = applicationContext
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        TgStreamServer.onProblem = { msg ->
            handler.post { Toast.makeText(appCtx, "Telegram sin datos: $msg", Toast.LENGTH_LONG).show() }
        }
        Thread {
            val (code, text) = com.example.superplayer.remote.RemoteClient.call(d, "/open", stream.toJson())
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val ok = code in 200..299 && try { org.json.JSONObject(text).optBoolean("ok", true) } catch (e: Exception) { true }
                Toast.makeText(
                    this,
                    when {
                        code == 401 -> getString(R.string.remote_wrong_pin)
                        code < 0 -> getString(R.string.remote_unreachable)
                        !ok -> getString(R.string.tgtv_failed)
                        else -> {
                            com.example.superplayer.telegram.TvCastService.start(applicationContext, stream.name)
                            getString(R.string.tgtv_sent, d.name)
                        }
                    },
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

    private fun open(stream: Stream, list: List<Stream> = emptyList()) {
        PlayerActivity.pendingStream = stream
        PlayerActivity.pendingChannelList = list
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    /** La conversación como burbujas: lo tuyo a la derecha, lo demás a la izquierda, con foto, hora y botones del bot debajo. */
    private inner class ChatAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var items: List<TgMessage?> = emptyList() // null = "cargar mensajes más antiguos"
        private val linkColor = android.graphics.Color.parseColor("#3D8BFF")

        fun submit(list: List<TgMessage>, header: Boolean) {
            val old = items
            val now = ArrayList<TgMessage?>(list.size + 1)
            if (header) now.add(null)
            now.addAll(list)
            if (old.isEmpty() || now.isEmpty()) {
                items = now
                notifyDataSetChanged()
                return
            }
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = old.size
                override fun getNewListSize() = now.size
                override fun areItemsTheSame(o: Int, n: Int) = old[o]?.messageId == now[n]?.messageId
                override fun areContentsTheSame(o: Int, n: Int) = old[o] == now[n]
            })
            items = now
            diff.dispatchUpdatesTo(this)
        }

        fun thumbLoaded(id: Int) {
            items.forEachIndexed { i, m -> if (m != null && m.thumbId == id) notifyItemChanged(i) }
        }

        fun infoLoaded(query: String) {
            items.forEachIndexed { i, m -> if (m != null && bubbleQuery(m) == query) notifyItemChanged(i) }
        }

        fun refreshSel() { if (itemCount > 0) notifyItemRangeChanged(0, itemCount) }

        override fun getItemViewType(position: Int) = if (items[position] == null) 0 else 1
        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return if (viewType == 0) HeaderVH(ItemTgLoadmoreBinding.inflate(inf, parent, false))
            else BubbleVH(ItemTgBubbleBinding.inflate(inf, parent, false))
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val m = items[position]
            if (holder is HeaderVH) {
                holder.b.tgLoadMore.setText(R.string.tgacc_load_more)
                holder.b.tgLoadMore.setOnClickListener { loadMore() }
                return
            }
            if (m == null || holder !is BubbleVH) return
            val b = holder.b
            val out = m.outgoing
            // Lado y color de la burbuja
            val lp = b.tgbColumn.layoutParams as android.widget.FrameLayout.LayoutParams
            lp.gravity = if (out) android.view.Gravity.END else android.view.Gravity.START
            lp.marginStart = if (out) dpPx(48) else 0
            lp.marginEnd = if (out) 0 else dpPx(48)
            b.tgbColumn.layoutParams = lp
            b.tgbBubble.setBackgroundResource(if (out) R.drawable.bg_tg_bubble_out else R.drawable.bg_tg_bubble_in)
            // Quién lo dice (solo en grupos)
            val kind = currentChat?.kind
            val showSender = !out && m.sender.isNotEmpty() && (kind == "group" || kind == "forum")
            b.tgbSender.visibility = if (showSender) View.VISIBLE else View.GONE
            b.tgbSender.text = m.sender
            // Imagen / miniatura. Un vídeo reconocido (película o serie) enseña su carátula de TMDb en vez del fotograma negro.
            val bq = bubbleQuery(m)
            val binfo = if (bq.isNotEmpty()) MovieInfo.peek(this@TelegramAccountActivity, bq) else null
            val poster = binfo?.posterUrl
            if (bq.isNotEmpty() && binfo == null) requestInfo(bq)
            if (poster != null) {
                b.tgbImageFrame.visibility = View.VISIBLE
                b.tgbImage.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                b.tgbImage.load(poster)
                b.tgbPlay.visibility = View.VISIBLE
            } else if (m.thumbId != 0) {
                b.tgbImage.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                b.tgbImageFrame.visibility = View.VISIBLE
                val path = thumbPaths[m.thumbId]
                if (path != null) b.tgbImage.load(File(path)) else {
                    b.tgbImage.setImageDrawable(null)
                    requestThumb(m.thumbId)
                }
                b.tgbPlay.visibility = if (m.kind == "video" || m.kind == "animation") View.VISIBLE else View.GONE
            } else {
                b.tgbImageFrame.visibility = View.GONE
                b.tgbImage.setImageDrawable(null)
            }
            // Archivo
            val isImage = m.kind == "photo" || (m.mime ?: "").startsWith("image/")
            if (m.fileId != null && !(isImage && m.thumbId != 0) && m.kind != "other") {
                var name = m.fileName ?: when (m.kind) { "audio" -> "Audio"; "voice" -> "Nota de voz"; "video" -> "Vídeo"; else -> "Archivo" }
                // Vídeo reconocido: título limpio (el oficial de TMDb si ya está) en vez del nombre del archivo.
                if (bq.isNotEmpty()) {
                    val epTag = epOf(m)?.let { String.format(java.util.Locale.US, " · T%d E%02d", it.season, it.episode) }.orEmpty()
                    name = (binfo?.let { it.title + (it.year?.let { y -> " ($y)" } ?: "") } ?: bq) + epTag
                }
                val size = if (m.size > 0) String.format(java.util.Locale.US, "  (%.1f MB)", m.size / 1048576.0) else ""
                b.tgbFile.text = kindIcon(m) + " " + name + size
                b.tgbFile.visibility = View.VISIBLE
            } else {
                b.tgbFile.visibility = View.GONE
            }
            // Texto, con los enlaces en azul
            val text = m.text
            if (text.isBlank()) {
                b.tgbText.visibility = if (m.fileId == null && m.thumbId == 0) View.VISIBLE else View.GONE
                b.tgbText.text = getString(R.string.tgacc_no_text)
            } else {
                val sp = android.text.SpannableString(text)
                for (u in reUrlInText.findAll(text)) {
                    sp.setSpan(android.text.style.ForegroundColorSpan(linkColor), u.range.first, u.range.last + 1, 0)
                }
                val spans0 = m.linkSpans.filter { it.start >= 0 && it.end <= text.length && it.start < it.end }
                // Comandos de bot (/bHyaE…): se pueden pulsar y se envían al chat.
                val cmdSpans = reBotCommand.findAll(text).map { TgLinkSpan(it.range.first, it.range.last + 1, "cmd:" + it.value) }
                    .filter { c -> spans0.none { o -> c.start < o.end && o.start < c.end } }.toList()
                val spans = spans0 + cmdSpans
                for (ls in spans) {
                    sp.setSpan(object : android.text.style.ClickableSpan() {
                        override fun onClick(widget: View) { onLinkSpanClick(m, ls) }
                        override fun updateDrawState(ds: android.text.TextPaint) {
                            ds.color = linkColor
                            ds.isUnderlineText = false
                        }
                    }, ls.start, ls.end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                b.tgbText.text = sp
                if (spans.isNotEmpty()) {
                    b.tgbText.movementMethod = android.text.method.LinkMovementMethod.getInstance()
                    b.tgbText.setOnClickListener { b.tgbBubble.performClick() }
                    b.tgbText.setOnLongClickListener { b.tgbBubble.performLongClick() }
                    b.tgbText.isFocusable = false
                } else {
                    b.tgbText.movementMethod = null
                    b.tgbText.setOnClickListener(null)
                    b.tgbText.setOnLongClickListener(null)
                    b.tgbText.isClickable = false
                    b.tgbText.isLongClickable = false
                    b.tgbText.isFocusable = false
                }
                b.tgbText.visibility = View.VISIBLE
            }
            // Hora
            val ms = m.date * 1000L
            val f = if (android.text.format.DateUtils.isToday(ms)) "HH:mm" else "dd/MM HH:mm"
            b.tgbTime.text = java.text.SimpleDateFormat(f, java.util.Locale.getDefault()).format(Date(ms))
            // Pulsar / mantener
            val hasAction = m.fileId != null || m.links.isNotEmpty()
            b.tgbBubble.setOnClickListener {
                if (selectionMode != null) toggleSel(listOf(m)) else if (hasAction) onMessageClick(m, withButtons = false)
            }
            b.tgbBubble.setOnLongClickListener {
                if (selectionMode != null) toggleSel(listOf(m)) else onMessageLong(m)
                true
            }
            b.root.foreground = selectionOverlay(isSel(listOf(m)))
            // Botones del bot, debajo
            fillInlineButtons(b.tgbButtons, m)
        }

        inner class HeaderVH(val b: ItemTgLoadmoreBinding) : RecyclerView.ViewHolder(b.root)
        inner class BubbleVH(val b: ItemTgBubbleBinding) : RecyclerView.ViewHolder(b.root)
    }

    private inner class RowAdapter : RecyclerView.Adapter<RowAdapter.VH>() {
        private var rows: List<Row> = emptyList()

        fun submit(newRows: List<Row>) {
            val same = rows.size == newRows.size && rows.indices.all { i ->
                val a = rows[i]
                val b = newRows[i]
                a.title == b.title && a.subtitle == b.subtitle && a.star == b.star && a.thumbFileId == b.thumbFileId
            }
            if (same) {
                rows = newRows // mismas filas: solo se actualizan las acciones, sin repintar (así no se pierde el foco)
                return
            }
            keepFocus {
                rows = newRows
                notifyDataSetChanged()
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemTelegramBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = rows[position]
            holder.b.tgTitle.text = row.title
            holder.b.tgSubtitle.text = row.subtitle
            holder.b.tgSubtitle.visibility = if (row.subtitle.isEmpty()) View.GONE else View.VISIBLE
            val rowMsg = row.msg
            holder.b.root.setOnClickListener {
                if (selectionMode != null && rowMsg != null) toggleSel(listOf(rowMsg)) else row.onClick()
            }
            holder.b.root.foreground = selectionOverlay(rowMsg != null && isSel(listOf(rowMsg)))
            // Mando de TV: mantener pulsado OK sobre un chat lo marca/desmarca como favorito.
            val longAction = row.onLong ?: row.onStar
            if (selectionMode != null && rowMsg != null) {
                holder.b.root.setOnLongClickListener { toggleSel(listOf(rowMsg)); true }
            } else if (longAction != null) {
                holder.b.root.setOnLongClickListener { longAction(); true }
            } else {
                holder.b.root.setOnLongClickListener(null)
                holder.b.root.isLongClickable = false
            }
            bindThumb(holder, row)
            val star = row.star
            if (star == null) {
                holder.b.tgStar.visibility = View.GONE
            } else {
                holder.b.tgStar.visibility = View.VISIBLE
                holder.b.tgStar.text = if (star) "★" else "☆"
                holder.b.tgStar.setOnClickListener { row.onStar?.invoke() }
            }
        }

        fun thumbLoaded(id: Int) {
            rows.forEachIndexed { i, r -> if (r.thumbFileId == id) notifyItemChanged(i) }
        }

        fun refreshSel() { if (itemCount > 0) notifyItemRangeChanged(0, itemCount) }

        private fun bindThumb(holder: VH, row: Row) {
            val id = row.thumbFileId
            val path = if (id != 0) thumbPaths[id] else null
            if (path == null) {
                if (row.circle) {
                    holder.b.tgThumb.visibility = View.VISIBLE
                    holder.b.tgThumb.load(R.drawable.ic_placeholder) { transformations(CircleCropTransformation()) }
                } else {
                    holder.b.tgThumb.setImageDrawable(null)
                    holder.b.tgThumb.visibility = View.GONE
                }
                requestThumb(id)
            } else {
                holder.b.tgThumb.visibility = View.VISIBLE
                if (row.circle) {
                    holder.b.tgThumb.load(File(path)) { transformations(CircleCropTransformation()) }
                } else {
                    holder.b.tgThumb.load(File(path))
                }
            }
        }

        override fun getItemCount() = rows.size

        inner class VH(val b: ItemTelegramBinding) : RecyclerView.ViewHolder(b.root)
    }

    private inner class MediaAdapter : RecyclerView.Adapter<MediaAdapter.VH>() {
        private var items: List<MediaItem> = emptyList()

        fun submit(list: List<MediaItem>) {
            val old = items
            if (old.isEmpty() || list.isEmpty()) {
                items = list
                notifyDataSetChanged()
                return
            }
            // Cambios puntuales (mensajes nuevos, miniaturas): la lista no salta y el mando conserva el foco.
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = old.size
                override fun getNewListSize() = list.size
                override fun areItemsTheSame(o: Int, n: Int) = old[o].key == list[n].key
                override fun areContentsTheSame(o: Int, n: Int): Boolean {
                    val a = old[o]
                    val b = list[n]
                    return a.caption == b.caption && a.meta == b.meta && a.thumbFileId == b.thumbFileId &&
                        a.iconRes == b.iconRes && a.badge == b.badge && a.link == b.link &&
                        a.options.size == b.options.size && a.pairedImage == b.pairedImage
                }
            })
            items = list
            diff.dispatchUpdatesTo(this)
        }

        fun isFull(position: Int) = items.getOrNull(position)?.loadMore == true

        fun refreshSel() { if (itemCount > 0) notifyItemRangeChanged(0, itemCount) }

        fun allSelectables(): List<TgMessage> = items.flatMap { it.select }

        fun thumbLoaded(id: Int) {
            items.forEachIndexed { i, r -> if (r.thumbFileId == id) notifyItemChanged(i) }
        }

        fun messageIdAt(position: Int) = items.getOrNull(position)?.messageId ?: 0L

        fun infoLoaded(query: String) {
            items.forEachIndexed { i, r -> if (r.query == query) notifyItemChanged(i) }
        }

        fun linkResolved(link: String) {
            items.forEachIndexed { i, r -> if (r.link == link) notifyItemChanged(i) }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemTgMediaBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val b = holder.b
            b.root.setOnClickListener {
                if (selectionMode != null && item.select.isNotEmpty()) toggleSel(item.select) else item.onClick()
            }
            b.root.foreground = selectionOverlay(isSel(item.select))
            val long = item.onLong
            if (selectionMode != null && item.select.isNotEmpty()) {
                b.root.setOnLongClickListener { toggleSel(item.select); true }
            } else if (long != null) {
                b.root.setOnLongClickListener { long(); true }
            } else {
                b.root.setOnLongClickListener(null)
                b.root.isLongClickable = false
            }
            if (item.loadMore) {
                b.tgmFrame.visibility = View.GONE
                b.tgmCaption.text = item.caption
                b.tgmCaption.gravity = android.view.Gravity.CENTER
                b.tgmMeta.visibility = View.GONE
                return
            }
            b.tgmFrame.visibility = View.VISIBLE
            b.tgmCaption.gravity = android.view.Gravity.START
            var caption = item.caption
            var thumbId = item.thumbFileId
            val link = item.link
            if (link != null) {
                val chat = linkChats[link]
                if (chat != null) {
                    caption = chat.title
                    thumbId = chat.photoId
                } else {
                    requestLink(link)
                }
            }
            var meta = item.meta
            var posterUrl: String? = null
            b.tgmWarn.visibility = View.GONE
            if (item.query.isNotEmpty()) {
                val info = MovieInfo.peek(this@TelegramAccountActivity, item.query)
                if (info == null && MovieInfo.isKnownMissing(this@TelegramAccountActivity, item.query)) {
                    b.tgmWarn.visibility = View.VISIBLE
                    b.tgmWarn.setOnClickListener {
                        showChangeCover(item.query) { mediaAdapter.infoLoaded(item.query); chatAdapter.infoLoaded(item.query) }
                    }
                }
                if (info != null) {
                    caption = info.title + (info.year?.let { " ($it)" } ?: "")
                    meta = listOf(infoMeta(info), item.meta).filter { it.isNotEmpty() }.joinToString(" · ")
                    posterUrl = info.posterUrl
                } else {
                    requestInfo(item.query)
                }
            }
            b.tgmCaption.text = caption
            b.tgmMeta.text = meta
            b.tgmMeta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
            b.tgmBadge.text = item.badge
            b.tgmBadge.visibility = if (item.badge.isEmpty()) View.GONE else View.VISIBLE
            val path = if (thumbId != 0) thumbPaths[thumbId] else null
            b.tgmFrame.setBackgroundResource(R.color.surface_dark)
            if (posterUrl != null && !item.pairedImage) {
                // Sin imagen en el chat: la carátula de TMDb (mejor que el fotograma del propio vídeo, que suele salir negro).
                b.tgmIcon.visibility = View.GONE
                b.tgmThumb.visibility = View.VISIBLE
                b.tgmThumb.load(posterUrl)
            } else if (path != null) {
                b.tgmIcon.visibility = View.GONE
                b.tgmThumb.visibility = View.VISIBLE
                b.tgmThumb.load(File(path))
            } else if (posterUrl != null) {
                b.tgmIcon.visibility = View.GONE
                b.tgmThumb.visibility = View.VISIBLE
                b.tgmThumb.load(posterUrl)
                requestThumb(thumbId)
            } else {
                if (item.tileRes != 0) b.tgmFrame.setBackgroundResource(item.tileRes)
                b.tgmThumb.setImageDrawable(null)
                b.tgmThumb.visibility = View.GONE
                b.tgmIcon.visibility = View.VISIBLE
                b.tgmIcon.setImageResource(if (item.iconRes != 0) item.iconRes else R.drawable.ic_placeholder)
                requestThumb(thumbId)
            }
        }

        override fun getItemCount() = items.size

        inner class VH(val b: ItemTgMediaBinding) : RecyclerView.ViewHolder(b.root)
    }
}

private fun formatClock(ms: Long): String {
    val t = (ms / 1000L).coerceAtLeast(0L)
    val h = t / 3600
    val m = (t % 3600) / 60
    val sec = t % 60
    return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, sec) else String.format(java.util.Locale.US, "%d:%02d", m, sec)
}
