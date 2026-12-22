package com.hahane.scanner

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject

/**
 * 스캔 목록(SharedPreferences "hahane_scanner/history")과
 * 피클 「하하네 도서」 연동(클립보드 HAHA_BOOK: 복사 + pickle:// 딥링크)을
 * 홈 화면(MainActivity)과 스캐너(ScannerActivity)가 함께 쓴다.
 */
object ScannerHistory {

    const val PREFS_NAME = "hahane_scanner"
    private const val KEY_HISTORY = "history"
    const val PICKLE_BOOKS_URI = "pickle://mini-app?id=ba2350e6-f514-4152-a8cd-dfee7146fde9"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): MutableList<ScanItem> {
        val out = ArrayList<ScanItem>()
        try {
            val raw = prefs(context).getString(KEY_HISTORY, "[]") ?: "[]"
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    ScanItem(
                        isbn = o.optString("isbn"),
                        title = o.optString("title"),
                        author = o.optString("author"),
                        publisher = o.optString("publisher"),
                        pages = o.optInt("pages"),
                        coverUrl = o.optString("coverUrl"),
                        time = o.optLong("time")
                    )
                )
            }
        } catch (_: Exception) {
            out.clear()
        }
        return out
    }

    fun persist(context: Context, history: List<ScanItem>) {
        val arr = JSONArray()
        for (h in history) {
            arr.put(
                JSONObject().apply {
                    put("isbn", h.isbn)
                    put("title", h.title)
                    put("author", h.author)
                    put("publisher", h.publisher)
                    put("pages", h.pages)
                    put("coverUrl", h.coverUrl)
                    put("time", h.time)
                }
            )
        }
        prefs(context).edit().putString(KEY_HISTORY, arr.toString()).apply()
    }

    /** 같은 책(같은 ISBN, ISBN이 없으면 같은 제목)은 한 번만 남기고 맨 앞에 추가 */
    fun add(context: Context, history: MutableList<ScanItem>, item: ScanItem) {
        val title = item.title.trim()
        history.removeAll {
            if (item.isbn.isNotBlank() && it.isbn.isNotBlank()) it.isbn == item.isbn
            else it.title.trim() == title && it.isbn == item.isbn
        }
        history.add(0, item)
        persist(context, history)
    }

    // 파이프(|)와 줄바꿈은 HAHA_BOOK 구분자로 쓰므로 공백으로 치환한다
    fun sanitizeField(value: String?): String =
        (value ?: "").replace(Regex("[\\r\\n\\u2028\\u2029|]"), " ").trim()

    /** HAHA_BOOK / HAHA_BOOKS 형식의 한 줄: isbn|title|author|publisher|pages */
    fun bookLine(item: ScanItem): String =
        listOf(
            sanitizeField(item.isbn),
            sanitizeField(item.title),
            sanitizeField(item.author),
            sanitizeField(item.publisher),
            if (item.pages > 0) item.pages.toString() else ""
        ).joinToString("|")

    fun payloadForHistory(history: List<ScanItem>): String =
        "HAHA_BOOKS:\n" + history.joinToString("\n") { bookLine(it) }

    fun copyToClipboard(context: Context, label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    /** 클립보드 복사 후 피클 앱 「하하네 도서」 딥링크 열기 */
    fun openPickleBooks(context: Context, successToast: String): Boolean {
        val uri = Uri.parse(PICKLE_BOOKS_URI)
        return try {
            val intent = Intent(Intent.ACTION_VIEW, uri)
            context.startActivity(intent)
            Toast.makeText(context, successToast, Toast.LENGTH_SHORT).show()
            true
        } catch (e: Exception) {
            Toast.makeText(
                context,
                "복사했어요! 피클 앱의 하하네 도서에서 '스캐너에서 가져오기'를 눌러 주세요.",
                Toast.LENGTH_LONG
            ).show()
            false
        }
    }

    /** 책 한 권을 클립보드 HAHA_BOOK: 으로 복사하고 피클 「하하네 도서」를 연다 */
    fun registerToShelf(activity: Activity, item: ScanItem): Boolean {
        copyToClipboard(activity, "하하네 도서 책 정보", "HAHA_BOOK:" + bookLine(item))
        return openPickleBooks(activity, "복사했어요! 피클 앱 「하하네 도서」로 이동합니다.")
    }

    /** 스캔 목록 전체를 HAHA_BOOKS: 로 복사하고 피클 「하하네 도서」를 연다 */
    fun registerHistoryToShelf(activity: Activity, history: List<ScanItem>): Boolean {
        if (history.isEmpty()) {
            Toast.makeText(activity, "등록할 책이 없어요", Toast.LENGTH_SHORT).show()
            return false
        }
        copyToClipboard(activity, "하하네 도서 책 목록", payloadForHistory(history))
        return openPickleBooks(activity, "${history.size}권 복사 완료! 피클 앱 「하하네 도서」로 이동합니다.")
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /**
     * 스캔 목록 대화상자 (📚 목록 / 스캔 목록 내비).
     * @param onChanged 목록이 바뀔 때(삭제·비우기) 호출 — 버튼 숫자 갱신용
     * @param onDismiss 닫힐 때 호출 — 스캐너 카메라 재개용
     */
    fun showHistoryDialog(
        activity: AppCompatActivity,
        onChanged: () -> Unit = {},
        onDismiss: (() -> Unit)? = null
    ) {
        val history = load(activity)

        val dialog = AlertDialog.Builder(activity).create()
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 18), dp(activity, 18), dp(activity, 12))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(activity, 18).toFloat()
            }
        }

        val header = TextView(activity).apply {
            textSize = 18f
            setTextColor(Color.parseColor("#111827"))
            setTypeface(typeface, Typeface.BOLD)
        }
        header.text = "📚 스캔 목록 (${history.size}권)"
        root.addView(header)

        val subHeader = TextView(activity).apply {
            text = "같은 책은 한 번만 저장돼요 · 「🏠 전체 우리집 책장 등록」을 누르면 피클 앱 「하하네 도서」로 바로 넘어가요"
            textSize = 11f
            setTextColor(Color.parseColor("#6B7280"))
            setPadding(0, dp(activity, 4), 0, dp(activity, 8))
        }
        root.addView(subHeader)

        val listLayout = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(activity, 330)
            )
        }
        scroll.addView(listLayout)
        root.addView(scroll)

        fun refresh() {
            listLayout.removeAllViews()
            header.text = "📚 스캔 목록 (${history.size}권)"
            if (history.isEmpty()) {
                val empty = TextView(activity).apply {
                    text = "아직 찍은 책이 없어요.\n책 뒷면 바코드를 찍으면 여기에 쌓여요."
                    textSize = 14f
                    setTextColor(Color.parseColor("#6B7280"))
                    gravity = Gravity.CENTER
                    setPadding(0, dp(activity, 30), 0, dp(activity, 30))
                }
                listLayout.addView(empty)
                return
            }
            for (item in history) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(activity, 6), 0, dp(activity, 6))
                }
                val textCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                }
                textCol.addView(TextView(activity).apply {
                    text = item.title.ifBlank { "(제목 없음)" }
                    textSize = 15f
                    setTextColor(Color.parseColor("#111827"))
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 2
                })
                val parts = ArrayList<String>()
                if (item.isbn.isNotBlank()) parts.add(item.isbn)
                if (item.author.isNotBlank()) parts.add(item.author)
                if (parts.isNotEmpty()) {
                    textCol.addView(TextView(activity).apply {
                        text = parts.joinToString(" · ")
                        textSize = 12f
                        setTextColor(Color.parseColor("#6B7280"))
                        maxLines = 2
                    })
                }
                val extraParts = ArrayList<String>()
                if (item.publisher.isNotBlank()) extraParts.add(item.publisher)
                if (item.pages > 0) extraParts.add("${item.pages}쪽")
                if (extraParts.isNotEmpty()) {
                    textCol.addView(TextView(activity).apply {
                        text = extraParts.joinToString(" · ")
                        textSize = 11f
                        setTextColor(Color.parseColor("#9CA3AF"))
                    })
                }

                val copyBtn = Button(activity).apply {
                    text = "복사"
                    textSize = 12f
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(dp(activity, 8), 0, dp(activity, 8), 0)
                    setOnClickListener {
                        val payload = if (item.isbn.isNotBlank()) item.isbn else "HAHA_BOOK:" + bookLine(item)
                        copyToClipboard(activity, "ISBN", payload)
                        Toast.makeText(
                            activity,
                            if (item.isbn.isNotBlank()) "ISBN 복사했어요: ${item.isbn}" else "제목 복사했어요",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                val delBtn = Button(activity).apply {
                    text = "삭제"
                    textSize = 12f
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(dp(activity, 8), 0, dp(activity, 8), 0)
                    setOnClickListener {
                        history.removeAll {
                            if (item.isbn.isNotBlank() && it.isbn.isNotBlank()) it.isbn == item.isbn
                            else it.title == item.title && it.isbn == item.isbn
                        }
                        persist(activity, history)
                        onChanged()
                        refresh()
                    }
                }
                row.addView(textCol)
                row.addView(
                    copyBtn,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 42))
                )
                row.addView(
                    delBtn,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 42)).apply {
                        marginStart = dp(activity, 2)
                    }
                )
                listLayout.addView(row)
                listLayout.addView(View(activity).apply {
                    setBackgroundColor(Color.parseColor("#E5E7EB"))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(activity, 1)
                    )
                })
            }
        }
        refresh()

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 8), 0, 0)
        }
        val registerAllBtn = Button(activity).apply {
            text = "🏠 전체 우리집 책장 등록"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(activity, 52)
            setOnClickListener {
                val opened = registerHistoryToShelf(activity, history)
                if (opened) dialog.dismiss()
            }
        }
        root.addView(
            registerAllBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(activity, 10)
            }
        )
        val copyAllBtn = Button(activity).apply {
            text = "📋 전체 복사"
            textSize = 12f
            setPadding(dp(activity, 4), 0, dp(activity, 4), 0)
            setOnClickListener {
                if (history.isEmpty()) {
                    Toast.makeText(activity, "복사할 목록이 없어요", Toast.LENGTH_SHORT).show()
                } else {
                    val text = history.joinToString("\n") { h ->
                        "${h.isbn} | ${h.title.ifBlank { "" }} | ${h.author.ifBlank { "" }}"
                    }
                    copyToClipboard(activity, "스캔 목록", text)
                    Toast.makeText(activity, "${history.size}권 전체 복사했어요", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val clearBtn = Button(activity).apply {
            text = "전체 비우기"
            textSize = 12f
            setPadding(dp(activity, 4), 0, dp(activity, 4), 0)
            setOnClickListener {
                if (history.isEmpty()) return@setOnClickListener
                AlertDialog.Builder(activity)
                    .setTitle("전체 비우기")
                    .setMessage("스캔 목록 ${history.size}권을 모두 지울까요?")
                    .setPositiveButton("비우기") { _, _ ->
                        history.clear()
                        persist(activity, history)
                        onChanged()
                        refresh()
                        Toast.makeText(activity, "목록을 비웠어요", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("취소", null)
                    .show()
            }
        }
        val closeBtn = Button(activity).apply {
            text = "닫기"
            textSize = 12f
            setPadding(dp(activity, 4), 0, dp(activity, 4), 0)
            setOnClickListener { dialog.dismiss() }
        }
        btnRow.addView(
            copyAllBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        btnRow.addView(
            clearBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(activity, 4)
            }
        )
        btnRow.addView(
            closeBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(activity, 4)
            }
        )
        root.addView(btnRow)

        dialog.setView(root)
        dialog.setOnDismissListener { onDismiss?.invoke() }
        dialog.show()
        val width = (activity.resources.displayMetrics.widthPixels - dp(activity, 28))
            .coerceAtLeast(dp(activity, 280))
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }
}
