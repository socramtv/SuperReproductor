package com.example.superplayer.data

import java.io.BufferedInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser

/**
 * EPG (guía de programación) a partir de la URL que trae la propia lista
 * (ver el comentario de EPG en model/Playlist.kt para los campos
 * aceptados). Se descarga y parsea una sola vez por URL, en memoria,
 * mientras dure el proceso de la app, y expone "qué programa toca ahora"
 * por tvg-id.
 *
 * Se admiten dos formatos, detectados solos mirando el contenido ya
 * descomprimido (no la URL ni las cabeceras HTTP):
 * - XMLTV estándar (<programme channel="..." start="..." stop="..."><title>).
 * - JSON propio de listas públicas tipo tdtchannels.com: un array raíz de
 *   objetos { "name": "<id, coincide con epg_id/tvgId del canal>",
 *   "events": [ { "hi": <inicio unix en segundos>, "hf": <fin unix en
 *   segundos>, "t": "<título>" } ] }.
 * Ambos, además, pueden venir comprimidos en gzip (.gz): también se
 * detecta solo, por los propios bytes.
 *
 * No hace falta que la lista traiga EPG: si no hay URL, o si falla la
 * descarga/parseo (formato inesperado, servidor caído...), la app sigue
 * funcionando exactamente igual, solo sin ese dato extra — los errores se
 * ignoran a propósito en vez de interrumpir nada.
 */
object EpgRepository {

    private data class Programme(
        val startMillis: Long,
        val stopMillis: Long,
        val title: String,
        val iconUrl: String? = null,
        val details: Details? = null
    )

    /**
     * Datos extra de un programa del XMLTV (todos opcionales): subtítulo, sinopsis (recortada para no
     * gastar memoria), categorías, año, clasificación por edades, valoración (0–5 estrellas),
     * país, episodio ("T1 E2") y reparto.
     */
    data class Details(
        val subTitle: String? = null,
        val desc: String? = null,
        val category: String? = null,
        val year: String? = null,
        val rating: String? = null,
        val stars: Int? = null,
        val country: String? = null,
        val episode: String? = null,
        val cast: String? = null
    )

    @Volatile private var loadedUrl: String? = null
    @Volatile private var loadedAt = 0L
    @Volatile private var loading = false
    @Volatile private var loadingUrl: String? = null
    @Volatile private var pendingUrl: String? = null
    private val loadedCallbacks = ArrayList<() -> Unit>()
    @Volatile private var byChannel: Map<String, List<Programme>> = emptyMap()

    /** Una guía descargada no se vuelve a bajar hasta pasadas 8 horas (en memoria y en el archivo de caché). */
    private const val MAX_AGE_MS = 8L * 3_600_000L
    private var cacheDir: java.io.File? = null
    /** Guías procesadas que se guardan en memoria a la vez (una por dirección): así cambiar entre listas no obliga a procesarlas otra vez. */
    private const val MEM_ENTRIES = 12
    private const val SOFT_ENTRIES = 30
    private val memCache = LinkedHashMap<String, Pair<Long, Map<String, List<Programme>>>>()

    /** Avance de la carga de la guía: [fraction] de 0 a 1 (-1 = no se sabe), [etaSec] segundos que quedan (-1 = no se sabe), [downloading] true al descargar y false al procesar. */
    data class Progress(val fraction: Float, val etaSec: Int, val downloading: Boolean)

    @Volatile private var currentProgress: Progress? = null
    private val progressListeners = java.util.concurrent.CopyOnWriteArrayList<(Progress?) -> Unit>()

    fun addProgressListener(l: (Progress?) -> Unit) {
        progressListeners.add(l)
        l(currentProgress)
    }

    fun removeProgressListener(l: (Progress?) -> Unit) { progressListeners.remove(l) }

    private fun publish(p: Progress?) {
        currentProgress = p
        for (l in progressListeners) try { l(p) } catch (e: Exception) { }
    }

