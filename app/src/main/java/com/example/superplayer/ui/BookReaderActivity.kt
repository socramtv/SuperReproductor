package com.example.superplayer.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.superplayer.R
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

/**
 * Lector de libros: PDF (PdfRenderer de Android, páginas con scroll y zoom) y EPUB (se descomprime y se lee
 * capítulo a capítulo en un WebView sin red). Recuerda la posición de cada libro. En TV se maneja con el mando.
 */
class BookReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PATH = "path"
        const val EXTRA_TITLE = "title"
        const val EXTRA_KEY = "key"
    }

    private class Chapter(val path: String, val title: String)

    private val prefs by lazy { getSharedPreferences("book_reader", MODE_PRIVATE) }
    private lateinit var path: String
    private lateinit var key: String
    private var night = true
    private lateinit var content: FrameLayout
    private lateinit var info: TextView
    private lateinit var bar: LinearLayout
    private lateinit var bottom: LinearLayout
    private var nextBtn: View? = null

    // PDF
    private var renderer: PdfRenderer? = null
    private var pfd: ParcelFileDescriptor? = null
    // Motor PDFium propio: se usa si el PdfRenderer del sistema falla o dice que no hay páginas (pasa en algunas TV).
    private var pdfium: io.legere.pdfiumandroid.PdfDocument? = null
    private var pdfPages = 0
    private var pdfList: RecyclerView? = null
    private var pdfWrap: FrameLayout? = null
    private var pdfZoom = 1f
    private val renderPool = Executors.newSingleThreadExecutor()
    private val pdfLock = Any()
    private val cache = object : android.util.LruCache<Int, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(k: Int, v: Bitmap) = v.byteCount
    }
    private val ratios = HashMap<Int, Float>() // alto / ancho de cada página ya conocida
    private var scale: ScaleGestureDetector? = null

    // EPUB
    private var web: WebView? = null
    private var chapters: List<Chapter> = emptyList()
    private var chapterIdx = 0
    private var textZoom = 100
    private var pendingRatio = 0f

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        key = intent.getStringExtra(EXTRA_KEY) ?: path.hashCode().toString()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        night = prefs.getBoolean("night", true)
        textZoom = prefs.getInt("text_zoom", 100)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        bar.addView(chip("←") { finish() })
        info = TextView(this).apply {
            textSize = 14f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(10), 0, dp(10), 0)
            text = title
        }
        bar.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content = FrameLayout(this).apply {
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            isFocusable = false
        }
        bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)
        // Las barras del sistema (estado y navegación) no tapan los botones: se deja su hueco como margen.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        bar.addView(chip("🌙") { toggleNight() })
        applyTheme()

        val f = File(path)
        if (!f.exists()) { fail("archivo no encontrado"); return }
        if (f.length() == 0L) { fail("archivo vacío"); return }
        val head = ByteArray(5)
        try { f.inputStream().use { it.read(head) } } catch (e: Exception) { fail("no se puede leer: ${e.javaClass.simpleName}"); return }
        if (String(head, Charsets.ISO_8859_1).startsWith("%PDF")) openPdf() else openEpub()
    }

    private fun fail(reason: String = "") {
        val msg = getString(R.string.book_error) + if (reason.isNotEmpty()) " ($reason)" else ""
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        finish()
    }

    // ------------------------------------------------------------------ interfaz común

    private fun chip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 15f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        tag = "chip"
        setPadding(dp(14), dp(8), dp(14), dp(8))
        isFocusable = true
        isClickable = true
        val normal = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(0x33FFFFFF) }
        val focused = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(0x66FFFFFF); setStroke(dp(3), Color.WHITE) }
        background = normal
        setOnFocusChangeListener { v, has -> v.background = if (has) focused else normal }
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(3), 0, dp(3), 0) }
    }

    private fun applyTheme() {
        val bg = if (night) 0xFF12121C.toInt() else 0xFFFAF6EE.toInt()
        window.decorView.setBackgroundColor(bg)
        content.setBackgroundColor(bg)
        val barBg = 0xFF1E1E2C.toInt()
        bar.setBackgroundColor(barBg)
        bottom.setBackgroundColor(barBg)
        info.setTextColor(Color.WHITE)
        pdfList?.let { l -> for (i in 0 until l.childCount) (l.getChildAt(i) as? ImageView)?.let { tintPage(it) } }
        pdfList?.adapter?.notifyDataSetChanged()
    }

    private fun tintPage(iv: ImageView) {
        iv.colorFilter = if (night) {
            ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f)))
        } else null
    }

    private fun toggleNight() {
        night = !night
        prefs.edit().putBoolean("night", night).apply()
        applyTheme()
        if (web != null) loadChapter(chapterIdx, null)
    }

    // ------------------------------------------------------------------ PDF

    private fun openPdf() {
        var r: PdfRenderer? = null
        var why = ""
        try {
            val p = ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
            pfd = p
            val x = PdfRenderer(p)
            if (x.pageCount > 0) r = x else { x.close(); why = "sin páginas" }
        } catch (e: Throwable) {
            why = "${e.javaClass.simpleName} ${e.message.orEmpty().take(50)}"
        }
        if (r == null) {
            try { pfd?.close() } catch (x: Exception) { }
            try {
                val p = ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
                pfd = p
                val doc = io.legere.pdfiumandroid.PdfiumCore(this).newDocument(p)
                pdfium = doc
                pdfPages = doc.getPageCount()
            } catch (e: Throwable) {
                try { pfd?.close() } catch (x: Exception) { }
                fail("PDF: $why / ${e.javaClass.simpleName} ${e.message.orEmpty().take(50)}"); return
            }
            if (pdfPages <= 0) { fail("PDF sin páginas"); return }
        } else {
            pdfPages = r.pageCount
        }
        renderer = r
        val list = RecyclerView(this)
        val lm = LinearLayoutManager(this)
        list.layoutManager = lm
        list.isFocusable = false
        list.setHasFixedSize(false)
        list.adapter = PageAdapter(pdfPages)
        pdfList = list
        val wrap = FrameLayout(this)
        pdfWrap = wrap
        val hsv = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; isFocusable = false }
        wrap.addView(list, FrameLayout.LayoutParams(pageWidth(), ViewGroup.LayoutParams.MATCH_PARENT))
        hsv.addView(wrap, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        content.addView(hsv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var pinch = 1f
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean { pinch = 1f; return true }
            override fun onScale(d: ScaleGestureDetector): Boolean { pinch *= d.scaleFactor; return true }
            override fun onScaleEnd(d: ScaleGestureDetector) { setZoom(pdfZoom * pinch) }
        })
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) { updatePdfInfo() }
        })
        bar.addView(chip("−") { setZoom(pdfZoom - 0.5f) })
        bar.addView(chip("+") { setZoom(pdfZoom + 0.5f) })
        bottom.addView(chip(getString(R.string.book_prev)) { prevAction() })
        nextBtn = chip(getString(R.string.book_next)) { nextAction() }.also { bottom.addView(it) }
        nextBtn?.post { nextBtn?.requestFocus() }
        val pos = prefs.getInt(key + "_pos", 0).coerceIn(0, pdfPages - 1)
        list.post { lm.scrollToPositionWithOffset(pos, 0); updatePdfInfo() }
        applyTheme()
    }

    private fun pageWidth() = (resources.displayMetrics.widthPixels * pdfZoom).toInt()

    private fun setZoom(z: Float) {
        val nz = (Math.round(z * 2f) / 2f).coerceIn(1f, 3f)
        if (nz == pdfZoom) return
        pdfZoom = nz
        cache.evictAll()
        pdfList?.layoutParams = FrameLayout.LayoutParams(pageWidth(), ViewGroup.LayoutParams.MATCH_PARENT)
        pdfList?.adapter?.notifyDataSetChanged()
    }

    private fun pdfScroll(dir: Float) {
        val l = pdfList ?: return
        l.smoothScrollBy(0, (l.height * 0.9f * dir).toInt())
    }

    private fun currentPage(): Int = ((pdfList?.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: 0).coerceAtLeast(0)

    private fun updatePdfInfo() {
        if (pdfPages == 0) return
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        info.text = "${currentPage() + 1} / $pdfPages" + (if (title.isNotEmpty()) "  ·  $title" else "")
    }

    private inner class PageVH(val iv: ImageView) : RecyclerView.ViewHolder(iv)

    /** Cambia el alto de la página SIN crear unos LayoutParams nuevos (RecyclerView guarda el ViewHolder dentro de los suyos). */
    private fun setPageHeight(iv: ImageView, height: Int) {
        val lp = iv.layoutParams
        if (lp == null) {
            iv.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)
        } else if (lp.height != height) {
            lp.height = height
            iv.layoutParams = lp
        }
    }

    private inner class PageAdapter(private val count: Int) : RecyclerView.Adapter<PageVH>() {
        override fun getItemCount() = count
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
            val iv = ImageView(this@BookReaderActivity)
            iv.scaleType = ImageView.ScaleType.FIT_XY
            iv.adjustViewBounds = false
            iv.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            return PageVH(iv)
        }

        override fun onBindViewHolder(h: PageVH, position: Int) {
            val w = pageWidth()
            val ratio = ratios[position] ?: ratios[0] ?: 1.414f
            setPageHeight(h.iv, (w * ratio).toInt() + dp(6))
            h.iv.setPadding(0, 0, 0, dp(6))
            tintPage(h.iv)
            h.iv.setTag(R.id.recyclerView, position)
            val cached = cache.get(position)
            if (cached != null) { h.iv.setImageBitmap(cached); return }
            h.iv.setImageDrawable(null)
            renderPool.execute {
                val r = renderer
                val pd = pdfium
                if (r == null && pd == null) return@execute
                var bmp: Bitmap? = null
                var ratioReal = 1f
                try {
                    synchronized(pdfLock) {
                        if (r != null) {
                            val page = r.openPage(position)
                            ratioReal = page.height.toFloat() / page.width.toFloat()
                            val bw = minOf(w, 2200)
                            val nb = Bitmap.createBitmap(bw, (bw * ratioReal).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                            nb.eraseColor(Color.WHITE)
                            page.render(nb, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            page.close()
                            bmp = nb
                        } else if (pd != null) {
                            val page = pd.openPage(position) ?: return@synchronized
                            ratioReal = page.getPageHeightPoint().toFloat() / page.getPageWidthPoint().toFloat()
                            val bw = minOf(w, 2200)
                            val bh = (bw * ratioReal).toInt().coerceAtLeast(1)
                            val nb = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                            nb.eraseColor(Color.WHITE)
                            page.renderPageBitmap(nb, 0, 0, bw, bh, false)
                            page.close()
                            bmp = nb
                        }
                    }
                } catch (e: Throwable) { return@execute }
                val done = bmp ?: return@execute
                cache.put(position, done)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val known = ratios[position]
                    ratios[position] = ratioReal
                    if (h.iv.getTag(R.id.recyclerView) == position) {
                        h.iv.setImageBitmap(done)
                        if (known == null || Math.abs(known - ratioReal) > 0.01f) {
                            setPageHeight(h.iv, (w * ratioReal).toInt() + dp(6))
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ EPUB

    private fun openEpub() {
        info.text = getString(R.string.tgacc_downloading)
        Thread {
            try {
                val dir = File(cacheDir, "epub/" + Integer.toHexString(key.hashCode()))
                if (!File(dir, ".ok").exists()) {
                    dir.deleteRecursively()
                    dir.mkdirs()
                    unzip(File(path), dir)
                    File(dir, ".ok").writeText("1")
                }
                val chs = parseEpub(dir)
                if (chs.isEmpty()) throw IllegalStateException("sin capítulos")
                runOnUiThread { if (!isFinishing && !isDestroyed) showEpub(chs) }
            } catch (e: Throwable) {
                runOnUiThread { if (!isFinishing && !isDestroyed) fail("EPUB: ${e.javaClass.simpleName} ${e.message.orEmpty().take(60)}") }
            }
        }.start()
    }

    private fun unzip(zip: File, dest: File) {
        val base = dest.canonicalPath + File.separator
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                val out = File(dest, e.name)
                if (out.canonicalPath.startsWith(base)) { // evita rutas con «..»
                    if (e.isDirectory) out.mkdirs()
                    else {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { zin.copyTo(it) }
                    }
                }
                zin.closeEntry()
                e = zin.nextEntry
            }
        }
    }

    private fun xml(f: File): org.w3c.dom.Document {
        val fac = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        fac.isNamespaceAware = false
        try { fac.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) } catch (e: Exception) { }
        val b = fac.newDocumentBuilder()
        b.setEntityResolver { _, _ -> org.xml.sax.InputSource(java.io.StringReader("")) }
        return f.inputStream().use { b.parse(it) }
    }

    private fun parseEpub(dir: File): List<Chapter> {
        val container = xml(File(dir, "META-INF/container.xml"))
        val opfRel = (container.getElementsByTagName("rootfile").item(0) as org.w3c.dom.Element).getAttribute("full-path")
        val opf = File(dir, android.net.Uri.decode(opfRel))
        val base = opf.parentFile ?: dir
        val doc = xml(opf)
        class Item(val href: String, val type: String, val props: String)
        val manifest = HashMap<String, Item>()
        val items = doc.getElementsByTagName("item")
        for (i in 0 until items.length) {
            val e = items.item(i) as org.w3c.dom.Element
            manifest[e.getAttribute("id")] = Item(e.getAttribute("href"), e.getAttribute("media-type"), e.getAttribute("properties"))
        }
        fun abs(href: String): String = File(base, android.net.Uri.decode(href.substringBefore('#'))).canonicalPath
        // Títulos del índice: toc.ncx (EPUB 2) o nav (EPUB 3).
        val titles = HashMap<String, String>()
        val ncx = manifest.values.firstOrNull { it.type == "application/x-dtbncx+xml" }
        if (ncx != null) {
            try {
                val nd = xml(File(abs(ncx.href)))
                val pts = nd.getElementsByTagName("navPoint")
                for (i in 0 until pts.length) {
                    val p = pts.item(i) as org.w3c.dom.Element
                    val label = p.getElementsByTagName("text").item(0)?.textContent?.trim().orEmpty()
                    val src = (p.getElementsByTagName("content").item(0) as? org.w3c.dom.Element)?.getAttribute("src").orEmpty()
                    if (label.isNotEmpty() && src.isNotEmpty()) titles.putIfAbsent(abs(src), label)
                }
            } catch (e: Exception) { }
        }
        val nav = manifest.values.firstOrNull { it.props.split(' ').contains("nav") }
        if (nav != null && titles.isEmpty()) {
            try {
                val navFile = File(abs(nav.href))
                val html = navFile.readText()
                val nb = navFile.parentFile ?: base
                Regex("""<a[^>]*href="([^"]+)"[^>]*>(.*?)</a>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).findAll(html).forEach { m ->
                    val label = m.groupValues[2].replace(Regex("<[^>]+>"), "").replace(Regex("\\s+"), " ").trim()
                    if (label.isNotEmpty()) titles.putIfAbsent(File(nb, android.net.Uri.decode(m.groupValues[1].substringBefore('#'))).canonicalPath, label)
                }
            } catch (e: Exception) { }
        }
        val out = ArrayList<Chapter>()
        val spine = doc.getElementsByTagName("itemref")
        for (i in 0 until spine.length) {
            val id = (spine.item(i) as org.w3c.dom.Element).getAttribute("idref")
            val item = manifest[id] ?: continue
            if (!(item.type.contains("html") || item.type.contains("xml"))) continue
            val p = abs(item.href)
            if (!File(p).exists()) continue
            out.add(Chapter(p, titles[p] ?: getString(R.string.book_chapter, out.size + 1)))
        }
        return out
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showEpub(chs: List<Chapter>) {
        chapters = chs
        val w = WebView(this)
        web = w
        w.isFocusable = false
        w.settings.javaScriptEnabled = true // solo para aplicar el estilo; la red está bloqueada (ver shouldInterceptRequest)
        w.settings.allowFileAccess = true
        w.settings.allowContentAccess = false
        w.settings.setSupportZoom(false)
        w.settings.textZoom = textZoom
        w.settings.useWideViewPort = true
        w.setBackgroundColor(Color.TRANSPARENT)
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                return if (request.url.scheme == "file") null
                else WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.url.scheme != "file") return true
                val target = request.url.path.orEmpty()
                val idx = chapters.indexOfFirst { it.path == target }
                if (idx >= 0) { loadChapter(idx, null); return true }
                return false
            }

            override fun onPageFinished(view: WebView, url: String?) { styleChapter(view) }
        }
        content.addView(w, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        bar.addView(chip("A−") { setTextZoom(textZoom - 10) })
        bar.addView(chip("A+") { setTextZoom(textZoom + 10) })
        bottom.addView(chip(getString(R.string.book_prev)) { prevAction() })
        bottom.addView(chip(getString(R.string.book_toc)) { showToc() })
        nextBtn = chip(getString(R.string.book_next)) { nextAction() }.also { bottom.addView(it) }
        nextBtn?.post { nextBtn?.requestFocus() }
        val start = prefs.getInt(key + "_ch", 0).coerceIn(0, chs.size - 1)
        loadChapter(start, prefs.getFloat(key + "_ratio", 0f))
    }

    private fun setTextZoom(z: Int) {
        textZoom = z.coerceIn(70, 220)
        prefs.edit().putInt("text_zoom", textZoom).apply()
        web?.settings?.textZoom = textZoom
    }

    private fun loadChapter(idx: Int, ratio: Float?) {
        val w = web ?: return
        chapterIdx = idx.coerceIn(0, chapters.size - 1)
        pendingRatio = ratio ?: 0f
        w.loadUrl("file://" + chapters[chapterIdx].path)
        info.text = "${chapterIdx + 1}/${chapters.size}  ·  ${chapters[chapterIdx].title}"
        prefs.edit().putInt(key + "_ch", chapterIdx).putFloat(key + "_ratio", pendingRatio).apply()
    }

    private fun styleChapter(w: WebView) {
        val css = "img,svg,video{max-width:100%!important;height:auto!important}" +
            "body{margin:0!important;padding:16px 18px!important;line-height:1.6!important;word-wrap:break-word!important}" +
            (if (night) "html,body{background:#12121C!important;color:#DEDEDE!important}*{background-color:transparent!important;color:inherit!important;border-color:#444!important}a{color:#8AB4F8!important}"
            else "html,body{background:#FAF6EE!important;color:#222!important}")
        val js = "(function(){try{var m=document.createElement('meta');m.name='viewport';m.content='width=device-width,initial-scale=1';" +
            "document.head.appendChild(m);var s=document.createElement('style');s.textContent=" + JSONObject.quote(css) + ";document.head.appendChild(s);" +
            "var r=" + pendingRatio + ";if(r>0){window.scrollTo(0,r*Math.max(0,document.documentElement.scrollHeight-window.innerHeight));}}catch(e){}})()"
        w.evaluateJavascript(js, null)
    }

    /** «Siguiente»: baja una pantalla y, al final del capítulo, pasa al siguiente (en PDF, baja una pantalla). */
    private fun nextAction() {
        val w = web
        if (w != null) { if (w.canScrollVertically(1)) w.pageDown(false) else nextChapter() } else pdfScroll(1f)
    }

    private fun prevAction() {
        val w = web
        if (w != null) { if (w.canScrollVertically(-1)) w.pageUp(false) else prevChapter() } else pdfScroll(-1f)
    }

    private fun scrollThird(dir: Int) {
        val w = web
        val l = pdfList
        if (w != null) w.scrollBy(0, dir * w.height / 3) else if (l != null) l.smoothScrollBy(0, dir * (l.height / 3))
    }

    private fun atTop(): Boolean {
        val w = web
        val l = pdfList
        return if (w != null) !w.canScrollVertically(-1) else (l != null && !l.canScrollVertically(-1))
    }

    private fun prevChapter() {
        if (chapterIdx > 0) loadChapter(chapterIdx - 1, null) else Toast.makeText(this, "⏮", Toast.LENGTH_SHORT).show()
    }

    private fun nextChapter() {
        if (chapterIdx < chapters.size - 1) loadChapter(chapterIdx + 1, null) else Toast.makeText(this, "⏭", Toast.LENGTH_SHORT).show()
    }

    private fun showToc() {
        AlertDialog.Builder(this)
            .setTitle(R.string.book_toc)
            .setItems(chapters.map { it.title }.toTypedArray()) { _, which -> loadChapter(which, null) }
            .show()
    }

    // ------------------------------------------------------------------ mando / teclas / gestos

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        scale?.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val f = currentFocus
        if (f != null && f.tag == "chip") {
            val inBottom = bottom.indexOfChild(f) >= 0
            when (keyCode) {
                // Con el foco en la barra de abajo, arriba/abajo siguen desplazando el texto (arriba del todo sube a la barra de arriba).
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (inBottom) scrollThird(1) else nextBtn?.requestFocus()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (inBottom) { if (atTop()) bar.getChildAt(0)?.requestFocus() else scrollThird(-1) }
                    return true
                }
                KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> { nextAction(); return true }
                KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { prevAction(); return true }
            }
            return super.onKeyDown(keyCode, event)
        }
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_SPACE -> { nextAction(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { prevAction(); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { scrollThird(1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (atTop()) bar.getChildAt(0)?.requestFocus() else scrollThird(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                nextBtn?.requestFocus()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------ ciclo de vida

    override fun onPause() {
        super.onPause()
        if (pdfPages > 0) prefs.edit().putInt(key + "_pos", currentPage()).apply()
        val w = web
        if (w != null) {
            val ch = chapterIdx
            w.evaluateJavascript("(function(){return window.scrollY/Math.max(1,document.documentElement.scrollHeight-window.innerHeight)})()") { r ->
                val v = r?.toFloatOrNull() ?: 0f
                prefs.edit().putInt(key + "_ch", ch).putFloat(key + "_ratio", v.coerceIn(0f, 1f)).apply()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        renderPool.shutdown()
        synchronized(pdfLock) {
            try { renderer?.close() } catch (e: Exception) { }
            try { pdfium?.close() } catch (e: Throwable) { }
            pdfium = null
            try { pfd?.close() } catch (e: Exception) { }
            renderer = null
        }
        web?.destroy()
        web = null
    }
}
