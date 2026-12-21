// 위치 점·활동 인식. location 소스의 갱신을 시점 행(point)과 활동 구간(activity)으로 저장한다.
let curActivity = null; // { id, activity }

export default {
  start(ctx) {
    ctx.on("location", ev => {
      if (ev.kind === "activity") {
        const act = ev.activity || "UNKNOWN";
        if (curActivity && curActivity.activity === act) return;
        if (curActivity) { ctx.span.close(curActivity.id, ev.time); curActivity = null; }
        if (act === "UNKNOWN") return;
        curActivity = {
          activity: act,
          id: ctx.span.open("activity", { start: ev.time, activity: act, confidence: ev.confidence ?? null })
        };
        return;
      }
      ctx.event.emit("point", {
        time: ev.time,
        lat: ev.lat,
        lon: ev.lon,
        accuracy: ev.accuracy ?? null,
        speed: ev.speed ?? null,
        provider: ev.provider ?? null,
        bearing: ev.bearing ?? null
      });
    });
  },
  stop(ctx) {
    if (curActivity) { ctx.span.close(curActivity.id, ctx.now()); curActivity = null; }
  }
};
