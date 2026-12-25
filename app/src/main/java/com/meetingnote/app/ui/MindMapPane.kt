package com.meetingnote.app.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.UnfoldLess
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.meetingnote.app.ErrorReporter
import com.meetingnote.app.Meeting
import com.meetingnote.app.MeetingEngine
import com.meetingnote.app.MindMap
import com.meetingnote.app.MindMapLayout
import com.meetingnote.app.MindMapNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * AI가 녹취록을 다시 읽어 만든 내용 중심 마인드맵: 끌어서 이동, 두 손가락으로 확대, 노드를 눌러 접기·펼치기.
 * 아직 없으면 만들기 안내를 보여 준다.
 * @param content 저장된 마인드맵 글 (없으면 null)
 * @param outdated 만든 뒤 녹취록이 바뀌었는지
 * @param canMake 지금 만들 수 있는지 (녹취록이 있고 다른 작업 중이 아님)
 */
@Composable
fun MindMapPane(
    meeting: Meeting, content: String?, outdated: Boolean, canMake: Boolean, onMake: () -> Unit, modifier: Modifier = Modifier,
) {
    val root = remember(meeting.title, content) { content?.let { MindMap.parse(meeting.title, it) } }
    if (root == null || root.children.isEmpty()) {
        Column(
            modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("내용 중심 마인드맵", style = MaterialTheme.typography.titleMedium)
            Text(
                "AI가 녹취록을 다시 읽고, 주제마다 무엇이 문제였고 왜 그런 결론이 났는지 흐름으로 정리합니다. " +
                    "회의록을 만들 때보다 오래 걸릴 수 있습니다.",
                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(enabled = canMake, onClick = onMake) { Icon(Icons.Default.AutoAwesome, null); Text(" 마인드맵 만들기") }
        }
        return
    }
    var confirm by remember { mutableStateOf(false) }
    val remake: @Composable () -> Unit = {
        IconButton(enabled = canMake, onClick = { confirm = true }) { Icon(Icons.Default.Refresh, "마인드맵 다시 만들기") }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("마인드맵 다시 만들기") },
        text = { Text("AI가 녹취록을 다시 읽어 새로 만듭니다. 지금 마인드맵은 새 것으로 바뀝니다.") },
        confirmButton = { TextButton(onClick = { confirm = false; onMake() }) { Text("다시 만들기") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("취소") } },
    )
    var full by remember { mutableStateOf(false) }
    MindMapView(meeting, root, if (outdated) "녹취록이 바뀜 · 다시 만드세요" else null, modifier) {
        remake()
        IconButton(onClick = { full = true }) { Icon(Icons.Default.Fullscreen, "전체 화면") }
    }
    if (full) Dialog(onDismissRequest = { full = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Text(
                    meeting.title, Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
                    style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                MindMapView(meeting, root, null, Modifier.weight(1f)) {
                    IconButton(onClick = { full = false }) { Icon(Icons.Default.Close, "닫기") }
                }
            }
        }
    }
}

