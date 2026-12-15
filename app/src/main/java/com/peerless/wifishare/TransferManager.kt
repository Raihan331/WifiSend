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
import java.io.*
import java.net.*

data class TransferItem(
    val id: String,
    val name: String,
    val size: Long,
    val uri: Uri? = null,
    var progress: Int = 0,
    var status: String = "Pending" // Pending, Transferring, Success, Failed
)

object TransferManager {
    const val UDP_PORT = 45678
    const val TCP_PORT = 45679

    val fileList = MutableStateFlow<List<TransferItem>>(emptyList())
    val isPaired = MutableStateFlow(false)
    val isTransferring = MutableStateFlow(false)
    val connectionEvent = MutableStateFlow<String?>(null) // "Success" or "Failed"

    var peerIp: String? = null
    var currentCode: String = ""
    var isReceiverMode = false

    private var serverSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var activeJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun startReceiver(context: Context, code: String) {
        stopAll()
        isReceiverMode = true
        currentCode = code
        isPaired.value = false

        activeJob = scope.launch {
            try {
                udpSocket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(UDP_PORT))
                }
                serverSocket = ServerSocket(TCP_PORT)

                launch {
                    while (isActive) {
                        val client = serverSocket?.accept() ?: break
                        handleIncomingClient(context, client)
                    }
                }

                val buffer = ByteArray(1024)
                while (isActive) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    udpSocket?.receive(packet)
                    val msg = String(packet.data, 0, packet.length).trim()
                    if (msg == "PAIR:$currentCode") {
                        peerIp = packet.address.hostAddress
                        val reply = "PAIRED_OK".toByteArray()
                        val replyPacket = DatagramPacket(reply, reply.size, packet.address, packet.port)
                        udpSocket?.send(replyPacket)
                        isPaired.value = true
                        connectionEvent.value = "Success"
                    }
                }
            } catch (e: Exception) {
                if (isActive) connectionEvent.value = "Failed"
            }
        }
    }

    fun connectToReceiver(code: String) {
        stopAll()
        isReceiverMode = false
        currentCode = code
        isPaired.value = false

        activeJob = scope.launch {
            try {
                val socket = DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 3500
                }
                val message = "PAIR:$code".toByteArray()

                val targets = mutableListOf(
                    InetAddress.getByName("255.255.255.255"),
                    InetAddress.getByName("192.168.43.1"),
                    InetAddress.getByName("192.168.137.1")
                )

                NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { netIf ->
                    netIf.interfaceAddresses.forEach { addr ->
                        addr.broadcast?.let { targets.add(it) }
                    }
                }

                for (target in targets.distinct()) {
                    try {
                        socket.send(DatagramPacket(message, message.size, target, UDP_PORT))
                    } catch (_: Exception) {}
                }

                val recvBuf = ByteArray(1024)
                val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
                socket.receive(recvPacket)
                val response = String(recvPacket.data, 0, recvPacket.length).trim()
                socket.close()

                if (response == "PAIRED_OK") {
                    peerIp = recvPacket.address.hostAddress
                    isPaired.value = true
                    connectionEvent.value = "Success"
                } else {
                    connectionEvent.value = "Failed"
                }
            } catch (e: Exception) {
                connectionEvent.value = "Failed"
            }
        }
    }

    fun addFilesToSend(context: Context, uris: List<Uri>) {
        val current = fileList.value.toMutableList()
        for (uri in uris) {
            val info = getFileNameAndSize(context, uri)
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
        }
        fileList.value = current
    }

    fun startSendingFiles(context: Context) {
        val targetIp = peerIp ?: return
        if (fileList.value.isEmpty()) return
        isTransferring.value = true

        activeJob = scope.launch {
            val items = fileList.value.toMutableList()
            for (i in items.indices) {
                if (!isActive || !isTransferring.value) break
                val item = items[i]
                if (item.status == "Success") continue

                updateItem(i, 0, "Transferring")
                try {
                    val socket = Socket()
                    socket.connect(InetSocketAddress(targetIp, TCP_PORT), 5000)
                    val dos = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))

                    dos.writeUTF(item.name)
                    dos.writeLong(item.size)

                    val inputStream = context.contentResolver.openInputStream(item.uri!!)
                        ?: throw IOException("Cannot open file")

                    val buffer = ByteArray(65536)
                    var bytesSent = 0L
                    var read: Int

                    while (inputStream.read(buffer).also { read = it } != -1) {
                        if (!isActive || !isTransferring.value) {
                            throw CancellationException("Transfer cancelled")
                        }
                        dos.write(buffer, 0, read)
                        bytesSent += read
                        val pct = if (item.size > 0) ((bytesSent * 100) / item.size).toInt() else 100
                        updateItem(i, pct, "Transferring")
                    }

                    dos.flush()
                    inputStream.close()
                    socket.close()

                    updateItem(i, 100, "Success")
                    saveHistory(context, "Sent: ${item.name} - Success")
                } catch (e: Exception) {
                    updateItem(i, item.progress, "Failed")
                    saveHistory(context, "Sent: ${item.name} - Failed")
                }
            }
            isTransferring.value = false
        }
    }

    fun cancelTransfer() {
        isTransferring.value = false
        activeJob?.cancel()
    }

    private suspend fun handleIncomingClient(context: Context, socket: Socket) {
        withContext(Dispatchers.IO) {
            val dis = DataInputStream(BufferedInputStream(socket.getInputStream()))
            var fileName = "unknown_file"
            var index = -1
            try {
                fileName = dis.readUTF()
                val fileSize = dis.readLong()

                val list = fileList.value.toMutableList()
                index = list.size
                list.add(TransferItem(System.nanoTime().toString(), fileName, fileSize, null, 0, "Transferring"))
                fileList.value = list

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
                socket.close()

                if (totalRead == fileSize) {
                    updateItem(index, 100, "Success")
                    saveHistory(context, "Received: $fileName - Success")
                } else {
                    updateItem(index, 0, "Failed")
                    saveHistory(context, "Received: $fileName - Failed")
                }
            } catch (e: Exception) {
                if (index >= 0) updateItem(index, 0, "Failed")
                saveHistory(context, "Received: $fileName - Failed")
            }
        }
    }

    private fun createOutputStreamForReceivedFile(context: Context, fileName: String): OutputStream {
        val prefs = context.getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)
        val customUriStr = prefs.getString("receive_folder_uri", null)

        // 1. User selected custom folder from Settings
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

        // 2. Try /storage/emulated/0/Wifi Send directly (Works on Android 9 & below, or if permitted)
        try {
            val defaultDir = File(Environment.getExternalStorageDirectory(), "Wifi Send")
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

        // 3. Permissionless MediaStore save to Downloads/Wifi Send on Android 10+ (No All Files Access needed)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Wifi Send")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                return context.contentResolver.openOutputStream(uri)!!
            }
        }

        // 4. Final fallback to app-specific external directory
        val fallbackDir = File(context.getExternalFilesDir(null), "Wifi Send")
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

    private fun getFileNameAndSize(context: Context, uri: Uri): Pair<String, Long> {
        var name = "file_${System.currentTimeMillis()}"
        var size = 0L
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst()) {
                if (nameIdx != -1) name = cursor.getString(nameIdx)
                if (sizeIdx != -1) size = cursor.getLong(sizeIdx)
            }
        }
        return Pair(name, size)
    }

    private fun saveHistory(context: Context, entry: String) {
        val prefs = context.getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)
        val old = prefs.getString("history", "") ?: ""
        val updated = if (old.isEmpty()) entry else "$entry\n$old"
        prefs.edit().putString("history", updated).apply()
    }

    fun stopAll() {
        activeJob?.cancel()
        try { serverSocket?.close() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
        isTransferring.value = false
    }
}
