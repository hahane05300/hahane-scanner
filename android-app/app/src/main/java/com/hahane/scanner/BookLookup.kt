package com.hahane.scanner

import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.coroutines.resume

/**
 * ISBN으로 책 정보를 병렬 조회한다.
 *
 * - v1.6: 한국 도서(ISBN이 97889·97911로 시작)는 알라딘·예스24·국립중앙도서관(NLK)을
 *   최우선으로 병렬 조회하고, OpenLibrary·Google Books도 함께 조회해 빈 칸을 메운다.
 *   - NLK는 API 키 없이 공개된 두 경로를 쓴다:
 *     ① LOD SPARQL(lod.nl.go.kr/sparql) — 빠르고 bibo:isbn 값이 정확히 일치하는 서지 레코드
 *     ② LOD에 없으면 NLK 통합검색(HTML) + 상세정보(ajax) — 상세의 표준번호/부호로 ISBN 대조
 *   한국 도서는 어느 소스든 **ISBN이 정확히 일치**할 때만 채택한다.
 * - 외국 도서는 OpenLibrary + Google Books + NLK LOD를 병렬 조회한다 (Google 결과는 ISBN 일치 확인).
 * - 전체 타임아웃은 각 소스 4.8초 병렬 실행(전체 6초 이내).
 */
object BookLookup {

    data class BookInfo(
        val isbn: String,
        val title: String?,
        val authors: String?,
        val publisher: String?,
        val pages: Int?,
        val coverUrl: String?,
        val source: String
    )

    private const val LOOKUP_TIMEOUT_MS = 4800L
    private const val LOOKUP_OVERALL_TIMEOUT_MS = 5500L   // 전체 6초 이내 보장

    // 국립중앙도서관(NLK) 공개 엔드포인트 (API 키 없이 HTTP 200 확인, 2026-12 curl 검증)
    private const val NLK_LOD_URL = "https://lod.nl.go.kr/sparql"
    private const val NLK_SEARCH_URL = "https://www.nl.go.kr/NL/contents/search.do"
    private const val NLK_DETAIL_URL = "https://www.nl.go.kr/NL/search/nl_detail_view.ajax"
    private const val NLK_LOD_CONNECT_TIMEOUT_MS = 1000
    private const val NLK_LOD_READ_TIMEOUT_MS = 1500

    // 알라딘은 모바일 UA로 요청하면 용량이 큰 모바일 페이지로 보내므로 데스크톱 UA를 사용한다.
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    // 예스24 검색은 이 쿠키가 없으면 메인 페이지(302)로 리다이렉트된다. (2026-12 curl 검증)
    private const val YES24_COOKIE =
        "yes24_glbola_redirect=validationcheck=true|nation_id=united states"

    private const val HTML_ACCEPT =
        "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"

    private val pool = Executors.newFixedThreadPool(12) { r ->
        Thread(r, "book-lookup").apply { isDaemon = true }
    }

