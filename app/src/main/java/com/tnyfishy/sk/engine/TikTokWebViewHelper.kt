package com.tnyfishy.sk.engine

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import com.tnyfishy.sk.AppConstants
import java.io.ByteArrayInputStream

object TikTokWebViewHelper {

    private val SESSION_COOKIE_REGEX = Regex("(?:^|;\\s*)(?:sessionid|sessionid_ss|sid_tt)=([^;\\s\"']+)", RegexOption.IGNORE_CASE)

    private val EMPTY_BYTES = ByteArray(0)

    private val DEFAULT_BLOCKED_HEADERS: Map<String, String> = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "GET, POST, OPTIONS",
        "Access-Control-Allow-Headers" to "*",
        "Cache-Control" to "public, max-age=86400"
    )

    // Strict telemetry/analytics host filter: matches mon*/mcs*/log* beacons (including multi-level
    // regional subdomains like mon.us.tiktokv.com and .tiktokv.us/.eu), NEVER login*/im*/verify*/mssdk*
    private val TELEMETRY_HOST_REGEX = Regex(
        "^(?:(?:mon|mcs|log)(?:[-0-9][a-z0-9-]*)?(?:\\.[a-z0-9-]+)?\\.(?:tiktokv\\.(?:com|us|eu)|byteoversea\\.com)|(?:mon|mcs|log)(?:[-0-9][a-z0-9-]*)?(?:\\.[a-z0-9-]+)?\\.tiktok\\.com|analytics\\.tiktok\\.com)$"
    )

    private val BLOCKED_HEADLESS_EXTENSIONS = arrayOf(
        ".mp4", ".m4s", ".webm", ".ts", ".mp3", ".m4a", ".ogg", ".aac", ".wav", ".flac", ".m3u8",
        ".woff", ".woff2", ".ttf", ".otf", ".eot"
    )

    private val ESSENTIAL_URL_KEYWORDS = arrayOf(
        "captcha", "verify", "passport", "mssdk", "sec_sdk"
    )

    private val PROTECTED_API_PATH_MARKERS = arrayOf(
        "/api/", "/im/", "/message", "/conv", "/user", "/streak", "/node/", "/aweme/"
    )

    /**
     * Lightweight passive fetch/XHR JSON sniffer injected on page start/commit in both Scanner and
     * StreakService WebViews so Page-1 IM/user/conversation payloads are indexed before DOM rows mount.
     */
    const val EARLY_NET_HOOK_JS = """
(function(){
  if (window.__skNetHooked) return;
  window.__skNetHooked = true;
  window.__skNetCache = window.__skNetCache || { byUid:{}, bySecUid:{}, byUniqueId:{}, byNickname:{}, conversations:[], convSeen:{} };
  var cache = window.__skNetCache;
  if (!cache.convSeen) cache.convSeen = {};
  var urlMatches = function(u){
    return typeof u === 'string' && /tiktok\.com\/(api|tiktok|passport|im|node|aweme)|\/(im|message|conv|user|streak)/i.test(u);
  };
  var pickAvatar = function(av){
    if (!av) return '';
    if (typeof av === 'string') return av.indexOf('http')===0 ? av : '';
    if (Array.isArray(av) && typeof av[0]==='string' && av[0].indexOf('http')===0) return av[0];
    if (typeof av === 'object') {
      var list = av.url_list || av.urlList || av.urls;
      if (Array.isArray(list) && typeof list[0]==='string' && list[0].indexOf('http')===0) return list[0];
      if (typeof av.uri === 'string' && av.uri.indexOf('http')===0) return av.uri;
    }
    return '';
  };
  var pickDays = function(v){
    if (typeof v === 'number' && v > 0 && v < 10000 && Math.floor(v) === v) return v;
    if (typeof v === 'string' && /^\d{1,4}$/.test(v.trim())) {
      var n = parseInt(v.trim(), 10);
      if (n > 0 && n < 10000) return n;
    }
    return 0;
  };
  var pickStreak = function(node){
    var days = pickDays(node.streakDays || node.streak_days || node.streakCount || node.streak_count || node.continuousDays || node.continuous_days);
    var lit = false;
    var st = node.streak || node.streakInfo || node.streak_info || node.petStreak || node.streakData;
    if (st && typeof st === 'object') {
      var d2 = pickDays(st.streakDays || st.streak_days || st.streakCount || st.streak_count || st.continuousDays || st.days || st.count);
      if (d2 > days) days = d2;
      if (days > 0) {
        if (st.isLitToday === true || st.hasSentToday === true || st.isActiveToday === true || st.is_active_today === true || st.status === 1 || st.streakStatus === 1 || st.streak_status === 1) {
          lit = true;
        } else if (st.lastUpdateTime || st.last_update_time) {
          var ts = Number(st.lastUpdateTime || st.last_update_time);
          if (ts > 0) {
            if (ts < 1e12) ts *= 1000;
            var d = new Date(ts), now = new Date();
            if (d.getFullYear() === now.getFullYear() && d.getMonth() === now.getMonth() && d.getDate() === now.getDate()) lit = true;
          }
        }
      }
    }
    return { days: days, lit: lit };
  };
  var registerUser = function(rec, uid, sec, mapKey){
    var keyLower = rec.uniqueId.toLowerCase();
    var prev = cache.byUniqueId[keyLower];
    if (prev) {
      if (!prev.nickname && rec.nickname) prev.nickname = rec.nickname;
      if (!prev.avatarUrl && rec.avatarUrl) prev.avatarUrl = rec.avatarUrl;
      if (rec.streakDays > prev.streakDays) prev.streakDays = rec.streakDays;
      if (rec.streakLitToday) prev.streakLitToday = true;
      rec = prev;
    } else {
      cache.byUniqueId[keyLower] = rec;
    }
    if (uid) cache.byUid[String(uid)] = rec;
    if (sec) cache.bySecUid[String(sec)] = rec;
    if (mapKey && !cache.byUid[String(mapKey)]) cache.byUid[String(mapKey)] = rec;
    if (rec.nickname) {
      var nk = rec.nickname.toLowerCase();
      if (!(nk in cache.byNickname)) {
        cache.byNickname[nk] = rec;
      } else if (cache.byNickname[nk] && cache.byNickname[nk].uniqueId.toLowerCase() !== keyLower) {
        cache.byNickname[nk] = null; // Ambiguous duplicate nickname; never cross-match
      }
    }
  };
  var pushConversation = function(entry){
    if (!entry || cache.conversations.length >= 1500) return;
    var ck = entry.isGroup ? ('g:' + (entry.displayName || '').toLowerCase()) : ('u:' + (entry.username || '').toLowerCase() + '|p:' + (entry.peerUserId || ''));
    if (!ck || ck === 'g:' || ck === 'u:|p:') return;
    var existing = cache.convSeen[ck];
    if (existing) {
      if (!existing.displayName && entry.displayName) existing.displayName = entry.displayName;
      if (!existing.avatarUrl && entry.avatarUrl) existing.avatarUrl = entry.avatarUrl;
      if (entry.streakDays > existing.streakDays) existing.streakDays = entry.streakDays;
      if (entry.streakLitToday) existing.streakLitToday = true;
      return;
    }
    cache.convSeen[ck] = entry;
    cache.conversations.push(entry);
  };
  var walkJson = function(node, depth, budget, parentKey){
    if (!node || typeof node !== 'object' || depth > 7 || budget.n <= 0) return;
    budget.n--;
    if (Array.isArray(node)) {
      var lim = Math.min(node.length, 300);
      for (var i = 0; i < lim && budget.n > 0; i++) walkJson(node[i], depth + 1, budget, null);
      return;
    }
    var uid = node.uid || node.user_id || node.userId;
    var sec = node.sec_uid || node.secUid;
    var uname = node.unique_id || node.uniqueId;
    var nick = node.nickname || node.nickName;
    var st = pickStreak(node);
    if (typeof uname === 'string' && uname.length >= 2) {
      var av = pickAvatar(node.avatar_thumb) || pickAvatar(node.avatarThumb) || pickAvatar(node.avatar_medium) || pickAvatar(node.avatarMedium) || pickAvatar(node.avatar_larger) || pickAvatar(node.avatarLarger) || pickAvatar(node.avatarUri) || pickAvatar(node.avatar);
      registerUser({ uniqueId: uname.trim(), nickname: typeof nick === 'string' ? nick.trim() : '', avatarUrl: av, streakDays: st.days, streakLitToday: st.lit }, uid, sec, parentKey);
    }
    var convId = node.conversation_id || node.conversationId;
    var peerId = node.peerUserId || node.peer_user_id || node.otherUserId || node.other_user_id || node.toUserId || '';
    var isGrp = node.isGroup === true || node.type === 2 || node.conversationType === 2 || node.conversation_type === 2 || (typeof convId === 'string' && convId.indexOf(':2:') !== -1);
    if (convId || peerId || node.coreInfo || node.core_info) {
      var uObj = node.user || node.otherUser || node.peerUser || node.targetUser;
      var cCore = node.coreInfo || node.core_info || {};
      var cName = (typeof cCore.name === 'string' && cCore.name.trim()) || (typeof node.name === 'string' && node.name.trim()) || (uObj && (uObj.nickname || uObj.nickName)) || '';
      var cUser = (uObj && (uObj.uniqueId || uObj.unique_id)) || '';
      var cAv = pickAvatar(cCore.icon) || pickAvatar(node.avatarUrl) || pickAvatar(node.avatar) || (uObj && (pickAvatar(uObj.avatarThumb) || pickAvatar(uObj.avatar_thumb) || pickAvatar(uObj.avatar))) || '';
      if (isGrp && cName) {
        pushConversation({ isGroup: true, username: '', peerUserId: '', displayName: cName, avatarUrl: cAv, streakDays: st.days, streakLitToday: st.lit });
      } else if (cUser || peerId) {
        pushConversation({ isGroup: false, username: cUser ? String(cUser).trim() : '', peerUserId: peerId ? String(peerId) : '', displayName: cName ? String(cName).trim() : '', avatarUrl: cAv, streakDays: st.days, streakLitToday: st.lit });
      }
    }
    var keys = Object.keys(node);
    var kLim = Math.min(keys.length, 250);
    for (var k = 0; k < kLim && budget.n > 0; k++) {
      var kk = keys[k];
      var v = node[kk];
      if (v && typeof v === 'object') walkJson(v, depth + 1, budget, kk);
    }
  };
  var ingestObj = function(obj){
    if (!obj || typeof obj !== 'object') return;
    try { walkJson(obj, 0, { n: 4000 }, null); } catch(e) {}
  };
  var ingestText = function(text){
    if (!text || text.length < 2 || text.length > 3500000) return;
    var c = text.charCodeAt(0);
    if (c !== 123 && c !== 91) return;
    try { ingestObj(JSON.parse(text)); } catch(e) {}
  };
  if (typeof window.fetch === 'function') {
    var origFetch = window.fetch;
    window.fetch = function(){
      var reqUrl = (typeof arguments[0] === 'string') ? arguments[0] : (arguments[0] && arguments[0].url || '');
      var p = origFetch.apply(this, arguments);
      if (urlMatches(reqUrl) && p && typeof p.then === 'function') {
        p.then(function(resp){
          try {
            var ct = resp && resp.headers && resp.headers.get('content-type') || '';
            if (ct.indexOf('json') !== -1 || ct === '') {
              resp.clone().text().then(ingestText).catch(function(){});
            }
          } catch(e) {}
        }).catch(function(){});
      }
      return p;
    };
  }
  if (typeof XMLHttpRequest !== 'undefined') {
    var origOpen = XMLHttpRequest.prototype.open;
    var origSend = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.open = function(m, u){
      this.__skUrl = typeof u === 'string' ? u : '';
      return origOpen.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function(){
      if (urlMatches(this.__skUrl)) {
        this.addEventListener('load', function(){
          try {
            if (this.responseType === 'json' && this.response) {
              ingestObj(this.response);
            } else if (!this.responseType || this.responseType === 'text') {
              ingestText(this.responseText);
            }
          } catch(e) {}
        });
      }
      return origSend.apply(this, arguments);
    };
  }
})();
"""

    @SuppressLint("SetJavaScriptEnabled")
    fun configureForLogin(webView: WebView, userAgent: String = AppConstants.DESKTOP_CHROME_UA) {
        // Software layer bypasses AdrenoVK Dawn Vulkan shader pipeline failures on HyperOS/Android 16+
        // that otherwise render the interactive login WebView completely black.
        webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        webView.setBackgroundColor(Color.WHITE)
        webView.onResume()
        webView.resumeTimers()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = userAgent
            useWideViewPort = true
            loadWithOverviewMode = false
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            mediaPlaybackRequiresUserGesture = true
        }
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun configureForHeadlessAutomation(webView: WebView, userAgent: String, density: Float) {
        webView.onResume()
        webView.resumeTimers()
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = userAgent
            setSupportZoom(false)
            builtInZoomControls = false
            useWideViewPort = false
            loadWithOverviewMode = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        webView.setInitialScale(100)

        // With setInitialScale(100) and useWideViewPort=false, WebView layout pixels map 1:1 to CSS pixels.
        // Use a realistic 1280x700 desktop viewport so TikTok's inbox sidebar (~580px tall) overflows
        // immediately on page 1 (~9 chats) and triggers virtualized infinite-scroll pagination properly.
        val widthPx = 1280
        val heightPx = 700
        webView.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        webView.layout(0, 0, widthPx, heightPx)

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)
        cookieManager.flush()
    }

    fun hasSessionCookieInString(rawCookies: String?): Boolean {
        if (rawCookies.isNullOrBlank()) return false
        return SESSION_COOKIE_REGEX.containsMatchIn(rawCookies)
    }

    fun hasValidSessionCookie(): Boolean {
        return runCatching {
            val cm = CookieManager.getInstance()
            val c1 = cm.getCookie("https://www.tiktok.com").orEmpty()
            val c2 = cm.getCookie("https://tiktok.com").orEmpty()
            hasSessionCookieInString(c1) || hasSessionCookieInString(c2)
        }.getOrDefault(false)
    }

    fun flushCookies() {
        runCatching { CookieManager.getInstance().flush() }
    }

    fun clearAllCookies() {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
    }

    /**
     * Handles non-http(s) custom schemes (snssdk://, intent://, etc.) during TikTok login
     * to prevent ERR_UNKNOWN_URL_SCHEME white-screen crashes, extracting embedded params_url.
     * Returns extracted http(s) URL to reload, or null if simply blocked.
     */
    fun extractFallbackUrlFromCustomScheme(rawUrl: String): String? {
        val key = "params_url="
        val idx = rawUrl.indexOf(key)
        if (idx < 0) return null
        val rest = rawUrl.substring(idx + key.length).substringBefore('&')
        val decoded = runCatching { Uri.decode(rest) }.getOrNull() ?: return null
        return decoded.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    /**
     * Pure URL classifier for headless automation/scanner WebViews.
     * Short-circuits heavy non-essential sub-resources (video/audio streams, web fonts, telemetry
     * beacons) without ever blocking HTML, JS, CSS, IM/user APIs, avatars, or captcha/auth flows.
     */
    internal fun shouldBlockHeadlessUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val trimmed = rawUrl.trim()
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return false
        val scheme = trimmed.substring(0, schemeSep).lowercase()
        if (scheme != "http" && scheme != "https") return false

        // Strip query/fragment before authority+path extraction so unescaped TikTok beacon
        // characters ([, ], {, }, |, spaces) in query params never cause RFC-2396 parse failures.
        val afterScheme = trimmed.substring(schemeSep + 3)
        val noFragment = afterScheme.substringBefore('#')
        val beforeQuery = noFragment.substringBefore('?')
        val slashIdx = beforeQuery.indexOf('/')
        val authority = if (slashIdx >= 0) beforeQuery.substring(0, slashIdx) else beforeQuery
        val path = (if (slashIdx >= 0) beforeQuery.substring(slashIdx) else "").lowercase()

        val hostPort = authority.substringAfterLast('@')
        val host = hostPort.substringBefore(':').lowercase()
        if (host.isEmpty()) return false
        val combined = "$host$path"

        for (keyword in ESSENTIAL_URL_KEYWORDS) {
            if (combined.contains(keyword)) return false
        }

        if (TELEMETRY_HOST_REGEX.matches(host)) {
            return true
        }

        for (marker in PROTECTED_API_PATH_MARKERS) {
            if (path.contains(marker)) return false
        }

        for (ext in BLOCKED_HEADLESS_EXTENSIONS) {
            if (path.endsWith(ext)) return true
        }

        return false
    }

    /**
     * Shared WebViewClient.shouldInterceptRequest filter for headless Scanner and StreakService
     * WebViews. Returns an empty 200 OK CORS-safe response for blocked heavy/telemetry sub-resources
     * or null to let WebView proceed normally.
     */
    fun shouldInterceptHeadlessRequest(request: WebResourceRequest?): WebResourceResponse? {
        if (request == null || request.isForMainFrame) return null
        val url = request.url?.toString() ?: return null
        if (!shouldBlockHeadlessUrl(url)) return null

        val origin = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("origin", ignoreCase = true) }
            ?.value
            ?.takeIf { it.isNotBlank() && it != "null" }

        val headers = if (origin != null) {
            mapOf(
                "Access-Control-Allow-Origin" to origin,
                "Access-Control-Allow-Credentials" to "true",
                "Access-Control-Allow-Methods" to "GET, POST, OPTIONS",
                "Access-Control-Allow-Headers" to "*",
                "Cache-Control" to "public, max-age=86400"
            )
        } else {
            DEFAULT_BLOCKED_HEADERS
        }

        return WebResourceResponse(
            "text/plain",
            "utf-8",
            200,
            "OK",
            headers,
            ByteArrayInputStream(EMPTY_BYTES)
        )
    }

    fun tearDown(webView: WebView?) {
        webView ?: return
        runCatching {
            webView.stopLoading()
            webView.onPause()
            webView.loadUrl("about:blank")
            webView.removeAllViews()
            webView.destroy()
        }
    }
}
