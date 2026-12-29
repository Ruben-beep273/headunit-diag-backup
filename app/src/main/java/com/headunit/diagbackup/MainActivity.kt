package com.headunit.diagbackup

import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatTextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var btnCreateBackup: AppCompatButton
    private lateinit var btnWifiTransfer: AppCompatButton
    private lateinit var ivQrCode: ImageView
    private lateinit var tvQrPlaceholder: TextView
    private lateinit var tvServerUrl: AppCompatTextView
    private lateinit var tvTransferStatus: TextView
    private lateinit var svLog: ScrollView
    private lateinit var tvLog: TextView

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val logLines = ArrayDeque<String>(MAX_LOG_LINES + 1)
    private val logLock = Any()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private lateinit var httpServer: LocalHttpServer
    private var isCreatingBackup = false

    companion object {
        private const val MAX_LOG_LINES = 500
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnCreateBackup = findViewById(R.id.btnCreateBackup)
        btnWifiTransfer = findViewById(R.id.btnWifiTransfer)
        ivQrCode = findViewById(R.id.ivQrCode)
        tvQrPlaceholder = findViewById(R.id.tvQrPlaceholder)
        tvServerUrl = findViewById(R.id.tvServerUrl)
        tvTransferStatus = findViewById(R.id.tvTransferStatus)
        svLog = findViewById(R.id.svLog)
        tvLog = findViewById(R.id.tvLog)

        httpServer = LocalHttpServer(
            backupFileProvider = { BackupEngine.getBackupFile(applicationContext) },
            onLog = { message -> appendLog(message) }
        )

        btnCreateBackup.setOnClickListener { startBackup() }
        btnWifiTransfer.setOnClickListener { toggleWifiTransfer() }

        logStartupInfo()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::httpServer.isInitialized && httpServer.isRunning) {
            httpServer.stop()
        }
        uiScope.cancel()
    }

    private fun logStartupInfo() {
        val dm = resources.displayMetrics
        appendLog("HeadUnit Diag & Backup ready")
        appendLog("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
        appendLog("Display: ${dm.widthPixels}x${dm.heightPixels} @ ${dm.densityDpi} dpi")

        val existingZip = BackupEngine.getBackupFile(applicationContext)
        if (existingZip.exists() && existingZip.isFile) {
            appendLog("Existing ZIP found: ${BackupEngine.formatBytes(existingZip.length())}")
        } else {
            appendLog("No backup ZIP yet. Tap 'Create Backup ZIP' to generate one.")
        }
    }

    private fun startBackup() {
        if (isCreatingBackup) return
        isCreatingBackup = true
        btnCreateBackup.isEnabled = false
        btnCreateBackup.setText(R.string.btn_creating_backup)

        uiScope.launch {
            try {
                val result = BackupEngine.createBackupZip(applicationContext) { msg ->
                    appendLog(msg)
                }
                updateStatusBanner(result.zipSizeBytes)
            } catch (e: Throwable) {
                appendLog("! Backup error: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                isCreatingBackup = false
                btnCreateBackup.isEnabled = true
                btnCreateBackup.setText(R.string.btn_create_backup)
            }
        }
    }

    private fun toggleWifiTransfer() {
        if (httpServer.isRunning) {
            httpServer.stop()
            btnWifiTransfer.setText(R.string.btn_start_wifi)
            btnWifiTransfer.setBackgroundResource(R.drawable.bg_button_secondary)
            ivQrCode.setImageBitmap(null)
            ivQrCode.visibility = View.GONE
            tvQrPlaceholder.setText(R.string.qr_placeholder)
            tvQrPlaceholder.visibility = View.VISIBLE
            tvServerUrl.setText(R.string.url_idle)
            tvTransferStatus.setText(R.string.status_idle)
            return
        }

        btnWifiTransfer.isEnabled = false
        uiScope.launch {
            try {
                val netResult = withContext(Dispatchers.IO) {
                    NetworkUtils.detectLocalIpv4(applicationContext)
                }

                if (netResult.candidates.isNotEmpty()) {
                    val listStr = netResult.candidates.joinToString(", ") { "${it.interfaceName}=${it.ipAddress}" }
                    appendLog("Detected IPv4 interfaces: $listStr")
                } else {
                    appendLog("! No active Wi-Fi/hotspot IPv4 address detected.")
                }

                val started = httpServer.start(LocalHttpServer.DEFAULT_PORT)
                if (!started) {
                    tvTransferStatus.text = "Failed to bind port ${LocalHttpServer.DEFAULT_PORT}"
                    return@launch
                }

                btnWifiTransfer.setText(R.string.btn_stop_wifi)
                btnWifiTransfer.setBackgroundResource(R.drawable.bg_button_active)

                val ip = netResult.bestIp
                if (ip != null) {
                    val url = "http://$ip:${LocalHttpServer.DEFAULT_PORT}"
                    tvServerUrl.text = url
                    appendLog("Download URL: $url (via ${netResult.bestInterface})")

                    val qrBitmap = withContext(Dispatchers.Default) {
                        QrCodeGenerator.generate(url, 480)
                    }
                    if (qrBitmap != null) {
                        ivQrCode.setImageBitmap(qrBitmap)
                        ivQrCode.visibility = View.VISIBLE
                        tvQrPlaceholder.visibility = View.GONE
                    } else {
                        appendLog("! Failed to generate QR code")
                    }
                } else {
                    tvServerUrl.text = "No Wi-Fi / Hotspot IP"
                    ivQrCode.visibility = View.GONE
                    tvQrPlaceholder.text = "Connect Wi-Fi or enable hotspot,\nthen restart Wi-Fi Transfer"
                    tvQrPlaceholder.visibility = View.VISIBLE
                }

                val zipFile = BackupEngine.getBackupFile(applicationContext)
                updateStatusBanner(if (zipFile.exists()) zipFile.length() else null)
            } catch (e: Throwable) {
                appendLog("! Wi-Fi transfer error: ${e.message}")
            } finally {
                btnWifiTransfer.isEnabled = true
            }
        }
    }

    private fun updateStatusBanner(zipSizeBytes: Long?) {
        val zipInfo = if (zipSizeBytes != null) {
            "ZIP ready: ${BackupEngine.formatBytes(zipSizeBytes)}"
        } else {
            "No ZIP yet — tap Create Backup ZIP"
        }
        tvTransferStatus.text = if (httpServer.isRunning) {
            "Serving on :${LocalHttpServer.DEFAULT_PORT} | $zipInfo"
        } else {
            "Server stopped | $zipInfo"
        }
    }

    private fun appendLog(message: String) {
        val formatted = synchronized(logLock) {
            val ts = timeFmt.format(Date())
            val line = "[$ts] $message"
            if (logLines.size >= MAX_LOG_LINES) {
                logLines.removeFirst()
            }
            logLines.addLast(line)
            logLines.joinToString("\n")
        }

        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                tvLog.text = formatted
                svLog.post { svLog.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }
}
