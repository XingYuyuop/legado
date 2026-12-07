package io.legado.app.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.system.Os
import android.util.Log
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.constant.PreferKey
import io.legado.app.receiver.NetworkChangedListener
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.LogUtils
import io.legado.app.utils.applyPromotedProgress
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.postEvent
import io.legado.app.utils.printOnDebug
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.stackTraceStr
import io.legado.app.utils.sendToClip
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.startForegroundServiceCompat
import io.legado.app.utils.startService
import io.legado.app.utils.stopService
import io.legado.app.utils.toastOnUi
import io.legado.app.web.HttpServer
import io.legado.app.web.WebSocketServer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import splitties.init.appCtx
import splitties.systemservices.powerManager
import splitties.systemservices.wifiManager
import splitties.systemservices.notificationManager
import java.io.IOException

class WebService : BaseService() {

    companion object {
        private const val TAG = "WebService"
        private const val TERMINAL_NOTIFICATION_DURATION = 4_500L

        var isRun = false
        var hostAddress = ""

        fun start(context: Context) {
            context.startService<WebService>()
        }

        fun startForeground(context: Context) {
            val intent = Intent(context, WebService::class.java)
            context.startForegroundServiceCompat(intent)
        }

        fun stop(context: Context) {
            if (isRun) {
                context.startService<WebService> {
                    action = IntentAction.stop
                }
            } else {
                context.stopService<WebService>()
            }
        }
    }

