package com.aether.ai.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aether.ai.di.AppContainer
import com.aether.ai.memory.ConsolidationWorker
import com.aether.ai.memory.MemoryRecord
import com.aether.ai.memory.MemoryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val CATEGORY_META = mapOf(
    "semantic" to ("Semantic" to "Facts about you and your world"),
    "episodic" to ("Episodic" to "Dated events you experienced"),
    "long_term" to ("Long-term" to "Goals and ongoing projects"),
    "procedural" to ("Procedural" to "How you want things done"),
    "associative" to ("Associative" to "Links between people and things"),
    "visual" to ("Visual" to "Images you shared and what they showed"),
    "working" to ("Working" to "Temporary task state"),
    "short_term" to ("Short-term" to "Recent context that fades")
)

@Composable
fun MemoryScreen(container: AppContainer, onBack: () -> Unit) {
    val colors = LocalAetherColors.current
    val scope = rememberCoroutineScope()
    val store = container.memoryStore
    var stats by remember { mutableStateOf(store.stats()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var items by remember { mutableStateOf<List<MemoryRecord>>(emptyList()) }
    var showAdd by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<MemoryRecord?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var consolidating by remember { mutableStateOf(false) }
    var lastConsolidation by remember { mutableStateOf(container.db.getKv("consolidation_last")) }

    fun reload() {
        scope.launch(Dispatchers.IO) {
            stats = store.stats()
            val list = when {
                query.isNotBlank() -> store.searchText(query, 80)
                selected != null -> store.recent(150, selected)
                else -> store.recent(150)
            }
            items = list
        }
    }

    LaunchedEffect(selected) { reload() }

    Column(Modifier.fillMaxSize().background(colors.background)) {
        ScreenHeader("Memory", onBack, {
            IconButton(onClick = { showAdd = true }) {
                Icon(Icons.Outlined.Add, contentDescription = "Add memory", tint = colors.accent)
            }
        })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {

            // Stats
            Surface(
                color = colors.surface,
                shape = RoundedCornerShape(18.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            "${stats["total"] ?: 0}",
                            color = colors.textPrimary,
                            fontSize = 32.sp,
                            fontWeight = FontWeight.Light
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "memories",
                            color = colors.textTertiary,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatPill("entities", "${stats["entities"] ?: 0}")
                        StatPill("edges", "${stats["edges"] ?: 0}")
                        StatPill("visual", "${stats["visual"] ?: 0}")
                        StatPill("superseded", "${stats["superseded"] ?: 0}", colors.warning)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Stored in SQLite on this device. Retrieval mixes full-text search with on-device embeddings; " +
                            "the knowledge graph links entities as they co-occur.",
                        color = colors.textTertiary,
                        style = MaterialTheme.typography.labelSmall
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    consolidating = true
                                    val report = withContext(Dispatchers.Default) { container.memory.consolidate() }
                                    lastConsolidation = "${report.merged} merged · ${report.expired} expired · ${report.notes}"
                                    container.db.putKv("consolidation_last", lastConsolidation!!)
                                    consolidating = false
                                    reload()
                                }
                            },
                            enabled = !consolidating,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.textSecondary)
                        ) {
                            Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (consolidating) "Consolidating…" else "Consolidate now")
                        }
                        OutlinedButton(
                            onClick = { ConsolidationWorker.runNow(container.appContext) },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.textSecondary)
                        ) { Text("Queue in background") }
                    }
                    lastConsolidation?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, color = colors.textTertiary, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            OutlinedTextField(
                value = query,
                onValueChange = {
                    query = it
                    scope.launch(Dispatchers.IO) {
                        items = if (it.isBlank()) store.recent(150) else store.searchText(it, 80)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Search memories", color = colors.textTertiary, fontSize = 14.sp) },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, tint = colors.textTertiary, modifier = Modifier.size(18.dp)) },
                trailingIcon = if (query.isNotEmpty()) {
                    { IconButton(onClick = { query = ""; reload() }) { Icon(Icons.Outlined.Close, contentDescription = "Clear", tint = colors.textTertiary, modifier = Modifier.size(16.dp)) } }
                } else null,
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = colors.outline,
                    unfocusedBorderColor = colors.outline,
                    focusedContainerColor = colors.surfaceHigh,
                    unfocusedContainerColor = colors.surfaceHigh,
                    cursorColor = colors.accent
                )
            )

            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().horizontalScrollCompat(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AetherChip("All", selected = selected == null) { selected = null }
                MemoryStore.CATEGORIES.forEach { cat ->
                    val meta = CATEGORY_META[cat]
                    AetherChip(meta?.first ?: cat, selected = selected == cat) { selected = cat }
                }
            }

            Spacer(Modifier.height(12.dp))
            if (items.isEmpty()) {
                Surface(
                    color = colors.surface,
                    shape = RoundedCornerShape(14.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "Nothing here yet. Memories are written automatically after conversations, or you can add one manually.",
                        modifier = Modifier.padding(14.dp),
                        color = colors.textTertiary,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
            items.forEach { record ->
                val text = store.decrypt(record)
                Surface(
                    color = colors.surface,
                    shape = RoundedCornerShape(14.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                (CATEGORY_META[record.category]?.first ?: record.category).uppercase(),
                                color = colors.accent,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium
                            )
                            if (record.pinned) {
                                Spacer(Modifier.width(6.dp))
                                Icon(Icons.Outlined.PushPin, contentDescription = null, tint = colors.warning, modifier = Modifier.size(12.dp))
                            }
                            if (record.confirmed) {
                                Spacer(Modifier.width(6.dp))
                                Icon(Icons.Outlined.Verified, contentDescription = "Confirmed", tint = colors.success, modifier = Modifier.size(12.dp))
                            }
                            Spacer(Modifier.weight(1f))
                            Text(
                                SimpleDateFormat("d MMM yy", Locale.getDefault()).format(Date(record.createdAt)),
                                color = colors.textTertiary,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(text, color = colors.textPrimary, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            StatPill("imp", "%.2f".format(record.importance))
                            StatPill("conf", "%.2f".format(record.confidence))
                            if (record.entities.isNotBlank()) StatPill("entities", record.entities.take(22))
                            Spacer(Modifier.weight(1f))
                            IconButton(onClick = {
                                scope.launch(Dispatchers.IO) {
                                    store.setPinned(record.id, !record.pinned)
                                    reload()
                                }
                            }, modifier = Modifier.size(28.dp)) {
                                Icon(
                                    if (record.pinned) Icons.Outlined.PushPin else Icons.Outlined.PushPin,
                                    contentDescription = "Pin",
                                    tint = if (record.pinned) colors.warning else colors.textTertiary,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                            IconButton(onClick = { editing = record }, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Outlined.Edit, contentDescription = "Edit", tint = colors.textTertiary, modifier = Modifier.size(15.dp))
                            }
                            IconButton(onClick = {
                                scope.launch(Dispatchers.IO) {
                                    store.delete(record.id)
                                    reload()
                                }
                            }, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete", tint = colors.textTertiary, modifier = Modifier.size(15.dp))
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            SectionLabel("Privacy controls")
            Spacer(Modifier.height(6.dp))
            MemoryToggle("Memory enabled", container.settings.memoryEnabled) { container.settings.memoryEnabled = it }
            MemoryToggle("Automatic extraction", container.settings.autoExtraction) { container.settings.autoExtraction = it }
            MemoryToggle("Recall across conversations", container.settings.crossConversationRecall) { container.settings.crossConversationRecall = it }
            MemoryToggle("Keep shared images", container.settings.storeImages) { container.settings.storeImages = it }
            MemoryToggle("Nightly consolidation", container.settings.consolidationEnabled) {
                container.settings.consolidationEnabled = it
                if (it) ConsolidationWorker.schedulePeriodic(container.appContext)
            }

            Spacer(Modifier.height(14.dp))
            Button(
                onClick = { confirmClear = true },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.danger.copy(alpha = 0.14f), contentColor = colors.danger)
            ) {
                Icon(Icons.Outlined.DeleteForever, contentDescription = null, modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(8.dp))
                Text("Delete all memories")
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Deleting memories records a fingerprint so consolidation cannot relearn the same fact. " +
                    "Sensitive memories are encrypted with a key held in the Android Keystore.",
                color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
            )
            Spacer(Modifier.height(40.dp))
        }
    }

    if (showAdd || editing != null) {
        var text by remember { mutableStateOf(editing?.let { store.decrypt(it) } ?: "") }
        var category by remember { mutableStateOf(editing?.category ?: "semantic") }
        var importance by remember { mutableStateOf((editing?.importance ?: 0.6).toFloat()) }
        AlertDialog(
            onDismissRequest = { showAdd = false; editing = null },
            title = { Text(if (editing != null) "Edit memory" else "Add memory") },
            text = {
                Column {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Memory") },
                        minLines = 3,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = colors.accent,
                            cursorColor = colors.accent
                        )
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth().horizontalScrollCompat(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MemoryStore.CATEGORIES.forEach { cat ->
                            AetherChip(
                                CATEGORY_META[cat]?.first ?: cat,
                                selected = category == cat
                            ) { category = cat }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("Importance ${"%.2f".format(importance)}", color = colors.textSecondary, style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = importance,
                        onValueChange = { importance = it },
                        colors = SliderDefaults.colors(thumbColor = colors.accent, activeTrackColor = colors.accent, inactiveTrackColor = colors.outline)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val body = text.trim()
                    if (body.isNotEmpty()) {
                        scope.launch {
                            val vec = withContext(Dispatchers.Default) { container.embedder.embed(body, query = false) }
                            if (editing != null) {
                                store.update(editing!!.id, body, vec, reason = "user_edit")
                            } else {
                                store.insert(
                                    category = category,
                                    content = body,
                                    embedding = vec,
                                    importance = importance.toDouble(),
                                    confidence = 1.0,
                                    sensitivity = "normal",
                                    confirmed = true,
                                    userProvided = true,
                                    entities = container.memory.extractEntities(body)
                                )
                            }
                            showAdd = false
                            editing = null
                            reload()
                        }
                    }
                }) { Text("Save", color = colors.accent) }
            },
            dismissButton = {
                TextButton(onClick = { showAdd = false; editing = null }) { Text("Cancel") }
            },
            containerColor = colors.surfaceHigh
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Delete all memories?") },
            text = { Text("This removes every stored memory, entity, edge and visual record. Conversations are kept.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch(Dispatchers.IO) {
                        store.clearAll()
                        confirmClear = false
                        reload()
                    }
                }) { Text("Delete", color = colors.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
            containerColor = colors.surfaceHigh
        )
    }
}

@Composable
private fun MemoryToggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val colors = LocalAetherColors.current
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = colors.textSecondary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = colors.accent)
        )
    }
}

@Composable
private fun Modifier.horizontalScrollCompat(): Modifier =
    this.then(Modifier.horizontalScroll(rememberScrollState()))