    /** Separa una o varias URLs de guía (por saltos de línea o por comas seguidas de http/https). */
    fun splitUrls(raw: String): List<String> =
        raw.split(Regex("""[\r\n]+|,\s*(?=https?://)""")).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /**
     * Lanza la descarga/parseo en un hilo aparte si `epgUrl` no es nulo/vacío. Si esa guía ya se cargó hace
     * menos de 8 horas (en memoria o en el archivo de caché) no se vuelve a descargar: se puede llamar cada
     * vez que se cambia de lista sin problema. Mientras carga, [addProgressListener] avisa del avance.
     */
    fun load(epgUrl: String?, ctx: android.content.Context? = null, onLoaded: (() -> Unit)? = null) {
        val url = epgUrl?.trim()
        if (url == null || url.isEmpty()) return
        if (ctx != null && cacheDir == null) {
            try { cacheDir = java.io.File(ctx.applicationContext.cacheDir, "epg").also { it.mkdirs() } } catch (e: Exception) { }
        }
        // Ya cargada y reciente: [onLoaded] se llama enseguida (en un hilo aparte).
        if (url == loadedUrl && System.currentTimeMillis() - loadedAt < MAX_AGE_MS) {
            if (onLoaded != null) Thread { onLoaded() }.start()
            return
        }
        // Todas las guías de esta lista ya están procesadas en memoria: se usan al instante, sin hilo ni barra.
        if (!loading) {
            val urls = splitUrls(url)
            val parts = urls.map { memGet(it) }
            if (urls.isNotEmpty() && parts.all { it != null }) {
                val merged = LinkedHashMap<String, List<Programme>>()
                for (m in parts) for ((k, v) in m!!) merged.putIfAbsent(k, v)
                byChannel = merged
                loadedUrl = url
                loadedAt = System.currentTimeMillis()
                if (onLoaded != null) Thread { onLoaded() }.start()
                return
            }
        }
        if (onLoaded != null) synchronized(loadedCallbacks) { loadedCallbacks.add(onLoaded) }
        synchronized(this) {
            if (loading) {
                if (url != loadingUrl) pendingUrl = url // se carga al acabar la de ahora
                return
            }
            loading = true
            loadingUrl = url
        }
        startLoad(url)
    }

    /** Las últimas [MEM_ENTRIES] guías van en memoria "firme"; las más viejas (hasta [SOFT_ENTRIES]) se guardan con referencia blanda: solo las suelta el sistema si le falta memoria. */
    private val softCache = LinkedHashMap<String, Pair<Long, java.lang.ref.SoftReference<Map<String, List<Programme>>>>>()

    private fun memGet(u: String): Map<String, List<Programme>>? = synchronized(memCache) {
        val e = memCache[u]
        if (e != null) {
            if (System.currentTimeMillis() - e.first >= MAX_AGE_MS) { memCache.remove(u); return null }
            return e.second
        }
        val s = softCache[u] ?: return null
        val m = s.second.get()
        if (m == null || System.currentTimeMillis() - s.first >= MAX_AGE_MS) { softCache.remove(u); return null }
        return m
    }

    private fun memPut(u: String, m: Map<String, List<Programme>>) = synchronized(memCache) {
        softCache.remove(u)
        memCache.remove(u)
        memCache[u] = System.currentTimeMillis() to m
        while (memCache.size > MEM_ENTRIES) {
            val k = memCache.keys.first()
            val old = memCache.remove(k)
            if (old != null) softCache[k] = old.first to java.lang.ref.SoftReference(old.second)
        }
        while (softCache.size > SOFT_ENTRIES) softCache.remove(softCache.keys.first())
    }

