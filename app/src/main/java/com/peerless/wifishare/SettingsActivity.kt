package com.peerless.wifishare

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import org.json.JSONArray

class SettingsActivity : AppCompatActivity() {

    private lateinit var tvCurrentFolder: TextView
    private lateinit var tvHistoryList: TextView

    private val folderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            val prefs = getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("receive_folder_uri", uri.toString()).apply()
            tvCurrentFolder.text = uri.path ?: uri.toString()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val prefs = getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)

        val switchAppLock = findViewById<Switch>(R.id.switchAppLock)
        val switchNightMode = findViewById<Switch>(R.id.switchNightMode)
        tvCurrentFolder = findViewById(R.id.tvCurrentFolder)
        tvHistoryList = findViewById(R.id.tvHistoryList)

        switchAppLock.isChecked = prefs.getBoolean("app_lock", false)
        switchNightMode.isChecked = prefs.getBoolean("night_mode", false)

        val savedFolder = prefs.getString("receive_folder_uri", null)
        tvCurrentFolder.text = savedFolder ?: "/storage/emulated/0/WifiShare Received"

        loadHistory()

        switchAppLock.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("app_lock", isChecked).apply()
        }

        switchNightMode.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("night_mode", isChecked).apply()
            AppCompatDelegate.setDefaultNightMode(
                if (isChecked) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            )
        }

        findViewById<Button>(R.id.btnChangeFolder).setOnClickListener {
            folderPicker.launch(null)
        }

        findViewById<Button>(R.id.btnClearHistory).setOnClickListener {
            prefs.edit().remove("history_json").remove("history").apply()
            loadHistory()
            Toast.makeText(this, "History Cleared", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        loadHistory()
    }

    private fun loadHistory() {
        val prefs = getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)
        val jsonStr = prefs.getString("history_json", "[]") ?: "[]"
        val sb = StringBuilder()
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                sb.append("${obj.optString("status")}: ${obj.optString("name")} (${obj.optString("time")})\n\n")
            }
        } catch (_: Exception) {}
        tvHistoryList.text = if (sb.isEmpty()) "No transfer history yet." else sb.toString().trim()
    }
}
