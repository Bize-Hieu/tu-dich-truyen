package com.tudichtruyen.lite

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

class ScreenTranslateService : Service() {

    private data class CapturedFrame(
        val bitmap: Bitmap,
        val offsetYPx: Int,
        val croppedScreenH: Int,
        val scaleY: Float
    )

    companion object {
        const val ACTION_START = "com.tudichtruyen.lite.ACTION_START"
        const val ACTION_STOP = "com.tudichtruyen.lite.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "tu_dich_truyen_channel"
        private const val NOTIF_ID = 1001
        private const val TAG_PERF = "TDT_PERF"

        // Đổi sang false sau khi test xong nếu không muốn hiện dòng đo thời gian mỗi trang
        private const val SHOW_PERF_TOAST = false

        private const val POLL_INTERVAL_MS = 150L
        private const val SAMPLE_COLS = 20
        private const val SAMPLE_ROWS = 36
        private const val SCROLL_DIFF_THRESHOLD = 9.0f
        private const val SCROLL_DIFF_THRESHOLD_WITH_OVERLAY = 13.5f
        private const val SCROLL_CONFIRM_FRAMES = 2
        private const val SINGLE_SPIKE_CONFIRM_MS = 300L
        private const val POST_OVERLAY_GRACE_MS = 450L
        private const val PROGRESSIVE_FLUSH_MS = 150L
        private const val MIN_UNMASKED_SAMPLES = 50

        @Volatile
        var isRunning: Boolean = false
            private set

        var onStateChangedListener: ((Boolean) -> Unit)? = null
    }

    private lateinit var windowManager: WindowManager
    private lateinit var notificationManager: NotificationManager

    private val mainHandler = Handler(Looper.getMainLooper())
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var overlayView: TranslationOverlayView? = null
    private var controlBarView: View? = null
    private var controlBarParams: WindowManager.LayoutParams? = null
    private var btnPauseResume: TextView? = null
    private var perfToast: Toast? = null

    private lateinit var textRecognizer: TextRecognizer
    private lateinit var translator: Translator
    private val translationCache = TranslationCache(350)

