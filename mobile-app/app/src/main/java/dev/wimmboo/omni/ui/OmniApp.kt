package dev.wimmboo.omni.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.wimmboo.omni.data.model.ChatMessage
import dev.wimmboo.omni.data.model.OmniSettings
import dev.wimmboo.omni.ui.components.CodePreviewModal
import dev.wimmboo.omni.ui.components.ComposerCard
import dev.wimmboo.omni.ui.components.EmptyChatView
import dev.wimmboo.omni.ui.components.MessageRow
import dev.wimmboo.omni.ui.components.MetricsBottomSheet
import dev.wimmboo.omni.ui.components.MetricsSummaryBar
import dev.wimmboo.omni.ui.components.OmniIconButton
import dev.wimmboo.omni.ui.components.SettingsModal
import dev.wimmboo.omni.ui.components.SidebarDrawerContent
import dev.wimmboo.omni.ui.icons.OmniIcons
import dev.wimmboo.omni.ui.theme.InterFontFamily
import dev.wimmboo.omni.ui.theme.OmniTheme
import kotlinx.coroutines.launch

@Composable
fun OmniApp(
    viewModel: OmniViewModel,
    isRecordingVoice: Boolean,
    onRequestAttachFiles: () -> Unit,
    onRequestExportChats: () -> Unit,
    onRequestImportChats: () -> Unit,
    onRequestExportSettings: (OmniSettings) -> Unit,
    onRequestImportSettings: () -> Unit,
    onRequestDownloadCode: (code: String, language: String) -> Unit,
    onRequestVoiceDictation: () -> Unit,
) {
    val incognito by viewModel.incognitoState.collectAsStateWithLifecycle()

    OmniTheme(incognito = incognito) {
        val colors = OmniTheme.colors
        val drawerState = rememberDrawerState(DrawerValue.Closed)
        val scope = rememberCoroutineScope()

        OmniBackHandlerSlot(
            viewModel = viewModel,
            drawerState = drawerState,
            onCloseDrawer = { scope.launch { drawerState.close() } },
        )

        ModalNavigationDrawer(
            drawerState = drawerState,
            scrimColor = Color(0xA6000000),
            drawerContent = {
                ModalDrawerSheet(
                    drawerContainerColor = colors.bgSidebar,
                    drawerShape = RoundedCornerShape(0.dp),
                    modifier = Modifier.width(284.dp),
                ) {
                    SidebarDrawerSlot(
                        viewModel = viewModel,
                        onCollapse = { scope.launch { drawerState.close() } },
                        onExportChats = onRequestExportChats,
                        onImportChats = onRequestImportChats,
                    )
                }
            },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.bg)
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    OmniTopBar(
                        incognito = incognito,
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onToggleIncognito = viewModel::toggleIncognito,
                    )

                    MainChatAreaSlot(
                        incognito = incognito,
                        viewModel = viewModel,
                        isRecordingVoice = isRecordingVoice,
                        onRequestAttachFiles = onRequestAttachFiles,
                        onRequestDownloadCode = onRequestDownloadCode,
                        onRequestVoiceDictation = onRequestVoiceDictation,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                }

                ToastOverlaySlot(
                    viewModel = viewModel,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 16.dp, vertical = 22.dp),
                )
            }
        }

        OverlaysSlot(
            viewModel = viewModel,
            onRequestExportSettings = onRequestExportSettings,
            onRequestImportSettings = onRequestImportSettings,
        )
    }
}

@Composable
private fun OmniBackHandlerSlot(
    viewModel: OmniViewModel,
    drawerState: DrawerState,
    onCloseDrawer: () -> Unit,
) {
    val overlays by viewModel.overlayState.collectAsStateWithLifecycle()
    val composer by viewModel.composerState.collectAsStateWithLifecycle()

    BackHandler(
        enabled = overlays.codePreview != null ||
            overlays.settingsOpen ||
            overlays.metricsSheetOpen ||
            drawerState.isOpen ||
            composer.editingState != null,
    ) {
        when {
            overlays.codePreview != null -> viewModel.closeCodePreview()
            overlays.settingsOpen -> viewModel.dismissSettingsWithoutSaving()
            overlays.metricsSheetOpen -> viewModel.setMetricsSheetOpen(false)
            drawerState.isOpen -> onCloseDrawer()
            composer.editingState != null -> viewModel.cancelMessageEdit()
        }
    }
}

