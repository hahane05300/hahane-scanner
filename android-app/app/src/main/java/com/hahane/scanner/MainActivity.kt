package com.hahane.scanner

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.text.InputType
import android.util.Size
import android.view.Gravity
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「하하네 스캐너」 메인 화면.
 * CameraX Preview + ImageAnalysis + Google ML Kit Barcode Scanning (EAN-13 / ISBN-13)
 */
class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: ScanOverlayView
    private lateinit var dbButton: Button
    private lateinit var flashButton: Button
    private lateinit var listButton: Button
    private lateinit var hintText: TextView
    private lateinit var zoomSeek: SeekBar
    private lateinit var manualButton: Button
    private lateinit var resultCard: View
    private lateinit var resultTitle: TextView
    private lateinit var jamsuneBadge: TextView
    private lateinit var jamsuneDetail: TextView
    private lateinit var coverImage: ImageView
    private lateinit var resultAuthor: TextView
    private lateinit var resultMeta: TextView
    private lateinit var resultIsbn: TextView
    private lateinit var resultProgress: ProgressBar
    private lateinit var btnOpenShelf: Button
    private lateinit var btnCopyIsbn: Button
    private lateinit var btnCopyTitle: Button
    private lateinit var btnSaveNotfound: Button
    private lateinit var btnResume: Button
    private lateinit var btnList: Button
    private lateinit var permissionPanel: View
    private lateinit var permissionText: TextView
    private lateinit var permissionButton: Button
    private lateinit var permissionSettings: Button

    private val uiExecutor by lazy { ContextCompat.getMainExecutor(this) }
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val isAnalyzing = AtomicBoolean(false)

    private var camera: Camera? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var flashOn = false
    private var toneGen: ToneGenerator? = null
    private var vibrator: Vibrator? = null
    private var scaleDetector: ScaleGestureDetector? = null

    @Volatile
    private var paused = false
    private var lastCandidate: String? = null
    private var lastCandidateAt = 0L
    private var hits = 0

    private lateinit var prefs: SharedPreferences
    private val history = mutableListOf<ScanItem>()
    private var currentIsbn: String? = null
    private var currentInfo: BookLookup.BookInfo? = null
    private var currentCover: Bitmap? = null

    private val scannerLazy = lazy {
        val options = BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_EAN_13)
            .build()
        BarcodeScanning.getClient(options)
    }
    private val scanner by scannerLazy

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                permissionPanel.visibility = View.GONE
                startCameraIfReady()
            } else {
                showPermissionDenied()
            }
        }

    // 잠수네 단계 DB(jamsune_index.json) 파일 선택기 — SAF(OpenDocument), 저장소 권한 불필요
    private val dbFilePicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importJamsuneDb(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        overlay = findViewById(R.id.overlay)
        dbButton = findViewById(R.id.dbButton)
        flashButton = findViewById(R.id.flashButton)
        listButton = findViewById(R.id.listButton)
        hintText = findViewById(R.id.hintText)
        zoomSeek = findViewById(R.id.zoomSeek)
        manualButton = findViewById(R.id.manualButton)
        resultCard = findViewById(R.id.resultCard)
        resultTitle = findViewById(R.id.resultTitle)
        jamsuneBadge = findViewById(R.id.jamsuneBadge)
        jamsuneDetail = findViewById(R.id.jamsuneDetail)
        coverImage = findViewById(R.id.coverImage)
        resultAuthor = findViewById(R.id.resultAuthor)
        resultMeta = findViewById(R.id.resultMeta)
        resultIsbn = findViewById(R.id.resultIsbn)
        resultProgress = findViewById(R.id.resultProgress)
        btnOpenShelf = findViewById(R.id.btnOpenShelf)
        btnCopyIsbn = findViewById(R.id.btnCopyIsbn)
        btnCopyTitle = findViewById(R.id.btnCopyTitle)
        btnSaveNotfound = findViewById(R.id.btnSaveNotfound)
        btnResume = findViewById(R.id.btnResume)
        btnList = findViewById(R.id.btnList)
        permissionPanel = findViewById(R.id.permissionPanel)
        permissionText = findViewById(R.id.permissionText)
        permissionButton = findViewById(R.id.permissionButton)
        permissionSettings = findViewById(R.id.permissionSettings)

        prefs = getSharedPreferences("hahane_scanner", Context.MODE_PRIVATE)
        loadHistory()
        updateListButton()
        updateDbButton()
        setupVibrator()
        setupListeners()

        // 앱 내부 전용 저장소에 저장해 둔 잠수네 단계 DB 자동 로드 (백그라운드)
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                JamsuneDb.loadFromInternal(applicationContext)
            }
            updateDbButton()
            if (ok && resultCard.visibility == View.VISIBLE) refreshJamsuneForCard()
        }

        if (hasCameraPermission()) {
            permissionPanel.visibility = View.GONE
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onStart() {
        super.onStart()
        if (hasCameraPermission()) {
            permissionPanel.visibility = View.GONE
            startCameraIfReady()
        }
    }

    override fun onResume() {
        super.onResume()
        overlay.scanning = !paused && resultCard.visibility != View.VISIBLE
    }

    override fun onPause() {
        super.onPause()
        overlay.scanning = false
    }

    override fun onDestroy() {
        super.onDestroy()
        isAnalyzing.set(false)
        analysisExecutor.shutdown()
        try {
            if (scannerLazy.isInitialized()) scannerLazy.value.close()
        } catch (_: Exception) {
        }
        try {
            toneGen?.release()
        } catch (_: Exception) {
        }
        toneGen = null
    }

    // ---------------------------------------------------------------- UI 세팅

    private fun setupListeners() {
        dbButton.setOnClickListener { showDbDialog() }
        flashButton.setOnClickListener { toggleFlash() }
        listButton.setOnClickListener { showHistoryDialog() }
        manualButton.setOnClickListener { showManualInput() }

        zoomSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    camera?.cameraControl?.setLinearZoom(progress / 100f)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}

            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val cam = camera ?: return true
                    val state = cam.cameraInfo.zoomState.value ?: return true
                    val newRatio = (state.zoomRatio * detector.scaleFactor)
                        .coerceIn(state.minZoomRatio, state.maxZoomRatio)
                    cam.cameraControl.setZoomRatio(newRatio)
                    return true
                }
            }
        )
        previewView.setOnTouchListener { _, event ->
            scaleDetector?.onTouchEvent(event)
            true
        }

        btnCopyIsbn.setOnClickListener {
            val isbn = currentIsbn ?: return@setOnClickListener
            copyToClipboard("ISBN", isbn)
            toast("ISBN을 복사했어요: $isbn")
        }
        btnOpenShelf.setOnClickListener { registerCurrentBookToShelf() }
        btnCopyTitle.setOnClickListener {
            val title = currentInfo?.title ?: return@setOnClickListener
            copyToClipboard("제목", title)
            toast("제목을 복사했어요")
        }
        btnResume.setOnClickListener { resumeScanning() }
        btnSaveNotfound.setOnClickListener {
            val isbn = currentIsbn ?: return@setOnClickListener
            addToHistory(ScanItem(isbn = isbn, time = System.currentTimeMillis()))
            btnSaveNotfound.isEnabled = false
            btnSaveNotfound.text = "저장됨 ✓"
            toast("목록에 저장했어요")
        }
        btnList.setOnClickListener { showHistoryDialog() }

        permissionButton.setOnClickListener {
            if (hasCameraPermission()) {
                permissionPanel.visibility = View.GONE
                startCameraIfReady()
            } else {
                permissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }
        permissionSettings.setOnClickListener {
            try {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
                startActivity(intent)
            } catch (_: Exception) {
                toast("설정을 열 수 없어요")
            }
        }
    }

    // ---------------------------------------------------------------- 카메라

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun showPermissionDenied() {
        permissionPanel.visibility = View.VISIBLE
        permissionText.text = "카메라 권한이 없으면 책 바코드를 찍을 수 없어요.\n아래 버튼을 눌러 권한을 허용해 주세요."
        permissionButton.text = "카메라 권한 다시 요청"
        permissionSettings.visibility = View.VISIBLE
        overlay.scanning = false
    }

    private fun startCameraIfReady() {
        val existing = cameraProvider
        if (existing != null) {
            bindCamera(existing)
            return
        }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                bindCamera(provider)
            } catch (e: Exception) {
                toast("카메라를 시작하지 못했어요: ${e.message}")
            }
        }, uiExecutor)
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun bindCamera(provider: ProcessCameraProvider) {
        if (!hasCameraPermission()) return

        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(previewView.surfaceProvider)
        }
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setTargetResolution(Size(1280, 720))
            .build()
        analysis.setAnalyzer(analysisExecutor) { imageProxy -> analyzeFrame(imageProxy) }

        try {
            provider.unbindAll()
            val cam = provider.bindToLifecycle(
                this,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                analysis
            )
            camera = cam
            cam.cameraInfo.zoomState.removeObservers(this)
            cam.cameraInfo.zoomState.observe(this) { state ->
                zoomSeek.progress = (state.linearZoom * 100f).toInt().coerceIn(0, 100)
            }
            if (cam.cameraInfo.hasFlashUnit()) {
                cam.cameraControl.enableTorch(flashOn)
            } else {
                flashOn = false
            }
            updateFlashButton()
        } catch (e: Exception) {
            toast("카메라를 시작하지 못했어요: ${e.message}")
        }
    }

    private fun toggleFlash() {
        val cam = camera
        if (cam == null) {
            toast("카메라를 아직 준비 중이에요")
            return
        }
        if (!cam.cameraInfo.hasFlashUnit()) {
            toast("이 기기에는 플래시가 없어요")
            return
        }
        flashOn = !flashOn
        cam.cameraControl.enableTorch(flashOn)
        updateFlashButton()
    }

    private fun updateFlashButton() {
        flashButton.text = if (flashOn) "⚡ 켬" else "⚡ 끔"
    }

    // ---------------------------------------------------------------- 스캔 분석

    @SuppressLint("UnsafeOptInUsageError")
    private fun analyzeFrame(imageProxy: ImageProxy) {
        if (paused || !isAnalyzing.compareAndSet(false, true)) {
            imageProxy.close()
            return
        }
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            isAnalyzing.set(false)
            imageProxy.close()
            return
        }
        val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        scanner.process(input)
            .addOnSuccessListener { barcodes -> handleBarcodes(barcodes) }
            .addOnCompleteListener {
                isAnalyzing.set(false)
                imageProxy.close()
            }
    }

    private fun handleBarcodes(barcodes: List<Barcode>) {
        if (paused) return
        val now = SystemClock.elapsedRealtime()
        var found: String? = null
        for (barcode in barcodes) {
            val value = barcode.rawValue?.trim() ?: continue
            if (isValidIsbn13(value)) {
                found = value
                break
            }
        }
        if (found == null) {
            if (now - lastCandidateAt > 900L) {
                lastCandidate = null
                hits = 0
            }
            return
        }
        if (found == lastCandidate && now - lastCandidateAt <= 900L) {
            hits += 1
        } else {
            lastCandidate = found
            hits = 1
        }
        lastCandidateAt = now
        if (hits >= 2) {
            lastCandidate = null
            hits = 0
            lastCandidateAt = 0L
            onScanned(found)
        }
    }

    // ---------------------------------------------------------------- 스캔 결과

    private fun onScanned(isbn: String) {
        if (paused && resultCard.visibility == View.VISIBLE && currentIsbn == isbn) return
        paused = true
        overlay.scanning = false
        feedback()

        currentIsbn = isbn
        currentInfo = null
        currentCover = null
        showLoadingState(isbn)

        lifecycleScope.launch {
            val info = try {
                BookLookup.lookup(isbn)
            } catch (e: Exception) {
                null
            }
            if (currentIsbn != isbn) return@launch
            if (info != null && !info.title.isNullOrBlank()) {
                currentInfo = info
                showFoundState(info)
                addToHistory(
                    ScanItem(
                        isbn = isbn,
                        title = info.title ?: "",
                        author = info.authors ?: "",
                        publisher = info.publisher ?: "",
                        pages = info.pages ?: 0,
                        coverUrl = info.coverUrl ?: "",
                        time = System.currentTimeMillis()
                    )
                )
                val cover = info.coverUrl
                if (!cover.isNullOrBlank()) {
                    loadCover(isbn, cover)
                }
            } else {
                showNotFoundState(isbn)
            }
        }
    }

    private fun showLoadingState(isbn: String) {
        resultCard.visibility = View.VISIBLE
        resultTitle.text = "책 정보를 찾는 중…"
        resultTitle.textSize = 18f
        jamsuneBadge.visibility = View.GONE
        if (!JamsuneDb.isLoaded()) {
            jamsuneDetail.text = "잠수네 단계 보려면 상단 '단계DB'에서 파일 등록"
            jamsuneDetail.visibility = View.VISIBLE
        } else {
            jamsuneDetail.visibility = View.GONE
        }
        resultAuthor.visibility = View.GONE
        resultMeta.visibility = View.GONE
        resultIsbn.text = "ISBN $isbn"
        resultIsbn.textSize = 17f
        coverImage.setImageBitmap(null)
        coverImage.visibility = View.VISIBLE
        coverImage.setBackgroundColor(Color.parseColor("#E5E7EB"))
        resultProgress.visibility = View.VISIBLE
        btnOpenShelf.visibility = View.GONE
        btnCopyIsbn.visibility = View.GONE
        btnCopyTitle.visibility = View.GONE
        btnSaveNotfound.visibility = View.GONE
        btnResume.visibility = View.GONE
        btnList.visibility = View.GONE
    }

    private fun showFoundState(info: BookLookup.BookInfo) {
        resultCard.visibility = View.VISIBLE
        resultTitle.text = info.title ?: ""
        resultTitle.textSize = 18f

        val authors = info.authors
        if (authors.isNullOrBlank()) {
            resultAuthor.visibility = View.GONE
        } else {
            resultAuthor.text = authors
            resultAuthor.visibility = View.VISIBLE
        }

        val metaParts = mutableListOf<String>()
        info.publisher?.takeIf { it.isNotBlank() }?.let { metaParts.add(it) }
        info.pages?.takeIf { it > 0 }?.let { metaParts.add("${it}쪽") }
        if (metaParts.isEmpty()) {
            resultMeta.visibility = View.GONE
        } else {
            resultMeta.text = metaParts.joinToString(" · ")
            resultMeta.visibility = View.VISIBLE
        }

        resultIsbn.text = "ISBN ${info.isbn}"
        resultIsbn.textSize = 15f
        resultProgress.visibility = View.GONE
        coverImage.setImageBitmap(null)
        if (info.coverUrl.isNullOrBlank()) {
            coverImage.visibility = View.GONE
        } else {
            coverImage.visibility = View.VISIBLE
            coverImage.setBackgroundColor(Color.parseColor("#E5E7EB"))
        }

        btnOpenShelf.visibility = View.VISIBLE
        btnCopyIsbn.visibility = View.VISIBLE
        btnCopyTitle.visibility = View.VISIBLE
        btnSaveNotfound.visibility = View.GONE
        btnResume.visibility = View.VISIBLE
        btnResume.isEnabled = true
        btnResume.text = "계속 찍기"
        btnList.visibility = View.VISIBLE

        // 잠수네 책나무 단계 배지 (DB 등록 시 즉시 조회 — 수 ms)
        updateJamsuneBadge(info.title, info.authors)
    }

    private fun showNotFoundState(isbn: String) {
        resultCard.visibility = View.VISIBLE
        resultTitle.text = "책 정보를 찾지 못했어요"
        resultTitle.textSize = 18f
        updateJamsuneUnknown()
        resultAuthor.visibility = View.GONE
        resultMeta.visibility = View.VISIBLE
        resultMeta.text = "ISBN은 인식됐어요. 복사하거나 목록에 저장할 수 있어요."
        resultIsbn.text = isbn
        resultIsbn.textSize = 24f
        resultProgress.visibility = View.GONE
        coverImage.setImageBitmap(null)
        coverImage.visibility = View.GONE

        btnOpenShelf.visibility = View.VISIBLE
        btnCopyIsbn.visibility = View.VISIBLE
        btnCopyTitle.visibility = View.GONE
        btnSaveNotfound.visibility = View.VISIBLE
        btnSaveNotfound.isEnabled = true
        btnSaveNotfound.text = "목록에 저장"
        btnResume.visibility = View.VISIBLE
        btnResume.isEnabled = true
        btnResume.text = "다시 찍기"
        btnList.visibility = View.GONE
    }

    private fun resumeScanning() {
        resultCard.visibility = View.GONE
        jamsuneBadge.visibility = View.GONE
        jamsuneDetail.visibility = View.GONE
        currentIsbn = null
        currentInfo = null
        currentCover = null
        lastCandidate = null
        hits = 0
        lastCandidateAt = 0L
        paused = false
        overlay.scanning = true
    }

    // ---------------------------------------------------------------- 잠수네 단계 DB (jamsune_index.json)

    private fun updateDbButton() {
        if (JamsuneDb.isLoaded()) {
            val count = String.format("%,d", JamsuneDb.count())
            dbButton.text = "단계DB\n✓ $count"
            dbButton.setTextColor(Color.WHITE)
            dbButton.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#16A34A"))
        } else {
            dbButton.text = "단계DB\n미등록"
            dbButton.setTextColor(Color.parseColor("#F3F4F6"))
            dbButton.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#40FFFFFF"))
        }
    }

    private fun showDbDialog() {
        val wasScanning = !paused && resultCard.visibility != View.VISIBLE
        if (wasScanning) {
            paused = true
            overlay.scanning = false
        }
        val message = if (JamsuneDb.isLoaded()) {
            val detail = JamsuneDb.countsDetailText()
            val sb = StringBuilder()
            sb.append("현재 저장된 단계 DB: ")
                .append(String.format("%,d", JamsuneDb.count()))
                .append("권\n")
                .append(JamsuneDb.summaryText())
            if (detail.isNotBlank()) {
                sb.append("\n\n").append(detail)
            }
            sb.append("\n\n파일을 다시 불러오면 새 목록으로 바꿀 수 있어요.")
            sb.toString()
        } else {
            "아직 잠수네 단계 DB가 등록되지 않았어요.\n\n" +
                "jamsune_index.json 파일을 한 번만 불러오면 바코드를 찍을 때 " +
                "잠수네 책나무 단계(J0~J10 · K4~K10)와 음원 표시가 바로 떠요.\n\n" +
                "① 아래 '파일 불러오기'를 누르고\n" +
                "② 폰에 저장된 jamsune_index.json을 고르세요."
        }
        val dialog = AlertDialog.Builder(this)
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
            .create()
        dialog.setOnDismissListener {
            if (wasScanning && resultCard.visibility != View.VISIBLE) {
                paused = false
                overlay.scanning = true
            }
        }
        dialog.show()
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
                toast("잠수네 단계 DB ${String.format("%,d", n)}권 등록 완료!")
                if (resultCard.visibility == View.VISIBLE) refreshJamsuneForCard()
            } else {
                toast("파일을 읽지 못했어요. jamsune_index.json 파일인지 확인해 주세요.")
            }
        }
    }

    private fun refreshJamsuneForCard() {
        val info = currentInfo
        if (info != null) {
            updateJamsuneBadge(info.title, info.authors)
        } else if (currentIsbn != null && resultProgress.visibility != View.VISIBLE) {
            updateJamsuneUnknown()
        }
    }

    private fun roundedBadge(colorHex: String): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(colorHex))
        cornerRadius = dp(10).toFloat()
    }

    private fun updateJamsuneBadge(title: String?, authors: String?) {
        if (!JamsuneDb.isLoaded()) {
            jamsuneBadge.visibility = View.GONE
            jamsuneDetail.text = "잠수네 단계 보려면 상단 '단계DB'에서 파일 등록"
            jamsuneDetail.visibility = View.VISIBLE
            return
        }
        val match = JamsuneDb.find(title, authors)
        if (match == null) {
            jamsuneBadge.text = "잠수네 책나무 미등재"
            jamsuneBadge.background = roundedBadge("#9CA3AF")
            jamsuneBadge.visibility = View.VISIBLE
            jamsuneDetail.text = "잠수네 책나무 목록에 없는 책이에요"
            jamsuneDetail.visibility = View.VISIBLE
            return
        }
        val isKorean = match.level.startsWith("K")
        val levelLabel = match.level.ifBlank { "등재" }
        val category = match.category.ifBlank { if (isKorean) "한글책" else "영어책" }
        val text = StringBuilder()
        if (isKorean) {
            text.append("📗 ").append(levelLabel).append(" · ").append(category)
            jamsuneBadge.background = roundedBadge("#16A34A")
        } else {
            text.append("📘 ").append(levelLabel).append(" · ").append(category)
            jamsuneBadge.background = roundedBadge("#4F46E5")
        }
        if (match.hasAudio) text.append("  🎧 음원")
        jamsuneBadge.text = text.toString()
        jamsuneBadge.visibility = View.VISIBLE

        val detail = StringBuilder("잠수네 등재: ")
        detail.append(match.origTitle.ifBlank { title ?: "" })
        if (match.author.isNotBlank()) detail.append(" · ").append(match.author)
        jamsuneDetail.text = detail.toString()
        jamsuneDetail.visibility = View.VISIBLE
    }

    private fun updateJamsuneUnknown() {
        jamsuneBadge.visibility = View.GONE
        if (!JamsuneDb.isLoaded()) {
            jamsuneDetail.text = "잠수네 단계 보려면 상단 '단계DB'에서 파일 등록"
            jamsuneDetail.visibility = View.VISIBLE
        } else {
            jamsuneDetail.text = "제목을 찾지 못해 잠수네 단계를 확인할 수 없어요"
            jamsuneDetail.visibility = View.VISIBLE
        }
    }

    // ---------------------------------------------------------------- 우리집 책장 등록 (피클 「하하네 도서」 연동)

    // 파이프(|)와 줄바꿈은 구분자로 쓰므로 공백으로 치환한다
    private fun sanitizeField(value: String?): String =
        (value ?: "").replace(Regex("[\\r\\n\\u2028\\u2029|]"), " ").trim()

    // HAHA_BOOK / HAHA_BOOKS 형식의 한 줄: isbn|title|author|publisher|pages
    private fun bookLine(item: ScanItem): String =
        listOf(
            sanitizeField(item.isbn),
            sanitizeField(item.title),
            sanitizeField(item.author),
            sanitizeField(item.publisher),
            if (item.pages > 0) item.pages.toString() else ""
        ).joinToString("|")

    /**
     * 결과 카드의 「🏠 우리집 책장 등록」:
     * 1) 스캔 목록(SharedPreferences)에 자동 저장(중복 제거) → 2) 클립보드 복사 → 3) 피클 「하하네 도서」 딥링크 열기
     */
    private fun registerCurrentBookToShelf() {
        val isbn = currentIsbn ?: return
        val info = currentInfo
        val item = if (info != null && !info.title.isNullOrBlank()) {
            ScanItem(
                isbn = isbn,
                title = info.title ?: "",
                author = info.authors ?: "",
                publisher = info.publisher ?: "",
                pages = info.pages ?: 0,
                coverUrl = info.coverUrl ?: "",
                time = System.currentTimeMillis()
            )
        } else {
            ScanItem(isbn = isbn, time = System.currentTimeMillis())
        }
        addToHistory(item)
        copyToClipboard("하하네 도서 책 정보", "HAHA_BOOK:" + bookLine(item))
        openPickleBooks("복사했어요! 피클 앱 「하하네 도서」로 이동합니다.")
    }

    /**
     * 결과 카드의 「🏠 전체 우리집 책장 등록」:
     * 스캔 목록 전체를 HAHA_BOOKS: 형식으로 복사하고 피클 「하하네 도서」를 연다.
     */
    private fun registerHistoryToShelf(): Boolean {
        if (history.isEmpty()) {
            toast("등록할 책이 없어요")
            return false
        }
        val payload = "HAHA_BOOKS:\n" + history.joinToString("\n") { bookLine(it) }
        copyToClipboard("하하네 도서 책 목록", payload)
        return openPickleBooks("${history.size}권 복사 완료! 피클 앱 「하하네 도서」로 이동합니다.")
    }

    private fun openPickleBooks(successToast: String): Boolean {
        val uri = Uri.parse("pickle://mini-app?id=ba2350e6-f514-4152-a8cd-dfee7146fde9")
        return try {
            val intent = Intent(Intent.ACTION_VIEW, uri)
            startActivity(intent)
            toast(successToast)
            true
        } catch (e: Exception) {
            // 해당 URI를 열 앱이 없으면 예외 없이 안내만 한다
            toast("복사했어요! 피클 앱의 하하네 도서에서 '스캐너에서 가져오기'를 눌러 주세요.")
            false
        }
    }

    private fun loadCover(isbn: String, url: String) {
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                try {
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 3000
                    conn.readTimeout = 4000
                    conn.instanceFollowRedirects = true
                    conn.setRequestProperty("User-Agent", "HahaneScanner/1.0 (Android)")
                    val bytes = conn.inputStream.use { it.readBytes() }
                    conn.disconnect()
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                } catch (e: Exception) {
                    null
                }
            }
            if (currentIsbn == isbn && bitmap != null) {
                currentCover = bitmap
                coverImage.setImageBitmap(bitmap)
                coverImage.visibility = View.VISIBLE
            }
        }
    }

    // ---------------------------------------------------------------- ISBN 직접 입력

    private fun showManualInput() {
        val edit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "ISBN 13자리 (예: 9788936434267)"
            isSingleLine = true
            setTextColor(Color.parseColor("#111827"))
        }
        val container = FrameLayout(this).apply {
            setPadding(dp(22), dp(8), dp(22), 0)
            addView(
                edit,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val wasPaused = paused
        if (resultCard.visibility != View.VISIBLE) {
            paused = true
            overlay.scanning = false
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("ISBN 직접 입력")
            .setView(container)
            .setPositiveButton("확인") { _, _ ->
                val raw = edit.text.toString().replace("-", "").replace(" ", "").trim()
                if (isValidIsbn13(raw)) {
                    onScanned(raw)
                } else {
                    toast("ISBN 13자리가 올바르지 않아요")
                }
            }
            .setNegativeButton("취소", null)
            .create()
        dialog.setOnDismissListener {
            if (resultCard.visibility != View.VISIBLE && !wasPaused) {
                paused = false
                overlay.scanning = true
            }
        }
        dialog.show()
    }

    // ---------------------------------------------------------------- 스캔 목록 (SharedPreferences)

    private fun loadHistory() {
        history.clear()
        try {
            val arr = JSONArray(prefs.getString("history", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                history.add(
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
            history.clear()
        }
    }

    private fun persistHistory() {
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
        prefs.edit().putString("history", arr.toString()).apply()
    }

    private fun addToHistory(item: ScanItem) {
        history.removeAll { it.isbn == item.isbn }
        history.add(0, item)
        persistHistory()
        updateListButton()
    }

    private fun updateListButton() {
        listButton.text = if (history.isEmpty()) "📚 목록" else "📚 목록 ${history.size}"
    }

    private fun showHistoryDialog() {
        if (resultCard.visibility != View.VISIBLE) {
            paused = true
            overlay.scanning = false
        }

        val dialog = AlertDialog.Builder(this).create()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(18).toFloat()
            }
        }

        val header = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.parseColor("#111827"))
            setTypeface(typeface, Typeface.BOLD)
        }
        header.text = "📚 스캔 목록 (${history.size}권)"
        root.addView(header)

        val subHeader = TextView(this).apply {
            text = "같은 책은 한 번만 저장돼요 · 「🏠 전체 우리집 책장 등록」을 누르면 피클 앱 「하하네 도서」로 바로 넘어가요"
            textSize = 11f
            setTextColor(Color.parseColor("#6B7280"))
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(subHeader)

        val listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(330)
            )
        }
        scroll.addView(listLayout)
        root.addView(scroll)

        fun refresh() {
            listLayout.removeAllViews()
            header.text = "📚 스캔 목록 (${history.size}권)"
            if (history.isEmpty()) {
                val empty = TextView(this).apply {
                    text = "아직 찍은 책이 없어요.\n책 뒷면 바코드를 찍으면 여기에 쌓여요."
                    textSize = 14f
                    setTextColor(Color.parseColor("#6B7280"))
                    gravity = Gravity.CENTER
                    setPadding(0, dp(30), 0, dp(30))
                }
                listLayout.addView(empty)
                return
            }
            for (item in history) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(6), 0, dp(6))
                }
                val textCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                textCol.addView(TextView(this).apply {
                    text = item.title.ifBlank { "(제목 없음)" }
                    textSize = 15f
                    setTextColor(Color.parseColor("#111827"))
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 2
                })
                val parts = mutableListOf(item.isbn)
                if (item.author.isNotBlank()) parts.add(item.author)
                textCol.addView(TextView(this).apply {
                    text = parts.joinToString(" · ")
                    textSize = 12f
                    setTextColor(Color.parseColor("#6B7280"))
                    maxLines = 2
                })
                val extraParts = mutableListOf<String>()
                if (item.publisher.isNotBlank()) extraParts.add(item.publisher)
                if (item.pages > 0) extraParts.add("${item.pages}쪽")
                if (extraParts.isNotEmpty()) {
                    textCol.addView(TextView(this).apply {
                        text = extraParts.joinToString(" · ")
                        textSize = 11f
                        setTextColor(Color.parseColor("#9CA3AF"))
                    })
                }

                val copyBtn = Button(this).apply {
                    text = "복사"
                    textSize = 12f
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(dp(8), 0, dp(8), 0)
                    setOnClickListener {
                        copyToClipboard("ISBN", item.isbn)
                        toast("ISBN 복사했어요: ${item.isbn}")
                    }
                }
                val delBtn = Button(this).apply {
                    text = "삭제"
                    textSize = 12f
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(dp(8), 0, dp(8), 0)
                    setOnClickListener {
                        history.removeAll { it.isbn == item.isbn }
                        persistHistory()
                        updateListButton()
                        refresh()
                    }
                }
                row.addView(textCol)
                row.addView(
                    copyBtn,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42))
                )
                row.addView(
                    delBtn,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)).apply {
                        marginStart = dp(2)
                    }
                )
                listLayout.addView(row)
                listLayout.addView(View(this).apply {
                    setBackgroundColor(Color.parseColor("#E5E7EB"))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(1)
                    )
                })
            }
        }
        refresh()

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val registerAllBtn = Button(this).apply {
            text = "🏠 전체 우리집 책장 등록"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(52)
            setOnClickListener {
                val opened = registerHistoryToShelf()
                if (opened) dialog.dismiss()
            }
        }
        root.addView(
            registerAllBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
        )
        val copyAllBtn = Button(this).apply {
            text = "📋 전체 복사"
            textSize = 12f
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener {
                if (history.isEmpty()) {
                    toast("복사할 목록이 없어요")
                } else {
                    val text = history.joinToString("\n") { h ->
                        "${h.isbn} | ${h.title.ifBlank { "" }} | ${h.author.ifBlank { "" }}"
                    }
                    copyToClipboard("스캔 목록", text)
                    toast("${history.size}권 전체 복사했어요")
                }
            }
        }
        val clearBtn = Button(this).apply {
            text = "전체 비우기"
            textSize = 12f
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener {
                if (history.isEmpty()) return@setOnClickListener
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("전체 비우기")
                    .setMessage("스캔 목록 ${history.size}권을 모두 지울까요?")
                    .setPositiveButton("비우기") { _, _ ->
                        history.clear()
                        persistHistory()
                        updateListButton()
                        refresh()
                        toast("목록을 비웠어요")
                    }
                    .setNegativeButton("취소", null)
                    .show()
            }
        }
        val closeBtn = Button(this).apply {
            text = "닫기"
            textSize = 12f
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener { dialog.dismiss() }
        }
        btnRow.addView(
            copyAllBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        btnRow.addView(
            clearBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
            }
        )
        btnRow.addView(
            closeBtn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
            }
        )
        root.addView(btnRow)

        dialog.setView(root)
        dialog.setOnDismissListener {
            if (resultCard.visibility != View.VISIBLE) {
                paused = false
                overlay.scanning = true
            }
        }
        dialog.show()
        val width = (resources.displayMetrics.widthPixels - dp(28)).coerceAtLeast(dp(280))
        dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }

    // ---------------------------------------------------------------- 공용 유틸

    private fun feedback() {
        try {
            val v = vibrator
            if (v != null && v.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(70, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(70)
                }
            }
        } catch (_: Exception) {
        }
        try {
            if (toneGen == null) {
                toneGen = ToneGenerator(AudioManager.STREAM_MUSIC, 85)
            }
            toneGen?.startTone(ToneGenerator.TONE_PROP_BEEP, 140)
        } catch (_: Exception) {
        }
    }

    private fun setupVibrator() {
        vibrator = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun isValidIsbn13(isbn: String): Boolean {
        if (isbn.length != 13) return false
        if (!isbn.all { it.isDigit() }) return false
        if (!(isbn.startsWith("978") || isbn.startsWith("979"))) return false
        var sum = 0
        for (i in 0 until 12) {
            val digit = isbn[i] - '0'
            sum += if (i % 2 == 0) digit else digit * 3
        }
        val check = (10 - (sum % 10)) % 10
        return check == (isbn[12] - '0')
    }
}
