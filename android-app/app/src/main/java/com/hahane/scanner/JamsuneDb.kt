package com.hahane.scanner

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File

/**
 * 잠수네 책나무 오프라인 단계 DB (jamsune_index.json) — 앱 내부 전용 저장소(filesDir)에서만 읽는다.
 *
 * 파일 형식 (v1 은 6필드, v2 는 7필드 — 둘 다 호환):
 *   {"v":2,"total":13417,"ownedCount":1043,"ownedIsbns":["978..."],
 *    "counts":{...},
 *    "books":[[normTitle, level, category, author, hasAudio(0/1), origTitle, owned(0/1)], ...]}
 *   owned(7번째 필드, 없으면 0) = 우리집 책장에 있는 책.
 *   ownedIsbns(선택) = ISBN 만으로 보유를 판정할 수 있는 목록.
 *
 * 정규화·매칭 규칙은 mini-apps/hahane-books/app.py 의 `_norm_title`, `_title_variants`,
 * `_match_in_array` 와 같은 규칙으로 맞췄다.
 *  - 1순위: 정규화 제목 완전 일치 (exact)
 *  - 2순위: '시리즈' 꼬리 제거 일치 (series)
 *  - 3순위: 포함 일치(길이 비율 0.75 이상) + 저자 겹침 보너스 (partial)
 */
object JamsuneDb {

    const val FILE_NAME = "jamsune_index.json"

    /** 잠수네 책나무 단계가 없는 우리집 책장 전용 도서의 분류 값 */
    const val HOME_ONLY_CATEGORY = "우리집 책장"

    data class Entry(
        val normTitle: String,
        val level: String,
        val category: String,
        val author: String,
        val hasAudio: Boolean,
        val origTitle: String,
        val owned: Boolean = false
    ) {
        val authorTokens: Set<String> by lazy { authorTokens(author) }

        /** 화면에 보여 줄 제목 (원제가 비면 정규화 제목) */
        val displayTitle: String get() = origTitle.ifBlank { normTitle }

        val isKorean: Boolean get() = level.startsWith("K")

        val levelLabel: String get() = level.ifBlank { "등재" }

        /** 잠수네 책나무 단계에는 없고 우리집 책장에만 있는 책 */
        val isHomeOnly: Boolean get() = category == HOME_ONLY_CATEGORY

        val categoryLabel: String
            get() = category.ifBlank { if (isKorean) "한글책" else "영어책" }

        // 홈 화면 검색용 소문자 인덱스 (한 번만 만든다)
        private val searchIndex: String by lazy {
            (normTitle + " " + origTitle + " " + author + " " + category).lowercase()
        }

        internal fun matchesLower(token: String): Boolean = searchIndex.contains(token)
    }

    data class Match(
        val entry: Entry,
        val score: Double,
        val kind: String
    ) {
        val level: String get() = entry.level
        val category: String get() = entry.category
        val author: String get() = entry.author
        val hasAudio: Boolean get() = entry.hasAudio
        val origTitle: String get() = entry.origTitle
        val owned: Boolean get() = entry.owned
        /** ISBN(ownedIsbns) 우선 매칭으로 만든 합성 항목인지 */
        val isIsbnOnly: Boolean get() = entry.normTitle.isEmpty()
    }

    /** ownedIsbns ISBN 일치로만 보유를 판정했을 때 쓰는 합성 항목 */
    private val OWNED_ISBN_ENTRY = Entry(
        normTitle = "",
        level = "",
        category = HOME_ONLY_CATEGORY,
        author = "",
        hasAudio = false,
        origTitle = "",
        owned = true
    )

    // ------------------------------------------------------------------ 상태

    @Volatile
    private var entries: List<Entry> = emptyList()

    @Volatile
    private var exactMap: Map<String, Entry> = emptyMap()

    @Volatile
    private var seriesMap: Map<String, List<Entry>> = emptyMap()

    @Volatile
    private var levelCounts: Map<String, Int> = emptyMap()

    @Volatile
    private var loadedCount: Int = 0

    @Volatile
    private var ownedCountCache: Int = 0

    @Volatile
    private var ownedIsbnSet: Set<String> = emptySet()

    fun isLoaded(): Boolean = loadedCount > 0

    fun count(): Int = loadedCount

    /** 우리집 책장 보유(owned=1)로 표시된 DB 항목 수 */
    fun ownedCount(): Int = ownedCountCache