@Composable
private fun SidebarDrawerSlot(
    viewModel: OmniViewModel,
    onCollapse: () -> Unit,
    onExportChats: () -> Unit,
    onImportChats: () -> Unit,
) {
    val sidebar by viewModel.sidebarState.collectAsStateWithLifecycle()
    SidebarDrawerContent(
        items = sidebar.items,
        activeChatId = sidebar.activeChatId,
        incognito = sidebar.incognito,
        incognitoTitle = sidebar.incognitoTitle,
        streamingChatIds = sidebar.streamingChatIds,
        searchQuery = sidebar.searchQuery,
        onSearchQueryChange = viewModel::setSidebarSearchQuery,
        onCollapse = onCollapse,
        onNewChat = viewModel::startNewChat,
        onOpenSettings = viewModel::openSettings,
        onExportChats = onExportChats,
        onImportChats = onImportChats,
        onSelectChat = viewModel::selectChat,
        onPinChat = viewModel::togglePinChat,
        onRenameChat = viewModel::renameChat,
        onDeleteChat = viewModel::deleteChat,
    )
}

@Composable
private fun MainChatAreaSlot(
    incognito: Boolean,
    viewModel: OmniViewModel,
    isRecordingVoice: Boolean,
    onRequestAttachFiles: () -> Unit,
    onRequestDownloadCode: (code: String, language: String) -> Unit,
    onRequestVoiceDictation: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeChat by viewModel.activeChatState.collectAsStateWithLifecycle()

    if (!activeChat.hasMessages) {
        EmptyChatView(
            incognito = incognito,
            agentModeOn = activeChat.agentMode,
            isRecordingVoice = isRecordingVoice,
            viewModel = viewModel,
            onAttachClick = onRequestAttachFiles,
            onMicClick = onRequestVoiceDictation,
            modifier = modifier,
        )
    } else {
        Column(modifier = modifier) {
            ActiveMessagesPane(
                activeChat = activeChat,
                viewModel = viewModel,
                onRequestDownloadCode = onRequestDownloadCode,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
            ) {
                MetricsBarSlot(
                    activeChat = activeChat,
                    viewModel = viewModel,
                )

                ActiveComposerSlot(
                    incognito = incognito,
                    isStreaming = activeChat.isStreaming,
                    agentModeOn = activeChat.agentMode,
                    isRecordingVoice = isRecordingVoice,
                    viewModel = viewModel,
                    onRequestAttachFiles = onRequestAttachFiles,
                    onRequestVoiceDictation = onRequestVoiceDictation,
                )
            }
        }
    }
}

