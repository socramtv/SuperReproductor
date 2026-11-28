package com.example.superplayer.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Carátula, sinopsis, año y género de una película (o serie) a partir de su
 * título, para el apartado Cine. Se busca en servicios públicos que no piden
 * clave: la búsqueda de películas de iTunes (en español de España) y, si no
 * aparece, TVMaze (series). Lo encontrado -y también lo "no encontrado"- se
 * guarda en el móvil para no volver a preguntar.
 *
 * Las APIs son de terceros y no se han podido probar desde el entorno de
 * desarrollo; el parseo es tolerante y, si algo falla, la pantalla Cine usa
 * el logo que traiga la propia lista.
 */
object MovieInfo {
    private const val PREFS_NAME = "movie_info"
    private const val MISSING_RETRY_MS = 7L * 24 * 3_600_000L

    data class Info(
        val title: String,
        val year: String?,
        val genre: String?,
        val overview: String?,
        val posterUrl: String?,
        val originalTitle: String? = null,
        val tagline: String? = null,
        val runtimeMin: Int = 0,
        val rating: Double = 0.0,
        val votes: Int = 0,
        val director: String? = null,
        val cast: List<String> = emptyList(),
        val trailerKey: String? = null,
        val backdropUrl: String? = null,
        val certification: String? = null,
        val isTv: Boolean = false,
        /** "tmdb", "itunes" o "tvmaze". */
        val source: String = "itunes",
        /** true si se buscó con la clave de TMDb puesta (aunque no se encontrara ahí). */
        val tmdbChecked: Boolean = false,
        /** Equipo con foto: "D\tnombre\t\tfoto\tidTMDb" (director/creador) o "A\tnombre\tpersonaje\tfoto\tidTMDb" (reparto). */
        val people: List<String> = emptyList()
    )

    private val pool = Executors.newFixedThreadPool(3)
    private val waiting = HashMap<String, MutableList<(Info?) -> Unit>>()
    private val memory = HashMap<String, Info?>()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // -----------------------------------------------------------------
    // Título limpio
    // -----------------------------------------------------------------

    private val QUALITY_TAGS = Regex(
        "\\b(4K|UHD|FHD|HD|SD|HDR|HDR10|MULTI|VOSE|VOS|SUB|SUBS|LAT|CAST|ESP|DUAL|1080p|720p|480p|2160p|x264|x265|HEVC|WEB-?DL|BLURAY|BDRIP|WEBRIP|HDRIP|BRRIP|DVDRIP|DVDSCR|AC3|AAC|DTS|H264|H265|H\\.?26[45]|M?\\d{3,4}P|\\d{3,4}X\\d{3,4}P?|KBS|CASTELLANO|SPANISH|ENGLISH|LATINO|SUBT|SUBTITULOS|REMASTER|REMASTERED)\\b",
        RegexOption.IGNORE_CASE
    )

    /** (título limpio, año si lo trae): quita prefijos de idioma, etiquetas de calidad, corchetes y el año. */
    private val RE_YEAR_BRACKET = Regex("[\\(\\[]\\s*((?:19|20)\\d{2})\\s*[\\)\\]]")
    private val RE_SQUARE = Regex("\\[[^\\]]*\\]")
    private val RE_ROUND = Regex("\\([^)]*\\)")
    private val RE_LANG_PREFIX = Regex("^\\s*\\|?[A-Za-z]{2,3}\\|?\\s*[-:|]\\s+")
    private val RE_YEAR_LOOSE = Regex("(?<![\\p{L}\\d])((?:19|20)\\d{2})(?!\\d)")
    private val RE_YEAR_END = Regex("\\s((?:19|20)\\d{2})\\s*$")
    /** Emojis y símbolos sueltos delante o dentro del título («📺 Serie 1x01»): no forman parte del nombre. */
    private val RE_EMOJI = Regex("[\\p{So}\\p{Sk}\\u200D\\uFE0F\\u20E3]")
    /** Restos de nombre de archivo en el título: «(783.9 MB)», «.mp4» y el año pegado con guion («Peli-1995»). */
    private val RE_SIZE = Regex("(?i)\\(\\s*\\d+(?:[.,]\\d+)?\\s*(?:[KMGT]i?B|bytes?)\\s*\\)")
    private val RE_EXT_ANY = Regex("(?i)\\.(mkv|mp4|avi|mov|m4v|webm|ts|mpe?g|wmv|flv)\\b")
    private val RE_HYPHEN_YEAR = Regex("(?<=\\p{L})[-_.]((?:19|20)\\d{2})\\b")
    /**
     * «RÍO. (2011) ANIMACIÓN - AVENTURAS - COMEDIA - INFANTIL»: tras el año vienen los géneros, que no son del título.
     * Si justo después del año empieza una palabra de género, se corta todo lo que sigue y queda «RÍO. (2011)».
     */
    private val RE_GENRE_TAIL = Regex(
        "(?iu)[\\s.\\-–|:,]*\\(?\\b((?:19|20)\\d{2})\\b\\)?[\\s.\\-–|:,]*" +
            "(?=(?:acci[oó]n|aventuras?|animaci[oó]n|comedia|infantil|fant[aá]stic[oa]|fantas[ií]a|thriller|terror|drama|romance|rom[aá]ntic[ao]|" +
            "ciencia[\\s-]*ficci[oó]n|sci-?fi|suspense|misterio|b[eé]lic[oa]|documental|musical|western|crimen|familiar|biograf[ií]a|" +
            "hist[oó]ric[oa]|deportes?|polic[ií]aco|cat[aá]strofes|cine\\s+negro|guerra|noir|action|adventure|animation|comedy|horror|family|crime|mystery)(?![\\p{L}])).*$"
    )

