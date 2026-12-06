package com.meetingnote.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.meetingnote.app.MeetingEngine

/**
 * 회의 정보(제목·장소·참석자) 입력. 녹음 중에도, 상세 화면에서도 쓴다.
 * 장소·참석자는 회의록 머리말에 들어가고, 참석자 이름은 회의록을 만들 때 담당자·발언자 표기에 쓰인다.
 */
@Composable
fun MeetingInfoDialog(id: String, onDismiss: () -> Unit, onSaved: (attendeesChanged: Boolean) -> Unit = {}) {
    val repo = MeetingEngine.repo
    val meeting = remember(id) { repo.get(id) }
    if (meeting == null) {
        // 그리는 중에 상태를 바꾸지 않도록 효과로 닫는다
        LaunchedEffect(id) { onDismiss() }
        return
    }
    var title by remember { mutableStateOf(meeting.title) }
    var place by remember { mutableStateOf(meeting.place) }
    var attendees by remember { mutableStateOf(meeting.attendees) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("회의 정보") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("제목") })
                OutlinedTextField(place, { place = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("장소") },
                    placeholder = { Text("예: 3층 대회의실") })
                OutlinedTextField(attendees, { attendees = it }, Modifier.fillMaxWidth(), minLines = 2, label = { Text("참석자") },
                    placeholder = { Text("예: 김팀장, 이대리, 박주임") })
                Text(
                    "쉼표로 구분해 입력하세요. 장소·참석자는 회의록 머리말에 들어가고, 참석자 이름은 회의록을 만들 때 담당자·발언자 표기에 쓰입니다." +
                        if (meeting.hasMinutes) " 참석자를 바꾸면 회의록을 다시 만들지 물어봅니다." else "",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = title.isNotBlank(), onClick = {
                repo.updateInfo(id, title, place, attendees)
                onSaved(repo.get(id)?.attendees != meeting.attendees); onDismiss()
            }) { Text("저장") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } },
    )
}
