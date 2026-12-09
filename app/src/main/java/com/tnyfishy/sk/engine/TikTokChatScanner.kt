package com.tnyfishy.sk.engine

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.tnyfishy.sk.AppConstants
import com.tnyfishy.sk.data.StreakRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

data class ScannedChat(
    val username: String,
    val displayName: String,
    val isGroup: Boolean,
    val avatarUrl: String = "",
    val streakDays: Int = 0,
    val streakLitToday: Boolean = false
) {
    val stableKey: String
        get() = if (isGroup) "g:${displayName.trim().lowercase()}"
        else "u:${username.trim().removePrefix("@").trim().lowercase()}"
}

data class ChatScanState(
    val isScanning: Boolean = false,
    val statusText: String = "",
    val chats: List<ScannedChat> = emptyList(),
    val error: String? = null,
    val completed: Boolean = false
)

object TikTokChatScanner {
    private const val TAG = "TikTokChatScanner"
    private const val SCAN_TIMEOUT_MS = 240_000L
    private const val BATCH_FLUSH_MS = 85L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val sessionCounter = AtomicLong(0L)
    @Volatile
    private var activeSessionId: Long = 0L

    private var webView: WebView? = null
    private var scanInjected = false
    private var timeoutRunnable: Runnable? = null
    private var flushRunnable: Runnable? = null
    private var cachedScanScript: String? = null

    private val pendingBatchLock = Any()
    private val pendingBatch = LinkedHashMap<String, ScannedChat>()

    private val _scanState = MutableStateFlow(ChatScanState())
    val scanState: StateFlow<ChatScanState> = _scanState.asStateFlow()

    fun startScan(context: Context) {
        val appCtx = context.applicationContext
        val repo = StreakRepository.getInstance(appCtx)

        if (!NetworkConnectivity.hasWifiOrCellularInternet(appCtx)) {
            _scanState.update {
                ChatScanState(
                    isScanning = false,
                    error = "Không có kết nối mạng Wi-Fi hoặc dữ liệu di động.",
                    completed = true
                )
            }
            return
        }

        val mySessionId = sessionCounter.incrementAndGet()
        activeSessionId = mySessionId

        mainHandler.post {
            if (activeSessionId != mySessionId) return@post
            cleanupInternal()
            scanInjected = false
            _scanState.update {
                ChatScanState(
                    isScanning = true,
                    statusText = "Đang kết nối hộp thư TikTok...",
                    chats = emptyList(),
                    error = null,
                    completed = false
                )
            }

            try {
                val script = loadScanScript(appCtx)
                val ua = repo.getLoginUserAgent()
                val density = appCtx.resources.displayMetrics.density

                val wv = WebView(appCtx)
                webView = wv
                TikTokWebViewHelper.configureForHeadlessAutomation(wv, ua, density)
                wv.addJavascriptInterface(ScannerJsInterface(mySessionId, repo), "ScannerApp")
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        if (activeSessionId != mySessionId) return
                        view?.evaluateJavascript(TikTokWebViewHelper.EARLY_NET_HOOK_JS, null)
                    }

                    override fun onPageCommitVisible(view: WebView?, url: String?) {
                        super.onPageCommitVisible(view, url)
                        if (activeSessionId != mySessionId) return
                        view?.evaluateJavascript(TikTokWebViewHelper.EARLY_NET_HOOK_JS, null)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        if (activeSessionId != mySessionId) return
                        val currentUrl = url.orEmpty()
                        when {
                            currentUrl.contains("tiktok.com/messages") -> {
                                if (scanInjected) return
                                scanInjected = true
                                _scanState.update { it.copy(statusText = "Đang quét toàn bộ đoạn chat...") }
                                val payload = "window.__skScanSessionId = $mySessionId;\n${TikTokWebViewHelper.EARLY_NET_HOOK_JS}\n$script"
                                mainHandler.postDelayed({
                                    if (activeSessionId == mySessionId) {
                                        webView?.evaluateJavascript(payload, null)
                                    }
                                }, 180)
                            }
                            currentUrl.contains("/login") -> {
                                repo.setSessionValid(false)
                                finishWithError(mySessionId, repo, "Phiên TikTok đã hết hạn. Vui lòng đăng nhập lại.")
                            }
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        super.onReceivedError(view, request, error)
                        if (activeSessionId != mySessionId) return
                        if (request?.isForMainFrame == true) {
                            val desc = error?.description?.toString().orEmpty()
                            finishWithError(
                                mySessionId,
                                repo,
                                if (desc.isNotBlank()) "Lỗi tải hộp thư TikTok: $desc"
                                else "Không thể kết nối tới hộp thư TikTok."
                            )
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        super.onReceivedHttpError(view, request, errorResponse)
                        if (activeSessionId != mySessionId) return
                        val status = errorResponse?.statusCode ?: return
                        if (request?.isForMainFrame == true && status >= 400) {
                            finishWithError(mySessionId, repo, "TikTok trả về lỗi HTTP $status khi tải hộp thư.")
                        }
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?
                    ): Boolean {
                        if (activeSessionId == mySessionId) {
                            Log.e(TAG, "Scanner WebView renderer gone (didCrash=${detail?.didCrash()})")
                            finishWithError(mySessionId, repo, "Trình quét vừa khởi động lại. Vui lòng bấm Quét lại.")
                        }
                        return true
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        return TikTokWebViewHelper.shouldInterceptHeadlessRequest(request)
                            ?: super.shouldInterceptRequest(view, request)
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val scheme = request?.url?.scheme.orEmpty().lowercase()
                        return scheme != "http" && scheme != "https"
                    }
                }

                wv.loadUrl(AppConstants.MESSAGES_URL)

                val timeout = Runnable {
                    if (activeSessionId == mySessionId && _scanState.value.isScanning) {
                        flushPendingBatch(mySessionId, repo)
                        val count = _scanState.value.chats.size
                        cleanupInternal()
                        _scanState.update {
                            it.copy(
                                isScanning = false,
                                completed = true,
                                statusText = if (count > 0) "Đã quét được $count cuộc trò chuyện" else "",
                                error = if (count == 0) "Hết thời gian chờ khi tải hộp thư TikTok." else null
                            )
                        }
                    }
                }
                timeoutRunnable = timeout
                mainHandler.postDelayed(timeout, SCAN_TIMEOUT_MS)
            } catch (ex: Exception) {
                finishWithError(mySessionId, repo, "Không thể khởi tạo trình quét: ${ex.message}")
            }
        }
    }

