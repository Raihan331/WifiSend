package com.peerless.wifishare

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.*
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class TransferItem(
    val id: String,
    val name: String,
    val size: Long,
    val uri: Uri? = null,
    var progress: Int = 0,
    var status: String = "Pending"
)

data class IncomingBatchRequest(
    val fileCount: Int,
    val totalSizeBytes: Long,
    val fileNamesPreview: String
)

object TransferManager {
    const val UDP_PORT = 45678
    const val TCP_PORT = 45679
    const val DEFAULT_FOLDER_NAME = "WifiSend Received"

    val fileList = MutableStateFlow<List<TransferItem>>(emptyList())
    val isPaired = MutableStateFlow(false)
    val isTransferring = MutableStateFlow(false)
    val connectionEvent = MutableStateFlow<String?>(null)
    val incomingRequest = MutableStateFlow<IncomingBatchRequest?>(null)

    private var approvalDeferred: CompletableDeferred<Boolean>? = null

    var peerIp: String? = null
    var currentCode: String = ""
    var isReceiverMode = false

    private var serverSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var activeJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Standard UTF-8 String helpers (100% compatible with Bangla, Emoji & Python)
    private fun DataOutputStream.writeStringUtf8(str: String) {
        val bytes = str.toByteArray(StandardCharsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readStringUtf8(): String {
        val len = readInt()
        if (len < 0 || len > 10_000_000) throw IOException("Invalid string length: $len")
        val bytes = ByteArray(len)
        readFully(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }

    fun resetForModeSwitch() {
        stopAll()
        peerIp = null
        currentCode = ""
        isPaired.value = false
        incomingRequest.value = null
        archiveCompletedFromMainList()
    }

    fun startReceiver(context: Context, code: String) {
        val appContext = context.applicationContext
        stopAll()
        isReceiverMode = true
        currentCode = code
        isPaired.value = false
        peerIp = null

        activeJob = scope.launch {
            try {
                delay(150)

                val udp = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(UDP_PORT))
                }
                udpSocket = udp

                val tcp = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(TCP_PORT))
                }
                serverSocket = tcp

                launch {
                    while (isActive && !tcp.isClosed) {
                        try {
                            val client = tcp.accept()
                            handleIncomingBatchClient(appContext, client)
                        } catch (_: SocketException) {
                            break
                        } catch (_: Exception) {
                            if (!isActive) break
                        }
                    }
                }

                val buffer = ByteArray(1024)
                while (isActive && !udp.isClosed) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        udp.receive(packet)
                        val msg = String(packet.data, 0, packet.length, StandardCharsets.UTF_8).trim()
                        if (msg == "PAIR:$currentCode") {
                            peerIp = packet.address.hostAddress
                            val reply = "PAIRED_OK".toByteArray(StandardCharsets.UTF_8)
                            val replyPacket = DatagramPacket(reply, reply.size, packet.address, packet.port)
                            udp.send(replyPacket)
                            isPaired.value = true
                            connectionEvent.value = "Success"
                        }
                    } catch (_: SocketException) {
                        break
                    } catch (_: Exception) {
                        if (!isActive) break
                    }
                }
            } catch (e: Exception) {
                if (isActive) {
                    connectionEvent.value = "Receiver port busy, tap New code"
                }
            }
        }
    }

    fun connectToReceiver(code: String) {
        stopAll()
        isReceiverMode = false
        currentCode = code
        isPaired.value = false
        peerIp = null

        activeJob = scope.launch {
            var socket: DatagramSocket? = null
            try {
                delay(100)
                socket = DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 3500
                }
                val message = "PAIR:$code".toByteArray(StandardCharsets.UTF_8)

                val targets = mutableListOf(
                    InetAddress.getByName("255.255.255.255"),
                    InetAddress.getByName("192.168.43.1"),
                    InetAddress.getByName("192.168.137.1")
                )

                try {
                    NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { netIf ->
                        netIf.interfaceAddresses.forEach { addr ->
                            addr.broadcast?.let { targets.add(it) }
                        }
                    }
                } catch (_: Exception) {}

                for (target in targets.distinct()) {
                    try {
                        socket.send(DatagramPacket(message, message.size, target, UDP_PORT))
                    } catch (_: Exception) {}
                }

                val recvBuf = ByteArray(1024)
                val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
                socket.receive(recvPacket)
                val response = String(recvPacket.data, 0, recvPacket.length, StandardCharsets.UTF_8).trim()

                if (response == "PAIRED_OK") {
                    peerIp = recvPacket.address.hostAddress
                    isPaired.value = true
                    connectionEvent.value = "Success"
                } else {
                    connectionEvent.value = "Failed"
                }
            } catch (_: Exception) {
                if (isActive) connectionEvent.value = "Failed"
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }
        }
    }

    fun archiveCompletedFromMainList() {
        val remaining = fileList.value.filter { it.status == "Pending" || it.status == "Transferring" }
        fileList.value = remaining
    }

    fun addFilesToSend(context: Context, uris: List<Uri>) {
        val appContext = context.applicationContext
        archiveCompletedFromMainList()

        val current = fileList.value.toMutableList()
        for (uri in uris) {
            try {
                val info = getFileNameAndSize(appContext, uri)
                current.add(
                    TransferItem(
                        id = System.nanoTime().toString(),
                        name = info.first,
                        size = info.second,
                        uri = uri,
                        progress = 0,
                        status = "Pending"
                    )
                )
            } catch (_: Exception) {}
        }
        fileList.value = current
    }

    fun startSendingFiles(context: Context) {
        val appContext = context.applicationContext
        val targetIp = peerIp ?: return
        val itemsToSend = fileList.value.filter { it.status != "Success" }.toMutableList()
        if (itemsToSend.isEmpty()) return

        fileList.value = itemsToSend
        isTransferring.value = true

        activeJob = scope.launch {
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.connect(InetSocketAddress(targetIp, TCP_PORT), 6000)
                val dos = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                val dis = DataInputStream(BufferedInputStream(socket.getInputStream()))

                val totalSize = itemsToSend.sumOf { it.size }
                val previewNames = itemsToSend.take(3).joinToString(", ") { it.name } +
                        if (itemsToSend.size > 3) " +${itemsToSend.size - 3} more" else ""

                dos.writeStringUtf8("BATCH_REQUEST")
                dos.writeInt(itemsToSend.size)
                dos.writeLong(totalSize)
                dos.writeStringUtf8(previewNames)
                dos.flush()

                for (i in itemsToSend.indices) {
                    updateItem(i, 0, "Waiting Approval")
                }

                val decision = dis.readStringUtf8()
                if (decision != "ACCEPTED") {
                    for (i in itemsToSend.indices) {
                        updateItem(i, 0, "Failed")
                        saveHistoryRecord(appContext, "Sent - Declined", itemsToSend[i].name)
                    }
                    connectionEvent.value = "Receiver declined transfer"
                    isTransferring.value = false
                    socket.close()
                    return@launch
                }

                for (i in itemsToSend.indices) {
                    if (!isActive || !isTransferring.value) break
                    val item = itemsToSend[i]
                    updateItem(i, 0, "Transferring")

                    try {
                        val fileUri = item.uri ?: throw IOException("Invalid file URI")
                        // Re-verify exact file size from descriptor before streaming
                        val exactSize = resolveExactFileSize(appContext, fileUri, item.size)

                        dos.writeStringUtf8(item.name)
                        dos.writeLong(exactSize)
                        dos.flush()

                        val inputStream = appContext.contentResolver.openInputStream(fileUri)
                            ?: throw IOException("Cannot open file")

                        val buffer = ByteArray(65536)
                        var bytesSent = 0L
                        var read: Int

                        while (bytesSent < exactSize && inputStream.read(buffer).also { read = it } != -1) {
                            if (!isActive || !isTransferring.value) {
                                throw CancellationException("Transfer cancelled")
                            }
                            val toWrite = minOf(read.toLong(), exactSize - bytesSent).toInt()
                            dos.write(buffer, 0, toWrite)
                            bytesSent += toWrite
                            val pct = if (exactSize > 0) ((bytesSent * 99) / exactSize).toInt() else 99
                            updateItem(i, pct, "Transferring")
                        }

                        // Pad remaining bytes if provider reported slightly larger size
                        while (bytesSent < exactSize) {
                            val pad = minOf(buffer.size.toLong(), exactSize - bytesSent).toInt()
                            buffer.fill(0, 0, pad)
                            dos.write(buffer, 0, pad)
                            bytesSent += pad
                        }

                        dos.flush()
                        inputStream.close()

                        // Wait for Receiver acknowledgment before marking 100% Success
                        val ack = dis.readStringUtf8()
                        if (ack == "FILE_OK") {
                            updateItem(i, 100, "Success")
                            saveHistoryRecord(appContext, "Sent - Success", item.name)
                        } else {
                            updateItem(i, item.progress, "Failed")
                            saveHistoryRecord(appContext, "Sent - Failed", item.name)
                        }
                    } catch (e: Exception) {
                        updateItem(i, item.progress, "Failed")
                        saveHistoryRecord(appContext, "Sent - Failed", item.name)
                        throw e
                    }
                }
            } catch (_: Exception) {
                if (isActive) connectionEvent.value = "Transfer Stopped / Failed"
            } finally {
                try { socket?.close() } catch (_: Exception) {}
                isTransferring.value = false
            }
        }
    }

    fun respondToIncomingRequest(accept: Boolean) {
        try {
            approvalDeferred?.complete(accept)
        } catch (_: Exception) {}
        incomingRequest.value = null
    }

    fun cancelTransfer() {
        isTransferring.value = false
        try { activeJob?.cancel() } catch (_: Exception) {}
    }

    private suspend fun handleIncomingBatchClient(context: Context, socket: Socket) {
        withContext(Dispatchers.IO) {
            try {
                val dis = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val dos = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))

                val header = dis.readStringUtf8()
                if (header != "BATCH_REQUEST") {
                    socket.close()
                    return@withContext
                }

                val fileCount = dis.readInt()
                val totalSize = dis.readLong()
                val previewNames = dis.readStringUtf8()

                val deferred = CompletableDeferred<Boolean>()
                approvalDeferred = deferred
                incomingRequest.value = IncomingBatchRequest(fileCount, totalSize, previewNames)

                val accepted = deferred.await()
                if (!accepted) {
                    dos.writeStringUtf8("DECLINED")
                    dos.flush()
                    socket.close()
                    return@withContext
                }

                archiveCompletedFromMainList()

                dos.writeStringUtf8("ACCEPTED")
                dos.flush()
                isTransferring.value = true

                for (f in 0 until fileCount) {
                    val fileName = dis.readStringUtf8()
                    val fileSize = dis.readLong()

                    val list = fileList.value.toMutableList()
                    val index = list.size
                    list.add(TransferItem(System.nanoTime().toString(), fileName, fileSize, null, 0, "Transferring"))
                    fileList.value = list

                    try {
                        val outStream = createOutputStreamForReceivedFile(context, fileName)
                        val buffer = ByteArray(65536)
                        var totalRead = 0L

                        while (totalRead < fileSize) {
                            val toRead = minOf(buffer.size.toLong(), fileSize - totalRead).toInt()
                            val read = dis.read(buffer, 0, toRead)
                            if (read == -1) break
                            outStream.write(buffer, 0, read)
                            totalRead += read
                            val pct = if (fileSize > 0) ((totalRead * 100) / fileSize).toInt() else 100
                            updateItem(index, pct, "Transferring")
                        }

                        outStream.flush()
                        outStream.close()

                        if (totalRead == fileSize) {
                            dos.writeStringUtf8("FILE_OK")
                            dos.flush()
                            updateItem(index, 100, "Success")
                            saveHistoryRecord(context, "Received - Success", fileName)
                        } else {
                            dos.writeStringUtf8("FILE_ERR")
                            dos.flush()
                            updateItem(index, 0, "Failed")
                            saveHistoryRecord(context, "Received - Failed", fileName)
                        }
                    } catch (_: Exception) {
                        try {
                            dos.writeStringUtf8("FILE_ERR")
                            dos.flush()
                        } catch (_: Exception) {}
                        updateItem(index, 0, "Failed")
                        saveHistoryRecord(context, "Received - Failed", fileName)
                        break
                    }
                }
            } catch (_: Exception) {
            } finally {
                isTransferring.value = false
                try { socket.close() } catch (_: Exception) {}
            }
        }
    }

    private fun createOutputStreamForReceivedFile(context: Context, fileName: String): OutputStream {
        val prefs = context.getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)
        val customUriStr = prefs.getString("receive_folder_uri", null)

        if (customUriStr != null) {
            try {
                val treeUri = Uri.parse(customUriStr)
                val pickedDir = DocumentFile.fromTreeUri(context, treeUri)
                if (pickedDir != null && pickedDir.canWrite()) {
                    val newFile = pickedDir.createFile("application/octet-stream", fileName)
                    if (newFile != null) {
                        return context.contentResolver.openOutputStream(newFile.uri)!!
                    }
                }
            } catch (_: Exception) {}
        }

        try {
            val defaultDir = File(Environment.getExternalStorageDirectory(), DEFAULT_FOLDER_NAME)
            if (!defaultDir.exists()) defaultDir.mkdirs()
            if (defaultDir.exists() && defaultDir.canWrite()) {
                var outFile = File(defaultDir, fileName)
                var counter = 1
                while (outFile.exists()) {
                    outFile = File(defaultDir, "($counter)_$fileName")
                    counter++
                }
                return FileOutputStream(outFile)
            }
        } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + DEFAULT_FOLDER_NAME)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                return context.contentResolver.openOutputStream(uri)!!
            }
        }

        val fallbackDir = File(context.getExternalFilesDir(null), DEFAULT_FOLDER_NAME)
        if (!fallbackDir.exists()) fallbackDir.mkdirs()
        return FileOutputStream(File(fallbackDir, fileName))
    }

    private fun updateItem(index: Int, progress: Int, status: String) {
        val current = fileList.value.toMutableList()
        if (index in current.indices) {
            current[index] = current[index].copy(progress = progress, status = status)
            fileList.value = current
        }
    }

    private fun resolveExactFileSize(context: Context, uri: Uri, fallbackSize: Long): Long {
        if (fallbackSize > 0L) return fallbackSize
        try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0L) return afd.length
            }
        } catch (_: Exception) {}
        try {
            context.contentResolver.openInputStream(uri)?.use { ins ->
                var count = 0L
                val buf = ByteArray(65536)
                var r: Int
                while (ins.read(buf).also { r = it } != -1) {
                    count += r
                }
                return count
            }
        } catch (_: Exception) {}
        return 0L
    }

    private fun getFileNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        var name = "file_${System.currentTimeMillis()}"
        var size = 0L
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst()) {
                    if (nameIdx != -1) name = cursor.getString(nameIdx) ?: name
                    if (sizeIdx != -1) size = cursor.getLong(sizeIdx)
                }
            }
        } catch (_: Exception) {}
        if (size <= 0L) {
            size = resolveExactFileSize(context, uri, 0L)
        }
        return Pair(name, size)
    }

    fun saveHistoryRecord(context: Context, status: String, fileName: String) {
        try {
            val prefs = context.getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)
            val existing = prefs.getString("history_json", "[]") ?: "[]"
            val arr = try { JSONArray(existing) } catch (_: Exception) { JSONArray() }

            val timeStr = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault()).format(Date())
            val obj = JSONObject().apply {
                put("id", System.nanoTime().toString())
                put("status", status)
                put("name", fileName)
                put("time", timeStr)
            }

            val newArr = JSONArray()
            newArr.put(obj)
            for (i in 0 until arr.length()) {
                newArr.put(arr.getJSONObject(i))
            }
            prefs.edit().putString("history_json", newArr.toString()).apply()
        } catch (_: Exception) {}
    }

    fun stopAll() {
        try { activeJob?.cancel() } catch (_: Exception) {}
        try { approvalDeferred?.cancel() } catch (_: Exception) {}
        approvalDeferred = null
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { udpSocket?.close() } catch (_: Exception) {}
        udpSocket = null
        isTransferring.value = false
    }
}
