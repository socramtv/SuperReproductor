package com.example.superplayer.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.appcompat.widget.SearchView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.WindowCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.superplayer.R
import com.example.superplayer.data.AccessControl
import com.example.superplayer.data.AppPrefs
import com.example.superplayer.data.ProgressSync
import com.example.superplayer.data.BackupManager
import com.example.superplayer.data.ChannelOverrides
import com.example.superplayer.data.EpgRepository
import com.example.superplayer.data.ContinueWatching
import com.example.superplayer.data.FavoritesStore
import com.example.superplayer.data.PlaylistCache
import com.example.superplayer.data.PlaylistRepository
import com.example.superplayer.databinding.ActivityMainBinding
import com.example.superplayer.model.Category
import com.example.superplayer.model.PlaylistData
import com.example.superplayer.model.Stream
import com.example.superplayer.player.PlayerActivity
import com.example.superplayer.player.ShortcutsHelper

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var favoritesStore: FavoritesStore
    private lateinit var categoryAdapter: CategoryAdapter
    private lateinit var streamAdapter: StreamAdapter
    private val CINE_SLOT = 3

    private var playlist: PlaylistData = PlaylistData(emptyList())
    /** La lista tal cual se cargó; [playlist] es esta misma con los canales ocultos/renombrados aplicados (ver ChannelOverrides). */
    private var rawPlaylist: PlaylistData = PlaylistData(emptyList())
    private var appliedOverridesVersion = -1

    // Qué lista hay cargada ("slot_1".."slot_5", "file" o "sample"): el
    // filtro de categorías se guarda por lista (ver AppPrefs.getHiddenCategories).
    private var currentListKey: String = "sample"

    // Última lista mostrada en streamAdapter (resultados de la búsqueda
    // actual); openPlayer() se la pasa a PlayerActivity para que el gesto de
    // "canal siguiente/anterior" recorra esos mismos resultados.
    private var currentSearchResults: List<Stream> = emptyList()

    // Buscador global (ver README, "Buscador global"): índice con los canales
    // de la lista cargada MÁS los de las copias guardadas de los demás
    // huecos (TV/Lista 2/Cine/TDT/Radio), con el nombre ya normalizado (sin
    // tildes ni mayúsculas). Se reconstruye en segundo plano al abrir la
    // búsqueda si desde la última vez cambió alguna lista.
    private class SearchEntry(val stream: Stream, val normName: String)
    @Volatile private var searchIndex: List<SearchEntry>? = null
    private var searchIndexDirty = true
    private var searchIndexBuilding = false
    private var lastQuery: String = ""
    @Volatile private var autoRefreshing = false

    // Búsqueda por voz (ver startVoiceSearch): el reconocedor de voz del sistema devuelve el texto.
    private val voiceLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val spoken = result.data
                    ?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()
                if (!spoken.isNullOrBlank()) handleVoiceQuery(spoken)
            }
        }
    private var searchMenuItem: MenuItem? = null
    private var searchViewRef: SearchView? = null
    private val indexReadyCallbacks = ArrayList<() -> Unit>()

    private val openDocumentLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) loadFromUri(uri)
        }

    // Copia de seguridad (ver BackupManager): el sistema pide dónde guardar el
    // archivo / cuál abrir, así que no hacen falta permisos de almacenamiento.
    private val exportBackupLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
            if (uri != null) exportBackupTo(uri, pendingExportSections)
        }
    private var pendingExportSections: Set<BackupManager.Section> = BackupManager.Section.values().toSet()
    // VPN integrada (ver WgVpn): permiso de VPN del sistema y selector del archivo .conf.
    private val wgPrepareLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) WgVpn.connect(this) { /* ya concedido */ }
        }
    private val wgImportLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) WgVpn.importUri(this, uri)
        }

    private fun openVpn() = WgVpn.show(this, { wgPrepareLauncher.launch(it) }, { wgImportLauncher.launch(arrayOf("*/*")) }, { showDnsDialog() })

    private val importBackupLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) importBackupFrom(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.example.superplayer.data.AppDns.attach(this)
        com.example.superplayer.data.NetShield.attach(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // Android 13+: permiso para los avisos del administrador (una sola vez, solo si hay archivo remoto configurado).
        if (android.os.Build.VERSION.SDK_INT >= 33 && com.example.superplayer.data.AccessControl.isConfigured(this) &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
            !getSharedPreferences("notices", MODE_PRIVATE).getBoolean("asked", false)) {
            getSharedPreferences("notices", MODE_PRIVATE).edit().putBoolean("asked", true).apply()
            try { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4712) } catch (e: Exception) { }
        }
        setSupportActionBar(binding.toolbar)
        // Sin esto, AppCompat rellena el título vacío del Toolbar con la
        // etiqueta de la app (android:label, "Socram TV+ 🇳🇬 🇪🇸") por su
        // cuenta, y aparecía un "Socra…" superpuesto al logo (ver README,
        // sección "Logo de cabecera"): el logo YA lleva el nombre dibujado,
        // así que aquí no hace falta ningún título de texto.
        supportActionBar?.setDisplayShowTitleEnabled(false)
        applySystemBarInsets(top = binding.headerLogo, bottom = binding.recyclerView)

        favoritesStore = FavoritesStore(this)
        // Control remoto desde otro móvil (solo si está activado: por defecto en TV).
        val appForRemote = applicationContext
        Thread({ com.example.superplayer.remote.RemoteServer.ensureStarted(appForRemote) }, "remote-start").start()

        categoryAdapter = CategoryAdapter(emptyList()) { category -> openCategory(category) }
        streamAdapter = StreamAdapter(
            items = emptyList(),
            isFavorite = { favoritesStore.isFavorite(it) },
            onClick = { openPlayer(it) },
            onToggleFavorite = { toggleFavorite(it) },
            onLongClick = { stream ->
                showChannelOptionsDialog(
                    this, stream, favoritesStore.isFavorite(stream),
                    onToggleFavorite = { toggleFavorite(stream) },
                    onChanged = { refreshAfterChannelChange() }
                )
            }
        )

        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = categoryAdapter

        homeDismissed = savedInstanceState != null
        setupListSlotButtons()
        setupHomeInfo()
        updateHomeInfo()
        loadInitialPlaylist()
        handleAssistantIntent(intent)
        handleMatchIntent(intent)
        handleNoticeIntent(intent)
        updateSlotButtonLabels()
        autoRefreshLists()
    }

    // ---- Insignia premium ----

    private val premiumTick = object : Runnable {
        override fun run() {
            binding.root.removeCallbacks(this)
            updatePremiumBanner()
            binding.root.postDelayed(this, 20_000L)
        }
    }

    override fun onPause() {
        aceChecking = false
        aceHandler.removeCallbacks(aceTick)
        super.onPause()
        binding.root.removeCallbacks(premiumTick)
        AccessControl.onUnlocked = null
    }

    /** Pinta una cadena con degradado dorado (se aplica cuando el texto ya tiene tamaño). */
    private fun goldText(tv: android.widget.TextView) {
        tv.post {
            val w = maxOf(tv.paint.measureText(tv.text.toString()), 1f)
            tv.paint.shader = android.graphics.LinearGradient(
                0f, 0f, w, 0f,
                intArrayOf(0xFFFFE9A0.toInt(), 0xFFD4AF37.toInt(), 0xFFFFF6C8.toInt(), 0xFFB8860B.toInt(), 0xFFFFE08A.toInt()),
                null, android.graphics.Shader.TileMode.CLAMP
            )
            tv.invalidate()
        }
    }

    /** «👑 PREMIUM» y el nombre del código, en dorado, arriba del todo, cuando hay un código desbloqueado. */
    private fun updatePremiumBanner() {
        binding.premiumBanner.visibility = View.GONE
        invalidateOptionsMenu()
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val item = menu.findItem(R.id.action_premium)
        val info = AccessControl.activeInfo(this)
        if (item != null) {
            item.isVisible = info != null
            if (info != null) {
                val s = android.text.SpannableString("👑 " + getString(R.string.premium_tag) + " · " + info.name)
                s.setSpan(android.text.style.ForegroundColorSpan(0xFFB8860B.toInt()), 0, s.length, 0)
                s.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD_ITALIC), 0, s.length, 0)
                s.setSpan(android.text.style.TypefaceSpan("serif"), 0, s.length, 0)
                item.title = s
            }
        }
        return super.onPrepareOptionsMenu(menu)
    }

    private fun showPremiumInfo() {
        val info = AccessControl.activeInfo(this) ?: return
        val until = if (info.expiresAt != 0L) getString(R.string.premium_until, java.text.DateFormat.getDateInstance().format(java.util.Date(info.expiresAt)))
        else getString(R.string.premium_no_expiry)
        val secs = info.sections?.joinToString(", ") ?: getString(R.string.access_log_all)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("👑 " + getString(R.string.premium_tag) + " · " + info.name)
            .setMessage(until + "\n" + getString(R.string.access_log_sections_line, secs))
            .setPositiveButton(R.string.channel_check_close, null)
            .show()
    }

    /** La portada de bienvenida sale siempre al abrir la app (no al girar la pantalla ni al cambiar de modo). */
    private var homeDismissed = false

    /** Portada de bienvenida (resumen de lo que hace la app con el logo en gota al fondo). */
    private fun setupHomeInfo() {
        binding.homeVpnButton.setOnClickListener { openVpn() }
        binding.categoryVpnButton.setOnClickListener { openVpn() }
        binding.openAceServeButton.setOnClickListener { openAceServe() }
        setAceServeColor(false)
        // Tocar el logo de la cabecera vuelve a enseñar la portada.
        binding.headerLogo.setOnClickListener {
            homeDismissed = false
            updateHomeInfo()
        }
        val logo = binding.homeLogo
        logo.clipToOutline = true
        logo.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                val w = view.width.toFloat()
                val h = view.height.toFloat()
                if (w <= 0f || h <= 0f) return
                val r = w / 2f
                val p = android.graphics.Path()
                p.moveTo(w / 2f, 0f)
                p.cubicTo(w * 0.5f, h * 0.14f, 0f, h * 0.38f, 0f, h - r)
                p.arcTo(android.graphics.RectF(0f, h - 2f * r, w, h), 180f, -180f)
                p.cubicTo(w, h * 0.38f, w * 0.5f, h * 0.14f, w / 2f, 0f)
                p.close()
                // En algunos dispositivos (Fire TV / Android antiguo) la gota no se
                // considera convexa y setConvexPath lanza excepción: usamos un óvalo de respaldo.
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 30) outline.setPath(p)
                    else outline.setConvexPath(p)
                } catch (e: Exception) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
        }
        val items = listOf(
            R.string.home_t1 to R.string.home_d1, R.string.home_t2 to R.string.home_d2,
            R.string.home_t3 to R.string.home_d3, R.string.home_t4 to R.string.home_d4,
            R.string.home_t5 to R.string.home_d5, R.string.home_t6 to R.string.home_d6,
            R.string.home_t7 to R.string.home_d7, R.string.home_t8 to R.string.home_d8,
            R.string.home_t9 to R.string.home_d9
        )
        val inflater = android.view.LayoutInflater.from(this)
        for ((t, d) in items) {
            val v = inflater.inflate(R.layout.item_home_info, binding.homeItems, false)
            v.findViewById<android.widget.TextView>(R.id.homeItemTitle).setText(t)
            v.findViewById<android.widget.TextView>(R.id.homeItemText).setText(d)
            binding.homeItems.addView(v)
        }
    }

    /** La portada de bienvenida sustituye a la lista de ejemplo; en cuanto hay una lista de verdad (o resultados de búsqueda) se ven las categorías. */
    private fun updateHomeInfo() {
        val onCategories = binding.recyclerView.adapter === categoryAdapter
        val show = !homeDismissed && onCategories
        binding.homePanel.visibility = if (show) View.VISIBLE else View.GONE
        binding.recyclerView.visibility = if (show) View.GONE else View.VISIBLE
        if (show) {
            binding.emptyView.visibility = View.GONE
        } else if (onCategories) {
            binding.emptyView.visibility = if (playlist.categories.isEmpty() && !initialLoading) View.VISIBLE else View.GONE
        }
    }

    /** Texto/color de los botones de VPN según haya o no una VPN conectada. */
    private fun refreshVpnState() {
        val on = VpnHelper.isActive(this)
        binding.homeVpnButton.setText(if (on) R.string.vpn_home_on else R.string.vpn_home_off)
        val tint = if (on) android.graphics.Color.parseColor("#4CAF50") else androidx.core.content.ContextCompat.getColor(this, R.color.primary)
        binding.categoryVpnButton.setColorFilter(tint)
        binding.homeVpnButton.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(tint)
    }

    /** Cierra la portada de bienvenida (al elegir una lista, buscar o pulsar «Entrar»). */
    private fun dismissHome() {
        if (homeDismissed) return
        homeDismissed = true
        updateHomeInfo()
    }

    private fun slotDefs() = listOf(
        Triple(1, binding.listButton1, R.string.list_slot_1),
        Triple(2, binding.listButton2, R.string.list_slot_2),
        Triple(3, binding.listButton3, R.string.list_slot_3),
        Triple(4, binding.listButton4, R.string.list_slot_4),
        Triple(5, binding.listButton5, R.string.list_slot_5)
    )

    /** Texto de cada botón de lista: solo su nombre (la fecha de actualización se ve en la fila de estado de abajo). */
    private fun updateSlotButtonLabels() {
        for ((_, button, labelRes) in slotDefs()) {
            button.text = getString(labelRes)
        }
    }

    private fun formatAge(savedAtMillis: Long): String {
        val minutes = ((System.currentTimeMillis() - savedAtMillis) / 60_000L).coerceAtLeast(0)
        return when {
            minutes < 1 -> getString(R.string.list_updated_now)
            minutes < 60 -> getString(R.string.list_updated_minutes, minutes.toInt())
            minutes < 24 * 60 -> getString(R.string.list_updated_hours, (minutes / 60).toInt())
            else -> getString(R.string.list_updated_days, (minutes / (24 * 60)).toInt())
        }
    }

    /**
     * Al abrir la app, vuelve a descargar en segundo plano (como mucho una
     * vez al día) las listas de los huecos cuya copia guardada tenga más de
     * AUTO_REFRESH_MIN_AGE_MS (o no tenga copia), sin mostrar nada ni cambiar la lista que se esté viendo:
     * solo deja la copia al día (para el buscador global, para abrir sin red
     * y para el "actualizada hace..." de los botones). Una descarga o
     * análisis que falle se ignora y se deja la copia anterior tal cual.
     */
    private fun autoRefreshLists() {
        if (autoRefreshing) return
        autoRefreshing = true
        Thread {
            var changed = false
            for (slot in 1..5) {
                val url = AppPrefs.getListUrl(this, slot)
                if (url.isNullOrBlank()) continue
                val last = PlaylistCache.lastSavedAt(this, slot)
                if (last != null && System.currentTimeMillis() - last < AUTO_REFRESH_MIN_AGE_MS) continue
                try {
                    val raw = PlaylistRepository.downloadRaw(url)
                    PlaylistRepository.parse(raw) // solo se guarda si se entiende (igual que al cargar a mano)
                    PlaylistCache.save(this, slot, raw)
                    changed = true
                } catch (e: Exception) {
                }
            }
            runOnUiThread {
                autoRefreshing = false
                if (isFinishing || isDestroyed || !changed) return@runOnUiThread
                searchIndexDirty = true
                updateSlotButtonLabels()
            }
        }.start()
    }

    private fun setupListSlotButtons() {
        val slots = listOf(
            Triple(1, binding.listButton1, getString(R.string.list_slot_1)),
            Triple(2, binding.listButton2, getString(R.string.list_slot_2)),
            Triple(3, binding.listButton3, getString(R.string.list_slot_3)),
            Triple(4, binding.listButton4, getString(R.string.list_slot_4)),
            Triple(5, binding.listButton5, getString(R.string.list_slot_5))
        )
        for ((slot, button, label) in slots) {
            button.setOnClickListener {
                dismissHome()
                val section = when (slot) { 1 -> com.example.superplayer.data.AccessControl.S_TV; 2 -> com.example.superplayer.data.AccessControl.S_LIST2; 3 -> com.example.superplayer.data.AccessControl.S_CINE; 4 -> com.example.superplayer.data.AccessControl.S_TDT; 5 -> com.example.superplayer.data.AccessControl.S_RADIO; else -> null }
                if (section != null && com.example.superplayer.data.AccessControl.isLocked(this, section)) {
                    com.example.superplayer.data.AccessControl.require(this, section) { button.performClick() }
                    return@setOnClickListener
                }
                val savedUrl = AppPrefs.getListUrl(this, slot)
                if (savedUrl.isNullOrBlank()) {
                    promptForListUrl(slot, label)
                } else if (slot == CINE_SLOT) {
                    openCineFromSlot(slot, savedUrl)
                } else {
                    loadFromRemoteUrl(slot, savedUrl, preferCache = true)
                }
            }
            button.setOnLongClickListener {
                dismissHome()
                com.example.superplayer.data.AccessControl.require(this, com.example.superplayer.data.AccessControl.S_SETTINGS) { promptForListUrl(slot, label) }
                true
            }
        }

        // A diferencia de los de arriba, este no guarda ninguna URL: abre Telegram.
        // (Elegir un archivo del dispositivo está en el menú ⋮, "Abrir archivo…".)
        binding.telegramButton.setOnClickListener {
            startActivity(Intent(this, TelegramAccountActivity::class.java))
        }
    }

    /** El botón "Cine 🍿" abre directamente la pantalla de carátulas con las categorías de su lista (sin cambiar la lista que se esté viendo). */
    private val aceHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var aceChecking = false
    private val aceTick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || currentListKey != "slot_2") { aceChecking = false; return }
            updateAceServeState()
            aceHandler.postDelayed(this, 3000)
        }
    }

    /** Empieza (o para) a comprobar cada pocos segundos si AceServe está abierto, mientras se ve la lista 2. */
    private fun syncAceServePolling() {
        if (currentListKey == "slot_2") {
            if (!aceChecking) { aceChecking = true; aceHandler.post(aceTick) }
        } else {
            aceChecking = false
            aceHandler.removeCallbacks(aceTick)
        }
    }

    /**
     * AceServe es un motor local: se mira si responde en su puerto (el de las direcciones 127.0.0.1/localhost de la
     * propia lista, o el 6878 habitual de Acestream). Abierto = título verde; cerrado = rojo.
     */
    private fun updateAceServeState() {
        val ports = LinkedHashSet<Int>()
        try {
            for (cat in playlist.categories) for (st in cat.streams) {
                val u = Uri.parse(st.url)
                if (u.host == "127.0.0.1" || u.host == "localhost") { if (u.port > 0) ports.add(u.port) }
                if (ports.size >= 3) break
                }
        } catch (e: Exception) { }
        ports.add(6878)
        Thread {
            var open = false
            for (port in ports) {
                try {
                    java.net.Socket().use { sk ->
                        sk.connect(java.net.InetSocketAddress("127.0.0.1", port), 400)
                        open = true
                    }
                } catch (e: Exception) { }
                if (open) break
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    setAceServeColor(open)
                }
            }
        }.start()
    }

    /** Fondo rectangular de esquinas suaves con contorno discontinuo del color dado (rojo = cerrado, verde = abierto). */
    private fun aceServeBackground(color: Int): android.graphics.drawable.Drawable {
        val d = resources.displayMetrics.density
        fun shape(fill: Int, width: Float) = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 12 * d
            setColor(fill)
            setStroke((width * d).toInt(), color, 8 * d, 5 * d)
        }
        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape((color and 0x00FFFFFF) or 0x33000000, 3f))
            addState(intArrayOf(android.R.attr.state_pressed), shape((color and 0x00FFFFFF) or 0x33000000, 3f))
            addState(intArrayOf(), shape(0x00000000, 2f))
        }
    }

    private fun setAceServeColor(open: Boolean) {
        val c = if (open) 0xFF43A047.toInt() else 0xFFE53935.toInt()
        binding.openAceServeTitle.setTextColor(c)
        binding.openAceServeButton.background = aceServeBackground(c)
    }

    /** Abre la app AceServe (org.free.aceserve); si no está instalada, lleva a la tienda. */
    private fun openAceServe() {
        val pkg = "org.free.aceserve"
        val launch = packageManager.getLaunchIntentForPackage(pkg)
        if (launch != null) {
            try { startActivity(launch); return } catch (e: Exception) { }
        }
        Toast.makeText(this, R.string.aceserve_missing, Toast.LENGTH_LONG).show()
        for (u in listOf("market://details?id=$pkg", "https://play.google.com/store/apps/details?id=$pkg")) {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))); return } catch (e: Exception) { }
        }
    }

    private fun openCineFromSlot(slot: Int, url: String) {
        if (PlaylistCache.lastSavedAt(this, slot) == null) {
            Toast.makeText(this, R.string.loading_list, Toast.LENGTH_SHORT).show()
        }
        Thread {
            var data: PlaylistData? = null
            val cachedRaw = PlaylistCache.load(this, slot)
            if (cachedRaw != null) {
                data = try { PlaylistRepository.parse(cachedRaw) } catch (e: Exception) { null }
            }
            if (data == null) {
                data = try {
                    val raw = PlaylistRepository.downloadRaw(url)
                    val parsed = PlaylistRepository.parse(raw)
                    PlaylistCache.save(this, slot, raw)
                    parsed
                } catch (e: Exception) {
                    null
                }
            }
            val result = data?.let { ChannelOverrides.apply(this, it) }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (isFinishing || isDestroyed) return@post
                if (result == null) {
                    Toast.makeText(this, R.string.cine_load_error, Toast.LENGTH_LONG).show()
                } else {
                    CineActivity.categories = result.categories
                    startActivity(Intent(this, CineActivity::class.java))
                }
            }
        }.start()
    }

    private fun promptForListUrl(slot: Int, label: String) {
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.list_slot_dialog_hint)
            setText(AppPrefs.getListUrl(this@MainActivity, slot).orEmpty())
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.list_slot_dialog_title, label))
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val url = input.text.toString().trim()
                if (url.isNotBlank()) {
                    AppPrefs.saveListUrl(this, slot, url)
                    loadFromRemoteUrl(slot, url)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Siempre intenta descargar de la URL primero (para recoger cambios del
     * archivo remoto); solo si eso falla (sin red, servidor caído, etc.) cae
     * a la última copia guardada de ese mismo hueco (ver PlaylistCache), si
     * la hay. La copia se guarda únicamente cuando la descarga Y el análisis
     * posterior salen bien, nunca con una respuesta a medias.
     */
    private fun loadFromRemoteUrl(slot: Int, url: String, preferCache: Boolean = false) {
        // preferCache = true (pulsar el botón del hueco): si ya hay copia
        // guardada se abre al instante sin tocar la red; la lista solo se
        // vuelve a descargar con el botón "Actualizar" (ver refreshCurrentList)
        // o con la puesta al día diaria (ver autoRefreshLists). Sin copia, o si
        // la copia no se pudiera leer, se descarga igualmente.
        if (!(preferCache && PlaylistCache.lastSavedAt(this, slot) != null)) {
            Toast.makeText(this, R.string.loading_list, Toast.LENGTH_SHORT).show()
        }
        Thread {
            var data: PlaylistData? = null
            var downloadError: Exception? = null
            var usedCache = false
            if (preferCache) {
                val cachedRaw = PlaylistCache.load(this, slot)
                if (cachedRaw != null) {
                    try {
                        data = PlaylistRepository.parse(cachedRaw)
                    } catch (e: Exception) {
                        data = null
                    }
                }
            }
            if (data == null) {
                try {
                    val raw = PlaylistRepository.downloadRaw(url)
                    data = PlaylistRepository.parse(raw)
                    PlaylistCache.save(this, slot, raw)
                } catch (e: Exception) {
                    downloadError = e
                    val cachedRaw = PlaylistCache.load(this, slot)
                    if (cachedRaw != null) {
                        data = try {
                            usedCache = true
                            PlaylistRepository.parse(cachedRaw)
                        } catch (e2: Exception) {
                            // No debería pasar (solo se guarda una copia si antes analizó
                            // bien), pero por si acaso: se trata como si no hubiera copia.
                            usedCache = false
                            null
                        }
                    }
                }
            }
            val finalData = data
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (finalData != null) {
                    setPlaylist(finalData, "slot_$slot")
                    updateSlotButtonLabels()
                    if (usedCache) {
                        val savedAt = formatCacheDate(PlaylistCache.lastSavedAt(this, slot))
                        Toast.makeText(this, getString(R.string.list_load_offline_cached, savedAt), Toast.LENGTH_LONG).show()
                    } else {
                        val totalStreams = finalData.categories.sumOf { it.streams.size }
                        Toast.makeText(
                            this,
                            getString(R.string.load_success, finalData.categories.size, totalStreams),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else {
                    Toast.makeText(
                        this,
                        getString(R.string.list_load_error, downloadError?.message ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    /** Botón "Actualizar": vuelve a descargar la lista remota que se está viendo (con la copia guardada como respaldo si no hay red). */
    private fun refreshCurrentList() {
        val slot = currentListKey.removePrefix("slot_").toIntOrNull() ?: return
        val url = AppPrefs.getListUrl(this, slot)
        if (url.isNullOrBlank()) return
        loadFromRemoteUrl(slot, url)
    }

    private fun formatCacheDate(millis: Long?): String {
        if (millis == null) return ""
        return java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.getDefault()).format(java.util.Date(millis))
    }

    private val epgProgressListener: (EpgRepository.Progress?) -> Unit = { p -> runOnUiThread { showEpgProgress(p) } }

    /** Barra con el avance de la guía (EPG) mientras se descarga y procesa; desaparece al terminar. */
    private fun showEpgProgress(p: EpgRepository.Progress?) {
        if (isFinishing || isDestroyed) return
        val row = binding.epgProgressRow
        if (p == null) { row.visibility = View.GONE; return }
        row.visibility = View.VISIBLE
        val bar = binding.epgProgressBar
        val text = binding.epgProgressText
        val what = getString(if (p.downloading) R.string.epg_progress_download else R.string.epg_progress_parse)
        if (p.fraction < 0f) {
            bar.isIndeterminate = true
            text.text = what
        } else {
            bar.isIndeterminate = false
            bar.max = 1000
            bar.progress = (p.fraction * 1000).toInt()
            val pct = (p.fraction * 100).toInt()
            val eta = if (p.etaSec < 0) "" else " · " + getString(R.string.epg_progress_eta,
                if (p.etaSec >= 60) "${p.etaSec / 60} min ${p.etaSec % 60} s" else "${p.etaSec} s")
            text.text = "$what $pct %$eta"
        }
    }

    override fun onStart() {
        super.onStart()
        EpgRepository.addProgressListener(epgProgressListener)
    }

    override fun onStop() {
        super.onStop()
        EpgRepository.removeProgressListener(epgProgressListener)
    }

    override fun onResume() {
        super.onResume()
        syncAceServePolling()
        // Insignia premium y sincronización de «Continuar viendo» con otros dispositivos del mismo código.
        AccessControl.onUnlocked = {
            updatePremiumBanner()
            ProgressSync.pull(this, force = true) { refreshCategories() }
        }
        updatePremiumBanner()
        premiumTick.run()
        ProgressSync.pull(this) { if (playlist.categories.isNotEmpty()) refreshCategories() }
        com.example.superplayer.data.AccessControl.guardMain(this)
        refreshVpnState()
        // Lista recibida por Telegram (ver TelegramImport): se carga como lista principal.
        TelegramImport.pending?.let { imported ->
            TelegramImport.pending = null
            homeDismissed = true
            setPlaylist(imported, "telegram")
            Toast.makeText(
                this,
                getString(R.string.load_success, imported.categories.size, imported.categories.sumOf { it.streams.size }),
                Toast.LENGTH_SHORT
            ).show()
        }
        updateSlotButtonLabels()
        // Canales ocultados/renombrados desde una lista: se reaplican sobre la lista cargada.
        reapplyChannelOverrides()
        updateCategoryFilterButton()
        // Al volver de ver algo: "Continuar viendo" y el orden de Favoritos pueden haber cambiado.
        if (playlist.categories.isNotEmpty()) refreshCategories(restoreLast = true)
        if (binding.recyclerView.adapter === streamAdapter) {
            FocusKeeper.keep(binding.recyclerView) { streamAdapter.notifyDataSetChanged() }
        }
    }

    private fun reapplyChannelOverrides() {
        if (appliedOverridesVersion == ChannelOverrides.version) return
        appliedOverridesVersion = ChannelOverrides.version
        playlist = ChannelOverrides.apply(this, rawPlaylist)
        com.example.superplayer.player.MultiViewActivity.pickerCategories = playlist.categories
        searchIndexDirty = true
    }

    /** Tras ocultar/renombrar un canal desde los resultados de búsqueda: repinta categorías y resultados. */
    private fun refreshAfterChannelChange() {
        reapplyChannelOverrides()
        updateCategoryFilterButton()
        refreshCategories()
        streamAdapter.notifyDataSetChanged()
    }

    /** Trabajo de fondo ordenado (accesos directos, widgets…) que no debe bloquear la pantalla. */
    private val bgExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "main-bg").apply { priority = Thread.MIN_PRIORITY } }

    /** Cambia cada vez que se pone una lista: la carga inicial (en segundo plano) no pisa una lista elegida entretanto. */
    private var playlistGen = 0

    /** Mientras se lee la lista guardada no se enseña el aviso de «lista vacía». */
    private var initialLoading = true

    /**
     * Lista de la última vez: se lee y analiza en un hilo aparte (una lista grande tardaba segundos con la
     * pantalla en blanco). Mientras tanto se ve ya la portada y, al terminar, las categorías.
     */
    private fun loadInitialPlaylist() {
        val lastUri = AppPrefs.getLastPlaylistUri(this)
        val gen = playlistGen
        val app = applicationContext
        Thread({
            var data: PlaylistData? = null
            var key = "sample"
            if (lastUri != null) {
                try {
                    data = PlaylistRepository.loadFromUri(app, Uri.parse(lastUri))
                    key = "file"
                } catch (e: Exception) {
                    // El archivo guardado ya no está disponible (se movió, se revocó el permiso, etc.): lista de ejemplo.
                }
            }
            var error: String? = null
            if (data == null) {
                try {
                    data = PlaylistRepository.loadFromAssets(app, "sample_playlist.json")
                } catch (e: Exception) {
                    error = e.message ?: ""
                    data = PlaylistData(emptyList())
                }
            }
            val result = data
            val finalKey = key
            runOnUiThread {
                if (isFinishing || isDestroyed || gen != playlistGen) return@runOnUiThread
                if (error != null) {
                    Toast.makeText(
                        this,
                        "No se pudo cargar la lista de ejemplo ($error). Carga tu propio JSON.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                setPlaylist(result, finalKey)
            }
        }, "initial-list").start()
    }


    // ---- Listas cargadas (archivo / enlace) que no son las principales ----

    private fun showLoadedLists() {
        val items = com.example.superplayer.data.LoadedLists.all(this)
        if (items.isEmpty()) {
            androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.loaded_title).setMessage(R.string.loaded_empty)
                .setPositiveButton(android.R.string.ok, null).show()
            return
        }
        val df = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.getDefault())
        val labels = items.map { (if (it.kind == "file") "📁 " else "🌐 ") + it.name + "\n" + getString(R.string.loaded_row, it.count, df.format(java.util.Date(it.time))) }
        val dlg = androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.loaded_title)
            .setItems(labels.toTypedArray()) { _, w -> openLoaded(items[w]) }
            .setNegativeButton(android.R.string.cancel, null).create()
        dlg.show()
        dlg.listView.setOnItemLongClickListener { _, _, pos, _ ->
            androidx.appcompat.app.AlertDialog.Builder(this).setMessage(getString(R.string.loaded_remove_q, items[pos].name))
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    com.example.superplayer.data.LoadedLists.remove(this, items[pos]); dlg.dismiss(); showLoadedLists()
                }.setNegativeButton(android.R.string.cancel, null).show()
            true
        }
    }

    private fun openLoaded(e: com.example.superplayer.data.LoadedLists.Entry) {
        if (e.kind == "file") {
            loadFromUri(Uri.parse(e.ref))
            return
        }
        Toast.makeText(this, R.string.loading_list, Toast.LENGTH_SHORT).show()
        Thread {
            val data = try { com.example.superplayer.data.LoadedLists.fetchUrl(this, e.ref) } catch (x: Exception) { null }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (data == null) { Toast.makeText(this, R.string.web_list_error, Toast.LENGTH_LONG).show(); return@runOnUiThread }
                homeDismissed = true
                setPlaylist(data, "ext_" + Integer.toHexString(e.ref.hashCode()))
                com.example.superplayer.data.LoadedLists.add(this, "url", e.ref, e.name, data.categories.sumOf { it.streams.size })
                Toast.makeText(this, getString(R.string.load_success, data.categories.size, data.categories.sumOf { it.streams.size }), Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    // ---- DNS ----

    private fun showDnsDialog() {
        val provs = com.example.superplayer.data.AppDns.Provider.values()
        val cur = com.example.superplayer.data.AppDns.current(this)
        val dlg = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.dns_title)
            .setSingleChoiceItems(provs.map { it.label }.toTypedArray(), provs.indexOf(cur)) { d, w ->
                val p = provs[w]
                if (p == com.example.superplayer.data.AppDns.Provider.CUSTOM) {
                    d.dismiss(); askCustomDns()
                } else {
                    com.example.superplayer.data.AppDns.set(this, p)
                    Toast.makeText(this, p.label, Toast.LENGTH_SHORT).show()
                    d.dismiss()
                }
            }
            .setPositiveButton(R.string.dns_test, null)
            .setNeutralButton(R.string.dns_more) { _, _ -> showDnsMore() }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dlg.show()
        // «Probar» no cierra el diálogo: se ven los tiempos de cada DNS.
        dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener { runDnsTest() }
    }

    private fun askCustomDns() {
        val et = android.widget.EditText(this).apply {
            hint = "https://dominio/dns-query"; setSingleLine()
            setText(com.example.superplayer.data.AppDns.customUrl(this@MainActivity))
        }
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.dns_custom_title).setView(et)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val u = et.text.toString().trim()
                if (u.startsWith("https://")) {
                    com.example.superplayer.data.AppDns.setCustomUrl(this, u)
                    com.example.superplayer.data.AppDns.set(this, com.example.superplayer.data.AppDns.Provider.CUSTOM)
                    Toast.makeText(this, R.string.dns_custom_saved, Toast.LENGTH_SHORT).show()
                } else Toast.makeText(this, R.string.dns_custom_bad, Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun runDnsTest() {
        Toast.makeText(this, R.string.dns_testing, Toast.LENGTH_SHORT).show()
        val app = applicationContext
        Thread {
            val host = "www.google.com"
            val lines = ArrayList<String>()
            for (p in com.example.superplayer.data.AppDns.Provider.values()) {
                if (p == com.example.superplayer.data.AppDns.Provider.CUSTOM && com.example.superplayer.data.AppDns.customUrl(app).isBlank()) continue
                val ms = com.example.superplayer.data.AppDns.probe(app, p, host)
                lines.add((if (ms < 0) "❌ " else "✅ ") + p.label + ": " + (if (ms < 0) getString(R.string.dns_fail) else "$ms ms"))
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.dns_test_title)
                    .setMessage(lines.joinToString("\n")).setPositiveButton(android.R.string.ok, null).show()
            }
        }.start()
    }

    private fun showDnsMore() {
        val cur = com.example.superplayer.data.AppDns.current(this)
        val host = com.example.superplayer.data.AppDns.privateDnsHost(cur)
        val shieldOn = com.example.superplayer.data.NetShield.enabled(this)
        val opts = arrayOf(getString(if (shieldOn) R.string.shield_off_item else R.string.shield_on_item), getString(R.string.dns_private_open), getString(R.string.dns_what))
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.dns_more).setItems(opts) { _, w ->
            if (w == 0) {
                com.example.superplayer.data.NetShield.setEnabled(this, !shieldOn)
                Toast.makeText(this, if (shieldOn) R.string.web_shield_now_off else R.string.web_shield_now_on, Toast.LENGTH_LONG).show()
            } else if (w == 1) {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setMessage(getString(R.string.dns_private_msg, host ?: getString(R.string.dns_private_any)))
                    .setPositiveButton(R.string.dns_private_go) { _, _ ->
                        try { startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)) }
                        catch (e: Exception) { try { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) } catch (x: Exception) { } }
                    }
                    .setNegativeButton(android.R.string.cancel, null).show()
            } else {
                androidx.appcompat.app.AlertDialog.Builder(this).setMessage(R.string.dns_hint).setPositiveButton(android.R.string.ok, null).show()
            }
        }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun loadFromUri(uri: Uri, announce: Boolean = true) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            // Algunos proveedores no soportan permisos persistentes; seguimos igual.
        }
        val data = try {
            PlaylistRepository.loadFromUri(this, uri)
        } catch (e: Exception) {
            if (!announce) throw e // deja que loadInitialPlaylist() lo capture y caiga a la lista de ejemplo
            Toast.makeText(
                this,
                "No se pudo leer ese archivo (${e.message}). Revisa que sea un JSON o M3U válido.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        AppPrefs.saveLastPlaylistUri(this, uri.toString())
        if (announce) {
            val nm = try {
                contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            } catch (e: Exception) { null } ?: uri.lastPathSegment ?: "archivo"
            com.example.superplayer.data.LoadedLists.add(this, "file", uri.toString(), nm, data.categories.sumOf { it.streams.size })
        }
        if (announce) homeDismissed = true
        setPlaylist(data, "file")
        if (announce) {
            val totalStreams = data.categories.sumOf { it.streams.size }
            Toast.makeText(
                this,
                getString(R.string.load_success, data.categories.size, totalStreams),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun setPlaylist(rawData: PlaylistData, listKey: String) {
        playlistGen++
        initialLoading = false
        rawPlaylist = rawData
        appliedOverridesVersion = ChannelOverrides.version
        val data = ChannelOverrides.apply(this, rawData)
        playlist = data
        com.example.superplayer.player.MultiViewActivity.pickerCategories = data.categories
        currentListKey = listKey
        searchIndexDirty = true
        binding.recyclerView.adapter = categoryAdapter
        categoryAdapter.submit(buildCategoryListWithFavorites())
        updateCategoryFilterButton()
        binding.emptyView.visibility = if (data.categories.isEmpty()) View.VISIBLE else View.GONE
        updateHomeInfo()
        // Sin bloquear nada: si esta lista trae guía EPG (o ya la teníamos
        // cargada de antes), se descarga/parsea sola en segundo plano.
        val allStreams = data.categories.flatMap { it.streams }
        // Avisos por programa: en cuanto la guía está cargada, se buscan los programas que encajan.
        val appCtx = applicationContext
        EpgRepository.load(data.epgUrl, appCtx) {
            try { com.example.superplayer.reminder.ProgramAlerts.scan(appCtx, allStreams) } catch (e: Exception) { }
        }
        // Por si algún favorito cambió de logo/url desde la última vez, o se
        // marcó antes de que existiera esto (ver FavoritesStore); barato,
        // así que no pasa nada por hacerlo en cada carga de lista.
        val favStore = favoritesStore
        try { favStore.refreshStoredStreams(allStreams) } catch (e: Exception) { }
        refreshShortcuts()
    }

    /** Vuelve a publicar los accesos directos del icono de la app a partir de los favoritos actuales (ver ShortcutsHelper). */
    private fun refreshShortcuts() {
        val favs = favoritesStore.getAllStreams()
        val app = applicationContext
        bgExecutor.execute { try { ShortcutsHelper.refresh(app, favs) } catch (e: Exception) { } }
    }

    /**
     * Categorías de la lista cargada menos las ocultas por el filtro, en el
     * orden elegido con "Ordenar" (las que no estén en ese orden, p. ej.
     * nuevas en la lista remota, van al final, en su orden original).
     */
    private fun visibleCategories(): List<Category> {
        val hidden = AppPrefs.getHiddenCategories(this, currentListKey)
        val shown = if (hidden.isEmpty()) playlist.categories else playlist.categories.filter { it.name !in hidden }
        val order = AppPrefs.getCategoryOrder(this, currentListKey)
        if (order.isEmpty()) return shown
        val position = HashMap<String, Int>()
        order.forEachIndexed { i, name -> position.putIfAbsent(name, i) }
        // sortedBy es estable: las que no tienen posición conservan su orden relativo.
        return shown.sortedBy { position[it.name] ?: Int.MAX_VALUE }
    }

    /**
     * Fila de opciones de la lista cargada: un texto de estado y tres botones
     * redondos con icono: Categorías (filtro) / Ordenar / Actualizar.
     * Categorías y Ordenar solo si la lista tiene más de una categoría;
     * Actualizar solo si es una lista remota (hueco). Sin ninguna opción, la
     * fila entera se oculta.
     */
    private fun updateCategoryFilterButton() {
        binding.openAceServeButton.visibility = if (currentListKey == "slot_2") View.VISIBLE else View.GONE
        syncAceServePolling()
        val total = playlist.categories.size
        val multi = total >= 2
        val isRemoteSlot = currentListKey.startsWith("slot_")
        val row = binding.categoryButtonsRow
        if (!multi && !isRemoteSlot) {
            row.visibility = View.GONE
            return
        }
        row.visibility = View.VISIBLE

        val shown = if (multi) visibleCategories().size else total
        val parts = ArrayList<String>()
        if (multi) {
            parts.add(
                if (shown == total) getString(R.string.list_status_categories, total)
                else getString(R.string.list_status_categories_filtered, shown, total)
            )
        }
        if (isRemoteSlot) {
            val slot = currentListKey.removePrefix("slot_").toIntOrNull()
            val saved = if (slot != null) PlaylistCache.lastSavedAt(this, slot) else null
            if (saved != null) parts.add(getString(R.string.list_status_updated, formatAge(saved)))
        }
        binding.categoryStatusText.text = parts.joinToString(" · ")

        binding.categoryFilterButton.visibility = if (multi) View.VISIBLE else View.GONE
        binding.categoryOrderButton.visibility = if (multi) View.VISIBLE else View.GONE
        binding.categoryUpdateButton.visibility = if (isRemoteSlot) View.VISIBLE else View.GONE
        binding.categoryFilterButton.setOnClickListener { showCategoryFilterDialog() }
        binding.categoryOrderButton.setOnClickListener { showCategoryOrderDialog() }
        binding.categoryUpdateButton.setOnClickListener { refreshCurrentList() }
    }

    /**
     * Casillas con todas las categorías de la lista cargada (como "Spain /
     * Populares / Deportivas..." de las apps de listas): marcadas = se ven.
     * "Invertir" cambia todas a la vez; "Aceptar" guarda el filtro de ESTA
     * lista (cada hueco tiene el suyo). Favoritos no depende del filtro: sus
     * canales salen siempre, estén en una categoría oculta o no.
     */
    private fun showCategoryFilterDialog() {
        val cats = playlist.categories
        val hidden = AppPrefs.getHiddenCategories(this, currentListKey)
        val checked = BooleanArray(cats.size) { cats[it].name !in hidden }
        val labels = Array(cats.size) { "${cats[it].name} (${cats[it].streams.size})" }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.category_filter_title)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.category_filter_invert, null)
            .create()
        dialog.show()
        // Se asignan después de show() para que "Invertir" y un "Aceptar"
        // sin ninguna categoría marcada no cierren el diálogo solos.
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            for (i in checked.indices) {
                checked[i] = !checked[i]
                dialog.listView.setItemChecked(i, checked[i])
            }
        }
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (checked.none { it }) {
                Toast.makeText(this, R.string.category_filter_none_selected, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val newHidden = cats.filterIndexed { i, _ -> !checked[i] }.map { it.name }.toSet()
            AppPrefs.setHiddenCategories(this, currentListKey, newHidden)
            categoryAdapter.submit(buildCategoryListWithFavorites())
            updateCategoryFilterButton()
            dialog.dismiss()
        }
    }

    /**
     * Ventana para ordenar las categorías de la lista cargada: arrastrando
     * una fila (pulsación larga) o con las flechas ▲ ▼ de cada fila (para
     * el mando de la TV). El orden se guarda por lista; "Restablecer" vuelve
     * al orden original de la lista.
     */
    private fun showCategoryOrderDialog() {
        val hidden = AppPrefs.getHiddenCategories(this, currentListKey)
        // Punto de partida: el orden ya guardado (si hay) aplicado a TODAS las categorías.
        val saved = AppPrefs.getCategoryOrder(this, currentListKey)
        val position = HashMap<String, Int>()
        saved.forEachIndexed { i, name -> position.putIfAbsent(name, i) }
        val names = playlist.categories.map { it.name }
            .sortedBy { position[it] ?: Int.MAX_VALUE }
            .toMutableList()
        val orderAdapter = CategoryOrderAdapter(names, hidden)

        val recycler = androidx.recyclerview.widget.RecyclerView(this).apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this@MainActivity)
            adapter = orderAdapter
            layoutParams = android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.55f).toInt()
            )
        }
        androidx.recyclerview.widget.ItemTouchHelper(object : androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(
            androidx.recyclerview.widget.ItemTouchHelper.UP or androidx.recyclerview.widget.ItemTouchHelper.DOWN, 0
        ) {
            override fun onMove(
                rv: androidx.recyclerview.widget.RecyclerView,
                from: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                to: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Boolean {
                orderAdapter.move(from.bindingAdapterPosition, to.bindingAdapterPosition)
                return true
            }

            override fun onSwiped(viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder, direction: Int) {}
        }).attachToRecyclerView(recycler)

        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val hint = android.widget.TextView(this@MainActivity).apply {
                setText(R.string.category_order_hint)
                textSize = 12f
                alpha = 0.7f
                val pad = (16 * resources.displayMetrics.density).toInt()
                setPadding(pad, 0, pad, (8 * resources.displayMetrics.density).toInt())
            }
            addView(hint)
            addView(recycler)
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.category_order_title)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                AppPrefs.setCategoryOrder(this, currentListKey, orderAdapter.names.toList())
                categoryAdapter.submit(buildCategoryListWithFavorites())
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.category_order_reset) { _, _ ->
                AppPrefs.setCategoryOrder(this, currentListKey, emptyList())
                categoryAdapter.submit(buildCategoryListWithFavorites())
            }
            .show()
    }

    private fun buildCategoryListWithFavorites(): List<Category> {
        val favStreams = favoritesStore.sortByOrder(
            playlist.categories.flatMap { it.streams }.filter { favoritesStore.isFavorite(it) }.distinctBy { FavoritesStore.keyOf(it) }
        )
        val result = mutableListOf<Category>()
        // "Continuar viendo": películas/vídeos empezados (de cualquier lista), los más recientes primero.
        val continueStreams = ContinueWatching.getAll(this)
            .filter { !ChannelOverrides.isHidden(this, it.stream.id) }
            .map { ChannelOverrides.renamed(this, it.stream) }
        if (continueStreams.isNotEmpty()) {
            result.add(Category(getString(R.string.continue_category_name), continueStreams))
        }
        if (favStreams.isNotEmpty()) {
            result.add(Category(getString(R.string.favorites_category_name), favStreams))
        }
        result.addAll(visibleCategories())
        return result
    }

    /** Última categoría abierta: al volver, el foco del mando se queda en ella (no salta a la lupa). */
    private var lastCategoryName: String? = null

    /** Repinta las categorías conservando la fila con foco (o la última abierta al volver de ella). */
    private fun refreshCategories(restoreLast: Boolean = false) {
        val rv = binding.recyclerView
        val onCats = rv.adapter === categoryAdapter
        val focused = if (onCats) rv.focusedChild else null
        val fpos = if (focused != null) rv.getChildAdapterPosition(focused) else androidx.recyclerview.widget.RecyclerView.NO_POSITION
        val name = (if (fpos >= 0) categoryAdapter.nameAt(fpos) else null) ?: (if (restoreLast) lastCategoryName else null)
        val list = buildCategoryListWithFavorites()
        categoryAdapter.submit(list)
        if (restoreLast) lastCategoryName = null
        if (onCats && name != null) {
            val idx = list.indexOfFirst { it.name == name }
            if (idx >= 0) FocusKeeper.restore(rv, idx)
        }
    }

    private fun openCategory(category: Category) {
        lastCategoryName = category.name
        StreamListActivity.pendingStreams = category.streams
        val intent = Intent(this, StreamListActivity::class.java)
        intent.putExtra(StreamListActivity.EXTRA_CATEGORY_NAME, category.name)
        startActivity(intent)
    }

    private fun openPlayer(stream: Stream) {
        PlayerActivity.pendingStream = stream
        PlayerActivity.pendingChannelList = currentSearchResults
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    private fun toggleFavorite(stream: Stream) {
        val nowFav = favoritesStore.toggle(stream)
        Toast.makeText(
            this,
            getString(if (nowFav) R.string.added_to_favorites else R.string.removed_from_favorites),
            Toast.LENGTH_SHORT
        ).show()
        refreshCategories()
        FocusKeeper.keep(binding.recyclerView) { streamAdapter.notifyDataSetChanged() }
        refreshShortcuts()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        val searchItem = menu.findItem(R.id.action_search)
        val searchView = searchItem.actionView as SearchView
        searchMenuItem = searchItem
        searchViewRef = searchView
        searchView.queryHint = getString(R.string.search_hint)
        styleSearchView(this, searchView)
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?) = true
            override fun onQueryTextChange(newText: String?): Boolean {
                applySearch(newText.orEmpty())
                return true
            }
        })
        searchItem.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem): Boolean {
                dismissHome()
                refreshSearchIndexIfNeeded()
                return true
            }
            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                lastQuery = ""
                binding.recyclerView.adapter = categoryAdapter
                updateHomeInfo()
                return true
            }
        })
        updateThemeMenuItem(menu.findItem(R.id.action_theme_toggle))
        menu.findItem(R.id.action_profiles)?.title =
            getString(R.string.action_profiles_current, com.example.superplayer.data.Profiles.active(this).name)
        return true
    }

    private fun applySearch(query: String) {
        lastQuery = query
        if (query.isBlank()) {
            binding.recyclerView.adapter = categoryAdapter
            updateHomeInfo()
            return
        }
        // Todas las palabras tienen que aparecer (en cualquier orden), sin
        // distinguir mayúsculas ni tildes: "futbol 1" encuentra "Fútbol 1 HD".
        val words = normalizeForSearch(query).split(' ').filter { it.isNotEmpty() }
        val index = searchIndex
        val matches = if (index != null) {
            index.filter { e -> words.all { e.normName.contains(it) } }.map { it.stream }
        } else {
            // Índice aún construyéndose: mientras tanto, solo la lista actual.
            playlist.categories.flatMap { it.streams }
                .filter { s -> normalizeForSearch(s.name).let { n -> words.all { n.contains(it) } } }
        }
        currentSearchResults = matches
        streamAdapter.submit(matches)
        binding.recyclerView.adapter = streamAdapter
        updateHomeInfo()
    }

    private fun refreshSearchIndexIfNeeded() {
        if (!searchIndexDirty || searchIndexBuilding) return
        searchIndexBuilding = true
        searchIndexDirty = false
        val current = playlist
        Thread {
            val seen = HashSet<String>()
            val entries = ArrayList<SearchEntry>()
            fun add(streams: List<Stream>) {
                for (st in streams) {
                    if (seen.add(st.id)) entries.add(SearchEntry(st, normalizeForSearch(st.name)))
                }
            }
            // Primero la lista que se está viendo (manda si un canal está repetido)...
            add(current.categories.flatMap { it.streams })
            // ...y luego las copias guardadas de los 5 huecos. Una copia que
            // no se pueda leer se ignora: la búsqueda sigue con el resto.
            for (slot in 1..5) {
                try {
                    val raw = PlaylistCache.load(this, slot) ?: continue
                    add(PlaylistRepository.parse(raw).categories.flatMap { it.streams })
                } catch (e: Exception) {
                }
            }
            runOnUiThread {
                searchIndexBuilding = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                searchIndex = entries
                // Si mientras tanto se cargó otra lista, queda pendiente para la próxima.
                if (lastQuery.isNotBlank()) applySearch(lastQuery)
                val callbacks = ArrayList(indexReadyCallbacks)
                indexReadyCallbacks.clear()
                callbacks.forEach { it() }
            }
        }.start()
    }


    // -----------------------------------------------------------------
    // Búsqueda global por voz: botón del micrófono en la barra (o la orden
    // que llega del asistente de voz, ver onNewIntent). Entiende "pon La 1",
    // "abre Eurosport", "busca fútbol"...: busca en TODAS las listas (la
    // cargada y las copias de los 5 huecos); si hay un canal claro lo abre
    // directamente, si no enseña los resultados en la búsqueda.
    // -----------------------------------------------------------------

    private fun startVoiceSearch() {
        val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, java.util.Locale.getDefault().toLanguageTag())
            putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, getString(R.string.voice_prompt))
        }
        try {
            voiceLauncher.launch(intent)
        } catch (e: Exception) {
            Toast.makeText(this, R.string.voice_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    /** Quita las palabras de orden del principio ("pon", "abre", "busca"...) y dice si era solo una búsqueda. */
    private fun parseVoiceCommand(spoken: String): Pair<String, Boolean> {
        var text = normalizeForSearch(spoken).trim()
        var searchOnly = false
        val prefixes = listOf(
            "quiero ver", "quiero", "ponme", "pon me", "poner", "pon", "reproduce", "reproducir",
            "abre", "abrir", "ver", "cambia a", "cambiar a", "busca", "buscar", "el canal", "canal"
        )
        var changed = true
        while (changed) {
            changed = false
            for (prefix in prefixes) {
                if (text == prefix) continue
                if (text.startsWith("$prefix ")) {
                    if (prefix == "busca" || prefix == "buscar") searchOnly = true
                    text = text.removePrefix(prefix).trim()
                    changed = true
                    break
                }
            }
        }
        return text to searchOnly
    }

    private fun handleVoiceQuery(spoken: String) {
        val (query, searchOnly) = parseVoiceCommand(spoken)
        if (query.isBlank()) return
        whenSearchIndexReady {
            val pool = searchIndex?.map { it.stream } ?: playlist.categories.flatMap { it.streams }
            val words = query.split(' ').filter { it.isNotEmpty() }
            val matches = pool.filter { st -> normalizeForSearch(st.name).let { n -> words.all { w -> n.contains(w) } } }
            // Un canal "claro": el que se llama exactamente así; si no, el único que empieza así; si no, el único que coincide.
            val exact = matches.filter { normalizeForSearch(it.name) == query }
            val starting = matches.filter { normalizeForSearch(it.name).startsWith(query) }
            val clear: Stream? = when {
                exact.isNotEmpty() -> exact.first()
                starting.size == 1 -> starting.first()
                matches.size == 1 -> matches.first()
                else -> null
            }
            if (clear != null && !searchOnly) {
                Toast.makeText(this, getString(R.string.voice_opening, clear.name), Toast.LENGTH_SHORT).show()
                PlayerActivity.pendingStream = clear
                PlayerActivity.pendingChannelList = matches
                startActivity(Intent(this, PlayerActivity::class.java))
            } else {
                if (matches.isEmpty()) {
                    Toast.makeText(this, getString(R.string.voice_not_found, query), Toast.LENGTH_LONG).show()
                }
                searchMenuItem?.expandActionView()
                searchViewRef?.setQuery(query, true)
            }
        }
    }

    /** Ejecuta [callback] cuando el índice de búsqueda global esté listo (lo construye si hace falta). */
    private fun whenSearchIndexReady(callback: () -> Unit) {
        if (!searchIndexDirty && !searchIndexBuilding && searchIndex != null) {
            callback()
            return
        }
        indexReadyCallbacks.add(callback)
        refreshSearchIndexIfNeeded()
    }

    /** Orden de voz del asistente ("Ok Google, pon La 1 en Socram TV"): llega como MEDIA_PLAY_FROM_SEARCH. */
    private fun handleAssistantIntent(maybeIntent: Intent?) {
        val intent = maybeIntent ?: return
        if (intent.action != android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) return
        val query = intent.getStringExtra(android.app.SearchManager.QUERY)
        intent.action = null // para no repetirla al girar la pantalla
        if (!query.isNullOrBlank()) binding.root.post { handleVoiceQuery(query) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAssistantIntent(intent)
        handleMatchIntent(intent)
        handleNoticeIntent(intent)
    }

    /** Toque en un aviso del administrador que lleva enlace (ver data/Notices). */
    private fun handleNoticeIntent(maybeIntent: Intent?) {
        val intent = maybeIntent ?: return
        val link = intent.getStringExtra(com.example.superplayer.data.Notices.EXTRA_LINK) ?: return
        intent.removeExtra(com.example.superplayer.data.Notices.EXTRA_LINK)
        binding.root.post { openNoticeLink(link) }
    }

    /** «lista:2» abre esa lista; «canal:Nombre» reproduce el primer canal con ese nombre; una dirección http(s) se abre fuera (descargas, webs). */
    private fun openNoticeLink(link: String) {
        val l = link.trim()
        when {
            l.startsWith("lista:", true) -> {
                val n = l.substringAfter(':').trim().toIntOrNull()
                val b = when (n) { 1 -> binding.listButton1; 2 -> binding.listButton2; 3 -> binding.listButton3; 4 -> binding.listButton4; 5 -> binding.listButton5; else -> null }
                b?.performClick()
            }
            l.startsWith("canal:", true) -> {
                val name = l.substringAfter(':').trim()
                whenSearchIndexReady {
                    val pool = (searchIndex?.map { it.stream } ?: playlist.categories.flatMap { it.streams }).distinctBy { it.id }
                    val found = pool.filter { it.name.contains(name, ignoreCase = true) }
                    if (found.isEmpty()) {
                        Toast.makeText(this, R.string.link_not_found, Toast.LENGTH_LONG).show()
                    } else {
                        PlayerActivity.pendingStream = found[0]
                        PlayerActivity.pendingChannelList = found
                        startActivity(Intent(this, PlayerActivity::class.java))
                    }
                }
            }
            l.startsWith("http://", true) || l.startsWith("https://", true) -> openNoticeUrl(l)
        }
    }

    /** Baja el APK con una barra de progreso y lo entrega al instalador del sistema (sin navegador: vale en TV). */
    private fun startInAppUpdate(url: String) {
        if (!com.example.superplayer.data.AppUpdater.ensureCanInstall(this)) {
            Toast.makeText(this, R.string.update_allow_install, Toast.LENGTH_LONG).show()
            return
        }
        val d = resources.displayMetrics.density
        val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; isIndeterminate = true }
        val txt = android.widget.TextView(this).apply { setText(R.string.update_downloading); textSize = 15f; setPadding(0, 0, 0, (8 * d).toInt()) }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding((24 * d).toInt(), (20 * d).toInt(), (24 * d).toInt(), (8 * d).toInt())
            addView(txt); addView(bar)
        }
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val dlg = androidx.appcompat.app.AlertDialog.Builder(this)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancelled.set(true) }
            .show()
        val app = applicationContext
        Thread {
            var error: String? = null
            var file: java.io.File? = null
            try {
                file = com.example.superplayer.data.AppUpdater.download(app, url, { f ->
                    runOnUiThread {
                        if (f >= 0f) { bar.isIndeterminate = false; bar.progress = (f * 1000).toInt(); txt.text = getString(R.string.update_downloading_pct, (f * 100).toInt()) }
                    }
                }, { cancelled.get() })
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            runOnUiThread {
                try { dlg.dismiss() } catch (e: Exception) { }
                if (cancelled.get()) return@runOnUiThread
                val f = file
                if (f == null) {
                    Toast.makeText(this, getString(R.string.update_download_fail, error ?: ""), Toast.LENGTH_LONG).show()
                } else try {
                    com.example.superplayer.data.AppUpdater.install(app, f)
                } catch (e: Exception) {
                    Toast.makeText(this, getString(R.string.update_install_fail, e.message ?: ""), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /** Dirección http(s) de un aviso: listas (.m3u/.json/.txt) → se cargan en el reproductor; vídeo directo → se reproduce; APK/descargas → fuera; el resto → navegador interno. */
    private fun openNoticeUrl(l: String) {
        val path = l.substringBefore('?').substringBefore('#').lowercase()
        when {
            YoutubeActivity.isYoutubeUrl(l) -> YoutubeActivity.start(this, l)
            path.endsWith(".apk") -> startInAppUpdate(l)
            path.contains("/releases/") ->
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(l))) } catch (e: Exception) { }
            path.endsWith(".m3u") || path.endsWith(".json") || path.endsWith(".txt") -> {
                Toast.makeText(this, R.string.loading_list, Toast.LENGTH_SHORT).show()
                Thread {
                    val data = try { com.example.superplayer.data.LoadedLists.fetchUrl(this, l) } catch (e: Exception) { null }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val total = data?.categories?.sumOf { it.streams.size } ?: 0
                        if (data == null || total == 0) {
                            Toast.makeText(this, R.string.web_list_error, Toast.LENGTH_LONG).show()
                        } else {
                            com.example.superplayer.data.LoadedLists.add(this, "url", l, com.example.superplayer.data.LoadedLists.nameForUrl(l), total)
                            homeDismissed = true
                            setPlaylist(data, "telegram")
                            Toast.makeText(this, getString(R.string.load_success, data.categories.size, total), Toast.LENGTH_SHORT).show()
                        }
                    }
                }.start()
            }
            path.endsWith(".m3u8") || path.endsWith(".ts") || path.endsWith(".mp4") || path.endsWith(".mkv") -> {
                val st = Stream(l.substringAfterLast('/').substringBefore('?'), if (path.endsWith(".m3u8")) "HLS" else if (path.endsWith(".ts")) "TS" else "", l, null, "Aviso")
                PlayerActivity.pendingStream = st
                PlayerActivity.pendingChannelList = listOf(st)
                startActivity(Intent(this, PlayerActivity::class.java))
            }
            else -> startActivity(Intent(this, WebActivity::class.java).setData(Uri.parse(l)))
        }
    }

    /** Menú → «Novedades»: avisos recibidos, del más nuevo al más viejo; tocar uno con enlace lo abre. */
    private fun showNews() {
        val items = com.example.superplayer.data.Notices.history(this)
        val b = androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.news_menu)
        if (items.isEmpty()) {
            b.setMessage(R.string.news_empty)
        } else {
            val df = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
            val labels = items.map { "${it.title}\n${it.text}\n${df.format(java.util.Date(it.time))}" + if (it.link.isNotBlank()) "  ›" else "" }
            b.setItems(labels.toTypedArray()) { _, i ->
                val link = items[i].link
                if (link.isNotBlank()) openNoticeLink(link)
            }
        }
        if (items.isNotEmpty()) b.setNeutralButton(R.string.news_clear) { _, _ ->
            com.example.superplayer.data.Notices.clearHistory(this)
            Toast.makeText(this, R.string.news_cleared, Toast.LENGTH_SHORT).show()
        }
        b.setNegativeButton(android.R.string.ok, null).show()
    }

    /** Toque en un aviso de gol/partido (ver sports/GoalAlerts): busca en la guía qué canal lo emite ahora. */
    private fun handleMatchIntent(maybeIntent: Intent?) {
        val intent = maybeIntent ?: return
        val home = intent.getStringExtra(com.example.superplayer.sports.GoalAlerts.EXTRA_HOME) ?: return
        val away = intent.getStringExtra(com.example.superplayer.sports.GoalAlerts.EXTRA_AWAY) ?: return
        intent.removeExtra(com.example.superplayer.sports.GoalAlerts.EXTRA_HOME)
        intent.removeExtra(com.example.superplayer.sports.GoalAlerts.EXTRA_AWAY)
        binding.root.post { openMatchChannel(home, away, 0) }
    }

    private fun openMatchChannel(home: String, away: String, attempt: Int) {
        // La guía se carga en segundo plano al abrir la app: si aún no está, se espera un poco.
        if (EpgRepository.dataRange() == null && attempt < 6) {
            binding.root.postDelayed({ openMatchChannel(home, away, attempt + 1) }, 2_500L)
            return
        }
        whenSearchIndexReady {
            val pool = (searchIndex?.map { it.stream } ?: playlist.categories.flatMap { it.streams }).distinctBy { it.id }
            // Solo vale un canal cuyo programa actual nombre a LOS DOS equipos (si no, no se abre nada).
            val found = ArrayList<Stream>()
            for (st in pool) {
                val title = EpgRepository.schedule(st.tvgId).now?.title ?: continue
                if (com.example.superplayer.sports.GoalAlerts.titleHasMatch(home, away, title)) found.add(st)
            }
            when {
                found.isEmpty() -> Toast.makeText(this, R.string.goal_match_not_found, Toast.LENGTH_LONG).show()
                found.size == 1 -> {
                    PlayerActivity.pendingStream = found[0]
                    PlayerActivity.pendingChannelList = found
                    startActivity(Intent(this, PlayerActivity::class.java))
                }
                else -> androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(getString(R.string.goal_match_channels, "$home - $away"))
                    .setItems(found.map { it.name }.toTypedArray()) { _, which ->
                        PlayerActivity.pendingStream = found[which]
                        PlayerActivity.pendingChannelList = found
                        startActivity(Intent(this, PlayerActivity::class.java))
                    }
                    .show()
            }
        }
    }

    /** Menú → «Borrar datos descargados»: caché de la app + archivos descargados por Telegram. */
    private fun confirmClearData() {
        Toast.makeText(this, R.string.clear_data_measuring, Toast.LENGTH_SHORT).show()
        Thread {
            val report = StorageCleaner.report(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setMessage(getString(R.string.clear_data_msg, report))
                    .setPositiveButton(R.string.clear_data_menu) { _, _ ->
                        Toast.makeText(this, R.string.clear_data_working, Toast.LENGTH_SHORT).show()
                        StorageCleaner.clear(this) { freed ->
                            if (!isFinishing && !isDestroyed) Toast.makeText(this, getString(R.string.clear_data_done, StorageCleaner.format(freed)), Toast.LENGTH_LONG).show()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }.start()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_goal_alerts -> {
                showGoalAlertsDialog(this)
                true
            }
            R.id.action_remote_control -> {
                com.example.superplayer.data.AccessControl.require(this, com.example.superplayer.data.AccessControl.S_REMOTE) { startActivity(Intent(this, RemoteActivity::class.java)) }
                true
            }
            R.id.action_remote_settings -> {
                com.example.superplayer.data.AccessControl.require(this, com.example.superplayer.data.AccessControl.S_SETTINGS) { showRemoteControlDialog(this) }
                true
            }
            R.id.action_clear_data -> {
                confirmClearData()
                true
            }
            R.id.action_load_file -> {
                com.example.superplayer.data.AccessControl.require(this, com.example.superplayer.data.AccessControl.S_SETTINGS) { openDocumentLauncher.launch(arrayOf("*/*")) }
                true
            }
            R.id.action_profiles -> {
                com.example.superplayer.data.AccessControl.require(this, com.example.superplayer.data.AccessControl.S_SETTINGS) { showProfilesDialog(this) { restartAfterProfileChange() } }
                true
            }
            R.id.action_program_alerts -> {
                showProgramAlertsDialog(this, playlist.categories.flatMap { it.streams })
                true
            }
            R.id.action_timeshift -> {
                showTimeShiftDialog(this) { }
                true
            }
            R.id.action_now_live -> {
                startActivity(Intent(this, NowLiveActivity::class.java))
                true
            }
            R.id.action_voice -> {
                startVoiceSearch()
                true
            }
            R.id.action_epg_grid -> {
                openEpgGrid()
                true
            }
            R.id.action_web -> {
                startActivity(Intent(this, WebActivity::class.java))
                true
            }
            R.id.action_premium -> {
                showPremiumInfo()
                true
            }
            R.id.action_news -> {
                showNews()
                true
            }
            R.id.action_about -> {
                val pi = packageManager.getPackageInfo(packageName, 0)
                val inst = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(pi.lastUpdateTime))
                val d = resources.displayMetrics.density
                val box = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER_HORIZONTAL
                    setPadding((24 * d).toInt(), (24 * d).toInt(), (24 * d).toInt(), (8 * d).toInt())
                    addView(android.widget.ImageView(this@MainActivity).apply {
                        setImageDrawable(packageManager.getApplicationIcon(applicationInfo))
                        layoutParams = android.widget.LinearLayout.LayoutParams((88 * d).toInt(), (88 * d).toInt())
                    })
                    addView(android.widget.TextView(this@MainActivity).apply {
                        text = getString(R.string.about_version, pi.versionName ?: "?")
                        textSize = 20f
                        gravity = android.view.Gravity.CENTER
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setPadding(0, (12 * d).toInt(), 0, (4 * d).toInt())
                    })
                    addView(android.widget.TextView(this@MainActivity).apply {
                        text = getString(R.string.about_date, inst)
                        textSize = 14f
                        gravity = android.view.Gravity.CENTER
                    })
                }
                val upd = android.widget.TextView(this).apply {
                    textSize = 14f
                    gravity = android.view.Gravity.CENTER
                    setPadding(0, (12 * d).toInt(), 0, 0)
                    setText(R.string.update_checking)
                }
                box.addView(upd)
                val dlg = androidx.appcompat.app.AlertDialog.Builder(this)
                    .setView(box)
                    .setPositiveButton(android.R.string.ok, null)
                    .setNeutralButton(R.string.update_download_phone, null)
                    .setNegativeButton(R.string.update_download_tv, null)
                    .create()
                dlg.show()
                val dl = dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)
                val dlTv = dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
                dl.visibility = View.GONE
                dlTv.visibility = View.GONE
                Thread {
                    val info = try { com.example.superplayer.data.UpdateChecker.latest(this) } catch (e: Exception) { null }
                    runOnUiThread {
                        if (isFinishing || isDestroyed || !dlg.isShowing) return@runOnUiThread
                        if (info == null) {
                            upd.setText(R.string.update_none)
                        } else {
                            upd.text = getString(R.string.update_available, info.build.toString())
                            upd.setTypeface(upd.typeface, android.graphics.Typeface.BOLD)
                            dl.visibility = View.VISIBLE
                            dlTv.visibility = View.VISIBLE
                            dl.setOnClickListener { openNoticeUrl(com.example.superplayer.data.UpdateChecker.APK_MOVIL) }
                            dlTv.setOnClickListener { openNoticeUrl(com.example.superplayer.data.UpdateChecker.APK_TV) }
                        }
                    }
                }.start()
                true
            }
            R.id.action_access_log -> {
                com.example.superplayer.data.AccessControl.requireMaster(this) { startActivity(Intent(this, AccessLogActivity::class.java)) }
                true
            }
            R.id.action_access -> {
                com.example.superplayer.data.AccessControl.showManage(this)
                true
            }
            R.id.action_theme_toggle -> {
                toggleTheme()
                true
            }
            R.id.action_match_guide -> {
                whenSearchIndexReady {
                    val pool = (searchIndex?.map { it.stream } ?: playlist.categories.flatMap { it.streams }).distinctBy { it.id }
                    MatchGuide.show(this, pool)
                }
                true
            }
            R.id.action_loaded_lists -> {
                showLoadedLists()
                true
            }
            R.id.action_backup_export -> {
                com.example.superplayer.data.AccessControl.require(this, com.example.superplayer.data.AccessControl.S_SETTINGS) { chooseBackupSections(R.string.bk_title_export, BackupManager.Section.values().toSet(), R.string.action_backup_export) { sel -> pendingExportSections = sel; launchBackupExport() } }
                true
            }
            R.id.action_backup_import -> {
                com.example.superplayer.data.AccessControl.require(this, com.example.superplayer.data.AccessControl.S_SETTINGS) { importBackupLauncher.launch(arrayOf("*/*")) }
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    /**
     * Icono y texto del botón de claro/oscuro: describen a qué modo se
     * cambiaría al tocarlo, no el modo actual, así que muestran lo
     * contrario de cómo está la app ahora mismo.
     */
    private fun updateThemeMenuItem(item: MenuItem) {
        val isDark = AppCompatDelegate.getDefaultNightMode() == AppCompatDelegate.MODE_NIGHT_YES
        item.setIcon(if (isDark) R.drawable.ic_sun else R.drawable.ic_moon)
        item.title = getString(if (isDark) R.string.action_switch_to_light else R.string.action_switch_to_dark)
    }

    /**
     * Alterna el modo claro/oscuro de toda la app (se recuerda para la
     * próxima vez, ver Storage.kt/AppPrefs.isDarkMode y
     * SuperPlayerApp.onCreate). AppCompat recrea esta pantalla sola en
     * cuanto cambia el modo por defecto, así que no hace falta llamar a
     * recreate() ni refrescar nada más aquí: al volver a crearse,
     * onCreateOptionsMenu ya calcula el icono/texto para el nuevo modo.
     */
    /** Tras cambiar de perfil: se actualizan las cosas de fuera de la app y se reinicia la portada con los datos del perfil nuevo. */
    private fun restartAfterProfileChange() {
        try { com.example.superplayer.tv.WatchNextSync.sync(this) } catch (e: Exception) { }
        try { com.example.superplayer.widget.FavoritesWidgetProvider.refreshAll(this) } catch (e: Exception) { }
        try { com.example.superplayer.widget.HomeWidgetProvider.refreshAll(this) } catch (e: Exception) { }
        val intent = Intent(this, MainActivity::class.java)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        startActivity(intent)
        finish()
    }

    /** Diálogo con casillas (todas marcadas) para elegir qué secciones entran en la copia o se importan. */
    private fun chooseBackupSections(
        titleRes: Int,
        available: Set<BackupManager.Section>,
        okRes: Int,
        onChosen: (Set<BackupManager.Section>) -> Unit
    ) {
        val list = BackupManager.Section.values().filter { it in available }
        val checked = BooleanArray(list.size) { true }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setMultiChoiceItems(list.map { getString(it.labelRes) }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.bk_all, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val sel = list.filterIndexed { i, _ -> checked[i] }.toSet()
                if (sel.isEmpty()) {
                    Toast.makeText(this, R.string.bk_none, Toast.LENGTH_SHORT).show()
                } else {
                    dialog.dismiss()
                    onChosen(sel)
                }
            }
            dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
                val all = checked.any { !it }
                for (i in checked.indices) { checked[i] = all; dialog.listView.setItemChecked(i, all) }
            }
        }
        dialog.show()
    }

    /**
     * Exportar: el sistema pregunta dónde guardar (CREATE_DOCUMENT). Algunos dispositivos (Fire TV) no tienen esa pantalla y la app se
     * cerraba; en ese caso se guarda directamente en la carpeta Descargas (o, en Android antiguo, en la carpeta de la app) y se dice dónde.
     */
    private fun launchBackupExport() {
        val name = "socram-tv-copia.json"
        try {
            exportBackupLauncher.launch(name)
        } catch (e: android.content.ActivityNotFoundException) {
            try {
                val text = BackupManager.export(this, pendingExportSections)
                val where: String
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                        put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/json")
                        put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("no se pudo crear el archivo")
                    contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                        ?: throw IllegalStateException("no se pudo abrir el archivo")
                    where = getString(R.string.backup_saved_downloads, name)
                } else {
                    val dir = getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                    val f = java.io.File(dir, name)
                    f.writeText(text)
                    where = getString(R.string.backup_saved_path, f.absolutePath)
                }
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(R.string.backup_export_ok)
                    .setMessage(where)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } catch (ex: Exception) {
                Toast.makeText(this, getString(R.string.backup_export_error, ex.message ?: ""), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun exportBackupTo(uri: Uri, sections: Set<BackupManager.Section>) {
        try {
            val text = BackupManager.export(this, sections)
            contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                ?: throw IllegalStateException("no se pudo abrir el archivo")
            Toast.makeText(this, R.string.backup_export_ok, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.backup_export_error, e.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    private fun importBackupFrom(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                ?: throw IllegalStateException("no se pudo abrir el archivo")
            val present = BackupManager.sectionsIn(text)
            if (present.isEmpty()) throw IllegalArgumentException("la copia está vacía")
            chooseBackupSections(R.string.bk_title_import, present, R.string.action_backup_import) { sel -> doImportBackup(text, sel) }
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.backup_import_error, e.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    private fun doImportBackup(text: String, sections: Set<BackupManager.Section>) {
        try {
            val result = BackupManager.restore(this, text, sections)
            // Refresca lo que se ve: categorías (filtros), canales ocultos/renombrados, favoritos y accesos directos.
            reapplyChannelOverrides()
            categoryAdapter.submit(buildCategoryListWithFavorites())
            updateCategoryFilterButton()
            refreshShortcuts()
            Toast.makeText(
                this,
                getString(
                    R.string.backup_import_ok_full,
                    result.newFavorites, result.listUrls, result.filters,
                    result.hiddenChannels, result.renamedChannels, result.reminders, result.continueItems, result.otherItems
                ),
                Toast.LENGTH_LONG
            ).show()
            if (result.darkModeChanged) {
                AppCompatDelegate.setDefaultNightMode(
                    if (AppPrefs.isDarkMode(this)) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
                )
            }
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.backup_import_error, e.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    private fun toggleTheme() {
        val goingDark = AppCompatDelegate.getDefaultNightMode() != AppCompatDelegate.MODE_NIGHT_YES
        AppPrefs.setDarkMode(this, goingDark)
        AppCompatDelegate.setDefaultNightMode(
            if (goingDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }

    /**
     * Abre la vista de parrilla de guía EPG (ver EpgGridActivity) con todos
     * los canales de la lista actual que tengan tvg-id, sin importar la
     * categoría: es una vista global de la guía, no de una categoría suelta.
     * Si ninguno tiene tvg-id (o la guía todavía no ha terminado de
     * descargarse), esa pantalla se encarga de mostrar el aviso
     * correspondiente; no hace falta comprobarlo aquí antes.
     */
    private fun openEpgGrid() {
        EpgGridActivity.pendingChannels = playlist.categories.flatMap { it.streams }
            .filter { !it.tvgId.isNullOrBlank() }
        startActivity(Intent(this, EpgGridActivity::class.java))
    }
}

// Una lista cuya copia guardada tenga menos de un día no se vuelve a descargar sola al abrir la app (ver autoRefreshLists).
private const val AUTO_REFRESH_MIN_AGE_MS = 24L * 60 * 60 * 1000

private val DIACRITICS = Regex("\\p{M}+")

/** Minúsculas y sin tildes/diéresis (ñ -> n), para comparar nombres al buscar. */
private fun normalizeForSearch(text: String): String =
    java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
        .replace(DIACRITICS, "")
        .lowercase(java.util.Locale.ROOT)
        .trim()