    fun ownedEntries(): List<Entry> = entries.filter { it.owned }

    fun levelCounts(): Map<String, Int> = levelCounts

    /** 대화상자에 보여 줄 요약 문구 (예: "영어 J0~J10 10,574권 · 한글 K4~K10 2,458권 · 🏠 우리집 책장 369권") */
    fun summaryText(): String {
        if (loadedCount <= 0) return ""
        val counts = levelCounts
        val english = counts.filterKeys { it.startsWith("J") }.values.sum()
        val korean = counts.filterKeys { it.startsWith("K") }.values.sum()
        val homeOnly = entries.count { it.isHomeOnly }
        val unknown = counts.filterKeys { !it.startsWith("J") && !it.startsWith("K") }.values.sum() - homeOnly
        val sb = StringBuilder()
        sb.append("영어 J0~J10 ").append(String.format("%,d", english)).append("권")
        sb.append(" · 한글 K4~K10 ").append(String.format("%,d", korean)).append("권")
        if (unknown > 0) sb.append(" · 레벨 미지정 ").append(unknown).append("권")
        if (homeOnly > 0) sb.append(" · 🏠 우리집 책장 ").append(String.format("%,d", homeOnly)).append("권")
        return sb.toString()
    }

    /** 레벨별 권수를 여러 줄로 정리한 문구 */
    fun countsDetailText(): String {
        val counts = levelCounts()
        if (counts.isEmpty()) return ""
        fun line(prefix: String, from: Int, to: Int): String {
            val parts = ArrayList<String>()
            for (i in from..to) {
                val key = prefix + i
                counts[key]?.let { parts.add("$key ${String.format("%,d", it)}") }
            }
            return parts.joinToString(" · ")
        }
        val lines = ArrayList<String>()
        val j = listOf(line("J", 0, 5), line("J", 6, 10)).filter { it.isNotEmpty() }
        lines.addAll(j)
        val k = listOf(line("K", 1, 5), line("K", 6, 10)).filter { it.isNotEmpty() }
        lines.addAll(k)
        val homeOnly = entries.count { it.isHomeOnly }
        val unknown = counts.filterKeys { !it.startsWith("J") && !it.startsWith("K") }.values.sum() - homeOnly
        if (unknown > 0) lines.add("레벨 미지정 ${unknown}권")
        if (homeOnly > 0) lines.add("🏠 우리집 책장 전용(잠수네 단계 밖) ${String.format("%,d", homeOnly)}권")
        return lines.joinToString("\n")
    }

    // ------------------------------------------------------------------ 파일 입출력

    private fun indexFile(context: Context): File = File(context.filesDir, FILE_NAME)

