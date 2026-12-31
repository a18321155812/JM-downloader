package com.jmcomic.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.Coil
import coil.ImageLoader
import com.jmcomic.app.ui.FilesScreen
import com.jmcomic.app.ui.LogViewerDialog
import com.jmcomic.app.ui.SearchScreen
import com.jmcomic.app.ui.SettingsScreen
import com.jmcomic.app.ui.TasksScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    override fun onStart() {
        super.onStart()
        // 从后台返回时，系统可能已因 dataSync 超时结束前台服务。
        try {
            BackendService.start(this)
        } catch (e: RuntimeException) {
            BackendState.error.value = "无法启动后台服务：${e.message ?: e.javaClass.simpleName}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Android 13+ 需要通知权限，否则前台服务通知不会显示在状态栏
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            try {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            } catch (_: Exception) {
            }
        }
        // Coil 默认超时较短：整章预览/长条图在网络较慢时会被误判为 timeout。
        // 自定义 ImageLoader，提高连接/读取超时（配置文件读取失败时仍由 onError 提示并允许重试）。
        val coilLoader = ImageLoader.Builder(applicationContext)
            .okHttpClient {
                OkHttpClient.Builder()
                    .proxy(java.net.Proxy.NO_PROXY)
                    .followRedirects(false)
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(120, TimeUnit.SECONDS)
                    .writeTimeout(30, TimeUnit.SECONDS)
                    .build()
            }
            .build()
        Coil.setImageLoader(coilLoader)
        setContent {
            val vm: AppViewModel = viewModel()
            val context = LocalContext.current
            val dark = when (vm.themeMode) {
                "dark" -> true
                "light" -> false
                else -> isSystemInDarkTheme()
            }
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            val colors = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            } else {
                if (dark) darkColorScheme() else lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) {
                AppRoot(vm)
            }
        }
    }
}

@Composable
fun AppRoot(vm: AppViewModel) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val showMessage: (String) -> Unit = { msg ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = msg,
                actionLabel = "知道了",
                withDismissAction = true,
                duration = SnackbarDuration.Long
            )
        }
    }

    // 设置变更后 400ms 才落盘（滑杆拖动/输入框连续输入不会每个事件都写文件）
    LaunchedEffect(vm.settings) {
        delay(400)
        vm.persistSettings()
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.persistSettings() }

    val api = BackendState.api.value
    val error by BackendState.error
    if (api == null || error != null) {
        StartupScreen(status = BackendState.status.value, error = error, onRetry = vm::retryBackend)
        return
    }

    // 代理设置变更时及时通知本地服务（查询、预览、下载统一使用新代理）
    LaunchedEffect(api, vm.settings.proxy) {
        delay(500)
        try {
            api.updateProxy(vm.settings.proxy)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showMessage("代理配置同步失败：${e.message ?: "未知错误"}")
        }
    }

    val labels = listOf("搜索", "任务", "文件", "设置")
    val icons = listOf(
        Icons.Default.Search,
        Icons.AutoMirrored.Filled.List,
        Icons.Default.Folder,
        Icons.Default.Settings
    )

    val focusManager = LocalFocusManager.current
    Scaffold(
        modifier = Modifier.imePadding(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar {
                labels.forEachIndexed { index, label ->
                    NavigationBarItem(
                        selected = vm.tab == index,
                        onClick = {
                            focusManager.clearFocus()
                            vm.selectTab(index)
                        },
                        icon = { Icon(icons[index], contentDescription = label) },
                        label = { Text(label) }
                    )
                }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (vm.tab) {
                0 -> SearchScreen(vm, api, showMessage)
                1 -> TasksScreen(api, showMessage)
                2 -> FilesScreen(vm, api, showMessage, onOpenSettings = { vm.selectTab(3) })
                else -> SettingsScreen(vm)
            }
        }
    }
}

@Composable
private fun StartupScreen(status: String, error: String?, onRetry: () -> Unit) {
    var showLog by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (error == null) {
                CircularProgressIndicator()
                Spacer(Modifier.height(20.dp))
                Text(status, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                Text(
                    "首次启动正在加载内嵌的 Python 引擎，可能需要几秒钟。\n下载由前台服务承载，进入后台后可继续运行。",
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(16.dp))
                TextButton(onClick = { showLog = true }) { Text("查看运行日志") }
            } else {
                Text("启动失败", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.error)
                Spacer(Modifier.height(12.dp))
                Box(
                    Modifier.fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.medium)
                        .padding(12.dp)
                ) {
                    Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(16.dp))
                Button(onClick = onRetry) { Text("重试启动") }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { showLog = true }) { Text("查看运行日志") }
                Text("若多次失败，请尝试从最近任务中划掉应用后重新打开。", style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
            }
        }
    }
    if (showLog) LogViewerDialog(onDismiss = { showLog = false })
}
