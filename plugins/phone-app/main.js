// 앱 사용 수집기. usage 읽기 소스를 15분마다 읽어 resumed→paused 짝을 구간으로. 5분 겹쳐 읽어도 id가 같아 안전하다.
function toSpans(events, open) {
  const out = [];
  let cur = open && open.package ? open.package : null;
  let since = cur ? open.since : null;
  const openSinceMs = since != null ? new Date(since).getTime() : null;
  for (const e of events) {
    if (openSinceMs != null && new Date(e.time).getTime() < openSinceMs) continue;
    if (e.type === "resumed") {
      if (cur && cur !== e.package) out.push({ start: since, end: e.time, package: cur });
      if (cur !== e.package) { cur = e.package; since = e.time; }
    } else if ((e.type === "paused" || e.type === "stopped" || e.type === "screen_off") && cur) {
      if ((e.type === "paused" || e.type === "stopped") && e.package !== cur) continue;
      out.push({ start: since, end: e.time, package: cur });
      cur = null;
      since = null;
    }
  }
  return {
    spans: out.filter(s => new Date(s.end) - new Date(s.start) >= 1000),   // 1초 미만은 버린다(순간 전환 잡음)
    open: cur ? { package: cur, since } : null,
  };
}
export default {
  start(ctx) {
    const poll = () => {
      const now = ctx.now();
      const from = ctx.state.get("last") || new Date(now - 24 * 3600 * 1000).toISOString();
      const events = ctx.read("usage", { from, to: now.toISOString() });
      const { spans, open } = toSpans(events, ctx.state.get("open") || null);
      for (const s of spans) ctx.span.put("app", s);
      ctx.state.set("open", open);
      ctx.state.set("last", new Date(now - 5 * 60 * 1000).toISOString());
    };
    ctx.every("15m", poll);
    poll();
  },
  stop(ctx) {}
};
