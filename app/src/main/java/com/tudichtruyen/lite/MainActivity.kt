package com.tudichtruyen.lite

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions

class MainActivity : AppCompatActivity() {

    private lateinit var tvDictStatus: TextView
    private lateinit var progressDict: ProgressBar
    private lateinit var btnDownloadDict: MaterialButton

    private lateinit var tvOverlayStatus: TextView
    private lateinit var btnGrantOverlay: MaterialButton

    private lateinit var tvNotifStatus: TextView
    private lateinit var btnGrantNotif: MaterialButton

    private lateinit var btnBatterySettings: MaterialButton

    private lateinit var cgDebounce: ChipGroup
    private lateinit var chip050: Chip
    private lateinit var chip075: Chip
    private lateinit var chip100: Chip
    private lateinit var chip125: Chip

    private lateinit var rgResolution: RadioGroup
    private lateinit var rb720: RadioButton
    private lateinit var rb900: RadioButton
    private lateinit var cbIgnoreBars: CheckBox

    private lateinit var btnToggleService: MaterialButton
    private lateinit var tvServiceNote: TextView

    private lateinit var mediaProjectionManager: MediaProjectionManager
    private var translator: Translator? = null
    private var isDictReady = false

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionStatuses()
        if (!granted) {
            Toast.makeText(
                this,
                "Bạn cần cho phép thông báo để dịch vụ chạy ổn định trên Android 13/14",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            saveCurrentSettings()
            val serviceIntent = Intent(this, ScreenTranslateService::class.java).apply {
                action = ScreenTranslateService.ACTION_START
                putExtra(ScreenTranslateService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenTranslateService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            Toast.makeText(
                this,
                "Đã bật! Mở ứng dụng đọc truyện để bắt đầu nhé",
                Toast.LENGTH_SHORT
            ).show()
            updateServiceButtonUi(true)
        } else {
            Toast.makeText(this, "Đã hủy cấp quyền chia sẻ màn hình", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mediaProjectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        bindViews()
        loadSavedSettings()
        setupListeners()
        checkOfflineModelStatus()

        ScreenTranslateService.onStateChangedListener = { running ->
            runOnUiThread {
                updateServiceButtonUi(running)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatuses()
        updateServiceButtonUi(ScreenTranslateService.isRunning)
    }

    override fun onDestroy() {
        if (ScreenTranslateService.onStateChangedListener != null) {
            ScreenTranslateService.onStateChangedListener = null
        }
        translator?.close()
        translator = null
        super.onDestroy()
    }

    private fun bindViews() {
        tvDictStatus = findViewById(R.id.tvDictStatus)
        progressDict = findViewById(R.id.progressDict)
        btnDownloadDict = findViewById(R.id.btnDownloadDict)

        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        btnGrantOverlay = findViewById(R.id.btnGrantOverlay)

        tvNotifStatus = findViewById(R.id.tvNotifStatus)
        btnGrantNotif = findViewById(R.id.btnGrantNotif)

        btnBatterySettings = findViewById(R.id.btnBatterySettings)

        cgDebounce = findViewById(R.id.cgDebounce)
        chip050 = findViewById(R.id.chip050)
        chip075 = findViewById(R.id.chip075)
        chip100 = findViewById(R.id.chip100)
        chip125 = findViewById(R.id.chip125)

        rgResolution = findViewById(R.id.rgResolution)
        rb720 = findViewById(R.id.rb720)
        rb900 = findViewById(R.id.rb900)
        cbIgnoreBars = findViewById(R.id.cbIgnoreBars)

        btnToggleService = findViewById(R.id.btnToggleService)
        tvServiceNote = findViewById(R.id.tvServiceNote)
    }

    private fun loadSavedSettings() {
        when (AppPrefs.getDebounceMs(this)) {
            500L -> chip050.isChecked = true
            1000L -> chip100.isChecked = true
            1250L -> chip125.isChecked = true
            else -> chip075.isChecked = true
        }

        if (AppPrefs.getCaptureWidth(this) >= AppPrefs.HIGH_CAPTURE_WIDTH) {
            rb900.isChecked = true
        } else {
            rb720.isChecked = true
        }

        cbIgnoreBars.isChecked = AppPrefs.isIgnoreBars(this)
    }

    private fun saveCurrentSettings() {
        val debounce = when (cgDebounce.checkedChipId) {
            R.id.chip050 -> 500L
            R.id.chip100 -> 1000L
            R.id.chip125 -> 1250L
            else -> 750L
        }
        AppPrefs.setDebounceMs(this, debounce)

        val captureWidth = if (rgResolution.checkedRadioButtonId == R.id.rb900) {
            AppPrefs.HIGH_CAPTURE_WIDTH
        } else {
            AppPrefs.DEFAULT_CAPTURE_WIDTH
        }
        AppPrefs.setCaptureWidth(this, captureWidth)
        AppPrefs.setIgnoreBars(this, cbIgnoreBars.isChecked)
    }

    private fun setupListeners() {
        btnDownloadDict.setOnClickListener {
            downloadOfflineDictionary()
        }

        btnGrantOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnGrantNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                updatePermissionStatuses()
            }
        }

        btnBatterySettings.setOnClickListener {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }

        cgDebounce.setOnCheckedStateChangeListener { _, _ -> saveCurrentSettings() }
        rgResolution.setOnCheckedChangeListener { _, _ -> saveCurrentSettings() }
        cbIgnoreBars.setOnCheckedChangeListener { _, _ -> saveCurrentSettings() }

        btnToggleService.setOnClickListener {
            if (ScreenTranslateService.isRunning) {
                val stopIntent = Intent(this, ScreenTranslateService::class.java).apply {
                    action = ScreenTranslateService.ACTION_STOP
                }
                startService(stopIntent)
                updateServiceButtonUi(false)
            } else {
                startScanFlow()
            }
        }
    }

    private fun startScanFlow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Vui lòng bấm Cấp quyền hiển thị đè trước nhé", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, "Vui lòng bấm Cấp quyền thông báo trước nhé", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isDictReady) {
            Toast.makeText(
                this,
                "Bạn chưa tải từ điển Offline (~30MB). Bấm tải trước để dịch được khi tắt mạng",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        saveCurrentSettings()
        screenCaptureLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
    }

    private fun getTranslator(): Translator {
        val current = translator
        if (current != null) return current
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.VIETNAMESE)
            .build()
        return Translation.getClient(options).also { translator = it }
    }

    private fun checkOfflineModelStatus() {
        val viModel = TranslateRemoteModel.Builder(TranslateLanguage.VIETNAMESE).build()
        RemoteModelManager.getInstance().isModelDownloaded(viModel)
            .addOnSuccessListener { downloaded ->
                isDictReady = downloaded
                updateDictUi(downloaded)
            }
            .addOnFailureListener {
                isDictReady = false
                updateDictUi(false)
            }
    }

    private fun downloadOfflineDictionary() {
        progressDict.visibility = View.VISIBLE
        btnDownloadDict.isEnabled = false
        btnDownloadDict.text = getString(R.string.btn_downloading_dict)

        val conditions = DownloadConditions.Builder().build()
        getTranslator().downloadModelIfNeeded(conditions)
            .addOnSuccessListener {
                isDictReady = true
                progressDict.visibility = View.GONE
                updateDictUi(true)
                Toast.makeText(this, "Đã tải xong từ điển Offline Anh → Việt!", Toast.LENGTH_SHORT).show()
            }
            .addOnFailureListener { e ->
                isDictReady = false
                progressDict.visibility = View.GONE
                btnDownloadDict.isEnabled = true
                btnDownloadDict.text = getString(R.string.btn_download_dict)
                updateDictUi(false)
                Toast.makeText(
                    this,
                    "Tải thất bại (${e.localizedMessage ?: "kiểm tra mạng Wi-Fi/4G"})",
                    Toast.LENGTH_LONG
                ).show()
            }
    }

    private fun updateDictUi(ready: Boolean) {
        if (ready) {
            applyStatusPill(tvDictStatus, true, getString(R.string.status_dict_ready))
            btnDownloadDict.text = getString(R.string.btn_dict_ready)
            btnDownloadDict.isEnabled = false
        } else {
            applyStatusPill(tvDictStatus, false, getString(R.string.status_dict_missing))
            btnDownloadDict.text = getString(R.string.btn_download_dict)
            btnDownloadDict.isEnabled = true
        }
    }

    private fun updatePermissionStatuses() {
        val hasOverlay = Settings.canDrawOverlays(this)
        applyStatusPill(
            tvOverlayStatus,
            hasOverlay,
            if (hasOverlay) getString(R.string.status_overlay_ok) else getString(R.string.status_overlay_missing)
        )
        btnGrantOverlay.isEnabled = !hasOverlay

        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        applyStatusPill(
            tvNotifStatus,
            hasNotif,
            if (hasNotif) getString(R.string.status_notif_ok) else getString(R.string.status_notif_missing)
        )
        btnGrantNotif.isEnabled = !hasNotif
    }

    private fun applyStatusPill(tv: TextView, ok: Boolean, text: String) {
        tv.text = text
        if (ok) {
            tv.setBackgroundResource(R.drawable.bg_status_pill_ok)
            tv.setTextColor(ContextCompat.getColor(this, R.color.status_ok_text))
        } else {
            tv.setBackgroundResource(R.drawable.bg_status_pill_warn)
            tv.setTextColor(ContextCompat.getColor(this, R.color.status_warn_text))
        }
    }

    private fun updateServiceButtonUi(running: Boolean) {
        if (running) {
            btnToggleService.text = getString(R.string.btn_stop)
            btnToggleService.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.btn_danger))
            tvServiceNote.visibility = View.VISIBLE
        } else {
            btnToggleService.text = getString(R.string.btn_start)
            btnToggleService.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary_blue))
            tvServiceNote.visibility = View.GONE
        }
    }
}
