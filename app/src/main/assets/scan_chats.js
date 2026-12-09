// High-Accuracy Multi-Layer TikTok Inbox Chat Scanner v2
// Layers:
//   0) Passive fetch/XHR JSON sniffer cache (window.__skNetCache)
//   1) Deep React Fiber + Hooks (memoizedState) + Map/Object/Array Store Crawler
//   2) Strict Multi-Strategy DOM Streak Extractor (class/e2e + img + inline flame SVG; zero preview false positives)
//   3) Enriching Upsert Cache (never drops improved displayName/avatarUrl/streakDays/litToday)
//   4) Already-Open Row 0 capture + Group-safe Header Disambiguation + Retry-before-scroll
//   5) Precision 60%-step Virtualized Scroll with IntersectionObserver bounce & session-token cancellation

(function () {
    var sessionId = (typeof window.__skScanSessionId === 'number') ? window.__skScanSessionId : 0;
    var isStaleSession = function () {
        return typeof window.__skScanSessionId === 'number' && window.__skScanSessionId !== sessionId;
    };

    var maxScrollAttempts = 320;
    var maxChatsToScan = 1200;
    var scrollAttempts = 0;
    var staleBottomRetries = 0;
    var maxStaleBottomRetries = 7;

    var chatItems = [];
    var chatIndex = 0;
    var seenRecords = {};
    var seenRowSigs = {};
    var claimedBySig = {};
    var retriedRowSigs = {};
    var discoveredCount = 0;
    var newFoundInPass = 0;
    var finished = false;
    var lastHeaderSignature = '';
    var savedScrollTop = 0;
    var diagDumped = false;
    var stats = { link: 0, fiber: 0, click: 0, clickMiss: 0, store: 0, net: 0, enriched: 0 };

    // ── Bridge Helpers ────────────────────────────────────────────────────────

    var reportLog = function (msg) {
        if (isStaleSession()) return;
        if (typeof ScannerApp !== 'undefined') ScannerApp.log(msg);
    };

    var reportProgress = function (status) {
        if (isStaleSession()) return;
        if (typeof ScannerApp !== 'undefined') ScannerApp.onProgress(discoveredCount, status);
    };

    var isMeaningfulDisplayName = function (name, username) {
        if (!name) return false;
        var clean = String(name).trim();
        if (!clean) return false;
        if (username && clean.toLowerCase() === String(username).replace(/^@/, '').trim().toLowerCase()) {
            return false;
        }
        return true;
    };

    var reportChat = function (username, displayName, isGroup, avatarUrl, streakDays, streakLitToday) {
        if (isStaleSession() || finished) return false;
        var cleanUser = (username || '').replace(/^@/, '').trim();
        var cleanDisp = (displayName || '').trim();
        var cleanAvatar = (avatarUrl && String(avatarUrl).indexOf('http') === 0) ? String(avatarUrl).trim() : '';
        var cleanDays = (typeof streakDays === 'number' && streakDays > 0 && streakDays < 10000) ? Math.floor(streakDays) : 0;
        var cleanLit = !!(streakLitToday && cleanDays > 0);

        // Cross-enrich from passive network cache (TikTok API JSON is authoritative for nickname & avatar!)
        var netCache = window.__skNetCache;
        if (netCache && !isGroup && cleanUser) {
            var netUser = netCache.byUniqueId[cleanUser.toLowerCase()];
            if (netUser) {
                if (netUser.nickname && isMeaningfulDisplayName(netUser.nickname, cleanUser)) {
                    cleanDisp = netUser.nickname;
                }
                if (!cleanAvatar && netUser.avatarUrl) {
                    cleanAvatar = netUser.avatarUrl;
                }
                if (netUser.streakDays > cleanDays) {
                    cleanDays = netUser.streakDays;
                }
                if (netUser.streakLitToday && cleanDays > 0) {
                    cleanLit = true;
                }
            }
        }

        var key = isGroup ? ('g:' + cleanDisp.toLowerCase()) : ('u:' + cleanUser.toLowerCase());
        if (!key || key === 'g:' || key === 'u:') return false;

        var prev = seenRecords[key];
        if (!prev) {
            var rec = {
                username: cleanUser,
                displayName: cleanDisp || cleanUser,
                isGroup: !!isGroup,
                avatarUrl: cleanAvatar,
                streakDays: cleanDays,
                streakLitToday: cleanLit
            };
            seenRecords[key] = rec;
            discoveredCount++;
            newFoundInPass++;
            if (typeof ScannerApp !== 'undefined') {
                ScannerApp.onChatFound(
                    rec.username,
                    rec.displayName,
                    rec.isGroup,
                    rec.avatarUrl,
                    rec.streakDays,
                    rec.streakLitToday
                );
            }
            return true;
        }

        // Enrich existing record in-place if new metadata is strictly better
        var nextDisp = (!isMeaningfulDisplayName(prev.displayName, prev.username) && isMeaningfulDisplayName(cleanDisp, prev.username))
            ? cleanDisp : prev.displayName;
        var nextAvatar = prev.avatarUrl || cleanAvatar;
        var nextDays = cleanDays > prev.streakDays ? cleanDays : prev.streakDays;
        var nextLit = prev.streakLitToday || cleanLit;

        if (
            nextDisp !== prev.displayName ||
            nextAvatar !== prev.avatarUrl ||
            nextDays !== prev.streakDays ||
            nextLit !== prev.streakLitToday
        ) {
            prev.displayName = nextDisp;
            prev.avatarUrl = nextAvatar;
            prev.streakDays = nextDays;
            prev.streakLitToday = nextLit;
            stats.enriched++;
            if (typeof ScannerApp !== 'undefined') {
                ScannerApp.onChatFound(
                    prev.username,
                    prev.displayName,
                    prev.isGroup,
                    prev.avatarUrl,
                    prev.streakDays,
                    prev.streakLitToday
                );
            }
        }
        return false;
    };

    var reportDone = function (err) {
        if (finished || isStaleSession()) return;
        finished = true;
        reportLog(
            '[SCAN-DONE] total=' + discoveredCount +
            ' scrolls=' + scrollAttempts +
            ' link=' + stats.link +
            ' fiber=' + stats.fiber +
            ' click=' + stats.click +
            ' miss=' + stats.clickMiss +
            ' store=' + stats.store +
            ' net=' + stats.net +
            ' enriched=' + stats.enriched +
            (err ? ' err=' + err : '')
        );
        if (typeof ScannerApp !== 'undefined') {
            ScannerApp.onScanComplete(discoveredCount, err || '');
        }
    };

    // ── Layer 0: Idempotent Passive Network JSON Cache ────────────────────────

    var ensureNetCache = function () {
        if (!window.__skNetCache) {
            window.__skNetCache = {
                byUid: {},
                bySecUid: {},
                byUniqueId: {},
                byNickname: {},
                conversations: []
            };
        }
        return window.__skNetCache;
    };

    var extractUrlFromAvatarObj = function (av) {
        if (!av) return '';
        if (typeof av === 'string') return av.indexOf('http') === 0 ? av : '';
        if (Array.isArray(av) && av.length > 0 && typeof av[0] === 'string') {
            return av[0].indexOf('http') === 0 ? av[0] : '';
        }
        if (typeof av === 'object') {
            var list = av.url_list || av.urlList || av.urls;
            if (Array.isArray(list) && list.length > 0 && typeof list[0] === 'string') {
                return list[0].indexOf('http') === 0 ? list[0] : '';
            }
            if (typeof av.uri === 'string' && av.uri.indexOf('http') === 0) return av.uri;
        }
        return '';
    };

    var harvestNetCacheToResults = function () {
        var cache = window.__skNetCache;
        if (!cache) return;
        try {
            var convs = cache.conversations || [];
            for (var i = 0; i < convs.length; i++) {
                var c = convs[i];
                if (!c) continue;
                if (c.isGroup && c.displayName) {
                    if (reportChat('', c.displayName, true, c.avatarUrl || '', c.streakDays || 0, !!c.streakLitToday)) {
                        stats.net++;
                    }
                } else {
                    var resolvedUser = c.username || '';
                    var resolvedDisp = c.displayName || '';
                    var resolvedAv = c.avatarUrl || '';
                    var resolvedDays = c.streakDays || 0;
                    var resolvedLit = !!c.streakLitToday;
                    if (!resolvedUser && c.peerUserId && cache.byUid && cache.byUid[String(c.peerUserId)]) {
                        var u = cache.byUid[String(c.peerUserId)];
                        resolvedUser = u.uniqueId || '';
                        if (!resolvedDisp && u.nickname) resolvedDisp = u.nickname;
                        if (!resolvedAv && u.avatarUrl) resolvedAv = u.avatarUrl;
                        if (u.streakDays > resolvedDays) resolvedDays = u.streakDays;
                        if (u.streakLitToday) resolvedLit = true;
                    }
                    if (resolvedUser) {
                        if (reportChat(resolvedUser, resolvedDisp || resolvedUser, false, resolvedAv, resolvedDays, resolvedLit)) {
                            stats.net++;
                        }
                    }
                }
            }
        } catch (e) { }
    };

    // ── 1. Extract Logged-in User's Own Display Name & Avatar ─────────────────

    var extractOwnProfile = function () {
        var nick = '';
        var avatar = '';
        try {
            var rehydration = document.getElementById('__UNIVERSAL_DATA_FOR_REHYDRATION__');
            if (rehydration && rehydration.textContent) {
                var parsed = JSON.parse(rehydration.textContent);
                var scope = parsed && parsed['__DEFAULT_SCOPE__'];
                var user = scope && scope['webapp.app-context'] && scope['webapp.app-context'].user;
                if (user) {
                    nick = user.nickName || user.nickname || '';
                    avatar = extractUrlFromAvatarObj(user.avatarUri) ||
                        extractUrlFromAvatarObj(user.avatarThumb) ||
                        extractUrlFromAvatarObj(user.avatarMedium) || '';
                }
            }
        } catch (e) { }

        if ((nick || avatar) && typeof ScannerApp !== 'undefined' && !isStaleSession()) {
            ScannerApp.onAccountProfile(String(nick || ''), String(avatar || ''));
        }
    };

    // ── 2. Strict Avatar & Multi-Strategy Streak Extractors ───────────────────

    var extractAvatarFromElement = function (el) {
        if (!el) return '';
        var imgs = el.querySelectorAll('img');
        for (var i = 0; i < imgs.length; i++) {
            var src = imgs[i].currentSrc || imgs[i].getAttribute('src') || '';
            var lower = src.toLowerCase();
            if (
                src &&
                src.indexOf('http') === 0 &&
                lower.indexOf('streak') === -1 &&
                lower.indexOf('emoji') === -1 &&
                lower.indexOf('fire') === -1 &&
                lower.indexOf('flame') === -1 &&
                lower.indexOf('badge') === -1
            ) {
                var w = imgs[i].naturalWidth || imgs[i].width || 32;
                if (w >= 20) return src;
            }
        }
        return '';
    };

    var isWarmFlameColor = function (colorStr) {
        if (!colorStr) return false;
        var s = String(colorStr).toLowerCase();
        if (
            s.indexOf('#fe2c55') !== -1 ||
            s.indexOf('#ff') !== -1 ||
            s.indexOf('#fe') !== -1 ||
            s.indexOf('#f9') !== -1 ||
            s.indexOf('#fa') !== -1 ||
            s.indexOf('#fc') !== -1 ||
            s.indexOf('#fb') !== -1 ||
            s.indexOf('#e9') !== -1 ||
            s.indexOf('orange') !== -1
        ) {
            return true;
        }
        var m = s.match(/rgba?\(\s*(\d+),\s*(\d+),\s*(\d+)/);
        if (m) {
            var r = parseInt(m[1], 10);
            var g = parseInt(m[2], 10);
            var b = parseInt(m[3], 10);
            if (r >= 195 && (r - b) >= 60 && g <= 220) return true;
        }
        return false;
    };

    // Strict orange/amber/gold flame palette (excludes pure TikTok crimson/pink #FE2C55 unread dots)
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
        var s = String(colorStr).toLowerCase();
        var m = s.match(/rgba?\(\s*(\d+),\s*(\d+),\s*(\d+)/);
        if (m) {
            var r = parseInt(m[1], 10);
            var g = parseInt(m[2], 10);
            var b = parseInt(m[3], 10);
            if (Math.abs(r - g) <= 20 && Math.abs(g - b) <= 20 && r >= 80 && r <= 215) {
                return true;
            }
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
        // Never reject explicit streak elements just because className contains "badge" (e.g. DivStreakBadge!)
        if (!isExplicitStreakAttr(el) && (cls.indexOf('badge') !== -1 || cls.indexOf('count') !== -1)) {
            return true;
        }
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
                var sc = stops[s].getAttribute('stop-color') || '';
                if (isWarmFlameColor(sc)) {
                    hasWarmStop = true;
                    break;
                }
            }
            var fillAttr = svgEl.getAttribute('fill') || '';
            var paths = svgEl.querySelectorAll('path');
            var circles = svgEl.querySelectorAll('circle');
            // Reject simple dot/badge circles without flame keyword or gradient
            if (!hasFlameKeyword && !hasWarmStop && circles.length > 0 && paths.length === 0) {
                return { isFlame: false, isLit: false };
            }
            var pathWarm = isWarmFlameColor(fillAttr);
            var pathOrange = isOrangeFlameColor(fillAttr);
            for (var p = 0; p < paths.length; p++) {
                var pf = paths[p].getAttribute('fill') || '';
                if (isWarmFlameColor(pf)) pathWarm = true;
                if (isOrangeFlameColor(pf)) pathOrange = true;
            }
            var compColor = '';
            try { compColor = window.getComputedStyle(svgEl).color || ''; } catch (e) { }
            var compWarm = isWarmFlameColor(compColor);
            var compOrange = isOrangeFlameColor(compColor);
            var isLit = hasWarmStop || pathWarm || compWarm;
            // Without explicit flame keyword/gradient, require orange/amber flame color (never #FE2C55 red unread dots)
            var isFlame = hasFlameKeyword || hasWarmStop || ((pathOrange || compOrange) && paths.length >= 1 && paths.length <= 4 && circles.length === 0);
            return { isFlame: isFlame, isLit: isLit };
        } catch (e) {
            return { isFlame: false, isLit: false };
        }
    };

    var extractStreakFromDom = function (root) {
        var result = { days: 0, litToday: false };
        if (!root) return result;

        // Strategy A: Explicit streak/flame/chuỗi attributes (allows DivStreakBadge!)
        var streakEls = root.querySelectorAll(
            '[data-e2e*="streak" i], [class*="streak" i], [class*="Streak"], [class*="flame" i], [class*="Flame"], [aria-label*="streak" i], [aria-label*="chuỗi" i]'
        );
        for (var i = 0; i < streakEls.length; i++) {
            var el = streakEls[i];
            if (isUnreadOrTimeEl(el)) continue;
            var txt = (el.textContent || '').trim();
            if (!txt && el.getAttribute) {
                txt = (el.getAttribute('aria-label') || '').trim();
            }
            if (!txt || /\d+:\d+/.test(txt) || /[\/\-]/.test(txt)) continue;
            var numMatch = txt.match(/^\D*(\d{1,4})\D*$/);
            if (numMatch) {
                var days = parseInt(numMatch[1], 10);
                if (days > 0 && days < 10000) {
                    result.days = days;
                    var cls = (el.className || '').toString().toLowerCase();
                    var html = (el.innerHTML || '').toLowerCase();
                    var styleColor = '';
                    try { styleColor = window.getComputedStyle(el).color || ''; } catch (e) { }
                    var svgCheck = inspectSvgFlameStatus(el.querySelector('svg'));
                    var isInactive = cls.indexOf('gray') !== -1 || cls.indexOf('grey') !== -1 ||
                        cls.indexOf('inactive') !== -1 || cls.indexOf('expire') !== -1 ||
                        cls.indexOf('dim') !== -1 || cls.indexOf('pending') !== -1 ||
                        cls.indexOf('freeze') !== -1 || cls.indexOf('unlit') !== -1 ||
                        txt.indexOf('\u23F3') !== -1 || html.indexOf('hourglass') !== -1 ||
                        (!svgCheck.isLit && isGrayInactiveColor(styleColor));
                    result.litToday = !isInactive && (
                        cls.indexOf('active') !== -1 || cls.indexOf('lit') !== -1 ||
                        svgCheck.isLit || isWarmFlameColor(styleColor) || isWarmFlameColor(html)
                    );
                    return result;
                }
            }
        }

        // Strategy B: Explicit streak/flame <img> paired with integer count
        var imgs = root.querySelectorAll('img');
        for (var m = 0; m < imgs.length; m++) {
            var src = (imgs[m].getAttribute('src') || '').toLowerCase();
            var alt = (imgs[m].getAttribute('alt') || '').toLowerCase();
            if (src.indexOf('streak') !== -1 || src.indexOf('flame') !== -1 || alt.indexOf('streak') !== -1 || alt.indexOf('chuỗi') !== -1) {
                var p = imgs[m].parentElement;
                if (p && !isUnreadOrTimeEl(p)) {
                    var pTxt = (p.textContent || '').trim();
                    if (/^\d{1,4}$/.test(pTxt)) {
                        var dNum = parseInt(pTxt, 10);
                        if (dNum > 0 && dNum < 10000) {
                            result.days = dNum;
                            result.litToday = src.indexOf('gray') === -1 && src.indexOf('grey') === -1 && src.indexOf('inactive') === -1 && src.indexOf('freeze') === -1;
                            return result;
                        }
                    }
                }
            }
        }

        // Strategy C: Inline flame <svg> directly paired with a pure standalone integer (obfuscated CSS classes)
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
                    result.days = svgDays;
                    result.litToday = svgInfo.isLit;
                    return result;
                }
            }
        }

        // NEVER regex raw innerText for 🔥 + digits: message previews like "🔥🔥🔥\n10:44"
        // would falsely parse the timestamp hour ("10") as streak days!
        return result;
    };

    var parseStrictPositiveDays = function (val) {
        if (typeof val === 'number' && val > 0 && val < 10000 && Math.floor(val) === val) return val;
        if (typeof val === 'string' && /^\d{1,4}$/.test(val.trim())) {
            var n = parseInt(val.trim(), 10);
            if (n > 0 && n < 10000) return n;
        }
        return 0;
    };

    var isTimestampToday = function (tsRaw) {
        var ts = Number(tsRaw);
        if (!ts || ts <= 0) return false;
        if (ts < 1e12) ts *= 1000;
        var d = new Date(ts);
        var now = new Date();
        return d.getFullYear() === now.getFullYear() &&
            d.getMonth() === now.getMonth() &&
            d.getDate() === now.getDate();
    };

    var extractStreakFromObj = function (obj) {
        var res = { days: 0, litToday: false };
        if (!obj || typeof obj !== 'object') return res;

        // Deliberately exclude ambiguous fields like `.level` (streak tier != streak days)
        var directDays = parseStrictPositiveDays(
            obj.streakDays || obj.streak_days || obj.streakCount || obj.streak_count ||
            obj.continuousDays || obj.continuous_days || obj.consecutiveDays
        );
        if (directDays > 0) res.days = directDays;

        var streakObj = obj.streak || obj.streakInfo || obj.streak_info || obj.petStreak || obj.streakData || obj.streakPet;
        if (streakObj && typeof streakObj === 'object') {
            var subDays = parseStrictPositiveDays(
                streakObj.streakDays || streakObj.streak_days || streakObj.streakCount ||
                streakObj.streak_count || streakObj.continuousDays || streakObj.continuous_days ||
                streakObj.days || streakObj.count
            );
            if (subDays > 0) res.days = subDays;

            if (res.days > 0) {
                if (
                    streakObj.isLitToday === true || streakObj.hasSentToday === true ||
                    streakObj.isActiveToday === true || streakObj.is_active_today === true ||
                    streakObj.status === 1 || streakObj.streakStatus === 1 || streakObj.streak_status === 1
                ) {
                    res.litToday = true;
                } else if (streakObj.lastUpdateTime || streakObj.last_update_time || streakObj.updateTime) {
                    if (isTimestampToday(streakObj.lastUpdateTime || streakObj.last_update_time || streakObj.updateTime)) {
                        res.litToday = true;
                    }
                }
            }
        }

        var ext = obj.ext || obj.bizExt || obj.biz_ext || (obj.coreInfo && (obj.coreInfo.ext || obj.coreInfo.bizExt));
        if (ext && typeof ext === 'object') {
            var extKeys = Object.keys(ext);
            for (var k = 0; k < extKeys.length; k++) {
                var ek = extKeys[k];
                if (/streak/i.test(ek)) {
                    var ev = ext[ek];
                    if (typeof ev === 'string' && /^\d{1,4}$/.test(ev) && /(count|day|days|num)/i.test(ek) && !/level|tier|type/i.test(ek)) {
                        var parsedDirect = parseStrictPositiveDays(ev);
                        if (parsedDirect > res.days) res.days = parsedDirect;
                    } else if (typeof ev === 'string' && ev.indexOf('{') === 0) {
                        try {
                            var parsed = JSON.parse(ev);
                            var pDays = parseStrictPositiveDays(
                                parsed.days || parsed.streakDays || parsed.streak_days ||
                                parsed.count || parsed.streakCount || parsed.streak_count || parsed.continuous_days
                            );
                            if (pDays > res.days) res.days = pDays;
                            if (pDays > 0 && (parsed.isLitToday || parsed.hasSentToday || parsed.status === 1 || isTimestampToday(parsed.lastUpdateTime || parsed.update_time))) {
                                res.litToday = true;
                            }
                        } catch (e) { }
                    }
                }
            }
        }

        return res;
    };

    // ── 3. DOM Row & Scrollable Container Discovery ───────────────────────────

    var getReactFiberKey = function (el) {
        if (!el) return '';
        try {
            var fk = Object.keys(el).find(function (k) {
                return k.startsWith('__reactFiber$') || k.startsWith('__reactInternalInstance$');
            });
            if (!fk) return '';
            var node = el[fk];
            for (var d = 0; d < 6 && node; d++) {
                if (node.key !== null && node.key !== undefined && String(node.key).length > 0) {
                    return String(node.key);
                }
                node = node.return;
            }
        } catch (e) { }
        return '';
    };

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

        var candidates = document.querySelectorAll(
            '[class*="ChatList"], [class*="chatList"], [class*="ConversationList"], [class*="conversation-list"], [data-e2e*="chat-list"], [data-e2e*="conversation-list"], [class*="ScrollBar"], [class*="DivListWrapper"]'
        );
        for (var i = 0; i < candidates.length; i++) {
            var r = (candidates[i].scrollHeight || 0) - (candidates[i].clientHeight || 0);
            if (r > bestFallbackRange && candidates[i].clientHeight > 100) {
                bestFallback = candidates[i];
                bestFallbackRange = r;
            }
        }
        if (bestFallback) return bestFallback;

        if (document.scrollingElement && document.scrollingElement.scrollHeight > document.scrollingElement.clientHeight + 20) {
            return document.scrollingElement;
        }
        return null;
    };

    var dumpRowDiagnosticsOnce = function (rows) {
        if (diagDumped || !rows || rows.length === 0) return;
        diagDumped = true;
        try {
            var c = findChatListContainer();
            reportLog(
                '[DIAG] rows=' + rows.length +
                ' container=' + (c ? (c.tagName + ' sh=' + c.scrollHeight + ' ch=' + c.clientHeight + ' st=' + c.scrollTop) : 'NULL')
            );
        } catch (e) { }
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

    var extractRowTitle = function (item) {
        if (!item) return '';
        var titleSelectors = [
            "[data-e2e*='nickname']",
            "[data-e2e*='name']",
            "[class*='InfoNickname']",
            "[class*='Nickname']",
            "[class*='nickname']",
            "a[href*='/@']",
            "p",
            "span"
        ];
        for (var i = 0; i < titleSelectors.length; i++) {
            var el = item.querySelector(titleSelectors[i]);
            if (el && !isPreviewOrNoiseEl(el)) {
                var txt = (el.textContent || '').trim();
                if (
                    txt.length > 0 &&
                    txt.length <= 64 &&
                    txt.indexOf('\n') === -1 &&
                    !/^\d+$/.test(txt) &&
                    !/\d{1,2}:\d{2}/.test(txt)
                ) {
                    return txt;
                }
            }
        }
        var lines = (item.innerText || '').split('\n').map(function (s) { return s.trim(); }).filter(function (s) {
            return s.length > 0 && !/^\d{1,4}$/.test(s) && !/\d{1,2}:\d{2}/.test(s);
        });
        return lines.length > 0 ? lines[0].substring(0, 64) : '';
    };

    var stableAvatarSig = function (url) {
        if (!url) return '';
        var pathOnly = String(url).split('?')[0];
        return pathOnly.slice(-40);
    };

    // Accepts ONLY genuine profile links (/@username or /@username/?...), NEVER shared video/photo/live links!
    var extractProfileUsernameFromHref = function (href) {
        if (!href) return '';
        var m = String(href).trim().match(/\/@([^\/?#]+)\/?(?:[?#].*)?$/);
        return m && m[1] ? m[1] : '';
    };

    var findRowProfileUsername = function (item) {
        if (!item) return '';
        var inlineLinks = item.querySelectorAll('a[href*="/@"]');
        for (var i = 0; i < inlineLinks.length; i++) {
            var linkEl = inlineLinks[i];
            if (isPreviewOrNoiseEl(linkEl) || (linkEl.parentElement && isPreviewOrNoiseEl(linkEl.parentElement))) {
                continue;
            }
            var u = extractProfileUsernameFromHref(linkEl.getAttribute('href') || '');
            if (u) return u;
        }
        return '';
    };

    var buildRowSignature = function (item, rowAvatar) {
        var fKey = getReactFiberKey(item);
        if (fKey && fKey.length >= 3 && !/^\d{1,2}$/.test(fKey)) {
            return 'fk:' + fKey;
        }
        var profileUser = findRowProfileUsername(item);
        if (profileUser) return 'pu:' + profileUser.toLowerCase();
        var title = extractRowTitle(item);
        var fullText = (item.innerText || '').replace(/\s+/g, ' ').trim().substring(0, 80);
        return (title + '|' + fullText + '|' + stableAvatarSig(rowAvatar)).toLowerCase();
    };

    // ── 4. Layer 1: Deep React Fiber, Hooks (memoizedState) & Store Crawler ───

    var extractChatRecordFromObj = function (entry, userIndex) {
        if (!entry || typeof entry !== 'object') return null;
        var uObj = entry.user || entry.otherUser || entry.peerUser || entry.targetUser || entry;
        var peerId = entry.peerUserId || entry.otherUserId || entry.toUserId || entry.uid || uObj.uid || uObj.id || '';
        var peerSecUid = entry.secUid || entry.peerSecUid || uObj.secUid || uObj.sec_uid || '';

        var netCache = window.__skNetCache;
        var lookupUser = (userIndex && peerId && userIndex[String(peerId)]) ||
            (userIndex && peerSecUid && userIndex[String(peerSecUid)]) ||
            (netCache && peerId && netCache.byUid[String(peerId)]) ||
            (netCache && peerSecUid && netCache.bySecUid[String(peerSecUid)]) || null;

        var uid = uObj.uniqueId || uObj.unique_id || entry.uniqueId || entry.unique_id ||
            (lookupUser && (lookupUser.uniqueId || lookupUser.unique_id)) || '';
        var nick = uObj.nickname || uObj.nickName || entry.nickname || entry.nickName || entry.name ||
            (entry.coreInfo && entry.coreInfo.name) ||
            (lookupUser && (lookupUser.nickname || lookupUser.nickName)) || '';
        var av = extractUrlFromAvatarObj(uObj.avatarThumb) ||
            extractUrlFromAvatarObj(uObj.avatarMedium) ||
            extractUrlFromAvatarObj(uObj.avatar) ||
            extractUrlFromAvatarObj(entry.avatarUrl) ||
            extractUrlFromAvatarObj(entry.avatar) ||
            extractUrlFromAvatarObj(entry.coreInfo && entry.coreInfo.icon) ||
            (lookupUser && lookupUser.avatarUrl) || '';

        var isGrp = entry.isGroup === true ||
            entry.type === 2 ||
            entry.conversationType === 2 ||
            entry.conversation_type === 2 ||
            (typeof entry.conversationId === 'string' && entry.conversationId.indexOf(':2:') !== -1);

        var st = extractStreakFromObj(entry);
        if (st.days === 0 && uObj !== entry) st = extractStreakFromObj(uObj);
        if (st.days === 0 && entry.coreInfo) st = extractStreakFromObj(entry.coreInfo);

        if (isGrp && nick && typeof nick === 'string') {
            return { username: '', displayName: nick.trim(), isGroup: true, avatarUrl: av, streakDays: st.days, streakLitToday: st.litToday };
        }
        if (uid && typeof uid === 'string' && uid.length >= 2) {
            return { username: uid.trim(), displayName: nick ? String(nick).trim() : '', isGroup: false, avatarUrl: av, streakDays: st.days, streakLitToday: st.litToday };
        }
        return null;
    };

    var tryExtractFromFiber = function (item) {
        try {
            var key = Object.keys(item).find(function (k) {
                return k.startsWith('__reactFiber$') || k.startsWith('__reactProps$') || k.startsWith('__reactInternalInstance$');
            });
            if (!key) return null;
            var node = item[key];
            for (var depth = 0; depth < 16 && node; depth++) {
                var props = node.memoizedProps || node;
                if (props && typeof props === 'object') {
                    var candidates = [
                        props.conversation, props.conv, props.chat, props.item,
                        props.data, props.user, props.otherUser, props.peerUser, props
                    ];
                    for (var c = 0; c < candidates.length; c++) {
                        var rec = extractChatRecordFromObj(candidates[c], null);
                        if (rec) {
                            if (!rec.displayName) rec.displayName = extractRowTitle(item) || rec.username;
                            return rec;
                        }
                    }
                }
                node = node.return;
            }
        } catch (e) { }
        return null;
    };

    var collectValuesFromCollection = function (val, outArr, limit, userIndex) {
        if (!val || typeof val !== 'object') return;
        var indexUserEntry = function (mapKey, entry) {
            if (!userIndex || !entry || typeof entry !== 'object') return;
            var uname = entry.uniqueId || entry.unique_id;
            if (typeof uname !== 'string' || uname.length < 2) return;
            var normUser = {
                uniqueId: uname,
                nickname: entry.nickname || entry.nickName || '',
                avatarUrl: extractUrlFromAvatarObj(entry.avatarThumb) ||
                    extractUrlFromAvatarObj(entry.avatarMedium) ||
                    extractUrlFromAvatarObj(entry.avatar) || ''
            };
            if (mapKey) userIndex[String(mapKey)] = normUser;
            var uId = entry.uid || entry.id || entry.userId;
            var secId = entry.secUid || entry.sec_uid;
            if (uId) userIndex[String(uId)] = normUser;
            if (secId) userIndex[String(secId)] = normUser;
        };

        if (Array.isArray(val)) {
            var len = Math.min(val.length, limit);
            for (var i = 0; i < len; i++) {
                if (val[i] && typeof val[i] === 'object') {
                    indexUserEntry(null, val[i]);
                    outArr.push(val[i]);
                }
            }
            return;
        }
        if (typeof Map !== 'undefined' && val instanceof Map && val.size >= 1 && val.size <= limit) {
            val.forEach(function (v, mk) {
                if (v && typeof v === 'object') {
                    indexUserEntry(mk, v);
                    outArr.push(v);
                }
            });
            return;
        }
        // Plain object map of conversations/users (e.g. { "0:1:a:b": convObj } or { "uid_777": userObj })
        var keys = Object.keys(val);
        if (keys.length >= 1 && keys.length <= limit) {
            var sample = val[keys[0]];
            if (sample && typeof sample === 'object' && !Array.isArray(sample) &&
                (sample.uniqueId || sample.unique_id || sample.conversationId || sample.conversation_id || sample.peerUserId || sample.coreInfo || sample.lastMessage || sample.user)) {
                for (var k = 0; k < keys.length; k++) {
                    var v = val[keys[k]];
                    if (v && typeof v === 'object') {
                        indexUserEntry(keys[k], v);
                        outArr.push(v);
                    }
                }
            }
        }
    };

    var harvestConversationsFromAncestorFibers = function (rowsOrAnchor) {
        if (!rowsOrAnchor) return;
        try {
            var anchorEl = null;
            var fk = null;
            var candidatesToProbe = Array.isArray(rowsOrAnchor) ? rowsOrAnchor.slice(0, 8) : [rowsOrAnchor];
            for (var r = 0; r < candidatesToProbe.length; r++) {
                var el = candidatesToProbe[r];
                if (!el) continue;
                var foundKey = Object.keys(el).find(function (k) {
                    return k.startsWith('__reactFiber$') || k.startsWith('__reactInternalInstance$');
                });
                if (foundKey) {
                    anchorEl = el;
                    fk = foundKey;
                    break;
                }
            }
            if (!anchorEl || !fk) return;

            var userIndex = {};
            var candidateEntries = [];
            var visited = typeof WeakSet !== 'undefined' ? new WeakSet() : null;

            var inspectContainer = function (obj, depth) {
                if (!obj || typeof obj !== 'object' || depth > 3) return;
                if (visited) {
                    if (visited.has(obj)) return;
                    visited.add(obj);
                }
                if (typeof obj.getState === 'function') {
                    try { inspectContainer(obj.getState(), depth + 1); } catch (e) { }
                }

                var keys;
                try { keys = Object.keys(obj); } catch (e) { return; }
                var maxKeys = Math.min(keys.length, 40);
                for (var i = 0; i < maxKeys; i++) {
                    var k = keys[i];
                    if (k === 'children' || k === '_owner' || k === 'ref' || k.indexOf('__react') === 0) continue;
                    var v;
                    try { v = obj[k]; } catch (e) { continue; }
                    if (!v || typeof v !== 'object') continue;

                    var bucket = [];
                    collectValuesFromCollection(v, bucket, 1500, userIndex);
                    if (bucket.length > 0) {
                        for (var b = 0; b < bucket.length; b++) {
                            candidateEntries.push(bucket[b]);
                        }
                    } else if (depth < 2 && /conv|chat|im|inbox|message|user|state|store|data/i.test(k)) {
                        inspectContainer(v, depth + 1);
                    }
                }
            };

            var node = anchorEl[fk];
            var inspected = 0;
            while (node && inspected < 30) {
                inspected++;
                if (node.memoizedProps && typeof node.memoizedProps === 'object') {
                    inspectContainer(node.memoizedProps, 0);
                }
                // Walk React Hooks linked list (memoizedState -> next)
                var hook = node.memoizedState;
                var hookCount = 0;
                while (hook && hookCount < 14) {
                    hookCount++;
                    if (hook.memoizedState && typeof hook.memoizedState === 'object') {
                        inspectContainer(hook.memoizedState, 1);
                    }
                    hook = hook.next;
                }
                node = node.return;
            }

            for (var j = 0; j < candidateEntries.length; j++) {
                var rec = extractChatRecordFromObj(candidateEntries[j], userIndex);
                if (rec) {
                    if (reportChat(rec.username, rec.displayName || rec.username, rec.isGroup, rec.avatarUrl, rec.streakDays, rec.streakLitToday)) {
                        stats.store++;
                    }
                }
            }
        } catch (e) { }
    };

    // ── 5. Group-Safe Chat Header Reader ──────────────────────────────────────

    var getHeaderElement = function () {
        return document.querySelector('[data-e2e="chat-header"]') ||
            document.querySelector('[data-e2e*="chat-header"]') ||
            document.querySelector('[class*="ChatHeader"]') ||
            document.querySelector('[class*="chatHeader"]') ||
            document.querySelector('[class*="DivChatHeader"]');
    };

    var getHeaderSignature = function () {
        var h = getHeaderElement();
        if (!h) return '';
        var link = h.querySelector('a[href*="/@"]');
        var href = link ? (link.getAttribute('href') || '') : '';
        return href + '|' + (h.textContent || '').trim().substring(0, 70);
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

    var readOpenChatHeader = function () {
        var header = getHeaderElement();
        if (!header) return null;

        var headerAvatar = extractAvatarFromElement(header);
        var headerStreak = extractStreakFromDom(header);
        var profileLink = null;
        var headerLinks = header.querySelectorAll('a[href*="/@"]');
        for (var hl = 0; hl < headerLinks.length; hl++) {
            if (extractProfileUsernameFromHref(headerLinks[hl].getAttribute('href') || '')) {
                profileLink = headerLinks[hl];
                break;
            }
        }

        // Also check immediate sibling/wrapper of header ONLY (NEVER inside message bubbles!)
        if (!profileLink && header.parentElement) {
            var parentLinks = header.parentElement.querySelectorAll('a[href*="/@"]');
            for (var p = 0; p < parentLinks.length; p++) {
                var pl = parentLinks[p];
                if (isInsideMessageBody(pl)) continue;
                if (pl.closest('[data-e2e*="conversation-item"]') || pl.closest('[data-e2e*="chat-list"]') || pl.closest('nav')) continue;
                if (!extractProfileUsernameFromHref(pl.getAttribute('href') || '')) continue;
                profileLink = pl;
                break;
            }
        }

        var rawLines = (header.innerText || '').split('\n').map(function (s) { return s.trim(); }).filter(function (s) {
            return s.length > 0 && !/^\d{1,4}$/.test(s);
        });

        // Explicit group indicators take priority when there is no header profile link
        var headerText = (header.textContent || '').trim();
        var memberMatch = headerText.match(/(\d+)\s*(member|members|thành viên)/i);
        var hasGroupClass = !!header.querySelector('[class*="group" i], [class*="member" i], [data-e2e*="group" i]');
        var avatars = header.querySelectorAll('img');

        if (profileLink && !memberMatch) {
            var href = profileLink.getAttribute('href') || '';
            var username = extractProfileUsernameFromHref(href);
            var nickEl = header.querySelector('[data-e2e*="nickname"], [class*="Nickname"], [class*="nickname"], h1, h2, h3, p');
            var displayName = nickEl ? (nickEl.textContent || '').trim() : '';
            if (!displayName || displayName === '@' + username) {
                var cleanLines = rawLines.filter(function (s) { return !s.startsWith('@'); });
                displayName = cleanLines.length > 0 ? cleanLines[0] : username;
            }
            if (username) {
                return {
                    username: username,
                    displayName: displayName,
                    isGroup: false,
                    avatarUrl: headerAvatar,
                    streakDays: headerStreak.days,
                    streakLitToday: headerStreak.litToday
                };
            }
        }

        // Group chat header (no DM /@ profile link inside header)
        var groupTitle = rawLines.length > 0 ? rawLines[0] : headerText;
        if (groupTitle && (hasGroupClass || memberMatch || avatars.length > 1 || !profileLink)) {
            return {
                username: '',
                displayName: groupTitle.substring(0, 64),
                isGroup: true,
                avatarUrl: headerAvatar,
                streakDays: headerStreak.days,
                streakLitToday: headerStreak.litToday
            };
        }
        return null;
    };

    var headerMatchesRowTitle = function (rowTitle) {
        if (!rowTitle) return false;
        var h = getHeaderElement();
        if (!h) return false;
        var cleanRow = rowTitle.toLowerCase().trim().replace(/^@/, '');
        if (cleanRow.length < 1) return false;
        var lines = (h.innerText || h.textContent || '').split('\n').map(function (s) {
            return s.toLowerCase().trim().replace(/^@/, '');
        }).filter(Boolean);
        for (var i = 0; i < lines.length; i++) {
            if (lines[i] === cleanRow) return true;
        }
        var link = h.querySelector('a[href*="/@"]');
        if (link) {
            var lu = extractProfileUsernameFromHref(link.getAttribute('href') || '');
            if (lu && lu.toLowerCase() === cleanRow) return true;
        }
        return false;
    };

    var waitForHeaderChange = function (prevSig, expectedTitle, startedAt, onReady) {
        if (finished || isStaleSession()) return;
        var curSig = getHeaderSignature();
        if (curSig && curSig !== prevSig) {
            onReady(true);
            return;
        }
        // Only short-circuit via title match when there was no prior header (avoids false match on duplicate-nickname rows when header didn't change)
        if (!prevSig && expectedTitle && Date.now() - startedAt >= 120 && headerMatchesRowTitle(expectedTitle)) {
            onReady(true);
            return;
        }
        if (Date.now() - startedAt >= 1350) {
            onReady(false);
            return;
        }
        setTimeout(function () { waitForHeaderChange(prevSig, expectedTitle, startedAt, onReady); }, 35);
    };

    // ── 6. Main Row-by-Row Scan & Precision Virtualized Scroll Loop ───────────

    var checkForAuthOrCaptchaWall = function () {
        var href = (window.location && window.location.href) || '';
        if (href.indexOf('/login') !== -1) {
            reportDone('Phiên TikTok đã hết hạn. Vui lòng đăng nhập lại.');
            return true;
        }
        if (document.querySelector('[id*="captcha" i], [class*="captcha" i], [data-e2e*="captcha" i]')) {
            reportDone('TikTok yêu cầu xác minh Captcha. Vui lòng mở Đăng nhập TikTok để xác minh.');
            return true;
        }
        return false;
    };

    var scanNextItem = function () {
        if (finished || isStaleSession()) return;
        if (discoveredCount >= maxChatsToScan) {
            reportDone('');
            return;
        }
        if (chatIndex >= chatItems.length) {
            scrollMore();
            return;
        }

        var item = chatItems[chatIndex];
        chatIndex++;

        if (!item || !item.isConnected) {
            setTimeout(scanNextItem, 0);
            return;
        }

        var rowAvatar = extractAvatarFromElement(item);
        var rowSig = buildRowSignature(item, rowAvatar);
        if (rowSig && seenRowSigs[rowSig]) {
            setTimeout(scanNextItem, 0);
            return;
        }

        var rowStreak = extractStreakFromDom(item);
        var rowTitle = extractRowTitle(item);
        var fiberInfo = tryExtractFromFiber(item);

        // Path 1: Instant inline profile link (0ms) + zero-cost Fiber metadata merge
        // Skip Path 1 when Fiber explicitly identifies this row as a Group chat (prevents @mention links in preview hijacking a group!)
        if (!(fiberInfo && fiberInfo.isGroup && fiberInfo.displayName)) {
            var linkUser = findRowProfileUsername(item);
            if (linkUser) {
                if (rowSig) seenRowSigs[rowSig] = true;
                if (rowSig) claimedBySig['u:' + linkUser.toLowerCase()] = rowSig;
                var fiberMatches = fiberInfo && !fiberInfo.isGroup &&
                    (!fiberInfo.username || fiberInfo.username.toLowerCase() === linkUser.toLowerCase());
                var title = (fiberMatches && isMeaningfulDisplayName(fiberInfo.displayName, linkUser))
                    ? fiberInfo.displayName
                    : (rowTitle || linkUser);
                var mergedAvatar = (fiberMatches && fiberInfo.avatarUrl) || rowAvatar;
                var mergedDays = Math.max(rowStreak.days || 0, (fiberMatches && fiberInfo.streakDays) || 0);
                var mergedLit = !!(rowStreak.litToday || (fiberMatches && fiberInfo.streakLitToday));
                if (reportChat(linkUser, title, false, mergedAvatar, mergedDays, mergedLit)) {
                    stats.link++;
                    reportProgress('Đã tìm thấy ' + discoveredCount + ' cuộc trò chuyện');
                }
                setTimeout(scanNextItem, 0);
                return;
            }
        }

        // Path 2: Instant React Fiber extraction (0ms)
        if (fiberInfo) {
            if (rowSig) seenRowSigs[rowSig] = true;
            var av = fiberInfo.avatarUrl || rowAvatar;
            var days = Math.max(fiberInfo.streakDays || 0, rowStreak.days || 0);
            var lit = !!(fiberInfo.streakLitToday || rowStreak.litToday);
            var disp = isMeaningfulDisplayName(fiberInfo.displayName, fiberInfo.username)
                ? fiberInfo.displayName : (rowTitle || fiberInfo.displayName || fiberInfo.username);
            var fiberClaimKey = fiberInfo.isGroup
                ? ('g:' + (disp || '').toLowerCase())
                : ('u:' + (fiberInfo.username || '').toLowerCase());
            if (rowSig && fiberClaimKey && fiberClaimKey !== 'g:' && fiberClaimKey !== 'u:') {
                claimedBySig[fiberClaimKey] = rowSig;
            }
            if (reportChat(fiberInfo.username, disp, fiberInfo.isGroup, av, days, lit)) {
                stats.fiber++;
                reportProgress('Đã tìm thấy ' + discoveredCount + ' cuộc trò chuyện');
            }
            setTimeout(scanNextItem, 0);
            return;
        }

        // Path 3: Already-open chat matches this row's EXACT title AND wasn't already claimed by a different row
        if (rowTitle && headerMatchesRowTitle(rowTitle)) {
            var alreadyOpenInfo = readOpenChatHeader();
            if (alreadyOpenInfo) {
                var aoKey = alreadyOpenInfo.isGroup
                    ? ('g:' + (alreadyOpenInfo.displayName || '').toLowerCase())
                    : ('u:' + (alreadyOpenInfo.username || '').toLowerCase());
                var priorOwner = aoKey ? claimedBySig[aoKey] : null;
                if (!priorOwner || priorOwner === rowSig) {
                    if (rowSig) seenRowSigs[rowSig] = true;
                    if (aoKey && rowSig) claimedBySig[aoKey] = rowSig;
                    lastHeaderSignature = getHeaderSignature();
                    var aoAvatar = rowAvatar || alreadyOpenInfo.avatarUrl;
                    var aoDays = Math.max(rowStreak.days || 0, alreadyOpenInfo.streakDays || 0);
                    var aoLit = !!(rowStreak.litToday || alreadyOpenInfo.streakLitToday);
                    if (reportChat(alreadyOpenInfo.username, alreadyOpenInfo.displayName || rowTitle, alreadyOpenInfo.isGroup, aoAvatar, aoDays, aoLit)) {
                        stats.click++;
                        reportProgress('Đã tìm thấy ' + discoveredCount + ' cuộc trò chuyện');
                    }
                    setTimeout(scanNextItem, 0);
                    return;
                }
            }
        }

        // Path 4: Click-and-read-header fallback with in-place retry before scrolling away
        var container = findChatListContainer();
        if (container) savedScrollTop = Math.max(savedScrollTop, container.scrollTop);
        var prevSig = lastHeaderSignature || getHeaderSignature();
        try {
            item.click();
        } catch (e) {
            setTimeout(scanNextItem, 10);
            return;
        }

        waitForHeaderChange(prevSig, rowTitle, Date.now(), function (changed) {
            if (finished || isStaleSession()) return;
            var curSig = getHeaderSignature();
            if (changed || !prevSig) {
                lastHeaderSignature = curSig;
                var info = readOpenChatHeader();
                if (info) {
                    var infoKey = info.isGroup ? ('g:' + (info.displayName || '').toLowerCase()) : ('u:' + (info.username || '').toLowerCase());
                    var priorOwner = infoKey ? claimedBySig[infoKey] : null;
                    if (!priorOwner || priorOwner === rowSig || (curSig && curSig !== prevSig)) {
                        if (rowSig) seenRowSigs[rowSig] = true;
                        if (infoKey && rowSig && !priorOwner) claimedBySig[infoKey] = rowSig;
                        var finalAvatar = rowAvatar || info.avatarUrl;
                        var finalDays = Math.max(rowStreak.days || 0, info.streakDays || 0);
                        var finalLit = !!(rowStreak.litToday || info.streakLitToday);
                        if (reportChat(info.username, info.displayName || rowTitle, info.isGroup, finalAvatar, finalDays, finalLit)) {
                            stats.click++;
                            reportProgress('Đã tìm thấy ' + discoveredCount + ' cuộc trò chuyện');
                        }
                    }
                }
            } else {
                stats.clickMiss++;
                if (rowSig && !retriedRowSigs[rowSig]) {
                    // Retry ONCE immediately while the row is still mounted in viewport
                    retriedRowSigs[rowSig] = true;
                    chatIndex = Math.max(0, chatIndex - 1);
                    setTimeout(scanNextItem, 120);
                    return;
                }
                // After retry, read current header only if it explicitly matches this row title (or there was no prior header) AND wasn't claimed by another row
                var fallbackInfo = readOpenChatHeader();
                var fallbackTitleVerified = rowTitle ? headerMatchesRowTitle(rowTitle) : !prevSig;
                if (fallbackInfo && fallbackTitleVerified) {
                    var fbKey = fallbackInfo.isGroup
                        ? ('g:' + (fallbackInfo.displayName || '').toLowerCase())
                        : ('u:' + (fallbackInfo.username || '').toLowerCase());
                    var fbPriorOwner = fbKey ? claimedBySig[fbKey] : null;
                    if (!fbPriorOwner || fbPriorOwner === rowSig) {
                        if (fbKey && rowSig) claimedBySig[fbKey] = rowSig;
                        var av2 = rowAvatar || fallbackInfo.avatarUrl;
                        var d2 = Math.max(rowStreak.days || 0, fallbackInfo.streakDays || 0);
                        var l2 = !!(rowStreak.litToday || fallbackInfo.streakLitToday);
                        if (reportChat(fallbackInfo.username, fallbackInfo.displayName || rowTitle, fallbackInfo.isGroup, av2, d2, l2)) {
                            stats.click++;
                            reportProgress('Đã tìm thấy ' + discoveredCount + ' cuộc trò chuyện');
                        }
                    }
                }
                if (rowSig) seenRowSigs[rowSig] = true;
            }
            setTimeout(scanNextItem, 18);
        });
    };

    var scrollMore = function () {
        if (finished || isStaleSession()) return;
        if (checkForAuthOrCaptchaWall()) return;

        scrollAttempts++;
        if (scrollAttempts > maxScrollAttempts) {
            reportDone('');
            return;
        }

        // Flush any newly arrived network JSON payloads before scrolling
        harvestNetCacheToResults();

        var container = findChatListContainer();
        if (!container) {
            reportLog('[SCROLL] No scrollable container found');
            reportDone('');
            return;
        }

        // Restore scrollTop if clicking an item bounced the sidebar back up
        if (savedScrollTop > container.scrollTop + 20) {
            container.scrollTop = savedScrollTop;
        }

        var prevScrollTop = container.scrollTop;
        var prevScrollHeight = container.scrollHeight;
        // 60% viewport step -> 40% overlap guarantees virtualized rows are never skipped
        var step = Math.max(200, Math.floor(container.clientHeight * 0.6));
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
                if (lastRow && lastRow.scrollIntoView) {
                    lastRow.scrollIntoView({ block: 'end' });
                }
            } catch (e) { }
        }

        reportProgress('Đang tải thêm đoạn chat... (' + discoveredCount + ')');

        var waitMs = atBottom ? 1250 : 380;
        var startedAt = Date.now();
        var pollScroll = function () {
            if (finished || isStaleSession()) return;
            var moved = container.scrollTop > prevScrollTop + 2;
            var grew = container.scrollHeight > prevScrollHeight + 20;
            var elapsed = Date.now() - startedAt;

            if (grew && !moved) {
                container.scrollTop = prevScrollTop + step;
                savedScrollTop = container.scrollTop;
                moved = container.scrollTop > prevScrollTop + 2;
            }

            if ((moved && elapsed >= 240) || elapsed >= waitMs) {
                chatItems = findChatItems();
                if (chatItems.length > 0) {
                    harvestConversationsFromAncestorFibers(chatItems);
                }
                harvestNetCacheToResults();

                if (!moved && !grew && newFoundInPass === 0) {
                    staleBottomRetries++;
                    reportLog(
                        '[SCROLL] Bottom check ' + staleBottomRetries + '/' + maxStaleBottomRetries +
                        ' st=' + Math.round(container.scrollTop) +
                        ' ch=' + container.clientHeight +
                        ' sh=' + container.scrollHeight +
                        ' domRows=' + chatItems.length +
                        ' total=' + discoveredCount
                    );
                    if (staleBottomRetries >= maxStaleBottomRetries) {
                        reportDone('');
                        return;
                    }
                    // Bounce up then back to previous bottom (NEVER jump to new scrollHeight or Page 2 gets skipped!)
                    var beforeBounceTop = container.scrollTop;
                    var beforeBounceHeight = container.scrollHeight;
                    var afterBounceResume = function () {
                        if (finished || isStaleSession()) return;
                        if (container.scrollHeight > beforeBounceHeight + 20) {
                            // Page 2 arrived! Advance incrementally from beforeBounceTop so every new row is scanned
                            staleBottomRetries = 0;
                            newFoundInPass = 0;
                            container.scrollTop = beforeBounceTop + Math.max(200, Math.floor(container.clientHeight * 0.6));
                            savedScrollTop = container.scrollTop;
                            try { container.dispatchEvent(new Event('scroll', { bubbles: true })); } catch (e) { }
                            setTimeout(function () {
                                if (finished || isStaleSession()) return;
                                chatItems = findChatItems();
                                if (chatItems.length > 0) harvestConversationsFromAncestorFibers(chatItems);
                                harvestNetCacheToResults();
                                chatIndex = 0;
                                scanNextItem();
                            }, 240);
                            return;
                        }
                        scrollMore();
                    };
                    if (staleBottomRetries % 2 === 1 && container.scrollHeight > container.clientHeight + 100) {
                        container.scrollTop = Math.max(0, beforeBounceTop - 180);
                        try { container.dispatchEvent(new Event('scroll', { bubbles: true })); } catch (e) { }
                        setTimeout(function () {
                            if (finished || isStaleSession()) return;
                            container.scrollTop = beforeBounceTop;
                            try {
                                container.dispatchEvent(new Event('scroll', { bubbles: true }));
                                container.dispatchEvent(new WheelEvent('wheel', { deltaY: 600, bubbles: true }));
                            } catch (e) { }
                            setTimeout(afterBounceResume, 1000);
                        }, 160);
                    } else {
                        container.scrollTop = beforeBounceTop;
                        try {
                            container.dispatchEvent(new Event('scroll', { bubbles: true }));
                            container.dispatchEvent(new WheelEvent('wheel', { deltaY: 600, bubbles: true }));
                        } catch (e) { }
                        setTimeout(afterBounceResume, 1000);
                    }
                    return;
                }
                staleBottomRetries = 0;
                newFoundInPass = 0;
                chatIndex = 0;
                scanNextItem();
                return;
            }
            setTimeout(pollScroll, 70);
        };
        setTimeout(pollScroll, 110);
    };

    var waitForInboxReady = function (startedAt) {
        if (finished || isStaleSession()) return;
        if (checkForAuthOrCaptchaWall()) return;

        var rows = findChatItems();
        if (rows.length > 0) {
            setTimeout(function () {
                if (finished || isStaleSession()) return;
                chatItems = findChatItems();
                if (chatItems.length === 0) chatItems = rows;
                reportLog('[FAST-SCAN] Inbox ready in ' + (Date.now() - startedAt) + 'ms (' + chatItems.length + ' rows)');
                dumpRowDiagnosticsOnce(chatItems);
                harvestNetCacheToResults();
                harvestConversationsFromAncestorFibers(chatItems);

                // Immediately capture any auto-opened conversation in the header before scanning rows
                var preOpen = readOpenChatHeader();
                if (preOpen) {
                    lastHeaderSignature = getHeaderSignature();
                    if (reportChat(preOpen.username, preOpen.displayName, preOpen.isGroup, preOpen.avatarUrl, preOpen.streakDays, preOpen.streakLitToday)) {
                        stats.click++;
                        reportProgress('Đã tìm thấy ' + discoveredCount + ' cuộc trò chuyện');
                    }
                }

                newFoundInPass = 0;
                chatIndex = 0;
                scanNextItem();
            }, 320);
            return;
        }
        if (Date.now() - startedAt >= 15000) {
            reportDone('Không tìm thấy cuộc trò chuyện nào. Hãy đảm bảo đã đăng nhập TikTok.');
            return;
        }
        setTimeout(function () { waitForInboxReady(startedAt); }, 120);
    };

    ensureNetCache();
    extractOwnProfile();
    reportProgress('Đang quét hộp thư TikTok...');
    waitForInboxReady(Date.now());
})();
