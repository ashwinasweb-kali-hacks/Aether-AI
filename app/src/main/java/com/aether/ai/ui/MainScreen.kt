package com.aether.ai.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.aether.ai.chat.ChatViewModel
import com.aether.ai.data.Conversation
import com.aether.ai.di.AppContainer
import com.aether.ai.live.LiveSession
import kotlinx.coroutines.launch

@Composable
fun AetherRoot(
    container: AppContainer,
    onThemeChange: (String) -> Unit,
    onAccentChange: (Int) -> Unit,
    fullScreen: Boolean,
    onFullScreenChange: (Boolean) -> Unit,
    onKeepAi: () -> Boolean,
    onStopAi: () -> Unit
) {
    val vm: ChatViewModel = viewModel(factory = viewModelFactory {
        initializer { ChatViewModel(container) }
    })
    val state by vm.state.collectAsState()
    val nav = rememberNavController()
    val live by LiveSession.state.collectAsState()
    val openLive by LiveSession.openRequests.collectAsState()
    var checkedInitialLive by remember { mutableStateOf(false) }
    LaunchedEffect(openLive) {
        if (openLive > 0 || (!checkedInitialLive && live.active)) nav.navigate("live") { launchSingleTop = true }
        checkedInitialLive = true
        if (openLive > 0) LiveSession.openRequests.value = 0
    }
    LaunchedEffect(Unit) {
        nav.addOnDestinationChangedListener { _, dest, _ ->
            android.util.Log.i("AetherNav", "destination=${dest.route}")
        }
    }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val colors = LocalAetherColors.current

    fun sendFromHome(text: String): Boolean {
        val accepted = vm.send(text, newConversation = true)
        if (accepted) nav.navigate("chat") { launchSingleTop = true }

        return accepted
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            Sidebar(
                conversations = state.conversations,
                activeId = state.activeId,
                userName = container.settings.userName,
                modelName = if (state.backend.isCloud) state.backend.label
                    else state.activeModelName.ifBlank { "No model" },
                onClose = { scope.launch { drawerState.close() } },
                onNewChat = {
                    LiveSession.service?.finishSession()
                    vm.newConversation()
                    scope.launch { drawerState.close() }
                    nav.navigate("chat") { launchSingleTop = true }
                },
                onOpenConversation = { id ->
                    LiveSession.service?.finishSession()
                    vm.openConversation(id)
                    scope.launch { drawerState.close() }
                    nav.navigate("chat") { launchSingleTop = true }
                },
                onDeleteConversation = { vm.deleteConversation(it) },
                onNavigate = { route ->
                    scope.launch { drawerState.close() }
                    nav.navigate(route) { launchSingleTop = true }
                },
                onSearch = { q -> vm.searchConversations(q) }
            )
        }
    ) {
        NavHost(navController = nav, startDestination = "home") {
            composable("home") {
                var askExit by remember { mutableStateOf(false) }
                var unavailable by remember { mutableStateOf(false) }
                val context = LocalContext.current
                val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                    if (!granted || !onKeepAi()) unavailable = true
                }
                fun keepAi() {
                    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                            context, Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else if (!onKeepAi()) unavailable = true
                }
                BackHandler(enabled = state.modelLoaded || state.loadingModel) {
                    when (container.settings.backgroundAi) {
                        "keep" -> keepAi()
                        "stop" -> onStopAi()
                        else -> askExit = true
                    }
                }
                if (askExit) {
                    AlertDialog(
                        onDismissRequest = { askExit = false },
                        title = { Text("Keep AI running?") },
                        text = { Text("Keeping the AI model loaded enables faster responses when you return but may consume additional memory and battery.") },
                        confirmButton = { TextButton(onClick = { askExit = false; keepAi() }) { Text("Keep Running") } },
                        dismissButton = {
                            Row {
                                TextButton(onClick = { askExit = false }) { Text("Cancel") }
                                TextButton(onClick = { askExit = false; onStopAi() }) { Text("Stop & Exit") }
                            }
                        }
                    )
                }
                if (unavailable) {
                    AlertDialog(
                        onDismissRequest = { unavailable = false },
                        title = { Text("Background AI unavailable") },
                        text = { Text("Android could not start background AI.") },
                        confirmButton = { TextButton(onClick = { unavailable = false }) { Text("OK") } }
                    )
                }
                HomeScreen(
                    state = state,
                    userName = container.settings.userName,
                    onMenu = { scope.launch { drawerState.open() } },
                    onSend = ::sendFromHome,
                    onFiles = { uris, camera ->
                        vm.newConversation(uris, camera)
                        nav.navigate("chat") { launchSingleTop = true }
                    },

                    onSettings = { nav.navigate("settings") },
                    onLive = { nav.navigate("live") { launchSingleTop = true } },
                    onVoice = {
                        if (state.listening) vm.cancelVoice()
                        else vm.startVoice { sendFromHome(it) }
                    },
                    onSelectBackend = { vm.selectBackend(it) },
                    onDismissError = { vm.dismissError() },
                    animationsEnabled = container.settings.animationsEnabled
                )
            }
            composable("chat") {
                ChatScreen(
                    vm = vm,
                    state = state,
                    onMenu = { scope.launch { drawerState.open() } },
                    onHome = { nav.popBackStack("home", inclusive = false) },
                    onLive = { nav.navigate("live") { launchSingleTop = true } },
                    onSettings = { nav.navigate("settings") },
                    onSelectBackend = { vm.selectBackend(it) },
                    onRegenerate = { vm.regenerate() },
                    animationsEnabled = container.settings.animationsEnabled
                )
            }
            composable("live") {
                LiveScreen(state.isGenerating || state.processingAttachments || state.isReplying,
                    container.settings.userName, onBack = {
                        LiveSession.service?.finishSession()
                        nav.popBackStack()
                    })
            }
            composable("models") {
                Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                    if (container.settings.developerMode) ModelsScreen(container, state, onBack = { nav.popBackStack() }, vm = vm)
                }
            }
            composable("memory") {
                Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                    MemoryScreen(container, onBack = { nav.popBackStack() })
                }
            }
            composable("settings") {
                Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                    SettingsScreen(
                        container, onBack = { nav.popBackStack() },
                        onThemeChange = onThemeChange, onAccentChange = onAccentChange,
                        fullScreen = fullScreen, onFullScreenChange = onFullScreenChange,
                        onDeveloperModels = { nav.navigate("models") },
                        onDeveloperModeChange = { vm.setDeveloperMode(it) },
                        onCloudKeyChanged = { vm.refreshCloudKey() }
                    )
                }
            }
        }
    }
    }
}

