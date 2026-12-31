package com.jmcomic.app.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.jmcomic.app.AppViewModel
import com.jmcomic.app.api.AlbumDetail
import com.jmcomic.app.api.BackendApi
import com.jmcomic.app.api.PhotoItem
import com.jmcomic.app.api.parseIds
import kotlinx.coroutines.CancellationException

@Composable
fun SearchScreen(vm: AppViewModel, api: BackendApi, onMessage: (String) -> Unit) {
    val focusManager = LocalFocusManager.current
    val (parsedAlbums, parsedPhotos) = remember(vm.idInput) { parseIds(vm.idInput) }
    val hasInputIds = parsedAlbums.isNotEmpty() || parsedPhotos.isNotEmpty()
    val batchKeys = remember(vm.idInput) {
        parsedAlbums.map { "album:$it" } + parsedPhotos.map { "photo:$it" }
    }
    val batchBusy = vm.batchSubmitting || (batchKeys.isNotEmpty() && batchKeys.all { it in vm.submittingKeys })

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = vm.idInput,
                onValueChange = vm::updateIdInput,
                modifier = Modifier.weight(1f),
                label = { Text("漫画 ID（多个用空格/逗号分隔）") },
                placeholder = { Text("本子：数字　章节：p+数字，如 123456 p789012") },
                singleLine = true
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = {
                focusManager.clearFocus()
                if (vm.queryLoading) vm.clearQuery() else vm.query(api)
            }) {
                if (vm.queryLoading) {
                    Text("取消")
                } else {
                    Text("查询")
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (hasInputIds) "识别到 ${parsedAlbums.size} 个本子 · ${parsedPhotos.size} 个章节"
                else "输入本子 ID（纯数字）或章节 ID（p+数字）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (hasInputIds) {
                FilledTonalButton(
                    onClick = {
                        focusManager.clearFocus()
                        vm.submitBatch(api, onMessage)
                    },
                    enabled = !batchBusy
                ) { Text(if (batchBusy) "正在提交…" else "全部下载") }
            }
            if (vm.albumList.isNotEmpty() || vm.photoList.isNotEmpty()) {
                TextButton(onClick = vm::clearQuery) { Text("清空结果") }
            }
        }

        val queryError = vm.queryError
        if (queryError != null) {
            Spacer(Modifier.height(4.dp))
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    queryError,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.heightIn(max = 120.dp).verticalScroll(rememberScrollState()).padding(10.dp)
                )
            }
        }

        if (vm.queryLoading) {
            Spacer(Modifier.height(4.dp))
            androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        if (vm.albumList.isEmpty() && vm.photoList.isEmpty()) {
            if (!vm.queryLoading && queryError == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "输入本子 ID 或章节 ID 后点击「查询」\n查询结果与下载进度在切换页面后仍会保留",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(Modifier.weight(1f)) {
                if (vm.photoList.isNotEmpty()) {
                    item(key = "photo_header") {
                        Text(
                            "章节结果（${vm.photoList.size}）",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)
                        )
                    }
                    items(vm.photoList, key = { "photo_${it.id}" }) { p ->
                        PhotoItemRow(vm, api, p, onMessage)
                        HorizontalDivider()
                    }
                }
                if (vm.albumList.isNotEmpty()) {
                    item(key = "album_header") {
                        Text(
                            "本子结果（${vm.albumList.size}）",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)
                        )
                    }
                    vm.albumList.forEach { album ->
                        item(key = "album_${album.id}") {
                            AlbumDetailView(vm, api, album, onMessage)
                        }
                        items(album.photos.size, key = { i -> "chapter_${album.id}_$i" }) { i ->
                            PhotoItemRow(vm, api, album.photos[i], onMessage)
                            HorizontalDivider()
                        }
                    }
                }
                item(key = "list_bottom_space") { Spacer(Modifier.height(24.dp)) }
            }
        }
    }

    vm.previewPhoto?.let { photo ->
        PreviewDialog(
            api = api,
            photo = photo,
            initialIndex = vm.previewIndex,
            onIndexChange = vm::updatePreviewIndex,
            onDismiss = vm::closePreview
        )
    }
}

@Composable
private fun PhotoItemRow(vm: AppViewModel, api: BackendApi, photo: PhotoItem, onMessage: (String) -> Unit) {
    val key = "photo:${photo.id}"
    val busy = key in vm.submittingKeys
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).clickable { vm.openPreview(photo) }) {
            Text(photo.title.ifBlank { "章节 ${photo.id}" }, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("章节 ID: ${photo.id}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OutlinedButton(
            onClick = { vm.submit(api, photo.id, "photo", "p${photo.id}", onMessage) },
            enabled = !busy
        ) { Text(if (busy) "提交中…" else "下载") }
        Spacer(Modifier.width(4.dp))
        TextButton(onClick = { vm.openPreview(photo) }) { Text("预览") }
    }
}

