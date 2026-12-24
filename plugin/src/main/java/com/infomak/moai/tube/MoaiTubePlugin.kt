package com.infomak.moai.tube

import android.content.Context
import android.util.Log
import com.infomak.moai.tube.contract.IYouTubePlugin
import com.liskovsoft.googlecommon.common.helpers.DefaultHeaders
import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup
import com.liskovsoft.mediaserviceinterfaces.data.MediaItem
import com.liskovsoft.mediaserviceinterfaces.data.MediaItemFormatInfo
import com.liskovsoft.mediaserviceinterfaces.data.SearchOptions
import com.liskovsoft.sharedutils.okhttp.OkHttpManager
import com.liskovsoft.sharedutils.prefs.GlobalPreferences
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager
import com.liskovsoft.youtubeapi.service.data.YouTubeMediaItemFormatInfo
import com.liskovsoft.youtubeapi.service.internal.MediaServiceData
import com.liskovsoft.youtubeapi.videoinfo.V2.VideoInfoService
import com.liskovsoft.youtubeapi.videoinfo.models.VideoInfo
import okhttp3.ConnectionSpec
import okhttp3.Protocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Implementación del plugin `moai_tube` sobre MediaServiceCore (MIT).
 *
 * - Activa `FORMATS_EXTENDED_HLS` y rota clientes de MediaServiceCore
 *   (`TV_SAMSUNG` DASH, `VISIONOS` HLS, `TV_DOWNGRADED`, `IOS`, `ANDROID_VR`)
 *   para obtener calidades HD/1080p/4K reproducibles por Media3 (sin SABR).
 * - Expone búsqueda, sugerencias por video (sin cuenta), catálogo de canal
 *   y feed cronológico por RSS con fecha exacta de publicación.
 */
class MoaiTubePlugin : IYouTubePlugin {

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var preferredClientName: String? = null

    private val channelCursors = java.util.concurrent.ConcurrentHashMap<String, MediaGroup>()
    private val searchCursors = java.util.concurrent.ConcurrentHashMap<String, MediaGroup>()
    @Volatile
    private var homeExecutor: ExecutorService? = null

    private fun getHomeExecutor(): ExecutorService {
        val current = homeExecutor
        if (current != null && !current.isShutdown) return current
        return synchronized(this) {
            val again = homeExecutor
            if (again != null && !again.isShutdown) {
                again
            } else {
                Executors.newFixedThreadPool(4).also { homeExecutor = it }
            }
        }
    }

    // AppClient (enum de MediaServiceCore) no está expuesto en los AAR como API
    // pública, así que se resuelve por reflexión (cacheada). Si una versión
    // futura del motor cambia el paquete o la firma de getVideoInfo, esto falla
    // en runtime: revisar acá al actualizar los .aar de `libs/`.
    private val appClientClass: Class<*> by lazy {
        Class.forName("com.liskovsoft.youtubeapi.common.helpers.AppClient")
    }

    private val appClientValueOf by lazy {
        appClientClass.getMethod("valueOf", String::class.java)
    }

    private val getVideoInfoMethod by lazy {
        VideoInfoService::class.java.getMethod(
            "getVideoInfo",
            appClientClass,
            String::class.java,
            String::class.java,
        )
    }

    override fun pluginVersion(): String = PLUGIN_VERSION

    override fun init(context: Context, pluginDir: File) {
        val app = context.applicationContext ?: context
        appContext = app
        PluginAssets.pluginDir = pluginDir
        useStandardConnection()
        val prefs = GlobalPreferences.instance(app)
        val sysLocale = Locale.getDefault()
        val country = if (sysLocale.language.equals("es", ignoreCase = true) && sysLocale.country.length == 2) {
            sysLocale.country.uppercase(Locale.US)
        } else {
            "AR"
        }
        prefs.preferredLanguage = "es"
        prefs.preferredCountry = country

        val data = MediaServiceData.instance()
        data.setFormatEnabled(MediaServiceData.FORMATS_EXTENDED_HLS, true)
        initialized = true
        Log.i(TAG, "MoaiTubePlugin v$PLUGIN_VERSION listo (hl=es gl=$country, pluginDir=${pluginDir.absolutePath})")
    }