@Composable
private fun Sidebar(
    conversations: List<Conversation>,
    activeId: String?,
    userName: String,
    modelName: String,
    onClose: () -> Unit,
    onNewChat: () -> Unit,
    onOpenConversation: (String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onNavigate: (String) -> Unit,
    onSearch: (String) -> List<Conversation>
) {
    val colors = LocalAetherColors.current
    var query by remember { mutableStateOf("") }
    val shown = remember(query, conversations) { if (query.isBlank()) conversations else onSearch(query) }

    ModalDrawerSheet(
        drawerContainerColor = colors.surface,
        modifier = Modifier.width(310.dp)
    ) {
        Column(Modifier.fillMaxSize().imePadding().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(38.dp).clip(RoundedCornerShape(12.dp))
                        .background(colors.accent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Æ", color = colors.accent, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("Aether AI", color = colors.textPrimary, fontWeight = FontWeight.SemiBold)
                    Text(
                        userName.ifBlank { "Private assistant" },
                        color = colors.textTertiary, style = MaterialTheme.typography.labelSmall
                    )
                }
                IconButton(onClick = onClose) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = colors.textTertiary)
                }
            }

            Spacer(Modifier.height(14.dp))
            Button(
                onClick = onNewChat,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent.copy(alpha = 0.16f), contentColor = colors.accent)
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(6.dp))
                Text("New conversation", fontWeight = FontWeight.Medium)
            }

            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Search chats", color = colors.textTertiary, fontSize = 14.sp) },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, tint = colors.textTertiary, modifier = Modifier.size(18.dp)) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = colors.outline,
                    unfocusedBorderColor = colors.outline,
                    focusedContainerColor = colors.surfaceHigh,
                    unfocusedContainerColor = colors.surfaceHigh,
                    cursorColor = colors.accent
                )
            )

            Spacer(Modifier.height(12.dp))
            Text(
                "CONVERSATIONS", color = colors.textTertiary,
                style = MaterialTheme.typography.labelSmall
            )
            Spacer(Modifier.height(4.dp))
            LazyColumn(Modifier.weight(1f)) {
                items(shown, key = { it.id }) { conv ->
                    val selected = conv.id == activeId
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) colors.surfaceHigh else colors.surface)
                            .clickable { onOpenConversation(conv.id) }
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            if (conv.pinned) Icons.Outlined.PushPin else Icons.Outlined.ChatBubbleOutline,
                            contentDescription = null,
                            tint = if (selected) colors.accent else colors.textTertiary,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            conv.title,
                            modifier = Modifier.weight(1f),
                            color = if (selected) colors.textPrimary else colors.textSecondary,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        IconButton(onClick = { onDeleteConversation(conv.id) }, modifier = Modifier.size(26.dp)) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete", tint = colors.textTertiary, modifier = Modifier.size(14.dp))
                        }
                    }
                }
                if (shown.isEmpty()) {
                    item {
                        Text(
                            if (query.isBlank()) "No conversations yet." else "No matches.",
                            color = colors.textTertiary,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }

            HorizontalDivider(color = colors.outline, modifier = Modifier.padding(vertical = 8.dp))
            NavRow(Icons.Outlined.Memory, "Memory") { onNavigate("memory") }
            NavRow(Icons.Outlined.GraphicEq, "Aether Live") { onNavigate("live") }

            NavRow(Icons.Outlined.Settings, "Settings") { onNavigate("settings") }
            Spacer(Modifier.height(6.dp))
            Text(
                "Model: $modelName",
                color = colors.textTertiary,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun NavRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    val colors = LocalAetherColors.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, color = colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
    }
}