    private val useWakeLock = appCtx.getPrefBoolean(PreferKey.webServiceWakeLock, false)
    private val wakeLock: PowerManager.WakeLock by lazy {
        powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "legado:WebService")
            .apply {
                setReferenceCounted(false)
            }
    }
    private val wifiLock by lazy {
        @Suppress("DEPRECATION")
        wifiManager?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "legado:WebService")
            ?.apply {
                setReferenceCounted(false)
            }
    }
    private var httpServer: HttpServer? = null
    private var webSocketServer: WebSocketServer? = null
    private var notificationList = mutableListOf(appCtx.getString(R.string.service_starting))
    @Volatile
    private var stopping = false
    private var terminalStopJob: Job? = null
    private val networkChangedListener by lazy {
        NetworkChangedListener(this)
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    @SuppressLint("WakelockTimeout")
    override fun onCreate() {
        super.onCreate()
        stopping = false
        if (useWakeLock) {
            wakeLock.acquire()
        }
        // WiFi锁始终获取, 防止WiFi省电休眠导致局域网设备无法访问web页面
        wifiLock?.acquire()
        isRun = true
        upTile(true)
        networkChangedListener.register()
        networkChangedListener.onNetworkChanged = {
            // 回调在系统ConnectivityThread上执行, 必须切回主线程,
            // 否则与UI开关并发进入upWebServer会导致已绑定端口的server对象被覆盖,
            // 形成无法stop的僵尸监听(EADDRINUSE且页面状态混乱)
            mainHandler.post {
                if (!stopping) {
                    val addressList = NetworkUtils.getLocalIPAddress()
                    if (addressList.any()) {
                        if (httpServer?.isAlive != true) {
                            // 网络就绪或服务异常时自动(重)启web服务, 开关已关闭则不再启动
                            if (appCtx.getPrefBoolean(PreferKey.webService, false)) {
                                upWebServer()
                            }
                        } else {
                            notificationList.clear()
                            notificationList.addAll(addressList.map { address ->
                                getString(
                                    R.string.http_ip,
                                    address.hostAddress,
                                    getPort()
                                )
                            })
                            hostAddress = notificationList.first()
                            startForegroundNotification()
                            postEvent(EventBus.WEB_SERVICE, hostAddress)
                        }
                    } else {
                        hostAddress = getString(R.string.network_connection_unavailable)
                        notificationList.clear()
                        notificationList.add(hostAddress)
                        startForegroundNotification()
                    }
                }
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            IntentAction.stop -> stopServiceWithNotification()
            "copyHostAddress" -> sendToClip(hostAddress)

            else -> {
                terminalStopJob?.cancel()
                terminalStopJob = null
                stopping = false
                // START_STICKY会在进程被杀后自动重启服务(intent为null),
                // 此时若开关偏好已关闭则不再自动启动, 避免服务运行状态与开关不一致
                if (intent == null &&
                    !appCtx.getPrefBoolean(PreferKey.webService, false)
                ) {
                    stopSelf()
                    return super.onStartCommand(intent, flags, startId)
                }
                upWebServer()
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    /**
     * 用户关闭程序(从最近任务划掉等)时自动关闭web服务:
     * 关闭开关偏好并停止服务, 下次进入程序保持web服务关闭状态,
     * 同时避免START_STICKY自动重启重新绑定端口导致开关状态不一致
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        stopping = true
        appCtx.putPrefBoolean(PreferKey.webService, false)
        stopServers()
        isRun = false
        hostAddress = ""
        postEvent(EventBus.WEB_SERVICE, "")
        upTile(false)
        super.onTaskRemoved(rootIntent)
        // 关闭程序时若端口仍被残留监听占用(清理异常会导致下次开启EADDRINUSE),
        // 强制终止进程释放socket, 保证下次进入程序web服务可正常开启
        if (!isPortFree(getPort()) || !isPortFree(getPort() + 1)) {
            val msg = "port still occupied on task removed, force exit"
            LogUtils.e(TAG, msg)
            Log.e(TAG, msg)
            Runtime.getRuntime().exit(0)
        }
    }

    override fun onDestroy() {
        terminalStopJob?.cancel()
        terminalStopJob = null
        stopping = true
        super.onDestroy()
        if (useWakeLock) {
            wakeLock.release()
        }
        wifiLock?.release()
        networkChangedListener.unRegister()
        isRun = false
        stopServers()
        hostAddress = ""
        postEvent(EventBus.WEB_SERVICE, "")
        upTile(false)
    }

    private fun stopServiceWithNotification() {
        if (stopping) return
        stopping = true
        stopServers()
        isRun = false
        hostAddress = ""
        postEvent(EventBus.WEB_SERVICE, "")
        upTile(false)
        val (builder, promoted) = createNotification(terminal = true)
        if (!promoted) {
            stopSelf()
            return
        }
        startForeground(NotificationId.WebService, builder.build())
        terminalStopJob?.cancel()
        terminalStopJob = lifecycleScope.launch {
            delay(TERMINAL_NOTIFICATION_DURATION)
            notificationManager.cancel(NotificationId.WebService)
            stopSelf()
        }
    }

    private fun stopServers() {
        val http = httpServer
        val ws = webSocketServer
        httpServer = null
        webSocketServer = null
        // 无条件stop, isAlive为false时socket可能仍绑定端口(如accept线程已死亡), 不stop会导致端口泄漏EADDRINUSE
        runCatching { http?.stop() }
        runCatching { ws?.stop() }
        // 验证端口确实释放, 残留监听会使下次开启报EADDRINUSE
        val port = getPort()
        repeat(5) {
            if (isPortFree(port) && isPortFree(port + 1)) return
            runCatching { http?.stop() }
            runCatching { ws?.stop() }
            Thread.sleep(50)
        }
        val msg = "web port $port/${port + 1} still occupied after stop"
        LogUtils.e(TAG, msg)
        Log.e(TAG, msg)
    }

    private fun isPortFree(port: Int): Boolean {
        return runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
                close()
            }
            true
        }.getOrDefault(false)
    }

    /**
     * 关闭本进程中监听指定端口的僵尸socket的文件描述符。
     * 僵尸监听是对象已失联(引用丢失)但仍绑定端口的ServerSocket, 无法通过stop()释放,
     * 通过/proc/net/tcp找到监听socket的inode, 再在/proc/self/fd中匹配并关闭对应fd
     */
    private fun closeZombieListener(port: Int): Boolean {
        return runCatching {
            val inodes = mutableSetOf<String>()
            for (f in listOf("/proc/net/tcp", "/proc/net/tcp6")) {
                runCatching {
                    File(f).readLines().drop(1).forEach { line ->
                        val cols = line.trim().split(Regex("\\s+"))
                        // 第4列状态0A=LISTEN, 第2列本地地址, 第10列inode
                        if (cols.size > 9 && cols[3] == "0A") {
                            val localPort = cols[1].substringAfterLast(':').toInt(16)
                            if (localPort == port) {
                                inodes.add(cols[9])
                            }
                        }
                    }
                }
            }
            if (inodes.isEmpty()) return false
            var closed = false
            File("/proc/self/fd").listFiles()?.forEach { fdFile ->
                runCatching {
                    val link = Os.readlink(fdFile.absolutePath)
                    val m = Regex("^socket:\\[(\\d+)]$").find(link)
                    if (m != null && m.groupValues[1] in inodes) {
                        val fd = fdFile.name.toInt()
                        ParcelFileDescriptor.adoptFd(fd).close()
                        closed = true
                    }
                }
            }
            if (closed) {
                val msg = "zombie listener on port $port closed via fd"
                LogUtils.e(TAG, msg)
                Log.e(TAG, msg)
            }
            closed
        }.getOrDefault(false)
    }

    private fun upWebServer() {
        if (stopping) return
        if (httpServer?.isAlive == true) {
            // 已在运行, 直接刷新通知, 避免stop后立刻重bind引发EADDRINUSE
            hostAddress = notificationList.firstOrNull() ?: hostAddress
            startForegroundNotification()
            return
        }
        stopServers()
        val addressList = NetworkUtils.getLocalIPAddress()
        if (addressList.any()) {
            val port = getPort()
            // 端口被本进程的僵尸监听占用(对象已失联无法stop)时, 关闭其fd强制释放
            if (!isPortFree(port)) {
                closeZombieListener(port)
            }
            if (!isPortFree(port + 1)) {
                closeZombieListener(port + 1)
            }
            try {
                httpServer = HttpServer(port)
                webSocketServer = WebSocketServer(port + 1)
                httpServer?.start()
                webSocketServer?.start(1000 * 30) // 通信超时设置
                notificationList.clear()
                notificationList.addAll(addressList.map { address ->
                    getString(
                        R.string.http_ip,
                        address.hostAddress,
                        getPort()
                    )
                })
                hostAddress = notificationList.first()
                isRun = true
                LogUtils.d(TAG) { "web server start: $hostAddress" }
                postEvent(EventBus.WEB_SERVICE, hostAddress)
                startForegroundNotification()
            } catch (e: IOException) {
                LogUtils.d(TAG) { "web server start error\n${e.stackTraceStr}" }
                Log.e(TAG, "web server start failed", e)
                toastOnUi(e.localizedMessage ?: "")
                e.printOnDebug()
                stopSelf()
            }
        } else {
            // 冷启动时网络可能未就绪, 等待网络变化后由onNetworkChanged自动启动
            toastOnUi("web service cant start, no ip address")
            LogUtils.d(TAG) { "web server wait for network" }
            hostAddress = getString(R.string.network_connection_unavailable)
            notificationList.clear()
            notificationList.add(hostAddress)
            startForegroundNotification()
        }
    }

    private fun getPort(): Int {
        var port = getPrefInt(PreferKey.webPort, 1122)
        if (port !in 1024..65530) {
            port = 1122
        }
        return port
    }

    /**
     * 更新通知
     */
    override fun startForegroundNotification() {
        val (builder, _) = createNotification(terminal = stopping)
        startForeground(NotificationId.WebService, builder.build())
    }

    private fun createNotification(terminal: Boolean = false): Pair<NotificationCompat.Builder, Boolean> {
        val statusText = getString(
            if (terminal) R.string.web_service_live_stopped else R.string.web_service_live_started
        )
        val builder = NotificationCompat.Builder(this, AppConst.channelIdWeb)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSmallIcon(R.drawable.ic_web_service_noti)
            .setOngoing(!terminal)
            .setContentTitle(statusText)
            .setContentText(notificationList.joinToString("\n"))
            .setContentIntent(
                servicePendingIntent<WebService>("copyHostAddress")
            )
        val promoted = builder.applyPromotedProgress(
            this,
            AppConst.channelIdWeb,
            eligible = terminal || httpServer?.isAlive == true,
            ongoing = true,
            max = 0,
            progress = 0,
            criticalText = statusText,
            terminal = terminal
        )
        if (!promoted) {
            builder.setContentTitle(getString(R.string.web_service))
        }
        if (!terminal) {
            builder.addAction(
                R.drawable.ic_stop_black_24dp,
                getString(R.string.cancel),
                servicePendingIntent<WebService>(IntentAction.stop)
            )
        } else if (promoted) {
            builder.setTimeoutAfter(TERMINAL_NOTIFICATION_DURATION)
        }
        return builder to promoted
    }

    @SuppressLint("ObsoleteSdkInt")
    private fun upTile(active: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            kotlin.runCatching {
                startService<WebTileService> {
                    action = if (active) {
                        IntentAction.start
                    } else {
                        IntentAction.stop
                    }
                }
            }

        }
    }
}