@Composable
private fun ActiveMessagesPane(
    activeChat: ActiveChatUiState,
    viewModel: OmniViewModel,
    onRequestDownloadCode: (code: String, language: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val chatId = activeChat.chatId ?: return
    val msgs = activeChat.messages
    val isStreaming = activeChat.isStreaming
    val settings by viewModel.settingsState.collectAsStateWithLifecycle()
    val effortTiers = remember(
        settings.provider,
        settings.model,
        settings.customModelId,
        settings.customModels,
        settings.customProviders,
        settings.quickCustomModels,
    ) { settings.effortTiers() }

    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var userScrolledUp by remember(chatId) { mutableStateOf(false) }

    val isNearBottomState = remember(listState) {
        derivedStateOf {
            val layout = listState.layoutInfo
            val total = layout.totalItemsCount
            if (total == 0) true
            else {
                val lastVis = layout.visibleItemsInfo.lastOrNull()
                lastVis != null &&
                    lastVis.index >= total - 1 &&
                    (lastVis.offset + lastVis.size) <= (layout.viewportEndOffset + 48)
            }
        }
    }

    // Observe scroll state via snapshotFlow so scroll start/stop never recomposes the list
    LaunchedEffect(listState, chatId) {
        snapshotFlow { listState.isScrollInProgress to isNearBottomState.value }
            .collect { (inProgress, nearBottom) ->
                if (inProgress && !nearBottom) {
                    userScrolledUp = true
                } else if (nearBottom) {
                    userScrolledUp = false
                }
            }
    }

    // Scroll when new messages are appended or chat switches
    LaunchedEffect(chatId, msgs.size) {
        if (!userScrolledUp && !listState.isScrollInProgress && msgs.isNotEmpty()) {
            listState.scrollToItem(msgs.lastIndex, scrollOffset = 100_000)
        }
    }

    // Follow live streamed content off composition by collecting streamingMessages directly
    LaunchedEffect(chatId, isStreaming) {
        if (!isStreaming) return@LaunchedEffect
        var lastBucket = -1
        viewModel.streamingMessages.collect { map ->
            val m = map[chatId] ?: return@collect
            val bucket = (m.content.length / 16) + (m.thinking.length / 16) + (m.steps?.size ?: 0)
            if (bucket != lastBucket) {
                lastBucket = bucket
                val lastIdx = listState.layoutInfo.totalItemsCount - 1
                if (!userScrolledUp && !listState.isScrollInProgress && lastIdx >= 0) {
                    listState.scrollToItem(lastIdx, scrollOffset = 100_000)
                }
            }
        }
    }

    Box(modifier = modifier) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 14.dp,
                end = 14.dp,
                top = 10.dp,
                bottom = 20.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            itemsIndexed(
                items = msgs,
                key = { index, m -> "${chatId}_${index}_${m.role}" },
                contentType = { _, m -> m.role },
            ) { idx, msg ->
                val streamingThis = isStreaming && idx == msgs.lastIndex && msg.role == "assistant"
                val parentKey = if (idx > 0 && msg.role == "assistant") (idx - 1).toString() else null
                val branchCount = if (parentKey != null) activeChat.branches[parentKey]?.size ?: 0 else 0
                val activeBranchIdx = if (parentKey != null && branchCount > 0) {
                    (activeChat.branchActive[parentKey] ?: branchCount).coerceIn(0, branchCount)
                } else 0

                if (streamingThis) {
                    StreamingMessageRowSlot(
                        chatId = chatId,
                        fallbackMsg = msg,
                        idx = idx,
                        branchCount = branchCount,
                        activeBranchIdx = activeBranchIdx,
                        effortTiers = effortTiers,
                        viewModel = viewModel,
                        onDownloadCode = onRequestDownloadCode,
                    )
                } else {
                    MessageRow(
                        msg = msg,
                        branchCount = branchCount,
                        activeBranchIdx = activeBranchIdx,
                        isStreaming = false,
                        liveStatusLabel = null,
                        effortTiers = effortTiers,
                        onEditUserMessage = { viewModel.beginComposerEdit(idx) },
                        onRegenerate = { opts -> viewModel.regenerateMessage(idx, opts) },
                        onCycleBranch = { dir -> viewModel.cycleBranch(idx - 1, dir) },
                        onToggleSources = { viewModel.toggleSourcesOpen(idx) },
                        onExpandSources = { viewModel.expandSources(idx) },
                        onOpenSettings = viewModel::openSettings,
                        onPreviewCode = viewModel::openCodePreview,
                        onDownloadCode = onRequestDownloadCode,
                        onShowToast = viewModel::showInfoToast,
                    )
                }
            }
        }

        JumpLatestPill(
            visible = userScrolledUp && isStreaming,
            onClick = {
                userScrolledUp = false
                scope.launch {
                    if (msgs.isNotEmpty()) {
                        listState.animateScrollToItem(msgs.lastIndex)
                    }
                }
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 12.dp),
        )
    }
}