    /**
     * El motor fuerza HTTP/1.1 y una lista de cifrados propia; YouTube rechaza
     * esa conexión ("confirma que no eres un bot") aunque la sesión sea buena.
     * Se vuelve a lo estándar de OkHttp, antes de que el motor arme Retrofit
     * con este cliente. `mClient` es privado: si cambia al actualizar los
     * `.aar`, queda avisado en el log y el plugin sigue como antes.
     */
    private fun useStandardConnection() {
        try {
            val manager = OkHttpManager.instance()
            val client = manager.client.newBuilder()
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT))
                .build()
            OkHttpManager::class.java.getDeclaredField("mClient")
                .apply { isAccessible = true }
                .set(manager, client)
        } catch (e: ReflectiveOperationException) {
            Log.e(TAG, "No se pudo usar la conexión estándar", e)
        }
    }

    override fun resolve(videoId: String): String {
        val ctx = requireContext()
        val videoInfoService = VideoInfoService.instance()

        var bestInfo: MediaItemFormatInfo? = null
        var bestSubtitlesInfo: MediaItemFormatInfo? = null
        val triedClients = HashSet<String>()
        val order = buildList {
            preferredClientName?.let { add(it) }
            for (name in HD_CLIENTS) {
                if (name !in this) add(name)
            }
        }

        for (clientName in order) {
            triedClients.add(clientName)
            try {
                val clientObj = appClientValueOf.invoke(null, clientName) ?: continue
                val videoInfo = getVideoInfoMethod.invoke(
                    videoInfoService,
                    clientObj,
                    videoId,
                    null,
                ) as? VideoInfo ?: continue
                val info = YouTubeMediaItemFormatInfo.from(videoInfo) ?: continue
                if (!info.subtitles.isNullOrEmpty() && bestSubtitlesInfo == null) {
                    bestSubtitlesInfo = info
                }
                if (info.isUnplayable) {
                    Log.w(TAG, "resolve($videoId) $clientName unplayable: ${info.playabilityReason}")
                    if (bestInfo == null) bestInfo = info
                    continue
                }
                val hasDash = info.containsDashFormats()
                val hasHls = info.containsHlsUrl()
                Log.i(
                    TAG,
                    "resolve($videoId) $clientName (${info.clientInfo?.clientName}): " +
                        "dash=$hasDash hls=$hasHls sabr=${info.containsSabrFormats()} " +
                        "url=${info.containsUrlFormats()} adapt=${info.adaptiveFormats?.size ?: 0} " +
                        "subs=${info.subtitles?.size ?: 0}",
                )
                if (hasHls) {
                    bestInfo = info
                    preferredClientName = clientName
                    break
                }
                if (hasDash && (bestInfo == null || bestInfo.isUnplayable || !bestInfo.containsDashFormats())) {
                    bestInfo = info
                    preferredClientName = clientName
                } else if (bestInfo == null || bestInfo.isUnplayable) {
                    bestInfo = info
                }
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                Log.w(TAG, "resolve($videoId) $clientName falló: ${cause.javaClass.simpleName}: ${cause.message}")
            }
        }

        val info = bestInfo ?: return errorJson("sin respuesta de YouTube")
        if (!info.isUnplayable && info.subtitles.isNullOrEmpty() && bestSubtitlesInfo == null) {
            bestSubtitlesInfo = fetchFallbackSubtitles(videoInfoService, videoId, triedClients)
        }
        return buildResolveJson(ctx, videoId, info, bestSubtitlesInfo ?: info)
    }

    /**
     * Algunos clientes HLS (p. ej. VISIONOS) devuelven `captions = 0` aunque el
     * video sí tenga subtítulos. En ese caso consultamos un cliente con captions
     * (IOS / ANDROID_VR) sólo para recuperar las pistas WebVTT sin perder el HLS.
     */
    private fun fetchFallbackSubtitles(
        videoInfoService: VideoInfoService,
        videoId: String,
        alreadyTried: Set<String>,
    ): MediaItemFormatInfo? {
        for (clientName in SUBTITLE_FALLBACK_CLIENTS) {
            if (clientName in alreadyTried) continue
            try {
                val clientObj = appClientValueOf.invoke(null, clientName) ?: continue
                val videoInfo = getVideoInfoMethod.invoke(
                    videoInfoService,
                    clientObj,
                    videoId,
                    null,
                ) as? VideoInfo ?: continue
                val info = YouTubeMediaItemFormatInfo.from(videoInfo) ?: continue
                if (!info.subtitles.isNullOrEmpty()) {
                    Log.i(TAG, "resolve($videoId) subtítulos recuperados vía $clientName (${info.subtitles?.size})")
                    return info
                }
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                Log.w(TAG, "resolve($videoId) fallback subtítulos $clientName falló: ${cause.message}")
            }
        }
        return null
    }

    private fun buildResolveJson(
        ctx: Context,
        videoId: String,
        info: MediaItemFormatInfo,
        subtitlesInfo: MediaItemFormatInfo,
    ): String {
        val clientName = info.clientInfo?.clientName ?: "unknown"
        val userAgent = info.clientInfo?.userAgent?.takeIf { it.isNotBlank() }
            ?: DefaultHeaders.APP_USER_AGENT
        val summary = "client=$clientName dash=${info.containsDashFormats()} " +
            "sabr=${info.containsSabrFormats()} hls=${info.containsHlsUrl()} " +
            "url=${info.containsUrlFormats()} adaptativos=${info.adaptiveFormats?.size ?: 0} " +
            "directos=${info.urlFormats?.size ?: 0} unplayable=${info.isUnplayable} " +
            "motivo=${info.playabilityReason}"

        val out = JSONObject()
            .put("videoId", videoId)
            .put("title", info.title ?: "")
            .put("author", info.author ?: "")
            .put("channelId", info.channelId ?: "")
            .put("client", clientName)
            .put("summary", summary)
            .put("headers", JSONObject().put("User-Agent", userAgent))
            .put("subtitles", buildSubtitlesJson(subtitlesInfo))

        if (info.isUnplayable) {
            return out.put("error", info.playabilityReason ?: "no se puede reproducir").toString()
        }

        // Preferimos HLS (FORMATS_EXTENDED_HLS) sobre DASH: en YouTube 2025/2026
        // los streams DASH de ANDROID_VR sin PoToken devuelven HTTP 403 a los 60 s,
        // mientras que HLS reproduce videos largos completos en HD sin cortes.
        if (info.containsHlsUrl()) {
            val maxQuality = if (info.isLive) {
                "live"
            } else {
                info.adaptiveFormats
                    ?.filter { !it.qualityLabel.isNullOrBlank() }
                    ?.maxByOrNull { it.height }
                    ?.qualityLabel
                    ?: "HD"
            }
            return out
                .put("url", info.hlsManifestUrl)
                .put("kind", "hls")
                .put("quality", maxQuality)
                .toString()
        }

        if (info.containsDashFormats()) {
            val file = File(ctx.cacheDir, "moai_tube_$videoId.mpd")
            info.createMpdStream()?.use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            if (file.isFile && file.length() > 0) {
                val maxQuality = info.adaptiveFormats
                    ?.filter { !it.qualityLabel.isNullOrBlank() }
                    ?.maxByOrNull { it.height }
                    ?.qualityLabel
                    ?: "HD"
                return out
                    .put("url", "file://${file.absolutePath}")
                    .put("kind", "dash")
                    .put("quality", maxQuality)
                    .toString()
            }
        }

        val direct = info.urlFormats?.firstOrNull { !it.url.isNullOrEmpty() }
        if (direct != null) {
            return out
                .put("url", direct.url)
                .put("kind", "direct")
                .put("quality", direct.qualityLabel ?: "360p")
                .toString()
        }

        return out.put("error", "sin formatos reproducibles por Media3").toString()
    }

    override fun search(query: String): String {
        requireContext()
        val content = YouTubeServiceManager.instance().contentService
        val rawArg = query.trim()

        // Paginación bajo demanda: "<query>|next" continúa el MediaGroup cacheado.
        if (rawArg.endsWith("|next")) {
            val qKey = rawArg.removeSuffix("|next").trim()
            val prev = searchCursors[qKey]
            if (prev == null || prev.nextPageKey.isNullOrEmpty()) {
                searchCursors.remove(qKey)
                return JSONObject()
                    .put("query", qKey)
                    .put("hasMore", false)
                    .put("items", JSONArray())
                    .toString()
            }
            val next = runCatching { content.continueGroup(prev) }.getOrNull()
            val items = JSONArray()
            for (item in next?.mediaItems.orEmpty()) {
                if (!item.videoId.isNullOrEmpty()) {
                    items.put(itemToJson(item))
                }
            }
            val hasMore = next != null && !next.nextPageKey.isNullOrEmpty() && items.length() > 0
            if (hasMore && next != null) {
                searchCursors[qKey] = next
            } else {
                searchCursors.remove(qKey)
            }
            return JSONObject()
                .put("query", qKey)
                .put("hasMore", hasMore)
                .put("items", items)
                .toString()
        }

        val groups = content.getSearch(rawArg).orEmpty()
        val items = JSONArray()
        for (group in groups) {
            for (item in group.mediaItems.orEmpty()) {
                if (!item.videoId.isNullOrEmpty()) {
                    items.put(itemToJson(item))
                }
            }
        }
        val cursorGroup = groups.firstOrNull { !it.nextPageKey.isNullOrEmpty() }
        val hasMore = cursorGroup != null && !cursorGroup.nextPageKey.isNullOrEmpty()
        if (hasMore && cursorGroup != null) {
            searchCursors[rawArg] = cursorGroup
        } else {
            searchCursors.remove(rawArg)
        }
        return JSONObject()
            .put("query", rawArg)
            .put("hasMore", hasMore)
            .put("items", items)
            .toString()
    }

    override fun suggestions(videoId: String): String {
        requireContext()
        val meta = YouTubeServiceManager.instance().mediaItemService.getMetadata(videoId)
            ?: return JSONObject().put("rows", JSONArray()).toString()
        val rows = groupsToJson(meta.suggestions.orEmpty())
        return JSONObject()
            .put("videoId", videoId)
            .put("title", meta.title ?: "")
            .put("author", meta.author ?: "")
            .put("channelId", meta.channelId ?: "")
            .put("rows", rows)
            .toString()
    }

    override fun channelFeed(channelIds: List<String>, filterShorts: Boolean): String {
        requireContext()
        val cleanIds = channelIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanIds.isEmpty()) {
            return JSONObject().put("items", JSONArray()).toString()
        }
        val content = YouTubeServiceManager.instance().contentService
        val feed = content.getRssFeed(*cleanIds.toTypedArray())
        val items = JSONArray()
        for (item in feed?.mediaItems.orEmpty()) {
            if (item.videoId.isNullOrEmpty()) continue
            if (filterShorts && item.isShorts) continue
            items.put(itemToJson(item))
        }
        return JSONObject().put("items", items).toString()
    }

    override fun channelVideos(channelId: String): String {
        requireContext()
        val content = YouTubeServiceManager.instance().contentService
        val rawArg = channelId.trim()

        // Paginación bajo demanda: "<channelId>|next" continúa el MediaGroup cacheado.
        if (rawArg.endsWith("|next")) {
            val cid = rawArg.removeSuffix("|next").trim()
            val prev = channelCursors[cid]
            if (prev == null || prev.nextPageKey.isNullOrEmpty()) {
                channelCursors.remove(cid)
                return JSONObject()
                    .put("channelId", cid)
                    .put("hasMore", false)
                    .put("rows", JSONArray())
                    .toString()
            }
            val next = runCatching { content.continueGroup(prev) }.getOrNull()
            val hasMore = next != null && !next.nextPageKey.isNullOrEmpty() && !next.mediaItems.isNullOrEmpty()
            if (hasMore && next != null) {
                channelCursors[cid] = next
            } else {
                channelCursors.remove(cid)
            }
            return JSONObject()
                .put("channelId", cid)
                .put("hasMore", hasMore)
                .put("rows", groupsToJson(listOfNotNull(next)))
                .toString()
        }

        // Resolución del channelId real si el video original no lo traía ("video:<videoId>").
        var actualChannelId = rawArg
        var resolvedChannelName = ""
        var channelAvatar = ""
        if (rawArg.startsWith("video:")) {
            val vid = rawArg.removePrefix("video:").trim()
            if (vid.isNotEmpty()) {
                val meta = runCatching {
                    YouTubeServiceManager.instance().mediaItemService.getMetadata(vid)
                }.getOrNull()
                actualChannelId = meta?.channelId?.trim().orEmpty()
                resolvedChannelName = meta?.author?.trim().orEmpty()
                channelAvatar = meta?.authorImageUrl?.trim().orEmpty()
            } else {
                actualChannelId = ""
            }
        }

        if (actualChannelId.isEmpty()) {
            return JSONObject()
                .put("channelId", "")
                .put("channelName", resolvedChannelName)
                .put("hasMore", false)
                .put("rows", JSONArray())
                .toString()
        }

        // 1) Preferimos la pestaña completa de Videos del canal (getChannelSortingOptionsObserve),
        //    que pagina todos los videos del canal con continueGroup().
        val sortGroups = runCatching {
            content.getChannelSortingOptionsObserve(actualChannelId).blockingFirst(emptyList())
        }.getOrNull().orEmpty()
        val uploadsGroup = sortGroups.firstOrNull { !it.mediaItems.isNullOrEmpty() }

        val resultGroups: List<MediaGroup>
        val cursorGroup: MediaGroup?
        if (uploadsGroup != null) {
            resultGroups = listOf(uploadsGroup)
            cursorGroup = uploadsGroup
        } else {
            val fallback = runCatching {
                content.getChannelObserve(actualChannelId).blockingFirst(emptyList())
            }.getOrNull().orEmpty()
            resultGroups = fallback
            cursorGroup = fallback.firstOrNull { !it.nextPageKey.isNullOrEmpty() }
        }

        val hasMore = cursorGroup != null && !cursorGroup.nextPageKey.isNullOrEmpty()
        if (hasMore && cursorGroup != null) {
            channelCursors[actualChannelId] = cursorGroup
        } else {
            channelCursors.remove(actualChannelId)
        }

        // Avatar y nombre real del canal (header): el metadata de cualquier
        // video los trae en authorImageUrl y author. Si faltó alguno (p. ej.
        // cuando se consultó por channelId directo), lo pedimos del primer
        // video del canal para no depender de los badges de la grilla (4K, HD).
        if (channelAvatar.isEmpty() || resolvedChannelName.isEmpty()) {
            val firstVideoId = resultGroups.firstNotNullOfOrNull { g ->
                g.mediaItems?.firstOrNull { !it.videoId.isNullOrEmpty() }?.videoId
            }
            if (!firstVideoId.isNullOrEmpty()) {
                val meta = runCatching {
                    YouTubeServiceManager.instance().mediaItemService
                        .getMetadata(firstVideoId)
                }.getOrNull()
                if (channelAvatar.isEmpty()) {
                    channelAvatar = meta?.authorImageUrl?.trim().orEmpty()
                }
                if (resolvedChannelName.isEmpty()) {
                    resolvedChannelName = meta?.author?.trim().orEmpty()
                }
            }
        }

        return JSONObject()
            .put("channelId", actualChannelId)
            .put("channelName", resolvedChannelName)
            .put("channelAvatar", channelAvatar)
            .put("hasMore", hasMore)
            .put("rows", groupsToJson(resultGroups))
            .toString()
    }

    override fun home(fallbackQueries: List<String>?): String {
        requireContext()
        val content = YouTubeServiceManager.instance().contentService
        fun isEmpty(g: List<MediaGroup>?) = g.isNullOrEmpty() || g.all { it.mediaItems.isNullOrEmpty() }

        val cleanQueries = fallbackQueries?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (cleanQueries.isNotEmpty()) {
            return homeFromQueriesParallel(content, cleanQueries)
        }

        var groups: List<MediaGroup>? = runCatching { content.home }.getOrNull()
        if (isEmpty(groups)) {
            groups = runCatching {
                content.trendingObserve.blockingFirst(emptyList())
            }.getOrNull()
        }
        if (isEmpty(groups)) {
            return homeFromQueriesParallel(content, DEFAULT_FALLBACK_QUERIES)
        }
        return JSONObject()
            .put("rows", groupsToJson(groups.orEmpty()))
            .toString()
    }

    private fun homeFromQueriesParallel(
        content: com.liskovsoft.mediaserviceinterfaces.ContentService,
        queries: List<String>,
    ): String {
        val todayTop = SearchOptions.UPLOAD_DATE_TODAY or SearchOptions.SORT_BY_VIEW_COUNT
        val weekTop = SearchOptions.UPLOAD_DATE_THIS_WEEK or SearchOptions.SORT_BY_VIEW_COUNT

        val executor = getHomeExecutor()
        val futures = queries.map { q ->
            executor.submit(
                Callable<Pair<String, MediaGroup?>> {
                    val todayGroup = runCatching {
                        content.getSearch(q, todayTop)?.firstOrNull { !it.mediaItems.isNullOrEmpty() }
                    }.getOrNull()
                    val picked = if (todayGroup != null && (todayGroup.mediaItems?.size ?: 0) >= 6) {
                        todayGroup
                    } else {
                        runCatching {
                            content.getSearch(q, weekTop)?.firstOrNull { !it.mediaItems.isNullOrEmpty() }
                        }.getOrNull() ?: todayGroup
                    }
                    q to picked
                },
            )
        }

        val rows = JSONArray()
        for (future in futures) {
            val (q, group) = runCatching { future.get() }.getOrNull() ?: continue
            if (group == null) continue
            val items = JSONArray()
            for (item in group.mediaItems.orEmpty()) {
                if (!item.videoId.isNullOrEmpty()) {
                    items.put(itemToJson(item))
                }
            }
            if (items.length() > 0) {
                rows.put(
                    JSONObject()
                        .put("title", group.title ?: "")
                        .put("query", q)
                        .put("items", items),
                )
            }
        }
        return JSONObject().put("rows", rows).toString()
    }

    override fun shutdown() {
        channelCursors.clear()
        searchCursors.clear()
        homeExecutor?.shutdownNow()
        homeExecutor = null
        initialized = false
        appContext = null
        PluginAssets.pluginDir = null
    }

    private fun requireContext(): Context {
        return appContext ?: throw IllegalStateException("MoaiTubePlugin no inicializado (llamar init primero)")
    }

    private fun groupsToJson(groups: List<MediaGroup>): JSONArray {
        val rows = JSONArray()
        for (group in groups) {
            val items = JSONArray()
            for (item in group.mediaItems.orEmpty()) {
                if (!item.videoId.isNullOrEmpty()) {
                    items.put(itemToJson(item))
                }
            }
            if (items.length() > 0) {
                rows.put(
                    JSONObject()
                        .put("title", group.title ?: "")
                        .put("items", items),
                )
            }
        }
        return rows
    }

    private fun itemToJson(item: MediaItem): JSONObject {
        val pubMs = item.publishedDate
        val pubIso = if (pubMs > 0L) formatIsoUtc(pubMs) else ""
        return JSONObject()
            .put("videoId", item.videoId ?: "")
            .put("title", item.title ?: "")
            .put("author", item.author ?: "")
            .put("channelId", item.channelId ?: "")
            .put("thumb", item.cardImageUrl ?: "")
            .put("durationMs", item.durationMs)
            .put("live", item.isLive)
            .put("shorts", item.isShorts)
            .put("badge", item.badgeText ?: "")
            .put("publishedDate", pubMs)
            .put("publishedIso", pubIso)
    }

    private fun formatIsoUtc(epochMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(epochMs))
    }

    private data class SubTrack(
        val name: String,
        val language: String,
        val url: String,
        val isAuto: Boolean,
        val isTranslatable: Boolean,
        val priority: Int,
    )

    private fun buildSubtitlesJson(info: MediaItemFormatInfo): JSONArray {
        val arr = JSONArray()
        val subs = info.subtitles.orEmpty()
        if (subs.isEmpty()) return arr

        val seenKeys = HashSet<String>()
        val tracks = ArrayList<SubTrack>()
        var hasSpanish = false

        for (sub in subs) {
            val rawUrl = sub.baseUrl?.trim().orEmpty()
            if (rawUrl.isEmpty()) continue
            // MediaServiceCore sintetiza ~150 pistas traducidas con `tlang=`,
            // que YouTube rechaza con HTTP 429: solo dejamos pistas nativas.
            if (rawUrl.contains("tlang=", ignoreCase = true)) continue
            val vttUrl = ensureVttFormat(rawUrl)
            val lang = sub.languageCode?.trim().orEmpty()
            val langLower = lang.lowercase(Locale.US)
            val name = sub.name?.trim().takeIf { !it.isNullOrEmpty() } ?: lang.ifEmpty { "Subtítulos" }
            val nameLower = name.lowercase(Locale.US)
            val isAuto = rawUrl.contains("kind=asr", ignoreCase = true) ||
                nameLower.contains("auto") ||
                nameLower.contains("generad")
            val key = "$langLower|$nameLower"
            if (!seenKeys.add(key)) continue

            val isEs = langLower == "es" || langLower.startsWith("es-") || langLower.startsWith("es_")
            val isEn = langLower == "en" || langLower.startsWith("en-") || langLower.startsWith("en_")
            if (isEs) hasSpanish = true

            val priority = when {
                isEs && !isAuto -> 0
                isEs -> 1
                isEn && !isAuto -> 2
                isEn -> 3
                !isAuto -> 4
                else -> 5
            }
            tracks.add(
                SubTrack(
                    name = name,
                    language = lang,
                    url = vttUrl,
                    isAuto = isAuto,
                    isTranslatable = sub.isTranslatable,
                    priority = priority,
                ),
            )
        }

        if (tracks.isEmpty()) return arr
        tracks.sortBy { it.priority }

        // Si no hay pista nativa en español, ofrecer Español traducido en cliente
        // (YouTube responde HTTP 429 a `&tlang=es` en /api/timedtext).
        if (!hasSpanish) {
            val source = tracks.firstOrNull { it.isTranslatable } ?: tracks.first()
            val encodedSrc = URLEncoder.encode(source.url, "UTF-8")
            arr.put(
                JSONObject()
                    .put("name", "Español (traducido)")
                    .put("language", "es")
                    .put("url", "moai-translate://es?src=$encodedSrc")
                    .put("mimeType", "text/vtt"),
            )
        }

        for (t in tracks) {
            arr.put(
                JSONObject()
                    .put("name", t.name)
                    .put("language", t.language)
                    .put("url", t.url)
                    .put("mimeType", "text/vtt"),
            )
        }
        return arr
    }

    private fun ensureVttFormat(url: String): String {
        val cleaned = url.replace(Regex("([?&])fmt=[^&]*"), "$1fmt=vtt")
        if (cleaned.contains("fmt=vtt")) return cleaned
        val sep = if (cleaned.contains("?")) "&" else "?"
        return "${cleaned}${sep}fmt=vtt"
    }

    private fun errorJson(message: String): String =
        JSONObject().put("error", message).toString()

    companion object {
        private const val TAG = "MoaiTubePlugin"

        /** Mantener sincronizado con `version` en `build.gradle.kts` (raíz). */
        const val PLUGIN_VERSION = "1.0.16"

        // Clientes de MediaServiceCore probados directo contra VideoInfoService
        // (sin pasar por la caché de FormatInfoWrapper) para obtener DASH/HLS HD.
        // IOS va antes que VISIONOS porque ambos dan HLS pero IOS incluye captionTracks.
        private val HD_CLIENTS = listOf(
            "IOS",
            "ANDROID_VR",
            "VISIONOS",
            "TV_SAMSUNG",
            "TV_DOWNGRADED",
            "WEB_EMBED",
            "TV",
        )

        private val SUBTITLE_FALLBACK_CLIENTS = listOf(
            "IOS",
            "ANDROID_VR",
        )

        private val DEFAULT_FALLBACK_QUERIES = listOf(
            "música argentina",
            "noticias hoy",
            "recetas fáciles",
            "fútbol resumen",
        )
    }
}
