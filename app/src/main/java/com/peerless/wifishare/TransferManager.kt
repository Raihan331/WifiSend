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
    var status: String = "Pending",
    val isReceived: Boolean = false,
    val savedFolderPath: String? = null
)

data class IncomingBatchRequest(
    val fileCount: Int,
    val totalSizeBytes: Long,
    val fileNamesPreview: String
)

object TransferManager {
    const val UDP_PORT = 45678
    const val TCP_PORT = 45679
    const val MCAST_GRP = "239.255.255.250"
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

    private fun writeStringUtf8(dos: DataOutputStream, str: String) {
        val bytes = str.toByteArray(StandardCharsets.UTF_8)
        dos.writeInt(bytes.size)
        dos.write(bytes)
    }

    private fun readStringUtf8(dis: DataInputStream): String {
        val len = dis.readInt()
        if (len < 0 || len > 10_000_000) {
            throw IOException("Invalid string length: $len")
        }
        val bytes = ByteArray(len)
        dis.readFully(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun getAllBroadcastTargets(): List<InetAddress> {
        val targets = mutableSetOf<InetAddress>()
        for (ipStr in listOf(
            "255.255.255.255", MCAST_GRP,
            "192.168.43.1", "192.168.43.255",
            "192.168.137.1", "192.168.137.255",
            "192.168.1.255", "192.168.0.255"
        )) {
            try { targets.add(InetAddress.getByName(ipStr)) } catch (_: Exception) {}
        }

        try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { netIf ->
                if (netIf.isUp && !netIf.isLoopback) {
                    netIf.interfaceAddresses.forEach { addr ->
                        addr.broadcast?.let { targets.add(it) }
                        val host = addr.address?.hostAddress
                        if (host != null && host.contains(".")) {
                            val parts = host.split(".")
                            if (parts.size == 4) {
                                try {
                                    targets.add(InetAddress.getByName("${parts[0]}.${parts[1]}.${parts[2]}.255"))
                                } catch (_: Exception) {}
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return targets.toList()
    }

    private fun createDiscoverySocket(bindFixedPort: Boolean): DatagramSocket {
        val mcast = MulticastSocket(null).apply {
            reuseAddress = true
            broadcast = true
            try {
                bind(InetSocketAddress(if (bindFixedPort) UDP_PORT else 0))
            } catch (_: Exception) {
                bind(InetSocketAddress(0))
            }
            try {
                joinGroup(InetAddress.getByName(MCAST_GRP))
            } catch (_: Exception) {}
        }
        return mcast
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

                val udp = createDiscoverySocket(true)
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
                            if (!isPaired.value) {
                                peerIp = client.inetAddress.hostAddress
                                isPaired.value = true
                            }
                            handleIncomingBatchClient(appContext, client)
                        } catch (_: SocketException) {
                            break
                        } catch (_: Exception) {
                            if (!isActive) break
                        }
                    }
                }

                launch {
                    val beaconData = "BEACON:$code".toByteArray(StandardCharsets.UTF_8)
                    while (isActive && !udp.isClosed && !isPaired.value) {
                        for (target in getAllBroadcastTargets()) {
                            try {
                                udp.send(DatagramPacket(beaconData, beaconData.size, target, UDP_PORT))
                            } catch (_: Exception) {}
                        }
                        delay(900)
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
                            if (!isPaired.value) {
                                isPaired.value = true
                                connectionEvent.value = "Success"
                            }
                        }
                    } catch (_: SocketException) {
                        break
                    } catch (_: Exception) {
                        if (!isActive) break
                    }
                }
            } catch (_: Exception) {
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
                socket = createDiscoverySocket(true).apply {
                    soTimeout = 700
                }
                val message = "PAIR:$code".toByteArray(StandardCharsets.UTF_8)
                val deadline = System.currentTimeMillis() + 5000L
                var foundIp: String? = null

                while (isActive && System.currentTimeMillis() < deadline && foundIp == null) {
                    for (target in getAllBroadcastTargets()) {
                        try {
                            socket.send(DatagramPacket(message, message.size, target, UDP_PORT))
                        } catch (_: Exception) {}
                    }

                    try {
                        val recvBuf = ByteArray(1024)
                        val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
                        socket.receive(recvPacket)
                        val response = String(recvPacket.data, 0, recvPacket.length, StandardCharsets.UTF_8).trim()
                        if (response == "PAIRED_OK" || response == "BEACON:$code") {
                            foundIp = recvPacket.address.hostAddress
                            try {
                                socket.send(DatagramPacket(message, message.size, recvPacket.address, UDP_PORT))
                            } catch (_: Exception) {}
                        }
                    } catch (_: SocketTimeoutException) {
                    } catch (_: Exception) {
                        break
                    }
                }

                if (foundIp != null) {
                    peerIp = foundIp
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
                        status = "Pending",
                        isReceived = false
                    )
                )
            } catch (_: Exception) {}
        }
        fileList.value = current
    }