    fun cancelScan() {
        val nextId = sessionCounter.incrementAndGet()
        activeSessionId = nextId
        mainHandler.post {
            cleanupInternal()
            _scanState.update {
                it.copy(
                    isScanning = false,
                    completed = true
                )
            }
        }
    }

    fun resetState() {
        val nextId = sessionCounter.incrementAndGet()
        activeSessionId = nextId
        mainHandler.post {
            cleanupInternal()
            _scanState.update { ChatScanState() }
        }
    }

    private fun finishWithError(sessionId: Long, repo: StreakRepository, msg: String) {
        if (activeSessionId != sessionId) return
        flushPendingBatch(sessionId, repo)
        cleanupInternal()
        _scanState.update {
            it.copy(
                isScanning = false,
                error = msg,
                completed = true
            )
        }
    }

    private fun scheduleBatchFlush(sessionId: Long, repo: StreakRepository) {
        if (flushRunnable != null) return
        val r = Runnable {
            flushRunnable = null
            flushPendingBatch(sessionId, repo)
        }
        flushRunnable = r
        mainHandler.postDelayed(r, BATCH_FLUSH_MS)
    }

    private fun flushPendingBatch(sessionId: Long, repo: StreakRepository) {
        flushRunnable?.let { mainHandler.removeCallbacks(it) }
        flushRunnable = null
        if (activeSessionId != sessionId) {
            synchronized(pendingBatchLock) { pendingBatch.clear() }
            return
        }

        val drained: List<ScannedChat> = synchronized(pendingBatchLock) {
            if (pendingBatch.isEmpty()) return
            val list = pendingBatch.values.toList()
            pendingBatch.clear()
            list
        }

        repo.syncMetadataBatchFromScan(drained)

        _scanState.update { cur ->
            if (activeSessionId != sessionId) return@update cur
            val merged = mergeChats(cur.chats, drained)
            if (merged === cur.chats) cur else cur.copy(chats = merged)
        }
    }

    internal fun mergeChatRecord(prev: ScannedChat, entry: ScannedChat): ScannedChat {
        val nextDisp = if (
            !entry.isGroup &&
            entry.displayName.isNotBlank() &&
            (prev.displayName.isBlank() || prev.displayName.equals(prev.username, ignoreCase = true)) &&
            !entry.displayName.equals(prev.username, ignoreCase = true)
        ) {
            entry.displayName
        } else {
            prev.displayName
        }
        val nextAvatar = prev.avatarUrl.ifBlank { entry.avatarUrl }
        val nextDays = maxOf(prev.streakDays, entry.streakDays)
        val nextLit = prev.streakLitToday || entry.streakLitToday

        return if (
            nextDisp != prev.displayName ||
            nextAvatar != prev.avatarUrl ||
            nextDays != prev.streakDays ||
            nextLit != prev.streakLitToday
        ) {
            prev.copy(
                displayName = nextDisp,
                avatarUrl = nextAvatar,
                streakDays = nextDays,
                streakLitToday = nextLit
            )
        } else {
            prev
        }
    }

