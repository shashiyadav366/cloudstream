package com.lagradost.cloudstream3.ui.browser

import android.net.Uri
import com.lagradost.cloudstream3.ui.browser.BrowserFilterLists.Rules
import org.json.JSONArray
import java.util.Locale

/**
 * Dependency-free request filter for the in-app browser.
 *
 * It reduces ads and trackers but is not a guarantee: sites can change endpoints at any time.
 * Nothing is decrypted and nothing is bypassed; the browser simply refuses to fetch matched
 * resources, the way a normal content blocker does.
 */
object AdBlockEngine {

    /** Domains whose subdomains are ad/tracker infrastructure. */
    private val blockedDomains = setOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "googletagservices.com",
        "googletagmanager.com",
        "google-analytics.com",
        "adservice.google.com",
        "2mdn.net",
        "serving-sys.com",
        "adnxs.com",
        "adsrvr.org",
        "rubiconproject.com",
        "pubmatic.com",
        "openx.net",
        "criteo.com",
        "criteo.net",
        "casalemedia.com",
        "smartadserver.com",
        "adform.net",
        "media.net",
        "contextweb.com",
        "indexww.com",
        "bidswitch.net",
        "sharethrough.com",
        "teads.tv",
        "spotxchange.com",
        "yieldmo.com",
        "amazon-adsystem.com",
        "moatads.com",
        "adsafeprotected.com",
        "doubleverify.com",
        "quantserve.com",
        "scorecardresearch.com",
        "taboola.com",
        "outbrain.com",
        "mgid.com",
        "revcontent.com",
        "zergnet.com",
        "content.ad",
        "adblade.com",
        "bidvertiser.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "propellerpops.com",
        "onclkds.com",
        "clickadu.com",
        "hilltopads.net",
        "adsterra.com",
        "adcash.com",
        "exoclick.com",
        "exosrv.com",
        "juicyads.com",
        "trafficjunky.net",
        "trafficfactory.biz",
        "trafficstars.com",
        "revenuehits.com",
        "ero-advertising.com",
        "adnium.com",
        "adspyglass.com",
        "applovin.com",
        "unityads.unity3d.com",
        "adcolony.com",
        "inmobi.com",
        "chartboost.com",
        "vungle.com",
        "ironsrc.com",
        "supersonicads.com",
        "startappservice.com",
        "branch.io",
        "appsflyer.com",
        "adjust.com",
        "kochava.com",
        "newrelic.com",
        "bugsnag.com",
        "sentry.io",
        // Xiaoshenke/fullporner VAST stack. Blocking the ad tag stops the 2-3 pre-roll
        // creatives from loading at all, so only the real movie stream is detected.
        "fozekikikiminu.com",
        // Abxxx/advertising stack: push notifications, popunders, VAST and interstitials.
        "tubecup.net",
        "gggpppht.com",
        "yomeno.xyz",
        "vstserv.com",
        "vstvstsa.com",
        "clladss.com",
        "takedmca.com",
        "amazingcontent.site",
        "tapioni.com",
        "obsceneoffers.com",
        "boannre.com",
        "rtb.zog.link",
        "cherrytv.media",
        "enrtx.com",
        "rtbsuperhub.com",
        "mnaspm.com",
        "innaxx.com",
        "quixova.com",
        "nexttads.com",
        "ajscdn.com",
        "inppcdn.com",
        // TubeCorp/txxx embeds: push notifications, VAST, popunders and click trackers.
        "ahw2lok.txxx.com",
        "iloptrex.com",
        "nereserv.com",
        "vidvas3.com",
        "poloptrex.com",
        "flepquix.com",
        "chioclick.com",
        "directsle.com",
        "viikuhe.com",
        "cmonbae.com",
        "smartfloralab.com",
        "xpeach.app",
        "engine.trialhd.com",
        "fhgte.com",
        "faphouse4k.com",
    )

    private val blockedHostSuffixes = setOf(
        "batspathes.com",
        "haloshade.top",
        "sparkwick.top",
        "lumenbox.top",
        "starlantern.top",
        "neonvase.top",
        "prismdesk.top",
        "buswashsolarpanel.click",
        "carwashonline.site",
        "cashmanages.online",
        "nectronincllc.store",
    )

    /** Hosts that look like ad services but are commonly required for the page to work. */
    private val allowedHosts = setOf(
        "challenges.cloudflare.com",
        "static.cloudflareinsights.com",
    )

    private val blockedPathFragments = listOf(
        "/pagead/",
        "/adserver/",
        "/adsystem/",
        "/vast/",
        "/vpaid/",
        "/preroll/",
        "/popunder/",
        "/popup-ad/",
        "/adsbygoogle.js",
        "/pubads_impl",
        "/gpt.js",
        "/prebid",
        "/ad_status.js",
        "/advertisement-",
        // TubeCorp loads its ad stack from versioned paths on the player's static CDN.
        "/75yd28g1l3/",
    )

    /** Narrow YouTube-only paths. Never applied to the main document. */
    private val youtubeBlockedPaths = listOf(
        "/pagead/",
        "/youtubei/v1/player/ad",
        "/youtubei/v1/ad",
        "/api/ads/",
        "/ads/",
    )

    /**
     * Paths typical of click-through ad redirects. Only used for cross-site main-frame
     * navigations, so a site's own /ads page is not broken.
     */
    private val adRedirectPathFragments = listOf(
        "/ads",
        "/ad/",
        "/ad-",
        "/advert",
        "/advertise",
        "/banner",
        "/popunder",
        "/popup",
        "/pop/",
        "/redirect",
        "/redir",
        "/goto",
        "/go/",
        "/out/",
        "/click",
        "/clk",
        "/track",
        "/affiliate",
        "/lp/",
        "/landing",
        "/cpa",
        "/lead",
        "/promo",
    )

    private val builtInSelectors = listOf(
        "ins.adsbygoogle",
        ".adsbygoogle",
        "[id^=\"google_ads_\"]",
        "[id^=\"div-gpt-ad\"]",
        "[data-ad-slot]",
        "[data-ad-client]",
        "iframe[src*=\"doubleclick.net\"]",
        "iframe[src*=\"googlesyndication.com\"]",
        "iframe[src*=\"googleadservices.com\"]",
        "iframe[src*=\"adnxs.com\"]",
        "iframe[src*=\"taboola.com\"]",
        "iframe[src*=\"outbrain.com\"]",
        "[id^=\"ad-slot\"]",
        "[class^=\"ad-slot\"]",
        "[class*=\" ad-slot\"]",
        "[class*=\"ad-banner\"]",
        "[id*=\"popunder\"]",
        "[class*=\"popunder\"]",
        "[class*=\"popup-ad\"]",
        "[id*=\"popup-ad\"]",
        ".ytp-ad-overlay-container",
        ".ytp-ad-text",
        ".ad-container",
        "[class*=\"advertisement\"]",
    )

    /**
     * Returns true when a subresource should be dropped.
     *
     * [isMainFrame] is checked first so a blocked domain can never prevent the user from opening
     * the site itself. A per-site allowlist can disable all filtering for a page.
     */
    fun shouldBlock(
        rawUrl: String,
        pageUrl: String? = null,
        isMainFrame: Boolean = false,
    ): Boolean {
        if (isMainFrame || !BrowserSettings.adBlockEnabled) return false

        val url = rawUrl.trim()
        if (url.isEmpty() || url.startsWith("data:", true) || url.startsWith("blob:", true)) return false

        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return false

        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (BrowserSettings.isSiteAllowed(pageUrl ?: url)) return false
        if (hostMatchesAny(host, allowedHosts)) return false

        val rules = if (BrowserSettings.useFilterLists) BrowserFilterLists.rules() else Rules()
        if (hostMatchesAny(host, rules.allowedDomains)) return false

        // A real media URL must never be dropped by an over-broad filter rule. Ads are still
        // handled by the request/domain rules below when they are not media files. Individual
        // HLS segments are intentionally not playable candidates, but they are still media
        // requests and must never be blocked while a page is streaming video.
        if (MediaSniffer.detect(url) != null ||
            MediaSniffer.isTsMediaUrl(url) ||
            MediaSniffer.isInitSegment(url)
        ) return false

        if (hostMatchesAny(host, blockedHostSuffixes) ||
            hostMatchesAny(host, blockedDomains) ||
            hostMatchesAny(host, rules.blockedDomains)
        ) return true

        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        if (rules.allowedPaths.any(path::contains)) return false
        if (blockedPathFragments.any(path::contains)) return true
        if (rules.blockedPaths.any(path::contains)) return true

        if (host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be") {
            if (youtubeBlockedPaths.any(path::contains)) return true
        }

        return false
    }

    /**
     * True when a main-frame navigation looks like a click-through ad redirect.
     *
     * Brave-style behaviour: the browser never follows ad-network links from page content. Only
     * cross-site jumps are matched, and a per-site allowlist can opt out. This is heuristic, not
     * a guarantee: new ad domains appear all the time.
     */
    fun isAdRedirect(rawUrl: String, pageUrl: String?): Boolean {
        if (!BrowserSettings.adBlockEnabled) return false
        val url = rawUrl.trim()
        if (url.isEmpty() || !MediaSniffer.isHttpUrl(url)) return false

        val page = pageUrl?.takeIf(MediaSniffer::isHttpUrl)
        if (page != null && BrowserSettings.isSiteAllowed(page)) return false
        if (BrowserSettings.isSiteAllowed(url)) return false

        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (hostMatchesAny(host, allowedHosts)) return false

        val rules = if (BrowserSettings.useFilterLists) BrowserFilterLists.rules() else Rules()
        if (hostMatchesAny(host, rules.allowedDomains)) return false
        if (hostMatchesAny(host, blockedDomains) ||
            hostMatchesAny(host, blockedHostSuffixes) ||
            hostMatchesAny(host, rules.blockedDomains)
        ) return true

        val pageHost = page?.let { runCatching { Uri.parse(it).host }.getOrNull() }
            ?.lowercase(Locale.ROOT)?.trimEnd('.')
        if (pageHost != null && sameSite(host, pageHost)) return false

        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        if (rules.allowedPaths.any(path::contains)) return false
        return adRedirectPathFragments.any(path::contains)
    }

    /**
     * Host-only ad check. [isAdResource] deliberately exempts anything that looks like media,
     * so an ad MP4 loaded from an ad CDN still needs to be filtered out of the detected list.
     */
    fun isAdHost(rawUrl: String): Boolean {
        val host = runCatching { Uri.parse(rawUrl.trim()).host }.getOrNull()
            ?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        return hostMatchesAny(host, blockedDomains) ||
                hostMatchesAny(host, blockedHostSuffixes)
    }

    /**
     * True for resources that come from ad infrastructure even when they look like media.
     * Used to keep preroll ads out of the media list and out of auto-play.
     */
    fun isAdResource(rawUrl: String, pageUrl: String?): Boolean {
        if (!BrowserSettings.adBlockEnabled) return false
        val url = rawUrl.trim()
        if (url.isEmpty() || !MediaSniffer.isHttpUrl(url)) return false
        if (BrowserSettings.isSiteAllowed(pageUrl ?: url)) return false

        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (hostMatchesAny(host, allowedHosts)) return false

        val rules = if (BrowserSettings.useFilterLists) BrowserFilterLists.rules() else Rules()
        if (hostMatchesAny(host, rules.allowedDomains)) return false

        // The main blocker already keeps real media unblocked. This early check must match it,
        // otherwise a filter rule can drop a live HLS manifest or its numbered .ts segments before
        // ExoPlayer sees them, which surfaces as error 3003.
        if (MediaSniffer.detect(url) != null ||
            MediaSniffer.isTsMediaUrl(url) ||
            MediaSniffer.isInitSegment(url)
        ) return false

        if (hostMatchesAny(host, blockedDomains) ||
            hostMatchesAny(host, blockedHostSuffixes) ||
            hostMatchesAny(host, rules.blockedDomains)
        ) return true

        val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
        if (rules.allowedPaths.any(path::contains)) return false
        if (blockedPathFragments.any(path::contains) || rules.blockedPaths.any(path::contains)) return true

        if (host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be") {
            if (youtubeBlockedPaths.any(path::contains)) return true
        }
        return false
    }

    /**
     * Cosmetic filtering injected after load. Uses no JavaScript bridge: it only adds CSS,
     * neutralises window.open, and blocks obvious ad links before page scripts handle the click.
     */
    fun hideAdsScript(): String {
        val selectors = (builtInSelectors + if (BrowserSettings.useFilterLists) {
            BrowserFilterLists.rules().cosmeticSelectors
        } else emptySet()).distinct()
        val selectorJson = JSONArray(selectors).toString()
        val adHostJson = JSONArray(blockedDomains + blockedHostSuffixes).toString()
        val adPathJson = JSONArray(adRedirectPathFragments + blockedPathFragments).toString()

        return """
            (function () {
              var id = '__cs_adblock_style';
              var style = document.getElementById(id);
              if (!style) {
                style = document.createElement('style');
                style.id = id;
                (document.head || document.documentElement).appendChild(style);
              }
              try { style.textContent = $selectorJson.join(' { display: none !important; visibility: hidden !important; } ') + ' { display: none !important; visibility: hidden !important; }'; } catch (e) { }
              try {
                if (!window.__cs_popup_guard) {
                  window.__cs_popup_guard = true;
                  window.open = function () { return null; };
                }
              } catch (e) { }
              try {
                if (!window.__cs_click_guard) {
                  window.__cs_click_guard = true;
                  var adHosts = $adHostJson;
                  var adPaths = $adPathJson;
                  function sameSite(a, b) {
                    if (a === b) return true;
                    var pa = String(a).split('.');
                    var pb = String(b).split('.');
                    return pa.slice(-2).join('.') === pb.slice(-2).join('.');
                  }
                  function isAdLink(href) {
                    try {
                      var u = new URL(String(href), location.href);
                      if (u.protocol !== 'http:' && u.protocol !== 'https:') return false;
                      if (sameSite(u.hostname, location.hostname)) return false;
                      var host = u.hostname.toLowerCase();
                      for (var i = 0; i < adHosts.length; i++) {
                        var domain = adHosts[i];
                        if (host === domain || host.slice(-(domain.length + 1)) === '.' + domain) return true;
                      }
                      var path = u.pathname.toLowerCase();
                      for (var j = 0; j < adPaths.length; j++) {
                        if (path.indexOf(adPaths[j]) !== -1) return true;
                      }
                    } catch (e) { }
                    return false;
                  }
                  document.addEventListener('click', function (e) {
                    try {
                      var el = e.target;
                      while (el && el.nodeType !== 1) el = el.parentNode;
                      while (el && el.tagName !== 'A' && el.tagName !== 'FORM' && el.tagName !== 'BUTTON') el = el.parentNode;
                      if (!el) return;
                      var href = el.href || el.action;
                      if (isAdLink(href)) {
                        e.preventDefault();
                        e.stopPropagation();
                      }
                    } catch (err) { }
                  }, true);
                }
              } catch (e) { }
            })();
        """.trimIndent()
    }

    /**
     * Removes ad breaks at the player-configuration level before the site builds its player.
     *
     * Blocking only the VAST request is not enough: some JWPlayer setups wait for that ad to
     * finish and never start the real video when the request is refused. This runs at document
     * start, wraps JWPlayer as soon as it appears, and drops `advertising`/`playAd` so enabling
     * the blocker consistently helps instead of sometimes stalling playback.
     */
    fun playerAdNeutralizerScript(): String = """
        (function () {
          if (window.__cs_player_ad_neutralizer) return;
          window.__cs_player_ad_neutralizer = true;

          function stripAdConfig(config) {
            try {
              if (!config || typeof config !== 'object') return;
              if (config.advertising) delete config.advertising;
              if (Array.isArray(config.playlist)) {
                for (var i = 0; i < config.playlist.length; i++) {
                  var item = config.playlist[i];
                  if (item && item.advertising) delete item.advertising;
                }
              }
            } catch (e) { }
          }

          function patchPlayer(player) {
            if (!player || player.__csAdPatched) return player;
            try { player.__csAdPatched = true; } catch (e) { }
            try {
              if (typeof player.playAd === 'function') {
                player.playAd = function () {
                  try { return Promise.resolve(false); } catch (e) { return undefined; }
                };
              }
            } catch (e) { }
            try {
              if (typeof player.setup === 'function') {
                var originalSetup = player.setup;
                player.setup = function (config) {
                  stripAdConfig(config);
                  var result = originalSetup.apply(this, arguments);
                  patchPlayer(result || this);
                  return result;
                };
              }
            } catch (e) { }
            return player;
          }

          function wrapJwplayer(fn) {
            if (typeof fn !== 'function' || fn.__csAdWrapped) return fn;
            var wrapped = function () { return patchPlayer(fn.apply(this, arguments)); };
            wrapped.__csAdWrapped = true;
            try {
              Object.keys(fn).forEach(function (key) { wrapped[key] = fn[key]; });
            } catch (e) { }
            return wrapped;
          }

          var realJwplayer;
          try { realJwplayer = window.jwplayer; } catch (e) { }
          if (typeof realJwplayer === 'function') {
            try { window.jwplayer = wrapJwplayer(realJwplayer); } catch (e) { }
          } else if (typeof realJwplayer === 'undefined') {
            // jwplayer.js is loaded dynamically after this script runs. Intercept the assignment
            // so the wrapper is installed before the page calls jwplayer(...).setup(...).
            var stored;
            try {
              Object.defineProperty(window, 'jwplayer', {
                configurable: true,
                get: function () { return stored; },
                set: function (value) { stored = wrapJwplayer(value); }
              });
            } catch (e) { }
          }

          // abxxx publishes its VAST tag here before player setup. Keep the object so page code
          // does not throw, but never give the player a tag to play.
          var vast = { tag: '', rtb: [] };
          try {
            Object.defineProperty(window, 'videoadvertising2', {
              configurable: true,
              get: function () { return vast; },
              set: function (value) {
                try {
                  if (value && typeof value === 'object' && Array.isArray(value.rtb)) vast.rtb = value.rtb;
                } catch (e) { }
              }
            });
          } catch (e) { }
        })();
    """.trimIndent()

    /**
     * YouTube-specific guard injected on YouTube pages. It strips ad data from every youtubei
     * response, then hides/removes ad elements in both the document and all open shadow roots.
     */
    fun youtubeAdGuardScript(): String = """
        (function () {
          window.__cs_yt_ad_guard = true;

          // Ads are not loaded from a separate ad host: YouTube puts ad breaks inside the normal
          // youtubei/v1/player JSON response. Remove only the ad fields so the real video still
          // loads, and do it before the page script parses that response.
          var adKeys = [
              'adBreaks', 'adBreak', 'adPlacements', 'playerAds', 'instreamAds',
              'instreamAdvertising', 'adSlots', 'adSlot', 'adServingContext', 'adParams',
              'adSlotRenderer', 'adRenderer', 'displayAdRenderer', 'inFeedAdLayoutRenderer',
              'promotedSparklesWebRenderer', 'adEngagementPanel', 'engagementPanelAdRenderer',
              'adBadgeRenderer', 'companionAdRenderer', 'companionAd', 'adMetadata',
              'paidContentOverlayRenderer', 'adBannerRenderer'
            ];
            function stripAdFields(value) {
              if (!value || typeof value !== 'object') return false;
              var changed = false;
              if (Array.isArray(value)) {
                for (var i = 0; i < value.length; i++) {
                  if (stripAdFields(value[i])) changed = true;
                }
                return changed;
              }
              for (var key in value) {
                if (!Object.prototype.hasOwnProperty.call(value, key)) continue;
                if (adKeys.indexOf(key) !== -1) {
                  delete value[key];
                  changed = true;
                } else if (stripAdFields(value[key])) {
                  changed = true;
                }
              }
              return changed;
            }
            function cleanYoutubeText(text) {
              try {
                if (String(text).trim().charAt(0) !== '{') return text;
                var data = JSON.parse(text);
                return stripAdFields(data) ? JSON.stringify(data) : text;
              } catch (e) { return text; }
            }
            function isAdEndpoint(input) {
              try {
                var url = typeof input === 'string' ? input :
                  (input && (input.url || String(input))) || '';
                url = String(url);
                return /\/youtubei\/v1\//.test(url) ||
                  /\/pagead\//.test(url) ||
                  /\/api\/ads\//.test(url);
              } catch (e) { return false; }
            }
            // Re-install if the page replaces fetch/XHR after an earlier injection. The marker on
            // each wrapper prevents stacking wrappers while still recovering from replacement.
            var nativeFetch = window.fetch;
            if (typeof nativeFetch === 'function' && !nativeFetch.__csWrapped) {
              var wrappedFetch = function (input, init) {
                if (!isAdEndpoint(input)) return nativeFetch.apply(this, arguments);
                return nativeFetch.apply(this, arguments).then(function (response) {
                  if (!response || typeof response.text !== 'function' ||
                      typeof Response === 'undefined') return response;
                  var type = (response.headers && response.headers.get)
                    ? (response.headers.get('content-type') || '') : '';
                  // Some youtubei calls use binary/protobuf bodies. Never rewrite those: parsing
                  // them as text would corrupt the real response.
                  if (type.toLowerCase().indexOf('json') === -1) return response;
                  return response.text().then(function (text) {
                    var cleaned = new Response(cleanYoutubeText(text), {
                      status: response.status,
                      statusText: response.statusText,
                      headers: response.headers
                    });
                    try {
                      Object.defineProperty(cleaned, 'url', { value: response.url });
                    } catch (e) { }
                    return cleaned;
                  });
                });
              };
              wrappedFetch.__csWrapped = true;
              window.fetch = wrappedFetch;
            }
            try {
              var nativeOpen = XMLHttpRequest.prototype.open;
              if (typeof nativeOpen === 'function' && !nativeOpen.__csWrapped) {
                var wrappedOpen = function (method, url) {
                  this.__csPlayerRequest = isAdEndpoint(url);
                  return nativeOpen.apply(this, arguments);
                };
                wrappedOpen.__csWrapped = true;
                XMLHttpRequest.prototype.open = wrappedOpen;
              }
              var textDescriptor = Object.getOwnPropertyDescriptor(
                XMLHttpRequest.prototype, 'responseText'
              );
              if (textDescriptor && textDescriptor.get && !textDescriptor.get.__csWrapped) {
                var getResponseText = function () {
                  var value = textDescriptor.get.call(this);
                  return this.__csPlayerRequest && typeof value === 'string'
                    ? cleanYoutubeText(value) : value;
                };
                getResponseText.__csWrapped = true;
                Object.defineProperty(XMLHttpRequest.prototype, 'responseText', {
                  configurable: true,
                  enumerable: textDescriptor.enumerable,
                  get: getResponseText
                });
              }
              var responseDescriptor = Object.getOwnPropertyDescriptor(
                XMLHttpRequest.prototype, 'response'
              );
              if (responseDescriptor && responseDescriptor.get && !responseDescriptor.get.__csWrapped) {
                var getResponse = function () {
                  var value = responseDescriptor.get.call(this);
                  if (this.__csPlayerRequest) {
                    if (typeof value === 'string') return cleanYoutubeText(value);
                    if (value && Object.prototype.toString.call(value) === '[object Object]') {
                      stripAdFields(value);
                    }
                  }
                  return value;
                };
                getResponse.__csWrapped = true;
                Object.defineProperty(XMLHttpRequest.prototype, 'response', {
                  configurable: true,
                  enumerable: responseDescriptor.enumerable,
                  get: getResponse
                });
              }
            } catch (e) { }

          // YouTube renders ads inside Polymer shadow roots. A document-level querySelector or
          // stylesheet cannot see them, which is why player-only ad stripping still left ads all
          // over the site. Every root must be styled and cleaned separately.
          var selectors = [
            'ytd-video-ads', '.video-ads', '.ytp-ad-module', '.ytp-ad-player-overlay',
            '.ytp-ad-overlay-container', '.ytp-ad-image-overlay', '.ytp-ad-text',
            '.ytp-ad-preview-container', '.ytp-ad-action-interceptor', '.ytp-ad-progress',
            '.ytp-ad-progress-list', '.ytp-ad-duration-remaining', '.ytp-ad-message-container',
            '.ytp-ad-clickable-container', '.ytp-ad-overlay-slot', '.ytp-ad-bumper',
            'ytd-ad-slot-renderer', 'ytd-ad-slot-binder', 'ytd-display-ad-renderer',
            'ytd-in-feed-ad-layout-renderer', 'ytd-promoted-sparkles-web-renderer',
            'ytd-ads-engagement-panel', 'ytd-companion-slot-renderer',
            '.ytp-ad-skip-button-container', '[class*="ytp-ad-skip-button"]',
            '[ad-slot-type]', '[is-ad]', '[data-ad-slot]', '[id^="google_ads_"]'
          ];
          var skipSelectors = [
            'button.ytp-ad-skip-button', 'button.ytp-ad-skip-button-modern',
            '[class*="ytp-ad-skip-button"]', 'button[aria-label*="Skip ad"]',
            'button[title*="Skip ad"]', '.ytp-ad-skip-button-container'
          ];
          var css = selectors.map(function (selector) {
            return selector + ' { display: none !important; visibility: hidden !important; }';
          }).join('\n');
          var selectorQuery = selectors.join(',');
          var skipQuery = skipSelectors.join(',');
          var observedRoots = [];

          function visitRoots(fn) {
            function visit(root) {
              if (!root || !root.querySelectorAll) return;
              fn(root);
              var nodes = root.querySelectorAll('*');
              for (var i = 0; i < nodes.length; i++) {
                if (nodes[i].shadowRoot) visit(nodes[i].shadowRoot);
              }
            }
            visit(document);
          }

          function styleRoot(root) {
            try {
              var style = root.getElementById ? root.getElementById('__cs_yt_ad_style') : null;
              if (!style) {
                style = (root.ownerDocument || document).createElement('style');
                style.id = '__cs_yt_ad_style';
                (root.head || root).appendChild(style);
              }
              if (style.textContent !== css) style.textContent = css;
            } catch (e) { }
          }

          function cleanupRoot(root) {
            try {
              var ads = root.querySelectorAll(selectorQuery);
              for (var i = ads.length - 1; i >= 0; i--) {
                try {
                  if (ads[i].remove) ads[i].remove();
                  else if (ads[i].parentNode) ads[i].parentNode.removeChild(ads[i]);
                } catch (e) { }
              }
            } catch (e) { }
            try {
              var skips = root.querySelectorAll(skipQuery);
              for (var j = 0; j < skips.length; j++) {
                try { skips[j].click(); } catch (e) { }
              }
            } catch (e) { }
            try {
              var showing = root.querySelectorAll('.ad-showing');
              for (var k = 0; k < showing.length; k++) {
                try { showing[k].classList.remove('ad-showing'); } catch (e) { }
              }
            } catch (e) { }
          }

          function cleanup() {
            try {
              // Embedded initial data can also carry ad breaks when a response was inlined.
              if (window.ytInitialPlayerResponse && typeof window.ytInitialPlayerResponse === 'object') {
                stripAdFields(window.ytInitialPlayerResponse);
              }
              if (window.ytInitialData && typeof window.ytInitialData === 'object') {
                stripAdFields(window.ytInitialData);
              }
            } catch (e) { }
            visitRoots(function (root) {
              styleRoot(root);
              observeRoot(root);
              cleanupRoot(root);
            });
          }

          function observeRoot(root) {
            if (!root || observedRoots.indexOf(root) !== -1) return;
            observedRoots.push(root);
            try {
              new MutationObserver(cleanup).observe(root, {
                childList: true, subtree: true
              });
            } catch (e) { }
          }

          if (!window.__cs_yt_dom_guard) {
            window.__cs_yt_dom_guard = true;
            observeRoot(document.documentElement || document);
            try { setInterval(cleanup, 50); } catch (e) { }
          }
          cleanup();
        })();
    """.trimIndent()

    private fun hostMatchesAny(host: String, domains: Set<String>): Boolean =
        domains.any { domain -> host == domain || host.endsWith(".$domain") }

    private fun sameSite(first: String, second: String): Boolean {
        if (first == second) return true
        val firstParts = first.split('.')
        val secondParts = second.split('.')
        return firstParts.takeLast(2).joinToString(".") == secondParts.takeLast(2).joinToString(".")
    }
}
