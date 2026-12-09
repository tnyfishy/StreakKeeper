// High-Speed Precision TikTok Streak Automation Script v2
// Fixes & Features:
// - Config passed via window.__skRunCfg JSON (zero escaping/placeholder bugs) + runToken stale-callback guard
// - 65%-step virtualized scroll (35% overlap) + mid-list wrap-around to top so Friend #2..N are never missed
// - Group-safe header detection (never leaks @username from chat message bubbles)
// - DivStreakBadge-safe + SVG-aware strict streak detection (zero message-preview false positives)
// - Robust Draft.js / Lexical / contenteditable input insertion + zero-width space cleanup

(function () {
    var cfg = window.__skRunCfg || {};
    var userName = String(cfg.userName || '').replace(/^@/, '').trim();
    var message = String(cfg.message || '');
    var isGroup = !!cfg.isGroup;
    var skipIfLitToday = !!cfg.skipIfLitToday;
    var runToken = Number(cfg.runToken || 0);

    window.__skAutoRunToken = runToken;

    var isStale = function () {
        return window.__skAutoRunToken !== runToken;
    };

    var found = false;
    var done = false;
    var chatIndex = 0;
    var chatItems = [];
    var maxScrollAttempts = 120;
    var scrollAttempts = 0;
    var bottomRetries = 0;
    var maxBottomRetries = 4;
    var startedMidList = false;
    var wrappedToTop = false;
    var savedScrollTop = 0;
    var checkedRowSigs = {};
    var matchedRowStreak = { days: 0, litToday: false };
    var matchedRowAvatar = '';
    var lastHeaderSig = '';

    var log = function (msg) {
        if (isStale()) return;
        if (typeof StreakApp === 'undefined') {
            console.log(msg);
            return;
        }
        StreakApp.log(msg);
    };

    var reportMeta = function (avatarUrl, streakDays, litToday) {
        if (isStale()) return;
        if (typeof StreakApp !== 'undefined' && typeof StreakApp.onFriendMeta === 'function') {
            try {
                StreakApp.onFriendMeta(runToken, userName, avatarUrl || '', streakDays > 0 ? Math.floor(streakDays) : 0, !!litToday);
            } catch (e) { }
        }
    };

    var reportSuccess = function (note) {
        if (done || isStale()) return;
        done = true;
        log('[RESULT] OK — ' + userName + (note ? ' (' + note + ')' : ''));
        if (typeof StreakApp !== 'undefined') {
            StreakApp.onMessageSent(runToken, userName, true, note || '');
        }
    };

    var reportError = function (err) {
        if (done || isStale()) return;
        done = true;
        log('[RESULT] FAIL — ' + err);
        if (typeof StreakApp !== 'undefined') {
            StreakApp.onMessageSent(runToken, userName, false, err);
        }
    };

    // ── Avatar & Strict Streak Metadata Extraction ───────────────────────────

    var extractAvatar = function (el) {
        if (!el) return '';
        var imgs = el.querySelectorAll('img');
        for (var i = 0; i < imgs.length; i++) {
            var src = imgs[i].currentSrc || imgs[i].getAttribute('src') || '';
            var lower = src.toLowerCase();
            if (src && src.indexOf('http') === 0 && lower.indexOf('streak') === -1 && lower.indexOf('emoji') === -1 && lower.indexOf('flame') === -1) {
                var w = imgs[i].naturalWidth || imgs[i].width || 32;
                if (w >= 20) return src;
            }
        }
        return '';
    };

    var isWarmFlameColor = function (colorStr) {
        if (!colorStr) return false;
        var s = String(colorStr).toLowerCase();
        if (s.indexOf('#fe2c55') !== -1 || s.indexOf('#ff') !== -1 || s.indexOf('#fe') !== -1 || s.indexOf('#f9') !== -1 || s.indexOf('#fa') !== -1 || s.indexOf('#fc') !== -1 || s.indexOf('#fb') !== -1 || s.indexOf('#e9') !== -1 || s.indexOf('orange') !== -1) return true;
        var m = s.match(/rgba?\(\s*(\d+),\s*(\d+),\s*(\d+)/);
        if (m) {
            var r = parseInt(m[1], 10), g = parseInt(m[2], 10), b = parseInt(m[3], 10);
            if (r >= 195 && (r - b) >= 60 && g <= 220) return true;
        }
        return false;
    };

    var isOrangeFlameColor = function (colorStr) {
        if (!colorStr) return false;
        var s = String(colorStr).toLowerCase().trim();
        if (s.indexOf('#fe2c55') !== -1 || s.indexOf('#ff2c55') !== -1) return false;
        if (s.indexOf('orange') !== -1 || s.indexOf('amber') !== -1 || s.indexOf('gold') !== -1) return true;
        var hex = s.match(/^#([0-9a-f]{6})$/);
        if (hex) {
            var r = parseInt(hex[1].slice(0, 2), 16);
            var g = parseInt(hex[1].slice(2, 4), 16);
            var b = parseInt(hex[1].slice(4, 6), 16);
            return r >= 210 && g >= 65 && g <= 220 && b <= 95 && (r - b) >= 110;
        }
        var m = s.match(/rgba?\(\s*(\d+),\s*(\d+),\s*(\d+)/);
        if (m) {
            var rr = parseInt(m[1], 10), gg = parseInt(m[2], 10), bb = parseInt(m[3], 10);
            return rr >= 210 && gg >= 65 && gg <= 220 && bb <= 95 && (rr - bb) >= 110;
        }
        return false;
    };

    var isGrayInactiveColor = function (colorStr) {
        if (!colorStr) return false;
        var m = String(colorStr).toLowerCase().match(/rgba?\(\s*(\d+),\s*(\d+),\s*(\d+)/);
        if (m) {
            var r = parseInt(m[1], 10), g = parseInt(m[2], 10), b = parseInt(m[3], 10);
            if (Math.abs(r - g) <= 20 && Math.abs(g - b) <= 20 && r >= 80 && r <= 215) return true;
        }
        return false;
    };

    var isExplicitStreakAttr = function (el) {
        if (!el) return false;
        var cls = (el.className || '').toString().toLowerCase();
        var e2e = (el.getAttribute && el.getAttribute('data-e2e') || '').toLowerCase();
        var aria = (el.getAttribute && el.getAttribute('aria-label') || '').toLowerCase();
        return cls.indexOf('streak') !== -1 || cls.indexOf('flame') !== -1 ||
            e2e.indexOf('streak') !== -1 || e2e.indexOf('flame') !== -1 ||
            aria.indexOf('streak') !== -1 || aria.indexOf('chuỗi') !== -1;
    };

    var isUnreadOrTimeEl = function (el) {
        if (!el) return true;
        var cls = (el.className || '').toString().toLowerCase();
        var e2e = (el.getAttribute && el.getAttribute('data-e2e') || '').toLowerCase();
        if (cls.indexOf('unread') !== -1 || e2e.indexOf('unread') !== -1) return true;
        if (cls.indexOf('time') !== -1 || e2e.indexOf('time') !== -1) return true;
        if (cls.indexOf('dot') !== -1 || cls.indexOf('reddot') !== -1) return true;
        if (!isExplicitStreakAttr(el) && (cls.indexOf('badge') !== -1 || cls.indexOf('count') !== -1)) return true;
        return false;
    };

    var inspectSvgFlameStatus = function (svgEl) {
        if (!svgEl) return { isFlame: false, isLit: false };
        try {
            var html = (svgEl.outerHTML || '').toLowerCase();
            var cls = (svgEl.className && svgEl.className.baseVal ? svgEl.className.baseVal : String(svgEl.className || '')).toLowerCase();
            var hasFlameKeyword = cls.indexOf('streak') !== -1 || cls.indexOf('flame') !== -1 ||
                html.indexOf('streak') !== -1 || html.indexOf('flame') !== -1;
            var hasWarmStop = false;
            var stops = svgEl.querySelectorAll('stop');
            for (var s = 0; s < stops.length; s++) {
                if (isWarmFlameColor(stops[s].getAttribute('stop-color') || '')) { hasWarmStop = true; break; }
            }
            var fillAttr = svgEl.getAttribute('fill') || '';
            var paths = svgEl.querySelectorAll('path');
            var circles = svgEl.querySelectorAll('circle');
            if (!hasFlameKeyword && !hasWarmStop && circles.length > 0 && paths.length === 0) return { isFlame: false, isLit: false };
            var pathWarm = isWarmFlameColor(fillAttr);
            var pathOrange = isOrangeFlameColor(fillAttr);
            for (var p = 0; p < paths.length; p++) {
                var pf = paths[p].getAttribute('fill') || '';
                if (isWarmFlameColor(pf)) pathWarm = true;
                if (isOrangeFlameColor(pf)) pathOrange = true;
            }
            var compColor = '';
            try { compColor = window.getComputedStyle(svgEl).color || ''; } catch (e) { }
            var isLit = hasWarmStop || pathWarm || isWarmFlameColor(compColor);
            var isFlame = hasFlameKeyword || hasWarmStop || ((pathOrange || isOrangeFlameColor(compColor)) && paths.length >= 1 && paths.length <= 4 && circles.length === 0);
            return { isFlame: isFlame, isLit: isLit };
        } catch (e) {
            return { isFlame: false, isLit: false };
        }
    };

    var extractStreakDom = function (root) {
        var res = { days: 0, litToday: false };
        if (!root) return res;

        // Strategy A: Explicit streak/flame/chuỗi attributes
        var els = root.querySelectorAll('[data-e2e*="streak" i], [class*="streak" i], [class*="Streak"], [class*="flame" i], [class*="Flame"], [aria-label*="streak" i], [aria-label*="chuỗi" i]');
        for (var i = 0; i < els.length; i++) {
            var el = els[i];
            if (isUnreadOrTimeEl(el)) continue;
            var txt = (el.textContent || '').trim() || (el.getAttribute ? (el.getAttribute('aria-label') || '').trim() : '');
            if (!txt || /\d+:\d+/.test(txt) || /[\/\-]/.test(txt)) continue;
            var m = txt.match(/^\D*(\d{1,4})\D*$/);
            if (m) {
                var days = parseInt(m[1], 10);
                if (days > 0 && days < 10000) {
                    res.days = days;
                    var cls = (el.className || '').toString().toLowerCase();
                    var html = (el.innerHTML || '').toLowerCase();
                    var col = '';
                    try { col = window.getComputedStyle(el).color || ''; } catch (e) { }
                    var svgCheck = inspectSvgFlameStatus(el.querySelector('svg'));
                    var inactive = cls.indexOf('gray') !== -1 || cls.indexOf('grey') !== -1 ||
                        cls.indexOf('inactive') !== -1 || cls.indexOf('expire') !== -1 ||
                        cls.indexOf('dim') !== -1 || cls.indexOf('pending') !== -1 ||
                        cls.indexOf('freeze') !== -1 || cls.indexOf('unlit') !== -1 ||
                        txt.indexOf('\u23F3') !== -1 || html.indexOf('hourglass') !== -1 ||
                        (!svgCheck.isLit && isGrayInactiveColor(col));
                    res.litToday = !inactive && (
                        cls.indexOf('active') !== -1 || cls.indexOf('lit') !== -1 ||
                        svgCheck.isLit || isWarmFlameColor(col) || isWarmFlameColor(html)
                    );
                    return res;
                }
            }
        }

        // Strategy B: Explicit streak/flame <img> paired with integer count
        var imgs = root.querySelectorAll('img');
        for (var j = 0; j < imgs.length; j++) {
            var src = (imgs[j].getAttribute('src') || '').toLowerCase();
            var alt = (imgs[j].getAttribute('alt') || '').toLowerCase();
            if (src.indexOf('streak') !== -1 || src.indexOf('flame') !== -1 || alt.indexOf('streak') !== -1 || alt.indexOf('chuỗi') !== -1) {
                var p = imgs[j].parentElement;
                if (p && !isUnreadOrTimeEl(p)) {
                    var pTxt = (p.textContent || '').trim();
                    if (/^\d{1,4}$/.test(pTxt)) {
                        var dNum = parseInt(pTxt, 10);
                        if (dNum > 0 && dNum < 10000) {
                            res.days = dNum;
                            res.litToday = src.indexOf('gray') === -1 && src.indexOf('grey') === -1 && src.indexOf('inactive') === -1 && src.indexOf('freeze') === -1;
                            return res;
                        }
                    }
                }
            }
        }

        // Strategy C: Inline orange/gradient flame <svg> paired with standalone integer
        var svgs = root.querySelectorAll('svg');
        for (var s = 0; s < svgs.length; s++) {
            var svg = svgs[s];
            var parent = svg.parentElement;
            if (!parent || isUnreadOrTimeEl(parent)) continue;
            var parentTxt = (parent.textContent || '').trim();
            if (!/^\d{1,4}$/.test(parentTxt)) continue;
            var svgInfo = inspectSvgFlameStatus(svg);
            if (svgInfo.isFlame) {
                var svgDays = parseInt(parentTxt, 10);
                if (svgDays > 0 && svgDays < 10000) {
                    res.days = svgDays;
                    res.litToday = svgInfo.isLit;
                    return res;
                }
            }
        }
        return res;
    };

    var parseStrictPositiveDays = function (val) {
        if (typeof val === 'number' && val > 0 && val < 10000 && Math.floor(val) === val) return val;
        if (typeof val === 'string' && /^\d{1,4}$/.test(val.trim())) {
            var n = parseInt(val.trim(), 10);
            if (n > 0 && n < 10000) return n;
        }
        return 0;
    };

    var extractStreakObj = function (obj) {
        var res = { days: 0, litToday: false };
        if (!obj || typeof obj !== 'object') return res;

        var directDays = parseStrictPositiveDays(
            obj.streakDays || obj.streak_days || obj.streakCount || obj.streak_count || obj.continuousDays || obj.consecutiveDays
        );
        if (directDays > 0) res.days = directDays;

        var st = obj.streak || obj.streakInfo || obj.streak_info || obj.petStreak || obj.streakData;
        if (st && typeof st === 'object') {
            var raw = parseStrictPositiveDays(
                st.streakDays || st.streak_days || st.streakCount || st.streak_count || st.continuousDays || st.days || st.count
            );
            if (raw > 0) res.days = raw;

            if (res.days > 0) {
                if (st.isLitToday === true || st.hasSentToday === true || st.isActiveToday === true || st.status === 1 || st.streakStatus === 1) {
                    res.litToday = true;
                } else if (st.lastUpdateTime || st.last_update_time) {
                    var ts = Number(st.lastUpdateTime || st.last_update_time);
                    if (ts > 0) {
                        if (ts < 1e12) ts *= 1000;
                        var d = new Date(ts), now = new Date();
                        if (d.getFullYear() === now.getFullYear() && d.getMonth() === now.getMonth() && d.getDate() === now.getDate()) {
                            res.litToday = true;
                        }
                    }
                }
            }
        }
        return res;
    };

    var inspectFiberRow = function (item) {
        try {
            var key = Object.keys(item).find(function (k) {
                return k.startsWith('__reactFiber$') || k.startsWith('__reactProps$') || k.startsWith('__reactInternalInstance$');
            });
            if (!key) return null;
            var netCache = window.__skNetCache;
            var node = item[key];
            for (var depth = 0; depth < 16 && node; depth++) {
                var props = node.memoizedProps || node;
                if (props && typeof props === 'object') {
                    var list = [props.conversation, props.conv, props.chat, props.item, props.data, props.user, props.otherUser, props];
                    for (var c = 0; c < list.length; c++) {
                        var obj = list[c];
                        if (!obj || typeof obj !== 'object') continue;
                        var uObj = obj.user || obj.otherUser || obj.peerUser || obj;
                        var peerId = obj.peerUserId || obj.peer_user_id || obj.otherUserId || obj.toUserId || uObj.uid || uObj.id || '';
                        var peerSec = obj.secUid || obj.peerSecUid || uObj.secUid || uObj.sec_uid || '';
                        var netUser = (netCache && peerId && netCache.byUid && netCache.byUid[String(peerId)]) ||
                            (netCache && peerSec && netCache.bySecUid && netCache.bySecUid[String(peerSec)]) || null;
                        var uid = uObj.uniqueId || uObj.unique_id || obj.uniqueId || obj.unique_id || (netUser && netUser.uniqueId) || '';
                        var nick = uObj.nickname || uObj.nickName || obj.nickname || obj.nickName || obj.name || (obj.coreInfo && obj.coreInfo.name) || (netUser && netUser.nickname) || '';
                        var isGrp = obj.isGroup === true || obj.type === 2 || obj.conversationType === 2 || obj.conversation_type === 2 || (typeof obj.conversationId === 'string' && obj.conversationId.indexOf(':2:') !== -1);
                        var st = extractStreakObj(obj);
                        if (st.days === 0 && uObj !== obj) st = extractStreakObj(uObj);
                        if (netUser) {
                            if (netUser.streakDays > st.days) st.days = netUser.streakDays;
                            if (netUser.streakLitToday && st.days > 0) st.litToday = true;
                        }
                        if ((isGrp && nick) || (!isGrp && uid)) {
                            return { username: String(uid), displayName: String(nick), isGroup: isGrp, streak: st };
                        }
                    }
                }
                node = node.return;
            }
        } catch (e) { }
        return null;
    };

    // Checks open chat panel to see if today's streak is ALREADY lit today (strictly avoids false positives on old HH:mm timestamps or user chat text)
    var detectAlreadyLitTodayInChat = function () {
        if (matchedRowStreak.litToday && matchedRowStreak.days > 0) {
            return true;
        }
        var header = getHeader();
        var hStreak = extractStreakDom(header);
        if (hStreak.days > matchedRowStreak.days) matchedRowStreak.days = hStreak.days;
        if (hStreak.litToday && hStreak.days > 0) {
            matchedRowStreak.litToday = true;
            return true;
        }

        var chatMain = document.querySelector('[data-e2e*="chat-main"], [class*="ChatMain"], [class*="MessageList"], [class*="DivChatMain"]');
        if (!chatMain) return false;

        // Require an EXPLICIT "Today" / "Hôm nay" divider as the latest date divider (NEVER bare HH:mm from a past day!)
        var timeLabels = chatMain.querySelectorAll('[class*="Time"], [class*="time"], [data-e2e*="time"]');
        var todayDividerEl = null;
        for (var i = timeLabels.length - 1; i >= 0; i--) {
            var t = (timeLabels[i].textContent || '').trim();
            if (/^(today|hôm nay)(\s+\d{1,2}:\d{2}(\s*(am|pm))?)?$/i.test(t)) {
                todayDividerEl = timeLabels[i];
                break;
            }
            if (/(yesterday|hôm qua|202\d|\b(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec|thg|tháng)\b|\d{1,2}\/\d{1,2})/i.test(t)) {
                break;
            }
        }

        if (!todayDividerEl) return false;

        // Check system/streak notice elements AFTER today's explicit divider (never user message text!)
        var sysNotices = chatMain.querySelectorAll('[class*="System"], [class*="Notice"], [class*="Streak"], [data-e2e*="system"]');
        for (var n = sysNotices.length - 1; n >= 0; n--) {
            var notice = sysNotices[n];
            if ((todayDividerEl.compareDocumentPosition(notice) & Node.DOCUMENT_POSITION_FOLLOWING) === 0) continue;
            var nt = (notice.textContent || '').trim();
            if (/(streak|chuỗi).*(day|ngày|keep|giữ|alive|extended|tăng|lit)/i.test(nt) ||
                /(\d+)\s*(day|ngày)\s*(streak|chuỗi)/i.test(nt)) {
                matchedRowStreak.litToday = true;
                return true;
            }
        }

        // Check confirmed self-sent bubble strictly AFTER explicit Today divider
        var chatRect = chatMain.getBoundingClientRect();
        if (chatRect && chatRect.width > 100) {
            var bubbles = chatMain.querySelectorAll('[data-e2e*="chat-item"], [class*="MessageItem"], [class*="ChatItem"], [class*="TextContainer"]');
            var checkStart = Math.max(0, bubbles.length - 6);
            for (var b = bubbles.length - 1; b >= checkStart; b--) {
                var el = bubbles[b];
                if ((todayDividerEl.compareDocumentPosition(el) & Node.DOCUMENT_POSITION_FOLLOWING) === 0) {
                    continue;
                }
                var r = el.getBoundingClientRect();
                var centerX = r.left + r.width / 2;
                var cls = (el.className || '').toString().toLowerCase();
                if (r.width > 10 && (centerX > chatRect.left + chatRect.width * 0.58 || cls.indexOf('self') !== -1 || cls.indexOf('sender') !== -1)) {
                    matchedRowStreak.litToday = true;
                    return true;
                }
            }
        }
        return false;
    };

    // ── Chat Discovery & Group-Safe Header Helpers ───────────────────────────

    var filterValidRows = function (nodeList) {
        var valid = [];
        for (var i = 0; i < nodeList.length; i++) {
            var el = nodeList[i];
            var h = el.offsetHeight || (el.getBoundingClientRect ? el.getBoundingClientRect().height : 0);
            var txt = (el.innerText || el.textContent || '').trim();
            if (h >= 34 && h <= 240 && (txt.length > 0 || el.querySelector('img'))) {
                valid.push(el);
            }
        }
        return valid;
    };

    var findChatItems = function () {
        var selectors = [
            "[data-e2e='dm-new-conversation-item']",
            "[data-e2e*='dm-new-conversation-item']",
            "[data-e2e*='conversation-item']",
            "[data-e2e='chat-list-item']",
            "[data-e2e*='chat-list-item']",
            "[data-e2e*='chat-item']",
            "[class*='LiInboxItem']",
            "[class*='DivItemWrapper']",
            "[class*='ConversationItem']",
            "[class*='conversation-item']",
            "a[href*='/messages/']"
        ];
        for (var i = 0; i < selectors.length; i++) {
            try {
                var raw = document.querySelectorAll(selectors[i]);
                if (raw.length > 0) {
                    var rows = filterValidRows(raw);
                    if (rows.length > 0) return rows;
                }
            } catch (e) { }
        }
        return [];
    };

    var findChatListContainer = function () {
        var rows = chatItems.length > 0 ? chatItems : findChatItems();
        var bestOverflow = null;
        var bestOverflowRange = 0;
        var firstAutoContainer = null;
        var bestFallback = null;
        var bestFallbackRange = 0;
        if (rows.length > 0) {
            var parent = rows[0].parentElement;
            while (parent && parent !== document.body && parent !== document.documentElement) {
                var ch = parent.clientHeight || 0;
                var sh = parent.scrollHeight || 0;
                var range = sh - ch;
                if (ch > 100) {
                    var style = null;
                    try { style = window.getComputedStyle(parent); } catch (e) { }
                    var ov = style ? (style.overflowY || style.overflow || '') : '';
                    if (ov === 'auto' || ov === 'scroll' || ov === 'overlay') {
                        if (!firstAutoContainer) firstAutoContainer = parent;
                        if (range > bestOverflowRange) {
                            bestOverflow = parent;
                            bestOverflowRange = range;
                        }
                    } else if (range > 5 && range > bestFallbackRange) {
                        bestFallback = parent;
                        bestFallbackRange = range;
                    }
                }
                parent = parent.parentElement;
            }
        }
        if (bestOverflow) return bestOverflow;
        if (firstAutoContainer) return firstAutoContainer;
        if (bestFallback) return bestFallback;

        var candidates = document.querySelectorAll('[class*="ChatList"], [class*="chatList"], [class*="ConversationList"], [class*="conversation-list"], [data-e2e*="chat-list"], [data-e2e*="conversation-list"]');
        for (var i = 0; i < candidates.length; i++) {
            if ((candidates[i].scrollHeight || 0) > (candidates[i].clientHeight || 0) + 10) return candidates[i];
        }
        return null;
    };

    var isPreviewOrNoiseEl = function (el) {
        if (!el) return true;
        if (isUnreadOrTimeEl(el)) return true;
        var cls = (el.className || '').toString().toLowerCase();
        var e2e = (el.getAttribute && el.getAttribute('data-e2e') || '').toLowerCase();
        return cls.indexOf('preview') !== -1 || cls.indexOf('extract') !== -1 ||
            cls.indexOf('message') !== -1 || cls.indexOf('desc') !== -1 ||
            e2e.indexOf('extract') !== -1 || e2e.indexOf('preview') !== -1;
    };

    // Accepts ONLY genuine profile links (/@username or /@username/?...), NEVER shared video/photo/live links!
    var extractProfileUsernameFromHref = function (href) {
        if (!href) return '';
        var m = String(href).trim().match(/\/@([^\/?#]+)\/?(?:[?#].*)?$/);
        return m && m[1] ? m[1] : '';
    };

    var findRowProfileUsername = function (item) {
        if (!item) return '';
        var links = item.querySelectorAll('a[href*="/@"]');
        for (var i = 0; i < links.length; i++) {
            var linkEl = links[i];
            if (isPreviewOrNoiseEl(linkEl) || (linkEl.parentElement && isPreviewOrNoiseEl(linkEl.parentElement))) {
                continue;
            }
            var u = extractProfileUsernameFromHref(linkEl.getAttribute('href') || '');
            if (u) return u;
        }
        return '';
    };

    var buildRowSig = function (item) {
        if (!item) return '';
        var profileUser = findRowProfileUsername(item);
        if (profileUser) return 'pu:' + profileUser.toLowerCase();
        var txt = (item.innerText || item.textContent || '').replace(/\s+/g, ' ').trim().substring(0, 72);
        return 'tx:' + txt.toLowerCase();
    };

    var getHeader = function () {
        return document.querySelector('[data-e2e="chat-header"]') ||
            document.querySelector('[data-e2e*="chat-header"]') ||
            document.querySelector('[class*="ChatHeader"]') ||
            document.querySelector('[class*="chatHeader"]') ||
            document.querySelector('[class*="DivChatHeader"]');
    };

    var getHeaderSig = function () {
        var h = getHeader();
        if (!h) return '';
        var a = h.querySelector('a[href*="/@"]');
        return (a ? (a.getAttribute('href') || '') : '') + '|' + (h.textContent || '').trim().substring(0, 70);
    };

    var isInsideMessageBody = function (el) {
        if (!el || !el.closest) return false;
        return !!(
            el.closest('[data-e2e*="chat-main"]') ||
            el.closest('[data-e2e*="message-list"]') ||
            el.closest('[data-e2e*="chat-item"]') ||
            el.closest('[class*="ChatMain"]') ||
            el.closest('[class*="MessageList"]') ||
            el.closest('[class*="MessageItem"]')
        );
    };

    var findCurrentChatUsername = function () {
        var header = getHeader();
        if (!header) return '';
        var hLinks = header.querySelectorAll('a[href*="/@"]');
        for (var h = 0; h < hLinks.length; h++) {
            var hu = extractProfileUsernameFromHref(hLinks[h].getAttribute('href') || '');
            if (hu) return hu;
        }
        if (header.parentElement) {
            var pLinks = header.parentElement.querySelectorAll('a[href*="/@"]');
            for (var i = 0; i < pLinks.length; i++) {
                if (!isInsideMessageBody(pLinks[i]) && !pLinks[i].closest('[data-e2e*="conversation-item"]') && !pLinks[i].closest('nav')) {
                    var pu = extractProfileUsernameFromHref(pLinks[i].getAttribute('href') || '');
                    if (pu) return pu;
                }
            }
        }
        return '';
    };

    var findCurrentChatGroupName = function () {
        var header = getHeader();
        if (!header) return '';
        var hLinks = header.querySelectorAll('a[href*="/@"]');
        for (var i = 0; i < hLinks.length; i++) {
            if (extractProfileUsernameFromHref(hLinks[i].getAttribute('href') || '')) return '';
        }
        return (header.innerText || header.textContent || '').trim();
    };

    var isTargetUser = function (currentName) {
        if (!currentName || !userName) return false;
        var b = userName.toLowerCase().trim();
        if (!isGroup) {
            return currentName.toLowerCase().trim() === b;
        }
        // Strict line-exact match for groups so "Team" never collides with "Team Dev"
        var lines = String(currentName).split('\n').map(function (s) { return s.toLowerCase().trim(); }).filter(Boolean);
        for (var i = 0; i < lines.length; i++) {
            if (lines[i] === b) return true;
        }
        return false;
    };

    // ── Robust Message Typing & Sending (Draft.js + Lexical + contenteditable) ─

    var findMessageInput = function () {
        return document.querySelector('[class*="DraftEditor-editorContainer"] [contenteditable="true"]') ||
            document.querySelector('[class*="DraftEditor-root"] [contenteditable="true"]') ||
            document.querySelector('[data-e2e*="message-input"] [contenteditable="true"]') ||
            document.querySelector('div[contenteditable="true"][role="textbox"]') ||
            document.querySelector('div[contenteditable="true"]');
    };

    var findDraftEditor = function (messageInput) {
        var key = Object.keys(messageInput).find(function (k) {
            return k.startsWith('__reactFiber$') || k.startsWith('__reactInternalInstance$');
        });
        if (!key) return null;
        var cur = messageInput[key];
        while (cur) {
            if (cur.stateNode && cur.stateNode.editor) return cur.stateNode;
            cur = cur.return;
        }
        return null;
    };

    var cleanEditableText = function (el) {
        return (el && el.textContent ? el.textContent : '').replace(/[\u200B\uFEFF\u00A0]/g, '').trim();
    };

    var typeAndSend = function (messageInput) {
        if (done || isStale()) return;
        var draftEditor = findDraftEditor(messageInput);

        var findSendButton = function () {
            var composerScope = messageInput.closest('[data-e2e*="chat-bottom"], [class*="ChatBottom"], [class*="InputContainer"], [class*="EditorContainer"], form') || document;
            return composerScope.querySelector('[data-e2e="message-send"]') ||
                composerScope.querySelector('[data-e2e*="send-button"]') ||
                composerScope.querySelector('[data-e2e*="send-msg"]') ||
                composerScope.querySelector('[data-e2e*="send" i]') ||
                composerScope.querySelector('button[type="submit"]') ||
                document.querySelector('[data-e2e="message-send"]') ||
                document.querySelector('[data-e2e*="send-button"]');
        };

        var dispatchSend = function () {
            if (done || isStale()) return;

            // Verify message actually landed in editor before sending; fallback to execCommand + beforeinput if paste was ignored
            if (cleanEditableText(messageInput).length === 0) {
                try {
                    messageInput.focus();
                    var sel = window.getSelection();
                    var range = document.createRange();
                    range.selectNodeContents(messageInput);
                    range.collapse(false);
                    sel.removeAllRanges();
                    sel.addRange(range);
                    var ok = document.execCommand('insertText', false, message);
                    if (!ok || cleanEditableText(messageInput).length === 0) {
                        messageInput.dispatchEvent(new InputEvent('beforeinput', { bubbles: true, cancelable: true, inputType: 'insertText', data: message }));
                    }
                } catch (e) { }
            }

            // NEVER click send or report false success if text failed to enter the input box!
            if (cleanEditableText(messageInput).length === 0) {
                reportError('Failed to type message into input');
                return;
            }

            var isSendButtonReady = function (btn) {
                if (!btn) return false;
                if (btn.disabled) return false;
                if (btn.hasAttribute && btn.hasAttribute('disabled')) return false;
                var ariaDisabled = btn.getAttribute && btn.getAttribute('aria-disabled');
                if (ariaDisabled && String(ariaDisabled).trim().toLowerCase() === 'true') return false;
                return true;
            };

            var dispatchEnterToActiveInput = function () {
                var targetInput = (messageInput && messageInput.isConnected) ? messageInput : (findMessageInput() || messageInput);
                if (!targetInput) return;
                targetInput.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
                targetInput.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
            };

            var executeSendAction = function (sendBtn) {
                if (done || isStale()) return;
                var usedBtn = false;
                if (isSendButtonReady(sendBtn)) {
                    usedBtn = true;
                    sendBtn.click();
                } else {
                    dispatchEnterToActiveInput();
                }

                var started = Date.now();
                var retriedEnter = false;
                var confirmClear = function () {
                    if (done || isStale()) return;
                    // Handle React unmounting/replacing the composer node after send
                    var activeInput = (messageInput && messageInput.isConnected) ? messageInput : findMessageInput();
                    var rem = activeInput ? cleanEditableText(activeInput) : '';
                    if (rem.length === 0) {
                        var hAvatar = matchedRowAvatar || extractAvatar(getHeader());
                        reportMeta(hAvatar, matchedRowStreak.days, true);
                        reportSuccess('');
                        return;
                    }
                    var elapsed = Date.now() - started;
                    if (usedBtn && !retriedEnter && elapsed >= 420) {
                        retriedEnter = true;
                        dispatchEnterToActiveInput();
                    }
                    if (elapsed >= 1200) {
                        reportError('Message remained in input box after send attempt');
                        return;
                    }
                    setTimeout(confirmClear, 55);
                };
                setTimeout(confirmClear, 90);
            };

            var sendBtn = findSendButton();
            if (isSendButtonReady(sendBtn)) {
                executeSendAction(sendBtn);
            } else {
                // Allow a brief 120ms settle for React/Draft.js to clear aria-disabled on slower devices before Enter fallback
                setTimeout(function () {
                    if (done || isStale()) return;
                    executeSendAction(findSendButton());
                }, 120);
            }
        };

        if (draftEditor) {
            try { draftEditor.focus(); } catch (e) { messageInput.focus(); }
            setTimeout(function () {
                if (done || isStale()) return;
                try {
                    var dt = new DataTransfer();
                    dt.setData('text/plain', message);
                    var ev = new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt });
                    draftEditor._onPaste(ev);
                } catch (e) { }
                setTimeout(dispatchSend, 100);
            }, 55);
        } else {
            messageInput.click();
            messageInput.focus();
            setTimeout(function () {
                if (done || isStale()) return;
                try {
                    var sel = window.getSelection();
                    var range = document.createRange();
                    range.selectNodeContents(messageInput);
                    range.collapse(false);
                    sel.removeAllRanges();
                    sel.addRange(range);
                    var inserted = document.execCommand('insertText', false, message);
                    if (!inserted || cleanEditableText(messageInput).length === 0) {
                        var inputEv = new InputEvent('beforeinput', {
                            bubbles: true,
                            cancelable: true,
                            inputType: 'insertText',
                            data: message
                        });
                        messageInput.dispatchEvent(inputEv);
                    }
                } catch (e) { }
                setTimeout(dispatchSend, 100);
            }, 55);
        }
    };

    var handleMatchedOpenChat = function () {
        if (done || isStale()) return;
        var headerAvatar = matchedRowAvatar || extractAvatar(getHeader());
        var headerStreak = extractStreakDom(getHeader());
        if (headerStreak.days > matchedRowStreak.days) matchedRowStreak.days = headerStreak.days;
        if (headerStreak.litToday) matchedRowStreak.litToday = true;

        if (skipIfLitToday && detectAlreadyLitTodayInChat()) {
            log('[SKIP-STREAK] Đã có chuỗi hôm nay cho ' + userName + ' (' + matchedRowStreak.days + ' ngày)');
            reportMeta(headerAvatar, matchedRowStreak.days, true);
            reportSuccess('ALREADY_STREAK_TODAY');
            return;
        }

        var started = Date.now();
        var waitInput = function () {
            if (done || isStale()) return;
            var input = findMessageInput();
            if (input) {
                typeAndSend(input);
                return;
            }
            if (Date.now() - started >= 1400) {
                reportError('Message input not found');
                return;
            }
            setTimeout(waitInput, 45);
        };
        waitInput();
    };

    var waitForHeaderChange = function (prevSig, startedAt, onReady) {
        if (done || isStale()) return;
        var sig = getHeaderSig();
        if (sig && sig !== prevSig) {
            onReady();
            return;
        }
        if (Date.now() - startedAt >= 800) {
            onReady();
            return;
        }
        setTimeout(function () { waitForHeaderChange(prevSig, startedAt, onReady); }, 40);
    };

    var scrollAndRetry = function () {
        if (done || isStale()) return;
        scrollAttempts++;
        if (scrollAttempts > maxScrollAttempts) {
            reportError('User not found in chat list');
            return;
        }
        var container = findChatListContainer();
        if (!container) {
            reportError('User not found in chat list');
            return;
        }

        if (savedScrollTop > container.scrollTop + 20) {
            container.scrollTop = savedScrollTop;
        }

        var prevScrollTop = container.scrollTop;
        var prevScrollHeight = container.scrollHeight;
        // 65% viewport step (35% overlap) guarantees virtualized chats are NEVER jumped over!
        var step = Math.max(200, Math.floor(container.clientHeight * 0.65));
        container.scrollTop = prevScrollTop + step;
        savedScrollTop = container.scrollTop;

        try {
            container.dispatchEvent(new Event('scroll', { bubbles: true }));
            container.dispatchEvent(new WheelEvent('wheel', { deltaY: step, bubbles: true }));
        } catch (e) { }

        var atBottom = container.scrollTop <= prevScrollTop + 2 ||
            (container.scrollTop + container.clientHeight >= container.scrollHeight - 24);
        if (atBottom && chatItems.length > 0) {
            try {
                var lastRow = chatItems[chatItems.length - 1];
                if (lastRow && lastRow.scrollIntoView) lastRow.scrollIntoView({ block: 'end' });
            } catch (e) { }
        }

        var waitMs = atBottom ? 950 : 340;
        var startedAt = Date.now();
        var pollScroll = function () {
            if (done || isStale()) return;
            var moved = container.scrollTop > prevScrollTop + 2;
            var grew = container.scrollHeight > prevScrollHeight + 20;
            var elapsed = Date.now() - startedAt;

            if (grew && !moved) {
                container.scrollTop = prevScrollTop + step;
                savedScrollTop = container.scrollTop;
                moved = container.scrollTop > prevScrollTop + 2;
            }

            if ((moved && elapsed >= 220) || elapsed >= waitMs) {
                chatItems = findChatItems();
                if (!moved && !grew) {
                    // If we started mid-list (e.g. Friend #2 after Friend #1 was at bottom), wrap once to top!
                    if (startedMidList && !wrappedToTop) {
                        wrappedToTop = true;
                        bottomRetries = 0;
                        savedScrollTop = 0;
                        container.scrollTop = 0;
                        try { container.dispatchEvent(new Event('scroll', { bubbles: true })); } catch (e) { }
                        setTimeout(function () {
                            if (done || isStale()) return;
                            chatItems = findChatItems();
                            chatIndex = 0;
                            checkNextChat();
                        }, 260);
                        return;
                    }
                    bottomRetries++;
                    if (bottomRetries >= maxBottomRetries) {
                        reportError('User not found in chat list');
                        return;
                    }
                    setTimeout(scrollAndRetry, 650);
                    return;
                }
                bottomRetries = 0;
                chatIndex = 0;
                checkNextChat();
                return;
            }
            setTimeout(pollScroll, 65);
        };
        setTimeout(pollScroll, 100);
    };

    var checkNextChat = function () {
        if (found || done || isStale()) return;
        if (chatIndex >= chatItems.length) {
            scrollAndRetry();
            return;
        }

        var item = chatItems[chatIndex];
        chatIndex++;

        if (!item || !item.isConnected) {
            setTimeout(checkNextChat, 0);
            return;
        }

        var rowSig = buildRowSig(item);
        if (rowSig && checkedRowSigs[rowSig]) {
            setTimeout(checkNextChat, 0);
            return;
        }

        // Fast path 1: Authoritative React Fiber match (0ms, immune to preview @mentions/video links!)
        var fiber = inspectFiberRow(item);
        if (fiber) {
            if (rowSig) checkedRowSigs[rowSig] = true;
            if (fiber.isGroup === isGroup) {
                var candidate = isGroup ? fiber.displayName : fiber.username;
                if (isTargetUser(candidate)) {
                    found = true;
                    matchedRowAvatar = extractAvatar(item);
                    matchedRowStreak = fiber.streak.days > 0 ? fiber.streak : extractStreakDom(item);
                    var prevF = getHeaderSig();
                    item.click();
                    waitForHeaderChange(prevF, Date.now(), handleMatchedOpenChat);
                    return;
                }
            }
            setTimeout(checkNextChat, 0);
            return;
        }

        // Fast path 2: Strict non-preview profile link match (rejects /@user/video/ and preview mentions)
        var profileUser = findRowProfileUsername(item);
        if (profileUser) {
            if (rowSig) checkedRowSigs[rowSig] = true;
            if (!isGroup && isTargetUser(profileUser)) {
                found = true;
                matchedRowAvatar = extractAvatar(item);
                matchedRowStreak = extractStreakDom(item);
                var prevS = getHeaderSig();
                item.click();
                waitForHeaderChange(prevS, Date.now(), handleMatchedOpenChat);
                return;
            }
            setTimeout(checkNextChat, 0);
            return;
        }

        // Fallback: click row and wait adaptively for header update
        var container = findChatListContainer();
        if (container) savedScrollTop = Math.max(savedScrollTop, container.scrollTop);
        var prevSig = lastHeaderSig || getHeaderSig();
        item.click();
        waitForHeaderChange(prevSig, Date.now(), function () {
            if (done || isStale()) return;
            if (rowSig) checkedRowSigs[rowSig] = true;
            lastHeaderSig = getHeaderSig();
            var curName = isGroup ? findCurrentChatGroupName() : findCurrentChatUsername();
            if (isTargetUser(curName)) {
                found = true;
                matchedRowAvatar = extractAvatar(item);
                matchedRowStreak = extractStreakDom(item);
                handleMatchedOpenChat();
                return;
            }
            setTimeout(checkNextChat, 15);
        });
    };

    var hasCaptchaWall = function () {
        try {
            return !!document.querySelector('[id*="captcha" i], [class*="captcha" i], [data-e2e*="captcha" i]');
        } catch (e) {
            return false;
        }
    };

    var init = function () {
        try {
            if (!userName) {
                reportError('Target username/group is empty');
                return;
            }
            if (hasCaptchaWall()) {
                reportError('TikTok yêu cầu xác minh Captcha');
                return;
            }

            // Already open on target chat? Act immediately (0ms)!
            var preOpen = isGroup ? findCurrentChatGroupName() : findCurrentChatUsername();
            if (preOpen && isTargetUser(preOpen)) {
                found = true;
                handleMatchedOpenChat();
                return;
            }

            var startedAt = Date.now();
            var waitReady = function () {
                if (done || isStale()) return;
                if (hasCaptchaWall()) {
                    reportError('TikTok yêu cầu xác minh Captcha');
                    return;
                }
                chatItems = findChatItems();
                if (chatItems.length > 0) {
                    var c = findChatListContainer();
                    if (c && c.scrollTop > 20) {
                        startedMidList = true;
                        savedScrollTop = c.scrollTop;
                    }
                    checkNextChat();
                    return;
                }
                if (Date.now() - startedAt >= 10000) {
                    reportError('No chat items found after 10s wait');
                    return;
                }
                setTimeout(waitReady, 120);
            };
            waitReady();
        } catch (e) {
            reportError('Error: ' + e.message);
        }
    };

    init();
})();
