import { test } from "node:test";
import assert from "node:assert/strict";

async function load() {
  const url = new URL("../../plugins/win-edge-history/main.js", import.meta.url);
  return (await import(url.href + "?t=" + Math.random())).default;
}

function makeHost(settings = {}, initialState = {}) {
  const events = [];
  const store = { ...initialState };
  let handler = null;
  let timer = null;
  const ctx = {
    settings,
    on(src, fn) { assert.equal(src, "edge_history"); handler = fn; },
    every(interval, fn) { if (interval === "10s") timer = fn; },
    event: { emit(out, row, opt) { assert.equal(out, "visit"); events.push({ row, opt }); } },
    state: {
      get(k) { return store[k]; },
      set(k, v) { store[k] = JSON.parse(JSON.stringify(v)); }
    }
  };
  return { ctx, events, store, send: ev => handler(ev), tick: () => timer && timer() };
}

test("방문 이벤트 저장 및 민감 쿼리 파라미터 마스킹", async () => {
  const p = await load();
  const h = makeHost({ exclude_domains: ["localhost"], exclude_keywords: [] });
  p.start(h.ctx);

  h.send({
    time: "2026-12-21T09:00:00Z",
    url: "https://example.com/view?id=42&access_token=abc&api_key=xyz#token=hash",
    domain: "example.com",
    title: "문서",
    profile: "Default",
    visit_id: 101,
    visit_time_us: 1000,
    transition: "typed",
    duration_ms: 5000
  });

  assert.equal(h.events.length, 1);
  assert.equal(h.events[0].opt.key, "Default:101");
  assert.equal(h.events[0].row.url, "https://example.com/view?id=42&access_token=***&api_key=***");
});

test("exclude_domains(하위 도메인 포함) 및 exclude_keywords 필터", async () => {
  const p = await load();
  const h = makeHost({
    exclude_domains: ["localhost", "private.example"],
    exclude_keywords: ["비밀문서", "checkout"]
  });
  p.start(h.ctx);

  const base = { time: "2026-12-21T09:00:00Z", profile: "Default", transition: "link", duration_ms: 1000 };
  h.send({ ...base, visit_id: 1, visit_time_us: 10, url: "http://localhost:3000/", domain: "localhost", title: "dev" });
  h.send({ ...base, visit_id: 2, visit_time_us: 20, url: "https://sub.private.example/a", domain: "sub.private.example", title: "sub" });
  h.send({ ...base, visit_id: 3, visit_time_us: 30, url: "https://ok.example/a", domain: "ok.example", title: "내 비밀문서 보기" });
  h.send({ ...base, visit_id: 4, visit_time_us: 40, url: "https://ok.example/CHECKOUT/pay", domain: "ok.example", title: "결제" });
  h.send({ ...base, visit_id: 5, visit_time_us: 50, url: "https://docs.example/guide", domain: "docs.example", title: "가이드" });

  assert.equal(h.events.length, 1);
  assert.equal(h.events[0].row.domain, "docs.example");
});

test("state 커서로 재시작 후 중복 방지 및 동일 시각 다른 visit_id 허용", async () => {
  const p = await load();
  const h = makeHost({}, { cursor: { Default: 500 }, cursor_ids: { Default: ["2"] } });
  p.start(h.ctx);

  h.send({ time: "2026-12-21T09:00:00Z", visit_id: 1, visit_time_us: 400, url: "https://a.com/", domain: "a.com", title: "old", profile: "Default" });
  h.send({ time: "2026-12-21T09:00:00Z", visit_id: 2, visit_time_us: 500, url: "https://a.com/", domain: "a.com", title: "same", profile: "Default" });
  h.send({ time: "2026-12-21T09:00:00Z", visit_id: 22, visit_time_us: 500, url: "https://tie.com/", domain: "tie.com", title: "tie", profile: "Default" });
  h.send({ time: "2026-12-21T09:01:00Z", visit_id: 3, visit_time_us: 600, url: "https://b.com/", domain: "b.com", title: "new", profile: "Default" });

  assert.equal(h.events.length, 2);
  assert.equal(h.events[0].row.domain, "tie.com");
  assert.equal(h.events[1].row.domain, "b.com");
  assert.equal(h.store.cursor.Default, 500);
  p.stop(h.ctx);
  assert.equal(h.store.cursor.Default, 600);
});
