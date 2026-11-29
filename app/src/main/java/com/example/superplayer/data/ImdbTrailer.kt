package com.example.superplayer.data

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap

/**
 * Tráiler de IMDb (vídeo propio de IMDb, no de YouTube): se reproduce con ExoPlayer, así que vale también en TV.
 * No hay API oficial: se busca el «tt…» con el buscador de sugerencias y se pide la URL a su GraphQL. Todo es best-effort.
 */
object ImdbTrailer {
    private val cache = ConcurrentHashMap<String, String>()

    private fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9]+"), " ").trim()

    private fun get(url: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 8_000; c.readTimeout = 8_000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36")
            c.setRequestProperty("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
            if (c.responseCode !in 200..299) null else c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    private fun post(url: String, json: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 8_000; c.readTimeout = 10_000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36")
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(json.toByteArray()) }
            if (c.responseCode !in 200..299) null else c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    private fun findId(titles: List<String>, year: String?): String? {
        for (t in titles.filter { it.isNotBlank() }.distinct()) {
            val n = norm(t)
            if (n.isEmpty()) continue
            val q = URLEncoder.encode(t.trim().lowercase(), "UTF-8").replace("+", "%20")
            val body = get("https://v2.sg.media-imdb.com/suggestion/${n.first()}/$q.json") ?: continue
            val arr = JSONObject(body).optJSONArray("d") ?: continue
            var fallback: String? = null
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (!id.startsWith("tt")) continue
                val kind = o.optString("qid")
                if (kind.isNotEmpty() && kind !in setOf("movie", "tvSeries", "tvMiniSeries", "tvMovie", "video")) continue
                val ok = norm(o.optString("l")) == n
                val yOk = year.isNullOrBlank() || o.optInt("y").toString() == year
                if (ok && yOk) return id
                if (ok && fallback == null) fallback = id
            }
            if (fallback != null) return fallback
        }
        return null
    }

    @Volatile var lastError: String = ""

    private val RE_VI = Regex("""/video/(vi\d{5,12})""")
    private val RE_MP4 = Regex("""https:(?:\\?/){2}imdb-video\.media-imdb\.com(?:\\?/)[^"'\s<>]*?\.mp4[^"'\s<>]*""")
    private val RE_VI_ANY = Regex("""(?:/video/|")(vi\d{6,12})(?=[/"?\\])""")
    private val RE_TT = Regex("""/title/(tt\d{6,10})""")

    private fun unescape(u: String) = u.replace("\\u0026", "&").replace("\\/", "/").replace("&amp;", "&")

    private fun findIdByPage(title: String): String? {
        val body = get("https://www.imdb.com/es-es/find/?q=" + URLEncoder.encode(title, "UTF-8") + "&s=tt&ttype=ft") ?: return null
        return RE_TT.find(body)?.groupValues?.get(1)
    }

    /** Página de la ficha -> identificadores vi… (enlaces o datos incrustados); página del vídeo -> URL .mp4 firmada. */
    private fun viaPages(id: String): String? {
        val main = get("https://www.imdb.com/title/$id/") ?: get("https://www.imdb.com/es-es/title/$id/")
            ?: run { lastError = "ficha IMDb no accesible"; return null }
        val vis = RE_VI_ANY.findAll(main).map { it.groupValues[1] }.distinct().take(4).toList()
        if (vis.isEmpty()) { lastError = "sin vídeo en la ficha de IMDb v2 ($id, ${main.length / 1000} kB, " + (if (main.contains("primaryVideos")) "con" else "sin") + " primaryVideos)"; return null }
        for (vi in vis) {
            val vpage = try { get("https://www.imdb.com/video/$vi/") ?: get("https://www.imdb.com/es-es/video/$vi/") } catch (e: Exception) { null } ?: continue
            val m = RE_MP4.find(vpage) ?: continue
            return unescape(m.value)
        }
        lastError = "sin .mp4 en la página del vídeo"
        return null
    }

    private fun viaGraphql(id: String): String? {
        val q = "{ title(id: \"$id\") { primaryVideos(first: 5) { edges { node { playbackURLs { mimeType url } } } } } }"
        val body = post("https://api.graphql.imdb.com/", JSONObject().put("query", q).toString()) ?: return null
        val edges = JSONObject(body).optJSONObject("data")?.optJSONObject("title")
            ?.optJSONObject("primaryVideos")?.optJSONArray("edges") ?: return null
        var hls: String? = null
        for (i in 0 until edges.length()) {
            val urls = edges.optJSONObject(i)?.optJSONObject("node")?.optJSONArray("playbackURLs") ?: continue
            for (j in 0 until urls.length()) {
                val u = urls.optJSONObject(j) ?: continue
                val link = u.optString("url").ifEmpty { null } ?: continue
                if (link.contains(".mp4", true)) return link
                if (hls == null && link.contains(".m3u8", true)) hls = link
            }
        }
        return hls
    }

    /** URL directa (mp4 o HLS) del tráiler, o null (el motivo queda en [lastError]). Llamar fuera del hilo principal. */
    fun resolve(titles: List<String>, year: String?): String? {
        lastError = ""
        val ck = norm(titles.firstOrNull().orEmpty()) + "|" + year
        cache[ck]?.let { return it }
        return try {
            val id = (try { findId(titles, year) } catch (e: Exception) { null })
                ?: (try { titles.firstOrNull { it.isNotBlank() }?.let { findIdByPage(it) } } catch (e: Exception) { null })
                ?: run { lastError = "película no encontrada en IMDb"; return null }
            val url = (try { viaPages(id) } catch (e: Exception) { lastError = "página: " + e.javaClass.simpleName; null })
                ?: (try { viaGraphql(id) } catch (e: Exception) { null })
            if (url != null) { cache[ck] = url; lastError = "" } else if (lastError.isEmpty()) lastError = "sin tráiler en IMDb"
            url
        } catch (e: Exception) { lastError = e.javaClass.simpleName; null }
    }

    /**
     * IMDb solo sirve la página a un navegador de verdad: se carga en un WebView oculto (nunca se muestra), se coge el primer vídeo de la ficha
     * y se lee la URL .mp4 (de la propia petición o del elemento <video>). Luego la reproduce ExoPlayer. [cb] se llama en el hilo principal.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun resolveWeb(ctx: Context, titles: List<String>, year: String?, cb: (String?) -> Unit) {
        lastError = ""
        val main = Handler(Looper.getMainLooper())
        val ck = norm(titles.firstOrNull().orEmpty()) + "|" + year
        cache[ck]?.let { u -> main.post { cb(u) }; return }
        Thread {
            val id = (try { findId(titles, year) } catch (e: Exception) { null })
                ?: (try { titles.firstOrNull { it.isNotBlank() }?.let { findIdByPage(it) } } catch (e: Exception) { null })
            if (id == null) { lastError = "película no encontrada en IMDb"; main.post { cb(null) }; return@Thread }
            main.post {
                val wv = try { WebView(ctx) } catch (e: Throwable) { lastError = "sin WebView"; cb(null); return@post }
                var done = false
                var dbg = ""
                var stage = 0 // 0 = ficha, 1 = página del vídeo
                fun finish(url: String?) {
                    if (done) return
                    done = true
                    main.removeCallbacksAndMessages(null)
                    if (url != null) { cache[ck] = url; lastError = "" }
                    else if (lastError.isEmpty()) lastError = "sin tráiler en IMDb (fase ${stage + 1})"
                    try { wv.stopLoading(); wv.destroy() } catch (e: Exception) { }
                    cb(url)
                }
                wv.measure(android.view.View.MeasureSpec.makeMeasureSpec(1280, android.view.View.MeasureSpec.EXACTLY), android.view.View.MeasureSpec.makeMeasureSpec(720, android.view.View.MeasureSpec.EXACTLY))
                wv.layout(0, 0, 1280, 720)
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.mediaPlaybackRequiresUserGesture = false
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val u = request.url.toString()
                        if (u.contains("imdb-video.media-imdb.com") && u.contains(".mp4")) main.post { finish(u) }
                        return null
                    }
                }
                fun clean(r: String?): String {
                    val t = (r ?: "").trim()
                    if (t == "null" || t.length < 3) return ""
                    return t.trim('"').replace("\\u0026", "&").replace("\\/", "/")
                }
                val poll = object : Runnable {
                    override fun run() {
                        if (done) return
                        if (stage == 0) {
                            wv.evaluateJavascript("(function(){var a=document.querySelector('a[href*=\"/video/vi\"]');return a?a.href:''})()") { r ->
                                val href = clean(r)
                                if (!done && stage == 0 && href.startsWith("http")) { stage = 1; wv.loadUrl(href) }
                            }
                        } else {
                            wv.evaluateJavascript("(function(){try{var b=document.querySelector('.jw-icon-display,.jw-display-icon-container,button.jw-icon-playback,[aria-label*=\\"Reproducir\\"],[aria-label*=\\"Play\\"]');if(b)b.click();}catch(e){}var v=document.querySelector('video');if(!v)return '#novideo';try{v.muted=true;var p=v.play();if(p&&p.catch)p.catch(function(){});}catch(e){}var s=v.currentSrc||v.src;return s?s:'#nosrc'})()") { r ->
                                val src = clean(r)
                                dbg = if (src.startsWith("#")) src else "con src"
                                if (!done && src.startsWith("http") && src.contains(".mp4")) finish(src)
                            }
                        }
                        main.postDelayed(this, 700)
                    }
                }
                main.postDelayed(poll, 1500)
                main.postDelayed({ if (!done) { lastError = "tiempo agotado en IMDb (fase ${stage + 1} $dbg)"; finish(null) } }, 25_000)
                wv.loadUrl("https://www.imdb.com/es-es/title/$id/")
            }
        }.start()
    }
}
