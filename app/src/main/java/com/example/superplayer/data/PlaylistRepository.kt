package com.example.superplayer.data

import android.content.Context
import android.net.Uri
import com.example.superplayer.model.Category
import com.example.superplayer.model.DrmInfo
import com.example.superplayer.model.PlaylistData
import com.example.superplayer.model.Stream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lee y valida la playlist, ya sea desde un Uri elegido por el usuario
 * (Storage Access Framework) o desde los assets de la app (lista de
 * ejemplo usada la primera vez que se abre la app). Admite JSON (ver el
 * comentario en model/Playlist.kt para el detalle de campos/alias) y
 * listas M3U/M3U8 extendidas (líneas #EXTM3U / #EXTINF).
 */
object PlaylistRepository {

    fun loadFromUri(context: Context, uri: Uri): PlaylistData {
        val text = context.contentResolver.openInputStream(uri)?.use { input ->
            input.bufferedReader().readText()
        } ?: throw IllegalStateException("No se pudo abrir el archivo seleccionado")
        return parse(text)
    }

    fun loadFromAssets(context: Context, fileName: String): PlaylistData {
        val text = context.assets.open(fileName).use { input ->
            input.bufferedReader().readText()
        }
        return parse(text)
    }

    /** Descarga y lee una playlist alojada en una URL (p. ej. un raw de GitHub). */
    fun loadFromUrl(urlString: String): PlaylistData {
        eventsBase = urlString
        return try { parse(downloadRaw(urlString)) } finally { eventsBase = null }
    }

    /**
     * Solo la parte de descarga (sin analizar), para quien necesite quedarse
     * también con el texto crudo (p. ej. MainActivity.loadFromRemoteUrl, que
     * lo guarda en PlaylistCache para poder abrirlo sin red más adelante).
     */
    fun downloadRaw(urlString: String): String {
        val doh = AppDns.clientOrNull()
        if (doh != null) {
            try {
                val req = okhttp3.Request.Builder().url(urlString).build()
                doh.newCall(req).execute().use { r -> if (r.isSuccessful) return r.body?.string().orEmpty() }
            } catch (e: Exception) { }
        }
        val connection = NetShield.openConnection(urlString)
        return try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.inputStream.bufferedReader().readText()
        } finally {
            connection.disconnect()
        }
    }

    fun parse(text: String): PlaylistData = parseDepth(text, 0)

    /** Como [parse], pero con la dirección de origen (para resolver enlaces relativos de feeds JSON). */
    fun parseFrom(url: String, text: String): PlaylistData {
        eventsBase = url
        return try { parse(text) } finally { eventsBase = null }
    }

    /** [depth]: cuántas listas «anfitrión» (enlaces a otras listas dentro de una .w3u) se han abierto ya para llegar aquí. */
    private fun parseDepth(text: String, depth: Int): PlaylistData {
        val trimmed = text.removePrefix("\uFEFF").trim()
        // Enlaces cifrados socramtv://: se descifran aquí, antes de analizar (ver SocramCrypto).
        return if (trimmed.startsWith("#EXTM3U", ignoreCase = true)) {
            parseM3u(SocramCrypto.reveal(trimmed, json = false))
        } else {
            parseJson(SocramCrypto.reveal(trimmed, json = true), depth)
        }
    }

    // ---------- JSON ----------

    private fun parseJson(trimmed: String, depth: Int = 0): PlaylistData {
        val isArrayRoot = trimmed.startsWith("[")
        val rootObject: JSONObject? = if (isArrayRoot) null else JSONObject(trimmed)

        // Listas de hashes de Acestream ({"hashes":[{title,hash,group,logo,tvg_id}]}): cada hash pasa a enlace del motor local.
        parseHashesJson(trimmed)?.let { return it }

        // Feeds de eventos/partidos (p. ej. verpartidos.cc/api/v1/events): lista de eventos con sus enlaces.
        parseEventsJson(trimmed)?.let { return it }

        // Listas públicas tipo tdtchannels.com (raíz objeto con "countries"):
        // esquema totalmente distinto, con su propia función dedicada.
        val countriesJson = rootObject?.optJSONArray("countries")
        if (rootObject != null && countriesJson != null) {
            return parseTdtChannelsJson(rootObject, countriesJson)
        }

        // Listas con raíz "groups" -> "stations" (otro formato público
        // distinto, con sus propios nombres de campo): esquema propio,
        // función dedicada (ver parseGroupsStationsJson).
        val groupsJson = rootObject?.optJSONArray("groups")
        if (rootObject != null && (groupsJson != null || rootObject.optJSONArray("stations") != null)) {
            return parseGroupsStationsJson(rootObject, depth)
        }

        val categoriesJson: JSONArray = if (isArrayRoot) {
            JSONArray(trimmed)
        } else {
            rootObject?.optJSONArray("categories") ?: JSONArray()
        }

        // EPG (opcional): solo disponible cuando la raíz es un objeto (el
        // formato en array no tiene un sitio a nivel de raíz para ponerlo).
        val epgUrl = rootObject?.let { root ->
            listOf("epgUrl", "epg_url", "url-tvg", "xmltv").map { epgField(root, it) }.firstOrNull { it.isNotBlank() }
        }

        val categories = ArrayList<Category>(categoriesJson.length())

        for (i in 0 until categoriesJson.length()) {
            val catObj = categoriesJson.optJSONObject(i) ?: continue
            val categoryName = catObj.optString("name").ifBlank { "Sin categoría" }
            val streamsJson = catObj.optJSONArray("streams")
                ?: catObj.optJSONArray("samples")
                ?: JSONArray()

            val streams = ArrayList<Stream>(streamsJson.length())

            for (j in 0 until streamsJson.length()) {
                val sObj = streamsJson.optJSONObject(j) ?: continue
                val url = sObj.optString("url").ifBlank { sObj.optString("uri") }
                if (url.isBlank()) continue // un canal sin URL no sirve de nada

                val typeRaw = sObj.optString("type").ifBlank { sObj.optString("extension") }
                val icon = sObj.optString("icon").ifBlank { sObj.optString("image") }
                    .ifBlank { sObj.optString("icono") }.takeIf { it.isNotBlank() }
                val tokenUrl = sObj.optString("token").takeIf { it.isNotBlank() }
                val tvgId = sObj.optString("tvgId").ifBlank { sObj.optString("tvg_id") }
                    .ifBlank { sObj.optString("tvg-id") }.ifBlank { sObj.optString("epgId") }
                    .takeIf { it.isNotBlank() }

                streams.add(
                    Stream(
                        name = sObj.optString("name").ifBlank { "Sin nombre" },
                        type = typeRaw.ifBlank { if (isPageUrl(url)) "" else "HLS" },
                        url = url,
                        icon = icon,
                        category = categoryName,
                        headers = headersOf(sObj),
                        drm = buildDrmInfo(sObj),
                        tokenUrl = tokenUrl,
                        tvgId = tvgId
                    )
                )
            }
            categories.add(Category(categoryName, streams))
        }
        return PlaylistData(categories, epgUrl)
    }



    // ---------- Listas de hashes de Acestream ----------

    private val ACE_HASH = Regex("^[0-9a-fA-F]{40}$")
    const val ACE_BASE = "http://127.0.0.1:6878/ace/getstream?id="

    /** Hash (o acestream://hash) -> enlace del motor local; null si no es un hash. */
    fun aceUrl(raw: String?): String? {
        val h = raw?.trim()?.removePrefix("acestream://")?.removePrefix("ace://") ?: return null
        return if (ACE_HASH.matches(h)) ACE_BASE + h.lowercase() else null
    }

    private fun parseHashesJson(trimmed: String): PlaylistData? {
        if (!trimmed.startsWith("{")) return null
        val root = try { JSONObject(trimmed) } catch (e: Exception) { return null }
        val arr = root.optJSONArray("hashes") ?: return null
        val byCat = LinkedHashMap<String, ArrayList<Stream>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = aceUrl(o.optStringOrNull("hash") ?: o.optStringOrNull("infohash") ?: o.optStringOrNull("id")) ?: continue
            val cat = o.optStringOrNull("group") ?: o.optStringOrNull("category") ?: "Acestream"
            byCat.getOrPut(cat) { ArrayList() }.add(
                Stream(
                    name = (o.optStringOrNull("title") ?: o.optStringOrNull("name") ?: "Acestream ${i + 1}").take(120),
                    type = "PROGRESSIVE",
                    url = url,
                    icon = o.optStringOrNull("logo") ?: o.optStringOrNull("icon"),
                    category = cat,
                    tvgId = o.optStringOrNull("tvg_id") ?: o.optStringOrNull("tvgId")
                )
            )
        }
        if (byCat.isEmpty()) return null
        return PlaylistData(byCat.map { (k, v) -> Category(k, v) }, null)
    }

    // ---------- Feeds de eventos / partidos (JSON genérico) ----------

    private var eventsBase: String? = null
    private val EV_LIST_KEYS = listOf("events", "data", "matches", "partidos", "eventos", "items", "results", "response", "games", "fixtures", "list")
    private val EV_LINK_KEYS = listOf("url", "link", "embed", "embed_url", "embedurl", "iframe", "stream", "stream_url", "streamurl", "src", "href", "source", "file", "m3u8", "hls", "player", "watch")
    private val EV_ARRAY_KEYS = listOf("channels", "links", "streams", "servers", "sources", "embeds", "canales", "iframes", "urls", "players", "options", "enlaces", "servidores")
    private val EV_CAT_KEYS = listOf("league", "competition", "tournament", "liga", "competicion", "sport", "category", "deporte", "categoria", "group")
    private val EV_ICON_KEYS = listOf("image", "poster", "logo", "thumbnail", "thumb", "icon", "banner", "img", "cover", "picture", "photo", "thumbnail_url", "home_team_badge", "away_team_badge")

    private fun JSONObject.firstText(keys: List<String>): String? {
        for (k in keys) {
            val v = opt(k) ?: continue
            when (v) {
                is String -> if (v.isNotBlank() && v != "null") return v
                is JSONObject -> (v.optStringOrNull("name") ?: v.optStringOrNull("title"))?.let { return it }
            }
        }
        return null
    }

    private fun evResolve(u: String): String? {
        val t = u.trim()
        if (t.isEmpty()) return null
        if (t.startsWith("//")) return "https:$t"
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) return t
        if (!t.startsWith("/")) return null
        val base = eventsBase ?: return null
        return try { java.net.URI(base).resolve(t).toString().takeIf { it.startsWith("http") } } catch (e: Exception) { null }
    }

    private fun evFindList(node: Any?, depth: Int): JSONArray? {
        if (depth > 3) return null
        if (node is JSONArray) {
            val first = (0 until minOf(node.length(), 5)).mapNotNull { node.optJSONObject(it) }.firstOrNull() ?: return null
            // Un array de objetos con "streams" dentro es el formato de categorías de la app, no un feed de eventos.
            if (first.has("streams") && first.has("name") && first.optJSONArray("streams")?.optJSONObject(0)?.has("url") == true) return null
            return node
        }
        if (node is JSONObject) {
            for (k in EV_LIST_KEYS) { evFindList(node.opt(k), depth + 1)?.let { return it } }
        }
        return null
    }

    private fun evTime(o: JSONObject): String? {
        for (k in listOf("time", "start_time", "starttime", "kickoff", "hora", "date", "datetime", "start", "starts_at", "fecha")) {
            val v = o.opt(k) ?: continue
            if (v is Number) {
                var ms = v.toLong()
                if (ms < 100000000000L) ms *= 1000
                return java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ms))
            }
            if (v is String && v.isNotBlank() && v.length <= 32) return v.replace('T', ' ').removeSuffix("Z").substringBefore('.').take(16)
        }
        return null
    }

    private fun evLinks(o: JSONObject): List<Pair<String?, String>> {
        val out = ArrayList<Pair<String?, String>>()
        fun add(name: String?, raw: String?) {
            val u = raw?.let { evResolve(it) } ?: return
            if (out.none { it.second == u }) out.add(name to u)
        }
        for (k in EV_LINK_KEYS) {
            val v = o.opt(k)
            if (v is String) add(null, v)
        }
        for (k in EV_ARRAY_KEYS) {
            val arr = o.optJSONArray(k) ?: continue
            for (i in 0 until arr.length()) {
                when (val e = arr.opt(i)) {
                    is String -> add(null, e)
                    is JSONObject -> {
                        val n = e.firstText(listOf("name", "title", "label", "channel", "server", "servidor", "language", "lang", "quality"))
                        var found = false
                        for (lk in EV_LINK_KEYS) { val v = e.opt(lk); if (v is String && evResolve(v) != null) { add(n, v); found = true; break } }
                        if (!found) for (sub in EV_ARRAY_KEYS) {
                            val a2 = e.optJSONArray(sub) ?: continue
                            for (j in 0 until a2.length()) {
                                val x = a2.opt(j)
                                if (x is String) add(n, x)
                                else if (x is JSONObject) for (lk in EV_LINK_KEYS) { val v = x.opt(lk); if (v is String) { add(x.optStringOrNull("name") ?: n, v); break } }
                            }
                        }
                    }
                }
            }
        }
        return out
    }

    /** Devuelve null si el JSON no parece un feed de eventos con enlaces. */
    private fun parseEventsJson(trimmed: String): PlaylistData? {
        val root: Any = try { if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed) } catch (e: Exception) { return null }
        if (root is JSONObject && (root.has("categories") || root.has("countries") || root.has("groups") || root.has("stations"))) return null
        val list = evFindList(root, 0) ?: return null
        val byCat = LinkedHashMap<String, ArrayList<Stream>>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            var title = o.firstText(listOf("title", "name", "event", "match", "partido", "evento"))
            if (title == null) {
                val h = o.firstText(listOf("home", "home_team", "team1", "local", "homeTeam"))
                val a = o.firstText(listOf("away", "away_team", "team2", "visitante", "awayTeam"))
                if (h != null && a != null) title = "$h vs $a"
            }
            if (title == null) continue
            val links = evLinks(o)
            if (links.isEmpty()) continue
            val live = o.optString("status").equals("live", true)
            val cat = if (live) "🔴 En directo" else (o.firstText(EV_CAT_KEYS) ?: "Eventos")
            val icon = o.firstText(EV_ICON_KEYS)?.let { evResolve(it) }
            val time = evTime(o)
            val head = if (time != null && !title.contains(time)) "$title · $time" else title
            val list2 = byCat.getOrPut(cat) { ArrayList() }
            links.forEachIndexed { idx, (n, u) ->
                val type = when {
                    u.contains(".m3u8", true) -> "HLS"
                    u.contains(".mpd", true) -> "DASH"
                    u.substringBefore('?').lowercase().endsWith(".mp4") -> "PROGRESSIVE"
                    else -> "PAGE"
                }
                val nm = if (links.size == 1) head else "$head · ${n ?: "Enlace ${idx + 1}"}"
                list2.add(Stream(name = nm.take(120), type = type, url = u, icon = icon, category = cat))
            }
        }
        val total = byCat.values.sumOf { it.size }
        if (total == 0) return null
        return PlaylistData(byCat.map { (k, v) -> Category(k, v) }, null)
    }

    // ---------- Listas públicas tipo tdtchannels.com ----------

    /** Campo de guía EPG de la raíz: texto (una o varias URLs separadas por comas) o array de URLs; las junta con saltos de línea. */
    private fun epgField(root: JSONObject, key: String): String {
        val v = root.opt(key)
        return when (v) {
            is JSONArray -> (0 until v.length()).mapNotNull { v.optString(it).trim().takeIf { u -> u.isNotBlank() } }.joinToString("\n")
            is String -> v.trim()
            else -> ""
        }
    }

    /**
     * Formato de listas públicas como las que sirve tdtchannels.com en su
     * carpeta "lists" (radio.json, y probablemente otras del mismo estilo):
     * raíz objeto con "countries" -> "ambits" (categorías) -> "channels", y
     * cada canal con "logo", "epg_id" y "options" (variantes de stream; nos
     * quedamos con la primera). El EPG, si lo trae, viene en "epg": {"json":
     * "URL"} y apunta a un JSON propio de tdtchannels (no un XMLTV) —
     * EpgRepository detecta solo cuál de los dos formatos es.
     */
    private fun parseTdtChannelsJson(root: JSONObject, countriesJson: JSONArray): PlaylistData {
        val epgUrl = root.optJSONObject("epg")?.optStringOrNull("json")

        val singleCountry = countriesJson.length() <= 1
        val categories = ArrayList<Category>()

        for (i in 0 until countriesJson.length()) {
            val countryObj = countriesJson.optJSONObject(i) ?: continue
            val countryName = countryObj.optString("name").ifBlank { "Sin país" }
            val ambitsJson = countryObj.optJSONArray("ambits") ?: JSONArray()

            for (j in 0 until ambitsJson.length()) {
                val ambitObj = ambitsJson.optJSONObject(j) ?: continue
                val ambitName = ambitObj.optString("name").ifBlank { "Sin categoría" }
                val categoryName = if (singleCountry) ambitName else "$countryName - $ambitName"
                val channelsJson = ambitObj.optJSONArray("channels") ?: JSONArray()

                val streams = ArrayList<Stream>(channelsJson.length())
                for (k in 0 until channelsJson.length()) {
                    val chObj = channelsJson.optJSONObject(k) ?: continue
                    val stream = buildTdtChannelsStream(chObj, categoryName)
                    if (stream != null) streams.add(stream)
                }
                if (streams.isNotEmpty()) {
                    categories.add(Category(categoryName, streams))
                }
            }
        }
        return PlaylistData(categories, epgUrl)
    }

    /**
     * Un canal trae varias "options" (calidades/CDNs alternativos). Nos
     * quedamos con la primera que se pueda reproducir dentro de la app
     * (HLS/DASH/progresivo); si TODAS son de YouTube (format "youtube"),
     * usamos esa igualmente pero marcada como tipo "YOUTUBE", que
     * PlayerActivity abre en la app de YouTube en vez de intentar
     * reproducirla con ExoPlayer (un enlace de YouTube no es un stream
     * directo que ExoPlayer pueda entender).
     *
     * Si el canal trae "referer", se manda como cabecera HTTP Referer: algunos
     * servidores exigen ese dato exacto y si no, rechazan el stream.
     */
    private fun buildTdtChannelsStream(chObj: JSONObject, categoryName: String): Stream? {
        val optionsJson = chObj.optJSONArray("options") ?: return null

        var chosenUrl: String? = null
        var chosenType: String? = null
        for (i in 0 until optionsJson.length()) {
            val opt = optionsJson.optJSONObject(i) ?: continue
            val url = opt.optStringOrNull("url") ?: continue
            val type = tdtChannelsStreamType(opt.optStringOrNull("format").orEmpty())
            if (type != "YOUTUBE") {
                chosenUrl = url
                chosenType = type
                break
            }
            if (chosenUrl == null) {
                // La guardamos como respaldo por si ninguna opción posterior es reproducible.
                chosenUrl = url
                chosenType = type
            }
        }
        val url = chosenUrl ?: return null
        val type = chosenType ?: return null

        val headers = chObj.optStringOrNull("referer")
            ?.let { mapOf("Referer" to it) }
            ?: emptyMap()

        return Stream(
            name = chObj.optString("name").ifBlank { "Sin nombre" },
            type = type,
            url = url,
            icon = chObj.optStringOrNull("logo"),
            category = categoryName,
            headers = headers,
            tvgId = chObj.optStringOrNull("epg_id")
        )
    }

    private fun tdtChannelsStreamType(format: String): String = when {
        format.contains("youtube", ignoreCase = true) -> "YOUTUBE"
        format.contains("hls", ignoreCase = true) ||
            format.contains("m3u8", ignoreCase = true) -> "HLS"
        format.contains("dash", ignoreCase = true) ||
            format.contains("mpd", ignoreCase = true) -> "DASH"
        else -> "PROGRESSIVE"
    }

    // ---------- Listas con raíz "groups" -> "stations" ----------

    /**
     * Otro formato público de lista, con sus propios nombres de campo: raíz
     * objeto con "groups" (cada uno una categoría, con "name" y "stations"),
     * y cada "station" con "name", "image" y "url". Si trae "referer" y/o
     * "userAgent" (sueltos, no anidados en un "headers": {...} como en el
     * formato de más arriba), se mandan como cabeceras HTTP Referer/
     * User-Agent -algunos servidores las exigen para no rechazar el
     * stream-, igual que ya se hace con el "referer" de las listas
     * tdtchannels. El "type" no viene declarado en este formato, así que se
     * adivina de la extensión de la URL, igual que en M3U.
     *
     * Ojo: algunas listas de este estilo incluyen canales cuyo "url" no es
     * el stream en sí, sino una página web que primero hay que abrir para
     * encontrar dentro el vídeo real. Esta app solo reproduce streams
     * directos (DASH/HLS/progresivo): esos canales se cargan igual en la
     * lista, pero no arrancarán al tocarlos.
     */
    private fun parseGroupsStationsJson(root: JSONObject, depth: Int = 0): PlaylistData {
        // Formato .w3u (Wiseplay): "groups" (que pueden anidar más "groups") con sus "stations", y también
        // "stations" sueltas en la raíz. Una estación con "isHost": true no es un canal sino el enlace a otra lista:
        // se abre y se mezcla (hasta 2 niveles y 10 enlaces, para no engancharse con listas que se enlazan en círculo).
        val byName = LinkedHashMap<String, MutableList<Stream>>()
        var hostsOpened = 0

        fun add(categoryName: String, st: Stream) {
            byName.getOrPut(categoryName) { ArrayList() }.add(st)
        }

        fun addStations(stationsJson: JSONArray?, categoryName: String) {
            if (stationsJson == null) return
            for (j in 0 until stationsJson.length()) {
                val stObj = stationsJson.optJSONObject(j) ?: continue
                val url = stObj.optStringOrNull("url") ?: continue
                // isHost + dirección de una PÁGINA (.php/.html…) = canal cuyo vídeo hay que sacar de esa página (ver
                // PageStreamResolver); si no, isHost es el enlace a otra lista.
                val isHost = !isPageUrl(url) && (stObj.optBoolean("isHost", false) ||
                    url.substringBefore('?').lowercase().let { it.endsWith(".w3u") || it.endsWith(".json") })
                if (isHost) {
                    if (depth < 2 && hostsOpened < 10 && (url.startsWith("http://", true) || url.startsWith("https://", true))) {
                        hostsOpened++
                        try {
                            val sub = parseDepth(downloadRaw(url), depth + 1)
                            for (c in sub.categories) for (x in c.streams) add(c.name, x)
                        } catch (e: Exception) {
                            // enlace roto o lento: se salta sin romper el resto de la lista
                        }
                    }
                    continue
                }

                val headers = headersOf(stObj)

                add(
                    categoryName,
                    Stream(
                        name = stObj.optString("name").ifBlank { "Sin nombre" },
                        type = stObj.optStringOrNull("type")?.uppercase()?.takeIf { it == "HLS" || it == "DASH" || it == "PROGRESSIVE" }
                            ?: guessTypeFromUrl(url),
                        url = url,
                        icon = stObj.optStringOrNull("image") ?: stObj.optStringOrNull("logo"),
                        category = categoryName,
                        headers = headers,
                        drm = buildDrmInfo(stObj)
                    )
                )
            }
        }

        fun walk(groupObj: JSONObject, parent: String) {
            val name = groupObj.optString("name").ifBlank { "Sin categoría" }
            val full = if (parent.isEmpty()) name else "$parent › $name"
            addStations(groupObj.optJSONArray("stations"), full)
            val sub = groupObj.optJSONArray("groups")
            if (sub != null) for (i in 0 until sub.length()) sub.optJSONObject(i)?.let { walk(it, full) }
        }

        addStations(root.optJSONArray("stations"), root.optString("name").ifBlank { "Sin categoría" })
        val groupsJson = root.optJSONArray("groups")
        if (groupsJson != null) for (i in 0 until groupsJson.length()) groupsJson.optJSONObject(i)?.let { walk(it, "") }

        val categories = byName.filter { it.value.isNotEmpty() }.map { Category(it.key, it.value) }
        val epgUrl = listOf("epgUrl", "epg_url").map { epgField(root, it) }.firstOrNull { it.isNotBlank() }
            ?: (root.opt("epg") as? String)?.takeIf { it.startsWith("http") }
        return PlaylistData(categories, epgUrl = epgUrl)
    }

    /** Cabeceras de un canal: las del objeto "headers" más los atajos "referer", "userAgent" y "origin". */
    private fun headersOf(o: JSONObject): MutableMap<String, String> {
        val h = LinkedHashMap<String, String>()
        o.optJSONObject("headers")?.toStringMap()?.let { h.putAll(it) }
        (o.optStringOrNull("referer") ?: o.optStringOrNull("referrer"))?.let { h["Referer"] = it }
        (o.optStringOrNull("userAgent") ?: o.optStringOrNull("user_agent") ?: o.optStringOrNull("user-agent"))?.let { h["User-Agent"] = it }
        o.optStringOrNull("origin")?.let { h["Origin"] = it }
        return h
    }

    /** ¿La dirección es una página web (con reproductor dentro) y no una lista ni un stream? Se reproduce buscando el vídeo en ella. */
    private fun isPageUrl(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return listOf(".php", ".html", ".htm", ".asp", ".aspx", ".jsp", ".shtml").any { path.endsWith(it) }
    }

    /** Sin campo "type"/"extension" explícito, se adivina de la URL (igual que en M3U). */
    private fun guessTypeFromUrl(url: String): String = when {
        url.contains(".m3u8", ignoreCase = true) -> "HLS"
        url.contains(".mpd", ignoreCase = true) -> "DASH"
        else -> "PROGRESSIVE"
    }

    /**
     * Como optString(key), pero distingue "no viene" o "viene null explícito"
     * (-> null de Kotlin) de "viene un texto vacío" (-> ""); optString a
     * secas convierte un JSON null en el texto literal "null", lo que
     * rompería los `.takeIf { it.isNotBlank() }` de más arriba.
     */
    private fun JSONObject.optStringOrNull(key: String): String? {
        if (isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() }
    }

    private fun buildDrmInfo(sObj: JSONObject): DrmInfo? {
        val drmScheme = sObj.optString("drm_scheme")
        // Un esquema distinto de clearkey (widevine/playready...) necesita su propio
        // servidor de licencias; no está implementado, así que se ignora sin romper nada.
        if (drmScheme.isNotBlank() && !drmScheme.equals("clearkey", ignoreCase = true)) return null

        val licenseJson = sObj.optString("license_key").takeIf { it.isNotBlank() }

        val drmObj = sObj.optJSONObject("drm")
        val keyId = drmObj?.optString("keyId")?.takeIf { it.isNotBlank() }
            ?: sObj.optString("kid").takeIf { it.isNotBlank() }
        val key = drmObj?.optString("key")?.takeIf { it.isNotBlank() }
            ?: sObj.optString("key").takeIf { it.isNotBlank() }

        if (licenseJson == null && (keyId == null || key == null)) return null
        return DrmInfo(keyId = keyId, key = key, rawLicenseJson = licenseJson)
    }

    private fun JSONObject.toStringMap(): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        val keysIterator = keys()
        while (keysIterator.hasNext()) {
            val k = keysIterator.next()
            map[k] = optString(k)
        }
        return map
    }

    // ---------- M3U / M3U8 extendido ----------

    private fun parseM3u(text: String): PlaylistData {
        var pendingName: String? = null
        var pendingLogo: String? = null
        var pendingGroup: String = "Sin categoría"
        var pendingTvgId: String? = null
        var epgUrl: String? = null
        val byCategory = LinkedHashMap<String, MutableList<Stream>>()

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#EXTM3U", ignoreCase = true)) {
                // "url-tvg"/"x-tvg-url": la guía EPG (XMLTV) de toda la lista.
                // Si trae varias separadas por comas, se guardan todas (EpgRepository las junta).
                epgUrl = (extractAttr(line, "url-tvg") ?: extractAttr(line, "x-tvg-url"))
                    ?.trim()?.takeIf { it.isNotBlank() }
                continue
            }

            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                val commaIndex = line.indexOf(',')
                val attrsPart = if (commaIndex >= 0) line.substring(0, commaIndex) else line
                val titlePart = if (commaIndex >= 0) line.substring(commaIndex + 1).trim() else ""

                pendingLogo = extractAttr(attrsPart, "tvg-logo")
                pendingTvgId = extractAttr(attrsPart, "tvg-id")?.takeIf { it.isNotBlank() }
                pendingGroup = extractAttr(attrsPart, "group-title")?.takeIf { it.isNotBlank() }
                    ?: "Sin categoría"
                pendingName = (extractAttr(attrsPart, "tvg-name")?.takeIf { it.isNotBlank() }
                    ?: titlePart).ifBlank { "Sin nombre" }
            } else if (!line.startsWith("#")) {
                // Cualquier línea que no sea una etiqueta "#..." es la URL del canal.
                val stream = Stream(
                    name = pendingName ?: "Sin nombre",
                    type = guessTypeFromUrl(line),
                    url = line,
                    icon = pendingLogo,
                    category = pendingGroup,
                    tvgId = pendingTvgId
                )
                byCategory.getOrPut(pendingGroup) { mutableListOf() }.add(stream)
                pendingName = null
                pendingLogo = null
                pendingTvgId = null
            }
            // Otras etiquetas (#EXTGRP, #EXTVLCOPT, #EXT-X-..., comentarios) se ignoran.
        }

        val categories = byCategory.map { (name, streams) -> Category(name, streams) }
        return PlaylistData(categories, epgUrl)
    }

    private fun extractAttr(source: String, key: String): String? =
        Regex("$key=\"([^\"]*)\"").find(source)?.groupValues?.get(1)
}
