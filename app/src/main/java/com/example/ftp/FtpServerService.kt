package com.example.ftp

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.util.Log
import java.io.*
import java.net.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class FtpServerService : Service() {

    companion object {
        const val ACTION_LOG = "com.example.ftp.ACTION_LOG"
        const val EXTRA_LOG_MSG = "extra_log_msg"
        const val ACTION_STOP_SERVER = "com.example.ftp.ACTION_STOP_SERVER"
        const val FTP_PORT = 2121
        const val USERNAME = "ftpuser"
        const val PASSWORD = "1234"

        var isRunning = false
            private set
    }

    private var serverSocket: ServerSocket? = null
    private val isActive = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private lateinit var notificationHelper: NotificationHelper

    override fun onCreate() {
        super.onCreate()
        notificationHelper = NotificationHelper(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP_SERVER || action == "STOP_SERVER") {
            stopFtpServer()
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundServiceWithNotification()
        // 백그라운드 스레드에서 서버 시작 (메인 스레드 차단 방지)
        executor.execute { startFtpServer() }
        return START_STICKY
    }

    private fun startForegroundServiceWithNotification() {
        val notification = notificationHelper.createNotification("FTP Server is starting...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NotificationHelper.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NotificationHelper.NOTIFICATION_ID, notification)
        }
    }

    private fun broadcastLog(message: String) {
        val intent = Intent(ACTION_LOG)
        intent.putExtra(EXTRA_LOG_MSG, message)
        intent.setPackage(packageName)
        sendBroadcast(intent)
        Log.d("FtpServerService", message)
    }

    private fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList() ?: return "0.0.0.0"
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses.toList()) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress ?: continue
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("FtpServerService", "Error getting IP", e)
        }
        return "0.0.0.0"
    }

    private fun startFtpServer() {
        if (isActive.getAndSet(true)) return
        isRunning = true

        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(FTP_PORT))
            serverSocket = ss

            val localIp = getLocalIpAddress()
            broadcastLog("SERVER READY  ftp://$localIp:$FTP_PORT")
            broadcastLog("ID: $USERNAME  PW: $PASSWORD")

            while (isActive.get()) {
                val clientSocket = try {
                    ss.accept()
                } catch (e: SocketException) {
                    if (isActive.get()) broadcastLog("Accept error: ${e.message}")
                    break
                }
                broadcastLog("Client connected: ${clientSocket.inetAddress.hostAddress}")
                executor.execute { handleClient(clientSocket, localIp) }
            }
        } catch (e: Exception) {
            broadcastLog("ERROR: ${e.message}")
            Log.e("FtpServerService", "Server error", e)
        } finally {
            isActive.set(false)
            isRunning = false
        }
    }

    private fun handleClient(socket: Socket, serverIp: String) {
        val clientAddr = socket.inetAddress.hostAddress ?: "unknown"
        var passiveServerSocket: ServerSocket? = null

        try {
            socket.soTimeout = 300_000 // 5분 타임아웃
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val writer = PrintWriter(BufferedWriter(OutputStreamWriter(socket.getOutputStream())), true)

            var authenticated = false
            var pendingUsername: String? = null
            var currentDir = Environment.getExternalStorageDirectory().absolutePath
            var renameFrom: String? = null
            var isPassive = false
            var activeAddr: InetAddress? = null
            var activePort = 0

            fun send(code: Int, msg: String) = writer.println("$code $msg")

            fun openDataConnection(): Socket? {
                return if (isPassive) {
                    try {
                        passiveServerSocket?.accept()
                    } catch (e: Exception) {
                        broadcastLog("Passive data error: ${e.message}")
                        null
                    }
                } else {
                    try {
                        Socket(activeAddr, activePort)
                    } catch (e: Exception) {
                        broadcastLog("Active data error: ${e.message}")
                        null
                    }
                }
            }

            fun closePassive() {
                try { passiveServerSocket?.close() } catch (_: Exception) {}
                passiveServerSocket = null
            }

            fun resolvePath(arg: String): File {
                return if (arg.startsWith("/")) File(arg) else File(currentDir, arg)
            }

            // FTP 220 인사 전송
            send(220, "Android FTP Server Ready")

            while (!socket.isClosed) {
                val line = reader.readLine() ?: break
                val spaceIdx = line.indexOf(' ')
                val cmd = (if (spaceIdx < 0) line else line.substring(0, spaceIdx)).uppercase().trim()
                val arg = if (spaceIdx < 0) "" else line.substring(spaceIdx + 1).trim()

                Log.d("FTP", "[$clientAddr] $cmd ${if (cmd == "PASS") "****" else arg}")

                when (cmd) {
                    "USER" -> {
                        pendingUsername = arg
                        send(331, "Password required for $arg")
                    }
                    "PASS" -> {
                        if (pendingUsername == USERNAME && arg == PASSWORD) {
                            authenticated = true
                            broadcastLog("Logged in: $pendingUsername from $clientAddr")
                            send(230, "Login successful")
                        } else {
                            send(530, "Login incorrect")
                        }
                    }
                    "QUIT" -> {
                        send(221, "Goodbye")
                        break
                    }
                    "SYST" -> send(215, "UNIX Type: L8")
                    "NOOP" -> send(200, "OK")
                    "FEAT" -> {
                        writer.println("211-Features:")
                        writer.println(" SIZE")
                        writer.println(" MDTM")
                        writer.println(" PASV")
                        writer.println(" UTF8")
                        writer.println("211 End")
                    }
                    "TYPE" -> send(200, "Type set to $arg")
                    "OPTS" -> send(200, "OK")

                    "PWD" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        send(257, "\"$currentDir\" is current directory")
                    }
                    "CWD" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        val target = resolvePath(arg).canonicalFile
                        if (target.isDirectory) {
                            currentDir = target.absolutePath
                            send(250, "Directory changed to \"$currentDir\"")
                        } else {
                            send(550, "No such directory: $arg")
                        }
                    }
                    "CDUP" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        val parent = File(currentDir).parentFile
                        if (parent != null && parent.isDirectory) {
                            currentDir = parent.absolutePath
                            send(250, "Directory changed")
                        } else {
                            send(550, "Already at root")
                        }
                    }
                    "MKD" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        val dir = resolvePath(arg)
                        if (dir.mkdirs()) send(257, "\"${dir.absolutePath}\" created")
                        else send(550, "Could not create directory")
                    }
                    "RMD" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        if (resolvePath(arg).deleteRecursively()) send(250, "Directory removed")
                        else send(550, "Could not remove directory")
                    }
                    "DELE" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        if (resolvePath(arg).delete()) send(250, "File deleted")
                        else send(550, "Could not delete file")
                    }
                    "RNFR" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        val f = resolvePath(arg)
                        if (f.exists()) { renameFrom = f.absolutePath; send(350, "Ready for RNTO") }
                        else send(550, "File not found")
                    }
                    "RNTO" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        val from = renameFrom
                        if (from == null) { send(503, "Send RNFR first"); continue }
                        if (File(from).renameTo(resolvePath(arg))) send(250, "Renamed successfully")
                        else send(550, "Rename failed")
                        renameFrom = null
                    }
                    "SIZE" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        val f = resolvePath(arg)
                        if (f.isFile) send(213, "${f.length()}")
                        else send(550, "File not found")
                    }
                    "MDTM" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        val f = resolvePath(arg)
                        if (f.exists()) {
                            val sdf = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
                            sdf.timeZone = TimeZone.getTimeZone("UTC")
                            send(213, sdf.format(Date(f.lastModified())))
                        } else send(550, "File not found")
                    }

                    "PASV" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        closePassive()
                        val pss = ServerSocket(0).also {
                            it.soTimeout = 30_000 // 30초 대기
                            passiveServerSocket = it
                        }
                        isPassive = true
                        val port = pss.localPort
                        val p1 = port / 256
                        val p2 = port % 256
                        val ipParts = serverIp.replace('.', ',')
                        send(227, "Entering Passive Mode ($ipParts,$p1,$p2)")
                    }
                    "PORT" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        val tokens = arg.split(",")
                        if (tokens.size >= 6) {
                            val ip = "${tokens[0]}.${tokens[1]}.${tokens[2]}.${tokens[3]}"
                            activeAddr = InetAddress.getByName(ip)
                            activePort = tokens[4].toInt() * 256 + tokens[5].toInt()
                            isPassive = false
                            closePassive()
                            send(200, "PORT command successful")
                        } else {
                            send(500, "Invalid PORT command")
                        }
                    }

                    "LIST", "NLST" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        val listTarget = if (arg.isNotEmpty() && !arg.startsWith("-")) {
                            resolvePath(arg)
                        } else File(currentDir)
                        send(150, "Opening data connection for directory listing")
                        val ds = openDataConnection()
                        if (ds == null) { send(425, "Cannot open data connection"); closePassive(); continue }
                        try {
                            val out = PrintWriter(OutputStreamWriter(ds.getOutputStream(), Charsets.UTF_8))
                            val files = listTarget.listFiles() ?: emptyArray()
                            val sdf = SimpleDateFormat("MMM dd HH:mm", Locale.US)
                            for (f in files) {
                                if (cmd == "LIST") {
                                    val perm = if (f.isDirectory) "drwxrwxrwx" else "-rw-rw-rw-"
                                    val size = if (f.isFile) f.length() else 0L
                                    val date = sdf.format(Date(f.lastModified()))
                                    out.print("$perm 1 owner group $size $date ${f.name}\r\n")
                                } else {
                                    out.print("${f.name}\r\n")
                                }
                            }
                            out.flush()
                            ds.close()
                            closePassive()
                            send(226, "Transfer complete")
                        } catch (e: Exception) {
                            broadcastLog("LIST error: ${e.message}")
                            try { ds.close() } catch (_: Exception) {}
                            closePassive()
                            send(451, "Transfer failed")
                        }
                    }

                    "RETR" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        val file = resolvePath(arg)
                        if (!file.isFile) { send(550, "File not found: $arg"); continue }
                        send(150, "Opening data connection for ${file.name} (${file.length()} bytes)")
                        val ds = openDataConnection()
                        if (ds == null) { send(425, "Cannot open data connection"); closePassive(); continue }
                        try {
                            val buf = ByteArray(65536)
                            FileInputStream(file).use { fis ->
                                val os = ds.getOutputStream()
                                var n: Int
                                while (fis.read(buf).also { n = it } != -1) os.write(buf, 0, n)
                                os.flush()
                            }
                            ds.close()
                            closePassive()
                            broadcastLog("Sent: ${file.name}")
                            send(226, "Transfer complete")
                        } catch (e: Exception) {
                            broadcastLog("RETR error: ${e.message}")
                            try { ds.close() } catch (_: Exception) {}
                            closePassive()
                            send(426, "Transfer failed")
                        }
                    }

                    "STOR" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        val file = resolvePath(arg)
                        send(150, "Opening data connection for ${file.name}")
                        val ds = openDataConnection()
                        if (ds == null) { send(425, "Cannot open data connection"); closePassive(); continue }
                        try {
                            val buf = ByteArray(65536)
                            FileOutputStream(file).use { fos ->
                                val `is` = ds.getInputStream()
                                var n: Int
                                while (`is`.read(buf).also { n = it } != -1) fos.write(buf, 0, n)
                                fos.flush()
                            }
                            ds.close()
                            closePassive()
                            broadcastLog("Received: ${file.name}")
                            send(226, "Transfer complete")
                        } catch (e: Exception) {
                            broadcastLog("STOR error: ${e.message}")
                            try { ds.close() } catch (_: Exception) {}
                            closePassive()
                            send(426, "Transfer failed")
                        }
                    }

                    "APPE" -> {
                        if (!authenticated) { send(530, "Not logged in"); continue }
                        val file = resolvePath(arg)
                        send(150, "Opening data connection for append to ${file.name}")
                        val ds = openDataConnection()
                        if (ds == null) { send(425, "Cannot open data connection"); closePassive(); continue }
                        try {
                            val buf = ByteArray(65536)
                            FileOutputStream(file, true).use { fos ->
                                val `is` = ds.getInputStream()
                                var n: Int
                                while (`is`.read(buf).also { n = it } != -1) fos.write(buf, 0, n)
                                fos.flush()
                            }
                            ds.close()
                            closePassive()
                            send(226, "Transfer complete")
                        } catch (e: Exception) {
                            try { ds.close() } catch (_: Exception) {}
                            closePassive()
                            send(426, "Transfer failed")
                        }
                    }

                    else -> send(502, "Command not implemented: $cmd")
                }
            }
        } catch (e: Exception) {
            Log.e("FtpServerService", "Client handler error for $clientAddr", e)
        } finally {
            try { passiveServerSocket?.close() } catch (_: Exception) {}
            try { socket.close() } catch (_: Exception) {}
            broadcastLog("Client disconnected: $clientAddr")
        }
    }

    private fun stopFtpServer() {
        isActive.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        isRunning = false
        broadcastLog("SERVER STOPPED")
    }

    override fun onDestroy() {
        stopFtpServer()
        executor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
