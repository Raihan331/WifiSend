package com.peerless.wifishare

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import java.io.File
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

    private var currentMode = "NONE"
    private var isAuthenticated = false
    private var approvalDialog: AlertDialog? = null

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
        adapter = FileAdapter { item ->
            openReceivedFolderLocation(item)
        }
        rvFileList.layoutManager = LinearLayoutManager(this)
        rvFileList.adapter = adapter

        try {
            ContextCompat.startForegroundService(this, Intent(this, TransferService::class.java))
        } catch (_: Exception) {}

        findViewById<Button>(R.id.btnSend).setOnClickListener {
            if (currentMode != "SEND") {
                safeDismissDialog()
                TransferManager.resetForModeSwitch()
                etReceiverCode.setText("")
            }
            currentMode = "SEND"
            refreshUIState()
        }

        findViewById<Button>(R.id.btnReceive).setOnClickListener {
            if (currentMode != "RECEIVE") {
                safeDismissDialog()
                TransferManager.resetForModeSwitch()
            }
            currentMode = "RECEIVE"
            refreshUIState()
            if (isWifiOrHotspotReady()) {
                generateAndStartReceiver()
            }
        }

        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        findViewById<Button>(R.id.btnTransferHistory).setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }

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

        btnNewCode.setOnClickListener {
            if (isWifiOrHotspotReady()) {
                generateAndStartReceiver()
            } else {
                refreshUIState()
            }
        }

        btnConnect.setOnClickListener {
            val code = etReceiverCode.text.toString().trim()
            if (code.length != 6) {
                Toast.makeText(this, "Enter 6-digit code", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            TransferManager.connectToReceiver(code)
        }

        findViewById<Button>(R.id.btnSelectFiles).setOnClickListener {
            filePickerLauncher.launch(arrayOf("*/*"))
        }

        btnStartTransfer.setOnClickListener {
            if (TransferManager.isTransferring.value) {
                TransferManager.cancelTransfer()
            } else {
                val hasPending = TransferManager.fileList.value.any { it.status != "Success" }
                if (!hasPending) {
                    filePickerLauncher.launch(arrayOf("*/*"))
                } else {
                    TransferManager.startSendingFiles(this)
                }
            }
        }

        observeStates()
    }

    private fun openReceivedFolderLocation(item: TransferItem) {
        val savedPath = item.savedFolderPath
        // 1. If user picked a custom folder via SAF (content:// URI)
        if (savedPath != null && savedPath.startsWith("content://")) {
            try {
                val treeUri = Uri.parse(savedPath)
                val docId = DocumentsContract.getTreeDocumentId(treeUri)
                val dirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(dirUri, DocumentsContract.Document.MIME_TYPE_DIR)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(intent)
                return
            } catch (_: Exception) {}
        }

        // 2. Determine folder path in Internal Storage
        val targetDir = if (!savedPath.isNullOrEmpty() && !savedPath.startsWith("content://")) {
            File(savedPath)
        } else {
            val rootDir = File(Environment.getExternalStorageDirectory(), TransferManager.DEFAULT_FOLDER_NAME)
            if (rootDir.exists()) rootDir else File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                TransferManager.DEFAULT_FOLDER_NAME
            )
        }
        if (!targetDir.exists()) targetDir.mkdirs()

        // 3. Open in Android File Manager directly to that folder
        try {
            val relPath = targetDir.absolutePath
                .removePrefix(Environment.getExternalStorageDirectory().absolutePath)
                .trimStart('/')
            val encodedPath = Uri.encode(relPath)
            val docUri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3A$encodedPath")
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                val fallbackIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    setDataAndType(Uri.parse(targetDir.absolutePath), "*/*")
                }
                startActivity(Intent.createChooser(fallbackIntent, "Open Folder: ${targetDir.name}"))
            } catch (_: Exception) {
                Toast.makeText(this, "Saved in: ${targetDir.absolutePath}", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (uri != null) {
                    TransferManager.addFilesToSend(this, listOf(uri))
                    currentMode = "SEND"
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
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

    override fun onDestroy() {
        safeDismissDialog()
        super.onDestroy()
    }

    private fun safeDismissDialog() {
        try {
            if (approvalDialog?.isShowing == true) {
                approvalDialog?.dismiss()
            }
        } catch (_: Exception) {}
        approvalDialog = null
    }

    private fun observeStates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    TransferManager.connectionEvent.collect { event ->
                        if (event != null) {
                            Toast.makeText(this@MainActivity, event, Toast.LENGTH_SHORT).show()
                            TransferManager.connectionEvent.value = null
                        }
                    }
                }

                launch {
                    TransferManager.isPaired.collect { paired ->
                        if (paired) {
                            btnNewCode.isEnabled = false
                            btnNewCode.alpha = 0.5f
                            llTransferControls.visibility = View.VISIBLE
                        } else {
                            btnNewCode.isEnabled = true
                            btnNewCode.alpha = 1.0f
                            llTransferControls.visibility = View.GONE
                        }
                    }
                }

                launch {
                    TransferManager.isTransferring.collect { transferring ->
                        btnStartTransfer.text = if (transferring) "Cancel Transferring" else "Start Transferring"
                    }
                }

                launch {
                    TransferManager.fileList.collect { items ->
                        adapter.submitList(items.toList())
                    }
                }

                launch {
                    TransferManager.incomingRequest.collect { req ->
                        if (req != null && !isFinishing && !isDestroyed) {
                            safeDismissDialog()
                            val formattedSize = Formatter.formatShortFileSize(this@MainActivity, req.totalSizeBytes)
                            approvalDialog = AlertDialog.Builder(this@MainActivity)
                                .setTitle("Incoming File Request")
                                .setMessage(
                                    "Sender wants to send ${req.fileCount} file(s) ($formattedSize):\n\n" +
                                    "${req.fileNamesPreview}\n\n" +
                                    "Do you want to accept?"
                                )
                                .setCancelable(false)
                                .setPositiveButton("Accept") { _, _ ->
                                    TransferManager.respondToIncomingRequest(true)
                                }
                                .setNegativeButton("Decline") { _, _ ->
                                    TransferManager.respondToIncomingRequest(false)
                                }
                                .show()
                        } else if (req == null) {
                            safeDismissDialog()
                        }
                    }
                }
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
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            requestPermissions(
                arrayOf(
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                ), 10
            )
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
                .setTitle("WifiSend Locked")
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

    class FileAdapter(
        private val onOpenClick: (TransferItem) -> Unit
    ) : RecyclerView.Adapter<FileAdapter.VH>() {
        private var list: List<TransferItem> = emptyList()

        fun submitList(newList: List<TransferItem>) {
            list = newList
            notifyDataSetChanged()
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvStatus: TextView = v.findViewById(R.id.tvFileStatus)
            val btnOpen: Button = v.findViewById(R.id.btnOpenLocation)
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
                "Waiting Approval" -> "Waiting for Receiver Approval..."
                "Transferring" -> "Transferring (${item.progress}%)"
                "Success" -> "Success (100%)"
                "Failed" -> "Failed (${item.progress}%)"
                else -> item.status
            }

            if (item.isReceived && item.status == "Success") {
                holder.btnOpen.visibility = View.VISIBLE
                holder.btnOpen.setOnClickListener { onOpenClick(item) }
            } else {
                holder.btnOpen.visibility = View.GONE
                holder.btnOpen.setOnClickListener(null)
            }
        }

        override fun getItemCount(): Int = list.size
    }
}