    internal fun mergeChats(existing: List<ScannedChat>, incoming: List<ScannedChat>): List<ScannedChat> {
        if (incoming.isEmpty()) return existing
        val result = existing.toMutableList()
        val indexByKey = HashMap<String, Int>(result.size * 2 + incoming.size)
        result.forEachIndexed { idx, c -> indexByKey[c.stableKey] = idx }
        var changed = false

        for (entry in incoming) {
            val idx = indexByKey[entry.stableKey]
            if (idx == null) {
                indexByKey[entry.stableKey] = result.size
                result.add(entry)
                changed = true
            } else {
                val prev = result[idx]
                val merged = mergeChatRecord(prev, entry)
                if (merged !== prev) {
                    result[idx] = merged
                    changed = true
                }
            }
        }
        return if (changed) result else existing
    }

    private fun cleanupInternal() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
        flushRunnable?.let { mainHandler.removeCallbacks(it) }
        flushRunnable = null
        synchronized(pendingBatchLock) { pendingBatch.clear() }
        webView?.let { wv ->
            runCatching { wv.evaluateJavascript("window.__skScanSessionId = -1;", null) }
            TikTokWebViewHelper.tearDown(wv)
        }
        webView = null
        scanInjected = false
    }

    private fun loadScanScript(context: Context): String {
        cachedScanScript?.let { return it }
        val raw = context.assets.open("scan_chats.js").bufferedReader().use { it.readText() }
        cachedScanScript = raw
        return raw
    }

    class ScannerJsInterface(
        private val sessionId: Long,
        private val repo: StreakRepository
    ) {
        @JavascriptInterface
        fun onAccountProfile(nickname: String, avatarUrl: String) {
            if (activeSessionId != sessionId) return
            mainHandler.post {
                if (activeSessionId != sessionId) return@post
                repo.setTikTokAccountProfile(
                    nickname = nickname.trim().ifBlank { null },
                    avatarUrl = avatarUrl.trim().ifBlank { null }
                )
            }
        }

        @JavascriptInterface
        fun onProgress(count: Int, status: String) {
            if (activeSessionId != sessionId) return
            mainHandler.post {
                if (activeSessionId != sessionId) return@post
                _scanState.update { cur ->
                    if (!cur.isScanning) cur else cur.copy(statusText = status)
                }
            }
        }

        @JavascriptInterface
        fun onChatFound(
            username: String,
            displayName: String,
            isGroup: Boolean,
            avatarUrl: String,
            streakDays: Int,
            streakLitToday: Boolean
        ) {
            if (activeSessionId != sessionId) return
            val cleanUser = username.trim().removePrefix("@")
            val cleanDisp = displayName.trim().ifBlank { cleanUser }
            if (isGroup && cleanDisp.isBlank()) return
            if (!isGroup && cleanUser.isBlank()) return

            val entry = ScannedChat(
                username = cleanUser,
                displayName = cleanDisp,
                isGroup = isGroup,
                avatarUrl = avatarUrl.trim(),
                streakDays = streakDays.coerceAtLeast(0),
                streakLitToday = streakLitToday
            )

            val shouldFlushImmediately: Boolean
            synchronized(pendingBatchLock) {
                val prev = pendingBatch[entry.stableKey]
                pendingBatch[entry.stableKey] = if (prev == null) entry else mergeChatRecord(prev, entry)
                shouldFlushImmediately = _scanState.value.chats.isEmpty() || pendingBatch.size >= 12
            }

            mainHandler.post {
                if (activeSessionId != sessionId || !_scanState.value.isScanning) return@post
                if (shouldFlushImmediately) {
                    flushPendingBatch(sessionId, repo)
                } else {
                    scheduleBatchFlush(sessionId, repo)
                }
            }
        }

        @JavascriptInterface
        fun onScanComplete(total: Int, error: String) {
            if (activeSessionId != sessionId) return
            mainHandler.post {
                if (activeSessionId != sessionId) return@post
                flushPendingBatch(sessionId, repo)
                cleanupInternal()
                _scanState.update { cur ->
                    cur.copy(
                        isScanning = false,
                        completed = true,
                        statusText = "Hoàn tất (${cur.chats.size} cuộc trò chuyện)",
                        error = error.takeIf { it.isNotBlank() && cur.chats.isEmpty() }
                    )
                }
            }
        }

        @JavascriptInterface
        fun log(message: String) {
            Log.d(TAG, message)
        }
    }
}