@Composable
private fun StreamingMessageRowSlot(
    chatId: String,
    fallbackMsg: ChatMessage,
    idx: Int,
    branchCount: Int,
    activeBranchIdx: Int,
    effortTiers: List<String>?,
    viewModel: OmniViewModel,
    onDownloadCode: (code: String, language: String) -> Unit,
) {
    // Only this single streaming bubble observes live token and status updates
    val streamingMap by viewModel.streamingMessages.collectAsStateWithLifecycle()
    val statusMap by viewModel.liveStatusLabels.collectAsStateWithLifecycle()
    val liveMsg = streamingMap[chatId] ?: fallbackMsg

    MessageRow(
        msg = liveMsg,
        branchCount = branchCount,
        activeBranchIdx = activeBranchIdx,
        isStreaming = true,
        liveStatusLabel = statusMap[chatId],
        effortTiers = effortTiers,
        onEditUserMessage = { viewModel.beginComposerEdit(idx) },
        onRegenerate = { opts -> viewModel.regenerateMessage(idx, opts) },
        onCycleBranch = { dir -> viewModel.cycleBranch(idx - 1, dir) },
        onToggleSources = { viewModel.toggleSourcesOpen(idx) },
        onExpandSources = { viewModel.expandSources(idx) },
        onOpenSettings = viewModel::openSettings,
        onPreviewCode = viewModel::openCodePreview,
        onDownloadCode = onDownloadCode,
        onShowToast = viewModel::showInfoToast,
    )
}

@Composable
private fun MetricsBarSlot(
    activeChat: ActiveChatUiState,
    viewModel: OmniViewModel,
) {
    val overlays by viewModel.overlayState.collectAsStateWithLifecycle()
    MetricsSummaryBar(
        metrics = activeChat.displayMetrics,
        isOpen = overlays.metricsSheetOpen,
        onToggle = { viewModel.setMetricsSheetOpen(!overlays.metricsSheetOpen) },
        modifier = Modifier.padding(bottom = 4.dp),
    )
}

@Composable
private fun ActiveComposerSlot(
    incognito: Boolean,
    isStreaming: Boolean,
    agentModeOn: Boolean,
    isRecordingVoice: Boolean,
    viewModel: OmniViewModel,
    onRequestAttachFiles: () -> Unit,
    onRequestVoiceDictation: () -> Unit,
) {
    val composer by viewModel.composerState.collectAsStateWithLifecycle()
    val settings by viewModel.settingsState.collectAsStateWithLifecycle()

    ComposerCard(
        text = composer.text,
        settings = settings,
        incognito = incognito,
        isStreaming = isStreaming,
        isEditing = composer.editingState != null,
        agentModeOn = agentModeOn,
        codeMode = composer.codeMode,
        webSearch = composer.webSearch,
        activeTemplate = composer.activeTemplate,
        pendingFiles = composer.pendingFiles,
        isRecordingVoice = isRecordingVoice,
        showFooterNote = true,
        onTextChange = viewModel::onComposerTextChange,
        onSend = { viewModel.sendMessage() },
        onStop = viewModel::stopGeneration,
        onCancelEdit = viewModel::cancelMessageEdit,
        onApplyEdit = viewModel::applyMessageEdit,
        onAttachClick = onRequestAttachFiles,
        onRemoveFile = viewModel::removePendingFile,
        onToggleAgent = viewModel::toggleAgentMode,
        onApplySlashTemplate = viewModel::applySlashTemplate,
        onDismissCodeMode = viewModel::dismissCodeMode,
        onDismissWebSearch = viewModel::dismissWebSearch,
        onDismissTemplate = viewModel::dismissActiveTemplate,
        onSelectModel = viewModel::selectModel,
        onSaveCustomModel = viewModel::saveQuickCustomModel,
        onDeleteCustomModel = viewModel::deleteCustomModel,
        onSelectEffort = viewModel::selectEffort,
        onToggleThinking = viewModel::toggleThinking,
        onMicClick = onRequestVoiceDictation,
        onOpenSettings = viewModel::openSettings,
    )
}

