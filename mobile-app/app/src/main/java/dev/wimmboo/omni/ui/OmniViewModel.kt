package dev.wimmboo.omni.ui

import android.app.Application
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.wimmboo.omni.data.backup.BackupManager
import dev.wimmboo.omni.data.backup.ChatImportResult
import dev.wimmboo.omni.data.backup.SettingsImportResult
import dev.wimmboo.omni.data.local.ChatRepository
import dev.wimmboo.omni.data.local.ChatSummary
import dev.wimmboo.omni.data.local.ChatSummaryComparator
import dev.wimmboo.omni.data.local.OmniDatabase
import dev.wimmboo.omni.data.local.SettingsStore
import dev.wimmboo.omni.data.local.toSummary
import dev.wimmboo.omni.data.model.Chat
import dev.wimmboo.omni.data.model.ChatComparator
import dev.wimmboo.omni.data.model.ChatMessage
import dev.wimmboo.omni.data.model.CustomModel
import dev.wimmboo.omni.data.model.MessageBranch
import dev.wimmboo.omni.data.model.MessageMetrics
import dev.wimmboo.omni.data.model.OmniCatalog
import dev.wimmboo.omni.data.model.OmniJson
import dev.wimmboo.omni.data.model.OmniSettings
import dev.wimmboo.omni.data.model.PendingFile
import dev.wimmboo.omni.data.model.PromptTemplate
import dev.wimmboo.omni.data.model.QuickCustomModel
import dev.wimmboo.omni.data.model.ToolCallRecord
import dev.wimmboo.omni.data.model.ToolResultRecord
import dev.wimmboo.omni.data.model.ToolStep
import dev.wimmboo.omni.data.model.buildUserMessagePayload
import dev.wimmboo.omni.data.model.deriveTitle
import dev.wimmboo.omni.data.model.generateChatId
import dev.wimmboo.omni.data.model.messageToApiMessages
import dev.wimmboo.omni.data.model.restorePendingFilesFromMessage
import dev.wimmboo.omni.data.model.stepToApiMessages
import dev.wimmboo.omni.data.model.stripAttachmentMarker
import dev.wimmboo.omni.data.network.SandboxSession
import dev.wimmboo.omni.data.network.WorkerClient
import dev.wimmboo.omni.data.network.WorkerStreamParser
import dev.wimmboo.omni.domain.ChatTokenTotals
import dev.wimmboo.omni.domain.MetricsCalculator
import dev.wimmboo.omni.domain.ServerTimingData
import dev.wimmboo.omni.domain.ThinkSplitter
import dev.wimmboo.omni.domain.TurnRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

@Immutable
data class ToastMessage(
    val text: String,
    val isInfo: Boolean = false,
    val id: Long = nextToastId.incrementAndGet(),
) {
    companion object {
        private val nextToastId = AtomicLong(0L)
    }
}

@Immutable
data class EditingState(
    val chatId: String,
    val msgIndex: Int,
)

@Immutable
data class SendOptions(
    val skipUserPush: Boolean = false,
    val searchMode: String? = null,
    val lengthHint: String? = null,
    val effort: String? = null,
)

@Immutable
data class CodePreviewState(
    val code: String,
    val language: String,
)

@Immutable
data class SidebarChatItem(
    val id: String,
    val title: String,
    val isPinned: Boolean,
    val snippet: String? = null,
)

@Immutable
data class SidebarUiState(
    val items: List<SidebarChatItem> = emptyList(),
    val activeChatId: String? = null,
    val incognito: Boolean = false,
    val incognitoTitle: String? = null,
    val streamingChatIds: Set<String> = emptySet(),
    val searchQuery: String = "",
)

@Immutable
data class ActiveChatUiState(
    val chatId: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val branches: Map<String, List<MessageBranch>> = emptyMap(),
    val branchActive: Map<String, Int> = emptyMap(),
    val agentMode: Boolean = false,
    val isStreaming: Boolean = false,
    val displayMetrics: MessageMetrics? = null,
    val chatTokenTotals: ChatTokenTotals = EMPTY_TOKEN_TOTALS,
) {
    val hasMessages: Boolean get() = messages.isNotEmpty()
}

@Immutable
data class ComposerUiState(
    val text: String = "",
    val pendingFiles: List<PendingFile> = emptyList(),
    val codeMode: Boolean = false,
    val webSearch: Boolean = false,
    val activeTemplate: PromptTemplate? = null,
    val editingState: EditingState? = null,
)

@Immutable
data class OverlayUiState(
    val settingsOpen: Boolean = false,
    val metricsSheetOpen: Boolean = false,
    val codePreview: CodePreviewState? = null,
    val pendingSettingsImport: OmniSettings? = null,
)

private val EMPTY_TOKEN_TOTALS = ChatTokenTotals(
    input = 0L,
    output = 0L,
    cached = 0L,
    replies = 0,
    estimated = false,
    inputEstimated = false,
    outputEstimated = false,
)

class OmniViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private val SLASH_SEARCH_RE = Regex("^/search\\b\\s*([\\s\\S]*)$", RegexOption.IGNORE_CASE)
        private val SLASH_AGENT_RE = Regex("^/agent\\b\\s*([\\s\\S]*)$", RegexOption.IGNORE_CASE)
        private val WHITESPACE_RE = Regex("\\s+")
        private const val STREAM_UI_FRAME_MS = 32.0
        private const val MAX_CACHED_CHATS = 16
    }

    private val settingsStore = SettingsStore(application)
    private val chatRepoLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ChatRepository(OmniDatabase.getInstance(application).chatDao())
    }
    private val chatRepo: ChatRepository get() = chatRepoLazy.value

    private val workerClientLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { WorkerClient() }
    private val workerClient: WorkerClient get() = workerClientLazy.value

    private val json = OmniJson.Lenient

    // Internal domain state
    private val loadedChatsLock = Any()
    private val loadedChats = LinkedHashMap<String, Chat>(MAX_CACHED_CHATS + 2, 0.75f, true)
    private val _chatSummaries = MutableStateFlow<List<ChatSummary>>(emptyList())
    private val _activeChatId = MutableStateFlow<String?>(null)
    private val _incognitoChat = MutableStateFlow<Chat?>(null)
    private val _streamingChatIds = MutableStateFlow<Set<String>>(emptySet())
    private val _sidebarSearchQuery = MutableStateFlow("")

    // Fine-grained UI StateFlows so streaming tokens, composer typing, sidebar search,
    // overlays, and toasts only recompose the exact subtree that observes them.
    private val _incognito = MutableStateFlow(false)
    val incognitoState: StateFlow<Boolean> = _incognito.asStateFlow()

    private val _settings = MutableStateFlow(OmniSettings())
    val settingsState: StateFlow<OmniSettings> = _settings.asStateFlow()

    private val _sidebarState = MutableStateFlow(SidebarUiState())
    val sidebarState: StateFlow<SidebarUiState> = _sidebarState.asStateFlow()

    private val _activeChatState = MutableStateFlow(ActiveChatUiState())
    val activeChatState: StateFlow<ActiveChatUiState> = _activeChatState.asStateFlow()

    private val _streamingMessages = MutableStateFlow<Map<String, ChatMessage>>(emptyMap())
    val streamingMessages: StateFlow<Map<String, ChatMessage>> = _streamingMessages.asStateFlow()

    private val _liveStatusLabels = MutableStateFlow<Map<String, String>>(emptyMap())
    val liveStatusLabels: StateFlow<Map<String, String>> = _liveStatusLabels.asStateFlow()

    private val _composerState = MutableStateFlow(ComposerUiState())
    val composerState: StateFlow<ComposerUiState> = _composerState.asStateFlow()

    private val _overlayState = MutableStateFlow(OverlayUiState())
    val overlayState: StateFlow<OverlayUiState> = _overlayState.asStateFlow()

    private val _toastState = MutableStateFlow<ToastMessage?>(null)
    val toastState: StateFlow<ToastMessage?> = _toastState.asStateFlow()

    private val streamJobs = ConcurrentHashMap<String, Job>()
    private val activeStreamCheckpoints = ConcurrentHashMap<String, () -> Pair<Int, ChatMessage>>()
    private val sandboxes = ConcurrentHashMap<String, SandboxSession>()
    private val keepaliveJobs = ConcurrentHashMap<String, Job>()
    private var toastDismissJob: Job? = null
    private var loadChatJob: Job? = null
    private var sidebarSearchJob: Job? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            // Load DataStore snapshot (settings + activeChatId in one read) and lightweight
            // Room chat summaries (without payloadJson blobs) in parallel off the main thread.
            val settingsDeferred = async { settingsStore.loadInitialSnapshot() }
            val summariesDeferred = async { chatRepo.loadChatSummaries() }

            val snapshot = settingsDeferred.await()
            val summaries = summariesDeferred.await()

            val resolvedActive = if (snapshot.activeChatId != null && summaries.any { it.id == snapshot.activeChatId }) {
                snapshot.activeChatId
            } else {
                summaries.firstOrNull()?.id
            }

            val initialActiveChat = resolvedActive?.let { chatRepo.loadChatById(it) }
            if (initialActiveChat != null) {
                putLoadedChat(initialActiveChat)
            }

            _settings.value = snapshot.settings
            _chatSummaries.value = summaries
            _activeChatId.value = resolvedActive
            refreshSidebarState()
            refreshActiveChatState()
        }
    }

    // ---- Toast ----

    fun showToast(text: String, isInfo: Boolean = false) {
        val msg = ToastMessage(text = text, isInfo = isInfo)
        _toastState.value = msg
        toastDismissJob?.cancel()
        toastDismissJob = viewModelScope.launch {
            delay(4000)
            _toastState.update { current ->
                if (current?.id == msg.id) null else current
            }
        }
    }

    fun showInfoToast(text: String) {
        showToast(text, isInfo = true)
    }

    fun dismissToast() {
        toastDismissJob?.cancel()
        _toastState.value = null
    }

    // ---- Navigation / Chats ----

    fun setSidebarSearchQuery(query: String) {
        _sidebarSearchQuery.value = query
        val q = query.trim()
        sidebarSearchJob?.cancel()
        if (q.isEmpty()) {
            refreshSidebarState()
            return
        }
        // Reflect the typed query immediately so BasicTextField never stalls.
        _sidebarState.update { it.copy(searchQuery = query) }
        sidebarSearchJob = viewModelScope.launch(Dispatchers.IO) {
            val matchedFromDb = chatRepo.searchChats(q)
            val merged = LinkedHashMap<String, Chat>(matchedFromDb.size + 4)
            for (c in matchedFromDb) merged[c.id] = c
            // Ensure recently modified in-memory chats are always reflected in search
            for (c in snapshotLoadedChats()) {
                if (c.incognito) continue
                val matches = c.title.contains(q, ignoreCase = true) ||
                    c.messages.any { it.content.contains(q, ignoreCase = true) }
                if (matches) merged[c.id] = c else merged.remove(c.id)
            }
            val items = merged.values
                .sortedWith(ChatComparator)
                .map { chat ->
                    SidebarChatItem(
                        id = chat.id,
                        title = chat.title,
                        isPinned = chat.pinnedAt != null,
                        snippet = if (chat.title.contains(q, ignoreCase = true)) null else findSearchSnippet(chat, q),
                    )
                }
            if (_sidebarSearchQuery.value.trim() == q) {
                _sidebarState.update {
                    it.copy(
                        items = items,
                        searchQuery = _sidebarSearchQuery.value,
                    )
                }
            }
        }
    }

    fun startNewChat() {
        cancelMessageEdit()
        val chat = createChat(asIncognito = _incognito.value)
        if (!chat.incognito) persistActiveChatId(chat.id)
    }

    private fun createChat(asIncognito: Boolean): Chat {
        val now = System.currentTimeMillis()
        val chat = Chat(
            id = generateChatId(),
            title = if (asIncognito) "Incognito chat" else "New chat",
            messages = emptyList(),
            createdAt = now,
            updatedAt = now,
            incognito = asIncognito,
        )
        _overlayState.update { if (it.metricsSheetOpen) it.copy(metricsSheetOpen = false) else it }
        if (asIncognito) {
            _incognitoChat.value = chat
            refreshSidebarState()
            refreshActiveChatState()
        } else {
            loadChatJob?.cancel()
            putLoadedChat(chat)
            _activeChatId.value = chat.id
            upsertSummary(chat.toSummary(), resort = true)
            refreshActiveChatState()
            viewModelScope.launch {
                chatRepo.saveChat(chat)
                settingsStore.saveActiveChatId(chat.id)
            }
        }
        return chat
    }

    fun selectChat(chatId: String) {
        if (_incognito.value) return
        cancelMessageEdit()
        _overlayState.update { if (it.metricsSheetOpen) it.copy(metricsSheetOpen = false) else it }
        _activeChatId.value = chatId
        refreshSidebarState()
        persistActiveChatId(chatId)

        val cached = getLoadedChat(chatId)
        if (cached != null) {
            loadChatJob?.cancel()
            refreshActiveChatState()
            return
        }

        loadChatJob?.cancel()
        loadChatJob = viewModelScope.launch(Dispatchers.IO) {
            val loaded = chatRepo.loadChatById(chatId) ?: return@launch
            putLoadedChat(loaded)
            if (!_incognito.value && _activeChatId.value == chatId) {
                refreshActiveChatState()
            }
        }
    }

    fun deleteChat(chatId: String) {
        streamJobs.remove(chatId)?.cancel()
        activeStreamCheckpoints.remove(chatId)
        killSandboxAsync(chatId)
        removeLoadedChat(chatId)

        val remainingSummaries = _chatSummaries.value.filter { it.id != chatId }
        _chatSummaries.value = remainingSummaries
        _streamingChatIds.update { it - chatId }
        _streamingMessages.update { it - chatId }
        _liveStatusLabels.update { it - chatId }
        _composerState.update { cs ->
            if (cs.editingState?.chatId == chatId) cs.copy(editingState = null) else cs
        }

        val nextActive = if (!_incognito.value && _activeChatId.value == chatId) {
            remainingSummaries.firstOrNull()?.id
        } else {
            _activeChatId.value
        }
        val activeChanged = nextActive != _activeChatId.value
        _activeChatId.value = nextActive

        refreshSidebarState()
        if (activeChanged) {
            if (nextActive == null || getLoadedChat(nextActive) != null) {
                refreshActiveChatState()
            } else {
                loadChatJob?.cancel()
                loadChatJob = viewModelScope.launch(Dispatchers.IO) {
                    val loaded = chatRepo.loadChatById(nextActive)
                    if (loaded != null) putLoadedChat(loaded)
                    if (!_incognito.value && _activeChatId.value == nextActive) {
                        refreshActiveChatState()
                    }
                }
            }
        } else if (!_incognito.value && _activeChatId.value == null) {
            refreshActiveChatState()
        }

        viewModelScope.launch {
            chatRepo.deleteChat(chatId)
            if (!_incognito.value) {
                settingsStore.saveActiveChatId(_activeChatId.value)
            }
        }
    }

    fun togglePinChat(chatId: String) {
        val summary = _chatSummaries.value.firstOrNull { it.id == chatId } ?: return
        val nextPinnedAt = if (summary.pinnedAt != null) null else System.currentTimeMillis()
        upsertSummary(summary.copy(pinnedAt = nextPinnedAt), resort = true)

        val cached = getLoadedChat(chatId)
        if (cached != null) {
            val updated = cached.copy(pinnedAt = nextPinnedAt)
            putLoadedChat(updated)
            viewModelScope.launch { chatRepo.saveChat(updated) }
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                val loaded = chatRepo.loadChatById(chatId) ?: return@launch
                val updated = loaded.copy(pinnedAt = nextPinnedAt)
                chatRepo.saveChat(updated)
            }
        }
    }

    fun renameChat(chatId: String, newTitle: String) {
        val trimmed = newTitle.trim().take(100)
        if (trimmed.isEmpty()) return
        if (_incognito.value && _incognitoChat.value?.id == chatId) {
            _incognitoChat.update { it?.copy(title = trimmed) }
            refreshSidebarState()
            return
        }
        val summary = _chatSummaries.value.firstOrNull { it.id == chatId } ?: return
        upsertSummary(summary.copy(title = trimmed), resort = false)

        val cached = getLoadedChat(chatId)
        if (cached != null) {
            val updated = cached.copy(title = trimmed)
            putLoadedChat(updated)
            viewModelScope.launch { chatRepo.saveChat(updated) }
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                val loaded = chatRepo.loadChatById(chatId) ?: return@launch
                val updated = loaded.copy(title = trimmed)
                chatRepo.saveChat(updated)
            }
        }
    }

    fun toggleIncognito() {
        if (_incognito.value) exitIncognito() else enterIncognito()
    }

    fun enterIncognito() {
        cancelMessageEdit()
        val inc = _incognitoChat.value ?: Chat(
            id = generateChatId(),
            title = "Incognito chat",
            messages = emptyList(),
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
            incognito = true,
        )
        _incognitoChat.value = inc
        _incognito.value = true
        _overlayState.update { if (it.metricsSheetOpen) it.copy(metricsSheetOpen = false) else it }
        refreshSidebarState()
        refreshActiveChatState()
        showToast("Incognito on \u2014 this chat won\u2019t be saved", isInfo = true)
    }

    fun exitIncognito() {
        cancelMessageEdit()
        val incId = _incognitoChat.value?.id
        if (incId != null) {
            streamJobs.remove(incId)?.cancel()
            activeStreamCheckpoints.remove(incId)
            killSandboxAsync(incId)
            _streamingChatIds.update { it - incId }
            _streamingMessages.update { it - incId }
            _liveStatusLabels.update { it - incId }
        }
        _incognitoChat.value = null
        _incognito.value = false
        _overlayState.update { if (it.metricsSheetOpen) it.copy(metricsSheetOpen = false) else it }

        val summaries = _chatSummaries.value
        val curActive = _activeChatId.value
        val nextActive = if (curActive != null && summaries.any { it.id == curActive }) {
            curActive
        } else {
            summaries.firstOrNull()?.id
        }
        _activeChatId.value = nextActive
        refreshSidebarState()
        if (nextActive == null || getLoadedChat(nextActive) != null) {
            refreshActiveChatState()
        } else {
            loadChatJob?.cancel()
            loadChatJob = viewModelScope.launch(Dispatchers.IO) {
                val loaded = chatRepo.loadChatById(nextActive)
                if (loaded != null) putLoadedChat(loaded)
                if (!_incognito.value && _activeChatId.value == nextActive) {
                    refreshActiveChatState()
                }
            }
        }
    }

    // ---- Composer / Templates / Files / Modes ----

    fun onComposerTextChange(text: String) {
        _composerState.update { it.copy(text = text) }
    }

    fun appendDictatedText(transcript: String) {
        val clean = transcript.trim()
        if (clean.isEmpty()) return
        _composerState.update { cs ->
            val cur = cs.text.trim()
            val next = if (cur.isEmpty()) clean else "$cur $clean"
            cs.copy(text = next)
        }
    }

    fun applySuggestionChip(key: String) {
        val prompt = OmniCatalog.SUGGESTION_PROMPTS[key] ?: return
        _composerState.update { it.copy(text = prompt) }
        if (key == "choice") {
            sendMessage()
        }
    }

    fun searchCommandQuery(text: String): String? {
        val m = SLASH_SEARCH_RE.find(text) ?: return null
        return m.groupValues[1].replace(WHITESPACE_RE, " ").trim()
    }

    fun agentCommandQuery(text: String): String? {
        val m = SLASH_AGENT_RE.find(text) ?: return null
        return m.groupValues[1].replace(WHITESPACE_RE, " ").trim()
    }

    fun applySlashTemplate(item: PromptTemplate) {
        if (item.key.equals("agent", ignoreCase = true)) {
            _composerState.update { it.copy(text = "") }
            toggleAgentMode()
            return
        }
        if (item.key == "search") {
            val q = searchCommandQuery(_composerState.value.text)
            if (!q.isNullOrEmpty()) {
                _composerState.update {
                    it.copy(
                        text = q,
                        webSearch = true,
                        activeTemplate = null,
                    )
                }
                sendMessage(SendOptions(searchMode = "on"))
                return
            }
        }
        _composerState.update { cs ->
            cs.copy(
                text = item.prompt,
                codeMode = if (item.enableCodeMode) true else cs.codeMode,
                webSearch = if (item.enableWebSearch) true else cs.webSearch,
                activeTemplate = item,
            )
        }
        if (item.enableCodeMode) showToast("Code mode activated", isInfo = true)
        if (item.enableWebSearch) showToast("Web search activated", isInfo = true)
    }

    fun dismissCodeMode() {
        _composerState.update { it.copy(codeMode = false) }
        showToast("Code mode disabled", isInfo = true)
    }

    fun dismissWebSearch() {
        _composerState.update { it.copy(webSearch = false) }
        showToast("Web search disabled", isInfo = true)
    }

    fun dismissActiveTemplate() {
        _composerState.update { it.copy(activeTemplate = null) }
        showToast("Template disabled", isInfo = true)
    }

    fun addPendingFiles(incoming: List<PendingFile>) {
        if (incoming.isEmpty()) return
        val visionOk = _settings.value.supportsVision()
        val accepted = mutableListOf<PendingFile>()
        var rejectedVision = false
        for (f in incoming) {
            if (f.isImage && !visionOk) {
                rejectedVision = true
                continue
            }
            accepted += f
        }
        if (rejectedVision) {
            showToast("This model doesn\u2019t support images", isInfo = true)
        }
        if (accepted.isNotEmpty()) {
            _composerState.update { it.copy(pendingFiles = it.pendingFiles + accepted) }
        }
    }

    fun removePendingFile(fileId: String) {
        _composerState.update { cs -> cs.copy(pendingFiles = cs.pendingFiles.filter { it.id != fileId }) }
    }

    fun toggleAgentMode() {
        val settings = _settings.value
        val chat = currentActiveChat() ?: createChat(asIncognito = _incognito.value)
        if (!settings.agentAvailable()) {
            val lbl = OmniCatalog.SANDBOX_PROVIDERS[settings.activeSandboxProviderId()]?.label ?: "E2B"
            val msg = if (settings.activeSandboxKey().isNotBlank()) {
                "This model does not support tool calling"
            } else {
                "Add your $lbl API key in settings to use agent mode"
            }
            showToast(msg, isInfo = true)
            return
        }
        val nextOn = !chat.agentMode
        val updated = chat.copy(agentMode = nextOn)
        replaceChatInState(updated, persist = !updated.incognito, updateSummary = false)
        if (!nextOn) killSandboxAsync(updated.id)
        showToast(
            if (nextOn) "Agent mode: on \u2014 the model can run code" else "Agent mode: off",
            isInfo = true,
        )
    }

    // ---- Model & Effort Picker ----

    fun selectModel(modelId: String) {
        val s = _settings.value
        val quickMatch = s.quickCustomModels.firstOrNull { it.provider == s.provider && it.id == modelId }
        val next = s.copy(
            model = modelId,
            customModelId = "",
            customModelCtx = quickMatch?.ctx ?: s.customModelCtx,
        ).normalized()
        persistSettings(next)
    }

    fun saveQuickCustomModel(editingModelId: String?, rawId: String, rawName: String, rawCtx: Int?) {
        val id = rawId.trim()
        if (id.isEmpty()) {
            showToast("Model ID is required")
            return
        }
        val name = rawName.trim().ifEmpty { id }
        val ctx = rawCtx?.takeIf { it > 0 } ?: 131072
        val s = _settings.value
        val activeCustom = s.customProvider()

        val nextSettings = if (activeCustom != null) {
            val list = activeCustom.models.toMutableList()
            val targetKey = editingModelId ?: id
            val idx = list.indexOfFirst { it.id == targetKey }
            val entry = CustomModel(id = id, name = name, ctx = ctx)
            if (idx >= 0) list[idx] = entry else list.add(entry)
            val nextProviders = s.customProviders.map {
                if (it.id == activeCustom.id) it.copy(models = list) else it
            }
            s.copy(
                customProviders = nextProviders,
                customModels = if (activeCustom.id == "custom") list else s.customModels,
                model = if (s.model == editingModelId || s.model.isBlank()) id else s.model,
                customModelId = id,
                customModelCtx = ctx,
            )
        } else {
            val list = s.quickCustomModels.toMutableList()
            val targetKey = editingModelId ?: id
            val idx = list.indexOfFirst { it.provider == s.provider && it.id == targetKey }
            val entry = QuickCustomModel(provider = s.provider, id = id, name = name, ctx = ctx)
            if (idx >= 0) list[idx] = entry else list.add(entry)
            s.copy(
                quickCustomModels = list,
                model = if (s.model == editingModelId || s.model.isBlank()) id else s.model,
                customModelId = id,
                customModelCtx = ctx,
            )
        }.normalized()

        persistSettings(nextSettings)
        showToast(if (editingModelId != null) "Model updated" else "Model added: $name", isInfo = true)
    }

    fun deleteCustomModel(modelId: String) {
        val s = _settings.value
        val activeCustom = s.customProvider()
        val next = if (activeCustom != null) {
            s.copy(customProviders = s.customProviders.map {
                if (it.id == activeCustom.id) it.copy(models = it.models.filter { m -> m.id != modelId }) else it
            })
        } else {
            s.copy(quickCustomModels = s.quickCustomModels.filter { !(it.provider == s.provider && it.id == modelId) })
        }
        val fixedModel = if (next.model == modelId) {
            next.allModelsForComposer().firstOrNull()?.id.orEmpty()
        } else {
            next.model
        }
        persistSettings(next.copy(model = fixedModel).normalized())
        showToast("Model deleted", isInfo = true)
    }

    fun selectEffort(tier: String) {
        val next = _settings.value.copy(effort = tier).normalized()
        persistSettings(next)
    }

    fun toggleThinking(enabled: Boolean) {
        val next = _settings.value.copy(thinking = enabled)
        persistSettings(next)
    }

    // ---- Settings & Modals ----

    fun openSettings() {
        _overlayState.update { it.copy(settingsOpen = true) }
    }

    fun fetchCustomProviderModels(
        baseURL: String,
        apiKey: String,
        format: String,
        onResult: (models: List<CustomModel>?, error: String?) -> Unit,
    ) {
        val settings = _settings.value
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val models = workerClient.fetchCustomModels(settings, baseURL, apiKey, format)
                withContext(Dispatchers.Main) { onResult(models, null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onResult(null, e.message ?: "network error") }
            }
        }
    }

    fun closeSettingsAndSave(updated: OmniSettings) {
        persistSettings(updated.normalized())
        _overlayState.update { it.copy(settingsOpen = false) }
        showToast("Settings saved", isInfo = true)
    }

    fun dismissSettingsWithoutSaving() {
        _overlayState.update { it.copy(settingsOpen = false) }
    }

    fun resetSettings(): OmniSettings {
        val fresh = OmniSettings()
        persistSettings(fresh)
        return fresh
    }

    fun setMetricsSheetOpen(open: Boolean) {
        _overlayState.update { it.copy(metricsSheetOpen = open) }
    }

    fun openCodePreview(code: String, language: String) {
        _overlayState.update { it.copy(codePreview = CodePreviewState(code = code, language = language)) }
    }

    fun closeCodePreview() {
        _overlayState.update { it.copy(codePreview = null) }
    }

    // ---- Message Editing ----

    fun beginComposerEdit(msgIndex: Int) {
        val chat = currentActiveChat() ?: return
        if (chat.id in _streamingChatIds.value) return
        val msg = chat.messages.getOrNull(msgIndex) ?: return
        if (msg.role != "user") return

        val restored = restorePendingFilesFromMessage(msg)
        val visionOk = _settings.value.supportsVision()
        val kept = mutableListOf<PendingFile>()
        var skippedVision = false
        for (f in restored) {
            if (f.isImage && !visionOk) {
                skippedVision = true
                continue
            }
            kept += f
        }
        if (skippedVision) {
            showToast("This model doesn\u2019t support images \u2014 attachments omitted", isInfo = true)
        }
        _composerState.update {
            it.copy(
                editingState = EditingState(chatId = chat.id, msgIndex = msgIndex),
                text = stripAttachmentMarker(msg.content),
                pendingFiles = kept,
            )
        }
    }

    fun cancelMessageEdit() {
        if (_composerState.value.editingState == null) return
        _composerState.update {
            it.copy(
                editingState = null,
                text = "",
                pendingFiles = emptyList(),
            )
        }
    }

    fun applyMessageEdit() {
        val cs = _composerState.value
        val edit = cs.editingState ?: return
        val chat = currentActiveChat() ?: run { cancelMessageEdit(); return }
        if (chat.id != edit.chatId || chat.id in _streamingChatIds.value) return
        val text = cs.text.trim()
        if (text.isEmpty() && cs.pendingFiles.isEmpty()) return
        val msg = chat.messages.getOrNull(edit.msgIndex)
        if (msg == null || msg.role != "user") {
            cancelMessageEdit()
            return
        }
        val payload = buildUserMessagePayload(text, cs.pendingFiles, skipPrefix = true)
        val updatedMsg = msg.copy(content = payload.displayContent, apiContent = payload.apiContent)
        val truncated = chat.messages.take(edit.msgIndex) + updatedMsg
        val updatedChat = chat.copy(
            messages = truncated,
            metrics = null,
            updatedAt = System.currentTimeMillis(),
        )
        replaceChatInState(updatedChat, persist = !updatedChat.incognito, updateSummary = true, resort = true)
        _composerState.update {
            it.copy(
                editingState = null,
                text = "",
                pendingFiles = emptyList(),
            )
        }
        sendMessage(SendOptions(skipUserPush = true))
    }

    // ---- Regenerate & Branches ----

    fun regenerateMessage(msgIndex: Int, opts: SendOptions = SendOptions()) {
        val chat = currentActiveChat() ?: return
        if (chat.id in _streamingChatIds.value) return
        val oldMsg = chat.messages.getOrNull(msgIndex) ?: return
        val parentIdx = msgIndex - 1
        val parentUser = chat.messages.getOrNull(parentIdx) ?: return
        if (parentUser.role != "user") return

        val key = parentIdx.toString()
        val nextBranches = chat.branches.toMutableMap()
        val nextLiveReplies = chat.liveReplies.toMutableMap()
        val arr = (nextBranches[key] ?: emptyList()).toMutableList()
        nextLiveReplies.remove(key)?.let { arr.add(it) }

        val isDup = arr.any { it.content == oldMsg.content && it.steps == null && oldMsg.steps == null }
        if (!isDup) {
            arr.add(oldMsg.toBranchSnapshot())
        }
        nextBranches[key] = arr
        val nextBranchActive = chat.branchActive.toMutableMap()
        nextBranchActive[key] = arr.size

        // Preserve original user prompt + attachments when regenerating
        val updatedChat = chat.copy(
            messages = chat.messages.take(parentIdx + 1),
            metrics = null,
            branches = nextBranches,
            branchActive = nextBranchActive,
            liveReplies = nextLiveReplies,
            updatedAt = System.currentTimeMillis(),
        )
        replaceChatInState(updatedChat, persist = !updatedChat.incognito, updateSummary = true, resort = true)
        sendMessage(opts.copy(skipUserPush = true))
    }

    fun cycleBranch(parentUserIdx: Int, direction: Int) {
        val chat = currentActiveChat() ?: return
        if (chat.id in _streamingChatIds.value) return
        val key = parentUserIdx.toString()
        val branches = chat.branches[key]?.toMutableList() ?: return
        if (branches.isEmpty()) return
        val current = chat.messages.getOrNull(parentUserIdx + 1) ?: return
        if (current.role != "assistant") return

        val liveReplies = chat.liveReplies.toMutableMap()
        var active = (chat.branchActive[key] ?: branches.size).coerceIn(0, branches.size)
        val total = branches.size + 1

        if (active < branches.size) {
            branches[active] = current.toBranchSnapshot()
        } else {
            liveReplies[key] = current.toBranchSnapshot()
        }

        active = ((active + direction) % total + total) % total
        val nextAssistant = if (active < branches.size) {
            current.withBranchRestored(branches[active])
        } else {
            val stashed = liveReplies.remove(key)
            if (stashed != null) current.withBranchRestored(stashed) else current
        }

        val nextMessages = chat.messages.toMutableList()
        nextMessages[parentUserIdx + 1] = nextAssistant

        val updated = chat.copy(
            messages = nextMessages,
            branches = chat.branches + (key to branches.toList()),
            branchActive = chat.branchActive + (key to active),
            liveReplies = liveReplies,
        )
        replaceChatInState(updated, persist = !updated.incognito, updateSummary = false)
    }

    fun toggleSourcesOpen(msgIndex: Int) {
        val chat = currentActiveChat() ?: return
        val msg = chat.messages.getOrNull(msgIndex) ?: return
        val nextMsgs = chat.messages.toMutableList()
        nextMsgs[msgIndex] = msg.copy(sourcesOpen = !msg.sourcesOpen)
        replaceChatInState(chat.copy(messages = nextMsgs), persist = !chat.incognito, updateSummary = false)
    }

    fun expandSources(msgIndex: Int) {
        val chat = currentActiveChat() ?: return
        val msg = chat.messages.getOrNull(msgIndex) ?: return
        if (msg.sourcesOpen) return
        val nextMsgs = chat.messages.toMutableList()
        nextMsgs[msgIndex] = msg.copy(sourcesOpen = true)
        replaceChatInState(chat.copy(messages = nextMsgs), persist = !chat.incognito, updateSummary = false)
    }

    // ---- Send & Streaming Engine ----

    fun sendMessage(rawOpts: SendOptions = SendOptions()) {
        val activeBefore = currentActiveChat()
        if (activeBefore != null && activeBefore.id in _streamingChatIds.value) return

        val cs = _composerState.value
        var opts = rawOpts
        var text = cs.text.trim()
        val pending = cs.pendingFiles

        val slashSearch = searchCommandQuery(text)
        if (slashSearch != null) {
            if (slashSearch.isEmpty() && pending.isEmpty() && !opts.skipUserPush) {
                showToast("Type a query after /search")
                return
            }
            if (slashSearch.isNotEmpty()) {
                text = slashSearch
                opts = opts.copy(searchMode = "on")
            }
        }
        var enableAgentOnSend = false
        val slashAgent = agentCommandQuery(text)
        if (slashAgent != null) {
            if (slashAgent.isEmpty() && pending.isEmpty() && !opts.skipUserPush) {
                _composerState.update { it.copy(text = "") }
                toggleAgentMode()
                return
            }
            if (!_settings.value.agentAvailable()) {
                toggleAgentMode()
                return
            }
            text = slashAgent
            enableAgentOnSend = true
        }
        if (!opts.skipUserPush && text.isEmpty() && pending.isEmpty()) return

        val settings = _settings.value
        if (settings.apiEndpoint.isBlank()) {
            showToast("Set your API endpoint in Settings first")
            return
        }
        if (!settings.hasValidEndpoint()) {
            showToast("Enter a valid http or https API endpoint in Settings")
            return
        }
        val effectiveKey = settings.effectiveApiKey()
        if (effectiveKey.isBlank()) {
            showToast("Set your API key in Settings first")
            return
        }
        val activeCustom = settings.customProvider()
        if (activeCustom != null && activeCustom.baseURL.isBlank()) {
            showToast("Set the custom provider base URL in Settings first")
            return
        }

        var chat = activeBefore ?: createChat(asIncognito = _incognito.value)
        if (enableAgentOnSend && !chat.agentMode) {
            chat = chat.copy(agentMode = true)
        }
        val currentWebSearch = cs.webSearch
        val currentCodeMode = cs.codeMode
        val currentTemplate = cs.activeTemplate

        val now = System.currentTimeMillis()
        var userApiContent: JsonElement? = null
        if (!opts.skipUserPush) {
            val payload = buildUserMessagePayload(text, pending, activeTemplate = currentTemplate)
            userApiContent = payload.apiContent
            val userMsg = ChatMessage(
                role = "user",
                content = payload.displayContent,
                apiContent = payload.apiContent,
            )
            val titleSource = text.ifEmpty {
                if (pending.size == 1) pending[0].name else "${pending.size} attachments"
            }
            val nextTitle = if (chat.title == "New chat" || chat.title == "Incognito chat") {
                deriveTitle(titleSource)
            } else {
                chat.title
            }
            chat = chat.copy(
                title = nextTitle,
                messages = chat.messages + userMsg,
                updatedAt = now,
            )
        } else {
            chat = chat.copy(updatedAt = now)
        }

        val searchActive = currentWebSearch || opts.searchMode == "on"
        val initialLabel = when {
            searchActive && pending.isNotEmpty() -> "Searching web \u00b7 Looking at images."
            searchActive -> "Searching web."
            currentCodeMode -> "Writing code."
            opts.effort != null -> "Thinking harder."
            opts.lengthHint == "long" -> "Writing a longer response."
            opts.lengthHint == "short" -> "Writing a concise response."
            pending.isNotEmpty() -> if (pending.any { it.isImage }) "Looking at images." else "Reading files."
            else -> "Thinking."
        }

        val assistantPlaceholder = ChatMessage(
            role = "assistant",
            content = "",
            thinking = "",
            thinkingComplete = false,
            initialLabel = initialLabel,
        )
        val assistantIndex = chat.messages.size
        val chatSnapshotForWire = chat.messages
        chat = chat.copy(messages = chat.messages + assistantPlaceholder)

        _composerState.update {
            it.copy(
                text = if (opts.skipUserPush) it.text else "",
                pendingFiles = if (opts.skipUserPush) it.pendingFiles else emptyList(),
                webSearch = false,
                codeMode = false,
                activeTemplate = null,
            )
        }
        _streamingChatIds.update { it + chat.id }
        _streamingMessages.update { it + (chat.id to assistantPlaceholder) }
        _liveStatusLabels.update { it + (chat.id to initialLabel) }
        replaceChatInState(chat, persist = !chat.incognito, updateSummary = true, resort = true)

        val agentActive = chat.agentMode && settings.agentAvailable()
        val requestMaxTokens = if (opts.lengthHint == "long") {
            (settings.maxTokens * 2).coerceIn(settings.maxTokens, 32768)
        } else {
            settings.maxTokens
        }

        var resolvedSearchMode = when {
            opts.searchMode == "off" -> "off"
            searchActive -> "on"
            else -> settings.searchMode.ifBlank { "auto" }
        }
        val nativeOnlyProvider = OmniCatalog.isNativeSearchProvider(settings.provider)
        val hasTavilyKey = settings.tavilyKey.trim().isNotEmpty()
        var effectiveBackend = if (settings.searchBackend == "tavily") "tavily" else "auto"
        if (effectiveBackend == "tavily" && !hasTavilyKey && nativeOnlyProvider) {
            effectiveBackend = "auto"
        }
        val usesTavily = effectiveBackend == "tavily" || !nativeOnlyProvider
        if (resolvedSearchMode != "off" && usesTavily && !hasTavilyKey) {
            if (resolvedSearchMode == "on") {
                showToast("Add your Tavily API key in Settings to use web search", isInfo = true)
            }
            resolvedSearchMode = "off"
        }

        val actualModel = settings.actualModelId()
        val effectiveEffort = opts.effort ?: settings.effort
        val chatId = chat.id
        val isIncognitoChat = chat.incognito
        val skipUserPush = opts.skipUserPush
        val lengthHint = opts.lengthHint

        val job = viewModelScope.launch(Dispatchers.Default) {
            // Build wire JSON history off the main thread
            val wireMessages = buildWireMessages(
                priorMessages = chatSnapshotForWire,
                skipUserPush = skipUserPush,
                userApiContent = userApiContent,
                agentActive = agentActive,
                lengthHint = lengthHint,
                systemPrompt = settings.systemPrompt,
                codeMode = currentCodeMode,
            )
            runStreamingConversation(
                chatId = chatId,
                isIncognitoChat = isIncognitoChat,
                assistantIndex = assistantIndex,
                initialAssistant = assistantPlaceholder,
                settings = settings,
                effectiveKey = effectiveKey,
                actualModel = actualModel,
                initialMessages = wireMessages,
                requestMaxTokens = requestMaxTokens,
                resolvedSearchMode = resolvedSearchMode,
                effectiveBackend = effectiveBackend,
                usesTavily = usesTavily,
                effectiveEffort = effectiveEffort,
                agentActive = agentActive,
            )
        }
        streamJobs[chatId] = job
    }

    private fun buildWireMessages(
        priorMessages: List<ChatMessage>,
        skipUserPush: Boolean,
        userApiContent: JsonElement?,
        agentActive: Boolean,
        lengthHint: String?,
        systemPrompt: String,
        codeMode: Boolean,
    ): List<JsonObject> {
        val historyMessages = ArrayList<JsonObject>(priorMessages.size + 1)
        for (m in priorMessages) {
            if (m.role == "user" || (m.role == "assistant" && (m.content.isNotEmpty() || !m.steps.isNullOrEmpty()))) {
                historyMessages += messageToApiMessages(m)
            }
        }
        if (!skipUserPush && userApiContent != null) {
            val lastUser = buildJsonObject {
                put("role", "user")
                put("content", userApiContent)
            }
            if (historyMessages.isEmpty() || historyMessages.last()["role"]?.toString() != "\"user\"") {
                historyMessages += lastUser
            } else {
                historyMessages[historyMessages.lastIndex] = lastUser
            }
        }

        val wireMessages = ArrayList<JsonObject>(historyMessages.size + 4)
        if (agentActive) {
            wireMessages += buildJsonObject {
                put("role", "system")
                put("content", OmniCatalog.AGENT_SYSTEM_PROMPT)
            }
        }
        lengthHint?.let { hintKey ->
            OmniCatalog.LENGTH_HINTS[hintKey]?.let { hint ->
                wireMessages += buildJsonObject {
                    put("role", "system")
                    put("content", hint)
                }
            }
        }
        if (systemPrompt.isNotBlank()) {
            wireMessages += buildJsonObject {
                put("role", "system")
                put("content", systemPrompt)
            }
        }
        if (codeMode) {
            wireMessages += buildJsonObject {
                put("role", "system")
                put("content", OmniCatalog.CODE_MODE_SYSTEM_PROMPT)
            }
        }
        wireMessages += historyMessages
        return wireMessages
    }

    private suspend fun runStreamingConversation(
        chatId: String,
        isIncognitoChat: Boolean,
        assistantIndex: Int,
        initialAssistant: ChatMessage,
        settings: OmniSettings,
        effectiveKey: String,
        actualModel: String,
        initialMessages: List<JsonObject>,
        requestMaxTokens: Int,
        resolvedSearchMode: String,
        effectiveBackend: String,
        usesTavily: Boolean,
        effectiveEffort: String,
        agentActive: Boolean,
    ) {
        val bufLock = Any()
        val contentBuf = StringBuilder(256).apply { append(initialAssistant.content) }
        val thinkingBuf = StringBuilder(256).apply { append(initialAssistant.thinking) }
        var thinkingComplete = initialAssistant.thinkingComplete
        var currentSearch = initialAssistant.search
        var currentSteps = initialAssistant.steps
        val initialLabel = initialAssistant.initialLabel

        fun snapshotAssistant(): ChatMessage = synchronized(bufLock) {
            ChatMessage(
                role = "assistant",
                content = contentBuf.toString(),
                thinking = thinkingBuf.toString(),
                thinkingComplete = thinkingComplete,
                search = currentSearch,
                steps = currentSteps,
                initialLabel = initialLabel,
            )
        }

        activeStreamCheckpoints[chatId] = { assistantIndex to snapshotAssistant() }

        val currentMessages = initialMessages.toMutableList()
        var includeTools = agentActive
        val runStartMs = nowMonoMs()
        val turnRecords = mutableListOf<TurnRecord>()
        var totalToolMs = 0.0
        var totalToolCalls = 0
        var lastStopReason: String? = null
        val thinkKey = settings.thinkModelKey()

        val pushLock = Any()
        var lastUiPushMs = 0.0
        var trailingPushJob: Job? = null

        fun emitSnapshot(snapshot: ChatMessage, persist: Boolean) {
            // Regular streaming ticks only emit into _streamingMessages so historical
            // bubbles, composer, toolbar, and sidebar experience zero recompositions.
            _streamingMessages.update { it + (chatId to snapshot) }
            if (persist) {
                commitAssistantToChat(chatId, isIncognitoChat, assistantIndex, snapshot, persist = true)
            }
        }

        fun pushAssistantUpdate(force: Boolean = false, persist: Boolean = false) {
            var immediateSnapshot: ChatMessage? = null
            synchronized(pushLock) {
                if (force || persist) {
                    trailingPushJob?.cancel()
                    trailingPushJob = null
                    lastUiPushMs = nowMonoMs()
                    immediateSnapshot = snapshotAssistant()
                } else {
                    val now = nowMonoMs()
                    val elapsed = now - lastUiPushMs
                    if (elapsed >= STREAM_UI_FRAME_MS) {
                        trailingPushJob?.cancel()
                        trailingPushJob = null
                        lastUiPushMs = now
                        immediateSnapshot = snapshotAssistant()
                    } else if (trailingPushJob?.isActive != true) {
                        val waitMs = (STREAM_UI_FRAME_MS - elapsed).toLong().coerceAtLeast(8L)
                        trailingPushJob = viewModelScope.launch(Dispatchers.Default) {
                            delay(waitMs)
                            val delayedSnap = synchronized(pushLock) {
                                lastUiPushMs = nowMonoMs()
                                snapshotAssistant()
                            }
                            emitSnapshot(delayedSnap, persist = false)
                        }
                    }
                }
            }
            immediateSnapshot?.let { emitSnapshot(it, persist = persist) }
        }

        fun cancelTrailingPush() {
            synchronized(pushLock) {
                trailingPushJob?.cancel()
                trailingPushJob = null
            }
        }

        fun setStatusLabel(label: String) {
            _liveStatusLabels.update { it + (chatId to label) }
        }

        fun buildRequestObject(): JsonObject = buildJsonObject {
            val activeCustom = settings.customProvider()
            put("provider", if (activeCustom != null) "custom" else settings.provider)
            put("model", actualModel)
            put("apiKey", effectiveKey)
            put("messages", buildJsonArray { currentMessages.forEach { add(it) } })
            put("temperature", settings.temperature)
            put("max_tokens", requestMaxTokens)
            put("stream", true)
            put("thinking", settings.thinking)
            put("searchMode", resolvedSearchMode)
            put("effort", effectiveEffort)
            if (resolvedSearchMode != "off") {
                put("searchBackend", effectiveBackend)
                put("searchDepth", settings.searchDepth)
                if (usesTavily) put("tavilyKey", settings.tavilyKey.trim())
            }
            if (includeTools) {
                put("tools", OmniCatalog.AGENT_TOOLS_JSON)
            }
            if (activeCustom != null) {
                put("baseURL", activeCustom.baseURL)
                put("apiFormat", if (activeCustom.format == "anthropic") "anthropic" else "openai")
            }
            if (settings.proxyKey.isNotBlank()) {
                put("proxyKey", settings.proxyKey.trim())
            }
        }

        suspend fun runOneTurn(reqObj: JsonObject): List<ToolCallRecord> {
            val turn = TurnRecord(startMs = nowMonoMs())
            turnRecords += turn

            data class PendingTool(var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder())
            val pendingTools = linkedMapOf<Int, PendingTool>()
            val toolOrder = mutableListOf<Int>()

            val latestSettings = _settings.value
            val presumeOpen = latestSettings.implicitThinkModels[thinkKey] == true
            val thinkSplit = ThinkSplitter(presumeOpen = presumeOpen)
            var thinkSettled = false

            fun markToken(visible: Boolean) {
                val now = nowMonoMs()
                if (turn.firstTokenMs == null) turn.firstTokenMs = now
                if (visible) {
                    if (turn.firstVisibleMs == null) turn.firstVisibleMs = now
                    turn.deltaCount++
                }
            }

            fun applyVisibleDelta(raw: String) {
                val split = thinkSplit.feed(raw)
                val showThinking = _settings.value.thinking
                if (split.reclaim) {
                    val curSettings = _settings.value
                    if (curSettings.implicitThinkModels[thinkKey] != true) {
                        val updatedMap = curSettings.implicitThinkModels + (thinkKey to true)
                        persistSettings(curSettings.copy(implicitThinkModels = updatedMap))
                    }
                }
                synchronized(bufLock) {
                    if (split.reclaim && contentBuf.isNotEmpty()) {
                        if (showThinking) thinkingBuf.append(contentBuf)
                        contentBuf.setLength(0)
                    }
                    if (split.think.isNotEmpty() && showThinking) {
                        thinkingBuf.append(split.think)
                    }
                    if (split.closed) {
                        thinkingComplete = true
                    }
                    if (split.text.isNotEmpty()) {
                        if (thinkingBuf.isNotEmpty() && !thinkingComplete) {
                            thinkingComplete = true
                        }
                        if (contentBuf.isEmpty()) {
                            contentBuf.append(split.text.trimStart())
                        } else {
                            contentBuf.append(split.text)
                        }
                    }
                }
                if (split.text.isNotEmpty() || split.think.isNotEmpty() || split.reclaim) {
                    pushAssistantUpdate()
                }
            }

            fun settleThinkSplitter(interrupted: Boolean) {
                if (thinkSettled) return
                thinkSettled = true
                val showThinking = _settings.value.thinking
                if (interrupted && thinkSplit.isInThought()) {
                    val rest = thinkSplit.buf
                    thinkSplit.buf = ""
                    if (rest.isNotEmpty() && showThinking) {
                        synchronized(bufLock) { thinkingBuf.append(rest) }
                    }
                    pushAssistantUpdate(force = true)
                    return
                }
                val tail = thinkSplit.flush()
                if (tail.unpresume) {
                    val curSettings = _settings.value
                    if (curSettings.implicitThinkModels.containsKey(thinkKey)) {
                        persistSettings(curSettings.copy(implicitThinkModels = curSettings.implicitThinkModels - thinkKey))
                    }
                    synchronized(bufLock) {
                        val restored = thinkingBuf.toString() + tail.text
                        thinkingBuf.setLength(0)
                        if (contentBuf.isEmpty()) {
                            contentBuf.append(restored.trimStart())
                        } else {
                            contentBuf.append(restored)
                        }
                    }
                } else {
                    synchronized(bufLock) {
                        if (tail.think.isNotEmpty() && showThinking) {
                            thinkingBuf.append(tail.think)
                        }
                        if (tail.text.isNotEmpty()) {
                            contentBuf.append(tail.text)
                        }
                    }
                }
                pushAssistantUpdate(force = true)
            }

            try {
                workerClient.streamChat(settings, reqObj).collect { event ->
                    val showThinking = _settings.value.thinking
                    if (!event.thinkingDelta.isNullOrEmpty()) {
                        markToken(visible = false)
                        if (showThinking) {
                            synchronized(bufLock) { thinkingBuf.append(event.thinkingDelta) }
                            pushAssistantUpdate()
                        }
                    }
                    if (event.thinkingDone) {
                        synchronized(bufLock) { thinkingComplete = true }
                    }
                    if (!event.delta.isNullOrEmpty()) {
                        markToken(visible = true)
                        applyVisibleDelta(event.delta)
                    }

                    event.toolStart?.let { ts ->
                        val slot = pendingTools.getOrPut(ts.slot) {
                            toolOrder += ts.slot
                            PendingTool()
                        }
                        if (ts.id.isNotEmpty()) slot.id = ts.id
                        if (ts.name.isNotEmpty()) slot.name = ts.name
                        setStatusLabel("Preparing ${slot.name.ifEmpty { "tool" }}\u2026")
                    }
                    event.toolArgs?.let { ta ->
                        pendingTools[ta.slot]?.args?.append(ta.delta)
                    }

                    event.usage?.let { u ->
                        turn.promptTokens = MetricsCalculator.keepCount(turn.promptTokens, u.promptTokens)
                        turn.completionTokens = MetricsCalculator.keepCount(turn.completionTokens, u.completionTokens)
                        turn.cachedTokens = MetricsCalculator.keepCount(turn.cachedTokens, u.cachedTokens)
                        turn.cacheWriteTokens = MetricsCalculator.keepCount(turn.cacheWriteTokens, u.cacheWriteTokens)
                        turn.reasoningTokens = MetricsCalculator.keepCount(turn.reasoningTokens, u.reasoningTokens)
                    }
                    event.serverTiming?.let { st ->
                        val existing = turn.server
                        if (existing == null) {
                            turn.server = ServerTimingData(
                                source = st.source,
                                promptTokens = st.promptTokens,
                                completionTokens = st.completionTokens,
                                promptMs = st.promptMs,
                                genMs = st.genMs,
                                queueMs = st.queueMs,
                            )
                        } else {
                            if (!st.source.isNullOrEmpty()) existing.source = st.source
                            existing.promptTokens = MetricsCalculator.keepCount(existing.promptTokens, st.promptTokens)
                            existing.completionTokens = MetricsCalculator.keepCount(existing.completionTokens, st.completionTokens)
                            existing.promptMs = MetricsCalculator.keepDouble(existing.promptMs, st.promptMs)
                            existing.genMs = MetricsCalculator.keepDouble(existing.genMs, st.genMs)
                            existing.queueMs = MetricsCalculator.keepDouble(existing.queueMs, st.queueMs)
                        }
                    }
                    event.stopReason?.let { lastStopReason = it }

                    event.search?.let { srch ->
                        val contentEmpty = synchronized(bufLock) {
                            currentSearch = srch
                            contentBuf.isEmpty()
                        }
                        if (contentEmpty) {
                            if (srch.sources.isNotEmpty()) {
                                val qPart = if (srch.query.isNotEmpty()) "\u201c${srch.query.take(60)}\u201d \u00b7 " else ""
                                val cachedNote = if (srch.cached) " \u00b7 cached" else ""
                                val sWord = if (srch.sources.size != 1) "s" else ""
                                setStatusLabel("$qPart${srch.sources.size} source$sWord$cachedNote")
                            } else if (!srch.error.isNullOrEmpty()) {
                                setStatusLabel(srch.error)
                            }
                        }
                        pushAssistantUpdate(force = true)
                    }

                    if (!event.error.isNullOrEmpty()) {
                        throw RuntimeException(event.error)
                    }
                }
            } catch (ce: CancellationException) {
                settleThinkSplitter(interrupted = true)
                throw ce
            } catch (e: Exception) {
                settleThinkSplitter(interrupted = false)
                throw e
            }

            settleThinkSplitter(interrupted = false)
            turn.endMs = nowMonoMs()

            return toolOrder.mapNotNull { slotIdx ->
                val t = pendingTools[slotIdx] ?: return@mapNotNull null
                if (t.name.isEmpty()) return@mapNotNull null
                val rawArgs = t.args.toString().ifBlank { "{}" }
                val parsedArgs = try {
                    (json.parseToJsonElement(rawArgs) as? JsonObject) ?: JsonObject(emptyMap())
                } catch (_: Exception) {
                    JsonObject(emptyMap())
                }
                ToolCallRecord(
                    id = t.id.ifBlank { "call_$slotIdx" },
                    name = t.name,
                    argsText = rawArgs,
                    args = parsedArgs,
                )
            }
        }

        try {
            val maxSteps = settings.agentMaxSteps.coerceIn(1, 25)
            var step = 0

            while (true) {
                val turnTextStart = synchronized(bufLock) { contentBuf.length }
                val calls = runOneTurn(buildRequestObject())
                if (calls.isEmpty()) break

                val turnText = synchronized(bufLock) { contentBuf.substring(turnTextStart) }
                val capped = step >= maxSteps
                val results = mutableListOf<ToolResultRecord>()

                if (capped) {
                    for (c in calls) {
                        results += ToolResultRecord(
                            id = c.id,
                            name = c.name,
                            content = "Error: maximum agent steps ($maxSteps) reached. Answer with what you have.",
                        )
                    }
                } else {
                    for (c in calls) {
                        setStatusLabel("Running ${c.name}\u2026")
                        val toolStart = nowMonoMs()
                        val sb = ensureSandbox(chatId, settings)
                        val out = workerClient.executeAgentTool(settings, sb, c)
                        totalToolMs += nowMonoMs() - toolStart
                        totalToolCalls++
                        results += ToolResultRecord(id = c.id, name = c.name, content = out)
                    }
                }

                val toolStep = ToolStep(text = turnText, calls = calls, results = results)
                synchronized(bufLock) {
                    currentSteps = (currentSteps ?: emptyList()) + toolStep
                    contentBuf.setLength(turnTextStart)
                }
                pushAssistantUpdate(force = true, persist = !isIncognitoChat)

                currentMessages += stepToApiMessages(toolStep)
                if (capped) includeTools = false
                step++
            }

            cancelTrailingPush()
            val baseSnapshot = snapshotAssistant()
            val finalMetrics = MetricsCalculator.finalizeMetrics(
                runStartMs = runStartMs,
                nowMs = nowMonoMs(),
                turnRecords = turnRecords,
                requestMessages = currentMessages,
                assistantMsg = baseSnapshot,
                contextWindow = settings.contextWindow(),
                toolMs = totalToolMs,
                toolCalls = totalToolCalls,
                stopReason = lastStopReason,
                partial = false,
            )
            val finalMsg = baseSnapshot.copy(
                thinkingComplete = true,
                content = if (baseSnapshot.content.isEmpty() && baseSnapshot.steps.isNullOrEmpty()) {
                    "(No response received)"
                } else baseSnapshot.content,
                metrics = finalMetrics,
                inTokens = finalMetrics.inputTokens,
                outTokens = finalMetrics.outputTokens,
            )
            finalizeChatMetricsAndPersist(chatId, isIncognitoChat, assistantIndex, finalMsg, finalMetrics)
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                cancelTrailingPush()
                val baseSnapshot = snapshotAssistant()
                val keepOpen = baseSnapshot.thinking.isNotEmpty() && !baseSnapshot.thinkingComplete
                val partialContent = baseSnapshot.content.ifEmpty { "*(Generation stopped)*" }
                val partialMetrics = MetricsCalculator.finalizeMetrics(
                    runStartMs = runStartMs,
                    nowMs = nowMonoMs(),
                    turnRecords = turnRecords,
                    requestMessages = currentMessages,
                    assistantMsg = baseSnapshot.copy(content = partialContent),
                    contextWindow = settings.contextWindow(),
                    toolMs = totalToolMs,
                    toolCalls = totalToolCalls,
                    stopReason = lastStopReason,
                    partial = true,
                )
                val finalMsg = baseSnapshot.copy(
                    content = partialContent,
                    thinkingComplete = !keepOpen,
                    metrics = partialMetrics,
                    inTokens = partialMetrics.inputTokens,
                    outTokens = partialMetrics.outputTokens,
                )
                finalizeChatMetricsAndPersist(chatId, isIncognitoChat, assistantIndex, finalMsg, partialMetrics)
            }
        } catch (e: Exception) {
            cancelTrailingPush()
            val baseSnapshot = snapshotAssistant()
            val shown = WorkerStreamParser.friendlyErrorText(e.message)
            val errContent = baseSnapshot.content.ifEmpty { "Error: $shown" }
            val partialMetrics = MetricsCalculator.finalizeMetrics(
                runStartMs = runStartMs,
                nowMs = nowMonoMs(),
                turnRecords = turnRecords,
                requestMessages = currentMessages,
                assistantMsg = baseSnapshot.copy(content = errContent),
                contextWindow = settings.contextWindow(),
                toolMs = totalToolMs,
                toolCalls = totalToolCalls,
                stopReason = lastStopReason,
                partial = true,
            )
            val finalMsg = baseSnapshot.copy(
                content = errContent,
                thinkingComplete = true,
                metrics = partialMetrics,
                inTokens = partialMetrics.inputTokens,
                outTokens = partialMetrics.outputTokens,
            )
            finalizeChatMetricsAndPersist(chatId, isIncognitoChat, assistantIndex, finalMsg, partialMetrics)
            if (currentActiveChat()?.id == chatId) {
                showToast(shown.ifBlank { "Failed to reach endpoint" })
            }
        } finally {
            withContext(NonCancellable) {
                cancelTrailingPush()
                activeStreamCheckpoints.remove(chatId)
                streamJobs.remove(chatId)
                killSandboxSuspend(chatId)
                _streamingChatIds.update { it - chatId }
                _streamingMessages.update { it - chatId }
                _liveStatusLabels.update { it - chatId }
                refreshSidebarState()
                refreshActiveChatState()
            }
        }
    }

    fun stopGeneration() {
        val id = currentActiveChat()?.id ?: return
        streamJobs[id]?.cancel()
    }

    /**
     * Checkpoints any in-flight non-incognito streamed responses to Room when
     * the activity pauses/stops, without interrupting active streaming or
     * writing on every streamed token.
     */
    fun persistActiveStreams() {
        if (activeStreamCheckpoints.isEmpty()) return
        val snapshots = activeStreamCheckpoints.entries.mapNotNull { (chatId, provider) ->
            val chat = getLoadedChat(chatId) ?: return@mapNotNull null
            if (chat.incognito) return@mapNotNull null
            val (msgIdx, msg) = provider()
            if (msgIdx !in chat.messages.indices) return@mapNotNull null
            val nextMsgs = chat.messages.toMutableList()
            nextMsgs[msgIdx] = msg
            chat.copy(messages = nextMsgs)
        }
        if (snapshots.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO + NonCancellable) {
            chatRepo.saveChats(snapshots)
        }
    }

    // ---- Sandbox Lifecycle ----

    private suspend fun ensureSandbox(chatId: String, settings: OmniSettings): SandboxSession {
        sandboxes[chatId]?.let { return it }
        val created = workerClient.sandboxCreate(settings)
        sandboxes[chatId] = created
        startKeepalive(chatId, settings)
        return created
    }

    private fun startKeepalive(chatId: String, settings: OmniSettings) {
        keepaliveJobs.remove(chatId)?.cancel()
        val intervalMs = maxOf(30_000L, (settings.agentSandboxTimeout * 1000L) / 3L)
        keepaliveJobs[chatId] = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(intervalMs)
                val sb = sandboxes[chatId] ?: break
                workerClient.sandboxKeepalive(_settings.value, sb)
            }
        }
    }

    private suspend fun killSandboxSuspend(chatId: String) {
        keepaliveJobs.remove(chatId)?.cancel()
        val sb = sandboxes.remove(chatId) ?: return
        workerClient.sandboxKill(_settings.value, sb)
    }

    private fun killSandboxAsync(chatId: String) {
        keepaliveJobs.remove(chatId)?.cancel()
        val sb = sandboxes.remove(chatId) ?: return
        val curSettings = _settings.value
        viewModelScope.launch(Dispatchers.IO + NonCancellable) {
            workerClient.sandboxKill(curSettings, sb)
        }
    }

    // ---- Backup Import / Export ----

    suspend fun buildChatsExportJsonAsync(): Pair<String, Int> = withContext(Dispatchers.IO) {
        val persistedFromDb = chatRepo.loadAllChats()
        val merged = LinkedHashMap<String, Chat>(persistedFromDb.size + 4)
        for (c in persistedFromDb) merged[c.id] = c
        for (c in snapshotLoadedChats()) {
            if (!c.incognito) merged[c.id] = c
        }
        for ((chatId, provider) in activeStreamCheckpoints) {
            val base = merged[chatId] ?: continue
            val (idx, msg) = provider()
            if (idx in base.messages.indices) {
                val nextMsgs = base.messages.toMutableList()
                nextMsgs[idx] = msg
                merged[chatId] = base.copy(messages = nextMsgs)
            }
        }
        val persisted = merged.values.filter { !it.incognito }.sortedWith(ChatComparator)
        val activeId = _activeChatId.value
        withContext(Dispatchers.Default) {
            val jsonStr = BackupManager.exportChatsJson(persisted, activeId)
            jsonStr to persisted.size
        }
    }

    fun importChatsFromJson(raw: String) {
        viewModelScope.launch(Dispatchers.Default) {
            val existingIds = _chatSummaries.value.mapTo(HashSet()) { it.id }
            when (val result = BackupManager.importChatsJson(raw, existingIds)) {
                is ChatImportResult.Error -> showToast(result.message)
                is ChatImportResult.Success -> {
                    if (result.newChats.isEmpty()) {
                        showToast("No new chats to import (all already exist)")
                        return@launch
                    }
                    chatRepo.saveChats(result.newChats)
                    val newSummaries = result.newChats.map { it.toSummary() }
                    val mergedSummaries = (newSummaries + _chatSummaries.value).sortedWith(ChatSummaryComparator)
                    _chatSummaries.value = mergedSummaries

                    val nextActive = _activeChatId.value ?: mergedSummaries.firstOrNull()?.id
                    val needActive = nextActive != null && getLoadedChat(nextActive) == null
                    if (needActive) {
                        result.newChats.firstOrNull { it.id == nextActive }?.let { putLoadedChat(it) }
                    }
                    _activeChatId.value = nextActive
                    if (nextActive != null && !_incognito.value) {
                        settingsStore.saveActiveChatId(nextActive)
                    }
                    refreshSidebarState()
                    refreshActiveChatState()

                    val n = result.newChats.size
                    showToast("Imported $n chat${if (n != 1) "s" else ""}", isInfo = true)
                }
            }
        }
    }

    fun buildSettingsExportJson(settingsToExport: OmniSettings = _settings.value): String {
        val norm = settingsToExport.normalized()
        persistSettings(norm)
        return BackupManager.exportSettingsJson(norm)
    }

    suspend fun buildSettingsExportJsonAsync(settingsToExport: OmniSettings = _settings.value): String =
        withContext(Dispatchers.Default) { buildSettingsExportJson(settingsToExport) }

    fun prepareSettingsImport(raw: String) {
        viewModelScope.launch(Dispatchers.Default) {
            when (val result = BackupManager.importSettingsJson(raw)) {
                is SettingsImportResult.Error -> showToast(result.message)
                is SettingsImportResult.Success -> {
                    _overlayState.update { it.copy(pendingSettingsImport = result.settings) }
                }
            }
        }
    }

    fun confirmSettingsImport() {
        val incoming = _overlayState.value.pendingSettingsImport ?: return
        persistSettings(incoming)
        _overlayState.update { it.copy(pendingSettingsImport = null) }
        showToast("Settings imported", isInfo = true)
    }

    fun cancelSettingsImport() {
        _overlayState.update { it.copy(pendingSettingsImport = null) }
    }

    // ---- Internal State Helpers ----

    private fun getLoadedChat(id: String): Chat? = synchronized(loadedChatsLock) { loadedChats[id] }

    private fun putLoadedChat(chat: Chat) = synchronized(loadedChatsLock) {
        loadedChats[chat.id] = chat
        if (loadedChats.size > MAX_CACHED_CHATS) {
            val activeId = _activeChatId.value
            val streaming = _streamingChatIds.value
            val it = loadedChats.entries.iterator()
            while (loadedChats.size > MAX_CACHED_CHATS && it.hasNext()) {
                val entry = it.next()
                if (entry.key != activeId && entry.key != chat.id && entry.key !in streaming) {
                    it.remove()
                }
            }
        }
    }

    private fun removeLoadedChat(id: String) = synchronized(loadedChatsLock) {
        loadedChats.remove(id)
    }

    private fun snapshotLoadedChats(): List<Chat> = synchronized(loadedChatsLock) {
        loadedChats.values.toList()
    }

    private fun currentActiveChat(): Chat? =
        if (_incognito.value) _incognitoChat.value
        else _activeChatId.value?.let { getLoadedChat(it) }

    private fun refreshActiveChatState() {
        val chat = currentActiveChat()
        val streaming = chat != null && chat.id in _streamingChatIds.value
        _activeChatState.value = if (chat == null) {
            ActiveChatUiState()
        } else {
            ActiveChatUiState(
                chatId = chat.id,
                messages = chat.messages,
                branches = chat.branches,
                branchActive = chat.branchActive,
                agentMode = chat.agentMode,
                isStreaming = streaming,
                displayMetrics = MetricsCalculator.chatDisplayMetrics(chat),
                chatTokenTotals = MetricsCalculator.chatTokenTotals(chat),
            )
        }
    }

    private fun refreshSidebarState() {
        val q = _sidebarSearchQuery.value
        val incognito = _incognito.value
        val activeId = _activeChatId.value
        val incTitle = _incognitoChat.value?.title
        val streaming = _streamingChatIds.value
        if (q.isNotBlank() && !incognito) {
            val summaryMap = _chatSummaries.value.associateBy { it.id }
            _sidebarState.update { current ->
                val syncedItems = current.items.mapNotNull { item ->
                    val s = summaryMap[item.id] ?: return@mapNotNull null
                    item.copy(title = s.title, isPinned = s.pinnedAt != null)
                }
                current.copy(
                    items = syncedItems,
                    activeChatId = activeId,
                    incognito = false,
                    incognitoTitle = incTitle,
                    streamingChatIds = streaming,
                    searchQuery = q,
                )
            }
            return
        }
        val items = _chatSummaries.value.map { s ->
            SidebarChatItem(
                id = s.id,
                title = s.title,
                isPinned = s.pinnedAt != null,
                snippet = null,
            )
        }
        _sidebarState.value = SidebarUiState(
            items = items,
            activeChatId = activeId,
            incognito = incognito,
            incognitoTitle = incTitle,
            streamingChatIds = streaming,
            searchQuery = q,
        )
    }

    private fun upsertSummary(summary: ChatSummary, resort: Boolean) {
        _chatSummaries.update { list ->
            val exists = list.any { it.id == summary.id }
            val next = if (exists) {
                list.map { if (it.id == summary.id) summary else it }
            } else {
                listOf(summary) + list
            }
            if (resort) next.sortedWith(ChatSummaryComparator) else next
        }
        refreshSidebarState()
    }

    private fun persistSettings(next: OmniSettings) {
        _settings.value = next
        viewModelScope.launch { settingsStore.saveSettings(next) }
    }

    private fun persistActiveChatId(id: String?) {
        viewModelScope.launch { settingsStore.saveActiveChatId(id) }
    }

    private fun replaceChatInState(
        chat: Chat,
        persist: Boolean,
        updateSummary: Boolean = true,
        resort: Boolean = false,
    ) {
        if (chat.incognito) {
            _incognitoChat.value = chat
            if (updateSummary) refreshSidebarState()
            refreshActiveChatState()
        } else {
            putLoadedChat(chat)
            if (updateSummary) {
                upsertSummary(chat.toSummary(), resort = resort)
            }
            if (!_incognito.value && _activeChatId.value == chat.id) {
                refreshActiveChatState()
            }
            if (persist) {
                viewModelScope.launch { chatRepo.saveChat(chat) }
            }
        }
    }

    private fun commitAssistantToChat(
        chatId: String,
        isIncognitoChat: Boolean,
        msgIdx: Int,
        msg: ChatMessage,
        persist: Boolean,
    ) {
        if (isIncognitoChat) {
            val c = _incognitoChat.value
            if (c == null || c.id != chatId || msgIdx !in c.messages.indices) return
            val nextMsgs = c.messages.toMutableList()
            nextMsgs[msgIdx] = msg
            _incognitoChat.value = c.copy(messages = nextMsgs)
            refreshActiveChatState()
        } else {
            val c = getLoadedChat(chatId)
            if (c == null || msgIdx !in c.messages.indices) return
            val nextMsgs = c.messages.toMutableList()
            nextMsgs[msgIdx] = msg
            val updated = c.copy(messages = nextMsgs)
            putLoadedChat(updated)
            if (!_incognito.value && _activeChatId.value == chatId) {
                refreshActiveChatState()
            }
            if (persist) {
                viewModelScope.launch { chatRepo.saveChat(updated) }
            }
        }
    }

    private fun finalizeChatMetricsAndPersist(
        chatId: String,
        isIncognitoChat: Boolean,
        msgIdx: Int,
        msg: ChatMessage,
        metrics: MessageMetrics,
    ) {
        if (isIncognitoChat) {
            val c = _incognitoChat.value
            if (c == null || c.id != chatId || msgIdx !in c.messages.indices) return
            val nextMsgs = c.messages.toMutableList()
            nextMsgs[msgIdx] = msg
            _incognitoChat.value = c.copy(messages = nextMsgs, metrics = metrics)
            refreshActiveChatState()
        } else {
            val c = getLoadedChat(chatId)
            if (c == null || msgIdx !in c.messages.indices) return
            val nextMsgs = c.messages.toMutableList()
            nextMsgs[msgIdx] = msg
            val updated = c.copy(messages = nextMsgs, metrics = metrics)
            putLoadedChat(updated)
            if (!_incognito.value && _activeChatId.value == chatId) {
                refreshActiveChatState()
            }
            viewModelScope.launch { chatRepo.saveChat(updated) }
        }
    }

    private fun findSearchSnippet(chat: Chat, q: String): String? {
        for (m in chat.messages) {
            val idx = m.content.indexOf(q, ignoreCase = true)
            if (idx != -1) {
                val start = (idx - 20).coerceAtLeast(0)
                val end = (idx + q.length + 30).coerceAtMost(m.content.length)
                val body = m.content.substring(start, end).replace(WHITESPACE_RE, " ")
                return (if (start > 0) "..." else "") + body + (if (end < m.content.length) "..." else "")
            }
        }
        return null
    }

    private fun nowMonoMs(): Double = System.nanoTime() / 1_000_000.0

    override fun onCleared() {
        super.onCleared()
        streamJobs.values.forEach { it.cancel() }
        streamJobs.clear()
        activeStreamCheckpoints.clear()
        keepaliveJobs.values.forEach { it.cancel() }
        keepaliveJobs.clear()
        sandboxes.clear()
        if (workerClientLazy.isInitialized()) {
            workerClientLazy.value.close()
        }
    }
}