@Composable
private fun MindMapView(meeting: Meeting, root: MindMapNode, notice: String?, modifier: Modifier, trailing: @Composable () -> Unit) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val ctx = LocalContext.current
        val density = LocalDensity.current
        val scope = rememberCoroutineScope()
        val wide = maxWidth >= 600.dp
        val viewW = constraints.maxWidth.toFloat()
        val colors = if (isSystemInDarkTheme()) MindMapColors.DARK else MindMapColors.LIGHT
        val renderer = remember(density, colors) { MindMapRenderer(density.density, density.fontScale, colors) }
        // 휴대폰에서는 항목만 한눈에 보이게 접고 시작 (눌러서 하나씩 펼침)
        var collapsed by remember(root, wide) { mutableStateOf(if (wide) emptySet() else root.branchIds(1)) }
        val scene = remember(renderer, root, collapsed, wide) { renderer.scene(root, collapsed, wide) }
        var viewH by remember { mutableFloatStateOf(0f) }
        // 화면 좌표 = 지도 좌표 * scale + offset. 사용자가 움직이기 전(null)에는 자동 맞춤
        var view by remember(root, wide) { mutableStateOf<View?>(null) }
        var sharing by remember { mutableStateOf(false) }
        val currentScene by rememberUpdatedState(scene)
        // 손동작은 화면을 다시 그리기 전에도 여러 번 올 수 있으므로, 항상 방금 바꾼 값(view)을 기준으로 이어서 계산
        fun current() = view ?: fit(currentScene.layout, viewW, viewH, density.density, wide)

        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    notice ?: "눌러서 접기·펼치기", Modifier.weight(1f).padding(start = 12.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = if (notice != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val expandAll = collapsed.isNotEmpty()
                IconButton(onClick = { collapsed = if (expandAll) emptySet() else root.branchIds(1); view = null }) {
                    if (expandAll) Icon(Icons.Default.UnfoldMore, "모두 펼치기") else Icon(Icons.Default.UnfoldLess, "모두 접기")
                }
                IconButton(onClick = { view = null }) { Icon(Icons.Default.CenterFocusStrong, "화면에 맞추기") }
                IconButton(enabled = !sharing, onClick = {
                    sharing = true
                    scope.launch { try { shareMindMap(ctx, meeting, root) } finally { sharing = false } }
                }) { Icon(Icons.Default.Image, "이미지로 공유") }
                trailing()
            }
            Canvas(
                Modifier.fillMaxWidth().weight(1f).clipToBounds()
                    .semantics { contentDescription = "마인드맵: " + root.children.joinToString(", ") { "${it.text} ${it.descendants}개" } }
                    .pointerInput(root, wide) {
                        detectTransformGestures { centroid, pan, zoom, _ ->
                            val v = current()
                            val s = (v.scale * zoom).coerceIn(MIN_SCALE, MAX_SCALE)
                            view = View(s, centroid + pan - (centroid - v.offset) * (s / v.scale))
                        }
                    }
                    .pointerInput(root, wide) {
                        detectTapGestures { p ->
                            val v = current()
                            val m = (p - v.offset) / v.scale
                            val box = currentScene.layout.hit(m.x, m.y, 8 * density.density)
                            if (box != null && box.depth > 0 && box.node.children.isNotEmpty()) {
                                val next = if (box.node.id in collapsed) collapsed - box.node.id else collapsed + box.node.id
                                // 누른 노드가 화면에서 제자리에 있도록 다시 배치된 만큼 옮김
                                val moved = renderer.scene(root, next, wide).layout.boxes.first { it.node.id == box.node.id }
                                view = View(v.scale, v.offset + Offset(box.x - moved.x, box.y - moved.y) * v.scale)
                                collapsed = next
                            }
                        }
                    },
            ) {
                viewH = size.height
                val v = view ?: fit(scene.layout, size.width, size.height, density.density, wide)
                drawIntoCanvas {
                    val c = it.nativeCanvas
                    c.save(); c.translate(v.offset.x, v.offset.y); c.scale(v.scale, v.scale)
                    renderer.draw(c, scene)
                    c.restore()
                }
            }
        }
    }
}

private data class View(val scale: Float, val offset: Offset)

private const val MIN_SCALE = 0.2f
private const val MAX_SCALE = 3f

/** 전체가 보이게 맞추되 글자를 읽을 수 있는 배율 아래로는 줄이지 않는다 (넘치는 부분은 끌어서 봄) */
private fun fit(l: MindMapLayout, w: Float, h: Float, px: Float, wide: Boolean): View {
    val m = 16 * px
    // 접힌 노드 바깥쪽에 붙는 개수 배지 자리까지 포함
    val badge = 32 * px
    val x0 = l.boxes.minOf { if (it.collapsed && it.left) it.x - badge else it.x }
    val x1 = l.boxes.maxOf { if (it.collapsed && !it.left) it.x + it.w + badge else it.x + it.w }
    val s = minOf((w - 2 * m) / (x1 - x0), (h - 2 * m) / (l.maxY - l.minY)).coerceIn(0.6f, 1f)
    val fitsX = (x1 - x0) * s <= w - 2 * m + 1
    val fitsY = (l.maxY - l.minY) * s <= h - 2 * m + 1
    // 넘치면: 넓은 화면은 가운데 제목 중심, 휴대폰은 제목이 왼쪽 끝에 오게
    val x = if (fitsX) w / 2 - (x0 + x1) / 2 * s else if (wide) w / 2 else m - x0 * s
    val y = if (fitsY) h / 2 - (l.minY + l.maxY) / 2 * s else h / 2
    return View(s, Offset(x, y))
}

/** 모두 펼친 마인드맵을 PNG로 만들어 공유 (회의 폴더에 두어 회의를 지우면 함께 삭제) */
private suspend fun shareMindMap(ctx: Context, meeting: Meeting, root: MindMapNode) {
    try {
        val file = withContext(Dispatchers.Default) {
            val f = File(MeetingEngine.repo.dir(meeting.id), "mindmap.png")
            val bmp = MindMapRenderer.bitmap(root)
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
            f
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
        ctx.startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("image/png")
                .putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, meeting.title)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .apply { clipData = ClipData.newRawUri(null, uri) },
            "마인드맵 공유",
        ))
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) {   // 메모리 부족(OutOfMemoryError) 포함
        ErrorReporter.recordError(e)
        Toast.makeText(ctx, "마인드맵 이미지를 만들지 못했습니다", Toast.LENGTH_SHORT).show()
    }
}