    private suspend fun <T> runWithTimeout(timeoutMs: Long, block: () -> T?): T? =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<T?> { cont ->
                val future = pool.submit {
                    val result: T? = try {
                        block()
                    } catch (e: Exception) {
                        null
                    }
                    if (cont.isActive) {
                        try {
                            cont.resume(result)
                        } catch (_: Exception) {
                        }
                    }
                }
                cont.invokeOnCancellation { future.cancel(true) }
            }
        }

    suspend fun lookup(isbn: String): BookInfo? {
        val clean = cleanIsbn(isbn)
        if (isKoreanIsbn(clean)) return lookupKorean(clean)
        return coroutineScope {
            val googleDeferred = async { runWithTimeout(LOOKUP_TIMEOUT_MS) { fetchGoogle(clean) } }
            val openDeferred = async { runWithTimeout(LOOKUP_TIMEOUT_MS) { fetchOpenLibrary(clean) } }
            // 외국 ISBN은 NLK LOD만 가볍게 확인한다 (HTML 검색은 느리므로 국내 ISBN 전용)
            val nlkDeferred = async { runWithTimeout(LOOKUP_TIMEOUT_MS) { fetchNlkLod(clean) } }
            merge(clean, googleDeferred.await(), nlkDeferred.await(), openDeferred.await())
        }
    }

    /**
     * 한국 도서: 알라딘·예스24·NLK·Google Books·OpenLibrary를 모두 병렬로 띄우고,
     * 알라딘/예스24에서 제목·저자·출판사·쪽수·표지가 모두 찬 결과가 오는 즉시 반환한다. (빠른 체감)
     * 아직 빈 칸이 있거나 국내 소스가 모두 실패하면 남은 후보가 올 때까지 최대 5.5초 기다려 메운다.
     */
    private suspend fun lookupKorean(isbn: String): BookInfo? = supervisorScope {
        val channel = Channel<Pair<String, BookInfo?>>(Channel.UNLIMITED)
        val jobs = listOf(
            "aladin" to { fetchAladin(isbn) },
            "yes24" to { fetchYes24(isbn) },
            "nlk" to { fetchNlk(isbn) },
            "google" to { fetchGoogle(isbn) },
            "openlibrary" to { fetchOpenLibrary(isbn) }
        ).map { (name, block) ->
            launch {
                val result = runWithTimeout(LOOKUP_TIMEOUT_MS, block)
                channel.trySend(name to result)
            }
        }

        val got = HashMap<String, BookInfo?>()
        withTimeoutOrNull(LOOKUP_OVERALL_TIMEOUT_MS) {
            while (got.size < jobs.size) {
                val (name, info) = channel.receive()
                got[name] = info
                val merged = mergePriority(isbn, got)
                if ((name == "aladin" || name == "yes24") && isRich(merged)) break
            }
        }
        jobs.forEach { it.cancel() }
        mergePriority(isbn, got)
    }

    private fun mergePriority(isbn: String, got: Map<String, BookInfo?>): BookInfo? =
        merge(isbn, got["aladin"], got["yes24"], got["nlk"], got["google"], got["openlibrary"])

    private fun isRich(info: BookInfo?): Boolean =
        info != null &&
            !info.title.isNullOrBlank() &&
            !info.authors.isNullOrBlank() &&
            !info.publisher.isNullOrBlank() &&
            (info.pages ?: 0) > 0 &&
            !info.coverUrl.isNullOrBlank()

    /** ISBN-13이 한국 도서 접두사(97889 국내, 97911 국내)인지 */
    internal fun isKoreanIsbn(isbn: String): Boolean {
        val clean = cleanIsbn(isbn)
        return clean.startsWith("97889") || clean.startsWith("97911")
    }

    /** 결과 후보를 우선순위 순서대로 합친다. (제목이 있는 첫 후보가 기준, 빈 칸은 다음 후보로 보충) */
    private fun merge(isbn: String, vararg candidates: BookInfo?): BookInfo? {
        val list = candidates.filterNotNull()
        if (list.isEmpty()) return null
        val title = list.firstNotNullOfOrNull { c -> c.title?.takeIf { it.isNotBlank() } } ?: return null
        val authors = list.firstNotNullOfOrNull { c -> c.authors?.takeIf { it.isNotBlank() } }
        val publisher = list.firstNotNullOfOrNull { c -> c.publisher?.takeIf { it.isNotBlank() } }
        val pages = list.firstNotNullOfOrNull { c -> c.pages?.takeIf { it > 0 } }
        val cover = list.firstNotNullOfOrNull { c -> c.coverUrl?.takeIf { it.isNotBlank() } }
        return BookInfo(
            isbn = isbn,
            title = title,
            authors = authors,
            publisher = publisher,
            pages = pages,
            coverUrl = cover,
            source = list.first().source
        )
    }

    private fun httpGet(
        url: String,
        accept: String = "application/json",
        userAgent: String = "HahaneScanner/1.0 (Android)",
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = 2500,
        readTimeoutMs: Int = 3500
    ): String? = httpRequest("GET", url, null, accept, userAgent, headers, connectTimeoutMs, readTimeoutMs)

    private fun httpPostForm(
        url: String,
        formBody: String,
        accept: String = "application/json",
        userAgent: String = "HahaneScanner/1.0 (Android)",
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = 2500,
        readTimeoutMs: Int = 3500
    ): String? = httpRequest("POST", url, formBody, accept, userAgent, headers, connectTimeoutMs, readTimeoutMs)

    private fun httpRequest(
        method: String,
        url: String,
        formBody: String?,
        accept: String,
        userAgent: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): String? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = method
                instanceFollowRedirects = true
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept-Encoding", "gzip")
                for ((k, v) in headers) setRequestProperty(k, v)
            }
            if (formBody != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                conn.outputStream.use { it.write(formBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val encoding = conn.contentEncoding
            val raw = conn.inputStream
            val stream = if (encoding != null && encoding.contains("gzip", ignoreCase = true)) {
                GZIPInputStream(raw)
            } else raw
            return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            return null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------ 한국 도서: 알라딘

    private fun fetchAladin(isbn: String): BookInfo? {
        val html = httpGet(
            "https://www.aladin.co.kr/shop/wproduct.aspx?ISBN=$isbn",
            accept = HTML_ACCEPT,
            userAgent = DESKTOP_UA,
            headers = mapOf(
                "Accept-Language" to "ko-KR,ko;q=0.9",
                "Referer" to "https://www.aladin.co.kr/"
            )
        ) ?: return null
        return parseAladinHtml(isbn, html)
    }

    /**
     * 알라딘 상품 페이지(ISBN 직접 주소) HTML 파싱.
     * 페이지의 books:isbn/og:barcode/상품정보 ISBN 이 요청 ISBN과 다르면 null(다른 책 채택 금지).
     */
    internal fun parseAladinHtml(isbn: String, html: String): BookInfo? {
        if (html.isBlank()) return null
        val clean = cleanIsbn(isbn)
        if (clean.isEmpty()) return null

        val metaIsbn = metaContent(html, "books:isbn")?.let { cleanIsbn(it) }
        val barcodeIsbn = metaContent(html, "og:barcode")?.let { cleanIsbn(it) }
        val infoIsbn = Regex("""ISBN\s*:\s*([0-9Xx-]{10,17})""")
            .find(html)?.groupValues?.get(1)?.let { cleanIsbn(it) }
        val matched = metaIsbn == clean || barcodeIsbn == clean || infoIsbn == clean
        if (!matched) return null

        val ogTitle = metaContent(html, "og:title")?.let { cleanText(it) }

        var title = Regex(
            """<span[^>]*class=["'][^"']*\bEre_bo_title\b[^"']*["'][^>]*>(.*?)</span>""",
            RegexOption.DOT_MATCHES_ALL
        ).find(html)?.groupValues?.get(1)?.let { cleanText(it) }
        if (title.isNullOrBlank()) {
            title = ogTitle?.split("|")?.firstOrNull()?.let { cleanText(it) }
        }
        if (title.isNullOrBlank()) return null

        // og:title = "제목 | (시리즈) | 저자" 또는 "제목 | 저자" — 마지막 구간이 저자
        var authors: String? = null
        if (!ogTitle.isNullOrBlank()) {
            val parts = ogTitle.split("|").map { it.trim() }.filter { it.isNotBlank() }
            if (parts.size >= 2) {
                authors = normalizeAuthorText(parts.last())
            }
        }
        if (authors.isNullOrBlank()) {
            // <title id="Title">제목 | (시리즈) | 저자 | 알라딘</title>
            authors = Regex("""<title[^>]*id=["']Title["'][^>]*>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL)
                .find(html)?.groupValues?.get(1)?.let { cleanText(it) }
                ?.replace(Regex("""\s*\|\s*알라딘$"""), "")
                ?.split("|")?.map { it.trim() }?.filter { it.isNotBlank() }
                ?.takeIf { it.size >= 2 }?.let { normalizeAuthorText(it.last()) }
        }
        authors = authors?.replace(Regex("""\s*[-|]\s*알라딘$"""), "")?.trim()?.takeIf { it.isNotBlank() }

        var publisher = Regex(""""item_brand"\s*:\s*"([^"]+)"""")
            .find(html)?.groupValues?.get(1)?.let { cleanText(it) }
        if (publisher.isNullOrBlank()) {
            publisher = Regex("""<a[^>]*PublisherSearch[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
                .find(html)?.groupValues?.get(1)?.let { cleanText(it) }
        }
        publisher = publisher?.trim()?.takeIf { it.isNotBlank() }

        // 쪽수: 상품 정보 영역(conts_info_list1) 안의 "212쪽"
        val infoBlock = Regex(
            """class=["']conts_info_list1["'][^>]*>(.*?)</div>""",
            RegexOption.DOT_MATCHES_ALL
        ).find(html)?.groupValues?.get(1)
        val pages = Regex("""(\d{1,4})\s*쪽""").find(infoBlock ?: html)
            ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }

        val cover = metaContent(html, "og:image")?.trim()
            ?.replace("/cover500/", "/cover200/")   // 표지 30KB로 가볍게 (cover200 확인됨)
            ?.takeIf { it.startsWith("http") }

        return BookInfo(clean, title, authors, publisher, pages, cover, "aladin")
    }

    // ------------------------------------------------------------ 한국 도서: 예스24

    private fun fetchYes24(isbn: String): BookInfo? {
        val headers = mapOf(
            "Accept-Language" to "ko-KR,ko;q=0.9",
            "Referer" to "https://www.yes24.com/",
            "Cookie" to YES24_COOKIE
        )
        val searchHtml = httpGet(
            "https://www.yes24.com/Product/Search?domain=ALL&query=$isbn",
            accept = HTML_ACCEPT,
            userAgent = DESKTOP_UA,
            headers = headers
        ) ?: return null
        val gids = parseYes24SearchGids(isbn, searchHtml)
        for (gid in gids) {
            val goodsHtml = httpGet(
                "https://www.yes24.com/product/goods/$gid",
                accept = HTML_ACCEPT,
                userAgent = DESKTOP_UA,
                headers = headers
            ) ?: continue
            val info = parseYes24GoodsHtml(isbn, goodsHtml)
            if (info != null) return info
        }
        return null
    }

    /**
     * 예스24 검색 결과(yesSchList)에서 요청 ISBN이 포함된 상품 번호(GoodsNo)만 추린다.
     * 예: <li data-goods-no="78869366" ... onclick="setGoodsClickExtraCodeHub('029','9788958077282',...>
     */
    internal fun parseYes24SearchGids(isbn: String, html: String, max: Int = 3): List<String> {
        val clean = cleanIsbn(isbn)
        if (clean.isEmpty() || html.isBlank()) return emptyList()
        val listTag = Regex("""<[A-Za-z]+[^>]*\bid=["']yesSchList["'][^>]*>""").find(html) ?: return emptyList()
        val secIdx = listTag.range.first
        val section = html.substring(secIdx, minOf(html.length, secIdx + 60000))
        val isbn10 = isbn13To10(clean)

        val starts = Regex("""<li\b[^>]*data-goods-no=["']?(\d+)""").findAll(section).toList()
        val gids = mutableListOf<String>()
        for (i in starts.indices) {
            val gid = starts[i].groupValues[1]
            val blockStart = starts[i].range.first
            val blockEnd = if (i + 1 < starts.size) starts[i + 1].range.first else minOf(section.length, blockStart + 8000)
            val block = section.substring(blockStart, blockEnd)
            val hasIsbn = block.contains(clean) || (isbn10 != null && block.contains(isbn10))
            if (!hasIsbn) continue
            if (gid !in gids) gids.add(gid)
            if (gids.size >= max) break
        }
        return gids
    }

    /**
     * 예스24 상품 페이지 HTML 파싱. books:isbn 메타가 요청 ISBN과 일치할 때만 채택한다.
     * og:title = "제목 | 저자 | 출판사 - 예스24"
     */
    internal fun parseYes24GoodsHtml(isbn: String, html: String): BookInfo? {
        if (html.isBlank()) return null
        val clean = cleanIsbn(isbn)
        if (clean.isEmpty()) return null
        val pageIsbn = metaContent(html, "books:isbn")?.let { cleanIsbn(it) } ?: ""
        if (pageIsbn != clean && pageIsbn != isbn13To10(clean)) return null

        val ogTitle = metaContent(html, "og:title")?.let { cleanText(it) }
        val parts = ogTitle?.split("|")?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList()
        if (parts.isEmpty()) return null

        val title = parts.first().let { t ->
            t.replace(Regex("""\s*[-–]\s*예스24$"""), "").trim()
        }.takeIf { it.isNotBlank() } ?: return null

        // 저자: 상품 JSON의 goodsAuth("<김주희>,<이윤원> 저/<녹시> 그림") 우선, 없으면 og:title 구간
        var authors: String? = null
        val authRaw = Regex("""goodsAuth&quot;\s*:\s*&quot;(.*?)&quot;""")
            .find(html)?.groupValues?.get(1)?.let { decodeHtml(it) }
        if (!authRaw.isNullOrBlank()) {
            val beforeSlash = authRaw.substringBefore("/")
            val names = beforeSlash
                .replace('<', ' ').replace('>', ' ')
                .replace("저", " ")
                .split(",")
                .map { it.trim() }
                .filter { it.isNotBlank() }
            if (names.isNotEmpty()) authors = names.joinToString(", ")
        }
        if (authors.isNullOrBlank() && parts.size >= 2) {
            authors = if (parts.size >= 3) parts[parts.size - 2] else parts[1]
        }
        authors = authors?.trim()?.takeIf { it.isNotBlank() }

        var publisher: String? = null
        if (parts.size >= 3) {
            publisher = parts.last()
                .replace(Regex("""\s*[-–]\s*예스24$"""), "")
                .trim()
                .takeIf { it.isNotBlank() }
        }

        // 쪽수: "쪽수, 무게, 크기" 표 > "212쪽 | 320g | ..." 우선, 없으면 페이지 내 첫 "N쪽"
        val cell = Regex(
            """쪽수[^<]{0,30}</th>\s*<td[^>]*>(.{0,160}?)</td>""",
            RegexOption.DOT_MATCHES_ALL
        ).find(html)?.groupValues?.get(1)
        val pages = (cell?.let { Regex("""(\d{1,4})\s*쪽""").find(it) }
            ?: Regex("""(\d{1,4})\s*쪽""").find(html))
            ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }

        val cover = metaContent(html, "og:image")?.trim()
            ?.replace(Regex("""/xl$"""), "/L")   // xl(153KB) → L(25KB)
            ?.takeIf { it.startsWith("http") }

        return BookInfo(clean, title, authors, publisher, pages, cover, "yes24")
    }

    // ------------------------------------------------------------ 한국 도서: 국립중앙도서관(NLK)

    /**
     * NLK 공개 조회 (API 키 없이 동작하는 경로만 사용).
     * 1) LOD SPARQL — bibo:isbn이 요청 ISBN과 정확히 일치하는 레코드만 조회(≈0.5초, 1.5KB).
     *    오프라인(KMO…)·온라인(CNTS…) 서지 레코드의 제목·저자·출판사·쪽수(형태사항)를 준다. 표지는 없음.
     * 2) LOD에 없으면 통합검색 HTML → 상세정보(ajax)로 ISBN을 대조한다
     *    (어린이청소년도서관 소장 등 LOD 미수록 자료 보완. 요청 2회, 3~4초).
     */
    private fun fetchNlk(isbn: String): BookInfo? {
        val lod = fetchNlkLod(isbn)
        if (lod != null) return lod
        return fetchNlkHtml(isbn)
    }

    private fun fetchNlkLod(isbn: String): BookInfo? {
        val query = nlkLodQuery(isbn)
        val body = "query=" + URLEncoder.encode(query, "UTF-8")
        val json = httpPostForm(
            NLK_LOD_URL,
            body,
            accept = "application/sparql-results+json",
            connectTimeoutMs = NLK_LOD_CONNECT_TIMEOUT_MS,
            readTimeoutMs = NLK_LOD_READ_TIMEOUT_MS
        ) ?: return null
        return parseNlkLodJson(isbn, json)
    }

    /** LOD SPARQL: ISBN-13과 (있으면) ISBN-10 둘 다 정확 일치하는 레코드만 요청하는 질의 */
    internal fun nlkLodQuery(isbn: String): String {
        val clean = cleanIsbn(isbn)
        val isbn10 = isbn13To10(clean)
        val values = if (isbn10 != null) "\"$clean\" \"$isbn10\"" else "\"$clean\""
        return "PREFIX bibo: <http://purl.org/ontology/bibo/> " +
            "PREFIX dct: <http://purl.org/dc/terms/> " +
            "PREFIX dc: <http://purl.org/dc/elements/1.1/> " +
            "PREFIX bf: <http://id.loc.gov/ontologies/bibframe/> " +
            "PREFIX nlo: <http://lod.nl.go.kr/ontology/> " +
            "SELECT ?s ?title ?sub ?creator ?publisher ?issued ?extent WHERE { " +
            "VALUES ?q { $values } ?s bibo:isbn ?q . " +
            "OPTIONAL { ?s dct:title ?title } " +
            "OPTIONAL { ?s nlo:remainderOfTitle ?sub } " +
            "OPTIONAL { ?s dc:creator ?creator } " +
            "OPTIONAL { ?s dc:publisher ?publisher } " +
            "OPTIONAL { ?s dct:issued ?issued } " +
            "OPTIONAL { ?s bf:extent ?extent } }"
    }

    /**
     * LOD SPARQL JSON 결과 파싱. 질의가 bibo:isbn 정확 일치로 걸러낸 레코드만 돌아오지만,
     * 같은 ISBN의 오프라인/온라인 레코드가 섞일 수 있어 필드가 가장 잘 찬 레코드를 고른다(오프라인 우선).
     */
    internal fun parseNlkLodJson(isbn: String, json: String): BookInfo? {
        val clean = cleanIsbn(isbn)
        if (clean.isEmpty() || json.isBlank()) return null
        return try {
            val root = JSONObject(json)
            val bindings = root.optJSONObject("results")?.optJSONArray("bindings") ?: return null
            if (bindings.length() == 0) return null

            class Rec(val uri: String) {
                var title: String? = null
                var sub: String? = null
                var creator: String? = null
                var publisher: String? = null
                var pages: Int? = null
            }

            val recs = LinkedHashMap<String, Rec>()
            for (i in 0 until bindings.length()) {
                val b = bindings.optJSONObject(i) ?: continue
                val uri = b.optJSONObject("s")?.optString("value") ?: continue
                val rec = recs.getOrPut(uri) { Rec(uri) }
                b.optJSONObject("title")?.optString("value")?.let { v ->
                    if (rec.title.isNullOrBlank() && v.isNotBlank()) rec.title = cleanText(v)
                }
                b.optJSONObject("sub")?.optString("value")?.let { v ->
                    if (rec.sub.isNullOrBlank() && v.isNotBlank()) rec.sub = cleanText(v)
                }
                b.optJSONObject("creator")?.optString("value")?.let { v ->
                    if (rec.creator.isNullOrBlank() && v.isNotBlank() && !v.startsWith("http")) rec.creator = cleanText(v)
                }
                b.optJSONObject("publisher")?.optString("value")?.let { v ->
                    if (rec.publisher.isNullOrBlank() && v.isNotBlank()) rec.publisher = cleanText(v)
                }
                b.optJSONObject("extent")?.optString("value")?.let { v ->
                    if (rec.pages == null) rec.pages = parseNlkPages(v)
                }
            }

            val best = recs.values
                .filter { !it.title.isNullOrBlank() }
                .maxByOrNull { rec ->
                    var score = 1
                    if (!rec.creator.isNullOrBlank()) score += 1
                    if (!rec.publisher.isNullOrBlank()) score += 1
                    if ((rec.pages ?: 0) > 0) score += 2
                    if (!rec.uri.contains("/CNTS-")) score += 1   // 오프라인 실물 레코드 우선
                    score
                } ?: return null

            val title = buildNlkTitle(best.title, best.sub) ?: return null
            BookInfo(clean, title, best.creator, best.publisher, best.pages, null, "nlk")
        } catch (e: Exception) {
            null
        }
    }

    /** 통합검색(HTML) → 상세정보(ajax) 보완 경로. 검색 결과는 응답이 크고(≈0.9MB) 느리다(≈2초). */
    private fun fetchNlkHtml(isbn: String): BookInfo? {
        val clean = cleanIsbn(isbn)
        val searchUrl = "$NLK_SEARCH_URL?srchTarget=total&pageNum=1&pageSize=3&kwd=$clean"
        val html = httpGet(
            searchUrl,
            accept = HTML_ACCEPT,
            userAgent = DESKTOP_UA,
            headers = mapOf("Accept-Language" to "ko-KR,ko;q=0.9")
        ) ?: return null
        val candidates = parseNlkSearchCandidates(html)
        for ((viewKey, viewType) in candidates) {
            val detailUrl = "$NLK_DETAIL_URL?viewKey=" + URLEncoder.encode(viewKey, "UTF-8") +
                "&viewType=" + URLEncoder.encode(viewType, "UTF-8") + "&isMobile=false&innerYn=false"
            val detail = httpGet(
                detailUrl,
                accept = HTML_ACCEPT,
                userAgent = DESKTOP_UA,
                headers = mapOf(
                    "Accept-Language" to "ko-KR,ko;q=0.9",
                    "Referer" to searchUrl
                )
            ) ?: continue
            val info = parseNlkDetailHtml(clean, detail)
            if (info != null) return info
        }
        return null
    }

    /**
     * NLK 통합검색 결과에서 상세 팝업 링크의 (viewKey, viewType) 후보를 순서대로 뽑는다.
     * 예: href="#viewKey=77729681&viewType=AH1" / href="...NLCY...?...#viewKey=572716073&viewType=AH1"
     */
    internal fun parseNlkSearchCandidates(html: String, max: Int = 2): List<Pair<String, String>> {
        if (html.isBlank()) return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        val marker = "<strong class=\"book_ttl\">"
        val linkRe = Regex("""viewKey=([A-Za-z0-9-]+)&(?:amp;)?viewType=([A-Za-z0-9]+)""")
        var idx = html.indexOf(marker)
        while (idx >= 0 && out.size < max) {
            val block = html.substring(idx, minOf(html.length, idx + 1800))
            val m = linkRe.find(block)
            if (m != null) {
                val pair = m.groupValues[1] to m.groupValues[2]
                if (pair !in out) out.add(pair)
            }
            idx = html.indexOf(marker, idx + marker.length)
        }
        return out
    }

    /**
     * NLK 상세정보(HTML) 파싱. "표준번호/부호" 블록에 요청 ISBN이 있을 때만 채택한다.
     * (검색은 ISBN으로 했지만 통합검색이 관련 자료를 섞을 수 있으므로 상세 ISBN으로 반드시 대조)
     */
    internal fun parseNlkDetailHtml(isbn: String, html: String): BookInfo? {
        val clean = cleanIsbn(isbn)
        if (clean.isEmpty() || html.isBlank()) return null

        val isbnBlock = nlkSectionAfterMark(html, "표준번호/부호") ?: return null
        val isbnText = cleanText(isbnBlock).replace("-", "")
        val tokens = Regex("""97[89][0-9]{10}|[0-9]{9}[0-9Xx]""")
            .findAll(isbnText)
            .map { it.value.uppercase() }
            .toSet()
        val isbn10 = isbn13To10(clean)
        if (clean !in tokens && (isbn10 == null || isbn10 !in tokens)) return null

        val titleRaw = Regex(
            """<h3[^>]*class=["'][^"']*\bdetail_tit\b[^"']*["'][^>]*>(.*?)</h3>""",
            RegexOption.DOT_MATCHES_ALL
        ).find(html)?.groupValues?.get(1) ?: return null
        val title = cleanText(titleRaw)
            .replace(Regex("""^\[[^\]]+\]\s*"""), "")
            .trim()
            .takeIf { it.isNotBlank() } ?: return null

        val authors = parseNlkAuthor(nlkSectionAfterMark(html, "표제/저자사항"))
        val publisher = nlkSectionAfterMark(html, "발행사항")?.let { parseNlkPublisher(cleanText(it)) }
        val pages = nlkSectionAfterMark(html, "형태사항")?.let { parseNlkPages(cleanText(it)) }

        val cover = Regex(
            """<div[^>]*class=["'][^"']*\bimg_wrap\b[^"']*["'][^>]*>\s*<img[^>]*?\bsrc=["']([^"']+)["']""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        ).find(html)?.groupValues?.get(1)?.let { raw ->
            val url = if (raw.startsWith("//")) "https:$raw"
            else raw.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")
            if (url.startsWith("https://") && !url.contains("noimage", ignoreCase = true)) url else null
        }

        return BookInfo(clean, title, authors, publisher, pages, cover, "nlk")
    }

    /** <span class="mark">라벨</span> ... </p> 사이의 조각을 꺼낸다. */
    private fun nlkSectionAfterMark(html: String, mark: String): String? {
        val needle = ">$mark</span>"
        val idx = html.indexOf(needle)
        if (idx < 0) return null
        val start = idx + needle.length
        val end = html.indexOf("</p>", start)
        if (end < 0 || end <= start) return null
        return html.substring(start, end)
    }

    /**
     * 상세정보의 표제/저자사항에서 저자를 뽑는다.
     * 예: "수학특성화중학교 : season 2.1-3 / 김주희, 이윤원 지음 ; 녹시 그림 <!-- 전거 --> <BR/> <a>김주희</a>…"
     * → "김주희, 이윤원"
     */
    internal fun parseNlkAuthor(rawBlock: String?): String? {
        if (rawBlock.isNullOrBlank()) return null
        val main = rawBlock.split(Regex("""(?i)<br\s*/?>|<!--"""), limit = 2).firstOrNull() ?: rawBlock
        val text = cleanText(main)
        if (text.isBlank()) return null
        val slash = text.lastIndexOf(" / ")
        val resp = if (slash >= 0) text.substring(slash + 3) else text
        var first = resp.substringBefore(" ; ").trim()
        // "지은이: NE능률 영어교육연구소", "집필진: 김은경, …" 앞의 역할 머리말 제거
        first = first.replace(
            Regex("""^(?:지은이|저자|글쓴이|글|편저|집필진|옮긴이|역자|기획|감수|원저|지음)\s*:\s*"""),
            ""
        ).trim()
        // "동아출판 [편]" 같은 괄호 역할 표기 제거
        first = first.replace(Regex("""\s*\[(?:편|저|글|역|지음|옮김|편저|엮음)\]\s*$"""), "").trim()
        first = first.replace(
            Regex("""\s*(?:지음|지은이|글쓴이|글|저자|편저|편자|엮음|엮은이|옮김|역자|역|감수|원저|그림|만화|사진|기획|편|외)\s*$"""),
            ""
        ).trim()
        first = first.replace(Regex("""\s*,\s*"""), ", ").trim()
        return first.takeIf { it.isNotBlank() }
    }

    /** "파주 : 뜨인돌(뜨인돌출판), 2019" → "뜨인돌(뜨인돌출판)" */
    internal fun parseNlkPublisher(raw: String): String? {
        val text = raw.trim().replace('：', ':')
        val afterColon = text.substringAfterLast(':').trim()
        val pub = afterColon
            .replace(Regex("""\s*,\s*\d{4}.*$"""), "")
            .replace(Regex("""\s*\d{4}\.?$"""), "")
            .trim()
        if (pub.isBlank() || pub.contains("불명")) return null
        return pub
    }

    /** 형태사항 문자열에서 쪽수 추출: "247 p.; 21 cm" → 247, "3책 : 천연색삽화 ; 20 cm" → null */
    internal fun parseNlkPages(raw: String): Int? {
        val text = raw.replace(",", "")
        val m = Regex("""(\d{1,4})\s*p(?=\s*[.;,]|\s|$)""", RegexOption.IGNORE_CASE).find(text) ?: return null
        return m.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
    }

    /** LOD "채식주의자" + remainderOfTitle "한강 연작소설" → "채식주의자 : 한강 연작소설" */
    private fun buildNlkTitle(title: String?, sub: String?): String? {
        val t = title?.trim().orEmpty()
        if (t.isEmpty()) return null
        val s = sub?.trim().orEmpty()
        if (s.isEmpty() || t.contains(s)) return t
        return "$t : $s"
    }

    // ------------------------------------------------------------ 외국 DB: Google Books / OpenLibrary

    private fun fetchGoogle(isbn: String): BookInfo? {
        val json = httpGet("https://www.googleapis.com/books/v1/volumes?q=isbn:$isbn") ?: return null
        val root = JSONObject(json)
        val items = root.optJSONArray("items") ?: return null
        val isbn10 = isbn13To10(isbn)
        for (i in 0 until items.length()) {
            val volume = items.optJSONObject(i) ?: continue
            val info = volume.optJSONObject("volumeInfo") ?: continue
            val ids = info.optJSONArray("industryIdentifiers")
            var matched = false
            if (ids != null) {
                for (j in 0 until ids.length()) {
                    val id = ids.optJSONObject(j) ?: continue
                    val type = id.optString("type")
                    val identifier = id.optString("identifier").replace("-", "").trim()
                    if (type == "ISBN_13" && identifier == isbn) {
                        matched = true
                        break
                    }
                    if (type == "ISBN_10" && isbn10 != null && identifier == isbn10) {
                        matched = true
                        break
                    }
                }
            }
            if (!matched) continue

            val title = info.optString("title").ifBlank { null }
            val authorsArr = info.optJSONArray("authors")
            val authors = if (authorsArr != null) {
                (0 until authorsArr.length())
                    .mapNotNull { authorsArr.optString(it).ifBlank { null } }
                    .joinToString(", ")
                    .ifBlank { null }
            } else null
            val publisher = info.optString("publisher").ifBlank { null }
            val pages = info.optInt("pageCount", 0).takeIf { it > 0 }
            val links = info.optJSONObject("imageLinks")
            var cover = links?.optString("thumbnail")?.ifBlank { null }
                ?: links?.optString("smallThumbnail")?.ifBlank { null }
            if (cover != null) {
                cover = cover.replace("http://", "https://").replace("&edge=curl", "")
            }
            return BookInfo(isbn, title, authors, publisher, pages, cover, "google")
        }
        return null
    }

    private fun fetchOpenLibrary(isbn: String): BookInfo? {
        val json = httpGet("https://openlibrary.org/api/books?bibkeys=ISBN:$isbn&format=json&jscmd=data") ?: return null
        val root = JSONObject(json)
        val book = root.optJSONObject("ISBN:$isbn") ?: return null
        val title = book.optString("title").ifBlank { null }
        val authorsArr = book.optJSONArray("authors")
        val authors = if (authorsArr != null) {
            (0 until authorsArr.length())
                .mapNotNull { authorsArr.optJSONObject(it)?.optString("name")?.ifBlank { null } }
                .joinToString(", ")
                .ifBlank { null }
        } else null
        val pubsArr = book.optJSONArray("publishers")
        val publisher = if (pubsArr != null) {
            (0 until pubsArr.length())
                .mapNotNull { pubsArr.optJSONObject(it)?.optString("name")?.ifBlank { null } }
                .joinToString(", ")
                .ifBlank { null }
        } else null
        val pages = book.optInt("number_of_pages", 0).takeIf { it > 0 }
        val coverObj = book.optJSONObject("cover")
        val cover = coverObj?.let {
            it.optString("large").ifBlank { it.optString("medium") }
                .ifBlank { it.optString("small") }.ifBlank { null }
        }
        return BookInfo(isbn, title, authors, publisher, pages, cover, "openlibrary")
    }

    // ------------------------------------------------------------ 파싱 보조 (순수 함수, 외부 라이브러리 없음)

    internal fun cleanIsbn(raw: String): String =
        raw.uppercase().filter { it in '0'..'9' || it == 'X' }

    private val META_TAG_RE = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val ATTR_RE = Regex("""([A-Za-z_:][-A-Za-z0-9_:.]*)\s*=\s*(?:"([^"]*)"|'([^']*)')""")

    /** <meta property="og:title" content="..."> 중 key가 일치하는 태그의 content */
    private fun metaContent(html: String, vararg keys: String): String? {
        for (m in META_TAG_RE.findAll(html)) {
            val attrs = mutableMapOf<String, String>()
            for (a in ATTR_RE.findAll(m.value)) {
                val name = a.groupValues[1].lowercase()
                val value = a.groupValues[2].ifEmpty { a.groupValues[3] }
                attrs[name] = value
            }
            val id = attrs["property"] ?: attrs["name"] ?: attrs["itemprop"] ?: continue
            if (keys.any { it.equals(id, ignoreCase = true) }) {
                val c = attrs["content"]
                if (!c.isNullOrBlank()) return c
            }
        }
        return null
    }

    private val HTML_ENTITY_RE = Regex("""&(#\d+|#x[0-9A-Fa-f]+|[A-Za-z]+);""")

    internal fun decodeHtml(input: String): String {
        if (input.indexOf('&') < 0) return input
        return HTML_ENTITY_RE.replace(input) { m ->
            val e = m.groupValues[1]
            when {
                e.startsWith("#x", ignoreCase = true) ->
                    e.substring(2).toIntOrNull(16)?.let { cp -> String(Character.toChars(cp)) } ?: m.value
                e.startsWith("#") ->
                    e.substring(1).toIntOrNull()?.let { cp -> String(Character.toChars(cp)) } ?: m.value
                else -> when (e.lowercase()) {
                    "amp" -> "&"
                    "lt" -> "<"
                    "gt" -> ">"
                    "quot" -> "\""
                    "apos" -> "'"
                    "nbsp" -> " "
                    "middot" -> "·"
                    "bull" -> "•"
                    "hellip" -> "…"
                    "lsquo" -> "'"
                    "rsquo" -> "'"
                    "ldquo" -> "\""
                    "rdquo" -> "\""
                    "copy" -> "©"
                    "reg" -> "®"
                    "times" -> "×"
                    else -> m.value
                }
            }
        }
    }

    /** HTML 조각 → 태그 제거 + 엔티티 복원 + 공백 정리 */
    private fun cleanText(raw: String): String =
        decodeHtml(raw.replace(Regex("""<[^>]+>"""), " "))
            .replace('\u00A0', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()

    /** 알라딘 저자 표기 "김주희.이윤원" → "김주희, 이윤원" (한글 이름 사이 점만 쉼표로) */
    private fun normalizeAuthorText(raw: String): String {
        val cleaned = cleanText(raw)
        return cleaned
            .replace(Regex("""(?<=[가-힣])\.\s*(?=[가-힣])"""), ", ")
            .replace(Regex("""\s*,\s*"""), ", ")
            .trim()
    }

    private fun isbn13To10(isbn13: String): String? {
        if (isbn13.length != 13 || !isbn13.startsWith("978")) return null
        val core = isbn13.substring(3, 12)
        var sum = 0
        for (i in core.indices) {
            sum += (core[i] - '0') * (10 - i)
        }
        val check = (11 - (sum % 11)) % 11
        val ch = if (check == 10) "X" else check.toString()
        return core + ch
    }
}
