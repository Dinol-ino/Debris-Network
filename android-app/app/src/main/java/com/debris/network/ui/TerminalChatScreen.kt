package com.debris.network.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.debris.network.core.PacketCodec

data class ChatLine(
    val id: String,
    val timestamp: String,
    val senderHex: String,
    val text: String,
    val hops: Int,
    val isSelf: Boolean
)

@Composable
fun TerminalChatScreen(
    localFingerprintHex: String,
    peerCount: Int,
    batteryTier: String,
    messages: List<ChatLine>,
    onSend: (String) -> Unit,
    onPanicWipe: () -> Unit
) {
    var draft by remember { mutableStateOf("") }
    var panicTapCount by remember { mutableIntStateOf(0) }

    val utf8Bytes = draft.toByteArray(Charsets.UTF_8).size
    val overLimit = utf8Bytes > PacketCodec.MAX_PAYLOAD_BYTES

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E12))
            .padding(12.dp)
    ) {
        // Bitchat-style IRC Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "DEBRIS // #mesh",
                color = Color(0xFF00FF88),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                modifier = Modifier.clickable {
                    panicTapCount += 1
                    if (panicTapCount >= 3) {
                        panicTapCount = 0
                        onPanicWipe()
                    }
                }
            )
            Text(
                text = "id:$localFingerprintHex | peers:$peerCount | $batteryTier",
                color = Color(0xFF94A3B8),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp
            )
        }

        HorizontalDivider(color = Color(0xFF1E293B))

        // Message Feed
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(messages, key = { it.id }) { line ->
                val senderColor = if (line.isSelf) Color(0xFF00FF88) else Color(0xFF38BDF8)
                Text(
                    text = "[${line.timestamp}] <${line.senderHex}> ${line.text} (h:${line.hops})",
                    color = if (line.isSelf) Color(0xFFE2E8F0) else Color(0xFFCBD5E1),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp
                )
            }
        }

        HorizontalDivider(color = Color(0xFF1E293B))

        // Input Bar with 256-byte live counter
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.weight(1f),
                placeholder = {
                    Text("message #mesh...", fontFamily = FontFamily.Monospace, color = Color(0xFF64748B))
                },
                textStyle = LocalTextStyle.current.copy(
                    color = Color(0xFFE2E8F0),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp
                ),
                singleLine = true
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = "$utf8Bytes/${PacketCodec.MAX_PAYLOAD_BYTES}B",
                    color = if (overLimit) Color(0xFFEF4444) else Color(0xFF94A3B8),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
                Button(
                    onClick = {
                        if (draft.isNotBlank() && !overLimit) {
                            onSend(draft.trim())
                            draft = ""
                        }
                    },
                    enabled = draft.isNotBlank() && !overLimit
                ) {
                    Text("TX", fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

