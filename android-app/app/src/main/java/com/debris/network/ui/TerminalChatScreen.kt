package com.debris.network.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.debris.network.core.PacketCodec

data class ChatLine(
    val id: String,
    val timestamp: String,
    val senderHex: String,
    val text: String,
    val hops: Int,
    val isSelf: Boolean,
    val isDm: Boolean = false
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
    val canSend = draft.isNotBlank() && !overLimit

    val submitMessage = {
        if (canSend) {
            onSend(draft.trim())
            draft = ""
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E12))
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        // Bitchat-style IRC Header
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "DEBRIS // #mesh",
                    color = Color(0xFF00FF88),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp,
                    modifier = Modifier.clickable {
                        panicTapCount += 1
                        if (panicTapCount >= 3) {
                            panicTapCount = 0
                            onPanicWipe()
                        }
                    }
                )
                Text(
                    text = "peers:$peerCount",
                    color = if (peerCount > 0) Color(0xFF00FF88) else Color(0xFF94A3B8),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "id:$localFingerprintHex  •  mode:$batteryTier  •  /dm <id> <msg>",
                color = Color(0xFF94A3B8),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp
            )
        }

        HorizontalDivider(color = Color(0xFF1E293B), thickness = 1.dp)

        // Message Feed
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(messages, key = { it.id }) { line ->
                val senderColor = when {
                    line.isDm -> Color(0xFFF59E0B)
                    line.isSelf -> Color(0xFF00FF88)
                    else -> Color(0xFF38BDF8)
                }
                val formatted = buildAnnotatedString {
                    withStyle(SpanStyle(color = Color(0xFF64748B))) {
                        append("[${line.timestamp}] ")
                    }
                    if (line.isDm) {
                        withStyle(SpanStyle(color = Color(0xFFF59E0B), fontWeight = FontWeight.Bold)) {
                            append("[DM] ")
                        }
                    }
                    withStyle(SpanStyle(color = senderColor, fontWeight = FontWeight.Bold)) {
                        append("<${line.senderHex.take(11)}> ")
                    }
                    withStyle(SpanStyle(color = Color(0xFFF8FAFC))) {
                        append(line.text)
                    }
                    withStyle(SpanStyle(color = Color(0xFF94A3B8))) {
                        append(" (h:${line.hops})")
                    }
                }
                Text(
                    text = formatted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 15.sp,
                    lineHeight = 22.sp
                )
            }
        }

        HorizontalDivider(color = Color(0xFF1E293B), thickness = 1.dp)

        // Input Bar with high-contrast SEND button & live 256B counter
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.weight(1f),
                placeholder = {
                    Text(
                        text = "message #mesh or /dm <id> <msg>...",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 14.sp,
                        color = Color(0xFF64748B)
                    )
                },
                textStyle = TextStyle(
                    color = Color(0xFFF8FAFC),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 15.sp
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color(0xFF00FF88),
                    unfocusedBorderColor = Color(0xFF475569),
                    cursorColor = Color(0xFF00FF88),
                    focusedContainerColor = Color(0xFF111827),
                    unfocusedContainerColor = Color(0xFF111827)
                ),
                shape = RoundedCornerShape(8.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submitMessage() }),
                singleLine = true
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "$utf8Bytes/${PacketCodec.MAX_PAYLOAD_BYTES}B",
                    color = if (overLimit) Color(0xFFEF4444) else Color(0xFF94A3B8),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    fontSize = 11.sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = submitMessage,
                    enabled = canSend,
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF00FF88),
                        contentColor = Color(0xFF0A0E12),
                        disabledContainerColor = Color(0xFF1E293B),
                        disabledContentColor = Color(0xFF64748B)
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Text(
                        text = "SEND",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                }
            }
        }
    }
}
