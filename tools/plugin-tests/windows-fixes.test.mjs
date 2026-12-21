import { test } from "node:test";
import assert from "node:assert/strict";

async function load(relPath) {
  const url = new URL(relPath, import.meta.url);
  return await import(url.href + "?t=" + Math.random());
}

test("win-media: 빈 제목 stop 이벤트로 구간 종료 & 다중 앱 동시 재생", async () => {
  const mod = (await load("../../plugins/win-media/main.js")).default;
  const spans = [];
  let handler = null;
  const ctx = {
    on(src, fn) { assert.equal(src, "media"); handler = fn; },
    span: {
      open(o, row) { spans.push({ output: o, ...row }); return spans.length - 1; },
      close(id, end) { spans[id].end = end; }
    },
    now: () => "2026-12-21T10:10:00Z"
  };

  mod.start(ctx);
  handler({ time: "2026-12-21T10:00:00Z", app: "Spotify.exe", title: "Song A", artist: "X", album: "Y", playing: true });
  handler({ time: "2026-12-21T10:01:00Z", app: "chrome.exe", title: "Video B", artist: "", album: "", playing: true });
  assert.equal(spans.length, 2);
  assert.equal(spans[0].end, undefined);
  assert.equal(spans[1].end, undefined);

  // 제목이 빈 문자열인 중지 이벤트여도 해당 앱 구간만 닫힘
  handler({ time: "2026-12-21T10:03:00Z", app: "Spotify.exe", title: "", artist: "", album: "", playing: false });
  assert.equal(spans[0].end, "2026-12-21T10:03:00Z");
  assert.equal(spans[1].end, undefined);

  // stop(ctx)에서 남은 모든 앱 구간 닫힘
  mod.stop(ctx);
  assert.equal(spans[1].end, "2026-12-21T10:10:00Z");
});

test("win-window: event:power 권한 있을 때 lock으로 닫힘, 없으면 무시", async () => {
  const mod1 = (await load("../../plugins/win-window/main.js")).default;
  const spans1 = [];
  const handlers1 = {};
  const ctx1 = {
    privacy: { mask_title_apps: [] },
    has: cap => cap === "event:power",
    on(src, fn) { handlers1[src] = fn; },
    span: {
      open(o, row) { spans1.push({ output: o, ...row }); return spans1.length - 1; },
      close(id, end) { spans1[id].end = end; }
    },
    now: () => "2026-12-21T10:30:00Z"
  };

  mod1.start(ctx1);
  assert.equal(typeof handlers1.power, "function");
  handlers1.window({ time: "2026-12-21T10:00:00Z", app: "Code.exe", title: "a.js", pid: 100 });
  handlers1.power({ time: "2026-12-21T10:05:00Z", kind: "lock" });
  assert.equal(spans1[0].end, "2026-12-21T10:05:00Z");

  // event:power 미허용 시 구독하지 않음
  const mod2 = (await load("../../plugins/win-window/main.js")).default;
  const handlers2 = {};
  const ctx2 = {
    privacy: { mask_title_apps: [] },
    has: () => false,
    on(src, fn) { handlers2[src] = fn; },
    span: { open: () => 0, close() {} },
    now: () => "2026-12-21T10:30:00Z"
  };
  mod2.start(ctx2);
  assert.equal(handlers2.power, undefined);
});

test("win-phone-link: null RTT 무시, 짝수 개수 중앙값, stop 시 RSSI flush", async () => {
  const mod = (await load("../../plugins/win-phone-link/main.js")).default;
  const spans = [];
  const events = [];
  let handler = null;
  const ctx = {
    settings: { rssi_every: 10 },
    on(src, fn) { assert.equal(src, "phone_link"); handler = fn; },
    every() {},
    span: {
      open(o, row) { spans.push({ output: o, ...row }); return spans.length - 1; },
      update(id, patch) { Object.assign(spans[id], patch); },
      close(id, end) { spans[id].end = end; }
    },
    event: { emit(o, row) { assert.equal(o, "rssi"); events.push(row); } },
    now: () => "2026-12-21T10:10:00Z"
  };

  mod.start(ctx);
  handler({ time: "2026-12-21T10:00:00Z", kind: "link", state: "connected" });
  handler({ time: "2026-12-21T10:00:05Z", kind: "clock", offset_ms: 100, rtt_ms: 50 });
  handler({ time: "2026-12-21T10:00:10Z", kind: "clock", offset_ms: 999, rtt_ms: null });
  handler({ time: "2026-12-21T10:00:15Z", kind: "clock", offset_ms: 888, rtt_ms: NaN });
  assert.equal(spans[0].clock_offset_ms, 100);
  assert.equal(spans[0].rtt_ms, 50);

  // 짝수 개 RSSI [-80, -70, -60, -50] -> 중앙값 (-70 + -60) / 2 = -65
  for (const rssi of [-50, -80, -60, -70]) {
    handler({ time: "2026-12-21T10:00:20Z", kind: "rssi", rssi });
  }
  mod.stop(ctx);
  assert.equal(events.length, 1);
  assert.equal(events[0].rssi_median, -65);
  assert.equal(events[0].samples, 4);
  assert.equal(spans[0].end, "2026-12-21T10:10:00Z");
});

