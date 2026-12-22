package com.hahane.scanner

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * ISBN으로 책 정보를 OpenLibrary + Google Books에서 병렬 조회한다. (전체 5초 타임아웃)
 * Google Books 결과는 industryIdentifiers가 요청한 ISBN과 일치하는 항목만 사용한다.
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

    private val pool = Executors.newFixedThreadPool(4) { r ->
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

    suspend fun lookup(isbn: String): BookInfo? = coroutineScope {
        val googleDeferred = async { runWithTimeout(4800) { fetchGoogle(isbn) } }
        val openDeferred = async { runWithTimeout(4800) { fetchOpenLibrary(isbn) } }
        merge(isbn, googleDeferred.await(), openDeferred.await())
    }

    private fun merge(isbn: String, google: BookInfo?, open: BookInfo?): BookInfo? {
        if (google == null && open == null) return null
        val title = google?.title?.takeIf { it.isNotBlank() }
            ?: open?.title?.takeIf { it.isNotBlank() }
            ?: return null
        val authors = google?.authors?.takeIf { it.isNotBlank() }
            ?: open?.authors?.takeIf { it.isNotBlank() }
        val publisher = google?.publisher?.takeIf { it.isNotBlank() }
            ?: open?.publisher?.takeIf { it.isNotBlank() }
        val pages = google?.pages ?: open?.pages
        val cover = google?.coverUrl?.takeIf { it.isNotBlank() }
            ?: open?.coverUrl?.takeIf { it.isNotBlank() }
        return BookInfo(
            isbn = isbn,
            title = title,
            authors = authors,
            publisher = publisher,
            pages = pages,
            coverUrl = cover,
            source = if (google != null) "google" else "openlibrary"
        )
    }

    private fun httpGet(url: String): String? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 3000
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "HahaneScanner/1.0 (Android)")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            return null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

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