    /** Quita de un título «Nombre (año) GÉNERO - GÉNERO…» los géneros del final; si no los hay, lo devuelve igual. */
    fun stripGenres(raw: String): String = raw.replace(RE_GENRE_TAIL, " ($1)")

    private val RE_DOTS = Regex("[._]+")
    private val RE_SPACES = Regex("\\s+")
    private val RE_MARKS = Regex("\\p{M}+")
    private val RE_NON_ALNUM = Regex("[^a-z0-9]+")
    private val cleanCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String?>>()

    fun cleanTitle(raw: String): Pair<String, String?> {
        cleanCache[raw]?.let { return it }
        val result = cleanTitleUncached(raw)
        if (cleanCache.size > 20000) cleanCache.clear()
        cleanCache[raw] = result
        return result
    }

    private fun cleanTitleUncached(raw: String): Pair<String, String?> {
        var text = stripGenres(raw.replace(RE_EMOJI, " ").replace(RE_SIZE, " ").replace(RE_EXT_ANY, " ").replace(RE_HYPHEN_YEAR, " ($1)")).trim()
        var year: String? = null
        // Todo lo que va detrás del año (calidad, idiomas, subtítulos, bitrate…) es ruido: el título es lo de antes.
        val yb = RE_YEAR_BRACKET.find(text)
        if (yb != null) {
            year = yb.groupValues[1]
            val before = text.substring(0, yb.range.first).replace(RE_SQUARE, " ").trim(' ', '-', '_', '.', ':', '|')
            if (before.length >= 2) text = before
        } else {
            val maxYear = Calendar.getInstance().get(Calendar.YEAR) + 1
            val ym = RE_YEAR_LOOSE.findAll(text).firstOrNull { it.range.first > 1 && it.groupValues[1].toInt() <= maxYear }
            if (ym != null) {
                val before = text.substring(0, ym.range.first).replace(RE_SQUARE, " ").trim(' ', '-', '_', '.', ':', '|')
                if (before.length >= 2) { year = ym.groupValues[1]; text = before }
            }
        }
        text = text.replace(RE_SQUARE, " ").replace(RE_ROUND, " ")
        text = text.replace(RE_LANG_PREFIX, "")
        if (year == null) {
            RE_YEAR_END.find(text)?.let {
                year = it.groupValues[1]
                text = text.removeRange(it.range)
            }
        }
        text = QUALITY_TAGS.replace(text, " ")
        text = text.replace(RE_DOTS, " ").replace(RE_SPACES, " ").trim(' ', '-', '_', '.', ':', '|')
        return (if (text.isEmpty()) raw.trim() else text) to year
    }

    // -----------------------------------------------------------------
    // Enlaces de IMDb / TMDb en el mensaje: ficha exacta en vez de buscar por título
    // -----------------------------------------------------------------

    private val RE_HINT_IMDB = Regex("""imdb\.com/(?:[a-z]{2}/)?title/(tt\d{6,10})""", RegexOption.IGNORE_CASE)
    private val RE_HINT_TMDB = Regex("""themoviedb\.org/(movie|tv)/(\d+)""", RegexOption.IGNORE_CASE)
    /** clave de caché -> "tt1234567" | "movie:123" | "tv:123" (en memoria; se vuelve a registrar al recorrer los mensajes). */
    private val hints = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun hintPrefs(context: Context) =
        context.applicationContext.getSharedPreferences("movie_hint", Context.MODE_PRIVATE)

    /** Identificador sacado de un texto con enlaces (IMDb o TMDb), o null si no hay. TMDb manda sobre IMDb. */
    fun hintFromText(text: String?): String? {
        if (text.isNullOrEmpty() || (!text.contains("imdb.com", true) && !text.contains("themoviedb.org", true))) return null
        RE_HINT_TMDB.find(text)?.let { return it.groupValues[1].lowercase(Locale.ROOT) + ":" + it.groupValues[2] }
        RE_HINT_IMDB.find(text)?.let { return it.groupValues[1].lowercase(Locale.ROOT) }
        return null
    }

    /** Apunta que el mensaje de [rawTitle] trae un enlace de IMDb/TMDb ([text] = texto y enlaces del mensaje). */
    fun noteLink(rawTitle: String, text: String?) {
        val token = hintFromText(text) ?: return
        val (title, year) = cleanTitle(rawTitle)
        hints[keyOf(title, year)] = token
    }

    /** ¿Hay un enlace nuevo (no resuelto aún) para este título? */
    private fun hintPending(context: Context, key: String): String? {
        val token = hints[key] ?: return null
        return token.takeIf { hintPrefs(context).getString(key, null) != it }
    }

    /** (llegó a TMDb, ficha). Con IMDb se usa /find; con TMDb se pide la ficha directamente. */
    private fun byHint(tmdbKey: String, token: String): Pair<Boolean, Info?> {
        val kind: String
        val id: Int
        if (token.startsWith("tt")) {
            val body = httpGet("$TMDB/find/$token?api_key=$tmdbKey&external_source=imdb_id&language=es-ES") ?: return false to null
            val o = JSONObject(body)
            val m = o.optJSONArray("movie_results")?.optJSONObject(0)
            val t = o.optJSONArray("tv_results")?.optJSONObject(0)
            when {
                m != null -> { kind = "movie"; id = m.optInt("id") }
                t != null -> { kind = "tv"; id = t.optInt("id") }
                else -> return true to null
            }
        } else {
            val parts = token.split(":")
            if (parts.size != 2) return true to null
            kind = parts[0]; id = parts[1].toIntOrNull() ?: return true to null
        }
        if (id <= 0) return true to null
        val info = tmdbDetails(tmdbKey, kind, id) ?: return false to null
        return true to info
    }

