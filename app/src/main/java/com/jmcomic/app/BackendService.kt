package com.jmcomic.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.jmcomic.app.api.BackendApi
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/** 内嵌 Python 服务的可观察状态（供界面显示启动进度/错误） */
object BackendState {
    val status = mutableStateOf("等待启动本地服务…")
    val error = mutableStateOf<String?>(null)
    val api = mutableStateOf<BackendApi?>(null)
}

/**
 * 前台服务：承载内嵌 Python/Flask 下载引擎，避免 App 退到后台后进程被回收导致下载中断。
 * 通知常驻（低优先级），点击通知可回到应用。
 */
class BackendService : Service() {

    companion object {
        const val CHANNEL_ID = "jmcomic_backend"
        const val NOTIFICATION_ID = 1001
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, BackendService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Python 下载完成后会通过 ExternalExporter 把文件同步到用户选择的 SAF 文件夹
        ExternalExporter.init(applicationContext)
        createChannel()
        try {
            startInForeground()
        } catch (e: RuntimeException) {
            BackendState.error.value = "无法启动前台服务：${e.message ?: e.javaClass.simpleName}"
            stopSelf()
            return
        }
        foregroundStarted = true
    }

    private var foregroundStarted = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundStarted) return START_NOT_STICKY
        BackendWorker.start(applicationContext)
        return START_STICKY
    }

    // Android 15 对 dataSync 设有后台时长上限，必须及时终止前台服务。
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "本地下载服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持 JMComic 独立版的下载引擎在后台运行"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun startInForeground() {
        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("JMComic 独立版")
            .setContentText("本地下载引擎运行中 · 下载任务会在后台继续")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(pi)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

// Python 是进程级单例。前台服务超时后进程可能仍在，重入时复用已绑定的服务，避免重复清理缓存。
private object BackendWorker {
    private var running = false

    @Synchronized
    fun start(context: Context) {
        BackendState.error.value = null
        if (running) return
        running = true
        thread(name = "jmcomic-backend", isDaemon = false) {
            val filesDir = context.filesDir
            try {
                BackendState.status.value = "正在初始化 Python 引擎…"
                if (!Python.isStarted()) {
                    Python.start(AndroidPlatform(context))
                }
                BackendState.status.value = "正在加载下载引擎…"
                val module = Python.getInstance().getModule("main")
                val dlDir = File(filesDir, "downloads").apply { mkdirs() }.absolutePath
                module.callAttr("set_download_dir", dlDir)
                // 清理上次运行的日志
                try {
                    File(filesDir, "logs/error.log").delete()
                } catch (_: Exception) {
                }
                val token = module.callAttr("get_token").toString()
                // 启动时把已保存的代理同步给 Python，使查询/预览也立即使用它
                try {
                    val saved = context.getSharedPreferences("jmcomic", Context.MODE_PRIVATE)
                        .getString("settings", null)
                    if (saved != null) {
                        val proxy = JSONObject(saved).optString("proxy", "")
                        if (proxy.isNotBlank()) module.callAttr("set_proxy", proxy)
                    }
                } catch (_: Exception) {
                }
                BackendState.status.value = "正在启动本地服务…"
                val server = module.callAttr("create_server")
                try {
                    val port = checkNotNull(server["server_port"]).toInt()
                    BackendState.api.value = BackendApi("http://127.0.0.1:$port", token)
                    BackendState.status.value = "运行中"
                    server.callAttr("serve_forever")
                } finally {
                    server.callAttr("server_close")
                }
                error("本地服务已停止，请重试启动。")
            } catch (e: Throwable) {
                val trace = e.stackTrace.take(8).joinToString("\n") { "  at $it" }
                synchronized(this@BackendWorker) {
                    running = false
                    BackendState.api.value = null
                    BackendState.status.value = "启动失败"
                    BackendState.error.value = "本地引擎启动失败：${e.javaClass.simpleName}: ${e.message ?: ""}\n$trace"
                }
                try {
                    val log = File(filesDir, "logs/error.log")
                    log.parentFile?.mkdirs()
                    log.appendText("\n[启动失败] ${e}\n$trace\n")
                } catch (_: Exception) {
                }
            }
        }
    }
}
