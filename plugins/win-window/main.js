// 포커스 창 수집기. window 소스의 이벤트를 구간으로. 제목 마스킹은 privacy 설정.
// cur를 먼저 비우고 닫는다: 닫기가 실패해도(시간 초과 등) 다음 이벤트가 닫힌 구간을 다시 닫으려 하지 않게.
let cur = null;
export default {
  start(ctx) {
    ctx.on("window", ev => {
      const prev = cur; cur = null;
      if (prev != null) ctx.span.close(prev, ev.time);
      const masked = (ctx.privacy.mask_title_apps || []).includes(ev.app);
      cur = ctx.span.open("window", { start: ev.time, app: ev.app, title: masked ? null : ev.title, pid: ev.pid });
    });
    if (ctx.has && ctx.has("event:power")) {
      ctx.on("power", ev => {
        if (ev.kind === "lock" || ev.kind === "sleep" || ev.kind === "shutdown" || ev.kind === "logoff") {
          const prev = cur; cur = null;
          if (prev != null) ctx.span.close(prev, ev.time);
        }
      });
    }
  },
  stop(ctx) { const prev = cur; cur = null; if (prev != null) ctx.span.close(prev, ctx.now()); }
};
