package com.debris.network.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.debris.network.R
import com.debris.network.ble.BleMeshService
import com.debris.network.core.PacketCodec

data class ChatLine(
    val id: String,
    val timestamp: String,
    val senderHex: String,
    val text: String,
    val hops: Int,
    val isSelf: Boolean,
    val isDm: Boolean = false,
    val groupChannel: String = ""
)

sealed interface SendTarget {
    data object MeshBroadcast : SendTarget
    data class DirectPeer(val peer: BleMeshService.VerifiedPeer) : SendTarget
    data class GroupChannel(val channel: String) : SendTarget
}

data class SlashCommand(val insert: String, val desc: String)

private val SLASH_COMMANDS = listOf(
    SlashCommand("/help", "List all commands & --help syntax"),
    SlashCommand("/name ", "Set name: /name Dinol | --edit | --help"),
    SlashCommand("/wall", "Switch wallpaper + theme: /wall [1-4] | --help"),
    SlashCommand("/join ", "Join encrypted group: /join <ch> <pass>"),
    SlashCommand("/leave ", "Leave group: /leave <ch>"),
    SlashCommand("/save ", "Save contact: /save <id> <name>"),
    SlashCommand("/dm ", "Encrypted DM: /dm <id> <msg>"),
    SlashCommand("/loc", "Share GPS coordinates (or /loc --help)"),
    SlashCommand("/sos", "Emergency SOS + battery (or /sos --help)")
)

data class WallpaperTheme(
    val id: Int,
    val name: String,
    val drawableRes: Int?,
    val accent: Color,
    val secondary: Color,
    val scrim: Color
)

val WALLPAPER_THEMES = listOf(
    WallpaperTheme(
        id = 1,
        name = "Crimson Wave",
        drawableRes = R.drawable.wall_crimson_wave,
        accent = Color(0xFFEF4444),
        secondary = Color(0xFFFCA5A5),
        scrim = Color(0xB3050507)
    ),
    WallpaperTheme(
        id = 2,
        name = "Cyber City",
        drawableRes = R.drawable.wall_cyber_city,
        accent = Color(0xFF00FF88),
        secondary = Color(0xFF38BDF8),
        scrim = Color(0xB80A0E12)
    ),
    WallpaperTheme(
        id = 3,
        name = "Sakura Pagoda",
        drawableRes = R.drawable.wall_sakura_pagoda,
        accent = Color(0xFFF472B6),
        secondary = Color(0xFF34D399),
        scrim = Color(0xBA0B0F17)
    ),
    WallpaperTheme(
        id = 4,
        name = "Pure Dark",
        drawableRes = null,
        accent = Color(0xFF00FF88),
        secondary = Color(0xFF38BDF8),
        scrim = Color(0xFF0A0E12)
    )
)