    private suspend fun establishOutgoingOrReverseSocket(targetIp: String): Socket {
        try {
            val direct = Socket()
            direct.connect(InetSocketAddress(targetIp, TCP_PORT), 3500)
            return direct
        } catch (_: Exception) {}

        val tempServer = ServerSocket().apply {
            reuseAddress = true
            soTimeout = 7000
            bind(InetSocketAddress(TCP_PORT))
        }
        try {
            val udp = DatagramSocket()
            val pullCmd = "PULL_TRANSFER:$currentCode".toByteArray(StandardCharsets.UTF_8)
            val dest = InetAddress.getByName(targetIp)
            repeat(3) {
                udp.send(DatagramPacket(pullCmd, pullCmd.size, dest, UDP_PORT))
                delay(200)
            }
            udp.close()
            return tempServer.accept()
        } finally {
            try { tempServer.close() } catch (_: Exception) {}
        }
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
                socket = establishOutgoingOrReverseSocket(targetIp)
                val dos = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                val dis = DataInputStream(BufferedInputStream(socket.getInputStream()))

                val totalSize = itemsToSend.sumOf { it.size }
                val previewNames = itemsToSend.take(3).joinToString(", ") { it.name } +
                        if (itemsToSend.size > 3) " +${itemsToSend.size - 3} more" else ""

                writeStringUtf8(dos, "BATCH_REQUEST")
                dos.writeInt(itemsToSend.size)
                dos.writeLong(totalSize)
                writeStringUtf8(dos, previewNames)
                dos.flush()

                for (i in itemsToSend.indices) {
                    updateItem(i, 0, "Waiting Approval")
                }

                val decision = readStringUtf8(dis)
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
                        val exactSize = resolveExactFileSize(appContext, fileUri, item.size)

                        writeStringUtf8(dos, item.name)
                        dos.writeLong(exactSize)
                        dos.flush()

                        val inputStream = appContext.contentResolver.openInputStream(fileUri)
                            ?: throw IOException("Cannot open file")

                        val buffer = ByteArray(65536)
                        var bytesSent = 0L
                        var read = 0

                        while (bytesSent < exactSize) {
                            if (!isActive || !isTransferring.value) {
                                throw CancellationException("Transfer cancelled")
                            }
                            read = inputStream.read(buffer)
                            if (read == -1) break
                            val toWrite = minOf(read.toLong(), exactSize - bytesSent).toInt()
                            dos.write(buffer, 0, toWrite)
                            bytesSent += toWrite
                            val pct = if (exactSize > 0) ((bytesSent * 99) / exactSize).toInt() else 99
                            updateItem(i, pct, "Transferring")
                        }

                        val zeroBuf = ByteArray(65536)
                        while (bytesSent < exactSize) {
                            val pad = minOf(zeroBuf.size.toLong(), exactSize - bytesSent).toInt()
                            dos.write(zeroBuf, 0, pad)
                            bytesSent += pad
                        }

                        dos.flush()
                        inputStream.close()

                        val ack = readStringUtf8(dis)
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

                val header = readStringUtf8(dis)
                if (header != "BATCH_REQUEST") {
                    socket.close()
                    return@withContext
                }

                val fileCount = dis.readInt()
                val totalSize = dis.readLong()
                val previewNames = readStringUtf8(dis)

                val deferred = CompletableDeferred<Boolean>()
                approvalDeferred = deferred
                incomingRequest.value = IncomingBatchRequest(fileCount, totalSize, previewNames)

                val accepted = deferred.await()
                if (!accepted) {
                    writeStringUtf8(dos, "DECLINED")
                    dos.flush()
                    socket.close()
                    return@withContext
                }

                archiveCompletedFromMainList()

                writeStringUtf8(dos, "ACCEPTED")
                dos.flush()
                isTransferring.value = true

                for (f in 0 until fileCount) {
                    val fileName = readStringUtf8(dis)
                    val fileSize = dis.readLong()

                    val list = fileList.value.toMutableList()
                    val index = list.size
                    list.add(
                        TransferItem(
                            id = System.nanoTime().toString(),
                            name = fileName,
                            size = fileSize,
                            uri = null,
                            progress = 0,
                            status = "Transferring",
                            isReceived = true
                        )
                    )
                    fileList.value = list

                    try {
                        val (outStream, savedFolder) = createOutputStreamForReceivedFile(context, fileName)
                        val buffer = ByteArray(65536)
                        var totalRead = 0L

                        while (totalRead < fileSize) {
                            val toRead = minOf(buffer.size.toLong(), fileSize - totalRead).toInt()
                            val read = dis.read(buffer, 0, toRead)
                            if (read == -1) break
                            outStream.write(buffer, 0, read)
                            totalRead += read
                            val pct = if (fileSize > 0) ((totalRead * 100) / fileSize).toInt() else 100
                            updateItem(index, pct, "Transferring", savedFolder)
                        }

                        outStream.flush()
                        outStream.close()

                        if (totalRead == fileSize) {
                            writeStringUtf8(dos, "FILE_OK")
                            dos.flush()
                            updateItem(index, 100, "Success", savedFolder)
                            saveHistoryRecord(context, "Received - Success", fileName)
                        } else {
                            writeStringUtf8(dos, "FILE_ERR")
                            dos.flush()
                            updateItem(index, 0, "Failed", savedFolder)
                            saveHistoryRecord(context, "Received - Failed", fileName)
                        }
                    } catch (_: Exception) {
                        try {
                            writeStringUtf8(dos, "FILE_ERR")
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

    private fun createOutputStreamForReceivedFile(context: Context, fileName: String): Pair<OutputStream, String> {
        val prefs = context.getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)
        val customUriStr = prefs.getString("receive_folder_uri", null)

        if (customUriStr != null) {
            try {
                val treeUri = Uri.parse(customUriStr)
                val pickedDir = DocumentFile.fromTreeUri(context, treeUri)
                if (pickedDir != null && pickedDir.canWrite()) {
                    val newFile = pickedDir.createFile("application/octet-stream", fileName)
                    if (newFile != null) {
                        return Pair(context.contentResolver.openOutputStream(newFile.uri)!!, customUriStr)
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
                return Pair(FileOutputStream(outFile), defaultDir.absolutePath)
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
                val dlFolder = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    DEFAULT_FOLDER_NAME
                ).absolutePath
                return Pair(context.contentResolver.openOutputStream(uri)!!, dlFolder)
            }
        }

        val fallbackDir = File(context.getExternalFilesDir(null), DEFAULT_FOLDER_NAME)
        if (!fallbackDir.exists()) fallbackDir.mkdirs()
        return Pair(FileOutputStream(File(fallbackDir, fileName)), fallbackDir.absolutePath)
    }

    private fun updateItem(index: Int, progress: Int, status: String, savedFolder: String? = null) {
        val current = fileList.value.toMutableList()
        if (index in current.indices) {
            val old = current[index]
            current[index] = old.copy(
                progress = progress,
                status = status,
                savedFolderPath = savedFolder ?: old.savedFolderPath
            )
            fileList.value = current
        }
    }

    private fun resolveExactFileSize(context: Context, uri: Uri, fallbackSize: Long): Long {
        if (fallbackSize > 0L) return fallbackSize
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                if (pfd.statSize > 0L) return pfd.statSize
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