@Composable
private fun ToastOverlaySlot(
    viewModel: OmniViewModel,
    modifier: Modifier = Modifier,
) {
    val colors = OmniTheme.colors
    val toast by viewModel.toastState.collectAsStateWithLifecycle()

    AnimatedVisibility(
        visible = toast != null,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
        modifier = modifier,
    ) {
        toast?.let { t ->
            val bg = if (t.isInfo) colors.toastInfoBg else colors.toastErrorBg
            val border = if (t.isInfo) colors.toastInfoBorder else colors.toastErrorBorder
            val fg = if (t.isInfo) colors.toastInfoText else colors.toastErrorText
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(bg)
                    .border(1.dp, border, RoundedCornerShape(12.dp))
                    .clickable(onClick = viewModel::dismissToast)
                    .padding(start = 16.dp, end = 10.dp, top = 11.dp, bottom = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = t.text,
                    color = fg,
                    fontFamily = InterFontFamily,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(
                    imageVector = OmniIcons.Close,
                    contentDescription = "Dismiss",
                    tint = fg.copy(alpha = 0.7f),
                    modifier = Modifier
                        .size(16.dp)
                        .clickable(onClick = viewModel::dismissToast),
                )
            }
        }
    }
}

@Composable
private fun OverlaysSlot(
    viewModel: OmniViewModel,
    onRequestExportSettings: (OmniSettings) -> Unit,
    onRequestImportSettings: () -> Unit,
) {
    val overlays by viewModel.overlayState.collectAsStateWithLifecycle()

    if (overlays.metricsSheetOpen) {
        val activeChat by viewModel.activeChatState.collectAsStateWithLifecycle()
        val settings by viewModel.settingsState.collectAsStateWithLifecycle()
        val ctxFallback = remember(
            settings.provider,
            settings.model,
            settings.customModelId,
            settings.customModelCtx,
            settings.customModels,
            settings.customProviders,
            settings.quickCustomModels,
        ) { settings.contextWindow() }
        MetricsBottomSheet(
            metrics = activeChat.displayMetrics,
            chatTokenTotals = activeChat.chatTokenTotals,
            contextWindowFallback = ctxFallback,
            onDismiss = { viewModel.setMetricsSheetOpen(false) },
        )
    }

    if (overlays.settingsOpen) {
        val settings by viewModel.settingsState.collectAsStateWithLifecycle()
        SettingsModal(
            settings = settings,
            pendingImport = overlays.pendingSettingsImport,
            onCloseAndSave = viewModel::closeSettingsAndSave,
            onReset = viewModel::resetSettings,
            onExportSettings = onRequestExportSettings,
            onImportSettingsClick = onRequestImportSettings,
            onConfirmImport = viewModel::confirmSettingsImport,
            onCancelImport = viewModel::cancelSettingsImport,
            onFetchCustomModels = viewModel::fetchCustomProviderModels,
        )
    }

    overlays.codePreview?.let { preview ->
        CodePreviewModal(
            preview = preview,
            onDismiss = viewModel::closeCodePreview,
        )
    }
}

@Composable
private fun OmniTopBar(
    incognito: Boolean,
    onOpenDrawer: () -> Unit,
    onToggleIncognito: () -> Unit,
) {
    val colors = OmniTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        OmniIconButton(
            icon = OmniIcons.Sidebar,
            contentDescription = "Open sidebar",
            tint = colors.textMuted,
            onClick = onOpenDrawer,
        )

        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center,
        ) {
            if (incognito) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.incognitoSoft)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = OmniIcons.Incognito,
                        contentDescription = null,
                        tint = colors.incognito,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "Incognito",
                        color = colors.incognito,
                        fontFamily = InterFontFamily,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "\u00b7 not saved",
                        color = colors.incognito.copy(alpha = 0.7f),
                        fontFamily = InterFontFamily,
                        fontSize = 12.5.sp,
                    )
                }
            }
        }

        OmniIconButton(
            icon = OmniIcons.Incognito,
            contentDescription = "Toggle incognito",
            tint = if (incognito) colors.incognito else colors.textMuted,
            background = if (incognito) colors.incognitoSoft else Color.Transparent,
            onClick = onToggleIncognito,
        )
    }
}

@Composable
private fun JumpLatestPill(
    visible: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OmniTheme.colors
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(colors.bgElevated)
                .border(1.dp, colors.borderStrong, RoundedCornerShape(20.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Jump to latest",
                color = colors.textSecondary,
                fontFamily = InterFontFamily,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            Icon(
                imageVector = OmniIcons.ChevronDown,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}
