package com.jmcomic.app.ui

import android.net.Uri
import androidx.core.net.toUri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.jmcomic.app.AppViewModel
import com.jmcomic.app.api.DownloadSettings
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(vm: AppViewModel) {
    val settings = vm.settings
    val update: (DownloadSettings) -> Unit = vm::updateSettings
    var showLogs by remember { mutableStateOf(false) }
    var folderMessage by remember { mutableStateOf<String?>(null) }
    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                vm.setSaveFolder(uri)
                folderMessage = null
            } catch (e: Exception) {
                folderMessage = "设置保存文件夹失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
    ) {
        item {
            SectionTitle("外观")
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色").forEach { (mode, label) ->
                    TextButton(onClick = { vm.setTheme(mode) }) {
                        Text(
                            label,
                            color = if (vm.themeMode == mode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            fontWeight = if (vm.themeMode == mode) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                }
            }
            SectionDivider()
        }

        item {
            SectionTitle("账号登录")
            ToggleSetting("启用登录（下载前登录）", settings.login) {
                update(settings.copy(login = it))
            }
            if (settings.login) {
                OutlinedTextField(
                    value = settings.username,
                    onValueChange = { update(settings.copy(username = it)) },
                    label = { Text("用户名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                PasswordField("密码", settings.password, { update(settings.copy(password = it)) })
                Hint("登录密码仅保存在内存中，应用重启后需重新输入。")
            }
            SectionDivider()
        }

        item {
            SectionTitle("下载设置")
            SliderSetting("图片并发数：${settings.imageThreads}", settings.imageThreads, 1..8) {
                update(settings.copy(imageThreads = it))
            }
            SliderSetting("章节并发数：${settings.photoThreads}", settings.photoThreads, 1..4) {
                update(settings.copy(photoThreads = it))
            }
            ToggleSetting("解密图片（禁漫图片已加密）", settings.decode) {
                update(settings.copy(decode = it))
            }
            ToggleSetting("启用缓存（跳过已下载）", settings.cache) {
                update(settings.copy(cache = it))
            }
            Hint("图片并发数越高越快，但长条图解密占用内存较大，建议保持 2～4。关闭「解密图片」时保存的是原始加密图片，无法正常查看。")
            SectionDivider()
        }

        item {
            SectionTitle("客户端与网络")
            DropdownSetting(
                label = "客户端类型",
                selected = settings.clientType,
                options = DownloadSettings.CLIENT_TYPES,
                optionLabels = DownloadSettings.CLIENT_TYPES.map { DownloadSettings.CLIENT_TYPE_LABELS[it] ?: it },
                labelFor = { DownloadSettings.CLIENT_TYPE_LABELS[it] ?: it },
                onSelect = { update(settings.copy(clientType = it)) }
            )
            Spacer(Modifier.height(6.dp))
            SliderSetting("重试次数：${settings.retryTimes}", settings.retryTimes, 0..20) {
                update(settings.copy(retryTimes = it))
            }
            OutlinedTextField(
                value = settings.proxy,
                onValueChange = { update(settings.copy(proxy = it)) },
                label = { Text("HTTP 代理（留空不使用代理）") },
                placeholder = { Text("如 http://127.0.0.1:7890 或 192.168.1.5:7890") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Hint("保存后约半秒生效：API 域名直连，图片 CDN 与其余请求使用代理；查询和预览也会立即使用新代理。")
            SectionDivider()
        }

        item {
            SectionTitle("保存路径规则")
            DropdownSetting(
                label = "路径规则",
                selected = settings.rule,
                options = DownloadSettings.RULES,
                optionLabels = DownloadSettings.RULES.map { DownloadSettings.RULES_LABEL[it] ?: it },
                labelFor = { DownloadSettings.RULES_LABEL[it] ?: it },
                onSelect = { update(settings.copy(rule = it)) }
            )
            Hint("下载时会先保存在应用私有目录（可在「文件」页打开或分享）；如需一份可直接访问的副本，请在下方选择自定义保存文件夹。")
            SectionDivider()
        }

        item {
            SectionTitle("保存位置（自定义文件夹）")
            Text(
                "当前保存文件夹：" + (vm.saveFolderName ?: "应用私有目录（默认）"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    try {
                        folderPicker.launch(vm.saveFolderUri?.toUri())
                    } catch (e: Exception) {
                        folderMessage = "无法打开系统文件夹选择器：${e.message ?: e.javaClass.simpleName}"
                    }
                }) {
                    Text(if (vm.saveFolderUri == null) "选择保存文件夹" else "更改保存文件夹")
                }
                if (vm.saveFolderUri != null) {
                    TextButton(onClick = {
                        vm.clearSaveFolder()
                        folderMessage = null
                    }) {
                        Text("恢复默认")
                    }
                }
            }
            folderMessage?.let { message ->
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Hint("通过系统文件选择器选择内部存储或 SD 卡中的文件夹（可新建文件夹）。下载完成时会把本次任务最终的 PDF、ZIP 等产物按原目录结构复制一份到该文件夹；合并成功后原图片会自动清理，不再导出到保存文件夹。应用私有目录中的工作副本仍保留。选择后，「文件」页会默认直接显示这个保存文件夹里的导出文件（只读查看，点击即可打开），也可切回「应用目录」查看或删除工作副本。设置只对之后完成的任务生效，不会导出历史文件。")
            SectionDivider()
        }

        item {
            SectionTitle("PDF")
            Hint("每次下载完成后都会自动把本次内容合并为一个 PDF，合并成功后自动清理原图片，只保留 PDF 等最终产物（如开启 ZIP，还会保留压缩包）。无需手动开启，也没有单独保留原图的选项。")
            PasswordField(
                "PDF 密码（留空不加密）",
                settings.pdfPassword,
                { update(settings.copy(pdfPassword = it)) },
                helper = "密码仅保存在内存中；使用 RC4-128 加密"
            )
            OutlinedTextField(
                value = settings.pdfRule,
                onValueChange = { update(settings.copy(pdfRule = it)) },
                label = { Text("PDF 文件名规则（{Aid}=本子ID，{Pname}=章节名）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            SectionDivider()
        }

        item {
            SectionTitle("压缩 ZIP")
            ToggleSetting("下载完成后压缩", settings.zip) { update(settings.copy(zip = it)) }
            if (settings.zip) {
                DropdownSetting(
                    label = "压缩格式",
                    selected = settings.zipFormat,
                    options = DownloadSettings.ZIP_FORMATS,
                    onSelect = { update(settings.copy(zipFormat = it)) }
                )
                Spacer(Modifier.height(6.dp))
                DropdownSetting(
                    label = "压缩范围",
                    selected = settings.zipLevel,
                    options = DownloadSettings.ZIP_LEVELS,
                    optionLabels = DownloadSettings.ZIP_LEVELS.map { DownloadSettings.ZIP_LEVEL_LABELS[it] ?: it },
                    labelFor = { DownloadSettings.ZIP_LEVEL_LABELS[it] ?: it },
                    onSelect = { update(settings.copy(zipLevel = it)) }
                )
                Spacer(Modifier.height(6.dp))
                PasswordField(
                    "压缩密码（加密 ZIP 必填）",
                    settings.zipPassword,
                    { update(settings.copy(zipPassword = it)) },
                    helper = if (settings.zipFormat == "加密ZIP(AES)" && settings.zipPassword.isBlank())
                        "已选择加密 ZIP，必须填写密码，否则提交会被拒绝" else "密码仅保存在内存中，不写入存储"
                )
                Hint("安卓版仅支持标准 ZIP 与加密 ZIP(AES)，不支持 7z。每章打包会为每章保留一个 ZIP，整本打包会合成一个 ZIP。只下载单章时只压缩该章。PDF 和全部 ZIP 成功后才清理原图。")
            }
            SectionDivider()
        }

        item {
            SectionTitle("其他")
            ToggleSetting("下载封面图", settings.cover) { update(settings.copy(cover = it)) }
            SectionDivider()
        }

        item {
            SectionTitle("诊断")
            TextButton(onClick = { showLogs = true }) { Text("📋 查看运行日志") }
            Hint("显示本次运行日志末尾 64KB；展示前会自动隐藏访问令牌、代理凭据与密码字段。日志保存在应用私有目录。")
            SectionDivider()
        }

        item { Spacer(Modifier.height(24.dp)) }
    }

    if (showLogs) {
        LogViewerDialog(onDismiss = { showLogs = false })
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)
    )
}

@Composable
private fun SectionDivider() {
    HorizontalDivider(Modifier.padding(vertical = 6.dp))
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 2.dp, bottom = 4.dp)
    )
}

@Composable
private fun ToggleSetting(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun SliderSetting(label: String, value: Int, range: IntRange, onChange: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(label)
        Slider(
            value = value.coerceIn(range.first, range.last).toFloat(),
            onValueChange = { onChange(it.roundToInt()) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first - 1).coerceAtLeast(0)
        )
    }
}

@Composable
private fun PasswordField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    helper: String? = null,
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            TextButton(onClick = { visible = !visible }) { Text(if (visible) "隐藏" else "显示") }
        },
        supportingText = if (helper != null) {
            { Text(helper, style = MaterialTheme.typography.bodySmall) }
        } else null
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DropdownSetting(
    label: String,
    selected: String,
    options: List<String>,
    optionLabels: List<String>? = null,
    labelFor: ((String) -> String)? = null,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded }
    ) {
        OutlinedTextField(
            value = labelFor?.invoke(selected) ?: selected,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth()
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            options.forEachIndexed { i, opt ->
                DropdownMenuItem(
                    text = { Text(optionLabels?.getOrNull(i) ?: opt) },
                    onClick = {
                        onSelect(opt)
                        expanded = false
                    }
                )
            }
        }
    }
}
