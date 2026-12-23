package com.qchelper.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvServiceStatus: TextView
    private lateinit var tvSamplePreview: TextView
    private lateinit var tvDumpMeta: TextView
    private lateinit var tvDumpPreview: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvServiceStatus = findViewById(R.id.tvServiceStatus)
        tvSamplePreview = findViewById(R.id.tvSamplePreview)
        tvDumpMeta = findViewById(R.id.tvDumpMeta)
        tvDumpPreview = findViewById(R.id.tvDumpPreview)

        findViewById<Button>(R.id.btnOpenAppInfo).setOnClickListener {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        }

        findViewById<Button>(R.id.btnOpenAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        findViewById<Button>(R.id.btnToggleBubble).setOnClickListener {
            val svc = AppState.serviceRef?.get()
            if (svc == null) {
                Toast.makeText(this, "Aktifkan layanan aksesibilitas terlebih dahulu", Toast.LENGTH_SHORT).show()
            } else {
                svc.toggleBubble()
            }
        }

        findViewById<Button>(R.id.btnRunSampleTest).setOnClickListener {
            runSampleSimulation()
        }

        findViewById<Button>(R.id.btnCopyDump).setOnClickListener {
            val dump = AppState.getLastDump(this)
            if (dump.isEmpty()) {
                Toast.makeText(this, "Belum ada hasil dump untuk disalin", Toast.LENGTH_SHORT).show()
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("QC Dump", dump))
                Toast.makeText(this, "Teks dump disalin ke clipboard", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnShareDump).setOnClickListener {
            val dump = AppState.getLastDump(this)
            if (dump.isEmpty()) {
                Toast.makeText(this, "Belum ada hasil dump untuk dibagikan", Toast.LENGTH_SHORT).show()
            } else {
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "QC Rack Helper - Hasil Dump Layar")
                    putExtra(Intent.EXTRA_TEXT, dump)
                }
                startActivity(Intent.createChooser(sendIntent, "Bagikan hasil dump"))
            }
        }

        AppState.onDumpUpdated = { runOnUiThread { refreshDumpView() } }
        AppState.onServiceStatusChanged = { runOnUiThread { refreshServiceStatus() } }
    }

    override fun onResume() {
        super.onResume()
        refreshServiceStatus()
        refreshDumpView()
    }

    override fun onDestroy() {
        AppState.onDumpUpdated = null
        AppState.onServiceStatusChanged = null
        super.onDestroy()
    }

    private fun refreshServiceStatus() {
        val active = isAccessibilityServiceEnabled() || AppState.serviceRef?.get() != null
        if (active) {
            tvServiceStatus.text = "AKTIF"
            tvServiceStatus.setTextColor(ContextCompat.getColor(this, R.color.status_active))
        } else {
            tvServiceStatus.text = "BELUM AKTIF"
            tvServiceStatus.setTextColor(ContextCompat.getColor(this, R.color.status_inactive))
        }
    }

    private fun refreshDumpView() {
        val dump = AppState.getLastDump(this)
        if (dump.isEmpty()) {
            tvDumpMeta.text = "Belum ada dump. Buka aplikasi kerja lalu tekan tombol Tes di bubble."
            tvDumpPreview.text = "(kosong)"
        } else {
            tvDumpMeta.text = "Panjang dump: ${dump.length} karakter (maks pratinjau 2500 karakter; Salin/Bagikan mengambil teks penuh)."
            tvDumpPreview.text = if (dump.length > 2500) {
                dump.take(2500) + "\n\n... (terpotong di pratinjau)"
            } else {
                dump
            }
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expected = "$packageName/${QcHelperAccessibilityService::class.java.canonicalName}"
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            if (splitter.next().equals(expected, ignoreCase = true)) return true
        }
        return false
    }

    private fun runSampleSimulation() {
        val rawCards = listOf(
            listOf("Regular Sampling", "Open", "ID : 1001", "FFL R R174C", "Glad2glow Micellar Water 300ml", "WH Dry HV"),
            listOf("Overdue SKUs", "Open", "ID : 1002", "Zebra Beras Wangi 2 kg", "WH Dry Grain"),
            listOf("Complaints - High", "Open", "ID : 1003", "FFL P P005", "Rojolele Beras 5 kg", "WH Dry Grain"),
            listOf("Regular Sampling", "Open", "ID : 1004", "Apel Fuji 500 gr", "WH Fresh"),
            listOf("Regular Sampling", "Open", "ID : 1005", "FFL R R10", "Produk Rak R10", "WH Dry HV"),
            listOf("Regular Sampling", "Open", "ID : 1006", "FFL R R2", "Produk Rak R2", "WH Dry HV"),
            listOf("Overdue SKUs", "Open", "ID : 1007", "FFL H H005", "Tani Organic Beras Putih 1 Kg", "WH Dry Grain"),
            listOf("Regular Sampling", "Open", "ID : 1008", "FFL H H005", "Tani Organic Beras Merah 1 Kg", "WH Dry Grain")
        )

        val parsed = rawCards.mapIndexedNotNull { idx, lines -> ScreenParser.parseLinesToItem(lines, idx) }
        val sorted = RackSorter.sort(parsed)

        val sb = StringBuilder()
        sorted.forEachIndexed { idx, item ->
            val label = item.rackAfterFfl ?: "KOSONG"
            sb.appendLine("${idx + 1}. [$label] ${item.productName}")
        }
        tvSamplePreview.text = sb.toString().trimEnd()
    }
}