@Composable
private fun AlbumDetailView(vm: AppViewModel, api: BackendApi, album: AlbumDetail, onMessage: (String) -> Unit) {
    val albumKey = "album:${album.id}"
    val albumBusy = albumKey in vm.submittingKeys
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth()) {
            AsyncImage(
                model = api.cover(LocalContext.current, album.id),
                contentDescription = "《${album.title}》封面",
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(110.dp, 150.dp).clip(RoundedCornerShape(8.dp))
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(album.title.ifBlank { "本子 ${album.id}" }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text("作者：${album.author.ifBlank { "未知" }}", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("章节数：${album.photoCount}", style = MaterialTheme.typography.bodySmall)
                if (album.tags.isNotEmpty()) {
                    Text(
                        "标签：" + album.tags.joinToString(" / "),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(4.dp))
                Button(
                    onClick = { vm.submit(api, album.id, "album", "本子《${album.title.ifBlank { album.id }}》", onMessage) },
                    enabled = !albumBusy
                ) { Text(if (albumBusy) "提交中…" else "下载整本") }
            }
        }
        if (album.description.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(album.description, style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("章节列表（点击标题可预览）", style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
private fun PreviewDialog(
    api: BackendApi,
    photo: PhotoItem,
    initialIndex: Int,
    onIndexChange: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var index by remember(photo.id) { mutableIntStateOf(initialIndex) }
    var total by remember(photo.id) { mutableStateOf<Int?>(null) }
    var loadError by remember(photo.id) { mutableStateOf<String?>(null) }
    var reloadKey by remember(photo.id) { mutableIntStateOf(0) }
    var imageRetry by remember(photo.id) { mutableIntStateOf(0) }
    var imgError by remember(photo.id, index, imageRetry) { mutableStateOf<String?>(null) }
    var imgLoading by remember(photo.id, index, imageRetry) { mutableStateOf(true) }

    LaunchedEffect(photo.id, reloadKey) {
        total = null
        loadError = null
        try {
            val count = api.getPhotoImageCount(photo.id)
            index = index.coerceIn(0, (count - 1).coerceAtLeast(0))
            onIndexChange(index)
            total = count
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadError = e.message ?: "加载章节信息失败"
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 16.dp),
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 4.dp
        ) {
            Column(
                Modifier.padding(12.dp).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    photo.title.ifBlank { "章节 ${photo.id}" },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "章节 ID: ${photo.id}" + (total?.let { " · 共 $it 张" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))

                when {
                    loadError != null -> {
                        Text(
                            "加载章节信息失败：$loadError",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Button(onClick = { reloadKey++ }) { Text("重试") }
                    }
                    total == null -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("正在读取章节信息…")
                        }
                    }
                    total == 0 -> {
                        Text("该章节没有可预览的图片")
                    }
                    else -> {
                        val count = total ?: 0
                        val screenHeight = LocalConfiguration.current.screenHeightDp.dp
                        val imageHeight = (screenHeight * 0.45f).coerceIn(180.dp, 420.dp)
                        Box(
                            Modifier.fillMaxWidth().height(imageHeight),
                            contentAlignment = Alignment.Center
                        ) {
                            AsyncImage(
                                model = api.preview(LocalContext.current, photo.id, index, retry = imageRetry),
                                contentDescription = "第 ${index + 1} 页预览图",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                                onLoading = { imgLoading = true },
                                onSuccess = { imgLoading = false; imgError = null },
                                onError = {
                                    imgLoading = false
                                    imgError = it.result.throwable.message ?: "图片加载失败"
                                }
                            )
                            if (imgLoading && imgError == null) {
                                CircularProgressIndicator()
                            }
                        }
                        if (imgError != null) {
                            Text(
                                "图片加载失败：$imgError",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall
                            )
                            TextButton(onClick = { imageRetry++ }) { Text("重试加载图片") }
                        }
                        Text(
                            "第 ${index + 1} / $count 页",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                        Spacer(Modifier.height(6.dp))
                        LazyRow(
                            modifier = Modifier.fillMaxWidth().height(96.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            items(count) { i ->
                                val selected = i == index
                                AsyncImage(
                                    model = api.preview(LocalContext.current, photo.id, i, thumb = true),
                                    contentDescription = "第 ${i + 1} 页缩略图",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(64.dp, 90.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .border(
                                            if (selected) 2.dp else 1.dp,
                                            if (selected) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.outlineVariant,
                                            RoundedCornerShape(6.dp)
                                        )
                                        .clickable {
                                            index = i
                                            onIndexChange(i)
                                        }
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = {
                                    if (index > 0) {
                                        index--
                                        onIndexChange(index)
                                    }
                                },
                                enabled = index > 0
                            ) { Text("◀ 上一张") }
                            TextButton(
                                onClick = {
                                    if (index < count - 1) {
                                        index++
                                        onIndexChange(index)
                                    }
                                },
                                enabled = index < count - 1
                            ) { Text("下一张 ▶") }
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        }
    }
}
