package com.tnyfishy.sk

import android.content.SharedPreferences
import com.tnyfishy.sk.data.FriendConfig
import com.tnyfishy.sk.data.FriendMessageResult
import com.tnyfishy.sk.data.StreakRepository
import com.tnyfishy.sk.data.StreakRunResult
import com.tnyfishy.sk.engine.ScannedChat
import com.tnyfishy.sk.engine.TikTokAccountFetcher
import com.tnyfishy.sk.engine.TikTokChatScanner
import com.tnyfishy.sk.engine.TikTokWebViewHelper
import com.tnyfishy.sk.ui.FormatUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId

class StreakCoreUnitTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()

        @Synchronized override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        @Synchronized override fun getString(key: String?, defValue: String?): String? =
            (map[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        @Synchronized override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? MutableSet<String>) ?: defValues
        @Synchronized override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        @Synchronized override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        @Synchronized override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        @Synchronized override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        @Synchronized override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        @Synchronized
        private fun applyEdits(clearAll: Boolean, removals: Set<String>, pending: Map<String, Any?>) {
            if (clearAll) map.clear()
            removals.forEach { map.remove(it) }
            pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
        }

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) { pending[key] = value; removals.remove(key) } }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) { pending[key] = values; removals.remove(key) } }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) { pending[key] = value; removals.remove(key) } }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) { pending[key] = value; removals.remove(key) } }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) { pending[key] = value; removals.remove(key) } }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) { pending[key] = value; removals.remove(key) } }
            override fun remove(key: String?) = apply { if (key != null) { removals.add(key); pending.remove(key) } }
            override fun clear() = apply { clearAll = true; pending.clear(); removals.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                applyEdits(clearAll, removals, pending)
            }
        }
    }

    @Test
    fun friendConfig_isLitOn_resetsAfterMidnightRollover() {
        val yesterdayLit = FriendConfig(
            username = "minhanh",
            streakDays = 42,
            streakLitToday = true,
            streakLitDate = "2026-12-05"
        )
        assertTrue(yesterdayLit.isLitOn("2026-12-05"))
        assertFalse(yesterdayLit.isLitOn("2026-12-06"))

        val unlit = FriendConfig(username = "khang", streakDays = 10, streakLitToday = false, streakLitDate = "2026-12-06")
        assertFalse(unlit.isLitOn("2026-12-06"))

        // Missing streakLitDate MUST NEVER stay lit forever across midnight
        val missingDate = FriendConfig(username = "nodate", streakDays = 20, streakLitToday = true, streakLitDate = "")
        assertFalse(missingDate.isLitOn("2026-12-06"))
    }

    @Test
    fun repository_migratesLegacyStaleStreakLitFlagSafely() {
        val prefs = InMemorySharedPreferences()
        val now = System.currentTimeMillis()
        val twoDaysAgo = now - 48L * 3_600_000L
        prefs.edit().putString(
            "friends_list",
            """
            [
              {"id":"old","username":"stale_user","displayName":"Stale","streakDays":30,"streakLitToday":true,"lastMessageSentMillis":$twoDaysAgo},
              {"id":"fresh","username":"fresh_user","displayName":"Fresh","streakDays":12,"streakLitToday":true,"lastMessageSentMillis":$now}
            ]
            """.trimIndent()
        ).apply()

        val repo = StreakRepository(prefs, asyncPersist = false)
        val friends = repo.getFriends()
        val stale = friends.first { it.id == "old" }
        val fresh = friends.first { it.id == "fresh" }

        assertFalse("Legacy streakLitToday from 2 days ago MUST reset to false", stale.streakLitToday)
        assertEquals("", stale.streakLitDate)
        assertTrue("Legacy streakLitToday sent today MUST remain true", fresh.streakLitToday)
        assertEquals(repo.todayKey(), fresh.streakLitDate)
    }

    @Test
    fun repository_scanBatchEnrichesWithoutClobberingExistingStreakDays() {
        val prefs = InMemorySharedPreferences()
        val repo = StreakRepository(prefs, asyncPersist = false)

        val added = repo.addScannedChats(
            listOf(
                ScannedChat(
                    username = "minhanh",
                    displayName = "minhanh",
                    isGroup = false,
                    avatarUrl = "",
                    streakDays = 87,
                    streakLitToday = true
                )
            )
        )
        assertEquals(1, added)

        // Later partial scan lacks streakDays (0) but carries real displayName & avatar
        repo.syncMetadataBatchFromScan(
            listOf(
                ScannedChat(
                    username = "minhanh",
                    displayName = "Minh Anh",
                    isGroup = false,
                    avatarUrl = "https://cdn.tiktok.com/av1.jpg",
                    streakDays = 0,
                    streakLitToday = false
                )
            )
        )

        val friend = repo.getFriends().single()
        assertEquals("Minh Anh", friend.displayName)
        assertEquals("https://cdn.tiktok.com/av1.jpg", friend.avatarUrl)
        assertEquals("Partial scan must NOT wipe 87 streakDays back to 0", 87, friend.streakDays)
        assertTrue("Already lit today must stay true", friend.isLitOn(repo.todayKey()))
    }

    @Test
    fun repository_setEnabledByIds_onlyTouchesSpecifiedSubset() {
        val repo = StreakRepository(InMemorySharedPreferences(), asyncPersist = false)
        val f1 = repo.addFriend("@alice", "Alice").getOrThrow()
        val f2 = repo.addFriend("bob", "Bob").getOrThrow()
        val g1 = repo.addGroup("Team Night").getOrThrow()

        repo.setEnabledByIds(setOf(f1.id), false)

        val byId = repo.getFriends().associateBy { it.id }
        assertFalse(byId[f1.id]!!.isEnabled)
        assertTrue(byId[f2.id]!!.isEnabled)
        assertTrue(byId[g1.id]!!.isEnabled)

        // Duplicate check (case-insensitive)
        assertTrue(repo.addFriend("ALICE", "Duplicate").isFailure)
        assertTrue(repo.addGroup("team night").isFailure)
        assertTrue(repo.addFriend("   ", "").isFailure)
    }

    @Test
    fun repository_displayNameValidationAndFallback() {
        val repo = StreakRepository(InMemorySharedPreferences(), asyncPersist = false)
        assertEquals("bạn", repo.state.value.displayName)

        // Auto-generated TikTok handle strings must be rejected
        repo.setTikTokAccountProfile("user704433227667", null)
        assertEquals("bạn", repo.state.value.displayName)
        assertEquals("", repo.state.value.tikTokNickname)

        // Real Vietnamese display name accepted immediately
        repo.setTikTokAccountProfile("người ngoài hành lang", "https://cdn.tiktok.com/me.jpg")
        assertEquals("người ngoài hành lang", repo.state.value.displayName)
        assertEquals("người ngoài hành lang", repo.state.value.tikTokNickname)
        assertEquals("https://cdn.tiktok.com/me.jpg", repo.state.value.userAvatarUrl)

        // Custom name overrides TikTok nickname; clearing custom name restores TikTok nickname
        repo.setDisplayName("Cá Nhỏ")
        assertEquals("Cá Nhỏ", repo.state.value.displayName)
        assertEquals("Cá Nhỏ", repo.state.value.customDisplayName)

        repo.setDisplayName("")
        assertEquals("người ngoài hành lang", repo.state.value.displayName)
        assertEquals("", repo.state.value.customDisplayName)
    }

    @Test
    fun repository_importFriendsJson_compatAndDeduplication() {
        val repo = StreakRepository(InMemorySharedPreferences(), asyncPersist = false)
        val json = """
            [
              {"Username":"@first_user","DisplayName":"First","IsEnabled":true,"StreakDays":15},
              {"username":"first_user","displayName":"Dup","isEnabled":false},
              {"username":"a","displayName":"TooShort"},
              {"isGroup":true,"displayName":"Cú Đêm","streakDays":40},
              {"isGroup":true,"displayName":""}
            ]
        """.trimIndent()
        val summary = repo.importFriendsJson(json).getOrThrow()
        assertEquals(2, summary.added)
        assertEquals(0, summary.updated)
        assertEquals(3, summary.skipped)
        assertEquals(2, repo.getFriends().size)
    }

    @Test
    fun repository_calculateNextRunMillis_fixedTimeAndInterval() {
        val repo = StreakRepository(InMemorySharedPreferences(), asyncPersist = false)
        val zone = ZoneId.systemDefault()
        val morning = LocalDate.of(2026, 12, 6).atTime(8, 0).atZone(zone).toInstant().toEpochMilli()

        repo.setUseFixedTime(true)
        repo.setFixedTime(9, 30)
        val sameDay = repo.calculateNextRunMillis(morning)
        assertEquals(
            LocalDate.of(2026, 12, 6).atTime(9, 30).atZone(zone).toInstant().toEpochMilli(),
            sameDay
        )

        repo.setFixedTime(7, 0)
        val nextDay = repo.calculateNextRunMillis(morning)
        assertEquals(
            LocalDate.of(2026, 12, 7).atTime(7, 0).atZone(zone).toInstant().toEpochMilli(),
            nextDay
        )

        repo.setUseFixedTime(false)
        repo.setIntervalHours(99) // clamped to 23
        assertEquals(23, repo.getIntervalHours())
        repo.setIntervalHours(0) // clamped to 1
        assertEquals(1, repo.getIntervalHours())
    }

    @Test
    fun scannerMergeChats_enrichesInPlaceWithoutDuplicates() {
        val initial = listOf(
            ScannedChat(username = "minh", displayName = "minh", isGroup = false, avatarUrl = "", streakDays = 0, streakLitToday = false)
        )
        val enriched = TikTokChatScanner.mergeChats(
            existing = initial,
            incoming = listOf(
                ScannedChat(username = "minh", displayName = "Minh Nguyễn", isGroup = false, avatarUrl = "https://cdn.tiktok.com/m.jpg", streakDays = 99, streakLitToday = true),
                ScannedChat(username = "", displayName = "Hội Cú Đêm", isGroup = true, avatarUrl = "", streakDays = 12, streakLitToday = false)
            )
        )
        assertEquals(2, enriched.size)
        assertEquals("Minh Nguyễn", enriched[0].displayName)
        assertEquals("https://cdn.tiktok.com/m.jpg", enriched[0].avatarUrl)
        assertEquals(99, enriched[0].streakDays)
        assertTrue(enriched[0].streakLitToday)
        assertEquals("Hội Cú Đêm", enriched[1].displayName)
        assertTrue(enriched[1].isGroup)

        // Blank displayName on DM is enriched; group displayName stays preserved; streak metadata never regresses
        val blankDm = ScannedChat(username = "lan_01", displayName = "", isGroup = false, avatarUrl = "", streakDays = 14, streakLitToday = true)
        val mergedDm = TikTokChatScanner.mergeChatRecord(
            blankDm,
            ScannedChat(username = "lan_01", displayName = "Lan", isGroup = false, avatarUrl = "https://cdn.tiktok.com/l.jpg", streakDays = 0, streakLitToday = false)
        )
        assertEquals("Lan", mergedDm.displayName)
        assertEquals("https://cdn.tiktok.com/l.jpg", mergedDm.avatarUrl)
        assertEquals(14, mergedDm.streakDays)
        assertTrue(mergedDm.streakLitToday)

        val grp = ScannedChat(username = "", displayName = "Team Night", isGroup = true, avatarUrl = "", streakDays = 5, streakLitToday = false)
        val mergedGrp = TikTokChatScanner.mergeChatRecord(
            grp,
            ScannedChat(username = "", displayName = "team night", isGroup = true, avatarUrl = "https://cdn.tiktok.com/g.jpg", streakDays = 8, streakLitToday = true)
        )
        assertEquals("Team Night", mergedGrp.displayName)
        assertEquals("https://cdn.tiktok.com/g.jpg", mergedGrp.avatarUrl)
        assertEquals(8, mergedGrp.streakDays)
        assertTrue(mergedGrp.streakLitToday)
    }

    @Test
    fun validatorsAndFormatUtils_edgeCases() {
        assertFalse(TikTokAccountFetcher.isValidDisplayName(null))
        assertFalse(TikTokAccountFetcher.isValidDisplayName(""))
        assertFalse(TikTokAccountFetcher.isValidDisplayName("User"))
        assertFalse(TikTokAccountFetcher.isValidDisplayName("null"))
        assertFalse(TikTokAccountFetcher.isValidDisplayName("user12345678"))
        assertTrue(TikTokAccountFetcher.isValidDisplayName("user42"))
        assertTrue(TikTokAccountFetcher.isValidDisplayName("người ngoài hành lang"))

        assertEquals("—", FormatUtils.formatDuration(null))
        assertEquals("< 1 giây", FormatUtils.formatDuration(400L))
        assertEquals("59 giây", FormatUtils.formatDuration(59_000L))
        assertEquals("1 phút 5 giây", FormatUtils.formatDuration(65_000L))
        assertEquals("09:05", FormatUtils.formatHourMinute(9, 5))
    }

    @Test
    fun stableKey_and_sessionCookieValidation_edgeCases() {
        val f = FriendConfig(username = " @Alice_99 ", isGroup = false)
        val c = ScannedChat(username = "@alice_99", displayName = "Alice", isGroup = false)
        assertEquals(f.stableKey, c.stableKey)

        val g = FriendConfig(displayName = " Hội Cú Đêm ", isGroup = true)
        val gc = ScannedChat(username = "", displayName = "hội cú đêm", isGroup = true)
        assertEquals(g.stableKey, gc.stableKey)

        // Blank/cleared sessionid cookie must be rejected; valid sessionid / sessionid_ss / sid_tt accepted
        assertFalse(TikTokWebViewHelper.hasSessionCookieInString(null))
        assertFalse(TikTokWebViewHelper.hasSessionCookieInString(""))
        assertFalse(TikTokWebViewHelper.hasSessionCookieInString("ttwid=123; sessionid=; foo=bar"))
        assertFalse(TikTokWebViewHelper.hasSessionCookieInString("sessionid=\"\"; other=1"))
        assertTrue(TikTokWebViewHelper.hasSessionCookieInString("ttwid=123; sessionid=abc123def; foo=bar"))
        assertTrue(TikTokWebViewHelper.hasSessionCookieInString("sessionid_ss=xyz987"))
        assertTrue(TikTokWebViewHelper.hasSessionCookieInString("sid_tt=tok_001"))
    }

    @Test
    fun alreadyLitToday_withZeroStreakDays_skipsPreRunAndBatteryLow() {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.of(2026, 12, 6)
        val todayIso = today.toString()
        val tomorrowIso = today.plusDays(1).toString()

        // TikTok Web Desktop ALREADY_STREAK_TODAY often sets streakLitToday=true with streakDays=0
        val litWithoutCount = FriendConfig(
            username = "desktop_lit",
            streakDays = 0,
            streakLitToday = true,
            streakLitDate = todayIso,
            lastMessageSentMillis = null
        )
        assertFalse(litWithoutCount.isSentOn(today, zone))
        assertTrue(litWithoutCount.isLitOn(todayIso))
        assertTrue(
            "Friend marked ALREADY_STREAK_TODAY with streakDays==0 MUST skip pre-run & BatteryLow",
            litWithoutCount.shouldSkipAsAlreadyLit(todayIso, skipIfStreakLitToday = true)
        )
        assertFalse(
            "Must NOT skip when user disabled skipIfStreakLitToday",
            litWithoutCount.shouldSkipAsAlreadyLit(todayIso, skipIfStreakLitToday = false)
        )
        assertFalse(
            "Must NOT skip after midnight rollover",
            litWithoutCount.shouldSkipAsAlreadyLit(tomorrowIso, skipIfStreakLitToday = true)
        )

        val missingDate = litWithoutCount.copy(streakLitDate = "")
        assertFalse(
            "Missing streakLitDate must NEVER skip",
            missingDate.shouldSkipAsAlreadyLit(todayIso, skipIfStreakLitToday = true)
        )

        val sentTodayMillis = today.atTime(9, 15).atZone(zone).toInstant().toEpochMilli()
        val sentToday = FriendConfig(username = "sent_user", lastMessageSentMillis = sentTodayMillis)
        assertTrue(sentToday.isSentOn(today, zone))
        assertFalse(sentToday.isSentOn(today.plusDays(1), zone))
    }

    @Test
    fun repository_flushPendingWrites_persistsAsyncFriendsAndHistoryBeforeTeardown() {
        val prefs = InMemorySharedPreferences()
        val repo = StreakRepository(prefs, asyncPersist = true)

        val added = repo.addFriend("flush_user", "Flush User").getOrThrow()
        repo.addRunResult(
            StreakRunResult(
                success = true,
                durationMillis = 1200L,
                friendResults = listOf(
                    FriendMessageResult(
                        friendId = added.id,
                        username = added.username,
                        success = true,
                        skippedAlreadyLit = true
                    )
                )
            )
        )

        assertTrue("flushPendingWrites barrier must complete within timeout", repo.flushPendingWrites(1500L))
        assertNotNull("friends_list must be persisted to SharedPreferences", prefs.getString("friends_list", null))
        assertNotNull("run_history must be persisted to SharedPreferences", prefs.getString("run_history", null))

        // Reload in a brand-new repository instance to prove serialized data round-trips intact
        val reloaded = StreakRepository(prefs, asyncPersist = false)
        assertEquals(1, reloaded.getFriends().size)
        assertEquals("flush_user", reloaded.getFriends().single().username)
        assertEquals(1, reloaded.getRunHistory().size)
        assertTrue(reloaded.getRunHistory().single().friendResults.single().skippedAlreadyLit)
    }

    @Test
    fun headlessUrlFilter_blocksHeavyMediaFontsTelemetry_andPreservesEssentialResources() {
        // Blocked: heavy video/audio streams
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://v16-webapp.tiktokcdn.com/video/tos/clip.mp4?expire=123"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://v16-webapp.tiktokcdn.com/seg001.m4s"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://cdn.example.com/preview.webm"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://cdn.example.com/hls/chunk_1.ts"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://sf16-ies-music.tiktokcdn.com/audio.mp3"))

        // Blocked: web fonts
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://sf16-website-login.neutral.ttwstatic.com/obj/font/TikTokDisplay.woff2?v=2"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://cdn.tiktokcdn.com/fonts/Proxima.woff"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://cdn.tiktokcdn.com/fonts/Icon.ttf"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://cdn.tiktokcdn.com/fonts/Brand.otf"))

        // Blocked: telemetry/analytics beacons (including multi-level/regional subdomains & unescaped query chars)
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://mon.tiktokv.com/monitor_browser/collect/batch/"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://mon16-normal-c-useast1a.tiktokv.com/monitor_browser/collect/batch/"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://mon.us.tiktokv.com/monitor_browser/collect/batch/"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://mcs-va.tiktokv.com/v1/list"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://mcs-va.tiktokv.us/v1/list"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://mcs-sg.tiktokv.com/v1/list?aid=1988&events=[{\"event\":\"pv\"}]"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://v16-webapp.tiktokcdn.com/clip.mp4?tag=a|b&raw={1}"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://log-va.tiktokv.com/service/2/app_log/"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://log.tiktok.com/service/2/app_log/"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://log-va.tiktok.com/service/2/app_log/"))
        assertTrue(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://analytics.tiktok.com/api/v2/pixel"))

        // Allowed: HTML, JS, CSS, IM/user APIs, avatars, auth & captcha
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://www.tiktok.com/messages?lang=en"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://lf16-tiktok-web.tiktokcdn-us.com/obj/static/app.bundle.js"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://lf16-tiktok-web.tiktokcdn-us.com/obj/static/inbox.css"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://im-api-va.tiktok.com/v1/message/get_by_user"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://www.tiktok.com/api/im/conversation/list/"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://www.tiktok.com/api/user/detail/?uniqueId=alice"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://p16-sign-va.tiktokcdn.com/tos-maliva-avt-0068/avatar.jpeg?x-expires=999"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://p16-sign-va.tiktokcdn.com/avatar.webp"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://login.tiktok.com/passport/web/account/info/"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://login.tiktokv.com/passport/web/login/"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://login-va.tiktokv.com/passport/web/login/"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://verify.tiktokv.com/captcha/sdk.js"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://verify.tiktokv.com/captcha/font.woff2"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("https://mssdk-va.tiktokv.com/web/report"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("data:image/png;base64,abc"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl("blob:https://www.tiktok.com/1234"))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl(null))
        assertFalse(TikTokWebViewHelper.shouldBlockHeadlessUrl(""))
    }

    @Test
    fun repository_coalescedAsyncPersistAndClearOrdering_survivesFlush() {
        val prefs = InMemorySharedPreferences()
        val repo = StreakRepository(prefs, asyncPersist = true)

        val friend = repo.addFriend("burst_user", "Burst 0").getOrThrow()
        for (i in 1..25) {
            repo.updateFriend(friend.copy(displayName = "Burst $i", streakDays = i))
        }
        repo.addRunResult(StreakRunResult(success = false, errorMessage = "old"))
        repo.clearRunHistory()
        repo.addRunResult(StreakRunResult(success = true, durationMillis = 777L))

        assertTrue(repo.flushPendingWrites(1500L))

        val reloaded = StreakRepository(prefs, asyncPersist = false)
        val persistedFriend = reloaded.getFriends().single()
        assertEquals("Burst 25", persistedFriend.displayName)
        assertEquals(25, persistedFriend.streakDays)
        assertEquals(1, reloaded.getRunHistory().size)
        assertTrue(reloaded.getRunHistory().single().success)
        assertEquals(777L, reloaded.getRunHistory().single().durationMillis)
    }

    @Test
    fun repository_fileStorage_migratesLegacyPrefsAndPersistsAtomically() {
        val tempDir = Files.createTempDirectory("streak_store_test").toFile()
        try {
            val prefs = InMemorySharedPreferences()
            prefs.edit()
                .putString(
                    "friends_list",
                    """[{"id":"m1","username":"migrated_user","displayName":"Migrated","streakDays":55,"isEnabled":true}]"""
                )
                .putString(
                    "run_history",
                    """[{"id":"h1","runTimeMillis":1700000000000,"durationMillis":900,"success":true,"friendResults":[]}]"""
                )
                .apply()

            val repo = StreakRepository(prefs, asyncPersist = true, storageDir = tempDir)
            assertTrue(repo.flushPendingWrites(2000L))

            // Legacy keys should be migrated into dedicated JSON files and removed from SharedPreferences
            assertTrue(File(tempDir, "friends.json").exists())
            assertTrue(File(tempDir, "run_history.json").exists())
            assertFalse("Legacy friends_list key must be removed after migration", prefs.contains("friends_list"))
            assertFalse("Legacy run_history key must be removed after migration", prefs.contains("run_history"))

            // Subsequent writes persist cleanly to disk and survive fresh reload
            repo.addFriend("second_user", "Second").getOrThrow()
            assertTrue(repo.flushPendingWrites(2000L))

            val reloaded = StreakRepository(prefs, asyncPersist = false, storageDir = tempDir)
            assertEquals(2, reloaded.getFriends().size)
            assertEquals(setOf("migrated_user", "second_user"), reloaded.getFriends().map { it.username }.toSet())
            assertEquals(1, reloaded.getRunHistory().size)
            assertEquals("h1", reloaded.getRunHistory().single().id)

            // clearRunHistory must delete run_history.json cleanly
            reloaded.clearRunHistory()
            assertFalse(File(tempDir, "run_history.json").exists())
            val afterClear = StreakRepository(prefs, asyncPersist = false, storageDir = tempDir)
            assertTrue(afterClear.getRunHistory().isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
