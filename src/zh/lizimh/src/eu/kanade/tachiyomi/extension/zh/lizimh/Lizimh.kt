package eu.kanade.tachiyomi.extension.zh.lizimh

import android.text.InputType
import android.util.Base64
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.call
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.aesDecrypt
import keiyoushi.utils.aesEcb
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.intOrNull
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.md5
import keiyoushi.utils.parseAs
import keiyoushi.utils.stringOrNull
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.tryParse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import java.io.IOException
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

@Source
abstract class Lizimh :
    KeiSource(),
    ConfigurableSource {

    private val preferences by getPreferencesLazy()

    @Volatile
    private var apiBase: String = DEFAULT_API

    @Volatile
    private var plainImageHost: String = DEFAULT_PLAIN_IMAGE_HOST

    @Volatile
    private var cfImageHost: String = DEFAULT_CF_IMAGE_HOST

    @Volatile
    private var imageHosts: Set<String> = BUILTIN_IMAGE_HOSTS

    @Volatile
    private var lastDiscoveryAt: Long = 0L

    private val discoveryMutex = Mutex()

    override val supportsFilterFetching = true

    override val imageFetch: Fetch = Fetch.NONE

    override fun getHomeUrl(): String = HOME_PAGE

    override fun getMangaUrl(manga: SManga): String = HOME_PAGE

    override fun getChapterUrl(chapter: SChapter): String = HOME_PAGE

    override fun Headers.Builder.configureHeaders() = apply {
        set("User-Agent", API_USER_AGENT)
        removeAll("Referer")
    }

    override fun OkHttpClient.Builder.configureClient() = apply {
        addInterceptor { chain ->
            val request = chain.request()
            if (request.url.host in imageHosts) {
                chain.proceed(
                    request.newBuilder()
                        .header("User-Agent", IMAGE_USER_AGENT)
                        .header("Referer", IMAGE_REFERER)
                        .build(),
                )
            } else {
                chain.proceed(request)
            }
        }
    }

    override suspend fun fetchFilterData(): JsonElement {
        val data = apiCall("/app/api/configv3", configParams())
        updateImageHosts(data)
        return data
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val tags = runCatching {
            data?.jsonObject?.get("cfg_general")?.jsonObject?.get("category_tabs")?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?.map(String::trim)
                ?.filter(String::isNotEmpty)
                ?.distinct()
        }.getOrNull().orEmpty().ifEmpty { FALLBACK_TAGS }
        return FilterList(
            Filter.Header("关键词搜索会忽略地区和题材筛选"),
            BrowseFilter(),
            TagFilter(tags),
        )
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        if (page > 1) return MangasPage(emptyList(), false)
        return MangasPage(popularComics(), false)
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val data = apiCall("/app/api/category/list", listOf("page" to page.coerceAtLeast(1).toString()))
            .parseAs<CategoryData>()
        return categoryPage(data)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val keyword = query.trim()
        if (keyword.isNotEmpty()) {
            if (page > 1) return MangasPage(emptyList(), false)
            val data = apiCall("/app/api/search/full", listOf("q" to keyword)).parseAs<SearchData>()
            return MangasPage(data.comics.map { it.toSManga(::absImage) }, false)
        }

        val browse = filters.firstInstanceOrNull<BrowseFilter>()?.mode ?: BROWSE_POPULAR
        if (browse == BROWSE_POPULAR) {
            if (page > 1) return MangasPage(emptyList(), false)
            return MangasPage(popularComics(), false)
        }

        val params = mutableListOf("page" to page.coerceAtLeast(1).toString())
        when (browse) {
            BROWSE_COMIC, BROWSE_JAPAN, BROWSE_KOREA, BROWSE_US, BROWSE_FEATURED -> {
                params += "class" to (browse - BROWSE_COMIC + 1).toString()
            }
        }
        filters.firstInstanceOrNull<TagFilter>()?.selectedTag?.let { params += "tag" to it }
        val data = apiCall("/app/api/category/list", params).parseAs<CategoryData>()
        return categoryPage(data)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val detail = apiCall("/app/api/v2/detail/${manga.url}").parseAs<DetailDto>()
        val updated = detail.toSManga(::absImage)
        val updatedChapters = detail.chapters
            .map { it.toSChapter(::parseChapterDate) }
            .sortedByDescending { it.memo["order"]?.intOrNull ?: 0 }
        return SMangaUpdate(updated, updatedChapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterId = chapter.url
        val cover = chapter.memo["cover"]?.stringOrNull.orEmpty()
        val image = parseImageValue(cover)
        val legacy = !image.jp && image.absolute == null && LEGACY_PATH_REGEX.matches(image.path)

        var token: String? = null
        var officialError: Throwable? = null
        try {
            token = ensureToken(forceRefresh = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            officialError = e
        }

        if (token != null) {
            try {
                return officialPages(chapterId, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiAuthException) {
                officialError = e
                if (hasCredentials()) {
                    try {
                        val refreshed = ensureToken(forceRefresh = true)
                        if (refreshed != null) return officialPages(chapterId, refreshed)
                    } catch (retry: CancellationException) {
                        throw retry
                    } catch (retry: Exception) {
                        officialError = retry
                    }
                }
            } catch (e: Exception) {
                officialError = e
            }
        }

        if (!legacy) {
            val reason = officialError?.message?.takeIf(String::isNotBlank)
            throw IOException(
                "这一章使用新版图片清单，需要登录栗子账号并从官方接口取图。" +
                    (reason?.let { "失败原因：$it。" } ?: "") +
                    "登录后还须在官方 App 完成当日广告任务解锁；旧格式章节无需登录。",
            )
        }

        val match = LEGACY_PATH_REGEX.matchEntire(image.path)
            ?: throw IOException("这一章封面没有可用于游客探测的目录信息，请登录官方账号后重试")
        val pages = probePages(match.groupValues[1], match.groupValues[3])
        if (pages.isNotEmpty()) return pages.mapIndexed { index, url -> Page(index, imageUrl = url) }

        val reason = officialError?.message?.takeIf(String::isNotBlank)
        throw IOException(
            "这一章图片探测失败，图床可能暂时不可用或章节已下架。" +
                (reason?.let { "官方清单获取失败：$it" } ?: "可稍后重试，或登录后在官方 App 解锁阅读权限。"),
        )
    }

    override fun getImageRequest(page: Page): Request {
        val url = checkNotNull(page.imageUrl)
        val builder = Request.Builder().url(url)
        if (url.toHttpUrl().host == GIMG3_HOST) {
            builder.header("User-Agent", API_USER_AGENT)
        } else {
            builder.header("User-Agent", IMAGE_USER_AGENT)
            builder.header("Referer", IMAGE_REFERER)
        }
        return builder.build()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_MIRROR
            title = "镜像站点"
            entries = arrayOf(
                "自动选择（主站优先）",
                "主站：mh.lizimh.net",
                "备用站：cdn.xn--49sp21ev1t.com",
            )
            entryValues = arrayOf(PREF_MIRROR_AUTO, PREF_MIRROR_PRIMARY, PREF_MIRROR_BACKUP)
            summary = "访问失败时自动尝试另一个入口"
            setDefaultValue(PREF_MIRROR_AUTO)
            setOnPreferenceChangeListener { _, newValue ->
                apiBase = when (newValue) {
                    PREF_MIRROR_BACKUP -> BACKUP_API
                    PREF_MIRROR_PRIMARY -> DEFAULT_API
                    else -> DEFAULT_API
                }
                lastDiscoveryAt = 0L
                true
            }
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_EMAIL
            title = "用户名"
            summary = "新版图片章节需要登录；扩展会在官方提示阅读时长不足时自动登记广告奖励，无需手动观看广告"
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_PASSWORD
            title = "密码"
            summary = "只保存在本机扩展设置，只发送到栗子 HTTPS API"
            setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_TOKEN
            title = "官方凭证 authorization（选填）"
            summary = "可手填官方 App 的 authorization 值；登录成功后会自动保存，过期时若已填账号密码会自动重登"
        }.let(screen::addPreference)
    }

    private suspend fun popularComics(): List<SManga> {
        val data = apiCall("/app/api/rank/list").parseAs<RankData>()
        return data.groups.asSequence()
            .flatMap { it.comics.asSequence() }
            .distinctBy { it.id }
            .map { it.toSManga(::absImage) }
            .toList()
    }

    private fun categoryPage(data: CategoryData): MangasPage {
        val comics = data.comics.map { it.toSManga(::absImage) }
        return MangasPage(comics, comics.size >= PAGE_SIZE)
    }

    private suspend fun officialPages(chapterId: String, token: String): List<Page> {
        val data = try {
            apiCall("/app/api/chapter/v3/$chapterId", token = token).parseAs<ChapterPagesDto>()
        } catch (e: ApiBusinessException) {
            if (!isReadingTimeError(e) || !autoUnlockReading(token)) throw e
            apiCall("/app/api/chapter/v3/$chapterId", token = token).parseAs<ChapterPagesDto>()
        }
        val pages = data.pics.map(::absImage).filter(String::isNotBlank)
        if (pages.isEmpty()) throw ApiBusinessException("官方接口没有返回图片清单，可能该章需要 VIP/付费或账号未解锁")
        return pages.mapIndexed { index, url -> Page(index, imageUrl = url) }
    }

    private fun isReadingTimeError(error: ApiBusinessException): Boolean {
        val message = error.message.orEmpty()
        return "阅读时间" in message || "阅读时长" in message || "观看广告" in message
    }

    private suspend fun autoUnlockReading(token: String): Boolean {
        val progress = runCatching {
            apiCall("/app/api/ad/reward/progress", token = token).parseAs<AdProgressDto>()
        }.getOrNull() ?: return false
        if (progress.remainingSeconds > 0L) return true
        if (progress.remainingCount <= 0) return false

        val waitSeconds = progress.cooldownUntil - Clock.System.now().epochSeconds
        if (waitSeconds > 0) {
            if (waitSeconds > MAX_AD_CLAIM_WAIT_SECONDS) return false
            delay((waitSeconds + 1) * 1000L)
        }

        val transId = "${Random.nextBytes(16).toHexString()}_${Random.nextInt(10_000_000, 100_000_000)}_${Clock.System.now().toEpochMilliseconds()}"
        if (!claimAdReward(transId, token)) return false

        repeat(5) { attempt ->
            val latest = runCatching {
                apiCall("/app/api/ad/reward/progress", token = token).parseAs<AdProgressDto>()
            }.getOrNull()
            if (latest != null && latest.remainingSeconds > 0L) return true
            if (attempt < 4) delay(500L)
        }
        return false
    }

    private suspend fun claimAdReward(transId: String, token: String): Boolean {
        val base = apiBase
        return try {
            val request = buildApiRequest(
                base,
                "/app/api/ad/reward/query",
                listOf("transId" to transId),
                token,
            )
            client.call(request, ensureSuccess = false).use { response ->
                if (!response.isSuccessful) return false
                val root = runCatching {
                    jsonInstance.parseToJsonElement(response.body.string()).jsonObject
                }.getOrNull() ?: return false
                val code = root["code"]?.intOrNull
                code == 200 || code == 201
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun ensureToken(forceRefresh: Boolean): String? {
        val saved = normalizeToken(preferences.getString(PREF_TOKEN, "").orEmpty())
        if (!forceRefresh && saved.isNotEmpty()) return saved
        val email = preferences.getString(PREF_EMAIL, "").orEmpty().trim()
        val password = preferences.getString(PREF_PASSWORD, "").orEmpty()
        if (email.isEmpty() || password.isEmpty()) return if (forceRefresh) null else saved.takeIf(String::isNotEmpty)
        val token = login(email, password)
        preferences.edit().putString(PREF_TOKEN, token).apply()
        return token
    }

    private fun hasCredentials(): Boolean = !preferences.getString(PREF_EMAIL, "").isNullOrBlank() &&
        !preferences.getString(PREF_PASSWORD, "").isNullOrEmpty()

    private fun normalizeToken(value: String): String = value.trim()
        .replace(TOKEN_PREFIX_REGEX, "")
        .trim()

    private fun preferredApiBases(): List<String> {
        val mirror = preferences.getString(PREF_MIRROR, PREF_MIRROR_AUTO) ?: PREF_MIRROR_AUTO
        val first = when (mirror) {
            PREF_MIRROR_PRIMARY -> DEFAULT_API
            PREF_MIRROR_BACKUP -> BACKUP_API
            else -> apiBase
        }
        return listOf(first, DEFAULT_API, BACKUP_API).distinct()
    }

    private suspend fun login(email: String, password: String): String {
        var candidates = preferredApiBases()
        var candidateIndex = 0
        var lastError: IOException? = null
        var discoveryTried = false
        while (true) {
            if (candidateIndex >= candidates.size) {
                if (!discoveryTried) {
                    discoveryTried = true
                    val recovered = discoverApi()
                    if (recovered != null && recovered !in candidates) {
                        candidates = candidates + recovered
                        continue
                    }
                }
                throw IOException("栗子漫画登录请求失败：${lastError?.message ?: lastError?.javaClass?.simpleName}", lastError)
            }
            val base = candidates[candidateIndex++]
            try {
                val request = buildApiRequest(
                    base,
                    "/app/api/user/login",
                    emptyList(),
                    null,
                    LoginRequest(email, password).toJsonRequestBody(),
                )
                client.call(request, ensureSuccess = false).use { response ->
                    val body = response.body.string()
                    val root = runCatching { jsonInstance.parseToJsonElement(body).jsonObject }.getOrNull()
                    val message = root?.get("msg")?.stringOrNull?.takeIf(String::isNotBlank)
                    val token = root?.get("data")?.let { runCatching { it.jsonObject }.getOrNull() }
                        ?.get("token")?.stringOrNull?.takeIf(String::isNotBlank)
                    if (response.isSuccessful && token != null) {
                        apiBase = base
                        return normalizeToken(token)
                    }
                    if (response.code in 400..499) {
                        throw ApiBusinessException("登录失败：${message ?: "HTTP ${response.code}"}")
                    }
                    throw IOException(message ?: "HTTP ${response.code}")
                }
            } catch (e: ApiException) {
                throw e
            } catch (e: IOException) {
                lastError = e
            }
        }
    }

    private suspend fun apiCall(
        path: String,
        params: List<Pair<String, String>> = emptyList(),
        token: String? = null,
    ): JsonElement {
        var candidates = preferredApiBases()
        var candidateIndex = 0
        var lastError: IOException? = null
        var discoveryTried = false
        while (true) {
            if (candidateIndex >= candidates.size) {
                if (!discoveryTried) {
                    discoveryTried = true
                    val recovered = discoverApi()
                    if (recovered != null && recovered !in candidates) {
                        candidates = candidates + recovered
                        continue
                    }
                }
                throw IOException("栗子漫画接口请求失败：${lastError?.message ?: lastError?.javaClass?.simpleName}", lastError)
            }
            val base = candidates[candidateIndex++]
            try {
                client.call(buildApiRequest(base, path, params, token), ensureSuccess = false).use { response ->
                    val body = response.body.string()
                    val root = runCatching { jsonInstance.parseToJsonElement(body).jsonObject }.getOrNull()
                    val message = root?.get("msg")?.stringOrNull?.takeIf(String::isNotBlank)
                    if (response.code == 401) throw ApiAuthException(message ?: "无权限")
                    if (response.code == 400) throw ApiBusinessException(message ?: "服务器拒绝了请求")
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}${message?.let { "：$it" }.orEmpty()}")
                    if (root == null) throw IOException("接口返回了无法解析的数据")
                    val code = root["code"]?.intOrNull
                    if (code != 201) {
                        val text = message ?: "业务码 $code"
                        if (code == 401) throw ApiAuthException(text)
                        throw ApiBusinessException(text)
                    }
                    apiBase = base
                    return root["data"] ?: throw IOException("接口返回空数据")
                }
            } catch (e: ApiException) {
                throw e
            } catch (e: IOException) {
                lastError = e
            }
        }
    }

    private fun buildApiRequest(
        base: String,
        path: String,
        params: List<Pair<String, String>>,
        token: String?,
        postBody: RequestBody? = null,
    ): Request {
        val timestamp = Clock.System.now().epochSeconds.toString()
        val signature = md5Hex(SIGN_PREFIX + path + timestamp)
        val url = (base + path).toHttpUrl().newBuilder().apply {
            params.forEach { (key, value) -> addQueryParameter(key, value) }
            addQueryParameter("lzsign", signature)
            addQueryParameter("t", timestamp)
        }.build()
        return Request.Builder()
            .url(url)
            .header("User-Agent", API_USER_AGENT)
            .header("Accept", "application/json")
            .apply {
                token?.let { header("authorization", it) }
                if (postBody != null) post(postBody) else get()
            }
            .build()
    }

    private fun configParams(): List<Pair<String, String>> = listOf(
        "platform" to "android",
        "packname" to PACKAGE_NAME,
        "appsign256" to APP_SIGNATURE,
    )

    private suspend fun discoverApi(): String? {
        val now = Clock.System.now().toEpochMilliseconds()
        if (now - lastDiscoveryAt < DISCOVERY_COOLDOWN_MS) return null
        return discoveryMutex.withLock {
            if (Clock.System.now().toEpochMilliseconds() - lastDiscoveryAt < DISCOVERY_COOLDOWN_MS) return@withLock null
            lastDiscoveryAt = Clock.System.now().toEpochMilliseconds()
            for (name in TXT_NAMES) {
                for (provider in DOH_PROVIDERS) {
                    for (answer in fetchDohTxt(provider, name).orEmpty()) {
                        val base = decodeApiTxt(answer) ?: continue
                        if (validateApiBase(base)) {
                            apiBase = base
                            return@withLock base
                        }
                    }
                }
            }
            null
        }
    }

    private suspend fun fetchDohTxt(provider: String, name: String): List<String>? {
        val url = provider.toHttpUrl().newBuilder()
            .addQueryParameter("name", name)
            .addQueryParameter("type", "TXT")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .header("User-Agent", API_USER_AGENT)
            .build()
        return try {
            client.call(request, ensureSuccess = false).use { response ->
                if (!response.isSuccessful) return null
                val root = runCatching { jsonInstance.parseToJsonElement(response.body.string()).jsonObject }.getOrNull()
                    ?: return null
                if (root["Status"]?.intOrNull != 0) return null
                root["Answer"]?.jsonArray?.mapNotNull { answer ->
                    val item = answer.jsonObject
                    if (item["type"]?.intOrNull == 16) item["data"]?.stringOrNull else null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun validateApiBase(base: String): Boolean {
        return try {
            val request = buildApiRequest(base, "/app/api/configv3", configParams(), null)
            client.call(request, ensureSuccess = false).use { response ->
                if (!response.isSuccessful) return false
                val root = runCatching { jsonInstance.parseToJsonElement(response.body.string()).jsonObject }.getOrNull()
                root?.get("code")?.intOrNull == 201 &&
                    root["data"]?.let { runCatching { it.jsonObject["cfg_general"] != null }.getOrDefault(false) } == true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun decodeApiTxt(value: String): String? {
        val encoded = value.replace(TXT_STRIP_REGEX, "")
        if (!BASE64_REGEX.matches(encoded)) return null
        val input = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull() ?: return null
        if (input.isEmpty() || input.size % 16 != 0) return null
        val key = TXT_KEY.encodeToByteArray()
        val plain = runCatching {
            input.aesDecrypt(aesEcb(key))
        }.getOrElse {
            runCatching {
                input.aesDecrypt(aesEcb(key, padding = false))
            }.getOrNull()
        } ?: return null
        val base = plain.decodeToString()
            .trim { it <= ' ' || it.code in 1..31 }
            .trimEnd('/')
        return base.takeIf(::isValidHttpsBase)
    }

    private fun isValidHttpsBase(value: String): Boolean = HTTPS_BASE_REGEX.matches(value)

    private fun updateImageHosts(data: JsonElement) {
        val encoded = runCatching {
            data.jsonObject["cfg_general"]?.jsonObject?.get("img_generator")?.jsonObject
                ?.get("code")?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.takeIf(String::isNotBlank) ?: return
        val script = runCatching { Base64.decode(encoded, Base64.DEFAULT).decodeToString() }.getOrNull() ?: return
        fun pick(regex: Regex): String? = regex.find(script)?.groupValues?.get(1)?.trimEnd('/')?.takeIf(::isValidHttpsBase)

        pick(MEDIA_DOMAIN_REGEX)?.let {
            plainImageHost = it
            addImageHost(it)
        }
        pick(CF_DOMAIN_REGEX)?.let {
            cfImageHost = it
            addImageHost(it)
        }
    }

    private fun addImageHost(base: String) {
        val host = base.toHttpUrlOrNull()?.host ?: return
        if (host !in imageHosts) imageHosts = imageHosts + host
    }

    private fun parseImageValue(value: String): ParsedImage {
        var text = value.trim()
        var jp = false
        var cf = false
        val marker = IMAGE_MARKER_REGEX.find(text)
        if (marker != null) {
            jp = true
            cf = marker.groupValues[1].isNotEmpty()
            text = text.substring(marker.value.length)
        }
        if (ABSOLUTE_URL_REGEX.matches(text)) return ParsedImage(path = "", jp = jp, cf = cf, absolute = text)
        val path = if (text.isNotEmpty() && !text.startsWith('/')) "/$text" else text
        return ParsedImage(path = path, jp = jp, cf = cf, absolute = null)
    }

    private fun absImage(value: String): String {
        if (value.isBlank()) return ""
        val image = parseImageValue(value)
        image.absolute?.let {
            addImageHost(it)
            return it
        }
        if (image.path.isEmpty()) return ""
        val host = when {
            image.cf -> cfImageHost
            image.jp -> return GIMG3_PLAIN_JP_BASE + image.path
            else -> plainImageHost
        }
        addImageHost(host)
        return host.trimEnd('/') + image.path
    }

    private suspend fun probePages(directory: String, extension: String): List<String> {
        var lineError: Throwable? = null
        val hosts = linkedSetOf(plainImageHost, FALLBACK_IMAGE_HOST)
        for (host in hosts) {
            try {
                val result = probeOnHost(host, directory, extension)
                if (result != null) return result
            } catch (e: CancellationException) {
                throw e
            } catch (e: LineException) {
                lineError = e
            }
        }
        if (lineError != null) {
            throw IOException("图片线路加载失败（${lineError.message}），已自动尝试备用图床")
        }
        return emptyList()
    }

    private suspend fun probeOnHost(host: String, directory: String, extension: String): List<String>? {
        val grid = buildList {
            var page = 1
            while (page < MAX_PROBE_PAGES) {
                add(page)
                page += PROBE_STEP
            }
            add(MAX_PROBE_PAGES)
        }
        val gridResult = probeBatch(grid.map { pageUrl(host, directory, it, extension) })
        var lastGridOk = 0
        for (index in grid.indices) {
            if (gridResult[index]) {
                lastGridOk = grid[index]
            } else if (lastGridOk > 0) {
                break
            }
        }
        if (lastGridOk == 0) {
            val head = (1..10).toList()
            for (candidate in linkedSetOf(extension, "jpg", "webp", "png", "jpeg")) {
                val result = probeBatch(head.map { pageUrl(host, directory, it, candidate) })
                val first = head.firstOrNull { result[it - 1] } ?: continue
                return probeOnHostExt(host, directory, candidate, first)
            }
            return null
        }
        return probeOnHostExt(host, directory, extension, lastGridOk)
    }

    private suspend fun probeOnHostExt(
        host: String,
        directory: String,
        extension: String,
        anchor: Int,
    ): List<String>? {
        fun url(page: Int) = pageUrl(host, directory, page, extension)

        var last = anchor
        val inner = ((anchor + 1)..minOf(anchor + PROBE_STEP - 1, MAX_PROBE_PAGES)).toList()
        if (inner.isNotEmpty()) {
            val result = probeBatch(inner.map(::url))
            inner.forEachIndexed { index, page -> if (result[index]) last = page }
        }
        for (guard in 0 until 40) {
            if (last >= MAX_PROBE_PAGES) break
            val result = probeBatch(listOf(url(last + 1), url(last + 2)))
            when {
                result[0] -> last += 1
                result[1] -> last += 2
                else -> break
            }
        }
        if (last >= MAX_PROBE_PAGES && imageExists(url(MAX_PROBE_PAGES + 1))) {
            throw IOException("这一章超过 $MAX_PROBE_PAGES 页，扩展未返回不完整章节")
        }

        val headMax = minOf(10, last)
        val head = (1..headMax).toList()
        val headResult = probeBatch(head.map(::url))
        val first = head.firstOrNull { headResult[it - 1] } ?: return null
        return (first..last).map(::url)
    }

    private fun pageUrl(host: String, directory: String, page: Int, extension: String): String = "${host.trimEnd('/')}$directory/$page.$extension"

    private suspend fun probeBatch(urls: List<String>): List<Boolean> = coroutineScope {
        val semaphore = Semaphore(6)
        urls.map { url ->
            async { semaphore.withPermit { imageExists(url) } }
        }.awaitAll()
    }

    private suspend fun imageExists(url: String): Boolean {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", IMAGE_USER_AGENT)
            .header("Referer", IMAGE_REFERER)
            .header("Range", "bytes=0-0")
            .build()
        try {
            client.call(request, ensureSuccess = false).use { response ->
                if (response.code == 404 || response.code == 410) return false
                if (response.code == 403 || response.code == 429 || response.code >= 500) {
                    throw LineException("图片线路返回 HTTP ${response.code}")
                }
                if (response.code != 200 && response.code != 206) {
                    throw LineException("图片线路返回 HTTP ${response.code}")
                }
                val type = response.header("Content-Type").orEmpty()
                if (type.isNotEmpty() && !type.startsWith("image/", ignoreCase = true)) return false
                val range = CONTENT_RANGE_REGEX.find(response.header("Content-Range").orEmpty())
                val size = range?.groupValues?.get(1)?.toLongOrNull()
                    ?: response.header("Content-Length")?.toLongOrNull()
                    ?: 0L
                return size > 128
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LineException) {
            throw e
        } catch (e: IOException) {
            throw LineException("图片线路连接失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun parseChapterDate(value: JsonElement?): Long {
        val primitive = value as? JsonPrimitive ?: return 0L
        if (primitive.isString) {
            val text = primitive.content.trim()
            if (text.isEmpty()) return 0L
            text.toLongOrNull()?.let { return epochMillis(it) }
            return Instant.tryParse(text)
        }
        return epochMillis(primitive.longOrNull ?: 0L)
    }

    private fun epochMillis(value: Long): Long = when {
        value <= 0L -> 0L
        value < 10_000_000_000L -> value * 1000L
        else -> value
    }

    private fun md5Hex(text: String): String = text.md5().toHexString()

    private class BrowseFilter :
        Filter.Select<String>(
            "浏览",
            arrayOf("热门排行", "最近更新", "国漫", "日漫", "韩漫", "美漫", "精选推荐"),
            0,
        ) {
        val mode: Int get() = state
    }

    private class TagFilter(tags: List<String>) : Filter.Select<String>("题材", arrayOf("全部") + tags, 0) {
        private val options = listOf(null) + tags
        val selectedTag: String? get() = options.getOrNull(state)
    }

    private class ParsedImage(
        val path: String,
        val jp: Boolean,
        val cf: Boolean,
        val absolute: String?,
    )

    private open class ApiException(message: String) : IOException(message)

    private class ApiAuthException(message: String) : ApiException(message)

    private class ApiBusinessException(message: String) : ApiException(message)

    private class LineException(message: String) : IOException(message)

    companion object {
        private const val HOME_PAGE = "https://lizimh.com/"
        private const val DEFAULT_API = "https://mh.lizimh.net"
        private const val BACKUP_API = "https://cdn.xn--49sp21ev1t.com"
        private const val SIGN_PREFIX = "q2sIObYXCp2uBZgCNBlY93J3z67hK0wS"
        private const val TXT_KEY = "f8d992c74b29491d8a3e3fd5f07389d8"
        private const val PACKAGE_NAME = "com.rexvcs.vip"
        private const val APP_SIGNATURE = "20B59075C649E453EE8559612641B0014F26BAAD3BCC36F38C1301B82F3B34BD"
        private const val API_USER_AGENT = "Dart/3.5 (dart:io)"
        private const val IMAGE_USER_AGENT =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148"
        private const val IMAGE_REFERER = "https://www.lizimh.com/"

        private const val DEFAULT_PLAIN_IMAGE_HOST = "https://media.imgo.buzz"
        private const val DEFAULT_CF_IMAGE_HOST = "https://pic.lizimh.net"
        private const val FALLBACK_IMAGE_HOST = "https://fmimg.lizimh.net/jp"
        private const val GIMG3_HOST = "gimg3.baidu.com"
        private const val GIMG3_PLAIN_JP_BASE =
            "https://gimg3.baidu.com/searchbox_feed/app=2001&fmt=auto&g=4n&n=0&q=70&src=http%3A%2F%2Ffmimg.lizimh.net/jp"
        private val BUILTIN_IMAGE_HOSTS = setOf(
            "media.imgo.buzz",
            "t2.yuhao.asia",
            "pic.lizimh.net",
            "fmimg.lizimh.net",
            "img.xn--49sp21ev1t.com",
            "t1.imge.store",
        )

        private val TXT_NAMES = listOf("adnet.lizimh.com", "adnet.lizi.lat")
        private val DOH_PROVIDERS = listOf("https://dns.google/resolve", "https://dns.alidns.com/resolve")
        private const val DISCOVERY_COOLDOWN_MS = 30_000L
        private const val MAX_AD_CLAIM_WAIT_SECONDS = 70L

        private const val PAGE_SIZE = 15
        private const val MAX_PROBE_PAGES = 600
        private const val PROBE_STEP = 25
        private const val PREF_EMAIL = "official_email"
        private const val PREF_PASSWORD = "official_password"
        private const val PREF_TOKEN = "auth_token"
        private const val PREF_MIRROR = "api_mirror"
        private const val PREF_MIRROR_AUTO = "auto"
        private const val PREF_MIRROR_PRIMARY = "primary"
        private const val PREF_MIRROR_BACKUP = "backup"

        private const val BROWSE_POPULAR = 0
        private const val BROWSE_LATEST = 1
        private const val BROWSE_COMIC = 2
        private const val BROWSE_JAPAN = 3
        private const val BROWSE_KOREA = 4
        private const val BROWSE_US = 5
        private const val BROWSE_FEATURED = 6

        private val HTTPS_BASE_REGEX = Regex("""^https://(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z]{2,63}$""", RegexOption.IGNORE_CASE)
        private val BASE64_REGEX = Regex("""^[A-Za-z0-9+/]+={0,2}$""")
        private val IMAGE_MARKER_REGEX = Regex("""^\${'$'}jp\${'$'}(cf)?""")
        private val ABSOLUTE_URL_REGEX = Regex("""^https?://""", RegexOption.IGNORE_CASE)
        private val LEGACY_PATH_REGEX = Regex("""^(.+)/(\d+)\.([A-Za-z0-9]+)$""")
        private val CONTENT_RANGE_REGEX = Regex("""/(\d+)\s*$""")
        private val TOKEN_PREFIX_REGEX = Regex("""^(?:jwt:\s*|Bearer\s+)""", RegexOption.IGNORE_CASE)
        private val TXT_STRIP_REGEX = Regex("""["'\s]""")
        private val MEDIA_DOMAIN_REGEX = Regex("""var\s+MEDIA_DOMAIN\s*=\s*"(https://[^"]+)"""")
        private val CF_DOMAIN_REGEX = Regex("""var\s+CF_DOMAIN\s*=\s*"(https://[^"]+)"""")

        private val FALLBACK_TAGS = listOf(
            "热血", "格斗", "武侠", "魔幻", "魔法", "冒险", "爱情", "搞笑", "校园", "科幻", "后宫", "励志", "职场", "美食",
            "社会", "黑道", "战争", "历史", "悬疑", "竞技", "体育", "恐怖", "推理", "生活", "伪娘", "治愈", "神鬼", "四格",
            "百合", "耽美", "舞蹈", "侦探", "宅男", "音乐", "萌系", "古风", "恋爱", "都市", "穿越", "游戏", "其他", "日常",
            "腹黑", "仙侠", "修仙", "纯爱", "唯美", "青春", "彩虹", "权谋", "宅斗", "装逼", "浪漫", "偶像", "大女主", "复仇",
            "虐心", "灵异", "逆袭", "妖怪", "架空", "动作", "宫斗", "脑洞", "战斗", "怪物", "系统", "智斗", "机甲", "高甜",
            "异能", "末日", "奇幻", "正能量", "宫廷", "亲情", "剧情", "轻小说", "暗黑", "长条", "玄幻", "霸总", "其它", "节操",
            "欧风", "女神", "转生", "异形", "反套路", "重生", "性转",
        )
    }
}