    private fun keyOf(cleanTitle: String, year: String?): String =
        Normalizer.normalize(cleanTitle.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(RE_MARKS, "")
            .replace(RE_NON_ALNUM, " ")
            .trim() + (if (year != null) "|$year" else "")

    // -----------------------------------------------------------------
    // Caché
    // -----------------------------------------------------------------

    /** Lo que ya se sabe de [rawTitle] sin red: Info si se encontró, null si no se sabe (o no existe: ver [isKnownMissing]). */
    fun peek(context: Context, rawTitle: String): Info? {
        val (title, year) = cleanTitle(rawTitle)
        val key = keyOf(title, year)
        synchronized(memory) {
            if (memory.containsKey(key)) return memory[key]
        }
        val raw = prefs(context).getString(key, null) ?: return null
        val info = parseStored(raw)
        // Fichas guardadas con la búsqueda antigua (aproximada): si su nombre/año no encaja con el vídeo, se descartan y se vuelve a buscar.
        if (info != null && isStale(raw, info, title, year)) {
            prefs(context).edit().remove(key).apply()
            return null
        }
        synchronized(memory) { memory[key] = info }
        return info
    }

    /** true si ya se buscó hace poco y no se encontró nada (para no insistir). */
    fun isKnownMissing(context: Context, rawTitle: String): Boolean {
        val (title, year) = cleanTitle(rawTitle)
        val key = keyOf(title, year)
        val raw = prefs(context).getString(key, null) ?: return false
        return try {
            val o = JSONObject(raw)
            o.has("none") && System.currentTimeMillis() - o.optLong("none") < MISSING_RETRY_MS &&
                (o.optBoolean("tt", false) || AppPrefs.getTmdbKey(context).isBlank())
        } catch (e: Exception) {
            false
        }
    }

    /** Ficha guardada antes de la búsqueda estricta (sin "v") y que no coincide en nombre y año con lo que se pidió; las elegidas a mano ("mn") se respetan. */
    private fun isStale(raw: String, info: Info, title: String, year: String?): Boolean = try {
        val o = JSONObject(raw)
        if (o.optInt("v", 0) >= 2 || o.optBoolean("mn", false)) false
        else {
            val wanted = norm(title)
            !(listOf(info.title, info.originalTitle.orEmpty()).any { norm(it) == wanted } && yearOk(info.year, year))
        }
    } catch (e: Exception) {
        false
    }

    private fun parseStored(raw: String): Info? = try {
        val o = JSONObject(raw)
        if (o.has("none")) null
        else {
            val castArr = o.optJSONArray("ca")
            Info(
                o.optString("t"),
                o.optString("y").ifEmpty { null },
                o.optString("g").ifEmpty { null },
                o.optString("o").ifEmpty { null },
                o.optString("p").ifEmpty { null },
                o.optString("ot").ifEmpty { null },
                o.optString("tg").ifEmpty { null },
                o.optInt("rt", 0),
                o.optDouble("ra", 0.0),
                o.optInt("vc", 0),
                o.optString("di").ifEmpty { null },
                if (castArr == null) emptyList() else (0 until castArr.length()).map { castArr.optString(it) },
                o.optString("tr").ifEmpty { null },
                o.optString("bd").ifEmpty { null },
                o.optString("ce").ifEmpty { null },
                o.optBoolean("tv", false),
                o.optString("src", "itunes"),
                o.optBoolean("tt", false),
                people = o.optJSONArray("pe")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
            )
        }
    } catch (e: Exception) {
        null
    }

    private fun store(context: Context, key: String, info: Info?, tmdbChecked: Boolean, manual: Boolean = false) {
        synchronized(memory) { memory[key] = info }
        val json = if (info == null) {
            JSONObject().put("none", System.currentTimeMillis()).put("tt", tmdbChecked)
        } else {
            JSONObject().put("t", info.title).put("y", info.year ?: "").put("g", info.genre ?: "")
                .put("o", info.overview ?: "").put("p", info.posterUrl ?: "")
                .put("ot", info.originalTitle ?: "").put("tg", info.tagline ?: "")
                .put("rt", info.runtimeMin).put("ra", info.rating).put("vc", info.votes)
                .put("di", info.director ?: "").put("ca", JSONArray(info.cast))
                .put("tr", info.trailerKey ?: "").put("bd", info.backdropUrl ?: "")
                .put("ce", info.certification ?: "").put("tv", info.isTv)
                .put("src", info.source).put("tt", info.tmdbChecked).put("pe", JSONArray(info.people)).put("v", 2).put("mn", manual)
        }
        prefs(context).edit().putString(key, json.toString()).apply()
    }

    /**
     * ¿Hay que (volver a) pedir los datos de este título? Sí si no se conoce y
     * no se buscó hace poco, o si ya hay clave de TMDb y lo guardado salió de
     * otra fuente y nunca se probó con ella.
     */
    fun needsFetch(context: Context, rawTitle: String): Boolean {
        if (AppPrefs.getTmdbKey(context).isNotBlank()) {
            val (t, y) = cleanTitle(rawTitle)
            if (hintPending(context, keyOf(t, y)) != null) return true
        }
        val info = peek(context, rawTitle)
        if (info == null) return !isKnownMissing(context, rawTitle)
        return AppPrefs.getTmdbKey(context).isNotBlank() && (!info.tmdbChecked || (info.source == "tmdb" && info.people.isEmpty()))
    }

    // -----------------------------------------------------------------
    // Petición
    // -----------------------------------------------------------------

    /**
     * Busca [rawTitle] en segundo plano (hasta 3 a la vez, sin repetir las
     * que ya van en camino) y llama a [onDone] -desde un hilo de fondo- con
     * el resultado, o null si no se encontró.
     */
    fun request(context: Context, rawTitle: String, onDone: (Info?) -> Unit) {
        val appContext = context.applicationContext
        val (title, year) = cleanTitle(rawTitle)
        val key = keyOf(title, year)
        val tmdbKey = AppPrefs.getTmdbKey(appContext)
        synchronized(waiting) {
            val list = waiting[key]
            if (list != null) {
                list.add(onDone)
                return
            }
            waiting[key] = mutableListOf(onDone)
        }
        pool.execute {
            // Con enlace de IMDb/TMDb en el mensaje: esa ficha exacta. Si no hay enlace, o no sale, la búsqueda de siempre.
            var info: Info? = null
            var viaHint = false
            val token = if (tmdbKey.isNotBlank()) hintPending(appContext, key) else null
            if (token != null) {
                val (reached, found) = try { byHint(tmdbKey, token) } catch (e: Exception) { false to null }
                if (reached) hintPrefs(appContext).edit().putString(key, token).apply()
                if (found != null) { info = found.copy(tmdbChecked = true); viaHint = true }
            }
            if (info == null) info = try { search(title, year, tmdbKey) } catch (e: Exception) { null }
            store(appContext, key, info, tmdbKey.isNotBlank(), manual = viaHint)
            val callbacks = synchronized(waiting) { waiting.remove(key) } ?: emptyList()
            for (cb in callbacks) {
                try { cb(info) } catch (e: Exception) { }
            }
        }
    }

    /** Una obra de la filmografía de una persona. */
    class Credit(val title: String, val year: String?, val isTv: Boolean)

    /**
     * Otras películas y series de una persona (TMDb), las más conocidas primero. Si no se conoce su id
     * (fichas guardadas antes) se busca por nombre. Devuelve la lista vacía si no hay clave de TMDb o falla la red.
     */
    fun filmography(context: Context, personId: Int, name: String, onDone: (List<Credit>) -> Unit) {
        val key = AppPrefs.getTmdbKey(context.applicationContext)
        pool.execute {
            val out = ArrayList<Credit>()
            try {
                if (key.isNotBlank()) {
                    var id = personId
                    if (id == 0) {
                        val body = httpGet("$TMDB/search/person?api_key=$key&language=es-ES&query=" + URLEncoder.encode(name, "UTF-8"))
                        id = body?.let { JSONObject(it).optJSONArray("results")?.optJSONObject(0)?.optInt("id") } ?: 0
                    }
                    if (id != 0) {
                        val body = httpGet("$TMDB/person/$id/combined_credits?api_key=$key&language=es-ES")
                        if (body != null) {
                            val o = JSONObject(body)
                            val all = ArrayList<JSONObject>()
                            for ((arr, isCrew) in listOf(o.optJSONArray("cast") to false, o.optJSONArray("crew") to true)) {
                                if (arr == null) continue
                                for (i in 0 until arr.length()) {
                                    val c = arr.optJSONObject(i) ?: continue
                                    if (isCrew && c.optString("job") != "Director") continue
                                    all.add(c)
                                }
                            }
                            val seen = HashSet<String>()
                            for (c in all.sortedByDescending { it.optDouble("popularity", 0.0) }) {
                                val tv = c.optString("media_type") == "tv"
                                val t = c.optString(if (tv) "name" else "title").trim()
                                if (t.isEmpty() || !seen.add(t.lowercase(Locale.ROOT))) continue
                                val date = c.optString(if (tv) "first_air_date" else "release_date")
                                out.add(Credit(t, date.take(4).takeIf { it.length == 4 }, tv))
                                if (out.size >= 80) break
                            }
                        }
                    }
                }
            } catch (e: Exception) { }
            onDone(out)
        }
    }


    // ---------- Logo del título (imagen con la tipografía propia de cada película) ----------

    private fun logoPrefs(context: Context) = context.applicationContext.getSharedPreferences("movie_logo2", Context.MODE_PRIVATE)

    /** URL del logo del título en TMDb (null si no hay o no hay clave). [isTv] null = probar película y luego serie. */
    fun logo(context: Context, title: String, year: String?, isTv: Boolean?, onDone: (String?) -> Unit) {
        val appContext = context.applicationContext
        val tmdbKey = AppPrefs.getTmdbKey(appContext)
        if (tmdbKey.isBlank() || title.isBlank()) { onDone(null); return }
        val key = (if (isTv == null) "x" else if (isTv) "t" else "m") + "|" + norm(title) + "|" + (year ?: "")
        val cached = logoPrefs(appContext).getString(key, null)
        if (cached != null) {
            if (cached.startsWith("http")) { onDone(cached); return }
            // Un «no hay logo» solo se recuerda unos días.
            val at = cached.removePrefix("-").toLongOrNull() ?: 0L
            if (System.currentTimeMillis() - at < 3L * 24 * 3_600_000L) { onDone(null); return }
        }
        pool.execute {
            var url: String? = null
            var reached = false
            try {
                val kinds = when (isTv) { true -> listOf("tv"); false -> listOf("movie"); null -> listOf("movie", "tv") }
                for (kind in kinds) {
                    val yp = if (year.isNullOrBlank()) "" else (if (kind == "movie") "&year=" else "&first_air_date_year=") + year
                    val body = httpGet("$TMDB/search/$kind?api_key=$tmdbKey&language=es-ES&query=" + URLEncoder.encode(title, "UTF-8") + yp) ?: continue
                    reached = true
                    val res = JSONObject(body).optJSONArray("results") ?: continue
                    if (res.length() == 0) continue
                    val id = res.optJSONObject(0)?.optInt("id", 0) ?: 0
                    if (id == 0) continue
                    val img = httpGet("$TMDB/$kind/$id/images?api_key=$tmdbKey&include_image_language=es,en,null") ?: continue
                    val logos = JSONObject(img).optJSONArray("logos") ?: continue
                    var best: JSONObject? = null
                    var bestScore = -1.0
                    for (i in 0 until logos.length()) {
                        val l = logos.optJSONObject(i) ?: continue
                        if (l.optString("file_path").endsWith(".svg", true)) continue
                        val lang = l.optString("iso_639_1")
                        val pri = when (lang) { "es" -> 9.0; "en" -> 2.0; "" , "null" -> 1.0; else -> -1.0 }
                        if (pri < 0) continue
                        val score = pri * 100 + l.optDouble("vote_average", 0.0)
                        if (score > bestScore) { bestScore = score; best = l }
                    }
                    best?.optString("file_path")?.takeIf { it.isNotEmpty() }?.let { url = TMDB_IMG + "w500" + it }
                    if (url != null) break
                }
                if (url != null) logoPrefs(appContext).edit().putString(key, url).apply()
                else if (reached) logoPrefs(appContext).edit().putString(key, "-" + System.currentTimeMillis()).apply()
            } catch (e: Exception) { }
            onDone(url)
        }
    }

    private fun httpGet(url: String): String? {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun norm(text: String): String =
        Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()

    private fun search(title: String, year: String?, tmdbKey: String): Info? {
        val checked = tmdbKey.isNotBlank()
        var info: Info? = null
        if (checked) info = try { searchTmdb(tmdbKey, title, year) } catch (e: Exception) { null }
        if (info == null) info = try { searchMovie(title, year) } catch (e: Exception) { null }
        if (info == null) info = try { searchShow(title, year) } catch (e: Exception) { null }
        // Segundo intento: sin signos de puntuación (comas, dos puntos…); el año, si lo hay, se sigue exigiendo.
        if (info == null) {
            val simple = title.replace(Regex("[,;:!?¡¿\"']"), " ").replace(Regex("\\s+"), " ").trim()
            if (simple.isNotEmpty() && simple != title) {
                if (checked) info = try { searchTmdb(tmdbKey, simple, year) } catch (e: Exception) { null }
                if (info == null) info = try { searchMovie(simple, year) } catch (e: Exception) { null }
            }
        }
        return info?.copy(tmdbChecked = checked)
    }

    // ---- TMDb (con la clave del usuario) ----

    private const val TMDB = "https://api.themoviedb.org/3"
    private const val TMDB_IMG = "https://image.tmdb.org/t/p/"

    /** ¿Es válida esta clave? (200 = sí, 401 = no, otro = no se pudo comprobar). Bloquea: hilo de fondo. */
    fun checkTmdbKey(key: String): Int {
        return try {
            val conn = URL("$TMDB/configuration?api_key=${URLEncoder.encode(key.trim(), "UTF-8")}").openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 8_000
                conn.readTimeout = 8_000
                conn.responseCode
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            -1
        }
    }

    /** ¿Encaja el año del resultado con el pedido? Sin año pedido, sí; con año, solo si coincide (±1 por estrenos a caballo de año). */
    private fun yearOk(found: String?, wanted: String?): Boolean {
        if (wanted == null) return true
        val a = found?.take(4)?.toIntOrNull() ?: return false
        val b = wanted.toIntOrNull() ?: return true
        return kotlin.math.abs(a - b) <= 1
    }

    /**
     * Búsqueda ESTRICTA: solo se acepta un resultado con el MISMO nombre (título o título original) y, si el vídeo trae año,
     * con ese año. Sin año, solo si no hay duda (un único resultado con ese nombre, o uno claramente más popular).
     * Si no, se devuelve null y el vídeo conserva su nombre y su imagen originales.
     */
    private fun searchTmdb(key: String, title: String, year: String?): Info? {
        val q = URLEncoder.encode(title, "UTF-8")
        val wanted = norm(title)
        for (kind in listOf("movie", "tv")) {
            val yearParam = when {
                year == null -> ""
                kind == "movie" -> "&year=$year"
                else -> "&first_air_date_year=$year"
            }
            val body = httpGet("$TMDB/search/$kind?api_key=$key&language=es-ES&query=$q$yearParam") ?: continue
            val results = JSONObject(body).optJSONArray("results") ?: continue
            val exact = ArrayList<Pair<Int, Double>>() // (id, popularidad)
            for (i in 0 until minOf(results.length(), 15)) {
                val r = results.optJSONObject(i) ?: continue
                val names = if (kind == "movie") listOf(r.optString("title"), r.optString("original_title"))
                else listOf(r.optString("name"), r.optString("original_name"))
                if (names.none { norm(it) == wanted }) continue
                val date = r.optString(if (kind == "movie") "release_date" else "first_air_date")
                if (!yearOk(date, year)) continue
                exact.add(r.optInt("id") to r.optDouble("popularity", 0.0))
            }
            if (exact.isEmpty()) continue
            exact.sortByDescending { it.second }
            val pick = when {
                year != null || exact.size == 1 -> exact[0]
                exact[0].second >= exact[1].second * 3.0 -> exact[0]
                else -> continue // varios con el mismo nombre y sin año: no se adivina
            }
            val info = tmdbDetails(key, kind, pick.first)
            if (info != null) return info
        }
        return null
    }

    private fun tmdbDetails(key: String, kind: String, id: Int): Info? {
        val isMovie = kind == "movie"
        val extra = if (isMovie) "credits,videos,release_dates" else "credits,videos,content_ratings"
        val body = httpGet(
            "$TMDB/$kind/$id?api_key=$key&language=es-ES&append_to_response=$extra&include_video_language=es,en,null"
        ) ?: return null
        val o = JSONObject(body)

        var overview = o.optString("overview")
        var tagline = o.optString("tagline")
        if (overview.isBlank()) {
            // Sin sinopsis en español: se completa con la inglesa.
            httpGet("$TMDB/$kind/$id?api_key=$key&language=en-US")?.let {
                val en = JSONObject(it)
                overview = en.optString("overview")
                if (tagline.isBlank()) tagline = en.optString("tagline")
            }
        }
        val title = o.optString(if (isMovie) "title" else "name")
        if (title.isBlank()) return null
        val date = o.optString(if (isMovie) "release_date" else "first_air_date")

        val genresArr = o.optJSONArray("genres")
        val genres = if (genresArr == null) null
        else (0 until genresArr.length()).mapNotNull { genresArr.optJSONObject(it)?.optString("name")?.ifEmpty { null } }
            .joinToString(", ").ifEmpty { null }

        val runtime = if (isMovie) o.optInt("runtime", 0)
        else o.optJSONArray("episode_run_time")?.let { if (it.length() > 0) it.optInt(0, 0) else 0 } ?: 0

        val credits = o.optJSONObject("credits")
        var director: String? = null
        if (isMovie) {
            val crew = credits?.optJSONArray("crew")
            if (crew != null) {
                val directors = (0 until crew.length()).mapNotNull {
                    val c = crew.optJSONObject(it)
                    if (c != null && c.optString("job") == "Director") c.optString("name").ifEmpty { null } else null
                }
                director = directors.take(2).joinToString(", ").ifEmpty { null }
            }
        } else {
            val creators = o.optJSONArray("created_by")
            if (creators != null) {
                director = (0 until creators.length()).mapNotNull { creators.optJSONObject(it)?.optString("name")?.ifEmpty { null } }
                    .take(2).joinToString(", ").ifEmpty { null }
            }
        }
        val castArr = credits?.optJSONArray("cast")
        val cast = if (castArr == null) emptyList()
        else (0 until minOf(castArr.length(), 8)).mapNotNull { castArr.optJSONObject(it)?.optString("name")?.ifEmpty { null } }

        // Personas con foto para la ficha: director o creadores y los primeros actores con su personaje.
        val people = ArrayList<String>()
        fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').trim()
        fun photo(p: String?) = if (p.isNullOrEmpty()) "" else TMDB_IMG + "w185" + p
        if (isMovie) {
            val crewArr = credits?.optJSONArray("crew")
            if (crewArr != null) {
                var n = 0
                for (i in 0 until crewArr.length()) {
                    val c = crewArr.optJSONObject(i) ?: continue
                    if (c.optString("job") != "Director" || n >= 2) continue
                    people.add("D\t" + clean(c.optString("name")) + "\t\t" + photo(c.optString("profile_path")) + "\t" + c.optInt("id"))
                    n++
                }
            }
        } else {
            val creators = o.optJSONArray("created_by")
            if (creators != null) for (i in 0 until minOf(creators.length(), 2)) {
                val c = creators.optJSONObject(i) ?: continue
                people.add("D\t" + clean(c.optString("name")) + "\t\t" + photo(c.optString("profile_path")) + "\t" + c.optInt("id"))
            }
        }
        if (castArr != null) for (i in 0 until minOf(castArr.length(), 14)) {
            val c = castArr.optJSONObject(i) ?: continue
            val nm = clean(c.optString("name"))
            if (nm.isEmpty()) continue
            people.add("A\t" + nm + "\t" + clean(c.optString("character")) + "\t" + photo(c.optString("profile_path")) + "\t" + c.optInt("id"))
        }

        // Tráiler de YouTube: primero en español, luego en inglés o sin idioma; "Trailer" antes que "Teaser".
        var trailer: String? = null
        val videos = o.optJSONObject("videos")?.optJSONArray("results")
        if (videos != null) {
            var bestRank = Int.MAX_VALUE
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                if (v.optString("site") != "YouTube") continue
                val vKey = v.optString("key").ifEmpty { null } ?: continue
                val typeRank = when (v.optString("type")) { "Trailer" -> 0; "Teaser" -> 1; else -> continue }
                val langRank = when (v.optString("iso_639_1")) { "es" -> 0; "en" -> 1; else -> 2 }
                val rank = langRank * 2 + typeRank
                if (rank < bestRank) {
                    bestRank = rank
                    trailer = vKey
                }
            }
        }

        // Clasificación por edad en España.
        var certification: String? = null
        if (isMovie) {
            val countries = o.optJSONObject("release_dates")?.optJSONArray("results")
            if (countries != null) {
                for (i in 0 until countries.length()) {
                    val c = countries.optJSONObject(i) ?: continue
                    if (c.optString("iso_3166_1") != "ES") continue
                    val dates = c.optJSONArray("release_dates") ?: continue
                    for (j in 0 until dates.length()) {
                        val cert = dates.optJSONObject(j)?.optString("certification").orEmpty()
                        if (cert.isNotBlank()) {
                            certification = cert
                            break
                        }
                    }
                }
            }
        } else {
            val countries = o.optJSONObject("content_ratings")?.optJSONArray("results")
            if (countries != null) {
                for (i in 0 until countries.length()) {
                    val c = countries.optJSONObject(i) ?: continue
                    if (c.optString("iso_3166_1") == "ES" && c.optString("rating").isNotBlank()) {
                        certification = c.optString("rating")
                    }
                }
            }
        }

        val poster = o.optString("poster_path").ifEmpty { null }?.let { TMDB_IMG + "w500" + it }
        val backdrop = o.optString("backdrop_path").ifEmpty { null }?.let { TMDB_IMG + "w780" + it }
        return Info(
            title = title,
            year = date.take(4).ifEmpty { null },
            genre = genres,
            overview = overview.ifBlank { null },
            posterUrl = poster,
            originalTitle = o.optString(if (isMovie) "original_title" else "original_name").ifEmpty { null }
                ?.takeIf { it != title },
            tagline = tagline.ifBlank { null },
            runtimeMin = runtime,
            rating = o.optDouble("vote_average", 0.0),
            votes = o.optInt("vote_count", 0),
            director = director,
            cast = cast,
            people = people,
            trailerKey = trailer,
            backdropUrl = backdrop,
            certification = certification,
            isTv = !isMovie,
            source = "tmdb",
            tmdbChecked = true
        )
    }

    private fun searchMovie(title: String, year: String?): Info? {
        val term = URLEncoder.encode(title, "UTF-8")
        val body = httpGet(
            "https://itunes.apple.com/search?term=$term&media=movie&entity=movie&country=ES&lang=es_es&limit=8"
        ) ?: return null
        val results = JSONObject(body).optJSONArray("results") ?: return null
        val wanted = norm(title)
        val exact = ArrayList<JSONObject>()
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            if (norm(r.optString("trackName")) != wanted) continue
            if (!yearOk(r.optString("releaseDate"), year)) continue
            exact.add(r)
        }
        // Mismo nombre y año (o, sin año, un único resultado): si no, no se adivina.
        val best: JSONObject? = if (exact.size == 1 || (year != null && exact.isNotEmpty())) exact[0] else null
        val r = best ?: return null
        val poster = r.optString("artworkUrl100").ifEmpty { null }?.replace("100x100bb", "600x600bb")
        val overview = r.optString("longDescription").ifEmpty { r.optString("shortDescription") }.ifEmpty { null }
        return Info(
            r.optString("trackName"),
            r.optString("releaseDate").take(4).ifEmpty { null },
            r.optString("primaryGenreName").ifEmpty { null },
            overview,
            poster
        )
    }

