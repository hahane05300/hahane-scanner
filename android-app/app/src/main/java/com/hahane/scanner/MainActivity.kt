package com.hahane.scanner

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * 「하하네 책나무」 홈 화면 (하하네 스캐너 v1.4).
 *
 * - 상단 올리브그린 바: 단계DB 배지 · 하하네 책나무 · 📚 목록(N)
 * - 검색 + 바코드 바: 제목/저자 → 내부 JamsuneDb 실시간 검색, ISBN → BookLookup 조회,
 *   오른쪽 바코드 아이콘 → ScannerActivity(초고속 카메라 스캐너)
 * - 본문: 단계 칩(전체 · 🏠 보유 · J0~J10 · K4~K10 · 🎧 음원) + 가로 스크롤 섹션
 *   (🏠 우리집 책장 보유 · 한글책 · 영어책 · 음원)
 * - v1.4: jamsune_index.json v2의 owned(7번째 필드)로 우리집 책장 961권 보유 표시
 * - 하단 내비: 책나무 / 바코드 스캔 / 음원 / 스캔 목록
 *
 * 책 목록은 기기에 한 번 저장해 둔 앱 내부 파일(filesDir/jamsune_index.json)만 읽어 그린다.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var dbButton: Button
    private lateinit var listButton: Button
    private lateinit var searchInput: EditText
    private lateinit var searchGoButton: TextView
    private lateinit var scanButton: ImageView
    private lateinit var chipRow: LinearLayout
    private lateinit var homeScroll: ScrollView
    private lateinit var homeContent: LinearLayout
    private lateinit var filterPanel: View
    private lateinit var filterTitle: TextView
    private lateinit var filterBackButton: Button
    private lateinit var filterScroll: ScrollView
    private lateinit var filterContent: LinearLayout
    private lateinit var searchPanel: View
    private lateinit var searchSummary: TextView
    private lateinit var searchClearButton: Button
    private lateinit var searchScroll: ScrollView
    private lateinit var searchContent: LinearLayout
    private lateinit var navTree: TextView
    private lateinit var navScan: TextView
    private lateinit var navAudio: TextView
    private lateinit var navList: TextView

    private val history = ArrayList<ScanItem>()
    private val chipViews = LinkedHashMap<String, TextView>()
    private var renderedCount = -1

    private var selectedChip: String? = null
    private var filterPool: List<JamsuneDb.Entry> = emptyList()
    private var filterShown = 0
    private var filterShownTitle = ""
    private var filterFooter: View? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingSearch: Runnable? = null

    // 잠수네 단계 DB(jamsune_index.json) 파일 선택기 — SAF(OpenDocument), 저장소 권한 불필요
    private val dbFilePicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importJamsuneDb(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        dbButton = findViewById(R.id.dbButton)
        listButton = findViewById(R.id.listButton)
        searchInput = findViewById(R.id.searchInput)
        searchGoButton = findViewById(R.id.searchGoButton)
        scanButton = findViewById(R.id.scanButton)
        chipRow = findViewById(R.id.chipRow)
        homeScroll = findViewById(R.id.homeScroll)
        homeContent = findViewById(R.id.homeContent)
        filterPanel = findViewById(R.id.filterPanel)
        filterTitle = findViewById(R.id.filterTitle)
        filterBackButton = findViewById(R.id.filterBackButton)
        filterScroll = findViewById(R.id.filterScroll)
        filterContent = findViewById(R.id.filterContent)
        searchPanel = findViewById(R.id.searchPanel)
        searchSummary = findViewById(R.id.searchSummary)
        searchClearButton = findViewById(R.id.searchClearButton)
        searchScroll = findViewById(R.id.searchScroll)
        searchContent = findViewById(R.id.searchContent)
        navTree = findViewById(R.id.navTree)
        navScan = findViewById(R.id.navScan)
        navAudio = findViewById(R.id.navAudio)
        navList = findViewById(R.id.navList)

        loadHistory()
        updateListButton()
        updateDbButton()
        buildChips()
        setupListeners()
        updateNav("tree")
        renderHome()

        // 앱 내부 전용 저장소에 저장해 둔 잠수네 단계 DB 자동 로드 (백그라운드)
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                JamsuneDb.loadFromInternal(applicationContext)
            }
            updateDbButton()
            if (ok) {
                renderHome()
                val q = searchInput.text.toString().trim()
                if (q.isNotEmpty() && searchPanel.visibility == View.VISIBLE) onQueryChanged(q)
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (homeScroll.visibility == View.VISIBLE) {
                    finish()
                } else {
                    showHome()
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        loadHistory()
        updateListButton()
        val count = JamsuneDb.count()
        if (count != renderedCount) {
            updateDbButton()
            renderHome()
        }
    }

    override fun onDestroy() {
        pendingSearch?.let { mainHandler.removeCallbacks(it) }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 리스너

    private fun setupListeners() {
        dbButton.setOnClickListener { showDbDialog() }
        listButton.setOnClickListener { showHistoryDialog() }
        scanButton.setOnClickListener { openScanner() }
        searchGoButton.setOnClickListener { doSearch() }

        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                doSearch()
                true
            } else {
                false
            }
        }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim() ?: ""
                pendingSearch?.let { mainHandler.removeCallbacks(it) }
                if (q.isEmpty()) {
                    if (searchPanel.visibility == View.VISIBLE) showHome()
                    return
                }
                val r = Runnable { onQueryChanged(q) }
                pendingSearch = r
                mainHandler.postDelayed(r, 240)
            }
        })

        filterBackButton.setOnClickListener { showHome() }
        searchClearButton.setOnClickListener {
            searchInput.setText("")
            showHome()
        }

        navTree.setOnClickListener { showHome() }
        navScan.setOnClickListener { openScanner() }
        navAudio.setOnClickListener { applyChip("🎧 음원") }
        navList.setOnClickListener { showHistoryDialog() }
    }

    // ---------------------------------------------------------------- 화면 전환

    private fun openScanner() {
        try {
            startActivity(Intent(this, ScannerActivity::class.java))
        } catch (e: Exception) {
            toast("스캐너를 열 수 없어요: ${e.message}")
        }
    }

    private fun updateNav(active: String) {
        val on = Color.parseColor("#A6D155")
        val off = Color.parseColor("#9CA3AF")
        navTree.setTextColor(if (active == "tree") on else off)
        navAudio.setTextColor(if (active == "audio") on else off)
        navList.setTextColor(if (active == "list") on else off)
        navScan.setTextColor(if (active == "scan") on else off)
    }

    /** 홈(가로 스크롤 섹션 3개)으로 돌아간다 */
    private fun showHome() {
        selectedChip = null
        for ((_, v) in chipViews) styleChip(v, false)
        filterPanel.visibility = View.GONE
        searchPanel.visibility = View.GONE
        if (searchInput.text.isNotEmpty()) searchInput.setText("")
        homeScroll.visibility = View.VISIBLE
        homeScroll.scrollTo(0, 0)
        updateNav("tree")
    }

    // ---------------------------------------------------------------- 상단 바 (DB 배지 · 목록)

    private fun updateDbButton() {
        if (JamsuneDb.isLoaded()) {
            val count = String.format("%,d", JamsuneDb.count())
            dbButton.text = "단계DB\n✓ $count"
            dbButton.setTextColor(Color.WHITE)
            dbButton.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#15803D"))
        } else {
            dbButton.text = "단계DB\n미등록"
            dbButton.setTextColor(Color.parseColor("#F3F4F6"))
            dbButton.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#40FFFFFF"))
        }
    }

    private fun showDbDialog() {
        val message = if (JamsuneDb.isLoaded()) {
            val detail = JamsuneDb.countsDetailText()
            val sb = StringBuilder()
            sb.append("현재 저장된 단계 DB: ")
                .append(String.format("%,d", JamsuneDb.count()))
                .append("권")
            if (JamsuneDb.ownedCount() > 0) {
                sb.append(" · 🏠 우리집 보유 ")
                    .append(String.format("%,d", JamsuneDb.ownedCount()))
                    .append("권")
            }
            sb.append("\n").append(JamsuneDb.summaryText())
            if (detail.isNotBlank()) {
                sb.append("\n\n").append(detail)
            }
            if (JamsuneDb.ownedCount() > 0) {
                sb.append("\n\n🏠 보유 표시가 있는 책은 이미 우리집 책장에 있는 책이에요.")
            }
            sb.append("\n\n이 파일은 이 기기의 앱 내부 저장소에만 보관돼요.")
            sb.append("\n파일을 다시 불러오면 새 목록으로 바꿀 수 있어요.")
            sb.toString()
        } else {
            "아직 잠수네 단계 DB가 등록되지 않았어요.\n\n" +
                "jamsune_index.json 파일을 한 번만 불러오면 홈 화면에 한글책·영어책·" +
                "음원 있는 책이 표지 카드로 보이고, 바코드를 찍을 때도 잠수네 책나무 " +
                "단계(J0~J10 · K4~K10)와 음원 표시가 바로 떠요.\n\n" +
                "① 아래 '파일 불러오기'를 누르고\n" +
                "② 폰에 저장된 jamsune_index.json을 고르세요."
        }
        AlertDialog.Builder(this)
            .setTitle("📚 잠수네 단계 DB")
            .setMessage(message)
            .setPositiveButton("파일 불러오기") { _, _ ->
                try {
                    dbFilePicker.launch(arrayOf("application/json", "*/*"))
                } catch (_: Exception) {
                    toast("파일 선택기를 열 수 없어요")
                }
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun importJamsuneDb(uri: Uri) {
        toast("단계 DB를 불러오는 중…")
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) {
                try {
                    JamsuneDb.installFromUri(applicationContext, uri)
                } catch (_: Exception) {
                    -1
                }
            }
            updateDbButton()
            if (n > 0) {
                val owned = JamsuneDb.ownedCount()
                val ownedPart = if (owned > 0) " · 🏠 보유 ${String.format("%,d", owned)}권" else ""
                toast("잠수네 단계 DB ${String.format("%,d", n)}권 등록 완료!$ownedPart")
                renderHome()
                val q = searchInput.text.toString().trim()
                if (q.isNotEmpty()) {
                    onQueryChanged(q)
                } else {
                    showHome()
                }
            } else {
                toast("파일을 읽지 못했어요. jamsune_index.json 파일인지 확인해 주세요.")
            }
        }
    }

    // ---------------------------------------------------------------- 단계 칩

    private fun buildChips() {
        chipRow.removeAllViews()
        chipViews.clear()
        val labels = ArrayList<String>()
        labels.add("전체")
        labels.add("🏠 보유")
        for (i in 0..10) labels.add("J$i")
        for (i in 4..10) labels.add("K$i")
        labels.add("🎧 음원")
        for (label in labels) {
            val tv = TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener { applyChip(label) }
            }
            styleChip(tv, false)
            chipViews[label] = tv
            chipRow.addView(tv)
        }
    }

    private fun styleChip(tv: TextView, selected: Boolean) {
        tv.setTextColor(if (selected) Color.WHITE else Color.parseColor("#4B5563"))
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            if (selected) {
                setColor(Color.parseColor("#5A7D1E"))
            } else {
                setColor(Color.WHITE)
                setStroke(dp(1), Color.parseColor("#CBD5B6"))
            }
        }
    }

    /** 단계/음원 칩을 눌렀을 때: 해당 단계 책 목록을 연다 */
    private fun applyChip(label: String) {
        if (!JamsuneDb.isLoaded()) {
            showHome()
            showDbDialog()
            return
        }
        selectedChip = label
        for ((k, v) in chipViews) styleChip(v, k == label)
        pendingSearch?.let { mainHandler.removeCallbacks(it) }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                when {
                    label == "전체" -> "전체" to JamsuneDb.distinctForDisplay(JamsuneDb.allEntries())
                        .sortedWith(
                            compareBy(
                                { JamsuneDb.levelOrder(it.level) },
                                { it.displayTitle.lowercase() }
                            )
                        )
                    label == "🏠 보유" -> "🏠 우리집 책장 보유" to JamsuneDb.distinctOwned()
                        .sortedWith(
                            compareBy(
                                { JamsuneDb.levelOrder(it.level) },
                                { it.displayTitle.lowercase() }
                            )
                        )
                    label == "🎧 음원" -> "🎧 음원 있는 책" to JamsuneDb.distinctForDisplay(JamsuneDb.audioEntries())
                        .sortedWith(
                            compareBy(
                                { JamsuneDb.levelOrder(it.level) },
                                { it.displayTitle.lowercase() }
                            )
                        )
                    else -> label to JamsuneDb.distinctForDisplay(JamsuneDb.entriesForLevel(label))
                        .sortedWith(compareBy { it.displayTitle.lowercase() })
                }
            }
            if (selectedChip != label) return@launch
            openFilter(result.first, result.second)
            updateNav(if (label == "🎧 음원") "audio" else "")
        }
    }

    // ---------------------------------------------------------------- 홈 본문 (섹션 3개)

    private fun renderHome() {
        renderedCount = JamsuneDb.count()
        homeContent.removeAllViews()
        if (!JamsuneDb.isLoaded()) {
            buildEmptyCard()
            return
        }
        val rnd = Random(System.currentTimeMillis())
        val koreanAll = JamsuneDb.distinctForDisplay(JamsuneDb.entriesForLevels("K", 4, 10))
            .sortedWith(compareBy({ JamsuneDb.levelOrder(it.level) }, { it.displayTitle.lowercase() }))
        val englishAll = JamsuneDb.distinctForDisplay(JamsuneDb.entriesForLevels("J", 0, 10))
            .sortedWith(compareBy({ JamsuneDb.levelOrder(it.level) }, { it.displayTitle.lowercase() }))
        val audioAll = JamsuneDb.distinctForDisplay(JamsuneDb.audioEntries())
            .sortedWith(compareBy({ JamsuneDb.levelOrder(it.level) }, { it.displayTitle.lowercase() }))

        val ownedAll = JamsuneDb.distinctOwned()
            .sortedWith(compareBy({ JamsuneDb.levelOrder(it.level) }, { it.displayTitle.lowercase() }))

        val koreanPick = koreanAll.shuffled(rnd).take(20)
        val englishPick = englishAll.shuffled(rnd).take(20)
        val audioPick = audioAll.shuffled(rnd).take(20)
        val ownedPick = ownedAll.shuffled(rnd).take(20)

        if (ownedPick.isNotEmpty()) {
            addSection("🏠 우리집 책장 보유", ownedPick) { applyChip("🏠 보유") }
        }
        addSection("한글책 K4~K10", koreanPick) { openStandaloneFilter("한글책 K4~K10", koreanAll) }
        addSection("영어책 J0~J10", englishPick) { openStandaloneFilter("영어책 J0~J10", englishAll) }
        addSection("영어책 음원 있는 책", audioPick) { applyChip("🎧 음원") }

        homeContent.addView(TextView(this).apply {
            text = "🏠 = 이미 우리집 책장에 있는 책 · 표지를 누르면 상세 정보와 「🏠 우리집 책장 등록」 버튼이 나와요"
            textSize = 11f
            setTextColor(Color.parseColor("#8A937C"))
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(16), dp(12), dp(6))
        })
    }

    private fun addSection(title: String, entries: List<JamsuneDb.Entry>, onSeeAll: () -> Unit) {
        if (entries.isEmpty()) return

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(16), dp(8), dp(2))
        }
        header.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#668A20"))
            layoutParams = LinearLayout.LayoutParams(dp(4), dp(20)).apply { marginEnd = dp(8) }
        })
        header.addView(TextView(this).apply {
            text = title
            textSize = 19f
            setTextColor(Color.parseColor("#111827"))
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(this).apply {
            text = "전체 보기 ›"
            textSize = 13f
            setTextColor(Color.parseColor("#5A7D1E"))
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener { onSeeAll() }
        })
        homeContent.addView(header)

        homeContent.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#B5CC7A"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply { setMargins(dp(12), 0, dp(12), dp(4)) }
        })

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        for (e in entries) row.addView(makeCoverCard(e))
        val hsv = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        hsv.addView(row)
        homeContent.addView(hsv)
    }

    /** DB 미등록 시 1회 등록 안내 카드 */
    private fun buildEmptyCard() {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.WHITE)
                setStroke(dp(1), Color.parseColor("#E2E8D5"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(12), dp(14), dp(12), 0) }
        }
        card.addView(TextView(this).apply {
            text = "🌳 잠수네 책나무 홈을 준비했어요"
            textSize = 18f
            setTextColor(Color.parseColor("#111827"))
            setTypeface(typeface, Typeface.BOLD)
        })
        card.addView(TextView(this).apply {
            text = "폰에 저장해 둔 잠수네 단계 DB(jamsune_index.json)를 한 번만 불러오면 " +
                "여기 홈에 한글책·영어책·음원 있는 책이 표지 카드로 바로 보여요.\n" +
                "바코드를 찍을 때도 잠수네 단계(J0~J10 · K4~K10)가 바로 떠요."
            textSize = 14f
            setTextColor(Color.parseColor("#374151"))
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(10), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = "🔒 파일은 이 기기의 앱 내부 저장소에만 보관되고, 어디로도 올라가지 않아요."
            textSize = 12f
            setTextColor(Color.parseColor("#6B7280"))
            setPadding(0, dp(8), 0, 0)
        })
        card.addView(Button(this).apply {
            text = "📂 단계DB 파일 불러오기"
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = false
            minHeight = dp(52)
            setOnClickListener {
                try {
                    dbFilePicker.launch(arrayOf("application/json", "*/*"))
                } catch (_: Exception) {
                    toast("파일 선택기를 열 수 없어요")
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        })
        homeContent.addView(card)

        // 미리보기 (자리표시용 파스텔 표지 — 실제 책 데이터 아님)
        homeContent.addView(TextView(this).apply {
            text = "미리보기 · 기기에서 불러오면 이렇게 보여요"
            textSize = 12f
            setTextColor(Color.parseColor("#8A937C"))
            setPadding(dp(14), dp(16), dp(14), dp(6))
        })
        val preview = listOf(
            Triple("K4", "한글책", false),
            Triple("K6", "한글책", false),
            Triple("J1", "영어책", false),
            Triple("J4", "영어책", true),
            Triple("J6", "영어책", true)
        )
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        for ((lv, label, audio) in preview) {
            row.addView(makePreviewCard(lv, label, audio))
        }
        val hsv = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        hsv.addView(row)
        homeContent.addView(hsv)
    }

    private fun makePreviewCard(level: String, label: String, audio: Boolean): View {
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(98), dp(138)).apply { marginEnd = dp(10) }
            background = coverBackground(level)
            alpha = 0.72f
        }
        frame.addView(TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor("#374151"))
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        })
        frame.addView(TextView(this).apply {
            text = level
            textSize = 11f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1F2937"))
                cornerRadius = dp(4).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply { setMargins(0, 0, dp(5), dp(6)) }
        })
        if (audio) {
            frame.addView(TextView(this).apply {
                text = "🎧"
                textSize = 11f
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                ).apply { setMargins(0, dp(4), dp(3), 0) }
            })
        }
        return frame
    }

    // ---------------------------------------------------------------- 표지 카드 · 목록 행

    private fun coverBackground(level: String): GradientDrawable {
        val (start, end) = coverColors(level)
        return GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(start, end)).apply {
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor("#26000000"))
        }
    }

    private fun coverColors(level: String): Pair<Int, Int> = when (level) {
        "K4" -> Color.parseColor("#FFF0F1") to Color.parseColor("#FBD5DA")
        "K5" -> Color.parseColor("#FFF7DC") to Color.parseColor("#FDE6A8")
        "K6" -> Color.parseColor("#E3F4FF") to Color.parseColor("#C4E6FB")
        "K7" -> Color.parseColor("#E5F8E8") to Color.parseColor("#C4EBCB")
        "K8" -> Color.parseColor("#F0EBFF") to Color.parseColor("#D9CDF9")
        "K9" -> Color.parseColor("#FFF0E0") to Color.parseColor("#FBD5AD")
        "K10" -> Color.parseColor("#E7ECFF") to Color.parseColor("#C3CEF8")
        "J0" -> Color.parseColor("#FFE9D6") to Color.parseColor("#FBD0AC")
        "J1" -> Color.parseColor("#FFF4D6") to Color.parseColor("#FBE3A1")
        "J2" -> Color.parseColor("#E2F5F0") to Color.parseColor("#C0E9DF")
        "J3" -> Color.parseColor("#EAF6D9") to Color.parseColor("#CDE8A8")
        "J4" -> Color.parseColor("#E9EBFF") to Color.parseColor("#C9CEFA")
        "J5" -> Color.parseColor("#FFE8F3") to Color.parseColor("#FAC7DF")
        "J6" -> Color.parseColor("#E0F7FA") to Color.parseColor("#B9E8EF")
        "J7" -> Color.parseColor("#F3E8FF") to Color.parseColor("#DDC4F7")
        "J8" -> Color.parseColor("#FFF0E6") to Color.parseColor("#FBD2B5")
        "J9" -> Color.parseColor("#E9F5E1") to Color.parseColor("#CBE7B8")
        "J10" -> Color.parseColor("#ECEFF1") to Color.parseColor("#CFD8DC")
        else -> Color.parseColor("#EEF1E6") to Color.parseColor("#D8E0C4")
    }

    /** 가로 섹션의 표지 카드 (106×150dp) — 레벨별 파스텔 표지 + 제목·작가 + 단계 배지 + 🎧 */
    private fun makeCoverCard(e: JamsuneDb.Entry): View {
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(106), dp(150)).apply { marginEnd = dp(10) }
            background = coverBackground(e.level)
            elevation = dp(2).toFloat()
            setOnClickListener { showEntryDialog(e) }
        }
        frame.addView(TextView(this).apply {
            text = e.displayTitle
            textSize = 12f
            setTextColor(Color.parseColor("#1F2937"))
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.05f)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply { setMargins(dp(9), dp(20), dp(7), dp(28)) }
        })
        if (e.author.isNotBlank()) {
            frame.addView(TextView(this).apply {
                text = e.author
                textSize = 9f
                setTextColor(Color.parseColor("#5B6472"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.BOTTOM or Gravity.START
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.START
                ).apply { setMargins(dp(9), 0, dp(36), dp(8)) }
            })
        }
        frame.addView(TextView(this).apply {
            text = if (e.isHomeOnly) "우리집" else e.levelLabel
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1F2937"))
                cornerRadius = dp(4).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply { setMargins(0, 0, dp(5), dp(6)) }
        })
        if (e.hasAudio) {
            frame.addView(TextView(this).apply {
                text = "🎧"
                textSize = 12f
                setPadding(dp(4), dp(1), dp(4), dp(1))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#E61F2937"))
                    cornerRadius = dp(10).toFloat()
                }
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                ).apply { setMargins(0, dp(5), dp(5), 0) }
            })
        }
        if (e.owned) {
            frame.addView(TextView(this).apply {
                text = "🏠 보유"
                textSize = 9f
                setTextColor(Color.WHITE)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(5), dp(1), dp(5), dp(1))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#DC2626"))
                    cornerRadius = dp(8).toFloat()
                }
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                ).apply { setMargins(dp(10), dp(5), 0, 0) }
            })
        }
        // 책등 느낌의 왼쪽 진한 띠
        frame.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#1A000000"))
            layoutParams = FrameLayout.LayoutParams(dp(6), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START)
        })
        return frame
    }

    /** 단계/검색 목록의 한 줄 행: 작은 표지 + 제목·저자·단계 배지·🎧 */
    private fun makeListRow(e: JamsuneDb.Entry): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (e.owned) "#FFF7ED" else "#FFFFFF"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor(if (e.owned) "#FDBA74" else "#E5E9DC"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
            setOnClickListener { showEntryDialog(e) }
        }
        val mini = FrameLayout(this).apply {
            background = coverBackground(e.level)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(64))
        }
        mini.addView(TextView(this).apply {
            text = if (e.isHomeOnly) "🏠" else e.levelLabel
            textSize = 10f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(4), dp(1), dp(4), dp(1))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC1F2937"))
                cornerRadius = dp(3).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(4) }
        })
        if (e.hasAudio) {
            mini.addView(TextView(this).apply {
                text = "🎧"
                textSize = 10f
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                )
            })
        }
        if (e.owned) {
            mini.addView(TextView(this).apply {
                text = "🏠"
                textSize = 9f
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                )
            })
        }
        row.addView(mini)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
            }
        }
        col.addView(TextView(this).apply {
            text = e.displayTitle
            textSize = 14.5f
            setTextColor(Color.parseColor("#111827"))
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        val parts = ArrayList<String>()
        if (e.owned) parts.add("🏠 보유")
        if (e.author.isNotBlank()) parts.add(e.author)
        if (e.isHomeOnly) {
            parts.add("🏠 우리집 책장")
        } else {
            parts.add((if (e.isKorean) "📗 " else "📘 ") + e.levelLabel + " · " + e.categoryLabel)
        }
        if (e.hasAudio) parts.add("🎧 음원")
        col.addView(TextView(this).apply {
            text = parts.joinToString(" · ")
            textSize = 12f
            setTextColor(Color.parseColor(if (e.owned) "#9A3412" else "#6B7280"))
            maxLines = 2
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(col)
        return row
    }

    // ---------------------------------------------------------------- 단계/전체 목록 패널

    private fun openStandaloneFilter(title: String, pool: List<JamsuneDb.Entry>) {
        selectedChip = null
        for ((_, v) in chipViews) styleChip(v, false)
        openFilter(title, pool)
        updateNav("")
    }

    private fun openFilter(title: String, pool: List<JamsuneDb.Entry>) {
        filterShownTitle = title
        filterPool = pool
        filterShown = 0
        filterTitle.text = "${title} · ${String.format("%,d", pool.size)}권"
        filterContent.removeAllViews()
        homeScroll.visibility = View.GONE
        searchPanel.visibility = View.GONE
        if (searchInput.text.isNotEmpty()) searchInput.setText("")
        filterPanel.visibility = View.VISIBLE
        filterScroll.scrollTo(0, 0)
        loadMoreFilterRows()
    }

    private fun loadMoreFilterRows() {
        if (filterShown == 0) {
            filterContent.removeAllViews()
            filterFooter = null
            if (filterPool.isEmpty()) {
                filterContent.addView(TextView(this).apply {
                    text = "이 단계에 등록된 책이 없어요."
                    textSize = 14f
                    setTextColor(Color.parseColor("#6B7280"))
                    gravity = Gravity.CENTER
                    setPadding(0, dp(30), 0, dp(30))
                })
                return
            }
        } else {
            filterFooter?.let { filterContent.removeView(it) }
            filterFooter = null
        }
        val next = (filterShown + 80).coerceAtMost(filterPool.size)
        for (i in filterShown until next) {
            filterContent.addView(makeListRow(filterPool[i]))
        }
        filterShown = next
        if (filterShown < filterPool.size) {
            val remain = filterPool.size - filterShown
            val btn = Button(this).apply {
                text = "더 보기 (남은 ${String.format("%,d", remain)}권)"
                textSize = 14f
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
                setOnClickListener { loadMoreFilterRows() }
            }
            filterFooter = btn
            filterContent.addView(btn)
        } else {
            val footer = TextView(this).apply {
                text = "— ${filterShownTitle} 끝 (${String.format("%,d", filterPool.size)}권) —"
                textSize = 11f
                setTextColor(Color.parseColor("#9CA3AF"))
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(10))
            }
            filterFooter = footer
            filterContent.addView(footer)
        }
    }

    // ---------------------------------------------------------------- 상세 카드 대화상자

    private fun showEntryDialog(e: JamsuneDb.Entry) {
        val badge = if (e.isHomeOnly) {
            "🏠 우리집 책장 (잠수네 책나무 단계 밖)"
        } else {
            (if (e.isKorean) "📗 " else "📘 ") + e.levelLabel + " · " + e.categoryLabel +
                if (e.hasAudio) "  🎧 음원" else ""
        }
        val message = StringBuilder()
        message.append("📖 ").append(e.displayTitle).append("\n\n")
        if (e.owned) message.append("🏠 우리집 책장  있음 ✓ (이미 보유)\n")
        message.append("잠수네 단계  ").append(badge).append("\n")
        if (e.author.isNotBlank()) message.append("저자  ").append(e.author).append("\n")
        if (!e.isHomeOnly) {
            message.append("음원  ").append(if (e.hasAudio) "🎧 있음" else "없음").append("\n")
            message.append("분류  ").append(e.categoryLabel)
        }

        AlertDialog.Builder(this)
            .setTitle(e.displayTitle)
            .setMessage(message.toString())
            .setPositiveButton("🏠 우리집 책장 등록") { _, _ -> registerEntryToShelf(e) }
            .setNeutralButton("📚 목록에 저장") { _, _ -> saveEntryToHistory(e) }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun entryToItem(e: JamsuneDb.Entry): ScanItem = ScanItem(
        isbn = "",
        title = e.displayTitle,
        author = e.author,
        publisher = "",
        pages = 0,
        coverUrl = "",
        time = System.currentTimeMillis()
    )

    /** 상세 카드의 「🏠 우리집 책장 등록」: HAHA_BOOK: 복사 + 피클 「하하네 도서」 열기 */
    private fun registerEntryToShelf(e: JamsuneDb.Entry) {
        ScannerHistory.registerToShelf(this, entryToItem(e))
    }

    /** 상세 카드의 「📚 목록에 저장」: 스캔 목록(SharedPreferences)에 추가 */
    private fun saveEntryToHistory(e: JamsuneDb.Entry) {
        ScannerHistory.add(this, history, entryToItem(e))
        updateListButton()
        toast("목록에 저장했어요: ${e.displayTitle}")
    }

    // ---------------------------------------------------------------- 검색 (제목 → JamsuneDb / ISBN → BookLookup)

    private fun looksLikeIsbn(cleaned: String): Boolean {
        if (cleaned.length !in 10..13) return false
        if (!cleaned.all { it.isDigit() || it == 'X' || it == 'x' }) return false
        if (cleaned.dropLast(1).any { !it.isDigit() }) return false
        return cleaned.all { it.isDigit() } || cleaned.last().uppercaseChar() == 'X'
    }

    private fun onQueryChanged(q: String) {
        val cleaned = q.replace("-", "").replace(" ", "")
        if (looksLikeIsbn(cleaned)) {
            showSearchMessage(
                "ISBN ${cleaned.uppercase()}",
                "ISBN으로 책 정보를 조회하려면 검색창의 🔍 돋보기 버튼을 눌러 주세요.\n(잠수네 책나무 단계도 함께 확인해 드려요)"
            )
            return
        }
        if (!JamsuneDb.isLoaded()) {
            showSearchMessage(
                "단계DB 미등록",
                "제목 검색은 단계DB를 등록한 뒤에 쓸 수 있어요.\n홈 화면에서 '📂 단계DB 파일 불러오기'를 눌러 주세요."
            )
            return
        }
        lifecycleScope.launch {
            val results = withContext(Dispatchers.Default) { JamsuneDb.search(q, 80) }
            if (searchInput.text.toString().trim() != q) return@launch
            renderSearchResults(q, results)
        }
    }

    private fun doSearch() {
        pendingSearch?.let { mainHandler.removeCallbacks(it) }
        val raw = searchInput.text.toString().trim()
        if (raw.isEmpty()) {
            toast("책제목 또는 ISBN을 입력해 주세요")
            return
        }
        val cleaned = raw.replace("-", "").replace(" ", "").trim()
        if (looksLikeIsbn(cleaned)) {
            lookupIsbn(cleaned.uppercase())
            return
        }
        if (!JamsuneDb.isLoaded()) {
            showSearchMessage(
                "단계DB 미등록",
                "제목 검색은 단계DB를 등록한 뒤에 쓸 수 있어요.\n홈 화면에서 '📂 단계DB 파일 불러오기'를 눌러 주세요."
            )
            return
        }
        lifecycleScope.launch {
            val results = withContext(Dispatchers.Default) { JamsuneDb.search(raw, 80) }
            renderSearchResults(raw, results)
        }
    }

    private fun renderSearchResults(query: String, results: List<JamsuneDb.Entry>) {
        homeScroll.visibility = View.GONE
        filterPanel.visibility = View.GONE
        searchPanel.visibility = View.VISIBLE
        searchScroll.scrollTo(0, 0)
        searchContent.removeAllViews()
        updateNav("")
        if (results.isEmpty()) {
            searchSummary.text = "🔍 \"$query\" 검색 결과 없음"
            addSearchMessage("잠수네 책나무에서 \"$query\"를 찾지 못했어요.\n제목·저자를 짧게 바꿔 검색해 보세요.\nISBN은 숫자를 입력하고 🔍 돋보기를 누르면 조회돼요.")
            return
        }
        val suffix = if (results.size >= 80) " · 최대 80권" else ""
        searchSummary.text = "🔍 \"$query\" · ${results.size}권$suffix"
        for (e in results) searchContent.addView(makeListRow(e))
    }

    private fun showSearchMessage(summary: String, message: String) {
        homeScroll.visibility = View.GONE
        filterPanel.visibility = View.GONE
        searchPanel.visibility = View.VISIBLE
        searchSummary.text = summary
        searchContent.removeAllViews()
        addSearchMessage(message)
        updateNav("")
    }

    private fun addSearchMessage(message: String) {
        searchContent.addView(TextView(this).apply {
            text = message
            textSize = 14f
            setTextColor(Color.parseColor("#4B5563"))
            setLineSpacing(dp(3).toFloat(), 1f)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(28), dp(10), dp(10))
        })
    }

    // ---------------------------------------------------------------- ISBN 조회 (BookLookup)

    private fun lookupIsbn(isbn: String) {
        val loading = AlertDialog.Builder(this)
            .setTitle("ISBN $isbn")
            .setMessage("책 정보를 찾는 중…")
            .setCancelable(true)
            .create()
        loading.show()
        lifecycleScope.launch {
            val info = try {
                BookLookup.lookup(isbn)
            } catch (_: Exception) {
                null
            }
            if (isFinishing || isDestroyed) return@launch
            try {
                loading.dismiss()
            } catch (_: Exception) {
            }
            showIsbnResultDialog(isbn, info)
        }
    }

    private fun showIsbnResultDialog(isbn: String, info: BookLookup.BookInfo?) {
        if (info != null && !info.title.isNullOrBlank()) {
            val item = ScanItem(
                isbn = isbn,
                title = info.title ?: "",
                author = info.authors ?: "",
                publisher = info.publisher ?: "",
                pages = info.pages ?: 0,
                coverUrl = info.coverUrl ?: "",
                time = System.currentTimeMillis()
            )
            val sb = StringBuilder()
            if (!info.authors.isNullOrBlank()) sb.append("저자  ").append(info.authors).append("\n")
            val meta = ArrayList<String>()
            if (!info.publisher.isNullOrBlank()) meta.add(info.publisher ?: "")
            if ((info.pages ?: 0) > 0) meta.add("${info.pages}쪽")
            if (meta.isNotEmpty()) sb.append("출판  ").append(meta.joinToString(" · ")).append("\n")
            sb.append("ISBN  ").append(isbn).append("\n")

            if (JamsuneDb.isLoaded()) {
                val match = JamsuneDb.findByIsbnOrTitle(isbn, info.title, info.authors)
                if (match != null) {
                    if (match.owned) sb.append("\n🏠 우리집 책장  있음 ✓ (이미 보유!)\n")
                    if (match.isIsbnOnly) {
                        sb.append("\n잠수네 책나무  미등재")
                    } else {
                        val isK = match.level.startsWith("K")
                        if (match.entry.isHomeOnly) {
                            sb.append("\n잠수네 책나무  미등재 · 🏠 우리집 책장")
                        } else {
                            sb.append("\n잠수네 책나무  ")
                                .append(if (isK) "📗 " else "📘 ")
                                .append(match.level.ifBlank { "등재" })
                                .append(" · ").append(match.category.ifBlank { if (isK) "한글책" else "영어책" })
                            if (match.hasAudio) sb.append("  🎧 음원")
                        }
                    }
                } else {
                    sb.append("\n잠수네 책나무  미등재")
                }
            } else {
                sb.append("\n(단계DB를 등록하면 잠수네 단계도 함께 보여요)")
            }

            AlertDialog.Builder(this)
                .setTitle(info.title ?: "")
                .setMessage(sb.toString())
                .setPositiveButton("🏠 우리집 책장 등록") { _, _ ->
                    ScannerHistory.add(this, history, item)
                    updateListButton()
                    ScannerHistory.registerToShelf(this, item)
                }
                .setNeutralButton("📚 목록에 저장") { _, _ ->
                    ScannerHistory.add(this, history, item)
                    updateListButton()
                    toast("목록에 저장했어요: ${info.title}")
                }
                .setNegativeButton("닫기", null)
                .show()
        } else {
            AlertDialog.Builder(this)
                .setTitle("ISBN $isbn")
                .setMessage("ISBN은 인식됐지만 책 정보를 찾지 못했어요.\nISBN을 복사하거나 목록에 저장할 수 있어요.")
                .setPositiveButton("📚 목록에 저장") { _, _ ->
                    val item = ScanItem(isbn = isbn, time = System.currentTimeMillis())
                    ScannerHistory.add(this, history, item)
                    updateListButton()
                    toast("목록에 저장했어요: $isbn")
                }
                .setNeutralButton("ISBN 복사") { _, _ ->
                    ScannerHistory.copyToClipboard(this, "ISBN", isbn)
                    toast("ISBN을 복사했어요: $isbn")
                }
                .setNegativeButton("닫기", null)
                .show()
        }
    }

    // ---------------------------------------------------------------- 스캔 목록 (SharedPreferences)

    private fun loadHistory() {
        history.clear()
        history.addAll(ScannerHistory.load(this))
    }

    private fun updateListButton() {
        listButton.text = if (history.isEmpty()) "📚 목록" else "📚 목록 ${history.size}"
    }

    private fun showHistoryDialog() {
        updateNav("list")
        ScannerHistory.showHistoryDialog(
            activity = this,
            onChanged = {
                loadHistory()
                updateListButton()
            },
            onDismiss = { updateNav("tree") }
        )
    }

    // ---------------------------------------------------------------- 공용 유틸

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
