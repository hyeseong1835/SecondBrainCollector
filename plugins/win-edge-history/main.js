// Microsoft Edge 방문 기록 수집기.
// 호스트 edge_history 소스가 잠긴 History SQLite를 임시 복사해 보내 준 방문 이벤트를 필터링·마스킹하여 저장한다.
const SENSITIVE_KEYS = new Set([
  "token", "access_token", "refresh_token", "id_token",
  "key", "api_key", "apikey", "code", "auth", "secret",
  "password", "passwd", "pwd", "session", "sessionid", "sid",
  "sig", "signature", "jwt", "credential", "oauth", "nonce",
  "state", "csrf", "xsrf", "ticket", "email", "phone"
]);
const SENSITIVE_SUFFIXES = ["_token", "_key", "_secret", "_auth", "-token", "-key", "-secret"];
const SENSITIVE_FRAG = ["token=", "access_token=", "id_token=", "code=", "key=", "secret="];

function asList(v) {
  if (!Array.isArray(v)) return [];
  return v.map(x => String(x || "").trim().toLowerCase()).filter(Boolean);
}

function isSensitiveKey(key) {
  const k = String(key || "").toLowerCase();
  if (!k) return false;
  if (SENSITIVE_KEYS.has(k)) return true;
  return SENSITIVE_SUFFIXES.some(s => k.endsWith(s));
}

function maskUrl(raw) {
  if (!raw || typeof raw !== "string") return "";
  let s = raw.trim();
  if (!/^https?:\/\//i.test(s)) return "";
  let hash = "";
  const hi = s.indexOf("#");
  if (hi >= 0) {
    hash = s.slice(hi + 1);
    s = s.slice(0, hi);
    const hl = hash.toLowerCase();
    if (SENSITIVE_FRAG.some(m => hl.includes(m))) hash = "";
  }
  const qi = s.indexOf("?");
  if (qi >= 0) {
    const base = s.slice(0, qi);
    const qs = s.slice(qi + 1);
    const masked = qs.split("&").filter(Boolean).map(part => {
      const eq = part.indexOf("=");
      if (eq <= 0) return part;
      const rawKey = part.slice(0, eq);
      let decoded = rawKey;
      try { decoded = decodeURIComponent(rawKey.replace(/\+/g, " ")); } catch (e) {}
      return isSensitiveKey(decoded) ? rawKey + "=***" : part;
    }).join("&");
    s = masked ? base + "?" + masked : base;
  }
  return hash ? s + "#" + hash : s;
}

function isExcludedDomain(domain, list) {
  const d = String(domain || "").toLowerCase();
  if (!d) return true;
  return list.some(ex => d === ex || d.endsWith("." + ex));
}

function hasExcludedKeyword(url, title, list) {
  if (!list.length) return false;
  const hay = (String(url || "") + "\n" + String(title || "")).toLowerCase();
  return list.some(kw => hay.includes(kw));
}

let flushFn = null;

export default {
  start(ctx) {
    const settings = ctx.settings || {};
    const excludeDomains = asList(settings.exclude_domains);
    const excludeKeywords = asList(settings.exclude_keywords);
    const cursor = { ...((ctx.state && ctx.state.get("cursor")) || {}) };
    const rawIds = (ctx.state && ctx.state.get("cursor_ids")) || {};
    const cursorIds = {};
    for (const k of Object.keys(rawIds)) {
      if (Array.isArray(rawIds[k])) cursorIds[k] = rawIds[k].slice();
    }
    let dirty = false;

    const flush = () => {
      if (!dirty) return;
      dirty = false;
      if (ctx.state && ctx.state.set) {
        ctx.state.set("cursor", cursor);
        ctx.state.set("cursor_ids", cursorIds);
      }
    };
    flushFn = flush;
    if (ctx.every) ctx.every("10s", flush);

    ctx.on("edge_history", ev => {
      if (!ev || !ev.time) return;
      const profile = String(ev.profile || "Default");
      const visitTimeUs = Number(ev.visit_time_us || 0);
      const lastUs = Number(cursor[profile] || 0);
      const visitId = ev.visit_id != null ? String(ev.visit_id) : null;
      const seenAtLast = Array.isArray(cursorIds[profile]) ? cursorIds[profile] : [];

      if (visitTimeUs > 0) {
        if (visitTimeUs < lastUs) return;
        if (visitTimeUs === lastUs && (visitId === null || seenAtLast.includes(visitId))) return;
      }

      const url = maskUrl(ev.url);
      if (!url) return;
      const domain = String(ev.domain || "").toLowerCase();
      const title = String(ev.title || "");

      if (visitTimeUs > lastUs) {
        cursor[profile] = visitTimeUs;
        cursorIds[profile] = visitId !== null ? [visitId] : [];
        dirty = true;
      } else if (visitTimeUs === lastUs && visitId !== null && !seenAtLast.includes(visitId)) {
        const nextIds = seenAtLast.concat(visitId);
        cursorIds[profile] = nextIds.length > 200 ? nextIds.slice(-200) : nextIds;
        dirty = true;
      }

      if (isExcludedDomain(domain, excludeDomains)) return;
      if (hasExcludedKeyword(url, title, excludeKeywords)) return;

      const key = visitId !== null ? profile + ":" + visitId : undefined;
      ctx.event.emit("visit", {
        time: ev.time,
        url,
        domain,
        title,
        profile,
        transition: String(ev.transition || "other"),
        duration_ms: Number(ev.duration_ms || 0)
      }, key ? { key } : undefined);
    });
  },
  stop() {
    if (flushFn) { flushFn(); flushFn = null; }
  }
};