    private fun startLoad(url: String) {
        Thread {
            // Prioridad baja: que analizar la guía no frene la pantalla mientras se abre la app.
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) } catch (e: Exception) { }
            try {
                // Varias guías (separadas por saltos de línea o comas): se descargan todas y se juntan por canal;
                // si un canal sale en varias se queda con la primera que lo trae. Las que fallen se ignoran.
                val merged = LinkedHashMap<String, List<Programme>>()
                var failures = 0
                val urls = splitUrls(url)
                val t0 = System.currentTimeMillis()
                for ((i, u) in urls.withIndex()) {
                    try { for ((k, v) in obtain(u, i, urls.size, t0)) merged.putIfAbsent(k, v) } catch (e: Exception) { failures++ }
                }
                if (urls.isEmpty() || failures == urls.size) throw java.io.IOException("sin guía")
                val parsed: Map<String, List<Programme>> = merged
                byChannel = parsed
                loadedUrl = url
                loadedAt = System.currentTimeMillis()
                publish(null)
                if (pendingUrl == null) {
                    val callbacks = synchronized(loadedCallbacks) {
                        val copy = ArrayList(loadedCallbacks)
                        loadedCallbacks.clear()
                        copy
                    }
                    for (callback in callbacks) {
                        try { callback() } catch (e: Exception) { }
                    }
                }
            } catch (e: Exception) {
                // Sin EPG para esta URL; el resto de la app sigue igual.
                publish(null)
            } finally {
                val next: String?
                synchronized(this) {
                    next = pendingUrl
                    pendingUrl = null
                    loading = false
                    loadingUrl = null
                }
                if (next != null && !(next == loadedUrl && System.currentTimeMillis() - loadedAt < MAX_AGE_MS)) load(next)
                else if (next != null) {
                    val callbacks = synchronized(loadedCallbacks) { val c = ArrayList(loadedCallbacks); loadedCallbacks.clear(); c }
                    for (callback in callbacks) try { callback() } catch (e: Exception) { }
                }
            }
        }.start()
    }

    /** Título del programa que está en emisión ahora mismo para ese tvg-id, o null si no hay dato. */
    fun currentTitle(tvgId: String?, nowMillis: Long = System.currentTimeMillis()): String? {
        if (tvgId.isNullOrBlank()) return null
        val list = byChannel[tvgId] ?: return null
        for (p in list) {
            if (nowMillis >= p.startMillis && nowMillis < p.stopMillis) return p.title
        }
        return null
    }

    /**
     * Un tramo de programación ya resuelto para pintar en pantalla (título +
     * horario). [iconUrl] es el póster del programa si el XMLTV trae un
     * <icon src="..."> para ese <programme> (ver parseXmlTv); null si no
     * trae, o si la guía viene en el otro formato admitido (JSON de listas
     * tipo tdtchannels.com, que no documenta nada de icono por programa).
     */
    data class EpgEntry(
        val title: String,
        val startMillis: Long,
        val stopMillis: Long,
        val iconUrl: String? = null,
        val details: Details? = null
    )

    /** "Ahora", "Después" y "Esta noche" de un canal, para la lista de canales (ver [schedule]). */
    data class EpgSchedule(val now: EpgEntry?, val next: EpgEntry?, val tonight: EpgEntry?)

    /**
     * "Ahora" (en emisión en este instante), "Después" (el siguiente que
     * empieza tras "ahora" en la guía) y "Esta noche" (el que cubre las
     * 22:00 del día de emisión actual, o si no hay ninguno exactamente a esa
     * hora, el primero que empiece entre las 22:00 y las 04:00 siguientes)
     * para ese tvg-id. Cualquiera de los tres puede salir a null si no hay
     * dato; "esta noche" además se omite (null) si resulta ser el mismo
     * programa que "ahora" o que "después", para no repetir la misma línea
     * dos veces.
     *
     * "Día de emisión" (para "esta noche"): igual que en las guías de TV de
     * toda la vida, se cuenta de las 06:00 a las 06:00 del día siguiente, así
     * que entre las 00:00 y las 05:59 "esta noche" sigue siendo la noche de
     * ayer, no una todavía por empezar hoy.
     */
    fun schedule(tvgId: String?, nowMillis: Long = System.currentTimeMillis()): EpgSchedule {
        if (tvgId.isNullOrBlank()) return EpgSchedule(null, null, null)
        val list = byChannel[tvgId] ?: return EpgSchedule(null, null, null)

        var now: Programme? = null
        var next: Programme? = null
        for (p in list) {
            if (nowMillis >= p.startMillis && nowMillis < p.stopMillis) {
                now = p
            } else if (p.startMillis > nowMillis && next == null) {
                next = p
            }
        }

        val anchor = tonightAnchorMillis(nowMillis)
        var tonight = list.firstOrNull { anchor >= it.startMillis && anchor < it.stopMillis }
            ?: list.firstOrNull { it.startMillis in anchor..(anchor + 6 * 3_600_000L) }
        if (tonight == now || tonight == next) tonight = null

        return EpgSchedule(now?.toEntry(), next?.toEntry(), tonight?.toEntry())
    }

    /** "2021 | [16] | ★★★★☆" con lo que haya (año, edad, valoración); vacío si no hay nada. */
    fun metaLine(d: Details?): String {
        if (d == null) return ""
        val parts = ArrayList<String>()
        d.year?.let { parts.add(it) }
        d.rating?.let { parts.add("[$it]") }
        d.stars?.let { parts.add("★".repeat(it) + "☆".repeat(5 - it)) }
        return parts.joinToString(" | ")
    }

    /** Título con episodio y subtítulo si los hay: "Serie · T1 E2 · Subtítulo". */
    fun fullTitle(e: EpgEntry): String {
        val d = e.details ?: return e.title
        val extra = listOfNotNull(d.episode, d.subTitle?.takeIf { !it.equals(e.title, ignoreCase = true) })
        return if (extra.isEmpty()) e.title else e.title + " · " + extra.joinToString(" · ")
    }

    /** "17:30–18:00" en la hora local del dispositivo. */
    fun formatRange(entry: EpgEntry): String {
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        return "${fmt.format(Date(entry.startMillis))}–${fmt.format(Date(entry.stopMillis))}"
    }

    /** true si hay al menos un tramo de guía cargado para ese tvg-id (para decidir si ese canal pinta algo en la vista de parrilla, ver EpgGridActivity). */
    fun hasData(tvgId: String?): Boolean = !tvgId.isNullOrBlank() && byChannel.containsKey(tvgId)

    /**
     * Todos los tramos de ese canal que se solapan con [fromMillis,
     * toMillis), en orden y recortados exactamente a ese rango (un programa
     * que ya había empezado antes de [fromMillis], o que sigue después de
     * [toMillis], aparece con su horario recortado a los bordes de la
     * ventana). Para la vista de parrilla (ver EpgGridActivity), que pide un
     * tramo de horas concreto en vez de solo "ahora/después/esta noche".
     */
    fun entriesInRange(tvgId: String?, fromMillis: Long, toMillis: Long): List<EpgEntry> {
        if (tvgId.isNullOrBlank()) return emptyList()
        val list = byChannel[tvgId] ?: return emptyList()
        return list.filter { it.stopMillis > fromMillis && it.startMillis < toMillis }
            .map {
                EpgEntry(
                    title = it.title,
                    startMillis = it.startMillis.coerceAtLeast(fromMillis),
                    stopMillis = it.stopMillis.coerceAtMost(toMillis),
                    iconUrl = it.iconUrl,
                    details = it.details
                )
            }
    }

    /**
     * TODA la guía ya descargada de ese canal, sin recortar a ninguna franja
     * de horas (a diferencia de [entriesInRange]). Para el buscador de la
     * vista de parrilla (ver EpgGridMath.matchesSearch): necesita poder
     * encontrar una coincidencia aunque esté fuera de la franja de 3 horas
     * visible en ese momento, para que el canal siga apareciendo en la
     * búsqueda (y el usuario sepa que tiene que mover la franja para verla).
     */
    fun allEntries(tvgId: String?): List<EpgEntry> {
        if (tvgId.isNullOrBlank()) return emptyList()
        val list = byChannel[tvgId] ?: return emptyList()
        return list.map { it.toEntry() }
    }

    /**
     * Primer inicio y último fin de TODA la guía ya cargada (de cualquier
     * canal), o null si todavía no hay ninguna. Sirve para acotar por dónde
     * se puede navegar en la vista de parrilla, para no dejar avanzar/
     * retroceder a un hueco de tiempo que ya se sabe que no tiene datos.
     */
    fun dataRange(): Pair<Long, Long>? {
        var min = Long.MAX_VALUE
        var max = Long.MIN_VALUE
        for (list in byChannel.values) {
            for (p in list) {
                if (p.startMillis < min) min = p.startMillis
                if (p.stopMillis > max) max = p.stopMillis
            }
        }
        return if (min <= max) min to max else null
    }

    private fun Programme.toEntry() = EpgEntry(title, startMillis, stopMillis, iconUrl, details)

    /** Instante "22:00 de hoy", entendiendo "hoy" como día de emisión (ver [schedule]). */
    private fun tonightAnchorMillis(nowMillis: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = nowMillis
        if (cal.get(Calendar.HOUR_OF_DAY) < 6) {
            cal.add(Calendar.DAY_OF_YEAR, -1)
        }
        cal.set(Calendar.HOUR_OF_DAY, 22)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** Cuenta los bytes leídos del archivo para saber cuánto falta por procesar. */
    private class CountingStream(input: InputStream, val onBytes: (Long) -> Unit) : java.io.FilterInputStream(input) {
        var count = 0L
        override fun read(): Int { val r = super.read(); if (r >= 0) { count++; tick() }; return r }
        override fun read(b: ByteArray, off: Int, len: Int): Int { val r = super.read(b, off, len); if (r > 0) { count += r; tick() }; return r }
        private var last = 0L
        private fun tick() { val n = System.nanoTime(); if (n - last > 250_000_000L) { last = n; onBytes(count) } }
    }

    /** Avance total: la guía [idx] de [n] va por [f] (0–1); el tiempo que queda se estima con lo que se lleva. */
    private fun report(f: Float, idx: Int, n: Int, t0: Long, downloading: Boolean) {
        val total = ((idx + f.coerceIn(0f, 1f)) / n).coerceIn(0f, 1f)
        val elapsed = (System.currentTimeMillis() - t0) / 1000.0
        val eta = if (total > 0.04f && elapsed > 1.0) ((elapsed / total) * (1 - total)).toInt().coerceAtLeast(1) else -1
        publish(Progress(total, eta, downloading))
    }

    /** Guía ya procesada de una URL: de la memoria, del archivo de caché (menos de 8 h) o descargándola. */
    private fun obtain(u: String, idx: Int, n: Int, t0: Long): Map<String, List<Programme>> {
        memGet(u)?.let { return it }
        val dir = cacheDir
        val file = if (dir != null) java.io.File(dir, "epg_" + Integer.toHexString(u.hashCode()) + ".bin")
                   else java.io.File.createTempFile("epg", ".tmp")
        val fresh = dir != null && file.exists() && file.length() > 0 && System.currentTimeMillis() - file.lastModified() < MAX_AGE_MS
        try {
            if (!fresh) download(u, file, idx, n, t0)
            val parsed = try { parseFile(file, idx, n, t0, if (fresh) 0f else DOWNLOAD_SHARE) } catch (e: Exception) { file.delete(); throw e }
            memPut(u, parsed)
            return parsed
        } finally {
            if (dir == null) file.delete()
        }
    }

    private fun download(urlString: String, dest: java.io.File, idx: Int, n: Int, t0: Long) {
        val connection = URL(urlString).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        val tmp = java.io.File(dest.path + ".part")
        try {
            connection.connect()
            val len = connection.contentLengthLong
            report(0f, idx, n, t0, true)
            if (len <= 0) publish(Progress(-1f, -1, true))
            var done = 0L
            var last = 0L
            connection.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val r = input.read(buf)
                        if (r < 0) break
                        out.write(buf, 0, r)
                        done += r
                        val now = System.nanoTime()
                        if (len > 0 && now - last > 250_000_000L) {
                            last = now
                            report((done.toFloat() / len).coerceAtMost(0.99f) * DOWNLOAD_SHARE, idx, n, t0, true)
                        }
                    }
                }
            }
            if (tmp.length() == 0L) throw java.io.IOException("vacía")
            dest.delete()
            if (!tmp.renameTo(dest)) throw java.io.IOException("no se pudo guardar")
        } finally {
            tmp.delete()
            connection.disconnect()
        }
    }

    /** Parte del trabajo de una guía que se le asigna a la descarga (el resto es procesarla). */
    private const val DOWNLOAD_SHARE = 0.5f

    private fun parseFile(file: java.io.File, idx: Int, n: Int, t0: Long, base: Float): Map<String, List<Programme>> {
        val size = file.length().coerceAtLeast(1L)
        val counter = CountingStream(java.io.FileInputStream(file)) { bytes ->
            report(base + (bytes.toFloat() / size).coerceAtMost(1f) * (1f - base), idx, n, t0, false)
        }
        BufferedInputStream(counter).use { raw ->
            // Muchos proveedores de EPG sirven un .xml.gz (o .json.gz) directo
            // sin avisar bien por cabeceras HTTP; se detecta por los propios
            // bytes (firma gzip 0x1f 0x8b), no por la URL ni por Content-Encoding.
            raw.mark(2)
            val b0 = raw.read()
            val b1 = raw.read()
            raw.reset()
            val isGzip = b0 == 0x1f && (b1 and 0xff) == 0x8b
            val decoded: InputStream = if (isGzip) GZIPInputStream(raw) else raw
            val buffered = if (decoded is BufferedInputStream) decoded else BufferedInputStream(decoded)
            return if (looksLikeJson(buffered)) parseJsonEpg(buffered) else parseXmlTv(buffered)
        }
    }

    /** Mira (sin consumirlos) los primeros bytes para distinguir JSON de XML. */
    private fun looksLikeJson(input: BufferedInputStream): Boolean {
        input.mark(128)
        try {
            for (i in 0 until 128) {
                val b = input.read()
                if (b == -1) return false
                val c = b.toChar()
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') continue
                return c == '{' || c == '['
            }
            return false
        } finally {
            input.reset()
        }
    }

    /** Parseo en streaming (XmlPullParser): no carga el XML entero en memoria, solo lo que nos interesa. */
    private fun parseXmlTv(input: InputStream): Map<String, List<Programme>> {
        val result = LinkedHashMap<String, MutableList<Programme>>()

        val parser: XmlPullParser = android.util.Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, null)

        var inProgramme = false
        var inTitle = false
        var channel: String? = null
        var start = -1L
        var stop = -1L
        var title: String? = null
        var iconUrl: String? = null
        // Datos extra (ver [Details]).
        var cap: String? = null
        var inRating = false
        var inStar = false
        var epSystem: String? = null
        var subTitle: String? = null
        var desc: String? = null
        val cats = ArrayList<String>()
        var year: String? = null
        var rating: String? = null
        var stars: Int? = null
        var country: String? = null
        var episode: String? = null
        val actors = ArrayList<String>()

        // Los datos extra (sinopsis, reparto…) solo se guardan de los programas cercanos en el tiempo:
        // guardarlos de TODA la guía gastaba mucha memoria y ralentizaba la app al arrancar.
        val detailsFrom = System.currentTimeMillis() - 3 * 3_600_000L
        val detailsTo = System.currentTimeMillis() + 30 * 3_600_000L

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "programme" -> {
                        inProgramme = true
                        channel = parser.getAttributeValue(null, "channel")
                        start = parseXmlTvDate(parser.getAttributeValue(null, "start"))
                        stop = parseXmlTvDate(parser.getAttributeValue(null, "stop"))
                        title = null
                        iconUrl = null
                        cap = null; inRating = false; inStar = false; epSystem = null
                        subTitle = null; desc = null; cats.clear(); year = null; rating = null
                        stars = null; country = null; episode = null; actors.clear()
                    }
                    "title" -> if (inProgramme) inTitle = true
                    "sub-title" -> if (inProgramme && subTitle == null) cap = "sub"
                    "desc" -> if (inProgramme && desc == null) cap = "desc"
                    "category" -> if (inProgramme && cats.size < 3) cap = "cat"
                    "date" -> if (inProgramme && year == null) cap = "date"
                    "country" -> if (inProgramme && country == null) cap = "country"
                    "actor" -> if (inProgramme && actors.size < 4) cap = "actor"
                    "rating" -> if (inProgramme) inRating = true
                    "star-rating" -> if (inProgramme) inStar = true
                    "value" -> if (inProgramme) {
                        if (inRating && rating == null) cap = "rating" else if (inStar && stars == null) cap = "star"
                    }
                    "episode-num" -> if (inProgramme && episode == null) {
                        epSystem = parser.getAttributeValue(null, "system")
                        cap = "ep"
                    }
                    // <icon src="..."/> va suelta (sin texto dentro, solo el
                    // atributo): a diferencia de <title>, no hace falta
                    // mirar su cierre ni su TEXT, con el START_TAG ya está
                    // todo lo que trae. Si un programa trajera más de una
                    // (no debería), se queda con la primera.
                    "icon" -> if (inProgramme && iconUrl == null && !inRating && !inStar) {
                        iconUrl = parser.getAttributeValue(null, "src")?.trim()?.takeIf { it.isNotBlank() }
                    }
                }
                XmlPullParser.TEXT -> if (inProgramme) {
                    val text = parser.text?.trim()
                    if (!text.isNullOrBlank()) {
                        if (inTitle && title == null) {
                            title = EpgFormat.strip(text)
                        } else when (cap) {
                            // Las etiquetas de formato ([COLOR…], [B]…) se quitan de todo menos de la sinopsis,
                            // que las conserva para pintarlas con color (ver EpgFormat).
                            "sub" -> subTitle = EpgFormat.strip(text).take(120)
                            "desc" -> desc = text.take(700)
                            "cat" -> cats.add(EpgFormat.strip(text).take(40).intern())
                            "date" -> year = RE_YEAR.find(text)?.value
                            "country" -> country = EpgFormat.strip(text).take(40).intern()
                            "actor" -> actors.add(EpgFormat.strip(text).take(40))
                            "rating" -> rating = EpgFormat.strip(text).take(12).intern()
                            "star" -> stars = parseStars(text)
                            "ep" -> episode = parseEpisodeNum(text, epSystem)
                        }
                    }
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "title" -> inTitle = false
                    "sub-title", "desc", "category", "date", "country", "actor", "value", "episode-num" -> cap = null
                    "rating" -> { inRating = false; cap = null }
                    "star-rating" -> { inStar = false; cap = null }
                    "programme" -> {
                        val ch = channel
                        val t = title
                        if (!ch.isNullOrBlank() && !t.isNullOrBlank() && start > 0 && stop > start) {
                            val det = if (stop < detailsFrom || start > detailsTo) null
                            else if (subTitle != null || desc != null || cats.isNotEmpty() || year != null ||
                                rating != null || stars != null || country != null || episode != null || actors.isNotEmpty()) {
                                Details(subTitle, desc, cats.joinToString(", ").ifEmpty { null }, year, rating, stars,
                                    country, episode, actors.joinToString(", ").ifEmpty { null })
                            } else null
                            result.getOrPut(ch) { mutableListOf() }.add(Programme(start, stop, t, iconUrl, det))
                        }
                        cap = null
                        inProgramme = false
                        inTitle = false
                        channel = null
                        title = null
                        iconUrl = null
                        start = -1L
                        stop = -1L
                    }
                }
            }
            event = parser.next()
        }

        for (list in result.values) list.sortBy { it.startMillis }
        return result
    }

    private val RE_YEAR = Regex("(19|20)\\d{2}")

    /** "3/5", "7.5/10" o "4" -> estrellas de 0 a 5 (null si no se entiende). */
    private fun parseStars(raw: String): Int? {
        val m = Regex("([0-9]+(?:[.,][0-9]+)?)\\s*/\\s*([0-9]+(?:[.,][0-9]+)?)").find(raw)
        val num: Double
        val den: Double
        if (m != null) {
            num = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
            den = m.groupValues[2].replace(',', '.').toDoubleOrNull() ?: return null
        } else {
            num = raw.replace(',', '.').toDoubleOrNull() ?: return null
            den = 5.0
        }
        if (den <= 0) return null
        return Math.round(num / den * 5.0).toInt().coerceIn(0, 5)
    }

    /** Episodio: "S01E02"/"1x02" tal cual, o formato xmltv_ns "0.1." (temporada 1, episodio 2) -> "T1 E2". */
    private fun parseEpisodeNum(raw: String, system: String?): String? {
        if (system == null || system.equals("xmltv_ns", ignoreCase = true)) {
            val m = Regex("^\\s*(\\d*)\\s*(?:/\\d+)?\\s*\\.\\s*(\\d*)").find(raw)
            if (m != null) {
                val sn = m.groupValues[1].toIntOrNull()
                val ep = m.groupValues[2].toIntOrNull()
                val parts = ArrayList<String>()
                if (sn != null) parts.add("T${sn + 1}")
                if (ep != null) parts.add("E${ep + 1}")
                if (parts.isNotEmpty()) return parts.joinToString(" ")
            }
        }
        return raw.trim().takeIf { it.length in 3..12 && it.any { c -> c.isDigit() } }
    }

    /** XMLTV: "20260926140000 +0200" (a veces sin el offset). Devuelve epoch millis, o -1 si no se puede leer. */
    private fun parseXmlTvDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return -1L
        val value = raw.trim()
        return try {
            if (value.length > 14) {
                SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).parse(value)?.time ?: -1L
            } else {
                val sdf = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
                sdf.timeZone = TimeZone.getTimeZone("UTC")
                sdf.parse(value)?.time ?: -1L
            }
        } catch (e: Exception) {
            -1L
        }
    }

    /**
     * EPG en JSON de listas públicas tipo tdtchannels.com: un array raíz de
     * objetos `{ "name": "<id>", "events": [ { "hi", "hf", "t" } ] }`, donde
     * "name" es el mismo id que "epg_id"/tvgId del canal en la lista, y
     * "hi"/"hf" son timestamps unix en SEGUNDOS (no milisegundos, a
     * diferencia de los epoch millis que usa el resto de esta clase).
     */
    private fun parseJsonEpg(input: InputStream): Map<String, List<Programme>> {
        val text = input.bufferedReader(Charsets.UTF_8).readText().trim()
        val result = LinkedHashMap<String, MutableList<Programme>>()
        if (!text.startsWith("[")) return result
        val channelsJson = JSONArray(text)

        for (i in 0 until channelsJson.length()) {
            val channelObj = channelsJson.optJSONObject(i) ?: continue
            val channelId = channelObj.optStringOrNull("name") ?: continue
            val eventsJson = channelObj.optJSONArray("events") ?: continue

            val programmes = ArrayList<Programme>(eventsJson.length())
            for (j in 0 until eventsJson.length()) {
                val eventObj = eventsJson.optJSONObject(j) ?: continue
                val title = eventObj.optStringOrNull("t") ?: continue
                val startMillis = eventObj.optLong("hi", -1L) * 1000L
                val stopMillis = eventObj.optLong("hf", -1L) * 1000L
                if (startMillis <= 0 || stopMillis <= startMillis) continue
                programmes.add(Programme(startMillis, stopMillis, title))
            }
            if (programmes.isNotEmpty()) {
                result.getOrPut(channelId) { mutableListOf() }.addAll(programmes)
            }
        }
        for (list in result.values) list.sortBy { it.startMillis }
        return result
    }

    /** Como JSONObject.optString, pero un valor JSON null explícito da null (no el texto "null"). */
    private fun JSONObject.optStringOrNull(key: String): String? {
        if (isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() }
    }
}
