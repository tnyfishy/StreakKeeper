package com.tnyfishy.sk.data

import android.content.Context
import android.content.SharedPreferences
import com.tnyfishy.sk.AppConstants
import com.tnyfishy.sk.engine.ScannedChat
import com.tnyfishy.sk.engine.TikTokAccountFetcher
import com.tnyfishy.sk.engine.TikTokWebViewHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class StreakRepository internal constructor(
    private val prefs: SharedPreferences,
    private val asyncPersist: Boolean = true,
    private val storageDir: File? = null
) {

    private sealed interface PendingHistoryWrite {
        data class Save(val snapshot: List<StreakRunResult>) : PendingHistoryWrite
        data object Clear : PendingHistoryWrite
    }

    private constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        asyncPersist = true,
        storageDir = File(context.applicationContext.filesDir, STORAGE_SUBDIR)
    )

    private val friendsFile: File? = storageDir?.let { File(it, FRIENDS_FILE_NAME) }
    private val historyFile: File? = storageDir?.let { File(it, HISTORY_FILE_NAME) }

    private val lock = Any()
    private val persistExecutor = if (asyncPersist) {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "StreakRepoPersist").apply { isDaemon = true }
        }
    } else null
    private val pendingFriendsWrite = AtomicReference<List<FriendConfig>?>(null)
    private val pendingHistoryWrite = AtomicReference<PendingHistoryWrite?>(null)
    private val drainScheduled = AtomicBoolean(false)

    private var cachedFriends: List<FriendConfig>
    private var cachedHistory: List<StreakRunResult>

    private val _state: MutableStateFlow<AppSettingsSnapshot>
    val state: StateFlow<AppSettingsSnapshot>

    private val _liveRun = MutableStateFlow(LiveRunStatus())
    val liveRun: StateFlow<LiveRunStatus> = _liveRun.asStateFlow()

    init {
        // One-time upgrade of legacy English default message to 3 flames
        val current = prefs.getString(KEY_MESSAGE_TEXT, null)
        if (current == AppConstants.LEGACY_DEFAULT_MESSAGE) {
            prefs.edit().putString(KEY_MESSAGE_TEXT, AppConstants.DEFAULT_MESSAGE).apply()
        }

        cachedFriends = readFriendsFromDiskLocked()
        cachedHistory = readHistoryFromDiskLocked()
        _state = MutableStateFlow(buildInitialSnapshotLocked())
        state = _state.asStateFlow()
    }

    private fun buildInitialSnapshotLocked(): AppSettingsSnapshot {
        val storedMsg = prefs.getString(KEY_MESSAGE_TEXT, null)
        val (resolved, custom, tiktok) = resolveDisplayNamePartsLocked()
        return AppSettingsSnapshot(
            friends = cachedFriends,
            runHistory = cachedHistory,
            // Preserve intentional empty string while editing; default to 3 flames only when never set
            messageText = storedMsg ?: AppConstants.DEFAULT_MESSAGE,
            randomizeMessages = prefs.getBoolean(KEY_RANDOMIZE_MESSAGES, false),
            isScheduled = prefs.getBoolean(KEY_IS_SCHEDULED, false),
            useFixedTime = prefs.getBoolean(KEY_USE_FIXED_TIME, false),
            fixedTimeHour = prefs.getInt(KEY_FIXED_HOUR, 9).coerceIn(0, 23),
            fixedTimeMinute = prefs.getInt(KEY_FIXED_MINUTE, 0).coerceIn(0, 59),
            intervalHours = prefs.getInt(KEY_INTERVAL_HOURS, AppConstants.DEFAULT_INTERVAL_HOURS)
                .coerceIn(1, 23),
            skipUnreachableUsers = prefs.getBoolean(KEY_SKIP_UNREACHABLE, true),
            skipIfStreakLitToday = prefs.getBoolean(KEY_SKIP_STREAK_LIT_TODAY, true),
            chatPriority = ChatPriority.fromKey(prefs.getString(KEY_CHAT_PRIORITY, null)),
            sendOnBatteryLow = prefs.getBoolean(KEY_SEND_ON_BATTERY_LOW, true),
            lastRunMillis = prefs.getLong(KEY_LAST_RUN, 0L).takeIf { it > 0L },
            isSessionValid = prefs.getBoolean(KEY_SESSION_VALID, false),
            sessionLastCheckMillis = prefs.getLong(KEY_SESSION_LAST_CHECK, 0L).takeIf { it > 0L },
            displayName = resolved,
            customDisplayName = custom,
            tikTokNickname = tiktok,
            userAvatarUrl = prefs.getString(KEY_TIKTOK_AVATAR_URL, null).orEmpty(),
            todayRetryCount = getTodayRetryCountLocked(),
            lastRunFailed = prefs.getBoolean(KEY_LAST_RUN_FAILED, false),
            lastRunFailureReason = prefs.getString(KEY_LAST_RUN_FAILURE_REASON, null)
                ?.takeIf { it.isNotBlank() },
            useDynamicColor = prefs.getBoolean(KEY_USE_DYNAMIC_COLOR, true)
        )
    }

    private fun schedulePersistDrain() {
        val executor = persistExecutor
        if (executor == null) {
            drainPendingWrites(forceCommit = false)
            return
        }
        if (drainScheduled.compareAndSet(false, true)) {
            executor.execute {
                drainPendingWrites(forceCommit = false)
            }
        }
    }

    private fun drainPendingWrites(forceCommit: Boolean): Boolean {
        var lastResult = true
        while (true) {
            // Reset scheduled flag BEFORE draining so any concurrent enqueue after this point schedules a fresh drain
            drainScheduled.set(false)
            val friends = pendingFriendsWrite.getAndSet(null)
            val historyOp = pendingHistoryWrite.getAndSet(null)

            if (friends != null || historyOp != null) {
                val fFile = friendsFile
                val hFile = historyFile
                if (fFile != null && hFile != null) {
                    if (friends != null) {
                        val wrote = writeAtomicFile(fFile, serializeFriends(friends).toString(), sync = forceCommit)
                        if (!wrote) lastResult = false
                    }
                    when (historyOp) {
                        is PendingHistoryWrite.Save -> {
                            val wrote = writeAtomicFile(hFile, serializeHistory(historyOp.snapshot).toString(), sync = forceCommit)
                            if (!wrote) lastResult = false
                        }
                        PendingHistoryWrite.Clear -> {
                            runCatching { if (hFile.exists()) hFile.delete() }
                            prefs.edit().remove(KEY_RUN_HISTORY).apply()
                        }
                        null -> Unit
                    }
                    if (forceCommit) {
                        // Ensure any scalar SharedPreferences writes (KEY_LAST_RUN / KEY_RETRY_COUNT) also hit disk
                        if (!prefs.edit().commit()) lastResult = false
                    }
                } else {
                    val editor = prefs.edit()
                    if (friends != null) {
                        editor.putString(KEY_FRIENDS_LIST, serializeFriends(friends).toString())
                    }
                    when (historyOp) {
                        is PendingHistoryWrite.Save ->
                            editor.putString(KEY_RUN_HISTORY, serializeHistory(historyOp.snapshot).toString())
                        PendingHistoryWrite.Clear ->
                            editor.remove(KEY_RUN_HISTORY)
                        null -> Unit
                    }
                    if (forceCommit) {
                        lastResult = editor.commit()
                    } else {
                        editor.apply()
                    }
                }
            } else if (forceCommit) {
                // Ensure any prior apply() writes (e.g. KEY_LAST_RUN / KEY_RETRY_COUNT / earlier drain) hit disk
                lastResult = prefs.edit().commit()
            }

            // Re-check once in case a new snapshot arrived between getAndSet and loop exit
            if (pendingFriendsWrite.get() == null && pendingHistoryWrite.get() == null) {
                return lastResult
            }
            if (!forceCommit && !drainScheduled.compareAndSet(false, true)) {
                return lastResult
            }
        }
    }

    private fun persistFriendsAsync(snapshot: List<FriendConfig>) {
        pendingFriendsWrite.set(snapshot)
        schedulePersistDrain()
    }

    private fun persistHistoryAsync(snapshot: List<StreakRunResult>) {
        pendingHistoryWrite.set(PendingHistoryWrite.Save(snapshot))
        schedulePersistDrain()
    }

    private fun commitFriendsLocked(next: List<FriendConfig>) {
        val immutable = next.toList()
        cachedFriends = immutable
        _state.update { it.copy(friends = immutable) }
        persistFriendsAsync(immutable)
    }

    private fun commitHistoryLocked(next: List<StreakRunResult>) {
        val immutable = next.toList()
        cachedHistory = immutable
        _state.update { it.copy(runHistory = immutable) }
        persistHistoryAsync(immutable)
    }

    /**
     * Waits for all queued async SharedPreferences writes on [persistExecutor] and commits them
     * synchronously to disk so final runHistory/friends writes survive immediate service teardown.
     */
    fun flushPendingWrites(timeoutMs: Long = 1500L): Boolean {
        val executor = persistExecutor
        if (executor == null) {
            return runCatching { drainPendingWrites(forceCommit = true) }.getOrDefault(false)
        }
        return try {
            val future = executor.submit<Boolean> {
                drainPendingWrites(forceCommit = true)
            }
            future.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            false
        }
    }

    // ── Live Service Status & Logs ───────────────────────────────────────────

    fun updateLiveStatus(
        isRunning: Boolean? = null,
        currentIndex: Int? = null,
        totalCount: Int? = null,
        statusMessage: String? = null
    ) {
        _liveRun.update { prev ->
            prev.copy(
                isRunning = isRunning ?: prev.isRunning,
                currentIndex = currentIndex ?: prev.currentIndex,
                totalCount = totalCount ?: prev.totalCount,
                statusMessage = statusMessage ?: prev.statusMessage
            )
        }
    }

    fun appendLiveLog(entry: String) {
        _liveRun.update { prev ->
            prev.copy(logs = (prev.logs + entry).takeLast(MAX_LIVE_LOGS))
        }
    }

    fun clearLiveLogs() {
        _liveRun.update { it.copy(logs = emptyList()) }
    }

    fun getLiveLogs(): List<String> = _liveRun.value.logs

    // ── Friends & Groups ─────────────────────────────────────────────────────

    fun getFriends(): List<FriendConfig> = synchronized(lock) { cachedFriends }

    fun getEnabledFriends(): List<FriendConfig> = getFriends().filter { it.isEnabled }

    fun saveFriends(friends: List<FriendConfig>) {
        synchronized(lock) {
            commitFriendsLocked(friends)
        }
    }

    fun addFriend(usernameRaw: String, displayNameRaw: String): Result<FriendConfig> {
        val username = usernameRaw.trim().removePrefix("@").trim()
        val displayName = displayNameRaw.trim()
        if (username.isBlank()) return Result.failure(IllegalArgumentException("Vui lòng nhập username TikTok"))

        synchronized(lock) {
            if (cachedFriends.any { !it.isGroup && it.username.equals(username, ignoreCase = true) }) {
                return Result.failure(IllegalArgumentException("@$username đã có trong danh sách"))
            }
            val item = FriendConfig(
                username = username,
                displayName = displayName,
                isEnabled = true,
                isGroup = false
            )
            commitFriendsLocked(cachedFriends + item)
            return Result.success(item)
        }
    }

    fun addGroup(groupNameRaw: String): Result<FriendConfig> {
        val name = groupNameRaw.trim()
        if (name.isBlank()) return Result.failure(IllegalArgumentException("Vui lòng nhập tên nhóm chat"))

        synchronized(lock) {
            if (cachedFriends.any { it.isGroup && it.displayName.equals(name, ignoreCase = true) }) {
                return Result.failure(IllegalArgumentException("Nhóm \"$name\" đã có trong danh sách"))
            }
            val item = FriendConfig(
                username = "",
                displayName = name,
                isEnabled = true,
                isGroup = true
            )
            commitFriendsLocked(cachedFriends + item)
            return Result.success(item)
        }
    }

    /**
     * Adds selected scanned chats AND merges avatarUrl/streakDays/streakLitToday for existing matches
     * without erasing valid existing streak data when a partial scan record lacks streak fields.
     */
    fun addScannedChats(chats: List<ScannedChat>): Int {
        if (chats.isEmpty()) return 0
        var added = 0
        val today = todayKey()
        synchronized(lock) {
            val current = cachedFriends.toMutableList()
            val indexByKey = HashMap<String, Int>(current.size * 2)
            current.forEachIndexed { idx, f ->
                indexByKey[friendLookupKey(f)] = idx
            }
            var changed = false

            for (chat in chats) {
                if (chat.isGroup) {
                    val name = chat.displayName.trim()
                    if (name.isBlank()) continue
                    val key = "g:${name.lowercase()}"
                    val idx = indexByKey[key]
                    if (idx != null) {
                        val existing = current[idx]
                        val nextLit = chat.streakLitToday || existing.isLitOn(today)
                        val updated = existing.copy(
                            avatarUrl = chat.avatarUrl.ifBlank { existing.avatarUrl },
                            streakDays = if (chat.streakDays > 0) chat.streakDays else existing.streakDays,
                            streakLitToday = nextLit,
                            streakLitDate = if (nextLit) today else ""
                        )
                        if (updated != existing) {
                            current[idx] = updated
                            changed = true
                        }
                    } else {
                        val entry = FriendConfig(
                            username = "",
                            displayName = name,
                            avatarUrl = chat.avatarUrl,
                            streakDays = chat.streakDays.coerceAtLeast(0),
                            streakLitToday = chat.streakLitToday,
                            streakLitDate = if (chat.streakLitToday) today else "",
                            isEnabled = true,
                            isGroup = true
                        )
                        indexByKey[key] = current.size
                        current.add(entry)
                        added++
                        changed = true
                    }
                } else {
                    val user = chat.username.trim().removePrefix("@").trim()
                    if (user.isBlank()) continue
                    val key = "u:${user.lowercase()}"
                    val idx = indexByKey[key]
                    if (idx != null) {
                        val existing = current[idx]
                        val nextLit = chat.streakLitToday || existing.isLitOn(today)
                        val updated = existing.copy(
                            displayName = chat.displayName.trim().ifBlank { existing.displayName },
                            avatarUrl = chat.avatarUrl.ifBlank { existing.avatarUrl },
                            streakDays = if (chat.streakDays > 0) chat.streakDays else existing.streakDays,
                            streakLitToday = nextLit,
                            streakLitDate = if (nextLit) today else ""
                        )
                        if (updated != existing) {
                            current[idx] = updated
                            changed = true
                        }
                    } else {
                        val entry = FriendConfig(
                            username = user,
                            displayName = chat.displayName.trim(),
                            avatarUrl = chat.avatarUrl,
                            streakDays = chat.streakDays.coerceAtLeast(0),
                            streakLitToday = chat.streakLitToday,
                            streakLitDate = if (chat.streakLitToday) today else "",
                            isEnabled = true,
                            isGroup = false
                        )
                        indexByKey[key] = current.size
                        current.add(entry)
                        added++
                        changed = true
                    }
                }
            }
            if (changed) commitFriendsLocked(current)
        }
        return added
    }

    /**
     * Batch-syncs avatar URL, real display name & streak metadata discovered during chat scan
     * into already-saved friends in a single O(N) pass and a single state emission.
     */
    fun syncMetadataBatchFromScan(chats: List<ScannedChat>) {
        if (chats.isEmpty()) return
        val today = todayKey()
        synchronized(lock) {
            if (cachedFriends.isEmpty()) return
            val indexByKey = HashMap<String, Int>(cachedFriends.size * 2)
            cachedFriends.forEachIndexed { idx, f ->
                indexByKey[friendLookupKey(f)] = idx
            }

            var mutable: MutableList<FriendConfig>? = null
            for (chat in chats) {
                val idx = indexByKey[chat.stableKey] ?: continue
                val ex = (mutable ?: cachedFriends)[idx]
                val nextAvatar = chat.avatarUrl.ifBlank { ex.avatarUrl }
                val nextDays = if (chat.streakDays > 0) chat.streakDays else ex.streakDays
                val nextLit = chat.streakLitToday || ex.isLitOn(today)
                val nextLitDate = if (nextLit) today else ""
                val nextDisp = if (
                    !chat.isGroup &&
                    chat.displayName.isNotBlank() &&
                    (ex.displayName.isBlank() || ex.displayName.equals(ex.username, ignoreCase = true)) &&
                    !chat.displayName.equals(ex.username, ignoreCase = true)
                ) {
                    chat.displayName.trim()
                } else {
                    ex.displayName
                }

                if (
                    nextAvatar != ex.avatarUrl ||
                    nextDays != ex.streakDays ||
                    nextLit != ex.streakLitToday ||
                    nextLitDate != ex.streakLitDate ||
                    nextDisp != ex.displayName
                ) {
                    val list = mutable ?: cachedFriends.toMutableList().also { mutable = it }
                    list[idx] = ex.copy(
                        displayName = nextDisp,
                        avatarUrl = nextAvatar,
                        streakDays = nextDays,
                        streakLitToday = nextLit,
                        streakLitDate = nextLitDate
                    )
                }
            }
            mutable?.let { commitFriendsLocked(it) }
        }
    }

    fun syncMetadataFromScan(chat: ScannedChat) = syncMetadataBatchFromScan(listOf(chat))

    fun updateFriend(updated: FriendConfig) {
        synchronized(lock) {
            val idx = cachedFriends.indexOfFirst { it.id == updated.id }
            if (idx >= 0) {
                if (cachedFriends[idx] == updated) return
                val next = cachedFriends.toMutableList()
                next[idx] = updated
                commitFriendsLocked(next)
            }
        }
    }

    fun removeFriend(friendId: String) {
        synchronized(lock) {
            val next = cachedFriends.filterNot { it.id == friendId }
            if (next.size != cachedFriends.size) {
                commitFriendsLocked(next)
            }
        }
    }

    fun setAllEnabled(isGroup: Boolean, enabled: Boolean) {
        synchronized(lock) {
            var changed = false
            val updated = cachedFriends.map {
                if (it.isGroup == isGroup && it.isEnabled != enabled) {
                    changed = true
                    it.copy(isEnabled = enabled)
                } else it
            }
            if (changed) commitFriendsLocked(updated)
        }
    }

    fun setEnabledByIds(ids: Set<String>, enabled: Boolean) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            var changed = false
            val updated = cachedFriends.map {
                if (it.id in ids && it.isEnabled != enabled) {
                    changed = true
                    it.copy(isEnabled = enabled)
                } else it
            }
            if (changed) commitFriendsLocked(updated)
        }
    }

    fun clearAllByType(isGroup: Boolean) {
        synchronized(lock) {
            val remaining = cachedFriends.filter { it.isGroup != isGroup }
            if (remaining.size != cachedFriends.size) {
                commitFriendsLocked(remaining)
            }
        }
    }

    fun exportFriendsJson(): String = synchronized(lock) {
        serializeFriends(cachedFriends).toString(2)
    }

    fun importFriendsJson(rawJson: String): Result<ImportSummary> {
        return runCatching {
            val arr = JSONArray(rawJson)
            var added = 0
            var updated = 0
            var skipped = 0
            val today = todayKey()

            synchronized(lock) {
                val existing = cachedFriends.toMutableList()
                val seenFriends = HashSet<String>()
                val seenGroups = HashSet<String>()

                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: run { skipped++; continue }
                    val isGroup = obj.optBooleanCompat("isGroup", "IsGroup", false)
                    val rawUsername = obj.optStringCompat("username", "Username").trim().removePrefix("@")
                    val rawDisplay = obj.optStringCompat("displayName", "DisplayName").trim()
                    val avatarUrl = obj.optStringCompat("avatarUrl", "AvatarUrl").trim()
                    val streakDays = obj.optIntCompat("streakDays", "StreakDays", 0).coerceAtLeast(0)
                    val isEnabled = obj.optBooleanCompat("isEnabled", "IsEnabled", true)
                    val id = obj.optStringCompat("id", "Id").ifBlank { UUID.randomUUID().toString() }
                    val successCount = obj.optIntCompat("successCount", "SuccessCount", 0).coerceAtLeast(0)
                    val failureCount = obj.optIntCompat("failureCount", "FailureCount", 0).coerceAtLeast(0)
                    val consecutiveFailures = obj.optIntCompat("consecutiveFailures", "ConsecutiveFailures", 0).coerceAtLeast(0)
                    val lastSent = parseTimestampCompat(obj)
                    val rawLit = obj.optBooleanCompat("streakLitToday", "StreakLitToday", false)
                    val rawLitDate = obj.optStringCompat("streakLitDate", "StreakLitDate").trim()
                    val effectiveLit = rawLit && (
                        rawLitDate == today ||
                            (rawLitDate.isEmpty() && isTimestampToday(lastSent, today))
                        )
                    val effectiveLitDate = if (effectiveLit) today else ""

                    if (isGroup) {
                        if (rawDisplay.isBlank() || !seenGroups.add(rawDisplay.lowercase())) {
                            skipped++
                            continue
                        }
                        val matchIdx = existing.indexOfFirst {
                            it.isGroup && it.displayName.equals(rawDisplay, ignoreCase = true)
                        }
                        val entry = FriendConfig(
                            id = if (matchIdx >= 0) existing[matchIdx].id else id,
                            username = "",
                            displayName = rawDisplay,
                            avatarUrl = avatarUrl,
                            streakDays = streakDays,
                            streakLitToday = effectiveLit,
                            streakLitDate = effectiveLitDate,
                            isEnabled = isEnabled,
                            lastMessageSentMillis = lastSent,
                            successCount = successCount,
                            failureCount = failureCount,
                            consecutiveFailures = consecutiveFailures,
                            isGroup = true
                        )
                        if (matchIdx >= 0) {
                            existing[matchIdx] = entry
                            updated++
                        } else {
                            existing.add(entry)
                            added++
                        }
                    } else {
                        if (rawUsername.length < 2 || !seenFriends.add(rawUsername.lowercase())) {
                            skipped++
                            continue
                        }
                        val matchIdx = existing.indexOfFirst {
                            !it.isGroup && it.username.equals(rawUsername, ignoreCase = true)
                        }
                        val entry = FriendConfig(
                            id = if (matchIdx >= 0) existing[matchIdx].id else id,
                            username = rawUsername,
                            displayName = rawDisplay,
                            avatarUrl = avatarUrl,
                            streakDays = streakDays,
                            streakLitToday = effectiveLit,
                            streakLitDate = effectiveLitDate,
                            isEnabled = isEnabled,
                            lastMessageSentMillis = lastSent,
                            successCount = successCount,
                            failureCount = failureCount,
                            consecutiveFailures = consecutiveFailures,
                            isGroup = false
                        )
                        if (matchIdx >= 0) {
                            existing[matchIdx] = entry
                            updated++
                        } else {
                            existing.add(entry)
                            added++
                        }
                    }
                }
                commitFriendsLocked(existing)
            }
            ImportSummary(added, updated, skipped)
        }
    }

    // ── Settings (O(1) memory update + direct SharedPreferences write) ───────

    fun getMessageTextForSend(): String =
        state.value.messageText.ifBlank { AppConstants.DEFAULT_MESSAGE }

    fun setMessageText(text: String) {
        prefs.edit().putString(KEY_MESSAGE_TEXT, text).apply()
        _state.update { it.copy(messageText = text) }
    }

    fun setRandomizeMessages(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RANDOMIZE_MESSAGES, enabled).apply()
        _state.update { it.copy(randomizeMessages = enabled) }
    }

    fun isScheduled(): Boolean = _state.value.isScheduled

    fun setScheduled(scheduled: Boolean) {
        prefs.edit().putBoolean(KEY_IS_SCHEDULED, scheduled).apply()
        _state.update { it.copy(isScheduled = scheduled) }
    }

    fun getUseFixedTime(): Boolean = _state.value.useFixedTime

    fun setUseFixedTime(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_USE_FIXED_TIME, enabled).apply()
        _state.update { it.copy(useFixedTime = enabled) }
    }

    fun getFixedTimeHour(): Int = _state.value.fixedTimeHour

    fun getFixedTimeMinute(): Int = _state.value.fixedTimeMinute

    fun setFixedTime(hour: Int, minute: Int) {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        prefs.edit()
            .putInt(KEY_FIXED_HOUR, h)
            .putInt(KEY_FIXED_MINUTE, m)
            .apply()
        _state.update { it.copy(fixedTimeHour = h, fixedTimeMinute = m) }
    }

    fun getIntervalHours(): Int = _state.value.intervalHours

    fun setIntervalHours(hours: Int) {
        val clamped = hours.coerceIn(1, 23)
        prefs.edit().putInt(KEY_INTERVAL_HOURS, clamped).apply()
        _state.update { it.copy(intervalHours = clamped) }
    }

    fun getSkipUnreachableUsers(): Boolean = _state.value.skipUnreachableUsers

    fun setSkipUnreachableUsers(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SKIP_UNREACHABLE, enabled).apply()
        _state.update { it.copy(skipUnreachableUsers = enabled) }
    }

    fun getSkipIfStreakLitToday(): Boolean = _state.value.skipIfStreakLitToday

    fun setSkipIfStreakLitToday(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SKIP_STREAK_LIT_TODAY, enabled).apply()
        _state.update { it.copy(skipIfStreakLitToday = enabled) }
    }

    fun getChatPriority(): ChatPriority = _state.value.chatPriority

    fun setChatPriority(priority: ChatPriority) {
        prefs.edit().putString(KEY_CHAT_PRIORITY, priority.storageKey).apply()
        _state.update { it.copy(chatPriority = priority) }
    }

    fun getSendOnBatteryLow(): Boolean = _state.value.sendOnBatteryLow

    fun setSendOnBatteryLow(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SEND_ON_BATTERY_LOW, enabled).apply()
        _state.update { it.copy(sendOnBatteryLow = enabled) }
    }

    fun getUseDynamicColor(): Boolean = _state.value.useDynamicColor

    fun setUseDynamicColor(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_USE_DYNAMIC_COLOR, enabled).apply()
        _state.update { it.copy(useDynamicColor = enabled) }
    }

    fun getLastRunMillis(): Long? = _state.value.lastRunMillis

    fun setLastRunMillis(millis: Long) {
        prefs.edit().putLong(KEY_LAST_RUN, millis).apply()
        _state.update { it.copy(lastRunMillis = millis.takeIf { v -> v > 0L }) }
    }

    fun calculateNextRunMillis(nowMillis: Long = System.currentTimeMillis()): Long {
        val zone = ZoneId.systemDefault()
        if (getUseFixedTime()) {
            val nowDt = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDateTime()
            var candidate = nowDt.toLocalDate().atTime(getFixedTimeHour(), getFixedTimeMinute())
            if (!candidate.isAfter(nowDt)) {
                candidate = candidate.plusDays(1)
            }
            return candidate.atZone(zone).toInstant().toEpochMilli()
        }

        val intervalMs = getIntervalHours() * 3_600_000L
        val lastRun = getLastRunMillis()
        return if (lastRun != null) {
            val target = lastRun + intervalMs
            if (target <= nowMillis) nowMillis + 60_000L else target
        } else {
            nowMillis + intervalMs
        }
    }

    // ── Resilience: retries, failures, battery anticipation ──────────────────

    fun todayKey(): String = LocalDate.now().toString()

    private fun getTodayRetryCountLocked(): Int {
        val storedDate = prefs.getString(KEY_RETRY_DATE, null)
        return if (storedDate == todayKey()) prefs.getInt(KEY_RETRY_COUNT, 0) else 0
    }

    fun getTodayRetryCount(): Int = synchronized(lock) { getTodayRetryCountLocked() }

    fun incrementTodayRetryCount(): Int {
        val next = synchronized(lock) {
            val current = getTodayRetryCountLocked()
            val updated = current + 1
            prefs.edit()
                .putString(KEY_RETRY_DATE, todayKey())
                .putInt(KEY_RETRY_COUNT, updated)
                .apply()
            updated
        }
        _state.update { it.copy(todayRetryCount = next) }
        return next
    }

    fun resetTodayRetryCount() {
        synchronized(lock) {
            prefs.edit()
                .putString(KEY_RETRY_DATE, todayKey())
                .putInt(KEY_RETRY_COUNT, 0)
                .apply()
        }
        _state.update { it.copy(todayRetryCount = 0) }
    }

    fun getLastRunFailed(): Boolean = _state.value.lastRunFailed

    fun getLastRunFailureReason(): String? = _state.value.lastRunFailureReason

    fun setLastRunFailed(failed: Boolean, reason: String?) {
        val cleanReason = if (failed && !reason.isNullOrBlank()) reason else null
        prefs.edit().apply {
            putBoolean(KEY_LAST_RUN_FAILED, failed)
            if (cleanReason != null) {
                putString(KEY_LAST_RUN_FAILURE_REASON, cleanReason)
            } else {
                remove(KEY_LAST_RUN_FAILURE_REASON)
            }
        }.apply()
        _state.update { it.copy(lastRunFailed = failed, lastRunFailureReason = cleanReason) }
    }

    fun wasBatteryAnticipationUsedToday(): Boolean =
        prefs.getString(KEY_BATTERY_ANTICIPATION_DATE, null) == todayKey()

    fun markBatteryAnticipationUsedToday() {
        prefs.edit().putString(KEY_BATTERY_ANTICIPATION_DATE, todayKey()).apply()
    }

    // ── Session & Account Profile ────────────────────────────────────────────

    fun isSessionValid(): Boolean = _state.value.isSessionValid

    fun refreshSessionFromCookies(): Boolean {
        val hasCookie = TikTokWebViewHelper.hasValidSessionCookie()
        setSessionValid(hasCookie)
        return hasCookie
    }

    fun setSessionValid(valid: Boolean) {
        val now = System.currentTimeMillis()
        prefs.edit()
            .putBoolean(KEY_SESSION_VALID, valid)
            .putLong(KEY_SESSION_LAST_CHECK, now)
            .apply()
        _state.update { it.copy(isSessionValid = valid, sessionLastCheckMillis = now) }
    }

    fun getLoginUserAgent(): String =
        prefs.getString(KEY_LOGIN_UA, null)?.ifBlank { null } ?: AppConstants.DESKTOP_CHROME_UA

    fun setLoginUserAgent(ua: String) {
        prefs.edit().putString(KEY_LOGIN_UA, ua).apply()
    }

    private fun resolveDisplayNamePartsLocked(): Triple<String, String, String> {
        val rawCustom = prefs.getString(KEY_DISPLAY_NAME, null)?.trim().orEmpty()
        val rawNick = prefs.getString(KEY_TIKTOK_NICKNAME, null)?.trim().orEmpty()
        val validCustom = rawCustom.takeIf { TikTokAccountFetcher.isValidDisplayName(it) }.orEmpty()
        val validNick = rawNick.takeIf { TikTokAccountFetcher.isValidDisplayName(it) }.orEmpty()
        val resolved = when {
            validCustom.isNotBlank() -> validCustom
            validNick.isNotBlank() -> validNick
            else -> "bạn"
        }
        return Triple(resolved, validCustom, validNick)
    }

    fun getTikTokNickname(): String? = _state.value.tikTokNickname.takeIf { it.isNotBlank() }

    fun setTikTokAccountProfile(nickname: String?, avatarUrl: String?) {
        val cleanNick = nickname?.trim()?.takeIf { TikTokAccountFetcher.isValidDisplayName(it) }
        val cleanAvatar = avatarUrl?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) }
        if (cleanNick == null && cleanAvatar == null) return

        synchronized(lock) {
            val editor = prefs.edit()
            if (cleanNick != null) editor.putString(KEY_TIKTOK_NICKNAME, cleanNick)
            if (cleanAvatar != null) editor.putString(KEY_TIKTOK_AVATAR_URL, cleanAvatar)
            editor.apply()

            val (resolved, custom, tiktok) = resolveDisplayNamePartsLocked()
            _state.update { prev ->
                prev.copy(
                    displayName = resolved,
                    customDisplayName = custom,
                    tikTokNickname = tiktok,
                    userAvatarUrl = cleanAvatar ?: prev.userAvatarUrl
                )
            }
        }
    }

    fun setTikTokNickname(nickname: String) = setTikTokAccountProfile(nickname, null)

    fun setDisplayName(name: String) {
        val clean = name.trim()
        synchronized(lock) {
            prefs.edit().apply {
                if (clean.isBlank()) remove(KEY_DISPLAY_NAME)
                else putString(KEY_DISPLAY_NAME, clean)
            }.apply()

            val (resolved, custom, tiktok) = resolveDisplayNamePartsLocked()
            _state.update { prev ->
                prev.copy(
                    displayName = resolved,
                    customDisplayName = custom,
                    tikTokNickname = tiktok
                )
            }
        }
    }

    fun clearSession() {
        TikTokWebViewHelper.clearAllCookies()
        synchronized(lock) {
            prefs.edit()
                .putBoolean(KEY_SESSION_VALID, false)
                .remove(KEY_SESSION_LAST_CHECK)
                .remove(KEY_TIKTOK_NICKNAME)
                .remove(KEY_TIKTOK_AVATAR_URL)
                .apply()

            val (resolved, custom, tiktok) = resolveDisplayNamePartsLocked()
            _state.update { prev ->
                prev.copy(
                    isSessionValid = false,
                    sessionLastCheckMillis = null,
                    displayName = resolved,
                    customDisplayName = custom,
                    tikTokNickname = tiktok,
                    userAvatarUrl = ""
                )
            }
        }
    }

    // ── Run History ──────────────────────────────────────────────────────────

    fun getRunHistory(): List<StreakRunResult> = synchronized(lock) { cachedHistory }

    fun addRunResult(result: StreakRunResult) {
        synchronized(lock) {
            val trimmed = (listOf(result) + cachedHistory).take(MAX_HISTORY_ITEMS)
            commitHistoryLocked(trimmed)
        }
    }

    fun clearRunHistory() {
        synchronized(lock) {
            cachedHistory = emptyList()
            _state.update { it.copy(runHistory = emptyList()) }
            pendingHistoryWrite.set(PendingHistoryWrite.Clear)
            schedulePersistDrain()
        }
        clearLiveLogs()
    }

    fun getRetryableFailedFriendIdsToday(): List<String> {
        val snapshot = state.value
        val enabledIds = snapshot.friends.filter { it.isEnabled }.map { it.id }.toSet()
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)

        val latestByFriend = LinkedHashMap<String, FriendMessageResult>()
        snapshot.runHistory
            .filter {
                Instant.ofEpochMilli(it.runTimeMillis).atZone(zone).toLocalDate() == today
            }
            .sortedByDescending { it.runTimeMillis }
            .flatMap { it.friendResults }
            .forEach { res ->
                if (res.friendId.isNotBlank() && res.friendId in enabledIds) {
                    latestByFriend.putIfAbsent(res.friendId, res)
                }
            }

        return latestByFriend.values.filter { !it.success }.map { it.friendId }
    }

    // ── JSON Persistence Helpers ─────────────────────────────────────────────

    private fun friendLookupKey(f: FriendConfig): String = f.stableKey

    private fun isTimestampToday(millis: Long?, todayIso: String): Boolean {
        if (millis == null || millis <= 0L) return false
        return Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate().toString() == todayIso
    }

    private fun writeAtomicFile(target: File, content: String, sync: Boolean): Boolean {
        return runCatching {
            val parent = target.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tmp = File(parent, "${target.name}.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                if (sync) {
                    runCatching { fos.fd.sync() }
                }
            }
            if (!tmp.renameTo(target)) {
                // Fallback on filesystems where renameTo does not overwrite an existing destination
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    target.writeText(content, Charsets.UTF_8)
                    tmp.delete()
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun readRawStoreJsonLocked(file: File?, legacyPrefKey: String): String? {
        if (file != null) {
            if (file.exists() && file.length() > 0L) {
                val fromFile = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
                if (!fromFile.isNullOrBlank()) return fromFile
            }
            // One-time seamless migration from legacy SharedPreferences JSON blob -> dedicated file
            val legacy = prefs.getString(legacyPrefKey, null)
            if (!legacy.isNullOrBlank()) {
                if (writeAtomicFile(file, legacy, sync = false)) {
                    prefs.edit().remove(legacyPrefKey).apply()
                }
                return legacy
            }
            return null
        }
        return prefs.getString(legacyPrefKey, null)
    }

    private fun readFriendsFromDiskLocked(): List<FriendConfig> {
        val raw = readRawStoreJsonLocked(friendsFile, KEY_FRIENDS_LIST) ?: return emptyList()
        val today = todayKey()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val lastSent = o.optLong("lastMessageSentMillis", -1L).takeIf { it > 0L }
                    val storedLit = o.optBoolean("streakLitToday", false)
                    val storedLitDate = o.optString("streakLitDate", "").trim()
                    // Migrate legacy records without streakLitDate safely so yesterday's flag never persists
                    val validLit = storedLit && (
                        storedLitDate == today ||
                            (storedLitDate.isEmpty() && isTimestampToday(lastSent, today))
                        )
                    add(
                        FriendConfig(
                            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                            username = o.optString("username"),
                            displayName = o.optString("displayName"),
                            avatarUrl = o.optString("avatarUrl"),
                            streakDays = o.optInt("streakDays", 0).coerceAtLeast(0),
                            streakLitToday = validLit,
                            streakLitDate = if (validLit) today else "",
                            isEnabled = o.optBoolean("isEnabled", true),
                            lastMessageSentMillis = lastSent,
                            successCount = o.optInt("successCount", 0).coerceAtLeast(0),
                            failureCount = o.optInt("failureCount", 0).coerceAtLeast(0),
                            consecutiveFailures = o.optInt("consecutiveFailures", 0).coerceAtLeast(0),
                            isGroup = o.optBoolean("isGroup", false)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun serializeFriends(friends: List<FriendConfig>): JSONArray {
        val arr = JSONArray()
        friends.forEach { f ->
            arr.put(JSONObject().apply {
                put("id", f.id)
                put("username", f.username)
                put("displayName", f.displayName)
                if (f.avatarUrl.isNotBlank()) put("avatarUrl", f.avatarUrl)
                if (f.streakDays > 0) put("streakDays", f.streakDays)
                if (f.streakLitToday && f.streakLitDate.isNotBlank()) {
                    put("streakLitToday", true)
                    put("streakLitDate", f.streakLitDate)
                }
                put("isEnabled", f.isEnabled)
                if (f.lastMessageSentMillis != null) {
                    put("lastMessageSentMillis", f.lastMessageSentMillis)
                }
                put("successCount", f.successCount)
                put("failureCount", f.failureCount)
                put("consecutiveFailures", f.consecutiveFailures)
                put("isGroup", f.isGroup)
            })
        }
        return arr
    }

    private fun readHistoryFromDiskLocked(): List<StreakRunResult> {
        val raw = readRawStoreJsonLocked(historyFile, KEY_RUN_HISTORY) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val frArr = o.optJSONArray("friendResults") ?: JSONArray()
                    val frList = buildList(frArr.length()) {
                        for (j in 0 until frArr.length()) {
                            val f = frArr.optJSONObject(j) ?: continue
                            add(
                                FriendMessageResult(
                                    friendId = f.optString("friendId"),
                                    username = f.optString("username"),
                                    isGroup = f.optBoolean("isGroup", false),
                                    success = f.optBoolean("success", false),
                                    skippedAlreadyLit = f.optBoolean("skippedAlreadyLit", false),
                                    errorMessage = f.optString("errorMessage").ifBlank { null },
                                    timestampMillis = f.optLong("timestampMillis", System.currentTimeMillis())
                                )
                            )
                        }
                    }
                    add(
                        StreakRunResult(
                            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                            runTimeMillis = o.optLong("runTimeMillis", System.currentTimeMillis()),
                            durationMillis = o.optLong("durationMillis", -1L).takeIf { it >= 0L },
                            success = o.optBoolean("success", false),
                            isTargetedRetry = o.optBoolean("isTargetedRetry", false),
                            errorMessage = o.optString("errorMessage").ifBlank { null },
                            friendResults = frList
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun serializeHistory(history: List<StreakRunResult>): JSONArray {
        val arr = JSONArray()
        history.forEach { r ->
            arr.put(JSONObject().apply {
                put("id", r.id)
                put("runTimeMillis", r.runTimeMillis)
                if (r.durationMillis != null) put("durationMillis", r.durationMillis)
                put("success", r.success)
                put("isTargetedRetry", r.isTargetedRetry)
                if (r.errorMessage != null) put("errorMessage", r.errorMessage)
                put("friendResults", JSONArray().apply {
                    r.friendResults.forEach { f ->
                        put(JSONObject().apply {
                            put("friendId", f.friendId)
                            put("username", f.username)
                            put("isGroup", f.isGroup)
                            put("success", f.success)
                            if (f.skippedAlreadyLit) put("skippedAlreadyLit", true)
                            if (f.errorMessage != null) put("errorMessage", f.errorMessage)
                            put("timestampMillis", f.timestampMillis)
                        })
                    }
                })
            })
        }
        return arr
    }

    private fun JSONObject.optStringCompat(k1: String, k2: String): String =
        when {
            has(k1) && !isNull(k1) -> optString(k1, "")
            has(k2) && !isNull(k2) -> optString(k2, "")
            else -> ""
        }

    private fun JSONObject.optBooleanCompat(k1: String, k2: String, default: Boolean): Boolean =
        when {
            has(k1) && !isNull(k1) -> optBoolean(k1, default)
            has(k2) && !isNull(k2) -> optBoolean(k2, default)
            else -> default
        }

    private fun JSONObject.optIntCompat(k1: String, k2: String, default: Int): Int =
        when {
            has(k1) && !isNull(k1) -> optInt(k1, default)
            has(k2) && !isNull(k2) -> optInt(k2, default)
            else -> default
        }

    private fun parseTimestampCompat(obj: JSONObject): Long? {
        if (obj.has("lastMessageSentMillis") && !obj.isNull("lastMessageSentMillis")) {
            return obj.optLong("lastMessageSentMillis", -1L).takeIf { it > 0L }
        }
        val iso = obj.optStringCompat("lastMessageSent", "LastMessageSent")
        if (iso.isBlank()) return null
        return runCatching {
            Instant.parse(iso).toEpochMilli()
        }.recoverCatching {
            LocalDateTime.parse(iso, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull()
    }

    companion object {
        private const val PREFS_NAME = "streak_saver_prefs"
        private const val STORAGE_SUBDIR = "streak_store"
        private const val FRIENDS_FILE_NAME = "friends.json"
        private const val HISTORY_FILE_NAME = "run_history.json"
        private const val KEY_FRIENDS_LIST = "friends_list"
        private const val KEY_RUN_HISTORY = "run_history"
        private const val KEY_MESSAGE_TEXT = "message_text"
        private const val KEY_RANDOMIZE_MESSAGES = "randomize_messages"
        private const val KEY_IS_SCHEDULED = "is_scheduled"
        private const val KEY_USE_FIXED_TIME = "use_fixed_time"
        private const val KEY_FIXED_HOUR = "fixed_hour"
        private const val KEY_FIXED_MINUTE = "fixed_minute"
        private const val KEY_INTERVAL_HOURS = "interval_hours"
        private const val KEY_SKIP_UNREACHABLE = "skip_unreachable"
        private const val KEY_SKIP_STREAK_LIT_TODAY = "skip_streak_lit_today"
        private const val KEY_CHAT_PRIORITY = "chat_priority"
        private const val KEY_SEND_ON_BATTERY_LOW = "send_on_battery_low"
        private const val KEY_LAST_RUN = "last_run"
        private const val KEY_SESSION_VALID = "session_valid"
        private const val KEY_SESSION_LAST_CHECK = "session_last_check"
        private const val KEY_LOGIN_UA = "login_ua"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_TIKTOK_NICKNAME = "tiktok_nickname"
        private const val KEY_TIKTOK_AVATAR_URL = "tiktok_avatar_url"
        private const val KEY_RETRY_COUNT = "retry_count_today"
        private const val KEY_RETRY_DATE = "retry_count_date"
        private const val KEY_LAST_RUN_FAILED = "last_run_failed"
        private const val KEY_LAST_RUN_FAILURE_REASON = "last_run_failure_reason"
        private const val KEY_BATTERY_ANTICIPATION_DATE = "battery_anticipation_date"
        private const val KEY_USE_DYNAMIC_COLOR = "use_dynamic_color"

        private const val MAX_HISTORY_ITEMS = 50
        private const val MAX_LIVE_LOGS = 400

        @Volatile
        private var instance: StreakRepository? = null

        fun getInstance(context: Context): StreakRepository =
            instance ?: synchronized(this) {
                instance ?: StreakRepository(context).also { instance = it }
            }
    }
}