test("win-naver-cafe: error/login_needed 시 커서 미전진, 성공 시 1회 배치 저장", async () => {
  const mod = await load("../../plugins/win-naver-cafe/main.js");
  const makeHost = (bodyHandler) => {
    const events = [];
    const state = {};
    const setCalls = [];
    const ctx = {
      settings: { cafes: ["https://cafe.naver.com/f-e/cafes/123/menus/10"], interval_min: 30, fetch_body: true },
      every() {},
      has: () => false,
      secrets: { get: () => null },
      state: {
        get: k => state[k],
        set: (k, v) => { state[k] = v; setCalls.push([k, v]); }
      },
      event: { emit(o, row) { events.push(row); } },
      log() {},
      http(url, _opts, cb) {
        if (/ArticleList/.test(url)) {
          const list = [1, 2, 3].map(id => ({
            articleId: id, menuId: 10, subject: "s" + id, writerNickname: "w",
            writeDateTimestamp: 1700000000000 + id, openArticle: true
          }));
          queueMicrotask(() => cb({ status: 200, ok: true, text: JSON.stringify({ message: { result: { articleList: list } } }) }));
          return;
        }
        const id = Number(url.match(/articles\/(\d+)/)[1]);
        queueMicrotask(() => cb(bodyHandler(id)));
      }
    };
    return { ctx, events, state, setCalls };
  };

  // 모두 성공: state.set은 pollBoard 끝에 1회만 호출
  const hOk = makeHost(id => ({ status: 200, ok: true, text: JSON.stringify({ result: { article: { contentHtml: `<p>${id}</p>` } } }) }));
  await new Promise(res => mod.poll(hOk.ctx, res));
  assert.equal(hOk.setCalls.length, 1);
  assert.deepEqual(hOk.setCalls[0], ["last:123:10", 3]);

  // 2번 글이 error, 3번 글이 ok -> 커서는 1에서 멈춤
  const hErr = makeHost(id => id === 2
    ? { status: 500, ok: false, text: "err" }
    : { status: 200, ok: true, text: JSON.stringify({ result: { article: { contentHtml: `<p>${id}</p>` } } }) });
  await new Promise(res => mod.poll(hErr.ctx, res));
  assert.equal(hErr.setCalls.length, 1);
  assert.deepEqual(hErr.setCalls[0], ["last:123:10", 1]);

  // 1번 글부터 login_needed -> 커서 저장 안 함
  const hLogin = makeHost(() => ({ status: 401, ok: false, text: JSON.stringify({ errorCode: "0004" }) }));
  await new Promise(res => mod.poll(hLogin.ctx, res));
  assert.equal(hLogin.setCalls.length, 0);
  assert.equal(hLogin.state["last:123:10"], undefined);
});

test("win-edge-history / claude-session / vscode: 변경 없으면 ctx.state.set 미호출", async () => {
  // win-edge-history: 매 이벤트가 아니라 flush 시에만 1회 기록, dirty=false면 미호출
  {
    const mod = (await load("../../plugins/win-edge-history/main.js")).default;
    let handler = null, tick = null, setCalls = 0;
    const store = {};
    const ctx = {
      settings: {},
      on(_s, fn) { handler = fn; },
      every(_i, fn) { tick = fn; },
      event: { emit() {} },
      state: { get: k => store[k], set: (k, v) => { setCalls++; store[k] = v; } }
    };
    mod.start(ctx);
    tick();
    assert.equal(setCalls, 0);
    handler({ time: "2026-12-21T09:00:00Z", visit_id: 1, visit_time_us: 100, url: "https://a.com/", domain: "a.com", title: "a", profile: "Default" });
    handler({ time: "2026-12-21T09:00:01Z", visit_id: 2, visit_time_us: 200, url: "https://b.com/", domain: "b.com", title: "b", profile: "Default" });
    assert.equal(setCalls, 0);
    tick();
    assert.equal(setCalls, 2); // cursor + cursor_ids
    tick();
    assert.equal(setCalls, 2);
    mod.stop(ctx);
    assert.equal(setCalls, 2);
  }

  // claude-session: 변화 없는 idle scan에서 state.set 미호출
  {
    const mod = (await load("../../plugins/claude-session/main.js")).default;
    let tick = null, setCalls = 0;
    const store = { files: { "/p/s.jsonl": { next: 100, turns: 1 } } };
    const ctx = {
      settings: { root: "/r" },
      every(_i, fn) { tick = fn; },
      state: { get: k => store[k], set: () => { setCalls++; } },
      file: {
        list: (p) => p === "/r" ? [{ dir: true, path: "/p" }] : [{ path: "/p/s.jsonl", size: 100 }],
        read: () => { throw new Error("should not read"); }
      },
      span: { put() {} },
      log() {}
    };
    mod.start(ctx);
    assert.equal(setCalls, 0);
    tick();
    assert.equal(setCalls, 0);
  }

  // vscode: 변화 없는 idle scan에서 state.set/put 미호출
  {
    const mod = (await load("../../plugins/vscode/main.js")).default;
    let tick = null, setCalls = 0, putCalls = 0;
    const store = {
      scan: {
        next: 50,
        cur: { start: "2026-12-21T10:00:00Z", end: "2026-12-21T10:01:00Z", project: "p", file: "f.ts", language: "ts" }
      }
    };
    const ctx = {
      every(_i, fn) { tick = fn; },
      now: () => "2026-12-21T10:01:30Z",
      state: { get: k => store[k], set: () => { setCalls++; } },
      file: { stat: () => ({ size: 50 }), read: () => { throw new Error("should not read"); } },
      span: { put: () => { putCalls++; } },
      log() {}
    };
    mod.start(ctx);
    assert.equal(setCalls, 0);
    assert.equal(putCalls, 0);
    tick();
    assert.equal(setCalls, 0);
    assert.equal(putCalls, 0);
  }
});