@Composable
fun TerminalChatScreen(
    localFingerprintHex: String,
    localNickname: String,
    peerCount: Int,
    batteryTier: String,
    locationEnabled: Boolean,
    onToggleLocation: () -> Unit,
    wallpaperIndex: Int,
    verifiedPeers: List<BleMeshService.VerifiedPeer>,
    joinedGroups: List<String>,
    sendTarget: SendTarget,
    onSelectTarget: (SendTarget) -> Unit,
    messages: List<ChatLine>,
    onSend: (String) -> Unit,
    onShareApk: () -> Unit,
    onOpenMapCoord: (String) -> Unit,
    onPanicWipe: () -> Unit
) {
    var draft by remember { mutableStateOf(TextFieldValue("")) }
    var panicTapCount by remember { mutableIntStateOf(0) }
    var showPanicConfirm by remember { mutableStateOf(false) }
    var showDrawPad by remember { mutableStateOf(false) }
    var showPlusMenu by remember { mutableStateOf(false) }

    val activeTheme = WALLPAPER_THEMES[wallpaperIndex.coerceIn(0, WALLPAPER_THEMES.lastIndex)]
    val maxBytes = when (sendTarget) {
        is SendTarget.MeshBroadcast -> PacketCodec.MAX_PAYLOAD_BYTES
        is SendTarget.DirectPeer -> PacketCodec.MAX_PAYLOAD_BYTES - 16
        is SendTarget.GroupChannel -> PacketCodec.MAX_PAYLOAD_BYTES - 20
    }
    val utf8Bytes = draft.text.toByteArray(Charsets.UTF_8).size
    val overLimit = utf8Bytes > maxBytes
    val canSend = draft.text.isNotBlank() && !overLimit

    val slashMatches = remember(draft.text) {
        if (draft.text.startsWith("/") && !draft.text.contains(" ")) {
            SLASH_COMMANDS.filter { it.insert.trim().startsWith(draft.text.lowercase()) }
        } else {
            emptyList()
        }
    }

    val submitMessage = {
        if (canSend) {
            onSend(draft.text.trim())
            draft = TextFieldValue("")
            showPlusMenu = false
        }
    }

    val selfLabel = if (localNickname.isNotBlank()) {
        "$localNickname#${localFingerprintHex.take(8)}"
    } else {
        localFingerprintHex.take(8)
    }

    if (showPanicConfirm) {
        AlertDialog(
            onDismissRequest = { showPanicConfirm = false },
            containerColor = Color(0xFF111827),
            titleContentColor = Color(0xFFEF4444),
            textContentColor = Color(0xFFE2E8F0),
            title = {
                Text("Confirm Panic Wipe", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
            },
            text = {
                Text(
                    "This permanently erases your keys, saved contacts, joined groups, and all chat history.",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showPanicConfirm = false
                        onPanicWipe()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                ) {
                    Text("WIPE ALL", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showPanicConfirm = false }) {
                    Text("Cancel", fontFamily = FontFamily.Monospace, color = Color(0xFF94A3B8))
                }
            }
        )
    }

    if (showDrawPad) {
        SketchPadDialog(
            accent = activeTheme.accent,
            onDismiss = { showDrawPad = false },
            onSendSketch = { brailleArt ->
                showDrawPad = false
                onSend(brailleArt)
            }
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E12))
    ) {
        // Selected Wallpaper Image + Theme Readability Scrim
        activeTheme.drawableRes?.let { resId ->
            Image(
                painter = painterResource(id = resId),
                contentDescription = activeTheme.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(activeTheme.scrim)
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            // Clean Header: DEBRIS
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "DEBRIS",
                        color = activeTheme.accent,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 20.sp,
                        letterSpacing = 1.5.sp,
                        modifier = Modifier.clickable {
                            panicTapCount += 1
                            if (panicTapCount >= 3) {
                                panicTapCount = 0
                                showPanicConfirm = true
                            }
                        }
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        HeaderPill(
                            label = if (locationEnabled) "LOC ON" else "LOC OFF",
                            color = if (locationEnabled) activeTheme.accent else Color(0xFF94A3B8),
                            onClick = onToggleLocation
                        )
                        HeaderPill(
                            label = "Share",
                            color = activeTheme.secondary,
                            onClick = onShareApk
                        )
                        Text(
                            text = "p:$peerCount",
                            color = if (peerCount > 0) activeTheme.accent else Color(0xFFCBD5E1),
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "you:$selfLabel  •  $batteryTier  •  type /help",
                    color = Color(0xFFCBD5E1),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            }

            // Target switcher shown only when groups or peers exist
            if (joinedGroups.isNotEmpty() || verifiedPeers.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = sendTarget is SendTarget.MeshBroadcast,
                        onClick = { onSelectTarget(SendTarget.MeshBroadcast) },
                        label = { Text("All", fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = activeTheme.accent,
                            selectedLabelColor = Color(0xFF0A0E12),
                            containerColor = Color(0xCC111827),
                            labelColor = Color(0xFFCBD5E1)
                        )
                    )
                    joinedGroups.forEach { ch ->
                        FilterChip(
                            selected = sendTarget is SendTarget.GroupChannel && sendTarget.channel == ch,
                            onClick = { onSelectTarget(SendTarget.GroupChannel(ch)) },
                            label = { Text("#$ch", fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Color(0xFFA855F7),
                                selectedLabelColor = Color(0xFF0A0E12),
                                containerColor = Color(0xCC111827),
                                labelColor = Color(0xFFD8B4FE)
                            )
                        )
                    }
                    verifiedPeers.forEach { peer ->
                        val label = if (peer.nickname.isNotBlank()) {
                            peer.nickname
                        } else {
                            peer.fpHex.take(8)
                        }
                        FilterChip(
                            selected = sendTarget is SendTarget.DirectPeer && sendTarget.peer.fpHex == peer.fpHex,
                            onClick = { onSelectTarget(SendTarget.DirectPeer(peer)) },
                            label = { Text("DM $label", fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Color(0xFFF59E0B),
                                selectedLabelColor = Color(0xFF0A0E12),
                                containerColor = Color(0xCC111827),
                                labelColor = activeTheme.secondary
                            )
                        )
                    }
                }
            }

            HorizontalDivider(color = Color(0x66475569), thickness = 1.dp)

            // Message Feed
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(messages, key = { it.id }) { line ->
                    val isGeo = line.text.startsWith("[LOC]") || line.text.startsWith("[SOS]")
                    val senderColor = when {
                        line.text.startsWith("[SOS]") -> Color(0xFFEF4444)
                        line.isDm -> Color(0xFFF59E0B)
                        line.groupChannel.isNotEmpty() -> Color(0xFFA855F7)
                        line.isSelf -> activeTheme.accent
                        else -> activeTheme.secondary
                    }
                    val formatted = buildAnnotatedString {
                        withStyle(SpanStyle(color = Color(0xFF94A3B8))) {
                            append("[${line.timestamp}] ")
                        }
                        if (line.isDm) {
                            withStyle(SpanStyle(color = Color(0xFFF59E0B), fontWeight = FontWeight.Bold)) {
                                append("DM ")
                            }
                        } else if (line.groupChannel.isNotEmpty()) {
                            withStyle(SpanStyle(color = Color(0xFFA855F7), fontWeight = FontWeight.Bold)) {
                                append("#${line.groupChannel} ")
                            }
                        }
                        withStyle(SpanStyle(color = senderColor, fontWeight = FontWeight.Bold)) {
                            append("<${line.senderHex}> ")
                        }
                        if (line.text.contains('\n')) append('\n')
                        withStyle(
                            SpanStyle(
                                color = if (isGeo) activeTheme.secondary else Color(0xFFF8FAFC)
                            )
                        ) {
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
                        lineHeight = 21.sp,
                        modifier = if (isGeo) {
                            Modifier.clickable { onOpenMapCoord(line.text) }
                        } else {
                            Modifier
                        }
                    )
                }
            }

            // Slash Command Auto-Suggestions
            AnimatedVisibility(visible = slashMatches.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp)
                        .background(Color(0xE6111827), RoundedCornerShape(8.dp))
                        .border(1.dp, activeTheme.accent.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                        .padding(vertical = 4.dp)
                ) {
                    slashMatches.forEach { cmd ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    draft = TextFieldValue(
                                        text = cmd.insert,
                                        selection = TextRange(cmd.insert.length)
                                    )
                                }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = cmd.insert.trim(),
                                color = activeTheme.accent,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                            Text(
                                text = cmd.desc,
                                color = Color(0xFFCBD5E1),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }

            // Expandable "+" Tool Menu (Draw, Location, SOS — Wallpaper moved to /wall)
            AnimatedVisibility(visible = showPlusMenu) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MenuPill("Draw", activeTheme.secondary) {
                        showPlusMenu = false
                        showDrawPad = true
                    }
                    MenuPill("Location", if (locationEnabled) activeTheme.accent else Color(0xFFCBD5E1)) {
                        showPlusMenu = false
                        onSend("/loc")
                    }
                    MenuPill("SOS", if (locationEnabled) Color(0xFFEF4444) else Color(0xFFCBD5E1)) {
                        showPlusMenu = false
                        onSend("/sos")
                    }
                }
            }

            HorizontalDivider(color = Color(0x66475569), thickness = 1.dp)

            // Input Bar with "+" Button, Text Field, and Theme-Colored SEND Button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val hintText = when (sendTarget) {
                    is SendTarget.MeshBroadcast -> "message or /help..."
                    is SendTarget.DirectPeer -> "DM ${sendTarget.peer.nickname.ifBlank { sendTarget.peer.fpHex.take(8) }}..."
                    is SendTarget.GroupChannel -> "message #${sendTarget.channel}..."
                }
                val accentColor = when (sendTarget) {
                    is SendTarget.MeshBroadcast -> activeTheme.accent
                    is SendTarget.DirectPeer -> Color(0xFFF59E0B)
                    is SendTarget.GroupChannel -> Color(0xFFA855F7)
                }

                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .background(
                            if (showPlusMenu) accentColor else Color(0xCC111827),
                            RoundedCornerShape(8.dp)
                        )
                        .border(1.dp, Color(0xFF475569), RoundedCornerShape(8.dp))
                        .clickable { showPlusMenu = !showPlusMenu },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (showPlusMenu) "×" else "+",
                        color = if (showPlusMenu) Color(0xFF0A0E12) else Color(0xFFF8FAFC),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 20.sp
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            text = hintText,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.sp,
                            color = Color(0xFF94A3B8)
                        )
                    },
                    textStyle = TextStyle(
                        color = Color(0xFFF8FAFC),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 15.sp
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = accentColor,
                        unfocusedBorderColor = Color(0xFF475569),
                        cursorColor = accentColor,
                        focusedContainerColor = Color(0xCC111827),
                        unfocusedContainerColor = Color(0xCC111827)
                    ),
                    shape = RoundedCornerShape(8.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submitMessage() }),
                    singleLine = true
                )

                Spacer(modifier = Modifier.width(8.dp))

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "$utf8Bytes/${maxBytes}B",
                        color = if (overLimit) Color(0xFFEF4444) else Color(0xFFCBD5E1),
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
                            containerColor = accentColor,
                            contentColor = Color(0xFF0A0E12),
                            disabledContainerColor = Color(0xCC1E293B),
                            disabledContentColor = Color(0xFF94A3B8)
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Text(
                            text = when (sendTarget) {
                                is SendTarget.MeshBroadcast -> "SEND"
                                is SendTarget.DirectPeer -> "DM"
                                is SendTarget.GroupChannel -> "GRP"
                            },
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HeaderPill(label: String, color: Color, onClick: () -> Unit) {
    Text(
        text = label,
        color = color,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        modifier = Modifier
            .background(Color(0xCC111827), RoundedCornerShape(6.dp))
            .border(1.dp, Color(0xFF334155), RoundedCornerShape(6.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 4.dp)
    )
}

@Composable
private fun MenuPill(label: String, color: Color, onClick: () -> Unit) {
    Text(
        text = label,
        color = color,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp,
        modifier = Modifier
            .background(Color(0xE6111827), RoundedCornerShape(8.dp))
            .border(1.dp, Color(0xFF475569), RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp)
    )
}

@Composable
private fun SketchPadDialog(accent: Color, onDismiss: () -> Unit, onSendSketch: (String) -> Unit) {
    val gridW = 32
    val gridH = 16
    val pixels = remember { mutableStateListOf<Boolean>().apply { repeat(gridW * gridH) { add(false) } } }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF111827),
        titleContentColor = accent,
        title = {
            Text("Micro-Sketchpad (195B)", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp)
                        .background(Color(0xFF0A0E12), RoundedCornerShape(6.dp))
                        .border(1.dp, Color(0xFF334155), RoundedCornerShape(6.dp))
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                val x = ((offset.x / size.width) * gridW).toInt().coerceIn(0, gridW - 1)
                                val y = ((offset.y / size.height) * gridH).toInt().coerceIn(0, gridH - 1)
                                pixels[y * gridW + x] = true
                            }
                        }
                        .pointerInput(Unit) {
                            detectDragGestures { change, _ ->
                                val x = ((change.position.x / size.width) * gridW).toInt().coerceIn(0, gridW - 1)
                                val y = ((change.position.y / size.height) * gridH).toInt().coerceIn(0, gridH - 1)
                                pixels[y * gridW + x] = true
                            }
                        }
                ) {
                    val cellW = size.width / gridW
                    val cellH = size.height / gridH
                    for (y in 0 until gridH) {
                        for (x in 0 until gridW) {
                            if (pixels[y * gridW + x]) {
                                drawRect(
                                    color = accent,
                                    topLeft = Offset(x * cellW, y * cellH),
                                    size = Size(cellW, cellH)
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Draw with finger • fits in 1 BLE packet",
                    color = Color(0xFF94A3B8),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSendSketch(AsciiMediaCodec.brailleGridToString(pixels.toBooleanArray())) },
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color(0xFF0A0E12))
            ) {
                Text("SEND", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { for (i in pixels.indices) pixels[i] = false }) {
                    Text("Clear", fontFamily = FontFamily.Monospace, color = Color(0xFF94A3B8))
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel", fontFamily = FontFamily.Monospace, color = Color(0xFF94A3B8))
                }
            }
        }
    )
}
