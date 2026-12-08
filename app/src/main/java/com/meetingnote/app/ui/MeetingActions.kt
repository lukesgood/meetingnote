package com.meetingnote.app.ui

import android.content.Context
import android.content.Intent
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.meetingnote.app.Meeting
import com.meetingnote.app.MeetingEngine
import com.meetingnote.app.formatTime

/**
 * 회의록 공유: 머리말(일시·장소·참석자, 앱이 회의 정보로 채움) + 회의록 + 녹취록.
 * 상세 화면과 홈 카드 길게 누르기 메뉴에서 같이 쓴다.
 */
fun shareMeeting(ctx: Context, meeting: Meeting) {
    val repo = MeetingEngine.repo
    val minutes = repo.loadMinutes(meeting.id)
    val text = buildString {
        appendLine(repo.minutesDocument(meeting, minutes, en = MeetingEngine.settings.minutesLang == "en"))
        appendLine(); appendLine("---"); appendLine("## 녹취록")
        repo.loadTranscript(meeting.id).forEach {
            appendLine("[${formatTime(it.startMs)}] ${it.text}")
            it.translation?.let { tr -> appendLine("    → $tr") }
        }
    }
    ctx.startActivity(Intent.createChooser(
        Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, meeting.title).putExtra(Intent.EXTRA_TEXT, text),
        "회의록 공유",
    ))
}

/**
 * 참석자를 바꾼 뒤 회의록을 다시 만들지 묻는다.
 * 참석자 이름은 회의록을 만들 때만 본문에 반영되기 때문 (머리말에는 바로 반영됨).
 */
@Composable
fun RemakeMinutesDialog(id: String, onDismiss: () -> Unit, onStarted: () -> Unit) {
    val engine by MeetingEngine.state.collectAsState()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("회의록 다시 만들기") },
        text = { Text("참석자가 바뀌었습니다. 머리말에는 바로 반영되지만, 본문의 담당자·발언자 이름은 회의록을 다시 만들어야 반영됩니다. 직접 고친 내용은 새 회의록으로 바뀝니다.") },
        confirmButton = {
            TextButton(enabled = !engine.busy, onClick = { onDismiss(); MeetingEngine.summarize(id); onStarted() }) { Text("다시 만들기") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("나중에") } },
    )
}

/** 회의 삭제 확인 */
@Composable
fun DeleteMeetingDialog(onDismiss: () -> Unit, onConfirm: () -> Unit, enabled: Boolean = true) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("회의 삭제") },
        text = { Text("녹음, 녹취록, 회의록이 모두 삭제됩니다.") },
        confirmButton = { TextButton(enabled = enabled, onClick = onConfirm) { Text("삭제") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } },
    )
}
