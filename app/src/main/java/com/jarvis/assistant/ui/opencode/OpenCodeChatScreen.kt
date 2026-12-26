package com.jarvis.assistant.ui.opencode

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.opencode.BootstrapState
import com.jarvis.assistant.opencode.OpenCodeClient
import com.jarvis.assistant.opencode.OpenCodeMessage
import com.jarvis.assistant.opencode.OpenCodeRuntimeManager
import com.jarvis.assistant.opencode.RuntimeStatus
import com.jarvis.assistant.ui.theme.JarvisTypography
import com.jarvis.assistant.ui.theme.LocalJarvisPalette
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
fun OpenCodeChatScreen(
    runtimeManager: OpenCodeRuntimeManager,
    client: OpenCodeClient,
    onBack: () -> Unit
) {
    val palette = LocalJarvisPalette.current
    val onePx = with(LocalDensity.current) { 1.toDp() }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val runtimeStatus by runtimeManager.status.collectAsState()
    val bootstrapState by runtimeManager.bootstrap.state.collectAsState()
    val bootstrapProgress by runtimeManager.bootstrap.progress.collectAsState()
    val logs by runtimeManager.logs.collectAsState()

    var serverUrl by remember { mutableStateOf(runtimeManager.baseUrl) }
    var sessionId by remember { mutableStateOf<String?>(null) }
    var showRuntimePanel by remember { mutableStateOf(false) }
    var inputText by remember { mutableStateOf("") }
    var isSending by remember { mutableStateOf(false) }

    val messages = remember {
        mutableStateListOf(
            OpenCodeMessage(
                id = UUID.randomUUID().toString(),
                role = "system",
                content = "OpenCode AI ready. Tap 'server' to start the local runtime or connect to $serverUrl."
            )
        )
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    fun sendCurrentMessage() {
        val text = inputText.trim()
        if (text.isEmpty() || isSending) return
        inputText = ""
        isSending = true

        messages.add(
            OpenCodeMessage(
                id = UUID.randomUUID().toString(),
                role = "user",
                content = text
            )
        )

        val assistantId = UUID.randomUUID().toString()
        messages.add(
            OpenCodeMessage(
                id = assistantId,
                role = "assistant",
                content = "",
                isStreaming = true
            )
        )

        scope.launch {
            val activeSession = sessionId ?: run {
                val created = client.createSession(serverUrl)
                if (created.isFailure) {
                    val idx = messages.indexOfFirst { it.id == assistantId }
                    if (idx >= 0) {
                        messages[idx] = messages[idx].copy(
                            role = "system",
                            content = "Cannot reach OpenCode server at $serverUrl.\n${created.exceptionOrNull()?.message.orEmpty()}",
                            isStreaming = false
                        )
                    }
                    isSending = false
                    return@launch
                }
                created.getOrThrow().also { sessionId = it }
            }

            client.sendMessage(
                baseUrl = serverUrl,
                sessionId = activeSession,
                text = text,
                onChunk = { chunk ->
                    val idx = messages.indexOfFirst { it.id == assistantId }
                    if (idx >= 0) {
                        messages[idx] = messages[idx].copy(
                            content = messages[idx].content + chunk
                        )
                    }
                },
                onError = { err ->
                    val idx = messages.indexOfFirst { it.id == assistantId }
                    if (idx >= 0) {
                        messages[idx] = messages[idx].copy(
                            role = "system",
                            content = "Error: $err",
                            isStreaming = false
                        )
                    }
                    isSending = false
                },
                onDone = {
                    val idx = messages.indexOfFirst { it.id == assistantId }
                    if (idx >= 0) {
                        val existing = messages[idx]
                        messages[idx] = existing.copy(
                            content = existing.content.ifBlank { "(no response)" },
                            isStreaming = false
                        )
                    }
                    isSending = false
                }
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
            .safeDrawingPadding()
            .imePadding()
    ) {
        // Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .border(onePx, palette.divider)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "← back",
                style = JarvisTypography.statusMono,
                color = palette.secondary,
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onBack
                    )
                    .padding(end = 12.dp, top = 2.dp, bottom = 2.dp)
            )

            Text(
                text = "opencode ai",
                style = JarvisTypography.statusMono,
                color = palette.primary
            )

            val statusLabel = when (runtimeStatus) {
                RuntimeStatus.RUNNING -> "server:on"
                RuntimeStatus.STARTING -> "starting..."
                RuntimeStatus.MISSING_BINARY -> "no binary"
                RuntimeStatus.ERROR -> "error"
                RuntimeStatus.STOPPED -> "server"
            }

            Text(
                text = statusLabel,
                style = JarvisTypography.statusMono,
                color = if (runtimeStatus == RuntimeStatus.RUNNING) palette.primary else palette.secondary,
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        showRuntimePanel = !showRuntimePanel
                    }
                    .padding(start = 12.dp, top = 2.dp, bottom = 2.dp)
            )
        }

        // Expandable Runtime / Localhost Server Panel
        AnimatedVisibility(visible = showRuntimePanel) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.background)
                    .border(onePx, palette.divider)
                    .padding(14.dp)
            ) {
                Text(
                    text = "localhost server url",
                    style = JarvisTypography.statusMono,
                    color = palette.secondary
                )
                Spacer(modifier = Modifier.height(6.dp))
                BasicTextField(
                    value = serverUrl,
                    onValueChange = { serverUrl = it },
                    textStyle = JarvisTypography.statusMono.copy(color = palette.primary),
                    cursorBrush = SolidColor(palette.primary),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(onePx, palette.divider)
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                )

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (runtimeStatus == RuntimeStatus.RUNNING || runtimeStatus == RuntimeStatus.STARTING) {
                            "[ stop server ]"
                        } else {
                            "[ start server ]"
                        },
                        style = JarvisTypography.statusMono,
                        color = palette.primary,
                        modifier = Modifier
                            .clickable {
                                if (runtimeStatus == RuntimeStatus.RUNNING || runtimeStatus == RuntimeStatus.STARTING) {
                                    runtimeManager.stopServer()
                                } else {
                                    runtimeManager.startServer()
                                }
                            }
                            .padding(vertical = 4.dp)
                    )

                    Text(
                        text = "[ clear logs ]",
                        style = JarvisTypography.statusMono,
                        color = palette.secondary,
                        modifier = Modifier
                            .clickable { runtimeManager.clearLogs() }
                            .padding(vertical = 4.dp)
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                val envLabel = when (bootstrapState) {
                    BootstrapState.READY -> "linux env: ready"
                    BootstrapState.DOWNLOADING -> "downloading ${(bootstrapProgress * 100).toInt()}%"
                    BootstrapState.EXTRACTING -> "extracting..."
                    BootstrapState.ERROR -> "[ retry linux env ]"
                    BootstrapState.NOT_INSTALLED -> "[ download linux env ]"
                }

                Text(
                    text = envLabel,
                    style = JarvisTypography.statusMono,
                    color = if (bootstrapState == BootstrapState.READY) palette.primary else palette.secondary,
                    modifier = Modifier
                        .clickable(
                            enabled = bootstrapState == BootstrapState.NOT_INSTALLED || bootstrapState == BootstrapState.ERROR
                        ) {
                            runtimeManager.installLinuxEnv()
                        }
                        .padding(vertical = 4.dp)
                )

                if (logs.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 140.dp)
                            .border(onePx, palette.divider)
                            .padding(8.dp)
                    ) {
                        logs.takeLast(8).forEach { line ->
                            Text(
                                text = line,
                                style = JarvisTypography.statusMono,
                                color = palette.secondary,
                                maxLines = 2
                            )
                        }
                    }
                }
            }
        }

        // Messages list
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(messages, key = { it.id }) { msg ->
                val isUser = msg.role == "user"
                val isSystem = msg.role == "system"
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = if (isUser) Alignment.CenterEnd else Alignment.CenterStart
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth(if (isSystem) 1f else 0.88f)
                            .border(
                                width = onePx,
                                color = if (isUser) palette.primary else palette.divider
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = when (msg.role) {
                                "user" -> "you"
                                "assistant" -> if (msg.isStreaming) "opencode ..." else "opencode"
                                else -> "system"
                            },
                            style = JarvisTypography.statusMono,
                            color = palette.secondary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = msg.content.ifEmpty { if (msg.isStreaming) "..." else "" },
                            style = JarvisTypography.bodyLight,
                            color = if (isSystem) palette.secondary else palette.primary
                        )
                    }
                }
            }
        }

        // Bottom input bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .border(onePx, palette.divider)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = inputText,
                onValueChange = { inputText = it },
                textStyle = JarvisTypography.bodyLight.copy(color = palette.primary),
                cursorBrush = SolidColor(palette.primary),
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 6.dp),
                decorationBox = { inner ->
                    if (inputText.isEmpty()) {
                        Text(
                            text = "ask opencode ai...",
                            style = JarvisTypography.bodyLight,
                            color = palette.secondary
                        )
                    }
                    inner()
                }
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = if (isSending) "..." else "send",
                style = JarvisTypography.statusMono,
                color = if (inputText.isNotBlank() && !isSending) palette.primary else palette.secondary,
                modifier = Modifier
                    .clickable(enabled = inputText.isNotBlank() && !isSending) {
                        sendCurrentMessage()
                    }
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            )
        }
    }
}