    /** 앱 재시작 시 내부 저장소(filesDir/jamsune_index.json)에서 자동 로드. IO 스레드에서 호출할 것. */
    fun loadFromInternal(context: Context): Boolean {
        val file = indexFile(context)
        if (!file.exists()) return false
        return try {
            parse(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            false
        }
    }

    /**
     * SAF(OpenDocument)로 고른 JSON을 읽어 파싱 확인 후 앱 내부 전용 저장소에 복사한다.
     * @return 등록된 권수, 실패 시 -1
     */
    fun installFromUri(context: Context, uri: Uri): Int {
        val text = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                input.readBytes().toString(Charsets.UTF_8)
            }
        } catch (_: Exception) {
            null
        } ?: return -1
        if (!parse(text)) return -1
        return try {
            indexFile(context).writeText(text, Charsets.UTF_8)
            loadedCount
        } catch (_: Exception) {
            -1
        }
    }

    private fun parse(text: String): Boolean {
        val root = JSONObject(text)
        val arr = root.optJSONArray("books") ?: return false
        val n = arr.length()
        if (n <= 0) return false

        val list = ArrayList<Entry>(n)
        val exact = HashMap<String, Entry>(n * 2)
        val series = HashMap<String, MutableList<Entry>>()
        val counts = HashMap<String, Int>()

        for (i in 0 until n) {
            val row = arr.optJSONArray(i) ?: continue
            val norm = row.optString(0)
            if (norm.isEmpty()) continue
            val e = Entry(
                normTitle = norm,
                level = row.optString(1),
                category = row.optString(2),
                author = row.optString(3),
                hasAudio = row.optInt(4) == 1,
                origTitle = row.optString(5),
                // v1(6필드)에는 7번째 필드가 없어 optInt(6) == 0 → owned = false
                owned = row.optInt(6) == 1
            )
            list.add(e)

            // 같은 정규화 제목이 여러 번 나오면 보유(owned) → 음원 정보 순으로 우선 보관
            val prev = exact[norm]
            val better = prev == null ||
                (!prev.owned && e.owned) ||
                (prev.owned == e.owned && !prev.hasAudio && e.hasAudio)
            if (better) {
                exact[norm] = e
            }
            if (norm.endsWith("시리즈")) {
                val core = norm.dropLast(3)
                if (core.isNotEmpty() && core != norm) {
                    series.getOrPut(core) { ArrayList() }.add(e)
                }
            }
            val levelKey = e.level.ifBlank { "레벨 미지정" }
            counts[levelKey] = (counts[levelKey] ?: 0) + 1
        }
        if (list.isEmpty()) return false

        // v2: ownedIsbns (ISBN 만으로 보유 판정할 수 있는 목록 — 없으면 빈 배열/필드 없음)
        val isbnSet = HashSet<String>()
        root.optJSONArray("ownedIsbns")?.let { arr2 ->
            for (i in 0 until arr2.length()) {
                val s = normalizeIsbn(arr2.optString(i))
                if (s.isNotEmpty()) isbnSet.add(s)
            }
        }

        entries = list
        exactMap = exact
        seriesMap = series
        levelCounts = counts
        loadedCount = list.size
        ownedCountCache = list.count { it.owned }
        ownedIsbnSet = isbnSet
        return true
    }

    private fun normalizeIsbn(raw: String?): String =
        raw?.filter { it.isDigit() || it == 'X' || it == 'x' }?.uppercase() ?: ""

    // ------------------------------------------------------------------ 홈 화면 탐색용

    fun allEntries(): List<Entry> = entries

    /** 레벨별 (예: "J4") 책 목록 */
    fun entriesForLevel(level: String): List<Entry> = entries.filter { it.level == level }

    /** 표지·목록에 같은 책이 반복되지 않게 걸러 낸 우리집 책장 보유 목록 */
    fun distinctOwned(): List<Entry> = distinctForDisplay(ownedEntries())

    /** 레벨 범위 (예: "J", 0, 10 → J0~J10) */
    fun entriesForLevels(prefix: String, from: Int, to: Int): List<Entry> {
        val set = (from..to).map { prefix + it }.toHashSet()
        return entries.filter { it.level in set }
    }

    /** 음원 있는 책 (hasAudio == 1) */
    fun audioEntries(): List<Entry> = entries.filter { it.hasAudio }

    /** 표지·목록에 같은 책이 반복되지 않게 (제목+단계) 중복을 걸러 낸다 */
    fun distinctForDisplay(list: List<Entry>): List<Entry> {
        val seen = HashSet<String>(list.size * 2)
        val out = ArrayList<Entry>(list.size)
        for (e in list) {
            val key = e.displayTitle.lowercase() + "|" + e.level
            if (seen.add(key)) out.add(e)
        }
        return out
    }

    fun levelOrder(level: String): Int {
        val n = level.drop(1).toIntOrNull() ?: 99
        return when {
            level.startsWith("J") -> n
            level.startsWith("K") -> 100 + n
            else -> 500
        }
    }

    private val WHITESPACE_RE = Regex("\\s+")

    /**
     * 제목·저자·분류 실시간 검색 (최대 limit권).
     * 레벨 문자열("J4")을 넣으면 그 단계 책을 돌려준다.
     */
    fun search(query: String, limit: Int = 80): List<Entry> {
        if (loadedCount <= 0) return emptyList()
        val q = query.trim()
        if (q.isEmpty()) return emptyList()

        val upper = q.uppercase()
        if (levelCounts.containsKey(upper)) {
            return distinctForDisplay(entriesForLevel(upper))
                .sortedWith(compareBy({ it.displayTitle.lowercase() }))
                .take(limit)
        }

        val qLower = q.lowercase()
        val tokens = qLower.split(WHITESPACE_RE).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        val compact = qLower.filter { !it.isWhitespace() }

        val scored = ArrayList<Pair<Entry, Int>>(256)
        for (e in entries) {
            var ok = true
            for (t in tokens) {
                if (!e.matchesLower(t)) {
                    ok = false
                    break
                }
            }
            if (!ok) {
                // 띄어쓰기를 무시한 일치 (예: "magic treehouse" → magictreehouse)
                if (compact.length < 2 || !e.normTitle.contains(compact)) continue
            }
            val titleLower = e.displayTitle.lowercase()
            val score = when {
                titleLower == qLower -> 0
                titleLower.startsWith(qLower) -> 1
                e.normTitle.startsWith(compact) -> 2
                titleLower.contains(qLower) -> 3
                e.normTitle.contains(compact) -> 4
                else -> 5
            }
            scored.add(e to score)
        }
        scored.sortWith(
            compareBy<Pair<Entry, Int>>(
                { it.second },
                { levelOrder(it.first.level) },
                { it.first.displayTitle.lowercase() }
            )
        )
        val out = ArrayList<Entry>(limit)
        val seen = HashSet<String>(limit * 2)
        for ((e, _) in scored) {
            val key = e.displayTitle.lowercase() + "|" + e.level
            if (seen.add(key)) {
                out.add(e)
                if (out.size >= limit) break
            }
        }
        return out
    }

    // ------------------------------------------------------------------ 매칭

    /**
     * ISBN 우선 + 제목/저자 매칭 (v1.4).
     *  - ownedIsbns 에 ISBN 이 있으면 즉시 owned = true 로 반환 (제목 매칭 결과가 있으면 그 단계 정보에 덮어쓴다)
     *  - 없으면 기존 find(title, author) 결과를 그대로 반환
     */
    fun findByIsbnOrTitle(isbn: String?, title: String?, author: String?): Match? {
        if (loadedCount <= 0) return null
        val normIsbn = normalizeIsbn(isbn)
        if (normIsbn.isNotEmpty() && ownedIsbnSet.contains(normIsbn)) {
            val byTitle = find(title, author)
            val e = byTitle?.entry?.copy(owned = true) ?: OWNED_ISBN_ENTRY
            return Match(e, 100.0, "owned-isbn")
        }
        return find(title, author)
    }

    /** ownedIsbns 에 들어 있는 ISBN 인지 */
    fun isOwnedIsbn(isbn: String?): Boolean {
        if (loadedCount <= 0) return false
        val normIsbn = normalizeIsbn(isbn)
        return normIsbn.isNotEmpty() && ownedIsbnSet.contains(normIsbn)
    }

    fun find(title: String?, author: String? = null): Match? {
        if (loadedCount <= 0) return null
        if (title.isNullOrBlank()) return null
        val variants = titleVariants(title)
        if (variants.isEmpty()) return null
        val qAuthor = authorTokens(author ?: "")
        val qPrimary = variants[0]

        var best: Match? = null
        var bestScore = 0.0

        // 1·2순위: 완전 일치 / 시리즈 꼬리 제거 일치
        for ((i, v) in variants.withIndex()) {
            val exactScore = if (i == 0) 100.0 else 96.0
            exactMap[v]?.let { e ->
                val s = adjustScore(exactScore, partial = false, entry = e, qAuthor = qAuthor)
                if (s != null && s > bestScore) {
                    bestScore = s
                    best = Match(e, s, "exact")
                }
            }
            seriesMap[v]?.forEach { e ->
                val s = adjustScore(if (i == 0) 90.0 else 86.0, partial = false, entry = e, qAuthor = qAuthor)
                if (s != null && s > bestScore) {
                    bestScore = s
                    best = Match(e, s, "series")
                }
            }
        }
        if (best != null) return best

        // 3순위: 포함 일치 (긴 쪽 대비 75% 이상, 6자 이상) — 저자 겹침 보너스
        if (qPrimary.length < 6) return null
        for (e in entries) {
            val bt = e.normTitle
            if (bt.isEmpty()) continue
            val core = if (bt.endsWith("시리즈")) bt.dropLast(3) else bt
            val shorter: String
            val longer: String
            if (qPrimary.length <= core.length) {
                shorter = qPrimary
                longer = core
            } else {
                shorter = core
                longer = qPrimary
            }
            if (longer.length < 6 || !longer.contains(shorter)) continue
            val ratio = shorter.length.toDouble() / longer.length.toDouble()
            if (ratio < 0.75) continue
            var s = 55.0 + 20.0 * ratio
            if (qAuthor.isNotEmpty() && e.author.isNotBlank()) {
                val overlap = qAuthor.any { it in e.authorTokens }
                if (!overlap) continue          // partial 은 작가가 다르면 채택하지 않는다
                s += 8.0
            }
            if (s > bestScore) {
                bestScore = s
                best = Match(e, s, "partial")
            }
        }
        return best
    }

    private fun adjustScore(base: Double, partial: Boolean, entry: Entry, qAuthor: Set<String>): Double? {
        if (qAuthor.isEmpty() || entry.author.isBlank()) return base
        val overlap = qAuthor.any { it in entry.authorTokens }
        return when {
            overlap -> base + 8.0
            partial -> null
            else -> base - 6.0
        }
    }

    // ------------------------------------------------------------------ 정규화 (app.py 와 동일 규칙)

    private val SPELL_MAP = mapOf(
        "marvellous" to "marvelous", "colour" to "color", "favourite" to "favorite", "grey" to "gray",
        "theatre" to "theater", "centre" to "center", "litre" to "liter", "metre" to "meter",
        "humour" to "humor", "neighbour" to "neighbor", "behaviour" to "behavior", "honour" to "honor",
        "rumour" to "rumor", "armour" to "armor", "flavour" to "flavor", "mould" to "mold",
        "plough" to "plow", "jewellery" to "jewelry", "programme" to "program", "catalogue" to "catalog",
        "dialogue" to "dialog", "defence" to "defense", "offence" to "offense", "licence" to "license",
        "analyse" to "analyze", "realise" to "realize", "recognise" to "recognize",
        "apologise" to "apologize", "organise" to "organize", "cosy" to "cozy", "pyjamas" to "pajamas",
        "traveller" to "traveler", "travelling" to "traveling", "travelled" to "traveled",
        "mummies" to "mommies", "mummy" to "mommy"
    )

    private val SPELL_RE = Regex(
        SPELL_MAP.keys.sortedByDescending { it.length }.joinToString("|")
    )
    private val PAREN_RE = Regex("\\([^)]*\\)|\\[[^\\]]*\\]")
    private val PREFIX_RE = Regex("^\\s*(?:합본|세트|전권|전집)\\s*[:：]\\s*")
    private val COLON_RE = Regex("[:：]")
    private val ARTICLE_RE = Regex("^(?:the|a|an)\\s+")
    private val NON_WORD_RE = Regex("[^0-9a-z가-힣]")
    private val DASH_SUBTITLE_RE = Regex("\\s*[-–—]\\s*.*$")
    private val AUTHOR_TOKEN_RE = Regex("[a-z]{2,}|[가-힣]{2,}")

    private val AUTHOR_STOP = setOf(
        "by", "and", "illustrated", "illustrator", "author", "written", "with", "the", "for",
        "글", "그림", "지음", "옮김", "옮긴이", "원작", "감수", "번역", "편저", "저"
    )

    private fun cleanTitle(raw: String): String {
        var s = PAREN_RE.replace(raw, " ")
        s = s.replace("&", " and ")
        s = PREFIX_RE.replace(s.trim(), "")
        return s
    }

    private fun finishNorm(raw: String): String {
        var s = raw.trim().lowercase()
        s = ARTICLE_RE.replace(s, "")
        s = NON_WORD_RE.replace(s, "")
        return SPELL_RE.replace(s) { m -> SPELL_MAP[m.value] ?: m.value }
    }

    fun normTitle(raw: String): String =
        finishNorm(cleanTitle(raw).split(COLON_RE).firstOrNull() ?: "")

    /** 매칭 우선순위대로 정규화 제목 후보 (정식 제목 → 부제/전체). app.py `_title_variants` 와 동일. */
    fun titleVariants(title: String): List<String> {
        val cleaned = cleanTitle(title.trim())
        val parts = cleaned.split(COLON_RE)
        val out = ArrayList<String>()

        fun add(s: String) {
            val n = finishNorm(s)
            if (n.length >= 2 && !out.contains(n)) out.add(n)
        }

        add(parts[0])
        if (parts.size > 1) {
            add(parts.last())
            add(cleaned)
        } else {
            add(cleaned)
        }
        add(DASH_SUBTITLE_RE.replace(parts[0], ""))
        return out
    }

    fun authorTokens(s: String): Set<String> {
        val cleaned = PAREN_RE.replace(s.lowercase(), " ")
        val out = HashSet<String>()
        for (m in AUTHOR_TOKEN_RE.findAll(cleaned)) {
            val tok = m.value
            if (tok !in AUTHOR_STOP) out.add(tok)
        }
        return out
    }
}
