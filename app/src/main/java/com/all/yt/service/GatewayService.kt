package com.all.yt.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.all.yt.CherryApp
import com.all.yt.MainActivity
import com.all.yt.R
import com.all.yt.data.AppRepository
import com.all.yt.net.GatewayServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class GatewayService : Service() {
    private val repo = AppRepository.instance
    private var server: GatewayServer? = null
    private var overlay: OverlayController? = null
    private var startupJob: Job? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        overlay = OverlayController(this)
        createChannel()
        overlay?.updateTheme(repo.settings.value.themeMode)
        serviceScope.launch {
            repo.settings.map { Triple(it.floatingWindowEnabled, it.themeMode, it.keyEnabled) }.distinctUntilChanged().collect { (floating, themeMode, _) ->
                overlay?.updateTheme(themeMode)
                if (server?.isRunning() == true && repo.gatewayRunning.value) {
                    if (floating) overlay?.show(repo.gatewayPort.value) else overlay?.hide()
                    updateNotification(repo.gatewayPort.value)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopGateway()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH -> {
                if (server?.isRunning() == true && repo.settings.value.floatingWindowEnabled) overlay?.show(repo.gatewayPort.value) else overlay?.hide()
                return START_STICKY
            }
            else -> {
                startForegroundCompat()
                startupJob?.cancel()
                startupJob = serviceScope.launch {
                    val ready = (application as CherryApp).startup.first { it != CherryApp.Startup.Loading }
                    if (ready != CherryApp.Startup.Ready || !startGateway()) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf(startId)
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.updateTheme(repo.settings.value.themeMode)
        overlay?.onConfigurationChanged()
    }

    override fun onDestroy() {
        stopGateway(clearError = false)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startGateway(): Boolean {
        if (server?.isRunning() == true) return true
        val settings = repo.settings.value
        // 启动时只登记本轮会话与额度基准：真正清零概览要等到本轮产生第一条请求，
        // 避免「启动网关但未消耗」时把上一轮概览清掉。
        repo.beginStatsSession()
        val instance = GatewayServer(repo, settings.gatewayPort) { running, port, error ->
            repo.setGatewayState(running, port, error)
            if (running) {
                updateNotification(port)
                if (repo.settings.value.floatingWindowEnabled) overlay?.show(port) else overlay?.hide()
                repo.addLog(
                    com.all.yt.data.GatewayLog(
                        endpoint = "/service",
                        ok = true,
                        statusCode = 200,
                        message = "网关已启动 127.0.0.1:$port",
                        kind = "system",
                    ),
                )
            } else {
                overlay?.hide()
                if (error.isNotBlank()) {
                    repo.addLog(
                        com.all.yt.data.GatewayLog(
                            endpoint = "/service",
                            ok = false,
                            statusCode = 0,
                            error = error,
                            kind = "system",
                        ),
                    )
                } else {
                    repo.addLog(
                        com.all.yt.data.GatewayLog(
                            endpoint = "/service",
                            ok = true,
                            statusCode = 200,
                            message = "网关已停止",
                            kind = "system",
                        ),
                    )
                }
            }
        }
        server = instance
        val started = instance.start()
        if (!started) server = null
        return started
    }

    private fun stopGateway(clearError: Boolean = true) {
        startupJob?.cancel()
        startupJob = null
        val activeServer = server
        val wasRunning = activeServer?.isRunning() == true
        // 停止前先判断是否有未完成请求：有则不清零概览，只记录会话时长。
        val hadInFlight = activeServer?.hasInFlightRequests() == true
        val sessionDuration = repo.gatewayStartedAt.value.takeIf { it > 0L }
            ?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) } ?: 0L
        activeServer?.stop()
        server = null
        overlay?.hide()
        if (clearError) repo.setGatewayState(false, 0, "")
        if (!wasRunning) return
        // 本轮启动后未产生任何请求（未消耗）：保留上一轮概览与运行时长不动，丢弃额度基准。
        if (!repo.statsSessionActive()) {
            repo.discardQuotaBaseline()
            return
        }
        // 停止后：保留概览数据；若停止时无未完成请求则标记干净，供下次启动清零；
        // 并刷新额度、把本次消耗额度写入概览。
        repo.sealStatsSession(sessionDuration, clean = !hadInFlight)
        if (!hadInFlight) repo.scheduleQuotaSettlementAfterStop() else repo.markSessionUnsettled()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "樱桃网关", NotificationManager.IMPORTANCE_LOW).apply {
            description = "本地网关运行状态"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun startForegroundCompat() {
        val notification = buildNotification(repo.gatewayPort.value, repo.gatewayRunning.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(port: Int) {
        val notification = buildNotification(port, true)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(port: Int, running: Boolean): Notification {
        val settings = repo.settings.value
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, GatewayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val keyText = if (settings.keyEnabled) "本地密钥已开启" else "本地密钥未开启"
        val text = if (running) "127.0.0.1:$port · $keyText" else "未运行"
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_gateway)
            .setContentTitle("樱桃网关")
            .setContentText(text)
            .setOngoing(running)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat_gateway), "停止", stopIntent).build())
        return builder.build()
    }

    companion object {
        const val ACTION_START = "com.all.yt.action.START_GATEWAY"
        const val ACTION_STOP = "com.all.yt.action.STOP_GATEWAY"
        const val ACTION_REFRESH = "com.all.yt.action.REFRESH_OVERLAY"
        private const val CHANNEL_ID = "cherry_gateway"
        private const val NOTIFICATION_ID = 7799

        fun start(context: Context) {
            val intent = Intent(context, GatewayService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, GatewayService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }

        suspend fun stopAndAwait(context: Context) {
            val repo = AppRepository.instance
            context.stopService(Intent(context, GatewayService::class.java))
            check(withTimeoutOrNull(5_000L) { repo.gatewayRunning.first { !it }; true } == true) {
                "等待网关停止超时"
            }
        }

        fun refreshOverlay(context: Context) {
            if (!AppRepository.instance.gatewayRunning.value) return
            val intent = Intent(context, GatewayService::class.java).setAction(ACTION_REFRESH)
            runCatching { context.startService(intent) }
        }
    }
}