    private fun searchShow(title: String, year: String?): Info? {
        val term = URLEncoder.encode(title, "UTF-8")
        val body = httpGet("https://api.tvmaze.com/singlesearch/shows?q=$term") ?: return null
        val o = JSONObject(body)
        val name = o.optString("name")
        if (name.isEmpty()) return null
        val wanted = norm(title)
        val found = norm(name)
        if (found != wanted) return null
        if (!yearOk(o.optString("premiered"), year)) return null
        val image = o.optJSONObject("image")
        val poster = image?.optString("original")?.ifEmpty { null } ?: image?.optString("medium")?.ifEmpty { null }
        val summary = o.optString("summary").ifEmpty { null }?.let {
            android.text.Html.fromHtml(it, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim()
        }
        val genres = o.optJSONArray("genres")
        val genre = if (genres != null && genres.length() > 0) (0 until genres.length()).joinToString(", ") { genres.optString(it) } else null
        return Info(name, o.optString("premiered").take(4).ifEmpty { null }, genre, summary, poster)
    }

    // -----------------------------------------------------------------
    // Cambiar carátula / datos a mano
    // -----------------------------------------------------------------

    /** Una opción de la búsqueda manual; [tmdbKind]/[tmdbId] permiten pedir la ficha completa al elegirla. */
    class Candidate(val info: Info, val tmdbKind: String? = null, val tmdbId: Int = 0)

    /**
     * Busca [title] (y [year] si se da) en todas las fuentes y devuelve varias opciones, para que el
     * usuario elija la correcta. [onDone] se llama desde un hilo de fondo.
     */
    fun candidates(context: Context, title: String, year: String?, onDone: (List<Candidate>) -> Unit) {
        val tmdbKey = AppPrefs.getTmdbKey(context.applicationContext)
        pool.execute {
            val out = ArrayList<Candidate>()
            if (tmdbKey.isNotBlank()) try { out.addAll(candidatesTmdb(tmdbKey, title, year)) } catch (e: Exception) { }
            try { out.addAll(candidatesItunes(title)) } catch (e: Exception) { }
            try { out.addAll(candidatesTvmaze(title)) } catch (e: Exception) { }
            val seen = HashSet<String>()
            val unique = out
            .filter { c -> seen.add(norm(c.info.title) + "|" + (c.info.year ?: "") + "|" + (c.info.posterUrl ?: "")) }
            try { onDone(unique) } catch (e: Exception) { }
        }
    }

    private fun candidatesTmdb(key: String, title: String, year: String?): List<Candidate> {
        val q = URLEncoder.encode(title, "UTF-8")
        val out = ArrayList<Candidate>()
        for (kind in listOf("movie", "tv")) {
            val yearParam = when {
                year == null -> ""
                kind == "movie" -> "&year=$year"
                else -> "&first_air_date_year=$year"
            }
            val body = httpGet("$TMDB/search/$kind?api_key=$key&language=es-ES&query=$q$yearParam") ?: continue
            val results = JSONObject(body).optJSONArray("results") ?: continue
            for (i in 0 until minOf(results.length(), 8)) {
                val r = results.optJSONObject(i) ?: continue
                val isMovie = kind == "movie"
                val name = r.optString(if (isMovie) "title" else "name")
                if (name.isBlank()) continue
                val poster = r.optString("poster_path").ifEmpty { null }?.let { TMDB_IMG + "w500" + it }
                out.add(
                    Candidate(
                        Info(
                            title = name,
                            year = r.optString(if (isMovie) "release_date" else "first_air_date").take(4).ifEmpty { null },
                            genre = null,
                            overview = r.optString("overview").ifBlank { null },
                            posterUrl = poster,
                            rating = r.optDouble("vote_average", 0.0),
                            isTv = !isMovie,
                            source = "tmdb",
                            tmdbChecked = true
                        ),
                        kind, r.optInt("id")
                    )
                )
            }
        }
        return out
    }

    private fun candidatesItunes(title: String): List<Candidate> {
        val term = URLEncoder.encode(title, "UTF-8")
        val body = httpGet(
            "https://itunes.apple.com/search?term=$term&media=movie&entity=movie&country=ES&lang=es_es&limit=10"
        ) ?: return emptyList()
        val results = JSONObject(body).optJSONArray("results") ?: return emptyList()
        val out = ArrayList<Candidate>()
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            val name = r.optString("trackName")
            if (name.isBlank()) continue
            out.add(
                Candidate(
                    Info(
                        name,
                        r.optString("releaseDate").take(4).ifEmpty { null },
                        r.optString("primaryGenreName").ifEmpty { null },
                        r.optString("longDescription").ifEmpty { r.optString("shortDescription") }.ifEmpty { null },
                        r.optString("artworkUrl100").ifEmpty { null }?.replace("100x100bb", "600x600bb")
                    )
                )
            )
        }
        return out
    }