    private val copyPaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
    }

    private var screenWidth = 1080
    private var screenHeight = 2408
    private var densityDpi = 400
    private var captureWidth = 720
    private var captureHeight = 1600
    private var topBarPx = 0
    private var bottomBarPx = 0

    private var debounceMs = AppPrefs.DEFAULT_DEBOUNCE_MS
    private var ignoreBars = AppPrefs.DEFAULT_IGNORE_BARS

    @Volatile
    private var isPaused = false
    private var isDestroyedFlag = false
    private var isModelReady = false
    private var isScrolling = false
    private var hasScannedCurrentStaticFrame = false
    private var lastFrameChangeMs = 0L
    private var previousFingerprint: IntArray? = null
    private var pendingSpikeFingerprint: IntArray? = null
    private var lastDiffSpikeMs = 0L
    private var consecutiveScrollHits = 0

    private var rowCopyBuffer: ByteArray? = null
    private var cachedIdleBitmap: Bitmap? = null
    private var ocrInputBitmap: Bitmap? = null
    private var hasCachedFrame = false
    private var cachedFrameOffsetY = 0
    private var cachedCroppedScreenH = 1600
    private var cachedScaleY = 1f

    @Volatile
    private var hasActiveOverlay = false
    @Volatile
    private var needPostOverlayBaseline = false
    @Volatile
    private var overlayGraceUntilMs = 0L
    @Volatile
    private var lastDrawnExcludeRects: List<Rect> = emptyList()
    @Volatile
    private var pendingFlushRunnable: Runnable? = null

    private val isProcessingOcr = AtomicBoolean(false)
    private val scanGeneration = AtomicInteger(0)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                stopSelfCleanly()
            }
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (isDestroyedFlag) return
            if (!isPaused) {
                inspectLatestFrame()
            }
            workerHandler?.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        createNotificationChannel()
        readScreenMetrics()

        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val translatorOptions = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.VIETNAMESE)
            .build()
        translator = Translation.getClient(translatorOptions)

        translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                isModelReady = true
                warmupModels()
            }
            .addOnFailureListener { isModelReady = false }

        workerThread = HandlerThread("ScreenScanThread").apply { start() }
        workerHandler = Handler(workerThread!!.looper)
    }

    private fun warmupModels() {
        try {
            val tiny = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            textRecognizer.process(InputImage.fromBitmap(tiny, 0))
                .addOnCompleteListener {
                    if (!tiny.isRecycled) tiny.recycle()
                }
        } catch (_: Throwable) {
        }
        if (isModelReady) {
            try {
                translator.translate("Hello")
            } catch (_: Throwable) {
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                isDestroyedFlag = false
                scanGeneration.incrementAndGet()
                cancelPendingFlush()
                workerHandler?.removeCallbacksAndMessages(null)
                removeOverlayWindows()
                releaseProjectionResources()
                cachedIdleBitmap = null
                ocrInputBitmap = null
                hasCachedFrame = false

                debounceMs = AppPrefs.getDebounceMs(this)
                ignoreBars = AppPrefs.isIgnoreBars(this)
                val targetW = AppPrefs.getCaptureWidth(this)
                readScreenMetrics()
                computeCaptureSize(targetW)

                startForegroundCompat(buildNotification(paused = false))

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultData == null || resultCode == 0) {
                    Toast.makeText(this, "Không lấy được quyền quay màn hình", Toast.LENGTH_SHORT).show()
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }

                val projectionManager =
                    getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)
                if (mediaProjection == null) {
                    Toast.makeText(this, "Khởi tạo chụp màn hình thất bại", Toast.LENGTH_SHORT).show()
                    stopSelfCleanly()
                    return START_NOT_STICKY
                }

                // Bắt buộc trên Android 14 trước khi tạo VirtualDisplay
                mediaProjection?.registerCallback(projectionCallback, mainHandler)

                setupOverlayWindows()
                setupVirtualDisplay()

                isRunning = true
                isPaused = false
                isScrolling = false
                hasScannedCurrentStaticFrame = false
                hasActiveOverlay = false
                needPostOverlayBaseline = false
                overlayGraceUntilMs = 0L
                lastDrawnExcludeRects = emptyList()
                consecutiveScrollHits = 0
                pendingSpikeFingerprint = null
                lastDiffSpikeMs = 0L
                previousFingerprint = null
                lastFrameChangeMs = System.currentTimeMillis()
                onStateChangedListener?.invoke(true)

                // Đợi ~0.9s sau khi bấm bắt đầu để người dùng chuyển sang app đọc truyện
                workerHandler?.postDelayed(pollRunnable, 900L)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(paused: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ScreenTranslateService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val text = if (paused) {
            getString(R.string.notif_text_paused)
        } else {
            getString(R.string.notif_text_active)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_translate)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, getString(R.string.notif_action_stop), stopPending)
            .build()
    }

    private fun readScreenMetrics() {
        val dm = resources.displayMetrics
        densityDpi = dm.densityDpi

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val maxMetrics = windowManager.maximumWindowMetrics
            screenWidth = maxMetrics.bounds.width().coerceAtLeast(320)
            screenHeight = maxMetrics.bounds.height().coerceAtLeast(480)

            val insets = windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
            topBarPx = if (insets.top > 0) insets.top else (screenHeight * 0.04f).toInt()
            bottomBarPx = if (insets.bottom > 0) insets.bottom else (screenHeight * 0.055f).toInt()
        } else {
            val realMetrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(realMetrics)
            screenWidth = realMetrics.widthPixels.coerceAtLeast(320)
            screenHeight = realMetrics.heightPixels.coerceAtLeast(480)
            topBarPx = getDimenPx("status_bar_height", (screenHeight * 0.04f).toInt())
            bottomBarPx = getDimenPx("navigation_bar_height", (screenHeight * 0.055f).toInt())
        }
    }

    @SuppressLint("DiscouragedApi")
    private fun getDimenPx(name: String, fallback: Int): Int {
        val resId = resources.getIdentifier(name, "dimen", "android")
        return if (resId > 0) resources.getDimensionPixelSize(resId) else fallback
    }

    private fun computeCaptureSize(desiredWidth: Int) {
        val safeTargetW = desiredWidth.coerceIn(480, screenWidth)
        val ratio = screenHeight.toFloat() / screenWidth.toFloat()
        captureWidth = (safeTargetW / 2) * 2
        captureHeight = max(2, ((captureWidth * ratio).roundToInt() / 2) * 2)
    }

    @SuppressLint("WrongConstant")
    private fun setupVirtualDisplay() {
        releaseVirtualDisplay()
        imageReader = ImageReader.newInstance(
            captureWidth,
            captureHeight,
            PixelFormat.RGBA_8888,
            3
        )
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "TuDichTruyenDisplay",
            captureWidth,
            captureHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            workerHandler
        )
    }

    @SuppressLint("InflateParams")
    private fun setupOverlayWindows() {
        removeOverlayWindows()

        overlayView = TranslationOverlayView(this)
        val overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        windowManager.addView(overlayView, overlayParams)

        val bar = LayoutInflater.from(this).inflate(R.layout.overlay_control_bar, null)
        controlBarView = bar

        val barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 0
            y = (screenHeight * 0.36f).toInt()
        }
        controlBarParams = barParams

        val btnDrag = bar.findViewById<TextView>(R.id.btnDrag)
        btnPauseResume = bar.findViewById(R.id.btnPauseResume)
        val btnRescan = bar.findViewById<TextView>(R.id.btnRescan)
        val btnClose = bar.findViewById<TextView>(R.id.btnClose)

        setupDragListener(btnDrag, barParams)

        btnPauseResume?.setOnClickListener {
            isPaused = !isPaused
            if (isPaused) {
                btnPauseResume?.text = "▶"
                invalidateCurrentOverlay()
                notificationManager.notify(NOTIF_ID, buildNotification(paused = true))
            } else {
                btnPauseResume?.text = "⏸"
                previousFingerprint = null
                pendingSpikeFingerprint = null
                consecutiveScrollHits = 0
                hasScannedCurrentStaticFrame = false
                lastFrameChangeMs = System.currentTimeMillis()
                notificationManager.notify(NOTIF_ID, buildNotification(paused = false))
                triggerCleanRescan()
            }
        }

        btnRescan.setOnClickListener {
            if (isPaused) {
                isPaused = false
                btnPauseResume?.text = "⏸"
                notificationManager.notify(NOTIF_ID, buildNotification(paused = false))
            }
            triggerCleanRescan()
        }

        btnClose.setOnClickListener {
            stopSelfCleanly()
        }

        windowManager.addView(bar, barParams)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDragListener(handle: View, params: WindowManager.LayoutParams) {
        var initialY = 0
        var initialTouchY = 0f
        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialY = params.y
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaY = (event.rawY - initialTouchY).toInt()
                    val barHeight = controlBarView?.height ?: dpToPx(170f).toInt()
                    val minY = topBarPx.coerceAtLeast(0)
                    val maxY = (screenHeight - bottomBarPx - barHeight).coerceAtLeast(minY)
                    params.y = (initialY + deltaY).coerceIn(minY, maxY)
                    controlBarView?.let { view ->
                        if (view.isAttachedToWindow) {
                            windowManager.updateViewLayout(view, params)
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun cancelPendingFlush() {
        pendingFlushRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingFlushRunnable = null
    }

    private fun triggerCleanRescan() {
        isScrolling = false
        hasScannedCurrentStaticFrame = false
        invalidateCurrentOverlay()
        workerHandler?.postDelayed({
            if (!isDestroyedFlag && !isPaused) {
                forceCaptureAndOcr()
            }
        }, 180L)
    }

    private fun invalidateCurrentOverlay() {
        scanGeneration.incrementAndGet()
        cancelPendingFlush()
        hasActiveOverlay = false
        needPostOverlayBaseline = false
        overlayGraceUntilMs = 0L
        lastDrawnExcludeRects = emptyList()
        consecutiveScrollHits = 0
        pendingSpikeFingerprint = null
        mainHandler.post {
            overlayView?.clearBoxes()
        }
    }

    private fun inspectLatestFrame() {
        val reader = imageReader ?: return
        val now = System.currentTimeMillis()
        var image: Image? = null
        try {
            image = reader.acquireLatestImage()
            if (image != null) {
                val fingerprint = computeFingerprint(image)

                if (needPostOverlayBaseline) {
                    if (now < overlayGraceUntilMs) {
                        return
                    }
                    previousFingerprint = fingerprint
                    lastFrameChangeMs = now
                    needPostOverlayBaseline = false
                    consecutiveScrollHits = 0
                    pendingSpikeFingerprint = null
                    return
                }

                val prev = previousFingerprint
                if (prev == null) {
                    previousFingerprint = fingerprint
                    lastFrameChangeMs = now
                    isScrolling = true
                    hasScannedCurrentStaticFrame = false
                    consecutiveScrollHits = 0
                    pendingSpikeFingerprint = null
                    cacheFrame(image)
                    return
                }

                val activeRects = if (hasActiveOverlay) lastDrawnExcludeRects else emptyList()
                val diff = computeSampleDiff(prev, fingerprint, image.width, image.height, activeRects)
                val threshold = if (hasActiveOverlay) {
                    SCROLL_DIFF_THRESHOLD_WITH_OVERLAY
                } else {
                    SCROLL_DIFF_THRESHOLD
                }

                if (diff > threshold) {
                    consecutiveScrollHits++
                    cacheFrame(image)
                    if (hasActiveOverlay && consecutiveScrollHits < SCROLL_CONFIRM_FRAMES) {
                        pendingSpikeFingerprint = fingerprint
                        lastDiffSpikeMs = now
                        return
                    }
                    previousFingerprint = fingerprint
                    lastFrameChangeMs = now
                    consecutiveScrollHits = 0
                    pendingSpikeFingerprint = null
                    if (!isScrolling || hasActiveOverlay) {
                        isScrolling = true
                        hasScannedCurrentStaticFrame = false
                        invalidateCurrentOverlay()
                    }
                    return
                }

                consecutiveScrollHits = 0
                pendingSpikeFingerprint = null
                if (!hasScannedCurrentStaticFrame || !hasCachedFrame) {
                    cacheFrame(image)
                }
            } else {
                // Màn hình tĩnh hoàn toàn -> VirtualDisplay không sinh frame mới
                if (needPostOverlayBaseline && now >= overlayGraceUntilMs) {
                    needPostOverlayBaseline = false
                    consecutiveScrollHits = 0
                    pendingSpikeFingerprint = null
                } else if (hasActiveOverlay &&
                    consecutiveScrollHits > 0 &&
                    (now - lastDiffSpikeMs) >= SINGLE_SPIKE_CONFIRM_MS
                ) {
                    // Xử lý chuyển trang tức thì 1 khung hình (không có animation cuộn)
                    val spike = pendingSpikeFingerprint
                    val spikeTime = lastDiffSpikeMs
                    invalidateCurrentOverlay()
                    previousFingerprint = spike ?: previousFingerprint
                    lastFrameChangeMs = spikeTime
                    isScrolling = true
                    hasScannedCurrentStaticFrame = false
                }
            }
        } catch (_: Throwable) {
        } finally {
            try {
                image?.close()
            } catch (_: Throwable) {
            }
        }

        // Luôn kiểm tra debounce bên ngoài khối image != null để không bị kẹt 5s–10s khi màn hình tĩnh
        if (!needPostOverlayBaseline &&
            !hasScannedCurrentStaticFrame &&
            hasCachedFrame &&
            (now - lastFrameChangeMs) >= debounceMs
        ) {
            startOcrFromCachedFrame(now)
        }
    }

    private fun forceCaptureAndOcr() {
        val reader = imageReader ?: return
        val now = System.currentTimeMillis()
        var image: Image? = null
        try {
            image = reader.acquireLatestImage()
            if (image != null) {
                previousFingerprint = computeFingerprint(image)
                cacheFrame(image)
            }
        } catch (_: Throwable) {
        } finally {
            try {
                image?.close()
            } catch (_: Throwable) {
            }
        }

        if (!hasCachedFrame) {
            hasScannedCurrentStaticFrame = false
            return
        }

        lastFrameChangeMs = now
        consecutiveScrollHits = 0
        pendingSpikeFingerprint = null
        startOcrFromCachedFrame(now)
    }

    private fun startOcrFromCachedFrame(nowMs: Long) {
        val src = cachedIdleBitmap ?: return
        if (src.isRecycled || !hasCachedFrame) return
        if (!isProcessingOcr.compareAndSet(false, true)) return

        try {
            var dst = ocrInputBitmap
            if (dst == null || dst.isRecycled || dst.width != src.width || dst.height != src.height) {
                dst = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
                ocrInputBitmap = dst
            }
            Canvas(dst).drawBitmap(src, 0f, 0f, copyPaint)

            hasScannedCurrentStaticFrame = true
            isScrolling = false
            val waitMs = (nowMs - lastFrameChangeMs).coerceAtLeast(0L)
            val gen = scanGeneration.incrementAndGet()
            val frame = CapturedFrame(
                bitmap = dst,
                offsetYPx = cachedFrameOffsetY,
                croppedScreenH = cachedCroppedScreenH,
                scaleY = cachedScaleY
            )
            runOcrAndTranslate(frame, gen, waitMs, nowMs)
        } catch (_: Throwable) {
            isProcessingOcr.set(false)
        }
    }

    private fun computeFingerprint(image: Image): IntArray {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val w = image.width
        val h = image.height
        val result = IntArray(SAMPLE_COLS * SAMPLE_ROWS)

        val startY = if (ignoreBars) (h * 0.08f).toInt() else 0
        val endY = if (ignoreBars) (h * 0.90f).toInt() else h - 1
        val endX = (w * 0.85f).toInt()

        val limit = buffer.limit()
        var idx = 0
        for (ry in 0 until SAMPLE_ROWS) {
            val y = (startY + (endY - startY) * ry / max(1, SAMPLE_ROWS - 1)).coerceIn(0, h - 1)
            for (rx in 0 until SAMPLE_COLS) {
                val x = (endX * rx / max(1, SAMPLE_COLS - 1)).coerceIn(0, w - 1)
                val offset = y * rowStride + x * pixelStride
                if (offset + 2 < limit) {
                    val r = buffer.get(offset).toInt() and 0xFF
                    val g = buffer.get(offset + 1).toInt() and 0xFF
                    val b = buffer.get(offset + 2).toInt() and 0xFF
                    result[idx] = (r * 3 + g * 6 + b) / 10
                }
                idx++
            }
        }
        return result
    }

    private fun computeSampleDiff(
        prev: IntArray,
        curr: IntArray,
        imgW: Int,
        imgH: Int,
        excludeRects: List<Rect>
    ): Float {
        if (prev.size != curr.size || prev.isEmpty()) return 255f

        val useMask = excludeRects.isNotEmpty()
        val padPx = if (useMask) dpToPx(16f).toInt() else 0
        val startY = if (ignoreBars) (imgH * 0.08f).toInt() else 0
        val endY = if (ignoreBars) (imgH * 0.90f).toInt() else imgH - 1
        val endX = (imgW * 0.85f).toInt()
        val scaleX = screenWidth.toFloat() / max(1, imgW).toFloat()
        val scaleY = screenHeight.toFloat() / max(1, imgH).toFloat()

        var maskedSum = 0
        var maskedCount = 0
        var fullSum = 0
        var idx = 0

        for (ry in 0 until SAMPLE_ROWS) {
            val y = (startY + (endY - startY) * ry / max(1, SAMPLE_ROWS - 1)).coerceIn(0, imgH - 1)
            val sy = (y * scaleY).toInt()
            for (rx in 0 until SAMPLE_COLS) {
                val x = (endX * rx / max(1, SAMPLE_COLS - 1)).coerceIn(0, imgW - 1)
                val sx = (x * scaleX).toInt()
                val d = abs(prev[idx] - curr[idx])
                fullSum += d
                if (!useMask || !isPointInAnyRect(sx, sy, excludeRects, padPx)) {
                    maskedSum += d
                    maskedCount++
                }
                idx++
            }
        }

        return if (useMask && maskedCount >= MIN_UNMASKED_SAMPLES) {
            maskedSum.toFloat() / maskedCount.toFloat()
        } else {
            fullSum.toFloat() / prev.size.toFloat()
        }
    }

    private fun isPointInAnyRect(x: Int, y: Int, rects: List<Rect>, padPx: Int): Boolean {
        for (r in rects) {
            if (x >= r.left - padPx &&
                x <= r.right + padPx &&
                y >= r.top - padPx &&
                y <= r.bottom + padPx
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Cắt bỏ thanh trạng thái/điều hướng ngay lúc sao chép và lưu vào cachedIdleBitmap
     * để luôn có sẵn ảnh khung cuối cùng khi màn hình đứng yên.
     */
    private fun cacheFrame(image: Image) {
        val width = image.width
        val fullHeight = image.height
        if (width <= 0 || fullHeight <= 0) return

        val plane = image.planes[0]
        val buffer: ByteBuffer = plane.buffer
        buffer.rewind()

        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val expectedRowBytes = width * pixelStride

        val fullScaleY = screenHeight.toFloat() / fullHeight.toFloat()
        val cropTop = if (ignoreBars) {
            (topBarPx / fullScaleY).toInt().coerceIn(0, fullHeight / 4)
        } else {
            0
        }
        val cropBottom = if (ignoreBars) {
            (fullHeight - (bottomBarPx / fullScaleY).toInt()).coerceIn(fullHeight * 3 / 4, fullHeight)
        } else {
            fullHeight
        }
        val cropHeight = (cropBottom - cropTop).coerceAtLeast(1)

        var bitmap = cachedIdleBitmap
        if (bitmap == null || bitmap.isRecycled || bitmap.width != width || bitmap.height != cropHeight) {
            bitmap = Bitmap.createBitmap(width, cropHeight, Bitmap.Config.ARGB_8888)
            cachedIdleBitmap = bitmap
        }

        if (rowStride == expectedRowBytes && pixelStride == 4) {
            val startByte = cropTop * rowStride
            val neededBytes = cropHeight * rowStride
            if (startByte + neededBytes <= buffer.limit()) {
                buffer.position(startByte)
                val slice = buffer.slice()
                slice.limit(neededBytes)
                bitmap.copyPixelsFromBuffer(slice)
                cachedFrameOffsetY = (cropTop * fullScaleY).toInt()
                cachedCroppedScreenH = (cropHeight * fullScaleY).toInt().coerceAtLeast(1)
                cachedScaleY = fullScaleY
                hasCachedFrame = true
                return
            }
        }

        val tightSize = expectedRowBytes * cropHeight
        var packed = rowCopyBuffer
        if (packed == null || packed.size != tightSize) {
            packed = ByteArray(tightSize)
            rowCopyBuffer = packed
        }

        val srcBase = buffer.position()
        val bufLimit = buffer.limit()
        for (row in 0 until cropHeight) {
            val rowOffset = srcBase + (cropTop + row) * rowStride
            if (rowOffset >= bufLimit) break
            val available = bufLimit - rowOffset
            val copyLen = if (available < expectedRowBytes) available else expectedRowBytes
            buffer.position(rowOffset)
            buffer.get(packed, row * expectedRowBytes, copyLen)
        }
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
        cachedFrameOffsetY = (cropTop * fullScaleY).toInt()
        cachedCroppedScreenH = (cropHeight * fullScaleY).toInt().coerceAtLeast(1)
        cachedScaleY = fullScaleY
        hasCachedFrame = true
    }

    private fun getControlBarRect(): Rect? {
        val view = controlBarView ?: return null
        val params = controlBarParams ?: return null
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return null
        val left = (screenWidth - params.x - view.width).coerceAtLeast(0)
        return Rect(left, params.y, screenWidth - params.x, params.y + view.height)
    }

    private fun runOcrAndTranslate(
        frame: CapturedFrame,
        generation: Int,
        waitMs: Long,
        ocrStartMs: Long
    ) {
        val bitmap = frame.bitmap
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        val scaleX = screenWidth.toFloat() / bitmap.width.toFloat()
        val offsetY = frame.offsetYPx

        val barRect = getControlBarRect()?.let {
            Rect(it.left, it.top - offsetY, it.right, it.bottom - offsetY)
        }
        val excludeRects = if (hasActiveOverlay) {
            lastDrawnExcludeRects.map { Rect(it.left, it.top - offsetY, it.right, it.bottom - offsetY) }
        } else {
            emptyList()
        }

        textRecognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                val ocrMs = (System.currentTimeMillis() - ocrStartMs).coerceAtLeast(0L)
                if (isDestroyedFlag || isPaused || generation != scanGeneration.get()) {
                    return@addOnSuccessListener
                }

                val rawBubbles = ComicTextProcessor.extractBubbles(
                    visionText = visionText,
                    scaleX = scaleX,
                    scaleY = frame.scaleY,
                    screenWidth = screenWidth,
                    screenHeight = frame.croppedScreenH,
                    ignoreBars = false,
                    topBarPx = 0,
                    bottomBarPx = 0,
                    controlBarRect = barRect,
                    excludeRects = excludeRects
                )

                val bubbles = if (offsetY != 0) {
                    rawBubbles.map {
                        MergedBubble(
                            Rect(it.rect.left, it.rect.top + offsetY, it.rect.right, it.rect.bottom + offsetY),
                            it.sourceText
                        )
                    }
                } else {
                    rawBubbles
                }

                if (bubbles.isEmpty()) {
                    mainHandler.post {
                        if (generation == scanGeneration.get()) invalidateCurrentOverlay()
                    }
                    return@addOnSuccessListener
                }

                translateBubbles(bubbles, generation, waitMs, ocrMs)
            }
            .addOnCompleteListener {
                isProcessingOcr.set(false)
            }
    }

    private fun flushBoxesNow(snapshot: List<TranslatedOverlayBox>, generation: Int) {
        if (isDestroyedFlag || isPaused || generation != scanGeneration.get()) return
        if (snapshot.isEmpty()) return

        hasActiveOverlay = true
        needPostOverlayBaseline = true
        overlayGraceUntilMs = System.currentTimeMillis() + POST_OVERLAY_GRACE_MS
        consecutiveScrollHits = 0
        pendingSpikeFingerprint = null

        mainHandler.post {
            if (!isDestroyedFlag && !isPaused && generation == scanGeneration.get()) {
                overlayView?.setBoxes(snapshot)
                lastDrawnExcludeRects = overlayView?.getDrawnRectsSnapshot() ?: emptyList()
                overlayGraceUntilMs = System.currentTimeMillis() + POST_OVERLAY_GRACE_MS
                needPostOverlayBaseline = true
                consecutiveScrollHits = 0
                pendingSpikeFingerprint = null
                hasActiveOverlay = true
            }
        }
    }

    private fun reportPerf(
        waitMs: Long,
        ocrMs: Long,
        transMs: Long,
        totalCount: Int,
        cachedCount: Int
    ) {
        val totalMs = waitMs + ocrMs + transMs
        val msg = String.format(
            Locale.US,
            "Chờ %.2fs | OCR %.2fs | Dịch %.2fs | Tổng %.2fs (%d/%d cache)",
            waitMs / 1000f,
            ocrMs / 1000f,
            transMs / 1000f,
            totalMs / 1000f,
            cachedCount,
            totalCount
        )
        Log.d(TAG_PERF, msg)
        if (!SHOW_PERF_TOAST) return
        mainHandler.post {
            if (!isDestroyedFlag) {
                perfToast?.cancel()
                perfToast = Toast.makeText(this, msg, Toast.LENGTH_SHORT).also { it.show() }
            }
        }
    }

    private fun translateBubbles(
        bubbles: List<MergedBubble>,
        generation: Int,
        waitMs: Long,
        ocrMs: Long
    ) {
        if (!isModelReady) {
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
                .addOnSuccessListener {
                    isModelReady = true
                    warmupModels()
                    if (generation == scanGeneration.get() && !isPaused && !isDestroyedFlag) {
                        translateBubbles(bubbles, generation, waitMs, ocrMs)
                    }
                }
            return
        }

        cancelPendingFlush()
        val transStartMs = System.currentTimeMillis()
        val results = arrayOfNulls<TranslatedOverlayBox>(bubbles.size)
        val uncachedIndices = mutableListOf<Int>()

        for (i in bubbles.indices) {
            val bubble = bubbles[i]
            val cached = translationCache.get(bubble.sourceText)
            if (cached != null) {
                results[i] = TranslatedOverlayBox(bubble.rect, cached)
            } else {
                uncachedIndices.add(i)
            }
        }

        val cachedReady = results.filterNotNull()
        if (uncachedIndices.isEmpty()) {
            if (cachedReady.isEmpty()) {
                mainHandler.post {
                    if (!isDestroyedFlag && !isPaused && generation == scanGeneration.get()) {
                        invalidateCurrentOverlay()
                    }
                }
            } else {
                flushBoxesNow(cachedReady, generation)
                reportPerf(waitMs, ocrMs, 0L, bubbles.size, cachedReady.size)
            }
            return
        }

        if (cachedReady.isNotEmpty()) {
            flushBoxesNow(cachedReady, generation)
        }

        val remaining = AtomicInteger(uncachedIndices.size)
        val allDone = AtomicBoolean(false)

        fun scheduleFlush() {
            if (allDone.get() || pendingFlushRunnable != null) return
            val r = Runnable {
                pendingFlushRunnable = null
                val snap = synchronized(results) { results.filterNotNull() }
                flushBoxesNow(snap, generation)
            }
            pendingFlushRunnable = r
            mainHandler.postDelayed(r, PROGRESSIVE_FLUSH_MS)
        }

        fun onOneDone(addedNew: Boolean) {
            if (isDestroyedFlag || isPaused || generation != scanGeneration.get()) return
            if (remaining.decrementAndGet() == 0) {
                if (allDone.compareAndSet(false, true)) {
                    cancelPendingFlush()
                    val transMs = (System.currentTimeMillis() - transStartMs).coerceAtLeast(0L)
                    val finalList = synchronized(results) { results.filterNotNull() }
                    if (finalList.isEmpty()) {
                        mainHandler.post {
                            if (!isDestroyedFlag && !isPaused && generation == scanGeneration.get()) {
                                invalidateCurrentOverlay()
                            }
                        }
                    } else {
                        flushBoxesNow(finalList, generation)
                        reportPerf(waitMs, ocrMs, transMs, bubbles.size, cachedReady.size)
                    }
                }
            } else if (addedNew) {
                mainHandler.post {
                    if (!allDone.get() && !isDestroyedFlag && !isPaused && generation == scanGeneration.get()) {
                        scheduleFlush()
                    }
                }
            }
        }

        for (i in uncachedIndices) {
            val bubble = bubbles[i]
            translator.translate(bubble.sourceText)
                .addOnCompleteListener { task ->
                    var added = false
                    if (task.isSuccessful) {
                        val clean = task.result?.trim().orEmpty()
                        if (clean.isNotEmpty() && !clean.equals(bubble.sourceText, ignoreCase = true)) {
                            translationCache.put(bubble.sourceText, clean)
                            synchronized(results) {
                                results[i] = TranslatedOverlayBox(bubble.rect, clean)
                            }
                            added = true
                        }
                    }
                    onOneDone(added)
                }
        }
    }

    private fun releaseVirtualDisplay() {
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Throwable) {
        }
        imageReader = null
    }

    private fun releaseProjectionResources() {
        releaseVirtualDisplay()
        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null
    }

    private fun removeOverlayWindows() {
        overlayView?.let { view ->
            try {
                if (view.isAttachedToWindow) windowManager.removeView(view)
            } catch (_: Throwable) {
            }
        }
        overlayView = null

        controlBarView?.let { view ->
            try {
                if (view.isAttachedToWindow) windowManager.removeView(view)
            } catch (_: Throwable) {
            }
        }
        controlBarView = null
        controlBarParams = null
        btnPauseResume = null
    }

    private fun stopSelfCleanly() {
        if (isDestroyedFlag) return
        isDestroyedFlag = true
        isRunning = false
        onStateChangedListener?.invoke(false)

        scanGeneration.incrementAndGet()
        cancelPendingFlush()
        perfToast?.cancel()
        perfToast = null
        hasActiveOverlay = false
        needPostOverlayBaseline = false
        lastDrawnExcludeRects = emptyList()
        workerHandler?.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacksAndMessages(null)

        removeOverlayWindows()
        releaseProjectionResources()

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (!isDestroyedFlag) {
            isDestroyedFlag = true
            isRunning = false
            onStateChangedListener?.invoke(false)
            cancelPendingFlush()
            perfToast?.cancel()
            perfToast = null
            workerHandler?.removeCallbacksAndMessages(null)
            mainHandler.removeCallbacksAndMessages(null)
            removeOverlayWindows()
            releaseProjectionResources()
        }

        try {
            textRecognizer.close()
        } catch (_: Throwable) {
        }
        try {
            translator.close()
        } catch (_: Throwable) {
        }
        translationCache.clear()
        rowCopyBuffer = null
        cachedIdleBitmap = null
        ocrInputBitmap = null
        hasCachedFrame = false

        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
        super.onDestroy()
    }

    private fun dpToPx(dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)
}
