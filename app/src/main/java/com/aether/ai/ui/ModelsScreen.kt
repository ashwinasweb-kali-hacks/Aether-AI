package com.aether.ai.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.ai.chat.ChatUiState
import com.aether.ai.chat.ChatViewModel
import com.aether.ai.di.AppContainer
import com.aether.ai.engine.LocalModel
import com.aether.ai.engine.SamplingParams
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ModelsScreen(container: AppContainer, state: ChatUiState, onBack: () -> Unit, vm: ChatViewModel) {
    val colors = LocalAetherColors.current
    val scope = rememberCoroutineScope()
    val live by com.aether.ai.live.LiveSession.state.collectAsState()
    var experimental by remember { mutableStateOf<LocalModel?>(null) }
    var models by remember { mutableStateOf(container.modelManager.list()) }
    var importing by remember { mutableStateOf(false) }
    var importProgress by remember { mutableStateOf(0f) }
    var confirmDelete by remember { mutableStateOf<LocalModel?>(null) }
    var ctx by remember { mutableStateOf(container.settings.contextLength.toFloat()) }
    var threads by remember { mutableStateOf(if (container.settings.threads > 0) container.settings.threads.toFloat() else vm.engineThreads().toFloat()) }
    var benchmark by remember { mutableStateOf(container.db.getKv("benchmark_last")) }
    var benchRunning by remember { mutableStateOf(false) }

    fun refresh() {
        models = container.modelManager.list()
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                importing = true
                importProgress = 0f
                val res = container.modelManager.import(uri, null) { p -> importProgress = p }
                importing = false
                refresh()
                if (res.isFailure) {
                    container.db.putKv("last_import_error", res.exceptionOrNull()?.message ?: "import failed")
                }
            }
        }
    }

    Column(Modifier.fillMaxSize().background(colors.background)) {
        ScreenHeader("Models", onBack)
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)
        ) {
            // Engine state
            Surface(
                color = colors.surface,
                shape = RoundedCornerShape(18.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(10.dp).clip(RoundedCornerShape(50))
                                .background(
                                    when {
                                        state.modelLoaded -> colors.success
                                        state.loadingModel -> colors.warning
                                        else -> colors.textTertiary
                                    }
                                )
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                state.activeModelName.ifBlank { "No model loaded" },
                                color = colors.textPrimary,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                when {
                                    state.loadingModel -> "Loading ${(state.loadProgress * 100).toInt()}%"
                                    state.modelLoaded -> buildString {
                                        val info = state.modelInfo
                                        if (info != null) {
                                            append("${info.nParams}B · ${info.nLayer} layers · embd ${info.nEmbd}")
                                            append(if (info.vision) " · vision" else " · text only")
                                        }
                                    }
                                    else -> "Idle — loading keeps the model in RAM"
                                },
                                color = colors.textTertiary,
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                    if (state.loadingModel) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { state.loadProgress },
                            modifier = Modifier.fillMaxWidth(),
                            color = colors.accent,
                            trackColor = colors.outline
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { vm.reloadModel() },
                            enabled = !state.loadingModel,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent.copy(alpha = 0.16f),
                                contentColor = colors.accent
                            )
                        ) { Text(if (state.modelLoaded) "Reload" else "Load") }
                        OutlinedButton(
                            onClick = { vm.unloadModel() },
                            enabled = state.modelLoaded,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.textSecondary)
                        ) { Text("Unload") }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    benchRunning = true
                                    val engine = container.engine
                                    val t0 = System.currentTimeMillis()
                                    val sb = StringBuilder()
                                    val res = withContext(Dispatchers.Default) {
                                        val prompt = engine.applyTemplate(
                                            listOf(
                                                "system" to "You are a concise assistant.",
                                                "user" to "Write one short paragraph about the sea."
                                            ),
                                            addAssistant = true
                                        )
                                        engine.generate(prompt, SamplingParams(temperature = 0.7f, maxTokens = 96)) { sb.append(it) }
                                    }
                                    val wall = System.currentTimeMillis() - t0
                                    benchmark = res.getOrNull()?.let { s ->
                                        "%.1f tok/s · %d tokens in %d ms · prompt %d tok · %s".format(
                                            s.tokensPerSecond, s.genTokens, s.genMs.toInt(), s.promptTokens, s.stop
                                        ) + " · wall ${wall} ms"
                                    } ?: "benchmark failed: ${res.exceptionOrNull()?.message}"
                                    container.db.putKv("benchmark_last", benchmark!!)
                                    benchRunning = false
                                }
                            },
                            enabled = state.modelLoaded && !benchRunning && !state.isGenerating && !live.active,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.textSecondary)
                        ) { Text(if (benchRunning) "Running…" else "Benchmark") }
                    }
                    benchmark?.let {
                        Spacer(Modifier.height(10.dp))
                        Text(it, color = colors.textTertiary, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            Spacer(Modifier.height(18.dp))
            SectionLabel("Installed files")
            Spacer(Modifier.height(6.dp))
            if (models.isEmpty()) {
                Surface(
                    color = colors.surface,
                    shape = RoundedCornerShape(14.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "No GGUF files yet. Import a chat model (2–4 GB), optionally a vision projector (mmproj) and an embedding model.",
                        modifier = Modifier.padding(14.dp),
                        color = colors.textTertiary,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
            models.forEach { m ->
                val active = state.activeModelName == m.file.name
                Surface(
                    color = colors.surface,
                    shape = RoundedCornerShape(14.dp),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp, if (active) colors.accent.copy(alpha = 0.5f) else colors.outline
                    ),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            when (m.kind) {
                                LocalModel.Kind.CHAT -> Icons.Outlined.Memory
                                LocalModel.Kind.VISION_PROJECTOR -> Icons.Outlined.Visibility
                                LocalModel.Kind.EMBEDDER -> Icons.Outlined.Hub
                                else -> Icons.Outlined.InsertDriveFile
                            },
                            contentDescription = null,
                            tint = if (active) colors.accent else colors.textSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                m.displayName,
                                color = colors.textPrimary,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${kindLabel(m.kind)} · ${"%.2f".format(m.sizeBytes / 1_000_000_000.0)} GB",
                                color = colors.textTertiary,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        if (m.kind == LocalModel.Kind.CHAT) {
                            TextButton(
                                onClick = { experimental = m }, enabled = !state.loadingModel && !state.isGenerating && !active
                            ) { Text(if (active) "Active" else "Use", color = if (active) colors.success else colors.accent) }
                        }
                        IconButton(onClick = { confirmDelete = m }, enabled = !container.modelManager.isOriginal(m) && !active && !state.loadingModel) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete", tint = colors.textTertiary, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { importer.launch(arrayOf("*/*")) },
                enabled = !importing,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.surfaceHigh,
                    contentColor = colors.textPrimary
                )
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (importing) "Importing ${(importProgress * 100).toInt()}%" else "Import GGUF file")
            }
            if (importing) {
                LinearProgressIndicator(
                    progress = { importProgress },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    color = colors.accent,
                    trackColor = colors.outline
                )
            }

            Spacer(Modifier.height(20.dp))
            SectionLabel("Runtime")
            Spacer(Modifier.height(6.dp))
            Surface(
                color = colors.surface,
                shape = RoundedCornerShape(14.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Context length", color = colors.textSecondary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Text("${ctx.toInt()}", color = colors.accent, style = MaterialTheme.typography.labelMedium)
                    }
                    Slider(
                        value = ctx,
                        onValueChange = { ctx = it },
                        onValueChangeFinished = { container.settings.contextLength = ctx.toInt() },
                        valueRange = 2048f..8192f,
                        steps = 5,
                        colors = SliderDefaults.colors(thumbColor = colors.accent, activeTrackColor = colors.accent, inactiveTrackColor = colors.outline)
                    )
                    Text(
                        "Longer context uses more RAM. Applies after reload.",
                        color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("CPU threads", color = colors.textSecondary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Text("${threads.toInt()}", color = colors.accent, style = MaterialTheme.typography.labelMedium)
                    }
                    Slider(
                        value = threads,
                        onValueChange = { threads = it },
                        onValueChangeFinished = { container.settings.threads = threads.toInt() },
                        valueRange = 2f..8f,
                        steps = 5,
                        colors = SliderDefaults.colors(thumbColor = colors.accent, activeTrackColor = colors.accent, inactiveTrackColor = colors.outline)
                    )
                    OutlinedButton(
                        enabled = !state.loadingModel && !state.isGenerating,
                        onClick = { container.modelManager.restoreOriginal(); vm.reloadModel() }
                    ) { Text("Restore original model") }
                }
            }

            Spacer(Modifier.height(16.dp))
            SectionLabel("Backend")
            Spacer(Modifier.height(6.dp))
            Surface(
                color = colors.surface,
                shape = RoundedCornerShape(14.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    container.modelManager.initializedMs?.let { InfoRow("Initialization", "${it} ms") }
                    val memory = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
                    InfoRow("Process RAM (PSS)", "${memory.totalPss / 1024} MB")
                    Text("CPU only in this build", color = colors.textPrimary, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "llama.cpp ${com.aether.ai.engine.NativeBridge.nativeVersion()} compiled for arm64-v8a with NEON, dotprod and i8mm. " +
                            "A Vulkan backend is not included, so the GPU is not used. Enable it only after a real benchmark shows a gain.",
                        color = colors.textTertiary, style = MaterialTheme.typography.labelMedium
                    )
                    Text(":${container.modelManager.modelsDir.absolutePath}", color = colors.textTertiary, style = MaterialTheme.typography.labelSmall)
                    Text(
                        "Free space: %.1f GB".format(container.modelManager.freeSpaceBytes() / 1_000_000_000.0),
                        color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            SectionLabel("Vision & memory models")
            Spacer(Modifier.height(6.dp))
            val projector = container.modelManager.findDefaultProjector(container.modelManager.findDefaultChat())
            val embedder = container.modelManager.findDefaultEmbedder()
            InfoRow("Vision projector", projector?.name ?: "not installed (text only)")
            InfoRow("Embedding model", embedder?.name ?: "not installed (lexical memory only)")
            Spacer(Modifier.height(30.dp))
        }
    }

    experimental?.let { model ->
        AlertDialog(
            onDismissRequest = { experimental = null },
            title = { Text("Test experimental model?") },
            text = { Text(model.displayName + " will be used only while Developer Mode is enabled.") },
            confirmButton = {
                TextButton(onClick = {
                    container.modelManager.activate(model.file, container.modelManager.findDefaultProjector(model.file), model.file.name)
                    vm.reloadModel()
                    experimental = null
                }) { Text("Use in Developer Mode") }
            },
            dismissButton = { TextButton(onClick = { experimental = null }) { Text("Cancel") } }
        )
    }
    if (confirmDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete file?") },
            text = { Text("${confirmDelete!!.displayName} will be removed from this device.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        container.modelManager.delete(confirmDelete!!)
                        if (confirmDelete!!.file.name == state.activeModelName) vm.unloadModel()
                        confirmDelete = null
                        refresh()
                    }
                }) { Text("Delete", color = colors.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
            containerColor = colors.surfaceHigh
        )
    }
}

@Composable
fun ScreenHeader(title: String, onBack: () -> Unit, action: (@Composable () -> Unit)? = null) {
    val colors = LocalAetherColors.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.Outlined.ArrowBack, contentDescription = "Back", tint = colors.textSecondary)
        }
        Text(
            title,
            modifier = Modifier.weight(1f),
            color = colors.textPrimary,
            style = MaterialTheme.typography.headlineSmall
        )
        action?.invoke()
        Spacer(Modifier.width(8.dp))
    }
}

@Composable
fun InfoRow(label: String, value: String) {
    val colors = LocalAetherColors.current
    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = colors.textSecondary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(
            value,
            color = colors.textTertiary,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun kindLabel(kind: LocalModel.Kind): String = when (kind) {
    LocalModel.Kind.CHAT -> "chat model"
    LocalModel.Kind.VISION_PROJECTOR -> "vision projector"
    LocalModel.Kind.EMBEDDER -> "embedder"
    else -> "file"
}
