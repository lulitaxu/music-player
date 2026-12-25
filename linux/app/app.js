"use strict";

const $ = (sel) => document.querySelector(sel);
const view = $("#view");
if (typeof window.__arzxshUserCss === "string") {
  const userStyle = document.createElement("style");
  userStyle.id = "arzxsh-user-css";
  userStyle.textContent = window.__arzxshUserCss;
  document.head.appendChild(userStyle);
}

function esc(s) {
  return String(s ?? "").replace(/[&<>"']/g, (c) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;",
  }[c]));
}
function cssUrl(u) {
  const extra = { "(": "%28", ")": "%29", "'": "%27" };
  const safe = String(u).replace(/["'()\\\s\u0000-\u001f\u007f]/g,
    (c) => extra[c] || encodeURIComponent(c));
  return `url("${safe}")`;
}
function artAt(url, px) {
  if (!url || !/^https:\/\//.test(url)) return url || "";
  let sized = url;
  if (url.includes("googleusercontent.com")) {
    if (/=w\d+-h\d+/.test(url)) sized = url.replace(/=w\d+-h\d+/, `=w${px}-h${px}`);
    else if (!url.split("/").pop().includes("=")) sized = `${url}=w${px}-h${px}`;
  } else if (url.includes("i.ytimg.com")) {
    sized = url.split("?")[0].replace(/\/(maxresdefault|sddefault|hqdefault|mqdefault|default)\.jpg/,
      px <= 226 ? "/mqdefault.jpg" : "/hqdefault.jpg");
  } else {
    return url;
  }
  return `/art?u=${encodeURIComponent(sized)}`;
}
const artSmall = (url) => artAt(url, 226);
const artMed = (url) => artAt(url, 384);
function fmt(sec) {
  if (!isFinite(sec) || sec == null) return "0:00";
  sec = Math.max(0, Math.round(sec));
  return `${Math.floor(sec / 60)}:${String(sec % 60).padStart(2, "0")}`;
}
let apiToken = "";
const tokenReady = fetch("/ui-config")
  .then((r) => r.json())
  .then((d) => { apiToken = d.token || ""; })
  .catch(() => {});
function authHeaders() {
  return apiToken ? { "X-Arzxsh-Token": apiToken } : {};
}
async function api(path, timeoutMs = 20000) {
  await tokenReady;
  const r = await fetch(path, { headers: authHeaders(), signal: AbortSignal.timeout(timeoutMs) });
  if (!r.ok) throw new Error(`HTTP ${r.status}`);
  return r.json();
}
async function apiPost(path, timeoutMs = 60000) {
  await tokenReady;
  const r = await fetch(path, { method: "POST", headers: authHeaders(), signal: AbortSignal.timeout(timeoutMs) });
  if (!r.ok) throw new Error(`HTTP ${r.status}`);
  return r.json();
}
async function apiJson(method, path, body, timeoutMs = 60000) {
  await tokenReady;
  const r = await fetch(path, {
    method,
    signal: AbortSignal.timeout(timeoutMs),
    headers: { ...authHeaders(), "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (!r.ok) {
    let msg = "That did not go through. Check your connection and retry.";
    try {
      const d = await r.json();
      if (d && typeof d.detail === "string" && d.detail) msg = d.detail;
    } catch {}
    const err = new Error(msg);
    err.status = r.status;
    throw err;
  }
  return r.json();
}
function apiPostJson(path, body) { return apiJson("POST", path, body); }
function apiDelete(path) { return apiJson("DELETE", path); }
let aiConfiguredCache = null;
async function aiConfigured(force = false) {
  if (!force && aiConfiguredCache !== null) return aiConfiguredCache;
  try {
    const d = await api("/ai/status");
    aiConfiguredCache = !!(d && d.configured);
    return aiConfiguredCache;
  } catch {
    return false;
  }
}
let toastTimer = null;
let toastHideTimer = null;
function toast(msg) {
  const t = $("#toast");
  t.textContent = msg;
  clearTimeout(toastTimer);
  clearTimeout(toastHideTimer);
  t.classList.remove("hidden", "show");
  void t.offsetWidth;
  t.classList.add("show");
  toastTimer = setTimeout(() => {
    t.classList.remove("show");
    toastHideTimer = setTimeout(() => t.classList.add("hidden"), 240);
  }, 3200);
}

const store = {
  get(key, fallback) {
    try { return JSON.parse(localStorage.getItem(key)) ?? fallback; }
    catch { return fallback; }
  },
  set(key, value) { localStorage.setItem(key, JSON.stringify(value)); },
};
const SETTINGS_KEY = "arzxsh-settings";
const DEFAULT_ACCENT = "#fc3c44";
const prefersReducedMotion = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
const storedSettings = (() => {
  try { return JSON.parse(localStorage.getItem(SETTINGS_KEY)) || {}; }
  catch { return {}; }
})();
const settings = {
  accentMode: ["artwork", "red", "custom"].includes(storedSettings.accentMode)
    ? storedSettings.accentMode : "artwork",
  customAccent: /^#[0-9a-f]{6}$/i.test(storedSettings.customAccent || "")
    ? storedSettings.customAccent : "#3ddc84",
  vizStyle: ["bars", "wave", "off"].includes(storedSettings.vizStyle)
    ? storedSettings.vizStyle : "bars",
  motion: ["full", "reduced"].includes(storedSettings.motion)
    ? storedSettings.motion : (prefersReducedMotion ? "reduced" : "full"),
  theme: ["midnight", "graphite", "espresso", "forest"].includes(storedSettings.theme)
    ? storedSettings.theme : "midnight",
  crossfade: Number.isFinite(storedSettings.crossfade)
    ? Math.max(0, Math.min(12, Math.round(storedSettings.crossfade))) : 6,
  name: typeof storedSettings.name === "string" ? storedSettings.name.slice(0, 40) : "",
  animatedArt: storedSettings.animatedArt !== false,
};
if ((/AppleWebKit/.test(navigator.userAgent) && !/Chrome|Chromium|Edg|OPR/.test(navigator.userAgent)) ||
    (navigator.hardwareConcurrency || 8) <= 4 ||
    (navigator.deviceMemory || 8) <= 4) {
  document.body.classList.add("lowfx");
}
const PRESENCE_KEY = "arzxsh-presence";
function normalizePresenceUrl(value) {
  if (typeof value !== "string" || !value.trim()) return "";
  const raw = value.trim().slice(0, 300);
  try {
    const u = new URL(raw);
    if (u.protocol !== "http:" && u.protocol !== "https:") return raw;
    u.username = "";
    u.password = "";
    u.search = "";
    u.hash = "";
    return u.toString().slice(0, 300);
  } catch { return raw; }
}
const presenceConfig = (() => {
  const raw = store.get(PRESENCE_KEY, {});
  return {
    enabled: raw.enabled === true,
    url: normalizePresenceUrl(raw.url) || "http://127.0.0.1:8799",
    token: typeof raw.token === "string" ? raw.token.slice(0, 300) : "",
    services: {
      discord: !raw.services || raw.services.discord !== false,
      instagram: !raw.services || raw.services.instagram !== false,
      lastfm: !raw.services || raw.services.lastfm !== false,
    },
    igAudience: raw.igAudience === "close_friends" ? "close_friends" : "followers",
  };
})();
function savePresenceConfig() {
  try { localStorage.setItem(PRESENCE_KEY, JSON.stringify(presenceConfig)); } catch {}
}
function presenceEndpoint() {
  try {
    const u = new URL(presenceConfig.url);
    if (u.protocol !== "http:" && u.protocol !== "https:") return null;
    if (u.username || u.password) return null;
    u.search = "";
    u.hash = "";
    if (u.pathname === "/" || u.pathname === "") u.pathname = "/now-playing";
    return u.toString();
  } catch { return null; }
}
const PRESENCE_PRIVACY_KEY = "arzxsh-presence-privacy";
const storedPresencePrivacy = (() => {
  const raw = store.get(PRESENCE_PRIVACY_KEY, {});
  return raw && typeof raw === "object" ? raw : {};
})();
let presencePrivateSession = storedPresencePrivacy.privateSession === true;
let presenceHideUntil = Number.isFinite(storedPresencePrivacy.hideUntil) ? storedPresencePrivacy.hideUntil : 0;
let presenceHiddenTrackKey = typeof storedPresencePrivacy.hiddenTrackKey === "string" && storedPresencePrivacy.hiddenTrackKey
  ? storedPresencePrivacy.hiddenTrackKey.slice(0, 600) : null;
let presencePrivacyVersion = 0;
let presenceLastPost = null;
let presenceUnhideTimer = null;
function savePresencePrivacy() {
  try {
    localStorage.setItem(PRESENCE_PRIVACY_KEY, JSON.stringify({
      privateSession: presencePrivateSession,
      hideUntil: presenceHideUntil,
      hiddenTrackKey: presenceHiddenTrackKey,
    }));
  } catch {}
}
function schedulePresenceUnhide() {
  clearTimeout(presenceUnhideTimer);
  presenceUnhideTimer = null;
  const delay = presenceHideUntil - Date.now();
  if (delay <= 0) return;
  presenceUnhideTimer = setTimeout(() => {
    presenceUnhideTimer = null;
    try {
      if (player.current && player.playing) postPresence("playing", player.current);
    } catch {}
  }, Math.min(delay + 250, 2147483647));
}
function adoptPresencePrivacy(privacy) {
  if (!privacy || typeof privacy !== "object") return;
  let changed = false;
  if (privacy.private_session === true && !presencePrivateSession) {
    presencePrivateSession = true;
    changed = true;
  }
  const until = Number(privacy.hidden_until) * 1000;
  if (Number.isFinite(until) && until > presenceHideUntil) {
    presenceHideUntil = until;
    changed = true;
  }
  if (changed) {
    presenceLastPost = null;
    savePresencePrivacy();
    schedulePresenceUnhide();
    if (typeof paintPresencePrivate === "function") paintPresencePrivate();
  }
}
function presenceTrackKey(track) {
  return track ? `${String(track.title || "").trim().toLowerCase()}|${String(track.artist || "").trim().toLowerCase()}` : null;
}
function presenceSuppressed(track) {
  if (presencePrivateSession) return true;
  if (Date.now() < presenceHideUntil) return true;
  if (presenceHiddenTrackKey && track) {
    if (presenceTrackKey(track) === presenceHiddenTrackKey) return true;
    presenceHiddenTrackKey = null;
    savePresencePrivacy();
  }
  return false;
}
function sendPresence(bridge, path, body, timeoutMs, token = presenceConfig.token) {
  const payload = JSON.stringify(body);
  tokenReady.then(() => {
    try {
      const ctl = new AbortController();
      setTimeout(() => ctl.abort(), timeoutMs);
      const headers = { "Content-Type": "application/json", "X-Presence-Bridge": bridge, ...authHeaders() };
      if (token) headers["X-Presence-Token"] = token;
      fetch(`/presence${path}`, {
        method: "POST", body: payload, signal: ctl.signal, keepalive: true, headers,
      }).catch(() => {});
    } catch {}
  }).catch(() => {});
}
function postPresencePath(path, body) {
  if (!presenceEndpoint()) return;
  sendPresence(presenceConfig.url, path, body, 1500);
}
function hidePresence(scope) {
  if (scope === "song") {
    if (!player.current) return false;
    presenceHiddenTrackKey = presenceTrackKey(player.current);
  }
  if (scope === "hour") presenceHideUntil = Date.now() + 3600000;
  if (scope === "session") presencePrivateSession = true;
  presencePrivacyVersion += 1;
  presenceLastPost = null;
  savePresencePrivacy();
  schedulePresenceUnhide();
  if (!presenceConfig.enabled) return true;
  const body = { scope };
  if (scope === "song" && player.current) {
    body.title = String(player.current.title || "").slice(0, 300);
    body.artist = String(player.current.artist || "").slice(0, 300);
  }
  postPresencePath("/hide", body);
  return true;
}
function unhidePresence() {
  presencePrivateSession = false;
  presenceHideUntil = 0;
  presenceHiddenTrackKey = null;
  presencePrivacyVersion += 1;
  presenceLastPost = null;
  savePresencePrivacy();
  schedulePresenceUnhide();
  if (presenceConfig.enabled) postPresencePath("/unhide", {});
}
function presencePosition(track) {
  try {
    if (!track || !player.current) return 0;
    if (track !== player.current && track.id !== player.current.id) return 0;
    const pos = Number(activeDeck.el.currentTime);
    return Number.isFinite(pos) && pos > 0 ? pos : 0;
  } catch { return 0; }
}
function postPresence(type, track) {
  if (!presenceConfig.enabled) return;
  const suppressed = presenceSuppressed(track);
  if (type === "playing" && suppressed) return;
  const endpoint = presenceEndpoint();
  if (!endpoint) return;
  const startedAt = Date.now() / 1000 - presencePosition(track);
  const postKey = track ? String(track.id || presenceTrackKey(track) || "") : "";
  const servicesSig = `${presenceConfig.services.discord}|${presenceConfig.services.instagram}|${presenceConfig.services.lastfm}|${presenceConfig.igAudience}`;
  if (type === "playing" && presenceLastPost && presenceLastPost.type === "playing"
    && presenceLastPost.key === postKey && presenceLastPost.servicesSig === servicesSig
    && presenceLastPost.endpoint === endpoint && presenceLastPost.token === presenceConfig.token
    && Math.abs(presenceLastPost.startedAt - startedAt) < 2.5) return;
  const body = { type, source: "desktop", services: { ...presenceConfig.services }, ig_audience: presenceConfig.igAudience };
  if (track && !suppressed) {
    body.title = String(track.title || "").slice(0, 300);
    body.artist = String(track.artist || "").slice(0, 300);
    body.album = String(track.album || "").slice(0, 300);
    if (typeof track.artwork === "string" && /^https?:\/\//.test(track.artwork)
      && !/[\s\u0000-\u001f\u007f]/.test(track.artwork)) {
      try {
        const cover = new URL(track.artwork);
        if (!cover.username && !cover.password) body.cover_url = track.artwork.slice(0, 1000);
      } catch {}
    }
    body.started_at = startedAt;
    body.duration_ms = Math.max(0, Math.round((Number(track.duration_s) || 0) * 1000));
  }
  presenceLastPost = { type, key: postKey, servicesSig, startedAt, endpoint, token: presenceConfig.token };
  sendPresence(presenceConfig.url, "/now-playing", body, 800);
}
window.addEventListener("pagehide", () => {
  try { postPresence("stopped", null); } catch {}
});
schedulePresenceUnhide();
let vizMainColor = settings.accentMode === "custom" ? settings.customAccent : DEFAULT_ACCENT;
let vizNpColor = vizMainColor;
const motionReduced = () => settings.motion === "reduced";
function setNpAccent(value) {
  const np = $("#nowPlaying");
  if (value) {
    np.style.setProperty("--np-accent", value);
    document.body.style.setProperty("--np-accent", value);
  } else {
    np.style.removeProperty("--np-accent");
    document.body.style.removeProperty("--np-accent");
  }
}
function saveSettings() {
  try { localStorage.setItem(SETTINGS_KEY, JSON.stringify(settings)); } catch {}
  scheduleSync();
}
function applySettings(save = true) {
  if (save) saveSettings();
  const root = document.documentElement;
  const np = $("#nowPlaying");
  document.body.dataset.theme = settings.theme;
  document.body.classList.toggle("motion-reduced", motionReduced());
  document.body.classList.toggle("viz-off", settings.vizStyle === "off");
  if (settings.accentMode === "custom") {
    root.style.setProperty("--accent", settings.customAccent);
    root.style.setProperty("--on-accent", "#ffffff");
    vizMainColor = settings.customAccent;
  } else if (settings.accentMode === "red") {
    root.style.setProperty("--accent", DEFAULT_ACCENT);
    root.style.setProperty("--on-accent", "#ffffff");
    vizMainColor = DEFAULT_ACCENT;
  } else {
    root.style.removeProperty("--accent");
    root.style.removeProperty("--on-accent");
    vizMainColor = DEFAULT_ACCENT;
  }
  if (settings.accentMode === "red") {
    setNpAccent(DEFAULT_ACCENT);
    vizNpColor = DEFAULT_ACCENT;
  } else if (settings.accentMode === "custom") {
    setNpAccent(settings.customAccent);
    vizNpColor = settings.customAccent;
  } else if (typeof player !== "undefined" && player.current) {
    if (accentCache.has(player.current.id)) {
      const rgb = accentCache.get(player.current.id);
      setNpAccent(rgb);
      vizNpColor = rgb;
    } else {
      setNpAccent(null);
      vizNpColor = DEFAULT_ACCENT;
      applyArtworkAccent(player.current);
    }
  } else {
    setNpAccent(null);
    vizNpColor = DEFAULT_ACCENT;
  }
  const accentSelect = $("#settingAccentMode");
  if (accentSelect) {
    accentSelect.value = settings.accentMode;
    $("#settingCustomAccent").value = settings.customAccent;
    $("#customAccentRow").classList.toggle("hidden", settings.accentMode !== "custom");
    $("#settingVizStyle").value = settings.vizStyle;
    $("#settingMotion").value = settings.motion;
  }
  if (typeof wakeMotionLoop === "function") wakeMotionLoop(350);
}
let syncTimer = null;
let syncBusy = false;
let syncApplying = false;
let syncSignInPending = false;
function scheduleSync() {
  if (syncApplying) return;
  clearTimeout(syncTimer);
  syncTimer = setTimeout(() => { runSyncNow(false).catch(() => {}); }, 5000);
}
function buildSyncState() {
  return {
    playlists: playlists,
    likes: likes,
    settings: { ...settings },
    pinned: pinnedIds(),
    positions: [],
  };
}
function applySyncState(state) {
  if (!state || typeof state !== "object") return;
  syncApplying = true;
  try {
    if (Array.isArray(state.playlists)) {
      playlists = state.playlists;
      store.set("arzxsh.playlists", playlists);
    }
    if (Array.isArray(state.likes)) {
      likes = state.likes;
      store.set("arzxsh.likes", likes);
    }
    if (Array.isArray(state.pinned)) store.set("arzxsh.pinnedPlaylists", state.pinned);
    if (state.settings && typeof state.settings === "object") {
      const s = state.settings;
      if (typeof s.name === "string") settings.name = s.name.trim().slice(0, 40);
      if (["midnight", "graphite", "espresso", "forest"].includes(s.theme)) settings.theme = s.theme;
      if (["artwork", "red", "custom"].includes(s.accentMode)) settings.accentMode = s.accentMode;
      if (/^#[0-9a-f]{6}$/i.test(s.customAccent || "")) settings.customAccent = s.customAccent;
      if (["bars", "wave", "off"].includes(s.vizStyle)) settings.vizStyle = s.vizStyle;
      if (["full", "reduced"].includes(s.motion)) settings.motion = s.motion;
      if (Number.isFinite(s.crossfade)) settings.crossfade = Math.max(0, Math.min(12, Math.round(s.crossfade)));
      if (typeof s.animatedArt === "boolean") settings.animatedArt = s.animatedArt;
      try { localStorage.setItem(SETTINGS_KEY, JSON.stringify(settings)); } catch {}
      applySettings(false);
    }
  } finally {
    syncApplying = false;
  }
  renderSidePlaylists();
  refreshLikeUi();
  const r = routes[routeIdx];
  if (r && ["liked", "playlist", "library", "home"].includes(r.type)) navigate(r, true);
}
async function runSyncNow(manual) {
  if (syncBusy) return null;
  syncBusy = true;
  try {
    await tokenReady;
    const r = await fetch("/sync/run", {
      method: "POST",
      headers: { ...authHeaders(), "Content-Type": "application/json" },
      body: JSON.stringify({ state: buildSyncState() }),
    });
    if (!r.ok) {
      let msg = "Sync did not finish. Please try again.";
      try {
        const d = await r.json();
        if (d && d.detail) msg = d.detail;
      } catch {}
      throw new Error(msg);
    }
    const d = await r.json();
    if (d && d.state && d.signed_in) applySyncState(d.state);
    return d;
  } catch (e) {
    if (manual) toast((e && e.message) || "Sync did not finish. Please try again.");
    throw e;
  } finally {
    syncBusy = false;
  }
}
const GOOGLE_ICON = `<svg viewBox="0 0 24 24" width="18" height="18" aria-hidden="true"><path fill="#4285F4" d="M23.5 12.3c0-.9-.1-1.5-.3-2.2H12v4.3h6.5c-.1 1.1-.8 2.7-2.4 3.8l3.7 2.9c2.3-2.1 3.7-5.2 3.7-9z"/><path fill="#34A853" d="M12 24c3.2 0 5.9-1.1 7.9-2.9l-3.7-2.9c-1 .7-2.4 1.2-4.2 1.2-3.2 0-5.9-2.2-6.9-5.1L1.3 17.2C3.3 21.2 7.3 24 12 24z"/><path fill="#FBBC05" d="M5.1 14.3c-.2-.7-.4-1.5-.4-2.3s.1-1.6.4-2.3L1.3 6.8C.5 8.4 0 10.1 0 12s.5 3.6 1.3 5.2l3.8-2.9z"/><path fill="#EA4335" d="M12 4.7c1.8 0 3 .8 3.7 1.4l3.3-3.2C17.9 1.1 15.2 0 12 0 7.3 0 3.3 2.8 1.3 6.8l3.8 2.9c1-2.9 3.7-5 6.9-5z"/></svg>`;
async function loadSyncAccount() {
  const box = $("#syncAccount");
  if (!box) return;
  let st = null;
  try {
    st = await api("/sync/status");
  } catch {
    box.innerHTML = `
      <div class="setting-row">
        <div>
          <div class="setting-name">Account</div>
          <div class="setting-desc">Could not check your account. Please try again.</div>
        </div>
        <button class="chip-btn" id="syncRetry">Retry</button>
      </div>`;
    $("#syncRetry").onclick = () => loadSyncAccount();
    return;
  }
  if (!st.enabled) {
    box.innerHTML = `
      <div class="setting-row">
        <div>
          <div class="setting-name">Account</div>
          <div class="setting-desc">Account sync is not set up on this device yet. Your playlists, likes and settings stay on this machine.</div>
        </div>
      </div>`;
    return;
  }
  if (!st.signed_in) {
    box.innerHTML = `
      <div class="setting-row">
        <div>
          <div class="setting-name">Account</div>
          <div class="setting-desc">Sign in to keep your playlists, liked songs and settings in sync across your devices.</div>
        </div>
        <button class="chip-btn" id="syncSignIn">${GOOGLE_ICON} Sign in with Google</button>
      </div>
      <div class="setting-row hidden" id="syncErrorRow">
        <div class="setting-desc" id="syncErrorText"></div>
        <button class="chip-btn" id="syncRetry">Retry</button>
      </div>`;
    $("#syncSignIn").onclick = async () => {
      try {
        const d = await api("/sync/auth/start");
        if (d && d.url) {
          syncSignInPending = true;
          window.open(d.url, "_blank");
        }
      } catch {
        const row = $("#syncErrorRow");
        if (row) {
          row.classList.remove("hidden");
          $("#syncErrorText").textContent = "Sign-in could not start. Please try again.";
          $("#syncRetry").onclick = () => loadSyncAccount();
        }
      }
    };
    return;
  }
  const last = st.last_sync ? new Date(st.last_sync).toLocaleString() : "Not synced yet";
  box.innerHTML = `
    <div class="setting-row">
      <div>
        <div class="setting-name">Account</div>
        <div class="setting-desc">${esc(st.email || "Signed in")} · Last synced: ${esc(last)}</div>
      </div>
      <span>
        <button class="chip-btn" id="syncNow">Sync now</button>
        <button class="chip-btn" id="syncOut">Sign out</button>
      </span>
    </div>
    <div class="setting-row hidden" id="syncErrorRow">
      <div class="setting-desc" id="syncErrorText"></div>
      <button class="chip-btn" id="syncRetry">Retry</button>
    </div>`;
  const showSyncError = (msg) => {
    const row = $("#syncErrorRow");
    if (!row) return;
    row.classList.remove("hidden");
    $("#syncErrorText").textContent = msg || "Sync did not finish. Please try again.";
    $("#syncRetry").onclick = () => loadSyncAccount();
  };
  $("#syncNow").onclick = async () => {
    try {
      await runSyncNow(true);
      loadSyncAccount();
    } catch (e) {
      showSyncError(e && e.message);
    }
  };
  $("#syncOut").onclick = async () => {
    try {
      await apiPost("/sync/signout");
    } catch {
      showSyncError("Sign-out did not finish. Please try again.");
      return;
    }
    loadSyncAccount();
  };
}
window.addEventListener("focus", async () => {
  if (!syncSignInPending) return;
  syncSignInPending = false;
  try {
    const st = await api("/sync/status");
    if (st && st.signed_in) {
      await runSyncNow(false);
      const r = routes[routeIdx];
      if (r && r.type === "settings") renderSettings();
    }
  } catch {}
});
let likes = store.get("arzxsh.likes", []);           // full track objects
let recentPlays = store.get("arzxsh.recent", []);    // full track objects
let searchHistory = store.get("arzxsh.searchHistory", []);
let downloads = store.get("arzxsh.downloads", {}); // videoId -> local track id
const isLiked = (id) => likes.some((t) => t.id === id);
function popLikeElements(trackId) {
  const els = [
    ...document.querySelectorAll(`[data-like="${CSS.escape(trackId)}"]`),
    $("#pHeart"), $("#npHeart"),
  ].filter(Boolean);
  els.forEach((el) => {
    el.classList.remove("like-pop");
    void el.offsetWidth;
    el.classList.add("like-pop");
    setTimeout(() => el.classList.remove("like-pop"), 360);
  });
}
function toggleLike(track) {
  const nowLiked = !isLiked(track.id);
  if (!nowLiked) likes = likes.filter((t) => t.id !== track.id);
  else likes = [track, ...likes.filter((t) => t.id !== track.id)];
  store.set("arzxsh.likes", likes);
  scheduleSync();
  refreshLikeUi();
  if (nowLiked) popLikeElements(track.id);
}
function saveSearch(q) {
  q = q.trim();
  if (!q) return;
  searchHistory = [q, ...searchHistory.filter((x) => x.toLowerCase() !== q.toLowerCase())].slice(0, 10);
  store.set("arzxsh.searchHistory", searchHistory);
}
let tasteStats = store.get("arzxsh.taste", {});
if (!tasteStats || typeof tasteStats !== "object" || Array.isArray(tasteStats)) tasteStats = {};
Object.keys(tasteStats).slice(500).forEach((k) => delete tasteStats[k]);
function tasteKey(t) { return `${t.source || "ytmusic"}:${t.id}`; }
function recordTaste(track, skipped) {
  if (!track || !track.id) return;
  const key = tasteKey(track);
  const old = tasteStats[key] || { artist: track.artist || "", plays: 0, skips: 0, last: 0 };
  tasteStats[key] = { artist: track.artist || old.artist, plays: old.plays + (skipped ? 0 : 1), skips: old.skips + (skipped ? 1 : 0), last: skipped ? old.last : Date.now() };
  const keys = Object.keys(tasteStats);
  if (keys.length > 500) keys.slice(0, keys.length - 500).forEach((k) => delete tasteStats[k]);
  store.set("arzxsh.taste", tasteStats);
}
const REC_STOP = new Set(["the","a","an","and","of","to","in","on","feat","ft","featuring","official","audio","video","lyrics","lyric","remaster","remastered","version"]);
function recNorm(v) { return String(v || "").normalize("NFKD").replace(/[\u0300-\u036f]/g, "").toLowerCase().replace(/[^a-z0-9]+/g, " ").trim(); }
function recArtist(t) { return recNorm(t.artist).split(/\b(feat|ft|featuring|with|x)\b/)[0].trim(); }
function recTokens(v) { return new Set(recNorm(v).split(" ").filter((x) => x.length > 2 && !REC_STOP.has(x))); }
function recIdentity(t) { return `${recNorm(t.title)}|${recArtist(t)}`; }
function recJaccard(a, b) { if (!a.size || !b.size) return 0; let n = 0; a.forEach((x) => { if (b.has(x)) n++; }); return n / (a.size + b.size - n); }
function rankTracks(candidates, seeds = [], exclude = [], limit = 30) {
  const now = Date.now();
  const likedKeys = new Set(likes.map(tasteKey));
  const likedArtists = new Set(likes.map(recArtist));
  const excluded = new Set([...exclude, ...seeds].map(tasteKey));
  const excludedIdentity = new Set([...exclude, ...seeds].map(recIdentity));
  const artistPlays = {}, artistSkips = {}, trackPlays = {}, trackSkips = {}, lastPlayed = {};
  recentPlays.forEach((t, i) => {
    const w = Math.exp(-i / 12);
    artistPlays[recArtist(t)] = (artistPlays[recArtist(t)] || 0) + w;
    trackPlays[tasteKey(t)] = (trackPlays[tasteKey(t)] || 0) + 1;
  });
  Object.entries(tasteStats).forEach(([key, v]) => {
    if (!v || typeof v !== "object") return;
    const artist = recNorm(v.artist);
    trackPlays[key] = Math.max(trackPlays[key] || 0, Number(v.plays) || 0);
    trackSkips[key] = Number(v.skips) || 0;
    artistPlays[artist] = (artistPlays[artist] || 0) + (Number(v.plays) || 0) * 0.35;
    artistSkips[artist] = (artistSkips[artist] || 0) + (Number(v.skips) || 0);
    if (v.last) lastPlayed[key] = Number(v.last);
  });
  const merged = new Map();
  (candidates || []).forEach((t, pos) => {
    if (!t || !t.id || !t.title || excluded.has(tasteKey(t)) || excludedIdentity.has(recIdentity(t))) return;
    const sourceScore = 30 / (1 + pos * 0.12);
    const old = merged.get(recIdentity(t));
    if (old) old.score += 7 + sourceScore * 0.25;
    else merged.set(recIdentity(t), { track: t, score: sourceScore });
  });
  const seedArtists = new Set(seeds.map(recArtist));
  const seedTitle = new Set(seeds.flatMap((t) => [...recTokens(t.title)]));
  const seedGenre = new Set(seeds.flatMap((t) => [...recTokens(t.genre)]));
  const seedAlbums = new Set(seeds.map((t) => recNorm(t.album)).filter(Boolean));
  const scored = [...merged.values()].map(({ track, score }) => {
    const key = tasteKey(track), artist = recArtist(track);
    if (artist && seedArtists.has(artist)) score += 26;
    score += recJaccard(recTokens(track.title), seedTitle) * 16;
    score += recJaccard(recTokens(track.genre), seedGenre) * 14;
    if (recNorm(track.album) && seedAlbums.has(recNorm(track.album))) score += 7;
    score += Math.log1p(artistPlays[artist] || 0) * 6 - Math.log1p(artistSkips[artist] || 0) * 8;
    if (likedArtists.has(artist)) score += 9;
    if (likedKeys.has(key)) score += 12;
    score += Math.log1p(trackPlays[key] || 0) * 2.5 - Math.log1p(trackSkips[key] || 0) * 13;
    if (lastPlayed[key]) score -= 26 * Math.exp(-Math.max(0, now - lastPlayed[key]) / 86400000 / 3);
    return { track, score };
  });
  const selected = [];
  while (scored.length && selected.length < limit) {
    let best = 0, bestValue = -Infinity;
    scored.forEach((item, i) => {
      const sameArtist = selected.filter((t) => recArtist(t) === recArtist(item.track)).length;
      const sameAlbum = selected.filter((t) => item.track.album && recNorm(t.album) === recNorm(item.track.album)).length;
      const overlap = Math.max(0, ...selected.map((t) => recJaccard(recTokens(item.track.title), recTokens(t.title))));
      const value = item.score - sameArtist * 24 - sameAlbum * 6 - overlap * 10;
      if (value > bestValue || (value === bestValue && String(item.track.id) < String(scored[best].track.id))) { best = i; bestValue = value; }
    });
    selected.push(scored.splice(best, 1)[0].track);
  }
  return selected;
}
function recSeeds(limit = 3) {
  const pools = [player.current ? [player.current] : [], recentPlays, likes, ...playlists.map((p) => p.tracks || [])];
  const out = [], seen = new Set(), artists = new Set();
  for (const pool of pools) for (const t of pool) {
    if (!t || !t.id || t.source === "local" || seen.has(tasteKey(t)) || (recArtist(t) && artists.has(recArtist(t)))) continue;
    out.push(t); seen.add(tasteKey(t)); if (recArtist(t)) artists.add(recArtist(t));
    if (out.length >= limit) return out;
  }
  return out;
}
async function rankedRadio(seeds, exclude = [], limit = 30) {
  const usable = [...new Map(seeds.filter((t) => t && t.id && t.source !== "local").map((t) => [tasteKey(t), t])).values()].slice(0, 3);
  if (!usable.length) return [];
  const results = await Promise.allSettled(usable.map((t) => api(`/radio?video_id=${encodeURIComponent(t.id)}`)));
  const candidates = results.flatMap((r) => r.status === "fulfilled" ? (r.value.results || []) : []);
  if (!candidates.length && results.every((r) => r.status === "rejected")) throw new Error("radio unavailable");
  return rankTracks(candidates, usable, exclude, limit);
}
async function startRadioSeeds(seeds, label) {
  if (player.radioBusy) return;
  player.radioBusy = true;
  try {
    const fresh = await rankedRadio(seeds, [], 48);
    if (!fresh.length) { toast("Radio is unavailable right now. Try again in a bit."); return; }
    register(fresh, "radioTracks");
    playFromContext(fresh, 0, label || "Radio");
    toast("Radio station started");
  } catch { toast("Radio is unavailable right now. Try again in a bit."); }
  player.radioBusy = false;
}
function notePlayed(track) {
  recordTaste(track, false);
  recentPlays = [track, ...recentPlays.filter((t) => t.id !== track.id)].slice(0, 12);
  store.set("arzxsh.recent", recentPlays);
  renderSideRecent();
  if (track && player.smartShuffle && player.queue.length - player.index - 1 < 2) smartTopUp(track);
}
async function smartTopUp(seed) {
  if (player.smartBusy || !seed || seed.source === "local") return;
  player.smartBusy = true;
  try {
    const inQueue = new Set(player.queue.map((t) => t.id));
    let fresh = [];
    if (await aiConfigured()) {
      try {
        const ref = (t) => ({ title: t.title, artist: t.artist });
        const r = await apiPostJson("/ai/next", {
          current: ref(seed),
          recent: recentPlays.slice(0, 8).map(ref),
          likes: likes.slice(0, 8).map(ref),
        });
        fresh = rankTracks(r.tracks || [], [seed], player.queue, 5);
      } catch (e) {
        if (e && e.status === 409) aiConfiguredCache = false;
        fresh = [];
      }
    }
    if (!fresh.length) {
      fresh = await rankedRadio([seed], player.queue, 5);
    }
    if (fresh.length) {
      register(fresh, null);
      player.queue.push(...fresh.map((t) => ({ ...t, _smart: true })));
      renderQueue();
    }
  } catch {}
  player.smartBusy = false;
}
function paintSmartShuffleBtn() {
  const b = $("#smartShuffleBtn");
  if (b) b.classList.toggle("on", player.smartShuffle);
}

let modalResolve = null;
function askName(title, initial = "") {
  return new Promise((resolve) => {
    modalResolve = resolve;
    $("#modalTitle").textContent = title;
    const input = $("#modalInput");
    input.value = initial;
    $("#modalOverlay").classList.remove("hidden");
    setTimeout(() => { input.focus(); input.select(); }, 30);
  });
}
function closeModal(value) {
  $("#modalOverlay").classList.add("hidden");
  if (modalResolve) { modalResolve(value); modalResolve = null; }
}
$("#modalOk").onclick = () => closeModal($("#modalInput").value.trim() || null);
$("#modalCancel").onclick = () => closeModal(null);
$("#modalOverlay").addEventListener("mousedown", (e) => { if (e.target === e.currentTarget) closeModal(null); });
$("#modalInput").addEventListener("keydown", (e) => {
  e.stopPropagation();
  if (e.key === "Enter") closeModal($("#modalInput").value.trim() || null);
  if (e.key === "Escape") closeModal(null);
});

let playlists = store.get("arzxsh.playlists", []);
function savePlaylists() { store.set("arzxsh.playlists", playlists); scheduleSync(); renderSidePlaylists(); }
function getPlaylist(id) { return playlists.find((p) => p.id === id); }
async function createPlaylist(name) {
  const n = name || await askName("New Playlist", `My Playlist ${playlists.length + 1}`);
  if (!n) return null;
  const p = { id: "pl_" + Date.now().toString(36) + Math.floor(Math.random() * 1e4).toString(36), name: n, tracks: [] };
  playlists = [p, ...playlists];
  savePlaylists();
  return p;
}
let importAbort = null;
async function importPlaylistFromLink() {
  const link = await askName("Import playlist", "");
  if (!link) return;
  const ctrl = new AbortController();
  importAbort = ctrl;
  toast("Fetching playlist… tap Import again to cancel");
  try {
    const data = await api(`/import/playlist?url=${encodeURIComponent(link)}`);
    const wanted = data.tracks || [];
    const found = [];
    const unmatched = [];
    for (let i = 0; i < wanted.length; i++) {
      if (ctrl.signal.aborted) { toast("Import cancelled"); return; }
      toast(`Importing ${i + 1}/${wanted.length}`);
      try {
        const q = encodeURIComponent(`${wanted[i].artist} ${wanted[i].title}`.trim());
        const res = await api(`/search?q=${q}&filter=songs&limit=1`);
        if (res.results && res.results[0]) found.push(res.results[0]);
        else unmatched.push(wanted[i].title);
      } catch { unmatched.push(wanted[i].title); }
    }
    if (!found.length) { toast("No tracks matched"); return; }
    const p = { id: "pl_" + Date.now().toString(36), name: data.title || "Imported playlist", tracks: found };
    playlists = [p, ...playlists];
    savePlaylists();
    toast(unmatched.length ? `Imported ${found.length}, ${unmatched.length} not found` : `Imported ${found.length} tracks`);
    navigate({ type: "playlist", id: p.id });
  } catch {
    toast("Could not fetch that playlist. It must be public.");
  } finally {
    if (importAbort === ctrl) importAbort = null;
  }
}
function addToPlaylist(p, track) {
  if (p.tracks.some((t) => t.id === track.id)) { toast(`Already in ${p.name}`); return; }
  p.tracks = [...p.tracks, track];
  savePlaylists();
  toast(`Added to ${p.name}`);
}
function removeFromPlaylist(p, trackId) {
  p.tracks = p.tracks.filter((t) => t.id !== trackId);
  savePlaylists();
}
function pinnedIds() { return store.get("arzxsh.pinnedPlaylists", []); }
function renderSidePlaylists() {
  const box = $("#sidePlaylists");
  if (!box) return;
  const pins = pinnedIds();
  const ordered = [...playlists].sort((a, b) =>
    (pins.includes(b.id) ? 1 : 0) - (pins.includes(a.id) ? 1 : 0));
  box.innerHTML = ordered.map((p) =>
    `<button class="side-link ${pins.includes(p.id) ? "pinned" : ""}" data-pl="${esc(p.id)}">♪&nbsp; ${esc(p.name)} <span class="side-count">${p.tracks.length}</span></button>`).join("");
  box.querySelectorAll("[data-pl]").forEach((b) => { b.onclick = () => navigate({ type: "playlist", id: b.dataset.pl }); });
}
$("#sideNewPlaylist").onclick = async () => {
  const p = await createPlaylist();
  if (p) navigate({ type: "playlist", id: p.id });
};

const routes = [];
let routeIdx = -1;
function navigate(route, replace = false) {
  if (!replace && routeIdx >= 0 && JSON.stringify(routes[routeIdx]) === JSON.stringify(route)) return;
  routes.splice(routeIdx + 1);
  routes.push(route);
  routeIdx = routes.length - 1;
  renderRoute();
}
function renderRoute() {
  const r = routes[routeIdx];
  $("#backBtn").disabled = routeIdx <= 0;
  $("#fwdBtn").disabled = routeIdx >= routes.length - 1;
  document.querySelectorAll(".nav-item").forEach((b) =>
    b.classList.toggle("active", b.dataset.nav === r.type));
  view.scrollTop = 0;
  if (r.type === "home") renderHome();
  else if (r.type === "search") renderSearch(r.q);
  else if (r.type === "artist") renderArtist(r.id);
  else if (r.type === "album") renderAlbum(r.id);
  else if (r.type === "library") renderLibrary();
  else if (r.type === "liked") renderLiked();
  else if (r.type === "playlist") renderPlaylist(r.id);
  else if (r.type === "local") renderLocal();
  else if (r.type === "vibe") renderVibe();
  else if (r.type === "settings") renderSettings();
}
let routeAnimGen = 0;
let routeAnimScheduled = false;
function animateRouteBlocks() {
  const gen = ++routeAnimGen;
  if (motionReduced()) return;
  const blocks = [...view.children].filter((el) => el.nodeType === 1);
  blocks.forEach((el, i) => {
    el.classList.remove("route-in");
    el.style.transitionDelay = `${Math.min(i * 45, 405)}ms`;
    el.classList.add("route-enter");
  });
  requestAnimationFrame(() => requestAnimationFrame(() => {
    if (gen !== routeAnimGen) return;
    blocks.forEach((el) => el.classList.add("route-in"));
    setTimeout(() => {
      if (gen !== routeAnimGen) return;
      blocks.forEach((el) => {
        el.classList.remove("route-enter", "route-in");
        el.style.transitionDelay = "";
      });
    }, 760);
  }));
}
new MutationObserver(() => {
  if (routeAnimScheduled) return;
  routeAnimScheduled = true;
  requestAnimationFrame(() => {
    routeAnimScheduled = false;
    animateRouteBlocks();
  });
}).observe(view, { childList: true });
$("#backBtn").onclick = () => { if (routeIdx > 0) { routeIdx--; renderRoute(); } };
$("#fwdBtn").onclick = () => { if (routeIdx < routes.length - 1) { routeIdx++; renderRoute(); } };
document.querySelectorAll(".nav-item").forEach((b) =>
  b.addEventListener("click", () => {
    if (b.dataset.nav === "search") { $("#searchInput").focus(); }
    else navigate({ type: b.dataset.nav });
  }));
$("#likedLink").onclick = () => navigate({ type: "liked" });
$("#sideLocalLink").onclick = () => navigate({ type: "local" });
$("#railRadio").onclick = async () => {
  if (!player.current) { toast("Play a song first, then Radio builds a station from it"); return; }
  if (player.radioBusy) return;
  player.radioBusy = true;
  try {
    const fresh = await rankedRadio(recSeeds(3), [player.current], 48);
    if (!fresh.length) { toast("No radio mix found for this song. Try another one."); return; }
    register(fresh, null);
    player.queue = [player.current, ...fresh];
    player.index = 0;
    player.contextName = "Radio";
    renderQueue();
    toast("Radio station started");
  } catch { toast("Radio is unavailable right now. Try again in a bit."); }
  player.radioBusy = false;
};

function dlBtn(track) {
  if (track.source === "local") return "";
  const saved = downloads[track.id];
  return `<button class="heart-btn ${saved ? "liked" : ""}" data-download="${esc(track.id)}" title="${saved ? "Saved for offline" : "Download for offline"}">${saved ? "✓" : "⬇"}</button>`;
}
async function doDownload(track) {
  toast(`Downloading “${track.title}”…`);
  try {
    await tokenReady;
    const r = await fetch(`/download/${encodeURIComponent(track.id)}?title=${encodeURIComponent(track.title)}&artist=${encodeURIComponent(track.artist)}`, { method: "POST", headers: authHeaders() });
    if (!r.ok) throw new Error();
    const data = await r.json();
    downloads[track.id] = data.track.id;
    store.set("arzxsh.downloads", downloads);
    register([data.track], null);
    document.querySelectorAll(`[data-download="${CSS.escape(track.id)}"]`).forEach((b) => {
      b.classList.add("liked"); b.textContent = "✓"; b.title = "Saved for offline";
    });
    syncNpDownload();
    toast(data.already ? "Already saved for offline" : "Saved for offline");
  } catch {
    toast("Download failed. Check your connection and try again.");
  }
}
function heartBtn(track) {
  return `<button class="heart-btn ${isLiked(track.id) ? "liked" : ""}" data-like="${esc(track.id)}" title="Like">${isLiked(track.id) ? "♥" : "♡"}</button>`;
}
function rowHtml(track, i, opts = {}) {
  const cur = player.current && player.current.id === track.id;
  return `<div class="row ${cur ? "current" : ""} ${cur && player.playing ? "playing" : ""}" data-play="${esc(track.id)}" data-ctx="${opts.ctx || ""}" role="button" tabindex="0">
    ${opts.rank ? `<span class="rank">${i + 1}</span>` : ""}
    <img loading="lazy" decoding="async" src="${esc(artSmall(track.artwork))}" alt="">
    <span class="row-main">
      <span class="row-title">${esc(track.title)} ${track.is_explicit ? '<span class="badge-x">E</span>' : ""}<span class="eq"><i></i><i></i><i></i></span></span>
      <span class="row-sub">${esc(track.artist)}${track.album ? " · " + esc(track.album) : ""}</span>
    </span>
    <span class="row-dur">${fmt(track.duration_s)}</span>
    ${dlBtn(track)}
    ${heartBtn(track)}
  </div>`;
}
function cardHtml(item, kind) {
  if (kind === "artist") {
    return `<button class="card round" data-artist="${esc(item.id)}">
      <span class="card-art"><img loading="lazy" decoding="async" src="${esc(artMed(item.artwork))}" alt=""><span class="card-play" data-quickplay-artist="${esc(item.id)}">▶</span></span>
      <div class="card-title">${esc(item.name)}</div>
      <div class="card-sub">Artist</div></button>`;
  }
  return `<button class="card" data-album="${esc(item.id)}">
    <span class="card-art"><img loading="lazy" decoding="async" src="${esc(artMed(item.artwork))}" alt=""><span class="card-play" data-quickplay-album="${esc(item.id)}">▶</span></span>
    <div class="card-title">${esc(item.title)}</div>
    <div class="card-sub">${esc(item.artist || "")}${item.year ? " · " + esc(item.year) : ""}</div></button>`;
}
function songCardHtml(track, ctx) {
  return `<button class="card" data-play="${esc(track.id)}" data-ctx="${ctx}">
    <span class="card-art"><img loading="lazy" decoding="async" src="${esc(artMed(track.artwork))}" alt=""><span class="card-play">▶</span></span>
    <div class="card-title">${esc(track.title)}</div>
    <div class="card-sub">Song · ${esc(track.artist)}</div></button>`;
}
async function quickPlayAlbum(id) {
  try {
    const a = await api(`/album/${encodeURIComponent(id)}`);
    const tracks = (a.tracks || []).map((t) => ({ ...t, album_id: a.id }));
    if (tracks.length) { register(tracks, null); playFromContext(tracks, 0, "Album"); }
  } catch { toast("Couldn't play this album. Try again."); }
}
async function quickPlayArtist(id) {
  try {
    const a = await api(`/artist/${encodeURIComponent(id)}`);
    if (a.songs && a.songs.length) { register(a.songs, null); playFromContext(a.songs, 0, "Artist"); }
  } catch { toast("Couldn't play this artist. Try again."); }
}
const CTX_LABELS = {
  charts: "Trending now", searchSongs: "Search", artistSongs: "Artist",
  albumTracks: "Album", recent: "Jump back in", recentLib: "Recently played",
  recentSide: "Recently played", likedList: "Liked Songs", localList: "On this device",
  playlistTracks: "Playlist", vibeTracks: "Vibe", suggested: "Suggested for you", radioTracks: "Radio",
};
function skeletons(n, h) {
  if (h) return Array.from({ length: n }, () =>
    `<div class="skel" style="height:${h}px;margin-bottom:8px"></div>`).join("");
  return Array.from({ length: n }, () => `<div class="skel skel-row"></div>`).join("");
}
view.addEventListener("click", (e) => {
  const dl = e.target.closest("[data-download]");
  if (dl) {
    e.stopPropagation();
    const t = findTrack(dl.dataset.download);
    if (t && !downloads[t.id]) doDownload(t);
    else if (t) toast("Already saved for offline");
    return;
  }
  const like = e.target.closest("[data-like]");
  if (like) {
    e.stopPropagation();
    const t = findTrack(like.dataset.like);
    if (t) toggleLike(t);
    return;
  }
  const qpAlbum = e.target.closest("[data-quickplay-album]");
  if (qpAlbum) { e.stopPropagation(); quickPlayAlbum(qpAlbum.dataset.quickplayAlbum); return; }
  const qpArtist = e.target.closest("[data-quickplay-artist]");
  if (qpArtist) { e.stopPropagation(); quickPlayArtist(qpArtist.dataset.quickplayArtist); return; }
  const play = e.target.closest("[data-play]");
  if (play) {
    const list = contexts.get(play.dataset.ctx) || [findTrack(play.dataset.play)];
    const idx = list.findIndex((t) => t.id === play.dataset.play);
    if (idx >= 0) playFromContext(list, idx, CTX_LABELS[play.dataset.ctx] || "Songs",
      play.dataset.ctx === "playlistTracks" && routes[routeIdx].type === "playlist" ? routes[routeIdx].id : null);
    return;
  }
  const artist = e.target.closest("[data-artist]");
  if (artist) { navigate({ type: "artist", id: artist.dataset.artist }); return; }
  const album = e.target.closest("[data-album]");
  if (album) { navigate({ type: "album", id: album.dataset.album }); return; }
  const retry = e.target.closest("[data-retry]");
  if (retry) { renderRoute(); }
});

const trackReg = new Map();
const contexts = new Map();
function register(list, ctxName) {
  (list || []).forEach((t) => { if (t && t.id) trackReg.set(t.id, t); });
  if (ctxName) contexts.set(ctxName, list || []);
}
function findTrack(id) { return trackReg.get(id); }

const trackKey = (t) => `${t.source || "ytmusic"}_${t.id}`;
let mixStore = store.get("arzxsh.mix", {});
function getTransition(plId, outTrack, inTrack) {
  if (!plId || !outTrack || !inTrack) return null;
  const byPair = mixStore[plId];
  if (!byPair) return null;
  return byPair[`${trackKey(outTrack)}>${trackKey(inTrack)}`] || null;
}
function setTransition(plId, outTrack, inTrack, tr) {
  if (!mixStore[plId]) mixStore[plId] = {};
  const key = `${trackKey(outTrack)}>${trackKey(inTrack)}`;
  if (tr) mixStore[plId][key] = tr;
  else delete mixStore[plId][key];
  store.set("arzxsh.mix", mixStore);
}
function currentTransition() {
  const auto = { style: "fade", length: settings.crossfade, outSkip: 0, inSkip: 0 };
  if (!player.playlistId) return auto;
  const n = nextIndex(true);
  if (n < 0) return auto;
  const out = player.queue[player.index], inn = player.queue[n];
  return getTransition(player.playlistId, out, inn)
    || (autoMixStore[player.playlistId] ? generateTransition(out, inn) : null)
    || auto;
}

let autoMixStore = store.get("arzxsh.automix", {});
let analysisStore = store.get("arzxsh.analysis", {});
const analysisBusy = new Set();
const analysisFailed = new Set();
function getAnalysis(t) { return t ? analysisStore[trackKey(t)] || null : null; }
async function ensureAnalysis(t, onDone) {
  const key = trackKey(t);
  if (analysisStore[key] || analysisFailed.has(key) || analysisBusy.has(key)) return;
  analysisBusy.add(key);
  try {
    const r = await apiPost(`/analyze?source=${encodeURIComponent(t.source || "ytmusic")}&id=${encodeURIComponent(t.id)}`);
    if (r && r.bpm) { analysisStore[key] = r; store.set("arzxsh.analysis", analysisStore); }
    else analysisFailed.add(key);
  } catch { analysisFailed.add(key); }
  analysisBusy.delete(key);
  if (onDone) onDone();
}
async function primeAnalyses(list, onDone) {
  const missing = list.filter((t) => !getAnalysis(t) && !analysisFailed.has(trackKey(t)));
  if (!missing.length) return;
  try {
    const r = await api(`/analysis?keys=${encodeURIComponent(list.map(trackKey).join(","))}`);
    let got = false;
    for (const t of list) {
      const a = r[trackKey(t)];
      if (a) { analysisStore[trackKey(t)] = a; got = true; }
    }
    if (got) { store.set("arzxsh.analysis", analysisStore); if (onDone) onDone(); }
  } catch {}
  for (const t of list) {
    if (!getAnalysis(t) && !analysisFailed.has(trackKey(t))) await ensureAnalysis(t, onDone);
  }
}
function camelotCost(a, b) {
  if (!a || !b) return 3;
  if (a === b) return 0;
  const pa = /^(\d+)([AB])$/.exec(a), pb = /^(\d+)([AB])$/.exec(b);
  if (!pa || !pb) return 3;
  const na = Number(pa[1]), nb = Number(pb[1]);
  if (na === nb) return 1;
  const step = Math.min((na - nb + 12) % 12, (nb - na + 12) % 12);
  return step === 1 && pa[2] === pb[2] ? 1 : 3;
}
function generateTransition(outT, inT) {
  const A = getAnalysis(outT), B = getAnalysis(inT);
  if (!A || !B) return null;
  const gap = Math.min(Math.abs(A.bpm - B.bpm), Math.abs(A.bpm - 2 * B.bpm), Math.abs(2 * A.bpm - B.bpm));
  const cost = camelotCost(A.camelot, B.camelot);
  let style = "fade", bars = 2;
  if (cost <= 1 && gap <= 6) { style = "blend"; bars = 8; }
  else if (cost <= 1 && gap <= 14) { style = "rise"; bars = 4; }
  let length = Math.round(bars * 4 * 60 / A.bpm);
  length = Math.max(4, Math.min(16, length));
  const durs = [outT.duration_s, inT.duration_s].filter((d) => d > 0);
  if (durs.length) length = Math.max(2, Math.min(length, Math.floor(Math.min(...durs) / 4)));
  let inSkip = 0;
  const beatB = 60 / B.bpm;
  if (typeof B.phase === "number") {
    const durA = outT.duration_s;
    if (durA) {
      const beatA = 60 / A.bpm;
      const T = Math.max(0, durA - length);
      const frac = ((((T - (A.phase || 0)) % beatA) + beatA) % beatA) / beatA;
      inSkip = (((B.phase + frac * beatB) % beatB) + beatB) % beatB;
    } else {
      inSkip = (((B.phase % beatB) + beatB) % beatB);
    }
    inSkip = Math.round(inSkip * 100) / 100;
  }
  let inGain = 1;
  if (typeof A.tailDb === "number" && typeof B.headDb === "number") {
    inGain = Math.pow(10, (A.tailDb - B.headDb) / 20);
    inGain = Math.round(Math.max(0.5, Math.min(1.8, inGain)) * 100) / 100;
  }
  return { style, length, outSkip: 0, inSkip, inGain, auto: true };
}
function smartReorder(list) {
  const analyzed = list.filter((t) => getAnalysis(t));
  const unknown = list.filter((t) => !getAnalysis(t));
  if (analyzed.length < 2) return list;
  const remaining = [...analyzed];
  const out = [remaining.shift()];
  while (remaining.length) {
    const last = getAnalysis(out[out.length - 1]);
    let best = null, bestCost = Infinity;
    for (const cand of remaining) {
      const a = getAnalysis(cand);
      const cost = Math.min(Math.abs(a.bpm - last.bpm) / 10, 4) + camelotCost(last.camelot, a.camelot);
      if (cost < bestCost) { bestCost = cost; best = cand; }
    }
    out.push(best);
    remaining.splice(remaining.indexOf(best), 1);
  }
  return [...out, ...unknown];
}

function greeting() {
  const h = new Date().getHours();
  const name = settings.name ? `, ${esc(settings.name)}` : "";
  const day = Math.floor(Date.now() / 86400000);
  const pick = (arr) => arr[day % arr.length];
  if (h >= 22 || h < 4) return [`Good night${name}`, pick([
    "The late queue is yours.", "Low lights, loud songs.", "Night radio, no skips.",
    "For the ones still awake.", "Slow hours, deep cuts."])];
  if (h < 12) return [`Good morning${name}`, pick([
    "Start the day loud.", "First song sets the tone.", "Coffee can wait, press play.",
    "Your morning rotation.", "Wake up the speakers."])];
  if (h < 17) return [`Good afternoon${name}`, pick([
    "The midday queue.", "Halfway there, keep it playing.", "Sun's up, volume up.",
    "The afternoon rotation.", "A break between everything."])];
  return [`Good evening${name}`, pick([
    "Tonight's rotation.", "Golden hour, good songs.", "The day is done, the queue isn't.",
    "Evening mode: on.", "Songs for the slow hours."])];
}
const MOODS = [
  ["Chill", "chill vibes"], ["Focus", "focus beats"], ["Workout", "workout hits"],
  ["Party", "party hits"], ["Romance", "romantic songs"], ["Drive", "road trip songs"],
];
function moodChipsHtml() {
  return `<div class="mood-row">${MOODS.map(([label, q]) =>
    `<button class="chip-btn" data-mood="${esc(q)}">${label}</button>`).join("")}</div>`;
}
function wireMoodChips() {
  view.querySelectorAll("[data-mood]").forEach((b) =>
    b.addEventListener("click", () => runSearch(b.dataset.mood)));
}
function heavyRotationHtml() {
  if (recentPlays.length <= 6) return "";
  return `<div class="section-title">Heavy rotation</div>
    <div class="rail">${recentPlays.map((t) => songCardHtml(t, "recent")).join("")}</div>`;
}
async function renderHome() {
  const [g, sub] = greeting();
  view.innerHTML = `<div class="greeting">${g}</div><div class="greeting-sub">${sub}</div>
    ${moodChipsHtml()}
    ${recentPlays.length ? `<div class="section-title">Jump back in</div>
      <div class="quick-grid">${recentPlays.slice(0, 6).map((t) => `
        <button class="quick-tile" data-play="${esc(t.id)}" data-ctx="recent">
          <img loading="lazy" decoding="async" src="${esc(artSmall(t.artwork))}" alt="">
          <span><div class="qt-title">${esc(t.title)}</div><div class="qt-sub">${esc(t.artist)}</div></span>
        </button>`).join("")}</div>` : ""}
    ${heavyRotationHtml()}
    <div id="homeSuggested"></div>
    <div id="homeCharts"><div class="section-title">Trending now</div>${skeletons(6)}
    <div class="section-title">Top artists</div>${skeletons(1, 190)}</div>`;
  wireMoodChips();
  register(recentPlays, "recent");
  try {
    const charts = await api("/charts");
    if (routes[routeIdx].type !== "home") return;
    register(charts.songs, "charts");
    register(charts.artists.map((a) => ({ id: a.id })), null);
    const chartsBox = $("#homeCharts");
    if (!chartsBox) return;
    chartsBox.innerHTML = `<div class="section-title">Trending now</div>
      ${charts.songs.slice(0, 15).map((t, i) => rowHtml(t, i, { rank: true, ctx: "charts" })).join("")}
      <div class="section-title">Top artists</div>
      <div class="rail">${charts.artists.map((a) => cardHtml(a, "artist")).join("")}</div>`;
    charts.artists.forEach((a) => trackReg.set(a.id, a));
    const seeds = recSeeds(3);
    if (seeds.length) rankedRadio(seeds, recentPlays.slice(0, 6), 15).then((suggested) => {
      if (routes[routeIdx].type !== "home" || !suggested.length) return;
      const box = $("#homeSuggested");
      if (!box) return;
      register(suggested, "suggested");
      box.innerHTML = `<div class="section-title">Suggested for you</div><div class="greeting-sub">Picked from your plays, likes and skips</div>` +
        suggested.map((t, i) => rowHtml(t, i, { ctx: "suggested" })).join("");
    }).catch(() => {});
  } catch {
    if (routes[routeIdx].type !== "home") return;
    view.innerHTML = `<div class="greeting">${g}</div><div class="greeting-sub">${sub}</div>
      ${moodChipsHtml()}
      ${recentPlays.length ? `<div class="section-title">Jump back in</div>
        <div class="quick-grid">${recentPlays.slice(0, 6).map((t) => `
          <button class="quick-tile" data-play="${esc(t.id)}" data-ctx="recent">
            <img loading="lazy" decoding="async" src="${esc(artSmall(t.artwork))}" alt="">
            <span><div class="qt-title">${esc(t.title)}</div><div class="qt-sub">${esc(t.artist)}</div></span>
          </button>`).join("")}</div>` : ""}
      ${heavyRotationHtml()}
      <div class="section-title">Trending now</div>
      <div class="error-note">Couldn't load the catalog. Check your connection and try again.<button data-retry>Retry</button></div>`;
    wireMoodChips();
    register(recentPlays, "recent");
  }
}

const searchInput = $("#searchInput");
const suggestBox = $("#suggestBox");
let suggestTimer = null;
let suggestSeq = 0;
let suggestItems = []; // [{ text, kind: "history" | "suggest" }]
let suggestActive = -1;
function hideSuggest() {
  suggestBox.classList.add("hidden");
  suggestActive = -1;
}
function runSearch(text) {
  const q = (text || "").trim();
  if (!q) return;
  searchInput.value = q;
  saveSearch(q);
  hideSuggest();
  searchInput.blur();
  navigate({ type: "search", q },
    routeIdx >= 0 && routes[routeIdx].type === "search");
}
function setSuggestActive(i) {
  suggestActive = i;
  suggestBox.querySelectorAll("[data-suggest]").forEach((b) =>
    b.classList.toggle("sel", Number(b.dataset.suggest) === i));
  const el = suggestBox.querySelector(`[data-suggest="${i}"]`);
  if (el) el.scrollIntoView({ block: "nearest" });
}
function paintSuggest() {
  if (!suggestItems.length || document.activeElement !== searchInput) {
    hideSuggest();
    return;
  }
  const q = searchInput.value.trim().toLowerCase();
  suggestBox.innerHTML = suggestItems.map((item, i) => {
    let label = esc(item.text);
    if (item.kind === "suggest" && q && item.text.toLowerCase().startsWith(q)) {
      label = `<b>${esc(item.text.slice(0, q.length))}</b>${esc(item.text.slice(q.length))}`;
    }
    return `<button class="suggest-row ${i === suggestActive ? "sel" : ""}" data-suggest="${i}">
      <span class="s-ico">${item.kind === "history" ? "↺" : "⌕"}</span><span class="s-text">${label}</span>${item.kind === "history" ? '<span class="s-tag">History</span>' : ""}
    </button>`;
  }).join("");
  suggestBox.classList.remove("hidden");
  suggestBox.querySelectorAll("[data-suggest]").forEach((b) => {
    b.addEventListener("mousedown", (e) => {
      e.preventDefault();
      const item = suggestItems[Number(b.dataset.suggest)];
      if (item) runSearch(item.text);
    });
    b.addEventListener("mousemove", () => {
      const i = Number(b.dataset.suggest);
      if (suggestActive !== i) setSuggestActive(i);
    });
  });
}
async function refreshSuggest() {
  const q = searchInput.value.trim();
  const seq = ++suggestSeq;
  if (!q) {
    suggestItems = searchHistory.slice(0, 7).map((text) => ({ text, kind: "history" }));
    suggestActive = -1;
    paintSuggest();
    return;
  }
  const hist = searchHistory
    .filter((h) => h.toLowerCase().includes(q.toLowerCase()) && h.toLowerCase() !== q.toLowerCase())
    .slice(0, 3);
  suggestItems = hist.map((text) => ({ text, kind: "history" }));
  suggestActive = -1;
  paintSuggest();
  try {
    const r = await api(`/suggest?q=${encodeURIComponent(q)}`);
    if (seq !== suggestSeq) return; // a newer keystroke superseded this
    const seen = new Set(suggestItems.map((i) => i.text.toLowerCase()));
    const live = (r.results || [])
      .map((s) => String(s || ""))
      .filter((s) => s && !seen.has(s.toLowerCase()));
    suggestItems = [...suggestItems,
      ...live.map((text) => ({ text, kind: "suggest" }))].slice(0, 10);
    paintSuggest();
  } catch {}
}
searchInput.addEventListener("input", () => {
  $("#searchClear").classList.toggle("hidden", !searchInput.value);
  clearTimeout(suggestTimer);
  if (!searchInput.value.trim()) { refreshSuggest(); return; }
  suggestTimer = setTimeout(refreshSuggest, 180);
});
searchInput.addEventListener("focus", () => refreshSuggest());
document.addEventListener("click", (e) => {
  if (!e.target.closest("#searchWrap")) hideSuggest();
});
searchInput.addEventListener("keydown", (e) => {
  if (e.key === "ArrowDown" || e.key === "ArrowUp") {
    if (suggestBox.classList.contains("hidden") || !suggestItems.length) return;
    e.preventDefault();
    const dir = e.key === "ArrowDown" ? 1 : -1;
    let next = suggestActive + dir;
    if (next < 0) next = suggestItems.length - 1;
    if (next >= suggestItems.length) next = 0;
    setSuggestActive(next);
  } else if (e.key === "Enter") {
    const item = suggestActive >= 0 ? suggestItems[suggestActive] : null;
    runSearch(item ? item.text : searchInput.value);
  } else if (e.key === "Escape") {
    e.stopPropagation();
    hideSuggest();
  }
});
$("#searchClear").onclick = () => {
  searchInput.value = "";
  $("#searchClear").classList.add("hidden");
  refreshSuggest();
  searchInput.focus();
};
async function renderSearch(q) {
  view.innerHTML = `<div class="page-title">${esc(q)}</div>${skeletons(6)}`;
  try {
    const [songs, artists, albums] = await Promise.all([
      api(`/search?q=${encodeURIComponent(q)}&filter=songs&limit=25`),
      api(`/search?q=${encodeURIComponent(q)}&filter=artists&limit=10`),
      api(`/search?q=${encodeURIComponent(q)}&filter=albums&limit=10`),
    ]);
    if (routes[routeIdx].type !== "search" || routes[routeIdx].q !== q) return;
    register(songs.results, "searchSongs");
    const topCards = [];
    if (artists.results.length) topCards.push(cardHtml(artists.results[0], "artist"));
    if (albums.results.length) topCards.push(cardHtml(albums.results[0], "album"));
    songs.results.slice(0, 2).forEach((t) => topCards.push(songCardHtml(t, "searchSongs")));
    view.innerHTML = `
      <div class="page-title">${esc(q)}</div>
      ${topCards.length ? `<div class="section-title">Top Results</div>
        <div class="rail">${topCards.join("")}</div>` : ""}
      <div class="section-title">Songs</div>
      ${songs.results.length ? songs.results.map((t, i) => rowHtml(t, i, { ctx: "searchSongs" })).join("") : `<div class="empty-note">No songs found for “${esc(q)}”.</div>`}
      ${artists.results.length ? `<div class="section-title">Artists</div>
        <div class="rail">${artists.results.map((a) => cardHtml(a, "artist")).join("")}</div>` : ""}
      ${albums.results.length ? `<div class="section-title">Albums</div>
        <div class="rail">${albums.results.map((a) => cardHtml(a, "album")).join("")}</div>` : ""}`;
    artists.results.forEach((a) => trackReg.set(a.id, a));
  } catch {
    if (routes[routeIdx].type !== "search") return;
    view.innerHTML = `<div class="page-title">${esc(q)}</div>
      <div class="error-note">Search didn't go through. Check your connection and try again.<button data-retry>Retry</button></div>`;
  }
}

async function renderArtist(id) {
  view.innerHTML = skeletons(1, 230) + skeletons(6);
  try {
    const a = await api(`/artist/${encodeURIComponent(id)}`);
    if (routes[routeIdx].type !== "artist" || routes[routeIdx].id !== id) return;
    register(a.songs, "artistSongs");
    view.innerHTML = `
      <div class="page-hero">
        ${a.artwork ? `<div class="page-wash" style="background-image:${cssUrl(artSmall(a.artwork))}"></div>` : ""}
        <div class="page-hero-content">
          <div class="page-head round">
            <img loading="lazy" decoding="async" src="${esc(artMed(a.artwork))}" alt="">
            <div>
              <div class="page-kind">Artist</div>
              <div class="page-name">${esc(a.name || "")}</div>
              <div class="page-meta">${a.subscribers ? esc(a.subscribers) + " subscribers" : ""}</div>
              <div class="page-actions">
                <button class="play-pill" id="pagePlay">▶ Play</button>
                <button class="shuffle-pill" id="pageShuffle">⤨ Shuffle</button>
                <button class="shuffle-pill" id="artistRadio">Radio</button>
              </div>
            </div>
          </div>
        </div>
      </div>
      ${a.description ? `<div class="section-title">About</div><p class="about-text">${esc(a.description)}</p>` : ""}
      <div class="section-title">Top songs</div>
      ${a.songs.length ? a.songs.map((t, i) => rowHtml(t, i, { ctx: "artistSongs" })).join("") : `<div class="empty-note">No songs listed for this artist yet.</div>`}
      ${a.albums.length ? `<div class="section-title">Albums</div><div class="rail">${a.albums.map((x) => cardHtml({ ...x, artist: a.name }, "album")).join("")}</div>` : ""}
      ${a.singles.length ? `<div class="section-title">Singles</div><div class="rail">${a.singles.map((x) => cardHtml({ ...x, artist: a.name }, "album")).join("")}</div>` : ""}
      ${a.related.length ? `<div class="section-title">Fans also like</div><div class="rail">${a.related.map((x) => cardHtml(x, "artist")).join("")}</div>` : ""}`;
    a.related.forEach((x) => trackReg.set(x.id, x));
    $("#pagePlay").onclick = () => { if (a.songs.length) playFromContext(a.songs, 0, "Artist"); };
    $("#artistRadio").onclick = () => startRadioSeeds(a.songs.slice(0, 3), `${a.name || "Artist"} Radio`);
    $("#pageShuffle").onclick = () => {
      if (!a.songs.length) return;
      if (!player.shuffle) toggleShuffle();
      playFromContext(a.songs, Math.floor(Math.random() * a.songs.length), "Artist");
    };
  } catch {
    if (routes[routeIdx].type !== "artist") return;
    view.innerHTML = `<div class="error-note">Couldn't load this artist. Try again.<button data-retry>Retry</button></div>`;
  }
}
async function renderAlbum(id) {
  view.innerHTML = skeletons(1, 230) + skeletons(6);
  try {
    const a = await api(`/album/${encodeURIComponent(id)}`);
    if (routes[routeIdx].type !== "album" || routes[routeIdx].id !== id) return;
    const tracks = (a.tracks || []).map((t) => ({ ...t, album_id: a.id, album: t.album || a.title }));
    register(tracks, "albumTracks");
    view.innerHTML = `
      <div class="page-hero">
        ${a.artwork ? `<div class="page-wash" style="background-image:${cssUrl(artSmall(a.artwork))}"></div>` : ""}
        <div class="page-hero-content">
          <div class="page-head">
            <img loading="lazy" decoding="async" src="${esc(artMed(a.artwork))}" alt="">
            <div>
              <div class="page-kind">Album</div>
              <div class="page-name">${esc(a.title || "")}</div>
              <div class="page-meta">${esc(a.artist || "")}${a.year ? " · " + esc(a.year) : ""} · ${tracks.length} songs</div>
              <div class="page-actions">
                <button class="play-pill" id="pagePlay">▶ Play</button>
                <button class="shuffle-pill" id="pageShuffle">⤨ Shuffle</button>
              </div>
            </div>
          </div>
        </div>
      </div>
      <div class="section-title">Songs</div>
      ${tracks.map((t, i) => rowHtml(t, i, { rank: true, ctx: "albumTracks" })).join("")}`;
    $("#pagePlay").onclick = () => { if (tracks.length) playFromContext(tracks, 0, "Album"); };
    $("#pageShuffle").onclick = () => {
      if (!tracks.length) return;
      if (!player.shuffle) toggleShuffle();
      playFromContext(tracks, Math.floor(Math.random() * tracks.length), "Album");
    };
  } catch {
    if (routes[routeIdx].type !== "album") return;
    view.innerHTML = `<div class="error-note">Couldn't load this album. Try again.<button data-retry>Retry</button></div>`;
  }
}

function renderLibrary() {
  view.innerHTML = `
    <div class="section-title">Library</div>
    <div class="quick-grid">
      <button class="quick-tile" id="libLiked">
        ${coverHtml(likes[0], "♥", "cover-liked")}
        <span><div class="qt-title">Liked Songs</div><div class="qt-sub">${likes.length} songs</div></span>
      </button>
    </div>
    <div class="section-title">Playlists</div>
    <div class="quick-grid">
      ${playlists.map((p) => `
      <button class="quick-tile" data-libpl="${esc(p.id)}">
        ${playlistCoverHtml(p)}
        <span><div class="qt-title">${esc(p.name)}</div><div class="qt-sub">${p.tracks.length} songs</div></span>
      </button>`).join("")}
      <button class="quick-tile" id="libNewPlaylist">
        <span class="cover cover-fallback">＋</span>
        <span><div class="qt-title">New Playlist</div><div class="qt-sub">Make your own</div></span>
      </button>
      <button class="quick-tile" id="libImportPlaylist">
        <span class="cover cover-fallback">↓</span>
        <span><div class="qt-title">Import playlist</div><div class="qt-sub">Paste a link</div></span>
      </button>
    </div>
    <div class="section-title">On this device</div>
    <div class="quick-grid">
      <button class="quick-tile" id="libLocal">
        <span id="libLocalCover">${coverHtml(null, "♪")}</span>
        <span><div class="qt-title">Local files & downloads</div><div class="qt-sub" id="libLocalCount">From your music folder</div></span>
      </button>
    </div>
    <div class="section-title">Recently played</div>
    ${recentPlays.length ? recentPlays.map((t, i) => rowHtml(t, i, { ctx: "recentLib" })).join("") : `<div class="empty-note">Tracks you play will appear here.</div>`}`;
  register(recentPlays, "recentLib");
  $("#libLiked").onclick = () => navigate({ type: "liked" });
  $("#libLocal").onclick = () => navigate({ type: "local" });
  view.querySelectorAll("[data-libpl]").forEach((b) => { b.onclick = () => navigate({ type: "playlist", id: b.dataset.libpl }); });
  $("#libImportPlaylist").onclick = () => {
    if (importAbort) { importAbort.abort(); return; }
    importPlaylistFromLink();
  };
  $("#libNewPlaylist").onclick = async () => {
    const p = await createPlaylist();
    if (p) navigate({ type: "playlist", id: p.id });
  };
  api("/local").then((d) => {
    const el = $("#libLocalCount");
    if (el) el.textContent = `${d.tracks.length} tracks · ${d.dir}`;
    const cov = $("#libLocalCover");
    if (cov && d.tracks.length) cov.innerHTML = coverHtml(d.tracks[0], "♪");
  }).catch(() => {});
}
async function renderLocal(fresh = false) {
  view.innerHTML = `<div class="section-title">On this device</div>${skeletons(5)}`;
  try {
    const data = await api(`/local${fresh ? "?fresh=1" : ""}`);
    if (routes[routeIdx].type !== "local") return;
    const sortMode = store.get("arzxsh.localSort", "recent");
    const tracks = data.tracks.slice().sort((a, b) => sortMode === "alpha"
      ? (a.title || "").localeCompare(b.title || "", undefined, { sensitivity: "base" })
      : (b.added_at || 0) - (a.added_at || 0));
    register(tracks, "localList");
    view.innerHTML = `
      <div class="page-head plain">
        ${coverHtml(tracks[0], "♪", "", true)}
        <div>
          <div class="page-kind">Local library</div>
          <div class="page-name">On this device</div>
          <div class="page-meta">${data.tracks.length} tracks · ${esc(data.dir)}</div>
          <div class="page-actions">
            <button class="play-pill" id="localPlay">▶ Play</button>
            <button class="shuffle-pill" id="localShuffle">⤨ Shuffle</button>
          </div>
        </div>
      </div>
      <button class="chip-btn" id="rescanBtn" style="margin:6px 0 4px">↻ Rescan folder</button>
      ${data.tracks.some((t) => !t.artwork || !t.has_lyrics) ? `<button class="chip-btn" id="healBtn" style="margin:6px 0 4px">Fetch missing covers & lyrics</button>` : ""}
      <button class="chip-btn" id="sortBtn" style="margin:6px 0 4px">Sort: ${sortMode === "alpha" ? "A–Z" : "Recently added"}</button>
      <div class="section-title">Songs</div>
      ${tracks.length ? tracks.map((t, i) => rowHtml(t, i, { ctx: "localList" })).join("") : `<div class="empty-note">No audio files found in that folder yet. Downloads you save land in its arzxsh subfolder.</div>`}`;
    $("#rescanBtn").onclick = () => renderLocal(true);
    $("#localPlay").onclick = () => { if (tracks.length) playFromContext(tracks, 0, "Local library"); };
    $("#localShuffle").onclick = () => {
      if (!tracks.length) return;
      if (!player.shuffle) toggleShuffle();
      playFromContext(tracks, Math.floor(Math.random() * tracks.length), "Local library");
    };
    $("#sortBtn").onclick = () => {
      store.set("arzxsh.localSort", sortMode === "alpha" ? "recent" : "alpha");
      renderLocal();
    };
    const healBtn = $("#healBtn");
    if (healBtn) healBtn.onclick = async () => {
      const missing = data.tracks.filter((t) => !t.artwork || !t.has_lyrics);
      healBtn.disabled = true;
      let done = 0, fixed = 0;
      for (const t of missing) {
        healBtn.textContent = `Fetching ${done + 1} / ${missing.length}…`;
        try {
          const r = await apiPost(`/local/heal/${encodeURIComponent(t.id)}`);
          if (r.changed) fixed++;
        } catch {}
        done++;
      }
      toast(fixed ? `Added covers or lyrics to ${fixed} track${fixed === 1 ? "" : "s"}` : "No matches found for the missing ones");
      renderLocal(true);
    };
  } catch {
    if (routes[routeIdx].type !== "local") return;
    view.innerHTML = `<div class="section-title">On this device</div>
      <div class="error-note">Couldn't read your music folder. Try again.<button data-retry>Retry</button></div>`;
  }
}
function coverHtml(track, glyph = "♪", cls = "", med = false) {
  if (track && track.artwork) return `<span class="cover ${cls}"><img loading="lazy" decoding="async" src="${esc(med ? artMed(track.artwork) : artSmall(track.artwork))}" alt=""></span>`;
  return `<span class="cover cover-fallback ${cls}">${glyph}</span>`;
}
function playlistCoverHtml(p, cls = "", med = false) {
  if (p.cover) return `<span class="cover ${cls}"><img loading="lazy" decoding="async" src="${esc(med ? artMed(p.cover) : artSmall(p.cover))}" alt=""></span>`;
  const arts = [...new Set(p.tracks.map((t) => t.artwork).filter(Boolean))].slice(0, 4);
  const sized = arts.map((a) => (med ? artMed(a) : artSmall(a)));
  if (sized.length >= 2) return `<span class="cover cover-collage ${cls}">${sized.map((a) => `<img loading="lazy" decoding="async" src="${esc(a)}" alt="">`).join("")}</span>`;
  if (sized.length === 1) return `<span class="cover ${cls}"><img loading="lazy" decoding="async" src="${esc(sized[0])}" alt=""></span>`;
  return `<span class="cover cover-fallback ${cls}">♪</span>`;
}
function mixSummary(tr) {
  if (!tr) return `Auto · ${settings.crossfade}s fade`;
  const skips = [];
  if (tr.outSkip) skips.push(`ends ${tr.outSkip}s early`);
  if (tr.inSkip >= 1) skips.push(`next starts ${Math.round(tr.inSkip)}s in`);
  const label = { fade: "Fade", rise: "Rise", blend: "Blend" }[tr.style] || "Fade";
  return `${label} · ${tr.length}s${skips.length ? " · " + skips.join(" · ") : ""}`;
}
function mixDisplay(p, out, inn) {
  const manual = getTransition(p.id, out, inn);
  if (manual) return mixSummary(manual);
  if (!autoMixStore[p.id]) return mixSummary(null);
  const A = getAnalysis(out), B = getAnalysis(inn);
  if (A && B) {
    const gen = generateTransition(out, inn);
    return `Auto · ${mixSummary(gen)} · ${Math.round(A.bpm)} → ${Math.round(B.bpm)} BPM · ${A.camelot} → ${B.camelot}`;
  }
  if (analysisBusy.has(trackKey(out)) || analysisBusy.has(trackKey(inn))) return "Auto · analyzing…";
  if (analysisFailed.has(trackKey(out)) || analysisFailed.has(trackKey(inn))) return "Auto · couldn't analyze";
  return "Auto · analyzing…";
}
function mixBarHtml(p, out, inn, i) {
  return `<button class="mix-bar" data-mixbar="${i}">⇄ <span>${esc(mixDisplay(p, out, inn))}</span></button>
  <div class="mix-editor hidden" data-mixed="${i}">
    <div class="mix-styles">
      ${["fade", "rise", "blend"].map((s) => `<button class="chip-btn" data-mixstyle="${s}">${s[0].toUpperCase() + s.slice(1)}</button>`).join("")}
    </div>
    <label class="mix-slider">Mix length <input type="range" min="1" max="12" step="1" data-mixlen> <span data-mixlenval></span></label>
    <label class="mix-slider">Skip end of this song <input type="range" min="0" max="10" step="1" data-mixout> <span data-mixoutval></span></label>
    <label class="mix-slider">Skip start of next song <input type="range" min="0" max="10" step="1" data-mixin> <span data-mixinval></span></label>
    <button class="chip-btn" data-mixauto>Reset to Auto</button>
  </div>`;
}
function renderPlaylist(id) {
  const p = getPlaylist(id);
  if (!p) { navigate({ type: "library" }, true); return; }
  const plSort = store.get("arzxsh.playlistSort", "custom");
  const tracks = plSort === "alpha"
    ? p.tracks.slice().sort(byTitle)
    : plSort === "artist"
      ? p.tracks.slice().sort((a, b) => (a.artist || "").localeCompare(b.artist || "", undefined, { sensitivity: "base" }) || byTitle(a, b))
      : p.tracks;
  register(tracks, "playlistTracks");
  view.innerHTML = `
    <div class="page-head plain">
      ${playlistCoverHtml(p, "", true)}
      <div>
        <div class="page-kind">Playlist</div>
        <div class="page-name">${esc(p.name)}</div>
        <div class="page-meta">${tracks.length} songs · stored on this machine only${autoMixStore[p.id] ? ` · Auto Mix on · ${tracks.filter((t) => getAnalysis(t)).length}/${tracks.length} analyzed` : ""}</div>
        <div class="page-actions">
          <button class="play-pill" id="pagePlay">▶ Play</button>
          <button class="shuffle-pill" id="pageShuffle">⤨ Shuffle</button>
          <button class="chip-btn ${autoMixStore[p.id] ? "on" : ""}" id="plAutoMix">Auto Mix</button>
          ${autoMixStore[p.id] ? `<button class="chip-btn" id="plSmart">Smart reorder</button>` : ""}
          <button class="chip-btn" id="plRename">Rename</button>
          <button class="chip-btn" id="plDelete">Delete</button>
          <button class="chip-btn" id="plSort">Sort: ${plSort === "alpha" ? "Title A–Z" : plSort === "artist" ? "Artist A–Z" : "Custom order"}</button>
          <button class="chip-btn" id="plPin">${pinnedIds().includes(p.id) ? "Unpin" : "Pin"}</button>
          <button class="chip-btn" id="plCover">Cover</button>
          <button class="chip-btn" id="plRadio">Radio</button>
        </div>
      </div>
    </div>
    <div id="coverPicker" class="cover-picker hidden">
      <button class="cover-pick" data-cover="">Auto</button>
      ${[...new Set(tracks.map((t) => t.artwork).filter(Boolean))].slice(0, 8).map((a) =>
        `<button class="cover-pick" data-cover="${esc(a)}"><img loading="lazy" decoding="async" src="${esc(artSmall(a))}" alt=""></button>`).join("")}
    </div>
    <div class="section-title">Songs</div>
    ${tracks.length ? tracks.map((t, i) => rowHtml(t, i, { rank: true, ctx: "playlistTracks" }) + (plSort === "custom" && i < tracks.length - 1 ? mixBarHtml(p, tracks[i], tracks[i + 1], i) : "")).join("") : `<div class="empty-note">Nothing here yet. Right-click any song and choose Add to Playlist.</div>`}`;
  $("#plRadio").onclick = () => startRadioSeeds(p.tracks.slice(0, 3), `${p.name} Radio`);
  $("#plSort").onclick = () => {
    store.set("arzxsh.playlistSort", plSort === "custom" ? "alpha" : plSort === "alpha" ? "artist" : "custom");
    renderPlaylist(id);
  };
  $("#plPin").onclick = () => {
    const pins = pinnedIds();
    store.set("arzxsh.pinnedPlaylists",
      pins.includes(p.id) ? pins.filter((x) => x !== p.id) : [...pins, p.id]);
    renderSidePlaylists();
    renderPlaylist(id);
  };
  $("#plCover").onclick = () => $("#coverPicker").classList.toggle("hidden");
  view.querySelectorAll("[data-cover]").forEach((b) => b.onclick = () => {
    p.cover = b.dataset.cover || null;
    savePlaylists();
    renderPlaylist(id);
  });
  $("#pagePlay").onclick = () => { if (tracks.length) playFromContext(tracks, 0, "Playlist", p.id); };
  $("#pageShuffle").onclick = () => {
    if (!tracks.length) return;
    if (!player.shuffle) toggleShuffle();
    playFromContext(tracks, Math.floor(Math.random() * tracks.length), "Playlist", p.id);
  };
  view.querySelectorAll("[data-mixbar]").forEach((bar) => {
    const i = Number(bar.dataset.mixbar);
    const ed = view.querySelector(`[data-mixed="${i}"]`);
    if (!ed) return;
    const out = tracks[i], inn = tracks[i + 1];
    let draft = getTransition(p.id, out, inn) || { style: "fade", length: settings.crossfade || 6, outSkip: 0, inSkip: 0 };
    const len = ed.querySelector("[data-mixlen]");
    const outS = ed.querySelector("[data-mixout]");
    const inS = ed.querySelector("[data-mixin]");
    const paint = () => {
      ed.querySelectorAll("[data-mixstyle]").forEach((b) => b.classList.toggle("on", b.dataset.mixstyle === draft.style));
      len.value = draft.length; outS.value = draft.outSkip; inS.value = draft.inSkip;
      ed.querySelector("[data-mixlenval]").textContent = `${draft.length}s`;
      ed.querySelector("[data-mixoutval]").textContent = `${draft.outSkip}s`;
      ed.querySelector("[data-mixinval]").textContent = `${draft.inSkip}s`;
      bar.querySelector("span").textContent = mixDisplay(p, out, inn);
    };
    bar.onclick = () => { ed.classList.toggle("hidden"); paint(); };
    ed.querySelectorAll("[data-mixstyle]").forEach((b) => { b.onclick = () => {
      draft = { ...draft, style: b.dataset.mixstyle };
      setTransition(p.id, out, inn, draft);
      paint();
    }; });
    const onSlide = () => {
      draft = { ...draft, length: Number(len.value), outSkip: Number(outS.value), inSkip: Number(inS.value) };
      setTransition(p.id, out, inn, draft);
      paint();
    };
    [len, outS, inS].forEach((s) => s.addEventListener("input", onSlide));
    ed.querySelector("[data-mixauto]").onclick = () => {
      setTransition(p.id, out, inn, null);
      draft = { style: "fade", length: settings.crossfade || 6, outSkip: 0, inSkip: 0 };
      paint();
    };
    paint();
  });
  const autoBtn = $("#plAutoMix");
  if (autoBtn) autoBtn.onclick = () => {
    autoMixStore[p.id] = !autoMixStore[p.id];
    if (!autoMixStore[p.id]) delete autoMixStore[p.id];
    store.set("arzxsh.automix", autoMixStore);
    renderPlaylist(id);
  };
  const smartBtn = $("#plSmart");
  if (smartBtn) smartBtn.onclick = () => {
    const reordered = smartReorder(p.tracks);
    const changed = reordered.some((t, i) => t !== p.tracks[i]);
    if (!changed) { toast("Already in smooth order"); return; }
    const unknown = p.tracks.filter((t) => !getAnalysis(t)).length;
    p.tracks = reordered;
    savePlaylists();
    renderPlaylist(id);
    toast(unknown ? `Reordered for smooth mixing. ${unknown} unanalyzed song${unknown > 1 ? "s" : ""} moved to the end.` : "Reordered for smooth mixing");
  };
  if (autoMixStore[p.id] && tracks.length) {
    let repaintTimer = null;
    primeAnalyses(tracks, () => {
      clearTimeout(repaintTimer);
      repaintTimer = setTimeout(() => { const r = routes[routeIdx]; if (r && r.type === "playlist" && r.id === id) renderPlaylist(id); }, 350);
    });
  }
  $("#plRename").onclick = async () => {
    const n = await askName("Rename Playlist", p.name);
    if (n) { p.name = n; savePlaylists(); renderPlaylist(id); }
  };
  $("#plDelete").onclick = () => {
    playlists = playlists.filter((x) => x.id !== id);
    savePlaylists();
    toast("Playlist deleted");
    navigate({ type: "library" }, true);
  };
}
const byTitle = (a, b) => (a.title || "").localeCompare(b.title || "", undefined, { sensitivity: "base" });
function renderLiked() {
  const sortMode = store.get("arzxsh.likedSort", "recent");
  const tracks = sortMode === "alpha" ? likes.slice().sort(byTitle) : likes;
  register(tracks, "likedList");
  view.innerHTML = `
    <div class="page-head plain">
      ${coverHtml(tracks[0], "♥", "cover-liked", true)}
      <div>
        <div class="page-kind">Playlist</div>
        <div class="page-name">Liked Songs</div>
        <div class="page-meta">${likes.length} songs · stored on this machine only</div>
        <div class="page-actions">
          <button class="play-pill" id="likedPlay">▶ Play</button>
          <button class="shuffle-pill" id="likedShuffle">⤨ Shuffle</button>
          <button class="shuffle-pill" id="likedRadio">Radio</button>
          <button class="chip-btn" id="likedSortBtn">Sort: ${sortMode === "alpha" ? "A–Z" : "Recently liked"}</button>
        </div>
      </div>
    </div>
    <div class="section-title">Songs</div>
    ${tracks.length ? tracks.map((t, i) => rowHtml(t, i, { ctx: "likedList" })).join("") : `<div class="empty-note">Tap the heart on any song and it lands here.</div>`}`;
  $("#likedSortBtn").onclick = () => {
    store.set("arzxsh.likedSort", sortMode === "alpha" ? "recent" : "alpha");
    renderLiked();
  };
  $("#likedRadio").onclick = () => startRadioSeeds(tracks.slice(0, 3), "Liked Songs Radio");
  $("#likedPlay").onclick = () => { if (tracks.length) playFromContext(tracks, 0, "Liked Songs"); };
  $("#likedShuffle").onclick = () => {
    if (!tracks.length) return;
    if (!player.shuffle) toggleShuffle();
    playFromContext(tracks, Math.floor(Math.random() * tracks.length), "Liked Songs");
  };
}
const vibeState = { prompt: "", result: null, error: "", noKey: false, busy: false };
let vibeGen = 0;
const VIBE_IDEAS = [
  "rainy night drive, slow and dreamy",
  "gym energy, heavy drops only",
  "old Bollywood romance for a quiet evening",
  "focus music with no lyrics",
];
function vibeSetupHtml() {
  return `<div class="empty-note">Smart features need your own Gemini API key. Add it once in Settings and Vibe, lyrics explanations and smart picks all switch on.</div>
    <div class="vibe-actions"><button class="play-pill" id="vibeGoSettings">Open Settings</button></div>`;
}
function paintVibeResult() {
  const box = $("#vibeResult");
  if (!box) return;
  if (vibeState.busy) {
    box.innerHTML = `<div class="muted small vibe-wait">Building your playlist. This takes a few seconds.</div>${skeletons(6)}`;
    return;
  }
  if (vibeState.noKey) {
    box.innerHTML = vibeSetupHtml();
    $("#vibeGoSettings").onclick = () => navigate({ type: "settings" });
    return;
  }
  if (vibeState.error) {
    box.innerHTML = `<div class="error-note">${esc(vibeState.error)}<button id="vibeRetry">Retry</button></div>`;
    $("#vibeRetry").onclick = () => generateVibe();
    return;
  }
  const r = vibeState.result;
  if (!r) { box.innerHTML = ""; return; }
  if (!r.tracks.length) {
    box.innerHTML = `<div class="empty-note">None of those songs could be found. Try describing the vibe another way.</div>`;
    return;
  }
  register(r.tracks, "vibeTracks");
  const missed = (r.missed || []).length
    ? `<div class="muted small vibe-missed">Could not find: ${r.missed.map((m) => `${esc(m.title)} by ${esc(m.artist)}`).join(" · ")}</div>`
    : "";
  box.innerHTML = `
    <div class="section-title">${esc(r.name || "Vibe")}</div>
    <div class="vibe-actions">
      <button class="play-pill" id="vibePlayAll">▶ Play all</button>
      <button class="shuffle-pill" id="vibeSave">Save playlist</button>
    </div>
    ${r.tracks.map((t, i) => rowHtml(t, i, { ctx: "vibeTracks" })).join("")}
    ${missed}`;
  $("#vibePlayAll").onclick = () => playFromContext(r.tracks, 0, r.name || "Vibe");
  $("#vibeSave").onclick = async () => {
    const p = await createPlaylist(r.name || "Vibe");
    if (!p) return;
    p.tracks = r.tracks.map((t) => ({ ...t }));
    savePlaylists();
    toast(`Saved ${p.name}`);
    navigate({ type: "playlist", id: p.id });
  };
}
async function generateVibe() {
  const input = $("#vibeInput");
  const prompt = (input ? input.value : vibeState.prompt).trim();
  if (!prompt) { toast("Describe the vibe first"); if (input) input.focus(); return; }
  if (vibeState.busy) return;
  vibeState.prompt = prompt;
  vibeState.busy = true;
  vibeState.error = "";
  vibeState.noKey = false;
  const gen = ++vibeGen;
  paintVibeResult();
  const btn = $("#vibeGenerate");
  if (btn) { btn.disabled = true; btn.textContent = "Generating…"; }
  try {
    const r = await apiPostJson("/ai/vibe", { prompt });
    if (gen !== vibeGen) return;
    vibeState.result = r;
    aiConfiguredCache = true;
  } catch (e) {
    if (gen !== vibeGen) return;
    if (e && e.status === 409) { vibeState.noKey = true; aiConfiguredCache = false; }
    else vibeState.error = (e && e.message) || "That did not go through. Retry.";
  } finally {
    if (gen === vibeGen) {
      vibeState.busy = false;
      const b = $("#vibeGenerate");
      if (b) { b.disabled = false; b.textContent = "Generate"; }
      if (routes[routeIdx] && routes[routeIdx].type === "vibe") paintVibeResult();
    }
  }
}
function renderVibe() {
  view.innerHTML = `
    <div class="page-title">Vibe</div>
    <div class="vibe-sub">Describe a mood, a moment, anything. A playlist gets built from real songs that fit.</div>
    <div class="vibe-form">
      <input id="vibeInput" type="text" maxlength="500" placeholder="e.g. monsoon evening, soft Bangla and lo-fi" autocomplete="off" spellcheck="false">
      <button class="play-pill" id="vibeGenerate">Generate</button>
    </div>
    <div class="vibe-ideas">${VIBE_IDEAS.map((idea) =>
      `<button class="chip-btn" data-vibe-idea="${esc(idea)}">${esc(idea)}</button>`).join("")}</div>
    <div id="vibeResult"></div>`;
  const input = $("#vibeInput");
  input.value = vibeState.prompt;
  $("#vibeGenerate").onclick = () => generateVibe();
  input.addEventListener("keydown", (e) => {
    e.stopPropagation();
    if (e.key === "Enter") generateVibe();
  });
  view.querySelectorAll("[data-vibe-idea]").forEach((b) => {
    b.onclick = () => { input.value = b.dataset.vibeIdea; generateVibe(); };
  });
  if (vibeState.noKey && aiConfiguredCache === true) vibeState.noKey = false;
  if (vibeState.busy || vibeState.result || vibeState.error || vibeState.noKey) {
    paintVibeResult();
    const btn = $("#vibeGenerate");
    if (vibeState.busy && btn) { btn.disabled = true; btn.textContent = "Generating…"; }
    return;
  }
  aiConfigured().then((on) => {
    if (on) return;
    if (!routes[routeIdx] || routes[routeIdx].type !== "vibe") return;
    if (vibeState.busy || vibeState.result) return;
    vibeState.noKey = true;
    paintVibeResult();
  });
}
async function loadAiSettings() {
  const status = $("#aiKeyStatus");
  if (!status) return;
  const removeBtn = $("#aiKeyRemove");
  const paint = (on) => {
    status.textContent = on
      ? "Smart features are on. Your key is saved on this computer."
      : "Smart features are off. No key saved yet.";
    if (removeBtn) removeBtn.disabled = !on;
  };
  paint(await aiConfigured(true));
  if ($("#aiKeyStatus") !== status) return;
  const saveBtn = $("#aiKeySave");
  const input = $("#aiKeyInput");
  if (!saveBtn || !input) return;
  saveBtn.onclick = async () => {
    const key = input.value.trim();
    if (!key) { toast("Paste your Gemini API key first"); input.focus(); return; }
    input.value = "";
    saveBtn.disabled = true;
    saveBtn.textContent = "Saving…";
    try {
      await apiPostJson("/ai/config", { api_key: key });
      aiConfiguredCache = true;
      paint(true);
      toast("Smart features are on");
    } catch (e) {
      toast((e && e.message) || "Your key could not be saved. Retry.");
    } finally {
      saveBtn.disabled = false;
      saveBtn.textContent = "Save key";
    }
  };
  input.addEventListener("keydown", (e) => {
    e.stopPropagation();
    if (e.key === "Enter") saveBtn.click();
  });
  if (removeBtn) removeBtn.onclick = async () => {
    removeBtn.disabled = true;
    removeBtn.textContent = "Removing…";
    try {
      const d = await apiDelete("/ai/config");
      aiConfiguredCache = !!(d && d.configured);
      paint(aiConfiguredCache);
      toast(aiConfiguredCache
        ? "Key removed from this computer. Smart features stay on from an environment key."
        : "Key removed. Smart features are off.");
    } catch (e) {
      toast((e && e.message) || "The key could not be removed. Retry.");
      paint(aiConfiguredCache === true);
    } finally {
      removeBtn.textContent = "Remove";
    }
  };
}
function renderSettings() {
  view.innerHTML = `
    <div class="section-title">Settings</div>
    <div class="settings-panel">
      <div id="syncAccount">
        <div class="setting-row">
          <div>
            <div class="setting-name">Account</div>
            <div class="setting-desc">Checking your account…</div>
          </div>
        </div>
      </div>
    </div>
    <div class="settings-panel">
      <div class="setting-row">
        <div>
          <div class="setting-name">Smart features</div>
          <div class="setting-desc">Lyrics transliteration (ABC) works offline on this computer, no key needed. Vibe playlists, lyrics explanations and smart picks run on your own Gemini API key. The key is stored only on this computer in a private file. It is never synced and never shown again after you save it. You can get a key free from Google AI Studio.</div>
          <div class="setting-desc" id="aiKeyStatus">Checking smart features…</div>
        </div>
      </div>
      <div class="ai-key-form">
        <input id="aiKeyInput" type="password" placeholder="Paste your Gemini API key" autocomplete="off" spellcheck="false" aria-label="Gemini API key">
        <button class="chip-btn on" id="aiKeySave">Save key</button>
        <button class="chip-btn" id="aiKeyRemove">Remove</button>
      </div>
    </div>
    <div class="settings-panel" id="presencePanel">
      <div class="setting-row">
        <div>
          <div class="setting-name">Instagram &amp; Discord presence</div>
          <div class="setting-desc">Show the current song on Discord and as an Instagram Note through your own presence bridge on this machine or your network. Off by default. The bridge address and token stay on this machine and are never synced.</div>
          <div class="setting-desc" id="presenceStatus"></div>
        </div>
        <select id="settingPresence" aria-label="Listening presence">
          <option value="off">Off</option>
          <option value="on">On</option>
        </select>
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Presence bridge address</div>
          <div class="setting-desc">Where the bridge listens. The default works when it runs on this machine.</div>
        </div>
        <input id="settingPresenceUrl" type="text" maxlength="300" placeholder="http://127.0.0.1:8799" autocomplete="off" spellcheck="false">
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Presence bridge token</div>
          <div class="setting-desc">Only needed when the bridge is reachable from your network. Leave empty for this machine only.</div>
        </div>
        <input id="settingPresenceToken" type="password" maxlength="300" placeholder="Token" autocomplete="off" spellcheck="false">
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Show on Discord</div>
          <div class="setting-desc">Your profile shows the current song while you listen on this machine.</div>
        </div>
        <select id="settingPresenceDiscord" aria-label="Show on Discord">
          <option value="on">On</option>
          <option value="off">Off</option>
        </select>
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Show as Instagram Note</div>
          <div class="setting-desc">The bridge posts a short note with the current song. Needs your session set up on the bridge.</div>
        </div>
        <select id="settingPresenceInstagram" aria-label="Show as Instagram Note">
          <option value="on">On</option>
          <option value="off">Off</option>
        </select>
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Note audience</div>
          <div class="setting-desc">Who can see the note.</div>
        </div>
        <select id="settingPresenceAudience" aria-label="Note audience">
          <option value="followers">Followers you follow back</option>
          <option value="close_friends">Close friends</option>
        </select>
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Scrobble to Last.fm</div>
          <div class="setting-desc">Needs your Last.fm keys set on the bridge.</div>
        </div>
        <select id="settingPresenceLastfm" aria-label="Scrobble to Last.fm">
          <option value="on">On</option>
          <option value="off">Off</option>
        </select>
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Private session</div>
          <div class="setting-desc">Nothing is shared until you turn this back off. Also in Now Playing.</div>
        </div>
        <select id="settingPresencePrivate" aria-label="Private session">
          <option value="off">Off</option>
          <option value="on">On</option>
        </select>
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Hide for 1 hour</div>
          <div class="setting-desc">Clears what is showing now and shares nothing for an hour.</div>
        </div>
        <button class="chip-btn" id="presenceHideHour">Hide</button>
      </div>
    </div>
    <div class="settings-panel">
      <div class="setting-row">
        <div>
          <div class="setting-name">Crossfade</div>
          <div class="setting-desc">Auto mix between songs. Playlists can override it per pair with their own Mix.</div>
        </div>
        <span class="setting-range"><input id="settingCrossfade" type="range" min="0" max="12" step="1"> <span id="crossfadeVal"></span></span>
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Theme</div>
          <div class="setting-desc">The base look of the whole app. Accent colors apply on top.</div>
        </div>
        <select id="settingTheme" aria-label="Theme">
          <option value="midnight">Midnight</option>
          <option value="graphite">Graphite</option>
          <option value="espresso">Espresso</option>
          <option value="forest">Forest</option>
        </select>
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Accent</div>
          <div class="setting-desc">Artwork colors Now Playing. Red or a custom color applies everywhere.</div>
        </div>
        <select id="settingAccentMode" aria-label="Accent mode">
          <option value="artwork">Artwork</option>
          <option value="red">arzxsh Red</option>
          <option value="custom">Custom</option>
        </select>
      </div>
      <div class="setting-row ${settings.accentMode === "custom" ? "" : "hidden"}" id="customAccentRow">
        <div>
          <div class="setting-name">Custom accent</div>
          <div class="setting-desc">Used for the interface and Now Playing.</div>
        </div>
        <input id="settingCustomAccent" type="color" value="${esc(settings.customAccent)}" aria-label="Custom accent color">
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Visualizer</div>
          <div class="setting-desc">Choose the live audio display in the player and Now Playing.</div>
        </div>
        <select id="settingVizStyle" aria-label="Visualizer style">
          <option value="bars">Bars</option>
          <option value="wave">Wave</option>
          <option value="off">Off</option>
        </select>
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Motion</div>
          <div class="setting-desc">Reduced motion removes travel, stagger, karaoke fill and lyric glide.</div>
        </div>
        <select id="settingMotion" aria-label="Motion">
          <option value="full">Full</option>
          <option value="reduced">Reduced</option>
        </select>
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Animated artwork</div>
          <div class="setting-desc">The Now Playing cover slowly drifts and zooms while a song plays, Apple Music style.</div>
        </div>
        <select id="settingAnimatedArt" aria-label="Animated artwork">
          <option value="on">On</option>
          <option value="off">Off</option>
        </select>
      </div>
      <div class="setting-row">
        <div>
          <div class="setting-name">Your name</div>
          <div class="setting-desc">Used in the Home greeting. Stays on this machine.</div>
        </div>
        <input id="settingName" type="text" maxlength="40" placeholder="e.g. Arzu" autocomplete="off" spellcheck="false">
      </div>
    </div>
    <div class="section-title">Keyboard shortcuts</div>
    <div>
      <div class="shortcut-row"><span>Play or pause</span><kbd>Space</kbd></div>
      <div class="shortcut-row"><span>Next / previous track</span><span><kbd>Ctrl</kbd> + <kbd>→</kbd> / <kbd>←</kbd></span></div>
      <div class="shortcut-row"><span>Seek forward / back 10 seconds</span><span><kbd>→</kbd> / <kbd>←</kbd></span></div>
      <div class="shortcut-row"><span>Volume up / down</span><span><kbd>↑</kbd> / <kbd>↓</kbd></span></div>
      <div class="shortcut-row"><span>Lyrics panel</span><kbd>L</kbd></div>
      <div class="shortcut-row"><span>Up Next panel</span><kbd>Q</kbd></div>
      <div class="shortcut-row"><span>Now Playing</span><kbd>F</kbd></div>
      <div class="shortcut-row"><span>Search</span><kbd>/</kbd></div>
      <div class="shortcut-row"><span>Close menu, panel or Now Playing</span><kbd>Esc</kbd></div>
    </div>
    <div class="settings-note">Settings are stored only in this browser on this machine. ${typeof window.__arzxshUserCss === "string" ? "A user stylesheet was supplied by the desktop shell and is active." : "No user stylesheet was supplied by the desktop shell."}</div>`;
  $("#settingAccentMode").value = settings.accentMode;
  $("#settingVizStyle").value = settings.vizStyle;
  $("#settingMotion").value = settings.motion;
  $("#settingAnimatedArt").value = settings.animatedArt ? "on" : "off";
  $("#settingAnimatedArt").addEventListener("change", (e) => {
    settings.animatedArt = e.target.value === "on";
    applySettings();
    paintArtLive();
  });
  $("#settingTheme").value = settings.theme;
  $("#settingTheme").addEventListener("change", (e) => {
    settings.theme = e.target.value;
    applySettings();
  });
  const cfInput = $("#settingCrossfade");
  cfInput.value = settings.crossfade;
  paintRangeFill(cfInput);
  $("#crossfadeVal").textContent = settings.crossfade === 0 ? "Off" : `${settings.crossfade}s`;
  cfInput.addEventListener("input", (e) => {
    settings.crossfade = Number(e.target.value);
    $("#crossfadeVal").textContent = settings.crossfade === 0 ? "Off" : `${settings.crossfade}s`;
    paintRangeFill(cfInput);
    applySettings();
  });
  const nameInput = $("#settingName");
  nameInput.value = settings.name;
  nameInput.addEventListener("change", (e) => {
    settings.name = e.target.value.trim().slice(0, 40);
    applySettings();
  });
  $("#settingAccentMode").addEventListener("change", (e) => {
    settings.accentMode = e.target.value;
    applySettings();
  });
  $("#settingCustomAccent").addEventListener("input", (e) => {
    settings.customAccent = e.target.value;
    settings.accentMode = "custom";
    applySettings();
  });
  $("#settingVizStyle").addEventListener("change", (e) => {
    settings.vizStyle = e.target.value;
    applySettings();
  });
  $("#settingMotion").addEventListener("change", (e) => {
    settings.motion = e.target.value;
    applySettings();
    if (motionReduced()) {
      document.querySelectorAll(".route-enter").forEach((el) => {
        el.classList.remove("route-enter", "route-in");
        el.style.transitionDelay = "";
      });
    }
  });
  const presenceSelect = $("#settingPresence");
  const presenceUrlInput = $("#settingPresenceUrl");
  const presenceTokenInput = $("#settingPresenceToken");
  const presenceStatus = $("#presenceStatus");
  const privateSelect = $("#settingPresencePrivate");
  presenceSelect.value = presenceConfig.enabled ? "on" : "off";
  presenceUrlInput.value = presenceConfig.url;
  presenceTokenInput.value = presenceConfig.token;
  let presenceStatusSeq = 0;
  const paintPresenceStatus = async (quiet = false) => {
    const seq = ++presenceStatusSeq;
    const privacyVersion = presencePrivacyVersion;
    if (!presenceEndpoint()) {
      presenceStatus.textContent = "○ Bridge address does not look right. Use an http or https address.";
      presenceStatus.style.color = "";
      return;
    }
    if (!quiet) {
      presenceStatus.textContent = "○ Bridge checking…";
      presenceStatus.style.color = "";
    }
    try {
      await tokenReady;
      const ctl = new AbortController();
      setTimeout(() => ctl.abort(), 2500);
      const headers = { "X-Presence-Bridge": presenceConfig.url, ...authHeaders() };
      if (presenceConfig.token) headers["X-Presence-Token"] = presenceConfig.token;
      const r = await fetch("/presence/health", { signal: ctl.signal, headers });
      if (!r.ok) throw new Error("health");
      const data = await r.json();
      if (!data || data.ok !== true) throw new Error("health");
      if (seq !== presenceStatusSeq || !document.body.contains(presenceStatus)) return;
      if (privacyVersion === presencePrivacyVersion) {
        adoptPresencePrivacy(data.privacy);
        privateSelect.value = presencePrivateSession ? "on" : "off";
      }
      const live = Object.entries(data.adapters || {}).filter(([, on]) => on).map(([name]) => name);
      presenceStatus.textContent = live.length
        ? `● Bridge running. Live: ${live.join(", ")}.`
        : "● Bridge running, but no presence targets are live yet.";
      presenceStatus.style.color = "#1db954";
    } catch {
      if (seq !== presenceStatusSeq || !document.body.contains(presenceStatus)) return;
      presenceStatus.textContent = "○ Bridge not running. On your laptop, run ./presence/scripts/install-autostart.sh from your music-player folder once and it will start itself on every login.";
      presenceStatus.style.color = "#fc3c44";
    }
  };
  presenceSelect.addEventListener("change", (e) => {
    presenceConfig.enabled = e.target.value === "on";
    savePresenceConfig();
    if (presenceConfig.enabled && player.current && player.playing) postPresence("playing", player.current);
    if (!presenceConfig.enabled) {
      const was = presenceConfig.enabled;
      presenceConfig.enabled = true;
      postPresence("stopped", null);
      presenceConfig.enabled = was;
    }
    paintPresenceStatus();
  });
  presenceUrlInput.addEventListener("change", (e) => {
    const oldEndpoint = presenceEndpoint();
    const oldBridge = presenceConfig.url;
    const oldToken = presenceConfig.token;
    presenceConfig.url = normalizePresenceUrl(e.target.value) || "http://127.0.0.1:8799";
    e.target.value = presenceConfig.url;
    savePresenceConfig();
    if (presenceConfig.enabled && oldEndpoint && oldEndpoint !== presenceEndpoint()) {
      sendPresence(oldBridge, "/now-playing", {
        type: "stopped", source: "desktop",
        services: { ...presenceConfig.services }, ig_audience: presenceConfig.igAudience,
      }, 800, oldToken);
    }
    if (player.current && player.playing) postPresence("playing", player.current);
    paintPresenceStatus();
  });
  presenceTokenInput.addEventListener("change", (e) => {
    presenceConfig.token = e.target.value.slice(0, 300);
    savePresenceConfig();
    if (player.current && player.playing) postPresence("playing", player.current);
    paintPresenceStatus();
  });
  const serviceSelects = [
    ["#settingPresenceDiscord", "discord"],
    ["#settingPresenceInstagram", "instagram"],
    ["#settingPresenceLastfm", "lastfm"],
  ];
  serviceSelects.forEach(([selector, name]) => {
    const select = $(selector);
    select.value = presenceConfig.services[name] ? "on" : "off";
    select.addEventListener("change", (e) => {
      presenceConfig.services[name] = e.target.value === "on";
      savePresenceConfig();
      if (player.current && player.playing) postPresence("playing", player.current);
    });
  });
  const audienceSelect = $("#settingPresenceAudience");
  audienceSelect.value = presenceConfig.igAudience;
  audienceSelect.addEventListener("change", (e) => {
    presenceConfig.igAudience = e.target.value;
    savePresenceConfig();
  });
  privateSelect.value = presencePrivateSession ? "on" : "off";
  privateSelect.addEventListener("change", (e) => {
    if (e.target.value === "on") hidePresence("session");
    else {
      unhidePresence();
      if (player.current && player.playing) postPresence("playing", player.current);
    }
    paintPresencePrivate();
  });
  $("#presenceHideHour").addEventListener("click", () => {
    hidePresence("hour");
    toast("Presence hidden for 1 hour");
  });
  paintPresenceStatus();
  const presenceStatusTimer = setInterval(() => {
    if (!document.body.contains(presenceStatus)) {
      clearInterval(presenceStatusTimer);
      window.removeEventListener("focus", presenceFocusCheck);
      return;
    }
    if (!document.hidden) paintPresenceStatus(true);
  }, 5000);
  const presenceFocusCheck = () => {
    if (!document.body.contains(presenceStatus)) {
      window.removeEventListener("focus", presenceFocusCheck);
      return;
    }
    paintPresenceStatus(true);
  };
  window.addEventListener("focus", presenceFocusCheck);
  loadSyncAccount();
  loadAiSettings();
}
function renderSideRecent() {
  $("#likedCount").textContent = likes.length ? String(likes.length) : "";
  $("#sideRecent").innerHTML = recentPlays.slice(0, 5).map((t) => `
    <button class="side-recent" data-play="${esc(t.id)}" data-ctx="recentSide">
      <img loading="lazy" decoding="async" src="${esc(artSmall(t.artwork))}" alt=""><span>${esc(t.title)}</span>
    </button>`).join("");
  register(recentPlays, "recentSide");
  $("#sideRecent").querySelectorAll("[data-play]").forEach((b) =>
    b.addEventListener("click", () => {
      const list = contexts.get("recentSide") || recentPlays;
      const idx = list.findIndex((t) => t.id === b.dataset.play);
      if (idx >= 0) playFromContext(list, idx, "Recently played");
    }));
}
function refreshLikeUi() {
  $("#likedCount").textContent = likes.length ? String(likes.length) : "";
  document.querySelectorAll("[data-like]").forEach((b) => {
    const on = isLiked(b.dataset.like);
    b.classList.toggle("liked", on);
    b.textContent = on ? "♥" : "♡";
  });
  syncHeartStates();
}

const player = {
  queue: [], index: -1, current: null, contextName: "",
  playing: false, shuffle: false, repeat: 0, playlistId: null,
  radioBusy: false,
  smartShuffle: !!store.get("arzxsh.smartShuffle", false), smartBusy: false,
};
function makeDeck() {
  const el = new Audio();
  el.preload = "auto";
  return { el, gain: null, source: null, trackId: null, fading: false };
}
const decks = [makeDeck(), makeDeck()];
let activeDeck = decks[0];
let idleDeck = decks[1];
function releaseDeck(deck) {
  deck.el.pause();
  deck.el.removeAttribute("src");
  deck.el.load();
  deck.trackId = null;
  deck.fading = false;
}
let actx = null, analyser = null, masterGain = null, webAudioOk = false;

function ensureWebAudio() {
  if (actx) { if (actx.state === "suspended") actx.resume(); return; }
  try {
    actx = new (window.AudioContext || window.webkitAudioContext)();
    analyser = actx.createAnalyser();
    analyser.fftSize = 512;
    masterGain = actx.createGain();
    masterGain.gain.value = Number($("#volume").value) / 100;
    analyser.connect(masterGain);
    masterGain.connect(actx.destination);
    decks.forEach((d) => {
      d.source = actx.createMediaElementSource(d.el);
      d.filter = actx.createBiquadFilter();
      d.filter.type = "lowpass";
      d.filter.frequency.value = 18000;
      d.filter.Q.value = 0.4;
      d.gain = actx.createGain();
      d.source.connect(d.filter);
      d.filter.connect(d.gain);
      d.gain.connect(analyser);
    });
    decks.forEach((d) => { d.el.volume = 0; });
    webAudioOk = true;
  } catch {
    webAudioOk = false;
    decks.forEach((d) => { d.el.volume = Number($("#volume").value) / 100; });
  }
}
function setDeckLevel(deck, v) {
  if (webAudioOk && deck.gain && actx) {
    deck.gain.gain.setTargetAtTime(v, actx.currentTime, 0.1);
  }
}
function rampDeck(deck, v, seconds) {
  if (webAudioOk && deck.gain && actx) {
    deck.gain.gain.cancelScheduledValues(actx.currentTime);
    deck.gain.gain.setValueAtTime(deck.gain.gain.value, actx.currentTime);
    deck.gain.gain.linearRampToValueAtTime(v, actx.currentTime + seconds);
  }
}
function setDeckFilter(deck, freq) {
  if (webAudioOk && deck.filter && actx) {
    deck.filter.frequency.cancelScheduledValues(actx.currentTime);
    deck.filter.frequency.setTargetAtTime(freq, actx.currentTime, 0.05);
  }
}
function rampFilter(deck, freq, seconds) {
  if (webAudioOk && deck.filter && actx) {
    deck.filter.frequency.cancelScheduledValues(actx.currentTime);
    deck.filter.frequency.setValueAtTime(deck.filter.frequency.value, actx.currentTime);
    deck.filter.frequency.exponentialRampToValueAtTime(Math.max(40, freq), actx.currentTime + seconds);
  }
}

function urlFor(track) {
  return track.source === "local"
    ? `/local/file/${encodeURIComponent(track.id)}`
    : `/audio/${encodeURIComponent(track.id)}`;
}
let warmTimer = null;
function warmNextStream() {
  clearTimeout(warmTimer);
  warmTimer = setTimeout(() => {
    if (!player.current || player.shuffle || player.repeat === 2) return;
    const n = player.index + 1 < player.queue.length ? player.index + 1
      : (player.repeat === 1 && player.queue.length ? 0 : -1);
    if (n < 0) return;
    const nt = player.queue[n];
    if (!nt || nt.source === "local") return;
    fetch(`/stream/${encodeURIComponent(nt.id)}`).catch(() => {});
  }, 5000);
}
function playFromContext(list, idx, ctxLabel, playlistId) {
  if (!list || !list.length || idx < 0) return;
  player.queue = list.slice();
  player.contextName = ctxLabel || "Songs";
  player.playlistId = playlistId || null;
  startAt(idx, false);
}
function startAt(idx, fade, tr) {
  const track = player.queue[idx];
  if (!track) return;
  player.index = idx;
  player.current = track;
  ensureWebAudio();
  const from = activeDeck;
  let to = fade ? idleDeck : activeDeck;
  if (fade) { activeDeck = to; idleDeck = from; }
  else if (idleDeck.trackId === track.id && idleDeck.el.src && !idleDeck.el.error) {
    to = idleDeck;
    activeDeck = to;
    idleDeck = from;
    releaseDeck(from);
  } else if (idleDeck.el.src) releaseDeck(idleDeck);
  const wasPreloaded = to.trackId === track.id && to.el.src && !to.el.error;
  to.trackId = track.id;
  to.generation = (to.generation || 0) + 1;
  const generation = to.generation;
  if (!wasPreloaded) to.el.src = urlFor(track);
  to.el.currentTime = fade && tr ? (tr.inSkip || 0) : 0;
  if (webAudioOk) setDeckLevel(to, 1);
  to.el.play().catch((err) => {
    if (err && err.name === "AbortError") {
      setTimeout(() => {
        if (to === activeDeck && to.generation === generation && player.playing
          && player.current && player.current.id === track.id && to.el.paused) {
          to.el.play().catch(() => onTrackError(to));
        }
      }, 250);
      return;
    }
    onTrackError(to);
  });
  if (fade) {
    const F = Math.max(0.4, (tr && tr.length) || settings.crossfade || 3);
    const style = (tr && tr.style) || "fade";
    if (webAudioOk && to.gain && actx) {
      to.gain.gain.cancelScheduledValues(actx.currentTime);
      to.gain.gain.setValueAtTime(0, actx.currentTime);
    }
    if (style === "rise") {
      setDeckFilter(to, 500);
      rampFilter(to, 18000, F);
      setDeckFilter(from, 18000);
    } else if (style === "blend") {
      setDeckFilter(to, 500);
      rampFilter(to, 18000, F);
      rampFilter(from, 500, F);
    } else {
      setDeckFilter(to, 18000);
      setDeckFilter(from, 18000);
    }
    rampDeck(to, (tr && tr.inGain) || 1, F);
    rampDeck(from, 0, F);
    const fromGeneration = from.generation || 0;
    const fromTrackId = from.trackId;
    setTimeout(() => {
      if (from === activeDeck || (from.generation || 0) !== fromGeneration
        || from.trackId !== fromTrackId) return;
      releaseDeck(from);
      setDeckFilter(from, 18000);
    }, F * 1000 + 120);
  } else if (webAudioOk) {
    setDeckFilter(to, 18000);
  }
  player.playing = true;
  notePlayed(track);
  onTrackChanged(track);
  wakeMotionLoop();
  warmNextStream();
}
function hasNext(auto) {
  if (player.shuffle) return player.queue.length > 1;
  if (player.index < player.queue.length - 1) return true;
  return player.repeat === 1 && player.queue.length > 0;
}
function nextIndex(auto) {
  if (player.repeat === 2 && auto) return player.index;
  if (player.shuffle && player.queue.length > 1) {
    let n = player.index;
    while (n === player.index) n = Math.floor(Math.random() * player.queue.length);
    return n;
  }
  if (player.index < player.queue.length - 1) return player.index + 1;
  if (player.repeat === 1) return 0;
  return -1;
}
async function advance(auto, fade, tr) {
  if (!auto && player.current && activeDeck.el.currentTime > 1 && activeDeck.el.currentTime <= 30 &&
      (!activeDeck.el.duration || activeDeck.el.currentTime < activeDeck.el.duration / 2)) recordTaste(player.current, true);
  const n = nextIndex(auto);
  if (n >= 0) { startAt(n, fade, tr); return; }
  if (auto) {
    if (player.radioBusy || !player.current) return stopPlayback();
    player.radioBusy = true;
    try {
      const fresh = await rankedRadio([player.current], player.queue, 30);
      if (fresh.length) {
        register(fresh, null);
        player.queue.push(...fresh);
        player.radioBusy = false;
        startAt(player.index + 1, fade);
        toast("Radio continues the queue");
        return;
      }
    } catch {}
    player.radioBusy = false;
  }
  stopPlayback();
}
function stopPlayback() {
  activeDeck.el.pause();
  if (idleDeck.el.src) releaseDeck(idleDeck);
  player.playing = false;
  postPresence("stopped", null);
  syncPlayButtons();
  markCurrentRows();
}
function togglePlay() {
  if (!player.current) return;
  ensureWebAudio();
  if (player.playing) {
    activeDeck.el.pause();
    player.playing = false;
    postPresence("paused", player.current);
  } else {
    activeDeck.el.play().catch((err) => { if (!err || err.name !== "AbortError") onTrackError(activeDeck); });
    player.playing = true;
    postPresence("playing", player.current);
  }
  syncPlayButtons();
  markCurrentRows();
  wakeMotionLoop(500);
}
let trackErrorRetriedFor = null;
function onTrackError(deck) {
  if (deck !== activeDeck) return;
  if (!player.current || deck.trackId !== player.current.id) return;
  const trackId = player.current.id;
  const index = player.index;
  if (trackErrorRetriedFor !== trackId) {
    trackErrorRetriedFor = trackId;
    setTimeout(() => {
      if (player.current && player.current.id === trackId && player.index === index
        && activeDeck.el.paused) {
        activeDeck.trackId = null;
        startAt(index, false);
      }
    }, 800);
    return;
  }
  stopPlayback();
  $("#playError").classList.remove("hidden");
}
function hidePlayError() {
  $("#playError").classList.add("hidden");
}
$("#playRetry").onclick = () => {
  if (player.current) startAt(player.index, false);
};
decks.forEach((deck) => {
  deck.el.addEventListener("ended", () => {
    if (deck !== activeDeck) return;
    if (deck.fading) return;
    if (sleepEndOfTrack()) return;
    advance(true, false);
  });
  deck.el.addEventListener("error", () => onTrackError(deck));
  deck.el.addEventListener("timeupdate", () => {
    if (deck === activeDeck && !scrubbing && deck.el.duration) syncSeek(deck.el.currentTime || 0, deck.el.duration);
  });
  deck.el.addEventListener("waiting", () => {
    if (deck === activeDeck) document.body.classList.add("buffering");
  });
  deck.el.addEventListener("canplay", () => {
    if (deck === activeDeck) document.body.classList.remove("buffering");
  });
  deck.el.addEventListener("playing", () => {
    if (deck !== activeDeck) return;
    trackErrorRetriedFor = null;
    hidePlayError();
    player.playing = true;
    syncPlayButtons();
    markCurrentRows();
    wakeMotionLoop();
  });
  deck.el.addEventListener("pause", () => {
    if (deck === activeDeck && !deck.fading) {
      player.playing = false;
      syncPlayButtons();
      markCurrentRows();
      wakeMotionLoop(500);
    }
  });
  deck.el.addEventListener("seeking", () => { if (deck === activeDeck) wakeMotionLoop(250); });
  deck.el.addEventListener("seeked", () => {
    if (deck !== activeDeck) return;
    wakeMotionLoop(250);
    if (player.current && player.playing) postPresence("playing", player.current);
  });
  deck.el.addEventListener("timeupdate", () => {
    if (deck !== activeDeck) return;
    const el = deck.el;
    if (!el.duration) return;
    wakeMotionLoop();
    const remaining = el.duration - el.currentTime;
    if (remaining <= 45 && remaining > 2) {
      const n = nextIndex(true);
      if (n >= 0 && player.repeat !== 2) {
        const nt = player.queue[n];
        if (nt && idleDeck.trackId !== nt.id) {
          idleDeck.trackId = nt.id;
          idleDeck.el.src = urlFor(nt);
          idleDeck.el.preload = "auto";
        }
      }
    }
    if (remaining <= 20 && player.repeat !== 2 && hasNext(true) && !deck.fading) {
      const tr = currentTransition();
      const F = tr.length || 0;
      if (F > 0 && remaining <= F + (tr.outSkip || 0) && remaining > 0.15) {
        deck.fading = true;
        advance(true, true, tr);
        setTimeout(() => { deck.fading = false; }, (F + (tr.outSkip || 0)) * 1000 + 200);
      }
    }
  });
});

const seekInputs = [$("#seek"), $("#npSeek")];
const seekElapsedEls = [$("#tElapsed"), $("#npElapsed")];
const seekTotalEls = [$("#tTotal"), $("#npTotal")];
let scrubbing = false;
let scrubInput = null;
let lastSeekSecond = -1;
let lastSeekDuration = -1;
const clamp01 = (v) => Math.max(0, Math.min(1, Number.isFinite(v) ? v : 0));
function bufferedRatio(el, at = el.currentTime || 0) {
  if (!el.duration || !el.buffered) return 0;
  try {
    let end = 0;
    for (let i = 0; i < el.buffered.length; i++) {
      const start = el.buffered.start(i);
      const stop = el.buffered.end(i);
      if (at >= start - 0.25 && at <= stop + 0.25) { end = stop; break; }
      if (stop > end && stop <= at) end = stop;
    }
    if (!end && el.buffered.length) end = el.buffered.end(el.buffered.length - 1);
    return clamp01(end / el.duration);
  } catch { return 0; }
}
function paintSeekRatio(ratio, buffered = 0) {
  const fill = clamp01(ratio);
  seekInputs.forEach((s) => {
    s.style.setProperty("--fill", `${(fill * 100).toFixed(2)}%`);
    s.style.setProperty("--buffered", `${(clamp01(Math.max(buffered, fill)) * 100).toFixed(2)}%`);
    if (!scrubbing || s !== scrubInput) {
      const v = Math.round(fill * 1000);
      if (Math.abs(Number(s.value) - v) >= 0.25) s.value = v;
    }
  });
}
function paintRangeFill(input) {
  const min = Number(input.min || 0);
  const max = Number(input.max || 100);
  const ratio = clamp01((Number(input.value) - min) / (max - min || 1));
  input.style.setProperty("--fill", `${(ratio * 100).toFixed(2)}%`);
  input.style.setProperty("--buffered", `${(ratio * 100).toFixed(2)}%`);
}
function setSeekLabels(cur, dur) {
  const sec = Math.floor(Math.max(0, cur));
  if (sec !== lastSeekSecond) {
    lastSeekSecond = sec;
    const text = fmt(cur);
    seekElapsedEls.forEach((el) => { el.textContent = text; });
  }
  const durSec = Math.floor(Math.max(0, dur || 0));
  if (durSec !== lastSeekDuration) {
    lastSeekDuration = durSec;
    const text = fmt(dur);
    seekTotalEls.forEach((el) => { el.textContent = text; });
  }
}
function finishScrub(input, commit = true) {
  if (!scrubbing) return;
  const el = activeDeck.el;
  if (commit && el.duration) el.currentTime = (Number(input.value) / 1000) * el.duration;
  scrubbing = false;
  scrubInput = null;
  input.classList.remove("scrubbing");
  wakeMotionLoop(250);
}
seekInputs.forEach((s) => {
  s.addEventListener("pointerdown", () => {
    scrubbing = true;
    scrubInput = s;
    s.classList.add("scrubbing");
    wakeMotionLoop();
  });
  s.addEventListener("pointerup", () => finishScrub(s));
  s.addEventListener("pointercancel", () => finishScrub(s, false));
  s.addEventListener("input", () => {
    scrubbing = true;
    scrubInput = s;
    s.classList.add("scrubbing");
    const el = activeDeck.el;
    if (el.duration) {
      const ratio = Number(s.value) / 1000;
      paintSeekRatio(ratio, bufferedRatio(el, ratio * el.duration));
      setSeekLabels(ratio * el.duration, el.duration);
    }
    wakeMotionLoop();
  });
  s.addEventListener("change", () => finishScrub(s));
});
function syncSeek(cur, dur) {
  if (!dur) return;
  if (scrubbing && scrubInput) {
    const ratio = Number(scrubInput.value) / 1000;
    paintSeekRatio(ratio, bufferedRatio(activeDeck.el, ratio * dur));
    setSeekLabels(ratio * dur, dur);
    return;
  }
  paintSeekRatio(cur / dur, bufferedRatio(activeDeck.el, cur));
  setSeekLabels(cur, dur);
}
function paintArtLive() {
  const npOpen = !$("#nowPlaying").classList.contains("hidden");
  document.body.classList.toggle("art-live",
    npOpen && player.playing && settings.animatedArt && !motionReduced());
}
const PLAY_ICON = '<svg viewBox="0 0 24 24" width="21" height="21" fill="currentColor"><path d="M8 5.4v13.2L18.6 12z"/></svg>';
const PAUSE_ICON = '<svg viewBox="0 0 24 24" width="21" height="21" fill="currentColor"><rect x="6" y="5" width="4" height="14" rx="1.2"/><rect x="14" y="5" width="4" height="14" rx="1.2"/></svg>';
function syncPlayButtons() {
  if (!player.playing) document.body.classList.remove("buffering");
  const icon = player.playing ? PAUSE_ICON : PLAY_ICON;
  $("#playBtn").innerHTML = icon;
  $("#npPlay").innerHTML = icon;
  document.title = player.current
    ? `${player.current.title} · ${player.current.artist} — arzxsh`
    : "arzxsh for Linux";
  paintArtLive();
}
function syncHeartStates() {
  const t = player.current;
  const on = t ? isLiked(t.id) : false;
  $("#pHeart").textContent = on ? "♥" : "♡";
  $("#pHeart").style.color = on ? "var(--accent)" : "";
  $("#npHeart").textContent = on ? "♥ Liked" : "♡ Like";
  $("#npHeart").classList.toggle("liked", on);
}
function markCurrentRows() {
  const id = player.current ? player.current.id : null;
  document.querySelectorAll(".row[data-play]").forEach((r) => {
    const cur = r.dataset.play === id;
    r.classList.toggle("current", cur);
    r.classList.toggle("playing", cur && player.playing);
  });
  document.querySelectorAll(".queue-row").forEach((r) => {
    r.classList.toggle("current", r.dataset.qid === id);
  });
}
function syncNpDownload() {
  const btn = $("#npDownload");
  if (!btn || !player.current) return;
  if (player.current.source === "local") { btn.classList.add("hidden"); return; }
  btn.classList.remove("hidden");
  const saved = downloads[player.current.id];
  btn.textContent = saved ? "✓ Saved" : "⬇ Download";
  btn.classList.toggle("liked", !!saved);
}
const npArtLayers = [$("#npArtBack"), $("#npArt")];
let npArtActive = 1;
const npBackdropLayers = [$("#npBackdropBack"), $("#npBackdrop")];
let npBackdropActive = 1;
let npArtGeneration = 0;
function crossfadeNpArt(src) {
  const outgoing = npArtLayers[npArtActive];
  const incoming = npArtLayers[1 - npArtActive];
  if (!incoming || !outgoing) return;
  if (outgoing.dataset.fullSrc === src && outgoing.classList.contains("active")) return;
  const generation = ++npArtGeneration;
  if (!src) {
    npArtLayers.forEach((img) => {
      img.classList.remove("active");
      img.removeAttribute("src");
      delete img.dataset.fullSrc;
    });
    return;
  }
  const probe = new Image();
  probe.onload = () => {
    if (generation !== npArtGeneration) return;
    incoming.dataset.fullSrc = src;
    incoming.src = probe.src;
    incoming.classList.add("active");
    outgoing.classList.remove("active");
    npArtActive = 1 - npArtActive;
  };
  probe.onerror = () => {
    if (generation !== npArtGeneration) return;
    const fallback = artMed(src);
    if (fallback && fallback !== src) {
      probe.onerror = () => {
        if (generation !== npArtGeneration) return;
        npArtLayers.forEach((img) => img.classList.remove("active"));
      };
      probe.src = fallback;
      return;
    }
    npArtLayers.forEach((img) => img.classList.remove("active"));
  };
  probe.src = src;
}
function crossfadeNpBackdrop(src) {
  const outgoing = npBackdropLayers[npBackdropActive];
  const incoming = npBackdropLayers[1 - npBackdropActive];
  if (!incoming || !outgoing) return;
  const next = src ? cssUrl(src) : "";
  if (incoming.style.backgroundImage === next && incoming.classList.contains("active")) return;
  if (outgoing.style.backgroundImage === next && outgoing.classList.contains("active")) return;
  incoming.style.backgroundImage = next;
  incoming.classList.add("active");
  outgoing.classList.remove("active");
  npBackdropActive = 1 - npBackdropActive;
  crossfadeAmbient(src);
}
const ambientLayers = [$("#ambientA"), $("#ambientB")];
let ambientActive = 0;
function crossfadeAmbient(src) {
  const outgoing = ambientLayers[ambientActive];
  const incoming = ambientLayers[1 - ambientActive];
  if (!incoming || !outgoing) return;
  const next = src ? cssUrl(src) : "";
  if (incoming.style.backgroundImage === next && incoming.classList.contains("active")) return;
  if (outgoing.style.backgroundImage === next && outgoing.classList.contains("active")) return;
  incoming.style.backgroundImage = next;
  incoming.classList.add("active");
  outgoing.classList.remove("active");
  ambientActive = 1 - ambientActive;
}
function onTrackChanged(track) {
  postPresence("playing", track);
  hidePlayError();
  $("#player").classList.remove("hidden");
  document.body.classList.remove("no-player");
  if (track.artwork) $("#pArt").src = artSmall(track.artwork);
  else $("#pArt").removeAttribute("src");
  $("#pTitle").textContent = track.title;
  $("#pArtist").textContent = track.artist;
  crossfadeNpArt(track.artwork || "");
  $("#npTitle").textContent = track.title;
  $("#npArtist").textContent = track.artist;
  crossfadeNpBackdrop(track.artwork && /^https:\/\//.test(track.artwork) ? artMed(track.artwork) : "");
  $("#npContext").textContent = player.contextName || "Now Playing";
  applyArtworkAccent(track);
  const npLeft = document.querySelector(".np-left");
  npLeft.classList.remove("np-swap");
  void npLeft.offsetWidth;
  npLeft.classList.add("np-swap");
  setTimeout(() => npLeft.classList.remove("np-swap"), 220);
  syncPlayButtons();
  syncHeartStates();
  syncNpDownload();
  markCurrentRows();
  fitVizEntries();
  renderQueue();
  loadAbout(track);
  resetLyrics(track);
  if (navigator.mediaSession) {
    navigator.mediaSession.metadata = new MediaMetadata({
      title: track.title, artist: track.artist, album: track.album || "",
      artwork: track.artwork ? [{ src: artMed(track.artwork), sizes: "512x512" }] : [],
    });
  }
}

function paintPresencePrivate() {
  const btn = $("#npPrivate");
  if (btn) {
    btn.classList.toggle("on", presencePrivateSession);
    btn.textContent = presencePrivateSession ? "Private session on" : "Private session";
  }
}
const npHideSongBtn = $("#npHideSong");
if (npHideSongBtn) npHideSongBtn.onclick = () => {
  if (hidePresence("song")) toast("This song is hidden from presence");
};
const npPrivateBtn = $("#npPrivate");
if (npPrivateBtn) npPrivateBtn.onclick = () => {
  if (presencePrivateSession) {
    unhidePresence();
    toast("Private session off");
    if (player.current && player.playing) postPresence("playing", player.current);
  } else {
    hidePresence("session");
    toast("Private session on. Nothing is shared.");
  }
  paintPresencePrivate();
};
paintPresencePrivate();
$("#playBtn").onclick = togglePlay;
$("#npPlay").onclick = togglePlay;
$("#nextBtn").onclick = () => { const n = nextIndex(false); if (n >= 0) startAt(n, false); };
$("#npNext").onclick = () => { const n = nextIndex(false); if (n >= 0) startAt(n, false); };
$("#prevBtn").onclick = prevTrack;
$("#npPrev").onclick = prevTrack;
function prevTrack() {
  if (activeDeck.el.currentTime > 3) { activeDeck.el.currentTime = 0; return; }
  if (player.index > 0) startAt(player.index - 1, false);
  else activeDeck.el.currentTime = 0;
}
function cycleRepeat() {
  player.repeat = (player.repeat + 1) % 3;
  const label = ["↻", "↻¹", "↻²"][player.repeat];
  [$("#repeatBtn"), $("#npRepeat")].forEach((b) => {
    b.textContent = label;
    b.classList.toggle("on", player.repeat > 0);
  });
  toast(["Repeat off", "Repeat all", "Repeat one"][player.repeat]);
}
$("#repeatBtn").onclick = cycleRepeat;
$("#npRepeat").onclick = cycleRepeat;
function toggleShuffle() {
  player.shuffle = !player.shuffle;
  [$("#shuffleBtn"), $("#npShuffle")].forEach((b) => b.classList.toggle("on", player.shuffle));
  toast(player.shuffle ? "Shuffle on" : "Shuffle off");
}
$("#shuffleBtn").onclick = toggleShuffle;
$("#npShuffle").onclick = toggleShuffle;

const sleepTimer = { id: 0, endAt: 0, endOfTrack: false, labelId: 0 };
function paintSleepBtn() {
  const b = $("#sleepBtn");
  if (!b) return;
  b.classList.toggle("on", !!(sleepTimer.endAt || sleepTimer.endOfTrack));
  b.title = sleepTimer.endOfTrack
    ? "Sleep timer: stops after this track"
    : sleepTimer.endAt
      ? `Sleep timer: ${Math.max(1, Math.round((sleepTimer.endAt - Date.now()) / 60000))} min left`
      : "Sleep timer";
}
function clearSleepTimer() {
  if (sleepTimer.id) clearTimeout(sleepTimer.id);
  if (sleepTimer.labelId) clearInterval(sleepTimer.labelId);
  sleepTimer.id = 0;
  sleepTimer.endAt = 0;
  sleepTimer.endOfTrack = false;
  sleepTimer.labelId = 0;
  paintSleepBtn();
}
function setSleepTimer(mode) {
  clearSleepTimer();
  if (mode === "off") { toast("Sleep timer off"); return; }
  if (mode === "track") {
    sleepTimer.endOfTrack = true;
    toast("Sleep timer: stops after this track");
  } else {
    const mins = Number(mode);
    sleepTimer.endAt = Date.now() + mins * 60000;
    sleepTimer.id = setTimeout(() => {
      clearSleepTimer();
      stopPlayback();
      toast("Sleep timer: playback stopped");
    }, mins * 60000);
    sleepTimer.labelId = setInterval(paintSleepBtn, 20000);
    toast(`Sleep timer: ${mins} minutes`);
  }
  paintSleepBtn();
}
function sleepEndOfTrack() {
  if (!sleepTimer.endOfTrack) return false;
  clearSleepTimer();
  stopPlayback();
  toast("Sleep timer: playback stopped");
  return true;
}
paintSmartShuffleBtn();
$("#smartShuffleBtn").onclick = () => {
  player.smartShuffle = !player.smartShuffle;
  store.set("arzxsh.smartShuffle", player.smartShuffle);
  paintSmartShuffleBtn();
  toast(player.smartShuffle ? "Smart Shuffle on: similar songs slip into your queue" : "Smart Shuffle off");
  if (player.smartShuffle && player.current) smartTopUp(player.current);
};
$("#sleepBtn").onclick = (e) => {
  e.stopPropagation();
  $("#sleepMenu").classList.toggle("hidden");
};
$("#sleepMenu").querySelectorAll("[data-sleep]").forEach((b) =>
  b.addEventListener("click", () => {
    setSleepTimer(b.dataset.sleep);
    $("#sleepMenu").classList.add("hidden");
  }));
document.addEventListener("click", (e) => {
  if (!e.target.closest("#sleepMenu,#sleepBtn")) $("#sleepMenu").classList.add("hidden");
});
$("#pHeart").onclick = (e) => { e.stopPropagation(); if (player.current) toggleLike(player.current); };
$("#npHeart").onclick = () => { if (player.current) toggleLike(player.current); };
let preMuteVolume = 80;
const VOL_SVGS = [
  '<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M11 5 6 9H3v6h3l5 4z" fill="currentColor" stroke="none"/><line x1="16" y1="9" x2="22" y2="15"/><line x1="22" y1="9" x2="16" y2="15"/></svg>',
  '<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M11 5 6 9H3v6h3l5 4z" fill="currentColor" stroke="none"/><path d="M15.5 8.5a5 5 0 0 1 0 7"/></svg>',
  '<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M11 5 6 9H3v6h3l5 4z" fill="currentColor" stroke="none"/><path d="M15.5 8.5a5 5 0 0 1 0 7"/><path d="M18.5 5.5a9.4 9.4 0 0 1 0 13"/></svg>',
];
function volumeIcon(v) { return VOL_SVGS[v <= 0 ? 0 : v < 50 ? 1 : 2]; }
function setVolume(v) {
  v = Math.max(0, Math.min(100, Math.round(v)));
  if (v > 0) preMuteVolume = v;
  $("#volume").value = v;
  paintRangeFill($("#volume"));
  const npv = $("#npVolume");
  if (npv) { npv.value = v; paintRangeFill(npv); }
  $("#muteBtn").innerHTML = volumeIcon(v);
  $("#npMute").innerHTML = volumeIcon(v);
  store.set("arzxsh.volume", v);
  if (webAudioOk && masterGain) masterGain.gain.value = v / 100;
  else decks.forEach((d) => { d.el.volume = v / 100; });
}
function toggleMute() {
  const cur = Number($("#volume").value);
  if (cur > 0) setVolume(0);
  else setVolume(preMuteVolume || 80);
}
$("#volume").addEventListener("input", () => setVolume(Number($("#volume").value)));
$("#npVolume").addEventListener("input", () => setVolume(Number($("#npVolume").value)));
$("#muteBtn").onclick = toggleMute;
$("#npMute").onclick = toggleMute;
setVolume(store.get("arzxsh.volume", 80));
if (navigator.mediaSession) {
  navigator.mediaSession.setActionHandler("play", () => { if (!player.playing) togglePlay(); });
  navigator.mediaSession.setActionHandler("pause", () => { if (player.playing) togglePlay(); });
  navigator.mediaSession.setActionHandler("nexttrack", () => { const n = nextIndex(false); if (n >= 0) startAt(n, false); });
  navigator.mediaSession.setActionHandler("previoustrack", prevTrack);
}

let npCloseTimer = null;
let npMorphClone = null;
let npMorphTimer = null;
function finishArtworkMorph() {
  clearTimeout(npMorphTimer);
  npMorphTimer = null;
  if (npMorphClone) npMorphClone.remove();
  npMorphClone = null;
  npArtLayers.forEach((el) => el && el.classList.remove("morph-hidden"));
}
function beginArtworkMorph(opening) {
  if (motionReduced() || !player.current || !player.current.artwork) return false;
  const npArt = npArtLayers[npArtActive];
  const barArt = $("#pArt");
  const fromEl = opening ? barArt : npArt;
  const toEl = opening ? npArt : barArt;
  if (!fromEl || !toEl) return false;
  const from = fromEl.getBoundingClientRect();
  const rawTo = toEl.getBoundingClientRect();
  if (!from.width || !from.height || !rawTo.width || !rawTo.height) return false;
  const to = {
    left: rawTo.left,
    top: rawTo.top - (opening ? 16 : 0),
    width: rawTo.width,
    height: rawTo.height,
  };
  finishArtworkMorph();
  const clone = document.createElement("img");
  clone.src = artMed(player.current.artwork);
  clone.alt = "";
  clone.className = "artwork-morph-clone";
  clone.style.left = `${from.left}px`;
  clone.style.top = `${from.top}px`;
  clone.style.width = `${from.width}px`;
  clone.style.height = `${from.height}px`;
  clone.style.borderRadius = getComputedStyle(toEl).borderRadius;
  document.body.appendChild(clone);
  npMorphClone = clone;
  npArt.classList.add("morph-hidden");
  void clone.offsetWidth;
  clone.style.transform = `translate(${to.left - from.left}px, ${to.top - from.top}px) scale(${to.width / from.width}, ${to.height / from.height})`;
  npMorphTimer = setTimeout(finishArtworkMorph, 390);
  return true;
}
function openNp(showQueue = false) {
  if (!player.current) return;
  clearTimeout(npCloseTimer);
  const np = $("#nowPlaying");
  const wasHidden = np.classList.contains("hidden");
  np.classList.remove("hidden");
  void np.offsetWidth; // start the enter transition from the pre-visible state
  if (wasHidden) beginArtworkMorph(true);
  np.classList.add("np-visible");
  showNpLyrics();
  if (showQueue) { $("#queueCard").classList.remove("hidden"); $("#npQueueBtn").classList.add("on"); }
  renderQueue();
  fitVizEntries();
  updateLyricsSync(activeDeck.el.currentTime || 0, true);
  wakeMotionLoop(450);
  paintArtLive();
}
function closeNp() {
  const np = $("#nowPlaying");
  if (!np.classList.contains("hidden")) beginArtworkMorph(false);
  np.classList.remove("np-visible");
  paintArtLive();
  clearTimeout(npCloseTimer);
  npCloseTimer = setTimeout(() => {
    np.classList.add("hidden");
    if (!npMorphClone) npArtLayers.forEach((el) => el && el.classList.remove("morph-hidden"));
  }, 300);
}
$("#expandBtn").onclick = () => openNp(false);
$("#playerTrack").onclick = () => openNp(false);
$("#queueBtn").onclick = () => togglePanel("queue");
$("#npClose").onclick = closeNp;
$("#npQueueBtn").onclick = () => {
  const card = $("#queueCard");
  card.classList.toggle("hidden");
  $("#npQueueBtn").classList.toggle("on", !card.classList.contains("hidden"));
  renderQueue();
};
function renderQueue() {
  const html = player.queue.map((t, i) => `
    <button class="queue-row ${player.current && t.id === player.current.id ? "current" : ""}" data-qid="${esc(t.id)}" data-qidx="${i}">
      <img loading="lazy" decoding="async" src="${esc(artSmall(t.artwork))}" alt="">
      <span class="q-main"><div class="q-title">${esc(t.title)}</div><div class="q-sub">${esc(t.artist)}${t.reason ? " · " + esc(t.reason) : ""}</div></span>
      ${t._smart ? `<span class="q-smart">Smart pick</span>` : ""}
      <span class="row-dur">${fmt(t.duration_s)}</span>
    </button>`).join("");
  const note = player.queue.length
    ? `${player.queue.length} tracks · radio continues when the queue ends`
    : "";
  [["#queueList", "#queueNote"], ["#panelQueueList", "#panelQueueNote"]]
    .forEach(([listSel, noteSel]) => {
      const box = $(listSel);
      if (!box) return;
      box.innerHTML = html;
      $(noteSel).textContent = note;
      box.querySelectorAll("[data-qidx]").forEach((b) => {
        b.addEventListener("click", () => {
          if (Date.now() - lastQueueDragEnd < 250) return;
          startAt(Number(b.dataset.qidx), false);
        });
        const idx = Number(b.dataset.qidx);
        if (idx <= player.index) return;
        b.draggable = true;
        b.addEventListener("dragstart", (e) => {
          dragQIdx = idx;
          e.dataTransfer.effectAllowed = "move";
          try { e.dataTransfer.setData("text/plain", String(idx)); } catch {}
          b.classList.add("dragging");
        });
        b.addEventListener("dragend", () => {
          dragQIdx = -1;
          lastQueueDragEnd = Date.now();
          box.querySelectorAll(".drag-over").forEach((r) => r.classList.remove("drag-over"));
        });
        b.addEventListener("dragover", (e) => {
          if (dragQIdx < 0) return;
          e.preventDefault();
          b.classList.add("drag-over");
        });
        b.addEventListener("dragleave", () => b.classList.remove("drag-over"));
        b.addEventListener("drop", (e) => {
          e.preventDefault();
          moveQueueItem(dragQIdx, idx);
        });
      });
    });
}
let dragQIdx = -1;
let lastQueueDragEnd = 0;
function moveQueueItem(from, to) {
  if (from < 0 || to < 0 || from === to) return;
  if (from <= player.index || to <= player.index) return;
  const [item] = player.queue.splice(from, 1);
  player.queue.splice(to, 0, item);
  renderQueue();
}

const panel = { open: false, tab: "lyrics" };
function syncPanelUi() {
  document.body.classList.toggle("panel-open", panel.open);
  $("#panelTabLyrics").classList.toggle("active", panel.tab === "lyrics");
  $("#panelTabQueue").classList.toggle("active", panel.tab === "queue");
  $("#panelLyricsView").classList.toggle("hidden", panel.tab !== "lyrics");
  $("#panelQueueView").classList.toggle("hidden", panel.tab !== "queue");
  $("#panelLyricsBtn").classList.toggle("on", panel.open && panel.tab === "lyrics");
  $("#queueBtn").classList.toggle("on", panel.open && panel.tab === "queue");
}
function setPanelTab(tab) {
  panel.tab = tab;
  syncPanelUi();
  if (tab === "lyrics") {
    loadLyricsForCurrent();
    updateLyricsSync(activeDeck.el.currentTime || 0, true);
  } else {
    renderQueue();
  }
}
function openPanel(tab) {
  panel.open = true;
  setPanelTab(tab || panel.tab);
  setTimeout(() => updateLyricsSync(activeDeck.el.currentTime || 0, true), 420);
  wakeMotionLoop(450);
}
function closePanel() {
  panel.open = false;
  syncPanelUi();
}
function togglePanel(tab) {
  if (panel.open && panel.tab === tab) closePanel();
  else openPanel(tab);
}
$("#panelTabLyrics").onclick = () => setPanelTab("lyrics");
$("#panelTabQueue").onclick = () => setPanelTab("queue");
$("#panelClose").onclick = closePanel;
$("#panelLyricsBtn").onclick = () => togglePanel("lyrics");

function playNext(track) {
  if (!track) return;
  register([track], null);
  if (!player.current) { playFromContext([track], 0, "Songs"); return; }
  player.queue.splice(player.index + 1, 0, track);
  renderQueue();
  toast("Plays next");
}
function addToQueue(track) {
  if (!track) return;
  register([track], null);
  if (!player.current) { playFromContext([track], 0, "Songs"); return; }
  player.queue.push(track);
  renderQueue();
  toast("Added to queue");
}
const ctxMenu = $("#ctxMenu");
let ctxOpen = false;
function closeCtxMenu() {
  ctxMenu.classList.add("hidden");
  ctxOpen = false;
}
let ctxLastX = 0, ctxLastY = 0;
function openCtxMenu(x, y, items) {
  ctxLastX = x; ctxLastY = y;
  ctxMenu.innerHTML = items.map((it, i) => it.sep
    ? `<div class="ctx-sep"></div>`
    : `<button class="ctx-item" data-ctx-item="${i}"><span class="ctx-ico">${it.icon || ""}</span>${esc(it.label)}</button>`).join("");
  ctxMenu.classList.remove("hidden");
  ctxOpen = true;
  const w = ctxMenu.offsetWidth;
  const h = ctxMenu.offsetHeight;
  ctxMenu.style.left = `${Math.max(6, Math.min(x, window.innerWidth - w - 8))}px`;
  ctxMenu.style.top = `${Math.max(6, Math.min(y, window.innerHeight - h - 8))}px`;
  ctxMenu.querySelectorAll("[data-ctx-item]").forEach((b) =>
    b.addEventListener("click", () => {
      const it = items[Number(b.dataset.ctxItem)];
      closeCtxMenu();
      if (it && it.action) it.action();
    }));
}
function trackCtxItems(track, playAction) {
  const items = [];
  if (playAction) items.push({ label: "Play", icon: "▶", action: playAction });
  items.push({ label: "Play Next", icon: "⤵", action: () => playNext(track) });
  items.push({ label: "Add to Queue", icon: "+", action: () => addToQueue(track) });
  items.push({ sep: true });
  items.push({
    label: isLiked(track.id) ? "Unlike" : "Like",
    icon: isLiked(track.id) ? "♥" : "♡",
    action: () => toggleLike(track),
  });
  items.push({ label: "Add to Playlist", icon: "＋", action: () => openPlaylistPicker(track) });
  if (track.source !== "local" && !downloads[track.id]) {
    items.push({ label: "Download", icon: "⬇", action: () => doDownload(track) });
  }
  if (track.artist_id || track.album_id) items.push({ sep: true });
  if (track.artist_id) {
    items.push({ label: "Go to Artist", icon: "→", action: () => navigate({ type: "artist", id: track.artist_id }) });
  }
  if (track.album_id) {
    items.push({ label: "Go to Album", icon: "→", action: () => navigate({ type: "album", id: track.album_id }) });
  }
  return items;
}
function openPlaylistPicker(track) {
  const items = playlists.map((p) => ({
    label: p.name, icon: "♪",
    action: () => addToPlaylist(p, track),
  }));
  if (items.length) items.push({ sep: true });
  items.push({
    label: "New Playlist…", icon: "＋",
    action: async () => { const p = await createPlaylist(); if (p) addToPlaylist(p, track); },
  });
  openCtxMenu(ctxLastX, ctxLastY, items);
}
document.addEventListener("contextmenu", (e) => {
  const row = e.target.closest("[data-play]");
  const albumCard = e.target.closest("[data-album]");
  const artistCard = e.target.closest("[data-artist]");
  if (!row && !albumCard && !artistCard) return;
  e.preventDefault();
  if (row) {
    const track = findTrack(row.dataset.play);
    if (!track) return;
    const list = contexts.get(row.dataset.ctx) || [track];
    const idx = list.findIndex((t) => t.id === track.id);
    const items = trackCtxItems(track,
      idx >= 0 ? () => playFromContext(list, idx, CTX_LABELS[row.dataset.ctx] || "Songs") : null);
    if (row.dataset.ctx === "playlistTracks" && routes[routeIdx].type === "playlist") {
      items.push({ sep: true });
      items.push({
        label: "Remove from Playlist", icon: "✕",
        action: () => {
          const p = getPlaylist(routes[routeIdx].id);
          if (p) { removeFromPlaylist(p, track.id); renderPlaylist(p.id); }
        },
      });
    }
    openCtxMenu(e.clientX, e.clientY, items);
  } else if (albumCard) {
    const id = albumCard.dataset.album;
    openCtxMenu(e.clientX, e.clientY, [
      { label: "Play", icon: "▶", action: () => quickPlayAlbum(id) },
      { label: "Open Album", icon: "→", action: () => navigate({ type: "album", id }) },
    ]);
  } else if (artistCard) {
    const id = artistCard.dataset.artist;
    openCtxMenu(e.clientX, e.clientY, [
      { label: "Play Top Songs", icon: "▶", action: () => quickPlayArtist(id) },
      { label: "Open Artist", icon: "→", action: () => navigate({ type: "artist", id }) },
    ]);
  }
});
document.addEventListener("mousedown", (e) => {
  if (ctxOpen && !e.target.closest("#ctxMenu")) closeCtxMenu();
});
view.addEventListener("scroll", () => { if (ctxOpen) closeCtxMenu(); }, { passive: true });
window.addEventListener("resize", () => { if (ctxOpen) closeCtxMenu(); });

const aboutCache = new Map();
let aboutKey = null;
async function loadAbout(track) {
  const card = $("#aboutCard");
  const id = track.artist_id;
  if (!id) { aboutKey = null; card.classList.add("hidden"); return; }
  if (id === aboutKey) return;
  aboutKey = id;
  card.classList.add("hidden");
  try {
    if (!aboutCache.has(id)) aboutCache.set(id, await api(`/artist/${encodeURIComponent(id)}`));
    if (aboutKey !== id) return;
    const a = aboutCache.get(id);
    $("#aboutArt").src = artSmall(a.artwork);
    $("#aboutName").textContent = a.name || track.artist;
    $("#aboutSubs").textContent = a.subscribers ? `${a.subscribers} subscribers` : "";
    const bio = a.description || "";
    $("#aboutBio").textContent = bio;
    $("#aboutBio").style.display = bio ? "" : "none";
    card.classList.remove("hidden");
    card.querySelector(".about-row").onclick = () => { closeNp(); navigate({ type: "artist", id }); };
  } catch { if (aboutKey === id) card.classList.add("hidden"); }
}

const accentCache = new Map();
let accentTrackId = null;
function applyArtworkAccent(track) {
  accentTrackId = track.id;
  if (settings.accentMode === "red") {
    setNpAccent(DEFAULT_ACCENT);
    vizNpColor = DEFAULT_ACCENT;
    return;
  }
  if (settings.accentMode === "custom") {
    setNpAccent(settings.customAccent);
    vizNpColor = settings.customAccent;
    return;
  }
  if (!track.artwork) {
    setNpAccent(null);
    vizNpColor = DEFAULT_ACCENT;
    return;
  }
  if (accentCache.has(track.id)) {
    const rgb = accentCache.get(track.id);
    setNpAccent(rgb);
    vizNpColor = rgb;
    return;
  }
  const img = new Image();
  img.crossOrigin = "anonymous";
  img.onload = () => {
    let rgb = null;
    try { rgb = sampleAccent(img); } catch { rgb = null; }
    if (!rgb) return;
    accentCache.set(track.id, rgb);
    if (accentTrackId === track.id && settings.accentMode === "artwork") {
      setNpAccent(rgb);
      vizNpColor = rgb;
    }
  };
  img.onerror = () => {};
  img.src = artMed(track.artwork);
}
function sampleAccent(img) {
  const S = 28;
  const cv = document.createElement("canvas");
  cv.width = S; cv.height = S;
  const ctx = cv.getContext("2d", { willReadFrequently: true });
  ctx.drawImage(img, 0, 0, S, S);
  const data = ctx.getImageData(0, 0, S, S).data;
  const buckets = new Map();
  for (let i = 0; i < data.length; i += 4) {
    const r = data[i], g = data[i + 1], b = data[i + 2];
    if (data[i + 3] < 200) continue;
    const mx = Math.max(r, g, b), mn = Math.min(r, g, b);
    if (mx < 40 || mx > 245 || mx - mn < 28) continue; // near-black, near-white, grey
    const key = `${Math.round(r / 32)}-${Math.round(g / 32)}-${Math.round(b / 32)}`;
    const w = (mx - mn) * (1 - Math.abs(mx - 150) / 300);
    const cur = buckets.get(key) || { r: 0, g: 0, b: 0, w: 0 };
    cur.r += r * w; cur.g += g * w; cur.b += b * w; cur.w += w;
    buckets.set(key, cur);
  }
  let best = null;
  buckets.forEach((v) => { if (!best || v.w > best.w) best = v; });
  if (!best || !best.w) return null;
  let r = best.r / best.w, g = best.g / best.w, b = best.b / best.w;
  const mean = (r + g + b) / 3; // saturation push, then lift the peak
  r = mean + (r - mean) * 1.35; g = mean + (g - mean) * 1.35; b = mean + (b - mean) * 1.35;
  const peak = Math.max(r, g, b);
  if (peak > 0) { const lift = 212 / peak; r *= lift; g *= lift; b *= lift; }
  const clamp = (v) => Math.max(0, Math.min(255, Math.round(v)));
  return `rgb(${clamp(r)}, ${clamp(g)}, ${clamp(b)})`;
}

const lyricsCache = new Map();
let lyricsTrackId = null;
const syncState = { lines: [], active: -1, trackId: null, karaoke: -1, wordCounts: [] };
const syncViews = [
  { box: $("#lyricsSync"), inner: $("#lyricsSyncInner"), els: [], words: [] },
  { box: $("#panelLyricsSync"), inner: $("#panelLyricsSyncInner"), els: [], words: [] },
];
const plainLyricsEls = [$("#lyricsText"), $("#panelLyricsText")];
function showNpLyrics() {
  $("#lyricsCard").classList.remove("hidden");
  $("#lyricsBtn").classList.add("on");
  loadLyricsForCurrent();
}
const insightCache = new Map();
let insightState = { trackId: null, status: "idle", data: null, error: "", visible: false };
function paintInsight() {
  const boxes = [$("#insightBox"), $("#panelInsightBox")].filter(Boolean);
  const btns = [$("#insightBtn"), $("#panelInsightBtn")].filter(Boolean);
  const track = player.current;
  const local = !track || track.source === "local";
  btns.forEach((b) => {
    b.classList.toggle("hidden", local);
    b.disabled = insightState.status === "loading";
    b.textContent = insightState.status === "loading" ? "Explaining…"
      : insightState.status === "done" && insightState.visible ? "Hide explanation" : "Explain";
    b.classList.toggle("on", insightState.status === "done" && insightState.visible);
  });
  let html = "";
  if (insightState.visible && insightState.status === "loading") {
    html = `<div class="muted small">Reading the lyrics. This takes a few seconds.</div>`;
  } else if (insightState.visible && insightState.status === "nokey") {
    html = `<div class="insight-text">Explanations need your own Gemini API key. Add it once in Settings.</div>
      <div class="vibe-actions"><button class="chip-btn on" data-insight-settings>Open Settings</button></div>`;
  } else if (insightState.visible && insightState.status === "error") {
    html = `<div class="error-note">${esc(insightState.error)}<button data-insight-retry>Retry</button></div>`;
  } else if (insightState.visible && insightState.status === "done" && insightState.data) {
    const d = insightState.data;
    html = `${d.meaning ? `<p class="insight-text">${esc(d.meaning)}</p>` : ""}
      ${d.mood ? `<div class="insight-mood">Mood: ${esc(d.mood)}</div>` : ""}
      ${(d.themes || []).length ? `<div class="insight-themes">${d.themes.map((t) =>
        `<span class="insight-theme">${esc(t)}</span>`).join("")}</div>` : ""}`;
  }
  boxes.forEach((box) => {
    box.innerHTML = html;
    box.classList.toggle("hidden", !html);
    const retry = box.querySelector("[data-insight-retry]");
    if (retry) retry.onclick = () => loadInsight();
    const go = box.querySelector("[data-insight-settings]");
    if (go) go.onclick = () => {
      if (!$("#nowPlaying").classList.contains("hidden")) closeNp();
      panel.open = false;
      syncPanelUi();
      navigate({ type: "settings" });
    };
  });
}
function resetInsight(track) {
  insightState = { trackId: track ? track.id : null, status: "idle", data: null, error: "", visible: false };
  paintInsight();
}
async function loadInsight() {
  const track = player.current;
  if (!track || track.source === "local") return;
  if (insightState.trackId !== track.id) resetInsight(track);
  if (insightState.status === "loading") return;
  if (insightState.status === "done") {
    insightState.visible = !insightState.visible;
    paintInsight();
    return;
  }
  const id = track.id;
  insightState.visible = true;
  if (insightCache.has(id)) {
    insightState.status = "done";
    insightState.data = insightCache.get(id);
    paintInsight();
    return;
  }
  insightState.status = "loading";
  insightState.error = "";
  paintInsight();
  try {
    const d = await apiPostJson("/ai/lyrics-insight", {
      video_id: id, title: track.title, artist: track.artist,
    });
    insightCache.set(id, d);
    aiConfiguredCache = true;
    if (insightState.trackId !== id || !player.current || player.current.id !== id) return;
    insightState.status = "done";
    insightState.data = d;
    paintInsight();
  } catch (e) {
    if (insightState.trackId !== id || !player.current || player.current.id !== id) return;
    if (e && e.status === 409) {
      insightState.status = "nokey";
      aiConfiguredCache = false;
    } else {
      insightState.status = "error";
      insightState.error = (e && e.message) || "The explanation did not go through. Retry.";
    }
    paintInsight();
  }
}
$("#insightBtn").onclick = () => loadInsight();
$("#panelInsightBtn").onclick = () => loadInsight();
function resetLyrics(track) {
  lyricsTrackId = track.id;
  resetInsight(track);
  translitState = { trackId: track.id, on: false, loading: false, lines: null, original: [], plain: "" };
  paintTranslit();
  clearSyncedLyrics();
  if (!$("#nowPlaying").classList.contains("hidden")) showNpLyrics();
  else {
    $("#lyricsCard").classList.add("hidden");
    $("#lyricsBtn").classList.remove("on");
  }
  if (panel.open && panel.tab === "lyrics") loadLyricsForCurrent();
}
function clearSyncedLyrics() {
  syncState.lines = [];
  syncState.active = -1;
  syncState.trackId = null;
  syncState.karaoke = -1;
  syncState.wordCounts = [];
  syncViews.forEach((v) => {
    v.els = [];
    v.words = [];
    v.box.classList.add("hidden");
    v.inner.innerHTML = "";
    v.inner.style.transform = "";
  });
  plainLyricsEls.forEach((el) => el.classList.remove("hidden"));
}
function showPlainLyrics(text) {
  clearSyncedLyrics();
  plainLyricsEls.forEach((el) => { el.textContent = text; });
}
function buildSyncedLyrics(lines) {
  clearSyncedLyrics();
  syncState.lines = lines;
  syncState.trackId = lyricsTrackId;
  syncState.wordCounts = lines.map((l) => l.text.split(/\s+/).filter(Boolean).length);
  syncViews.forEach((v) => {
    v.inner.innerHTML = lines.map((l, i) => {
      const words = l.text.split(/\s+/).filter(Boolean);
      if (!words.length) return `<div class="sync-line" data-li="${i}">${esc(l.text)}</div>`;
      return `<div class="sync-line has-words" data-li="${i}">${words.map((w) => `<span class="w">${esc(w)}</span>`).join(" ")}</div>`;
    }).join("");
    v.els = [...v.inner.children];
    v.words = v.els.map((el) => [...el.querySelectorAll(".w")]);
    v.els.forEach((el, i) => el.addEventListener("click", () => {
      activeDeck.el.currentTime = lines[i].t;
      updateLyricsSync(lines[i].t, true);
    }));
    v.box.classList.remove("hidden");
  });
  plainLyricsEls.forEach((el) => el.classList.add("hidden"));
  updateLyricsSync(activeDeck.el.currentTime || 0, true);
}
function updateLyricsSync(now, force = false) {
  const lines = syncState.lines;
  if (!lines.length || syncState.trackId !== lyricsTrackId) return;
  let idx = -1;
  for (let i = 0; i < lines.length; i++) {
    if (lines[i].t <= now + 0.05) idx = i; else break;
  }
  const changed = idx !== syncState.active || force;
  if (changed) {
    syncState.active = idx;
    syncState.karaoke = -1;
    syncViews.forEach((v) => {
      v.els.forEach((el, i) => {
        const distance = idx >= 0 ? Math.abs(i - idx) : 99;
        el.classList.toggle("active", i === idx);
        el.classList.toggle("passed", idx >= 0 && i < idx);
        el.classList.toggle("depth-1", distance === 1);
        el.classList.toggle("depth-2", distance === 2);
        el.classList.toggle("depth-3", distance === 3);
        el.classList.toggle("depth-far", idx >= 0 && distance >= 4);
        if (i !== idx) el.style.removeProperty("--karaoke");
      });
      const el = v.els[Math.max(0, idx)];
      if (el && v.box.clientHeight) {
        const y = v.box.clientHeight / 2 - (el.offsetTop + el.offsetHeight / 2);
        v.inner.style.transform = `translateY(${y}px)`;
      }
    });
  }
  if (idx < 0) return;
  if (!syncViews.some((v) => v.els[idx])) return;
  if (motionReduced()) {
    if (syncState.karaoke !== 1) {
      syncViews.forEach((v) => {
        if (v.els[idx]) v.els[idx].style.setProperty("--karaoke", "100%");
      });
      syncState.karaoke = 1;
    }
    return;
  }
  const start = lines[idx].t;
  const next = idx + 1 < lines.length ? lines[idx + 1].t : start + 5;
  const duration = Math.max(0.8, next - start);
  const pct = clamp01((now - start) / duration);
  if (force || Math.abs(pct - syncState.karaoke) >= 0.004) {
    const wordCount = syncState.wordCounts[idx] || 0;
    syncViews.forEach((v) => {
      if (!v.els[idx] || !v.box.clientHeight) return;
      v.els[idx].style.setProperty("--karaoke", `${(pct * 100).toFixed(2)}%`);
      const spans = v.words[idx];
      if (spans && wordCount) {
        spans.forEach((s, j) => {
          s.style.setProperty("--w", `${(clamp01(pct * wordCount - j) * 100).toFixed(1)}%`);
        });
      }
    });
    syncState.karaoke = pct;
  }
}
$("#npDownload").onclick = () => {
  if (player.current && player.current.source !== "local" && !downloads[player.current.id]) doDownload(player.current);
  else if (player.current) toast("Already saved for offline");
};
const LYRICS_STORE_KEY = "arzxsh.lyricsCache";
function storedLyrics(id) {
  try {
    const all = store.get(LYRICS_STORE_KEY, {});
    const hit = all && typeof all === "object" ? all[id] : null;
    return hit && (hit.lyrics || (hit.synced && hit.synced.length))
      ? hit : null;
  } catch { return null; }
}
function rememberLyrics(id, r) {
  if (!r || !(r.lyrics || (r.synced && r.synced.length))) return;
  lyricsCache.set(id, r);
  try {
    const all = store.get(LYRICS_STORE_KEY, {});
    const clean = all && typeof all === "object" && !Array.isArray(all)
      ? all : {};
    clean[id] = { lyrics: r.lyrics || null, synced: r.synced || null };
    Object.keys(clean).slice(0, -60).forEach((k) => delete clean[k]);
    store.set(LYRICS_STORE_KEY, clean);
  } catch {}
}
async function loadLyricsForCurrent() {
  if (!player.current) return;
  const track = player.current;
  const id = track.id;
  if (lyricsCache.has(id)) { fillLyrics(lyricsCache.get(id)); return; }
  const stored = storedLyrics(id);
  if (stored) { lyricsCache.set(id, stored); fillLyrics(stored); return; }
  showPlainLyrics("Loading…");
  $("#lyricsSource").textContent = "";
  const localId = track.source === "local" ? id : downloads[id];
  const paths = track.source === "local"
    ? [`/local/lyrics/${encodeURIComponent(id)}`]
    : [`/lyrics/${encodeURIComponent(id)}`,
       ...(localId
         ? [`/local/lyrics/${encodeURIComponent(localId)}`] : [])];
  for (const path of paths) {
    try {
      const r = await api(path);
      if (r && (r.lyrics || (r.synced && r.synced.length))) {
        rememberLyrics(id, r);
        if (lyricsTrackId === id) fillLyrics(r);
        return;
      }
    } catch {}
  }
  if (lyricsTrackId === id) {
    showPlainLyrics(track.source === "local" || localId
      ? "No lyrics saved for this track yet. Use Fetch missing covers & lyrics on the On this device page while online."
      : "No lyrics found for this track.");
  }
}
let translitState = { trackId: null, on: false, loading: false, lines: null, original: [], plain: "" };
const translitCache = new Map();
function needsTranslit(lines) {
  let letters = 0, nonLatin = 0;
  for (const line of lines) for (const ch of line) {
    if (/\p{L}/u.test(ch)) { letters++; if (ch.codePointAt(0) > 0x024f) nonLatin++; }
  }
  return letters > 0 && nonLatin * 4 >= letters;
}
function paintTranslit() {
  const btns = [$("#translitBtn"), $("#panelTranslitBtn")].filter(Boolean);
  const show = needsTranslit(translitState.original);
  btns.forEach((b) => {
    b.classList.toggle("hidden", !show);
    b.disabled = translitState.loading;
    b.textContent = translitState.loading ? "…" : translitState.on ? "Original" : "ABC";
    b.classList.toggle("on", translitState.on);
    b.title = translitState.on ? "Show original script" : "Transliterate to Latin letters";
  });
}
function applyTranslit() {
  const texts = translitState.on ? translitState.lines : null;
  if (syncState.lines.length && syncState.trackId === lyricsTrackId) {
    const mapped = syncState.lines.map((l, i) => ({
      t: l.t,
      text: (texts && texts[i]) || translitState.original[i] || l.text,
    }));
    buildSyncedLyrics(mapped);
  } else if (translitState.plain) {
    showPlainLyrics(texts ? texts.join("\n") : translitState.plain);
  }
  paintTranslit();
}
async function toggleTranslit() {
  if (translitState.loading) return;
  if (translitState.on) { translitState.on = false; applyTranslit(); return; }
  if (translitState.lines) { translitState.on = true; applyTranslit(); return; }
  const id = lyricsTrackId;
  const cached = translitCache.get(id);
  if (cached) {
    translitState.lines = cached;
    translitState.on = true;
    applyTranslit();
    return;
  }
  translitState.loading = true;
  paintTranslit();
  try {
    const d = await apiPostJson("/ai/lyrics-transliterate", { lines: translitState.original });
    if (!d || !Array.isArray(d.lines) || d.lines.length !== translitState.original.length) {
      throw new Error("bad");
    }
    translitCache.set(id, d.lines);
    if (lyricsTrackId !== id) return;
    translitState.lines = d.lines;
    translitState.on = true;
    applyTranslit();
  } catch (e) {
    toast(e && e.status === 409
      ? "This script needs Gemini to transliterate. Add your own Gemini API key in Settings."
      : "Transliteration failed. Tap ABC to retry.");
  } finally {
    translitState.loading = false;
    paintTranslit();
  }
}
$("#translitBtn").onclick = () => toggleTranslit();
$("#panelTranslitBtn").onclick = () => toggleTranslit();
function fillLyrics(r) {
  translitState = {
    trackId: lyricsTrackId, on: false, loading: false, lines: null,
    original: r.synced && r.synced.length
      ? r.synced.map((l) => l.text || "")
      : (r.lyrics || "").split("\n"),
    plain: r.lyrics || "",
  };
  if (r.synced && r.synced.length) buildSyncedLyrics(r.synced);
  else showPlainLyrics(r.lyrics || "No lyrics found for this track.");
  $("#lyricsSource").textContent = "";
  paintTranslit();
}
$("#lyricsBtn").onclick = () => {
  const card = $("#lyricsCard");
  const show = card.classList.contains("hidden");
  card.classList.toggle("hidden", !show);
  $("#lyricsBtn").classList.toggle("on", show);
  if (show) loadLyricsForCurrent();
};

const vizEntries = [
  { canvas: $("#viz"), ctx: $("#viz").getContext("2d"), bars: 56, np: true, w: 0, h: 0, levels: null, peaks: null },
  { canvas: $("#vizMini"), ctx: $("#vizMini").getContext("2d"), bars: 14, np: false, w: 0, h: 0, levels: null, peaks: null },
];
vizEntries.forEach((entry) => {
  entry.levels = new Float32Array(entry.bars);
  entry.peaks = new Float32Array(entry.bars);
});
function fitVizEntry(entry) {
  const w = entry.canvas.clientWidth || 0;
  const h = entry.canvas.clientHeight || 0;
  if (!w || !h) { entry.w = 0; entry.h = 0; return; }
  const dpr = Math.min(window.devicePixelRatio || 1, 2);
  const pw = Math.round(w * dpr);
  const ph = Math.round(h * dpr);
  if (entry.canvas.width !== pw || entry.canvas.height !== ph) {
    entry.canvas.width = pw;
    entry.canvas.height = ph;
  }
  entry.ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  entry.w = w;
  entry.h = h;
}
function fitVizEntries() { vizEntries.forEach(fitVizEntry); }
if ("ResizeObserver" in window) {
  const vizResizeObserver = new ResizeObserver((entries) => {
    entries.forEach((resizeEntry) => {
      const entry = vizEntries.find((v) => v.canvas === resizeEntry.target);
      if (entry) fitVizEntry(entry);
    });
  });
  vizEntries.forEach((entry) => vizResizeObserver.observe(entry.canvas));
}
window.addEventListener("resize", fitVizEntries);
function visualizerHasEnergy() {
  return vizEntries.some((entry) =>
    entry.levels.some((v) => v > 0.012) || entry.peaks.some((v) => v > 0.012));
}
let vizLastTs = 0;
function drawVisualizers(dt, ts) {
  if (settings.vizStyle === "off") return;
  if (ts - vizLastTs < 33) return;
  vizLastTs = ts;
  const npOpen = !$("#nowPlaying").classList.contains("hidden");
  const playerVisible = !$("#player").classList.contains("hidden");
  if (!npOpen && !playerVisible) return;
  const live = webAudioOk && analyser && player.playing;
  let freq = null;
  let wave = null;
  if (live && settings.vizStyle === "bars") {
    freq = new Uint8Array(analyser.frequencyBinCount);
    analyser.getByteFrequencyData(freq);
  } else if (live && settings.vizStyle === "wave") {
    wave = new Uint8Array(analyser.fftSize);
    analyser.getByteTimeDomainData(wave);
  }
  vizEntries.forEach((entry) => {
    if (entry.np && !npOpen) return;
    if (!entry.np && !playerVisible) return;
    if (!entry.w || !entry.h) return;
    const { ctx, w, h } = entry;
    const color = entry.np ? vizNpColor : vizMainColor;
    ctx.clearRect(0, 0, w, h);
    if (settings.vizStyle === "wave") {
      ctx.beginPath();
      ctx.strokeStyle = color;
      ctx.lineWidth = 2;
      ctx.globalAlpha = live || !webAudioOk ? 0.9 : 0.38;
      const points = 96;
      for (let i = 0; i <= points; i++) {
        const x = (i / points) * w;
        let v = 0;
        if (wave) v = (wave[Math.floor((i / points) * (wave.length - 1))] - 128) / 128;
        else if (!webAudioOk) v = Math.sin(i * 0.32 + ts / 280) * (player.playing ? 0.17 : 0.08);
        const y = h / 2 + v * (h * 0.46);
        if (i === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
      }
      ctx.stroke();
      ctx.globalAlpha = 1;
      return;
    }
    const bw = w / entry.bars;
    ctx.fillStyle = color;
    for (let i = 0; i < entry.bars; i++) {
      let target = 0;
      if (freq) target = freq[Math.floor((i / entry.bars) * freq.length * 0.72)] / 255;
      else if (!webAudioOk) target = player.playing
        ? 0.18 + 0.5 * Math.abs(Math.sin(ts / 340 + i * 1.93) * Math.sin(ts / 211 + i * 0.71))
        : 0.06;
      const level = entry.levels[i];
      entry.levels[i] = target > level
        ? level + (target - level) * 0.58
        : level + (target - level) * 0.12;
      const smoothed = entry.levels[i];
      entry.peaks[i] = smoothed > entry.peaks[i]
        ? smoothed
        : Math.max(smoothed, entry.peaks[i] - dt * 0.22);
      const bh = Math.max(2, smoothed * h);
      ctx.globalAlpha = 0.5 + smoothed * 0.5;
      ctx.fillRect(i * bw + 1, h - bh, Math.max(1, bw - 2), bh);
      const peakY = Math.max(0, h - entry.peaks[i] * h - 2);
      ctx.globalAlpha = 0.88;
      ctx.fillRect(i * bw + 1, peakY, Math.max(1, bw - 2), 2);
    }
    ctx.globalAlpha = 1;
  });
}
const frameState = { id: 0, running: false, lastTs: 0, until: 0, lastSeekTs: 0 };
function wakeMotionLoop(ms = 0) {
  if (ms) frameState.until = Math.max(frameState.until, performance.now() + ms);
  if (frameState.running || document.hidden || !player.current) return;
  frameState.running = true;
  frameState.id = requestAnimationFrame(motionFrame);
}
function stopMotionLoop() {
  if (frameState.id) cancelAnimationFrame(frameState.id);
  frameState.id = 0;
  frameState.running = false;
  frameState.lastTs = 0;
}
function lyricsVisible() {
  if (!$("#nowPlaying").classList.contains("hidden")) return true;
  const card = $("#lyricsCard");
  return !!card && !card.classList.contains("hidden");
}
function motionFrame(ts) {
  frameState.id = 0;
  frameState.running = false;
  if (document.hidden || !player.current) { frameState.lastTs = 0; return; }
  const dt = frameState.lastTs ? Math.min(0.05, (ts - frameState.lastTs) / 1000) : 1 / 60;
  frameState.lastTs = ts;
  const el = activeDeck.el;
  const now = el.currentTime || 0;
  const dur = el.duration || 0;
  let alive = player.playing || scrubbing;
  try {
    if (dur && (scrubbing || ts - frameState.lastSeekTs >= 33)) {
      frameState.lastSeekTs = ts;
      syncSeek(now, dur);
    }
    if (syncState.lines.length && lyricsVisible()) updateLyricsSync(now);
    drawVisualizers(dt, ts);
    alive = alive || ts < frameState.until || visualizerHasEnergy();
  } catch (err) {
    alive = player.playing || scrubbing;
  }
  if (alive) {
    wakeMotionLoop();
  } else {
    frameState.lastTs = 0;
  }
}
document.addEventListener("visibilitychange", () => {
  if (document.hidden) stopMotionLoop();
  else wakeMotionLoop(300);
});
setInterval(() => {
  if (player.playing && player.current && !document.hidden && !frameState.running) wakeMotionLoop();
}, 2500);

document.addEventListener("keydown", (e) => {
  const tag = e.target.tagName;
  const typing = tag === "TEXTAREA" || tag === "SELECT" ||
    (tag === "INPUT" && ["text", "search", "color"].includes(e.target.type));
  if (e.key === "Escape") {
    if (ctxOpen) { closeCtxMenu(); return; }
    if (panel.open) { closePanel(); return; }
    if (!$("#nowPlaying").classList.contains("hidden")) { closeNp(); return; }
    return;
  }
  if (typing) return;
  if (e.key === "/") {
    e.preventDefault();
    searchInput.focus();
    searchInput.select();
    return;
  }
  if ((e.ctrlKey || e.metaKey) && e.key === "ArrowRight") {
    e.preventDefault();
    const n = nextIndex(false);
    if (n >= 0) startAt(n, false);
    return;
  }
  if ((e.ctrlKey || e.metaKey) && e.key === "ArrowLeft") {
    e.preventDefault();
    prevTrack();
    return;
  }
  if (e.key === "l" || e.key === "L") { togglePanel("lyrics"); return; }
  if (e.key === "q" || e.key === "Q") { togglePanel("queue"); return; }
  if (e.key === "f" || e.key === "F") {
    if ($("#nowPlaying").classList.contains("hidden")) openNp(false);
    return;
  }
  if (!player.current) return;
  if (e.code === "Space" && tag !== "BUTTON") { e.preventDefault(); togglePlay(); }
  else if (e.key === "ArrowRight" && tag !== "INPUT") activeDeck.el.currentTime += 10;
  else if (e.key === "ArrowLeft" && tag !== "INPUT") activeDeck.el.currentTime -= 10;
  else if (e.key === "ArrowUp" && tag !== "INPUT") {
    e.preventDefault();
    setVolume(Number($("#volume").value) + 5);
  } else if (e.key === "ArrowDown" && tag !== "INPUT") {
    e.preventDefault();
    setVolume(Number($("#volume").value) - 5);
  }
});

document.body.classList.add("no-player");
applySettings(false);
paintSeekRatio(0, 0);
renderSideRecent();
renderSidePlaylists();
const ART_SPACER = "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7";
const artHealTried = new Set();
async function healArtwork(id) {
  if (!id || artHealTried.has(id) || !/^[A-Za-z0-9_-]{11}$/.test(id)) return;
  artHealTried.add(id);
  const track = findTrack(id);
  if (!track || !track.artwork) return;
  let fresh = null;
  try {
    const q = encodeURIComponent(`${track.title || ""} ${track.artist || ""}`.trim());
    const data = await api(`/search?q=${q}`);
    fresh = (data.results || []).find((t) => t.id === id) || null;
  } catch { return; }
  if (!fresh || !fresh.artwork) return;
  [recentPlays, likes, ...playlists.map((p) => p.tracks)].forEach((list) =>
    (list || []).forEach((t) => { if (t && t.id === id) t.artwork = fresh.artwork; }));
  const reg = trackReg.get(id);
  if (reg) reg.artwork = fresh.artwork;
  store.set("arzxsh.likes", likes);
  store.set("arzxsh.recent", recentPlays);
  store.set("arzxsh.playlists", playlists);
  document.querySelectorAll(`[data-play="${CSS.escape(id)}"] img`).forEach((img) => {
    img.src = img.closest(".card-art") ? artMed(fresh.artwork) : artSmall(fresh.artwork);
  });
  if (player.current && player.current.id === id) {
    const pArt = $("#pArt");
    if (pArt) pArt.src = artSmall(fresh.artwork);
  }
}
document.addEventListener("error", (e) => {
  const t = e.target;
  if (t && t.tagName === "IMG" && t.src !== ART_SPACER && !t.src.startsWith("data:")) {
    const tries = Number(t.dataset.artTries || 0);
    if (tries < 2 && t.src) {
      t.dataset.artTries = String(tries + 1);
      const src = t.src;
      setTimeout(() => { if (t.isConnected) { t.removeAttribute("src"); t.src = src; } }, 800 * (tries + 1));
      return;
    }
    const holder = t.closest ? t.closest("[data-play]") : null;
    if (holder) healArtwork(holder.dataset.play);
    t.src = ART_SPACER;
  }
}, true);
[likes, recentPlays, ...playlists.map((p) => p.tracks)].forEach((list) => {
  list.forEach((t) => {
    if (!t || !t.artwork) return;
    if (t.artwork.includes("googleusercontent.com")) {
      if (/=w\d+-h\d+/.test(t.artwork)) {
        t.artwork = t.artwork.replace(/=w\d+-h\d+/, "=w1080-h1080");
      } else if (!t.artwork.split("/").pop().includes("=")) {
        t.artwork += "=w1080-h1080";
      }
    }
  });
});
store.set("arzxsh.likes", likes);
store.set("arzxsh.recent", recentPlays);
store.set("arzxsh.playlists", playlists);
const bootOverlay = $("#bootOverlay");
if (bootOverlay) {
  const bootStart = performance.now();
  let bootGone = false;
  const dismissBoot = () => {
    if (bootGone) return;
    bootGone = true;
    if (motionReduced()) { bootOverlay.remove(); return; }
    bootOverlay.classList.add("boot-hide");
    setTimeout(() => bootOverlay.remove(), 500);
  };
  bootOverlay.addEventListener("click", dismissBoot);
  const bootWatch = setInterval(() => {
    const waited = performance.now() - bootStart;
    const ready = view.querySelector(".row, .card, .error-note, .empty-note");
    if ((ready && waited > 1000) || waited > 4000) {
      clearInterval(bootWatch);
      dismissBoot();
    }
  }, 150);
}
navigate({ type: "home" }, true);
runSyncNow(false).catch(() => {});
if (new URLSearchParams(location.search).has("debug")) {
  window.__arzxsh = { player, decks };
}
api("/local").then((d) => {
  const present = new Set(d.tracks.map((t) => t.id));
  let changed = false;
  Object.keys(downloads).forEach((k) => {
    if (!present.has(downloads[k])) { delete downloads[k]; changed = true; }
  });
  if (changed) store.set("arzxsh.downloads", downloads);
}).catch(() => {});
