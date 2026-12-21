// 미디어 재생 수집기. media 소스. 앱별로 재생 중인 동안 하나의 구간. 곡이 바뀌면 새 구간.
const cur = {}; // app -> { id, title }
export default {
  start(ctx) {
    ctx.on("media", ev => {
      const app = ev.app;
      const c = cur[app];
      if (ev.playing) {
        if (c && c.title === ev.title) return;
        if (c) ctx.span.close(c.id, ev.time);
        cur[app] = {
          id: ctx.span.open("media", { start: ev.time, app: ev.app, title: ev.title, artist: ev.artist, album: ev.album }),
          title: ev.title
        };
      } else if (c) {
        ctx.span.close(c.id, ev.time);
        delete cur[app];
      }
    });
  },
  stop(ctx) {
    const now = ctx.now();
    for (const app of Object.keys(cur)) {
      ctx.span.close(cur[app].id, now);
      delete cur[app];
    }
  }
};
