// phone-location 플러그인 시험(point speed/provider/bearing, activity 구간)
import { test } from "node:test";
import assert from "node:assert/strict";

async function load() {
  const url = new URL("../../plugins/phone-location/main.js", import.meta.url);
  return (await import(url.href + "?t=" + Math.random())).default;
}

function host() {
  const events = []; const spans = []; let handler = null;
  const ctx = {
    on(src, fn) { assert.equal(src, "location"); handler = fn; },
    event: { emit(out, row) { assert.equal(out, "point"); events.push(row); } },
    span: {
      open(out, row) { assert.equal(out, "activity"); spans.push({ ...row }); return spans.length - 1; },
      close(id, end) { spans[id].end = end; }
    },
    now: () => "2026-12-21T09:00:00Z"
  };
  return { ctx, events, spans, send: ev => handler(ev) };
}

test("point는 speed/provider/bearing을 보존하고 activity는 전환 시 구간을 나눈다", async () => {
  const p = await load(), h = host();
  p.start(h.ctx);
  h.send({ time: "2026-12-21T00:00:00Z", lat: 37.3, lon: 127.3, accuracy: 12, speed: 5.5, provider: "fused", bearing: 90 });
  assert.equal(h.events.length, 1);
  assert.equal(h.events[0].speed, 5.5);
  assert.equal(h.events[0].provider, "fused");
  assert.equal(h.events[0].bearing, 90);

  h.send({ time: "2026-12-21T00:01:00Z", kind: "activity", activity: "IN_VEHICLE", confidence: 90 });
  h.send({ time: "2026-12-21T00:02:00Z", kind: "activity", activity: "IN_VEHICLE", confidence: 95 });
  h.send({ time: "2026-12-21T00:10:00Z", kind: "activity", activity: "STILL", confidence: 88 });
  p.stop(h.ctx);
  assert.equal(h.spans.length, 2);
  assert.equal(h.spans[0].activity, "IN_VEHICLE");
  assert.equal(h.spans[0].end, "2026-12-21T00:10:00Z");
  assert.equal(h.spans[1].activity, "STILL");
  assert.equal(h.spans[1].end, "2026-12-21T09:00:00Z");
});