    private fun candidatesTvmaze(title: String): List<Candidate> {
        val term = URLEncoder.encode(title, "UTF-8")
        val body = httpGet("https://api.tvmaze.com/search/shows?q=$term") ?: return emptyList()
        val arr = JSONArray(body)
        val out = ArrayList<Candidate>()
        for (i in 0 until minOf(arr.length(), 6)) {
            val o = arr.optJSONObject(i)?.optJSONObject("show") ?: continue
            val name = o.optString("name")
            if (name.isEmpty()) continue
            val image = o.optJSONObject("image")
            val poster = image?.optString("original")?.ifEmpty { null } ?: image?.optString("medium")?.ifEmpty { null }
            val summary = o.optString("summary").ifEmpty { null }?.let {
                android.text.Html.fromHtml(it, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim()
            }
            val genres = o.optJSONArray("genres")
            val genre = if (genres != null && genres.length() > 0) (0 until genres.length()).joinToString(", ") { genres.optString(it) } else null
            out.add(
                Candidate(
                    Info(name, o.optString("premiered").take(4).ifEmpty { null }, genre, summary, poster, isTv = true, source = "tvmaze")
                )
            )
        }
        return out
    }

    /**
     * Fija [choice] como datos de [rawQuery] (el título con el que se pidió): desde ese momento la
     * miniatura y la ficha usan esta carátula, nombre y año. Pide la ficha completa si viene de TMDb.
     * [onDone] se llama desde un hilo de fondo.
     */
    /** Quita la carátula/datos elegidos a mano (o guardados) de este título y los vuelve a buscar solos, como la primera vez. */
    fun reset(context: Context, rawQuery: String, onDone: (Info?) -> Unit) {
        val appContext = context.applicationContext
        val (title, year) = cleanTitle(rawQuery)
        val key = keyOf(title, year)
        synchronized(memory) { memory.remove(key) }
        prefs(appContext).edit().remove(key).apply()
        request(appContext, rawQuery, onDone)
    }

    fun applyChoice(context: Context, rawQuery: String, choice: Candidate, onDone: () -> Unit) {
        val appContext = context.applicationContext
        val (title, year) = cleanTitle(rawQuery)
        val key = keyOf(title, year)
        val tmdbKey = AppPrefs.getTmdbKey(appContext)
        pool.execute {
            var info: Info = choice.info
            if (choice.tmdbKind != null && choice.tmdbId != 0 && tmdbKey.isNotBlank()) {
                try { tmdbDetails(tmdbKey, choice.tmdbKind, choice.tmdbId)?.let { info = it } } catch (e: Exception) { }
            }
            store(appContext, key, info.copy(tmdbChecked = true), true, manual = true)
            try { onDone() } catch (e: Exception) { }
        }
    }
}
