package com.peerless.wifishare

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.*
import android.os.*
import android.provider.Settings
import android.view.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.*
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import java.net.NetworkInterface
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    private lateinit var llNetworkError: LinearLayout
    private lateinit var llReceivePanel: LinearLayout
    private lateinit var llSendPanel: LinearLayout
    private lateinit var llTransferControls: LinearLayout
    private lateinit var tvPairingCode: TextView
    private lateinit var btnNewCode: Button
    private lateinit var etReceiverCode: EditText
    private lateinit var btnConnect: Button
    private lateinit var btnStartTransfer: Button
    private lateinit var adapter: FileAdapter

    private var currentMode = "NONE" // SEND or RECEIVE
    private var isAuthenticated = false

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            TransferManager.addFilesToSend(this, uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applySavedTheme()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        checkStorageAndPermissions()
        handleIncomingShareIntent(intent)

        llNetworkError = findViewById(R.id.llNetworkError)
        llReceivePanel = findViewById(R.id.llReceivePanel)
        llSendPanel = findViewById(R.id.llSendPanel)
        llTransferControls = findViewById(R.id.llTransferControls)
        tvPairingCode = findViewById(R.id.tvPairingCode)
        btnNewCode = findViewById(R.id.btnNewCode)
        etReceiverCode = findViewById(R.id.etReceiverCode)
        btnConnect = findViewById(R.id.btnConnect)
        btnStartTransfer = findViewById(R.id.btnStartTransfer)

        val rvFileList = findViewById<RecyclerView>(R.id.rvFileList)
        adapter = FileAdapter()
        rvFileList.layoutManager = LinearLayoutManager(this)
        rvFileList.adapter = adapter

        // Start Background Service so transfer continues if user exits app
        ContextCompat.startForegroundService(this, Intent(this, TransferService::class.java))

        // Main 3 Buttons
        findViewById<Button>(R.id.btnSend).setOnClickListener {
            currentMode = "SEND"
            refreshUIState()
        }

        findViewById<Button>(R.id.btnReceive).setOnClickListener {
            currentMode = "RECEIVE"
            refreshUIState()
            if (isWifiOrHotspotReady()) {
                generateAndStartReceiver()
            }
        }

        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        // Transparent Help Button
        findViewById<Button>(R.id.btnHelp).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("How to Connect Two Devices")
                .setMessage(
                    "1. Connect both phones to the same Wi-Fi network (with or without internet).\n\n" +
                    "OR\n\n" +
                    "2. Turn on Mobile Hotspot on one phone and connect the other phone to that Hotspot via Wi-Fi.\n\n" +
                    "Note: Bluetooth, Location, or Mobile Data are not required."
                )
                .setPositiveButton("OK", null)
                .show()
        }

        // New Code Button
        btnNewCode.setOnClickListener {
            generateAndStartReceiver()
        }

        // Connect Button
        btnConnect.setOnClickListener {
            val code = etReceiverCode.text.toString().trim()
            if (code.length != 6) {
                Toast.makeText(this, "Enter 6-digit code", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            TransferManager.connectToReceiver(code)
        }

        // Select Files Button
        findViewById<Button>(R.id.btnSelectFiles).setOnClickListener {
            filePickerLauncher.launch(arrayOf("*/*"))
        }

        // Start / Cancel Transferring Button
        btnStartTransfer.setOnClickListener {
            if (TransferManager.isTransferring.value) {
                TransferManager.cancelTransfer()
            } else {
                if (TransferManager.fileList.value.isEmpty()) {
                    filePickerLauncher.launch(arrayOf("*/*"))
                } else {
                    TransferManager.startSendingFiles(this)
                }
            }
        }

        observeStates()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_SEND -> {
                val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (uri != null) {
                    TransferManager.addFilesToSend(this, listOf(uri))
                    currentMode = "SEND"
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                if (!uris.isNullOrEmpty()) {
                    TransferManager.addFilesToSend(this, uris)
                    currentMode = "SEND"
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        checkAppLock()
        refreshUIState()
    }

    private fun observeStates() {
        lifecycleScope.launch {
            TransferManager.connectionEvent.collect { event ->
                if (event != null) {
                    Toast.makeText(this@MainActivity, event, Toast.LENGTH_SHORT).show()
                    TransferManager.connectionEvent.value = null
                }
            }
        }

        lifecycleScope.launch {
            TransferManager.isPaired.collect { paired ->
                if (paired) {
                    // Deactivate New code button after pairing
                    btnNewCode.isEnabled = false
                    btnNewCode.alpha = 0.5f

                    // Show Start Transferring controls for Sender
                    llTransferControls.visibility = View.VISIBLE
                } else {
                    btnNewCode.isEnabled = true
                    btnNewCode.alpha = 1.0f
                    llTransferControls.visibility = View.GONE
                }
            }
        }

        lifecycleScope.launch {
            TransferManager.isTransferring.collect { transferring ->
                btnStartTransfer.text = if (transferring) "Cancel Transferring" else "Start Transferring"
            }
        }

        lifecycleScope.launch {
            TransferManager.fileList.collect { items ->
                adapter.submitList(items)
            }
        }
    }

    private fun refreshUIState() {
        if (currentMode == "NONE") return
        val connected = isWifiOrHotspotReady()
        if (!connected) {
            llNetworkError.visibility = View.VISIBLE
            llReceivePanel.visibility = View.GONE
            llSendPanel.visibility = View.GONE
        } else {
            llNetworkError.visibility = View.GONE
            if (currentMode == "RECEIVE") {
                llReceivePanel.visibility = View.VISIBLE
                llSendPanel.visibility = View.GONE
            } else if (currentMode == "SEND") {
                llSendPanel.visibility = View.VISIBLE
                llReceivePanel.visibility = View.GONE
            }
        }
    }

    private fun generateAndStartReceiver() {
        val code = Random.nextInt(100000, 999999).toString()
        tvPairingCode.text = code
        TransferManager.startReceiver(this, code)
    }

    // Checks if connected to Wi-Fi OR acting as a Hotspot without requiring Location/Bluetooth
    private fun isWifiOrHotspotReady(): Boolean {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val name = intf.name.lowercase()
                if (name.contains("wlan") || name.contains("ap") || name.contains("swlan")) {
                    for (addr in intf.inetAddresses) {
                        if (!addr.isLoopbackAddress && addr.hostAddress?.contains(".") == true) {
                            return true
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return false
    }

    private fun checkStorageAndPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                    intent.data = Uri.parse("package:$packageName")
                    startActivity(intent)
                } catch (_: Exception) {}
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE), 10)
        }
    }

    private fun checkAppLock() {
        val prefs = getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)
        val lockEnabled = prefs.getBoolean("app_lock", false)
        if (lockEnabled && !isAuthenticated) {
            val executor = ContextCompat.getMainExecutor(this)
            val prompt = BiometricPrompt(this, executor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    isAuthenticated = true
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    finish()
                }
            })
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle("Wifi Share Locked")
                .setSubtitle("Authenticate with device lock to continue")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build()
            prompt.authenticate(info)
        }
    }

    private fun applySavedTheme() {
        val prefs = getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)
        val night = prefs.getBoolean("night_mode", false)
        AppCompatDelegate.setDefaultNightMode(
            if (night) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }

    class FileAdapter : RecyclerView.Adapter<FileAdapter.VH>() {
        private var list: List<TransferItem> = emptyList()

        fun submitList(newList: List<TransferItem>) {
            list = newList
            notifyDataSetChanged()
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvStatus: TextView = v.findViewById(R.id.tvFileStatus)
            val tvName: TextView = v.findViewById(R.id.tvFileName)
            val pb: ProgressBar = v.findViewById(R.id.progressBar)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_file, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = list[position]
            holder.tvName.text = item.name
            holder.pb.progress = item.progress
            holder.tvStatus.text = when (item.status) {
                "Pending" -> "Pending (0%)"
                "Transferring" -> "Transferring (${item.progress}%)"
                "Success" -> "Success (100%)"
                "Failed" -> "Failed (${item.progress}%)"
                else -> item.status
            }
        }

        override fun getItemCount(): Int = list.size
    }
}
