// Track A2 plugin bugfix tests. 실행: node --test tools/plugin-tests/android-fixes.test.mjs
import { test } from "node:test";
import assert from "node:assert/strict";

async function load(plugin) {
  const url = new URL(`../../plugins/${plugin}/main.js`, import.meta.url);
  return (await import(url.href + "?t=" + Math.random())).default;
}

function makeHost({ settings = {}, now = "2026-12-21T12:00:00Z", read = () => [] } = {}) {
  const spans = new Map();
  const puts = [];
  const state = new Map();
  const timers = [];
  const handlers = new Map();
  let curSettings = JSON.stringify(settings);
  let curNow = new Date(now);
  let readFn = read;
  let seq = 0;

  const ctx = {
    on(src, fn) { handlers.set(src, fn); },
    every(interval, fn) { timers.push({ interval, fn }); },
    read(src, args) { return readFn(src, args); },
    span: {
      open(o, row) { const id = `${o}#${seq++}`; spans.set(id, { output: o, ...row }); return id; },
      update(id, patch) { Object.assign(spans.get(id), patch); },
      close(id, end) { spans.get(id).end = end; },
      put(o, row) { puts.push({ output: o, ...row }); },
    },
    state: {
      get(k) { return state.has(k) ? JSON.parse(state.get(k)) : undefined; },
      set(k, v) { state.set(k, JSON.stringify(v === undefined ? null : v)); },
    },
    now: () => new Date(curNow.getTime()),
  };
  Object.defineProperty(ctx, "settings", { get: () => JSON.parse(curSettings) });

  return {
    ctx,
    spans,
    puts,
    timers,
    state,
    emit(src, ev) { handlers.get(src)(ev); },
    setSettings(s) { curSettings = JSON.stringify(s); },
    setNow(iso) { curNow = new Date(iso); },
    setRead(fn) { readFn = fn; },
    tick(i = 0) { timers[i].fn(); },
  };
}

test("phone-app: start에서 즉시 poll, 1초 구간 유지, 다른 앱 paused 무시, screen_off 종료", async () => {
  const p = await load("phone-app");
  const events = [
    { type: "resumed", package: "app.a", time: "2026-12-21T11:50:00.000Z" },
    { type: "paused", package: "app.other", time: "2026-12-21T11:50:00.500Z" }, // 무시되어야 함
    { type: "paused", package: "app.a", time: "2026-12-21T11:50:01.000Z" },     // 1초 정확히 유지
    { type: "resumed", package: "app.short", time: "2026-12-21T11:50:02.000Z" },
    { type: "paused", package: "app.short", time: "2026-12-21T11:50:02.500Z" }, // 0.5초는 버림
    { type: "resumed", package: "app.b", time: "2026-12-21T11:51:00.000Z" },
    { type: "screen_off", package: "system", time: "2026-12-21T11:51:05.000Z" }, // 어떤 앱이든 닫음
  ];
  const h = makeHost({ now: "2026-12-21T12:00:00.000Z", read: () => events });
  p.start(h.ctx);
  assert.equal(h.puts.length, 2);
  assert.equal(h.puts[0].package, "app.a");
  assert.equal(h.puts[0].end, "2026-12-21T11:50:01.000Z");
  assert.equal(h.puts[1].package, "app.b");
  assert.equal(h.puts[1].end, "2026-12-21T11:51:05.000Z");
  assert.equal(h.ctx.state.get("open"), null);
  assert.equal(h.timers.length, 1);
  assert.equal(h.timers[0].interval, "15m");
});

test("phone-app: 15분 틱을 넘어가는 단일 앱 세션을 open 상태로 유지한다", async () => {
  const p = await load("phone-app");
  const h = makeHost({
    now: "2026-12-21T12:00:00.000Z",
    read: () => [
      { type: "resumed", package: "app.long", time: "2026-12-21T11:50:00.000Z" },
    ],
  });
  p.start(h.ctx);
  assert.equal(h.puts.length, 0);
  assert.deepEqual(h.ctx.state.get("open"), {
    package: "app.long",
    since: "2026-12-21T11:50:00.000Z",
  });

  // 15분 뒤: 11:55~12:15 범위에는 이벤트가 없어도 open 유지
  h.setNow("2026-12-21T12:15:00.000Z");
  h.setRead(() => []);
  h.tick();
  assert.equal(h.puts.length, 0);
  assert.deepEqual(h.ctx.state.get("open"), {
    package: "app.long",
    since: "2026-12-21T11:50:00.000Z",
  });

  // 다음 틱: 12:20에 paused -> 11:50~12:20(30분) 전체 구간 생성
  h.setNow("2026-12-21T12:30:00.000Z");
  h.setRead(() => [
    { type: "paused", package: "app.long", time: "2026-12-21T12:20:00.000Z" },
  ]);
  h.tick();
  assert.equal(h.puts.length, 1);
  assert.equal(h.puts[0].package, "app.long");
  assert.equal(h.puts[0].start, "2026-12-21T11:50:00.000Z");
  assert.equal(h.puts[0].end, "2026-12-21T12:20:00.000Z");
  assert.equal(h.ctx.state.get("open"), null);
});

test("phone-app: 5분 겹침 구간에서 과거 paused가 재열린 같은 앱 open을 닫지 않는다", async () => {
  const p = await load("phone-app");
  const h = makeHost({
    now: "2026-12-21T12:00:00.000Z",
    read: () => [
      { type: "resumed", package: "app.a", time: "2026-12-21T11:50:00.000Z" },
      { type: "paused", package: "app.a", time: "2026-12-21T11:57:00.000Z" },
      { type: "resumed", package: "app.b", time: "2026-12-21T11:58:00.000Z" },
      { type: "paused", package: "app.b", time: "2026-12-21T11:58:30.000Z" },
      { type: "resumed", package: "app.a", time: "2026-12-21T11:59:00.000Z" },
    ],
  });
  p.start(h.ctx);
  assert.equal(h.puts.length, 2);
  assert.deepEqual(h.ctx.state.get("open"), {
    package: "app.a",
    since: "2026-12-21T11:59:00.000Z",
  });

  // 겹침 구간(11:55~)의 11:57 paused가 다시 읽혀도 11:59에 시작한 open을 망가뜨리지 않는다
  h.setNow("2026-12-21T12:15:00.000Z");
  h.setRead(() => [
    { type: "paused", package: "app.a", time: "2026-12-21T11:57:00.000Z" },
    { type: "resumed", package: "app.b", time: "2026-12-21T11:58:00.000Z" },
    { type: "paused", package: "app.b", time: "2026-12-21T11:58:30.000Z" },
    { type: "resumed", package: "app.a", time: "2026-12-21T11:59:00.000Z" },
    { type: "paused", package: "app.a", time: "2026-12-21T12:05:00.000Z" },
  ]);
  h.tick();
  assert.equal(h.puts.length, 3);
  assert.equal(h.puts[2].package, "app.a");
  assert.equal(h.puts[2].start, "2026-12-21T11:59:00.000Z");
  assert.equal(h.puts[2].end, "2026-12-21T12:05:00.000Z");
  assert.equal(h.ctx.state.get("open"), null);
});

test("phone-media: playing=false에서 title이 비어도 열린 구간을 닫는다", async () => {
  const p = await load("phone-media");
  const h = makeHost();
  p.start(h.ctx);
  h.emit("media", {
    package: "com.spotify.music",
    playing: true,
    title: "Song A",
    artist: "Artist",
    album: "Album",
    duration_ms: 180000,
    time: "2026-12-21T12:00:00Z",
  });
  assert.equal(h.spans.size, 1);
  const s = [...h.spans.values()][0];
  assert.equal(s.end, undefined);

  h.emit("media", {
    package: "com.spotify.music",
    playing: false,
    title: "",
    artist: "",
    album: "",
    duration_ms: 0,
    time: "2026-12-21T12:03:00Z",
  });
  assert.equal(s.end, "2026-12-21T12:03:00Z");
});

test("phone-network: cellular lost가 signal 닫기, store_bssid 동적 반영, null→real BSSID는 roam 아님", async () => {
  const p = await load("phone-network");
  const h = makeHost({ settings: { store_bssid: true } });
  p.start(h.ctx);

  // cellular connected + signal + lost
  h.emit("network", { kind: "connected", transport: "cellular", network: "100", rat: "lte", carrier: "KT", time: "2026-12-21T12:00:00Z" });
  h.emit("network", { kind: "signal", transport: "cellular", network: "100", level: 3, dbm: -90, time: "2026-12-21T12:00:05Z" });
  const sigSpan = [...h.spans.values()].find(s => s.output === "signal");
  assert.ok(sigSpan);
  assert.equal(sigSpan.end, undefined);

  h.emit("network", { kind: "lost", transport: "cellular", network: "100", time: "2026-12-21T12:01:00Z" });
  const cellSpan = [...h.spans.values()].find(s => s.output === "cellular");
  assert.equal(cellSpan.end, "2026-12-21T12:01:00Z");
  assert.equal(sigSpan.end, "2026-12-21T12:01:00Z");

  // wifi null -> real BSSID not counted as roam, real1 -> real2 counted, real2 -> null not counted
  h.emit("network", { kind: "connected", transport: "wifi", network: "200", ssid: "Home", bssid: null, time: "2026-12-21T12:02:00Z" });
  const wifiSpan = [...h.spans.values()].find(s => s.output === "wifi");
  assert.equal(wifiSpan.bssid, null);
  assert.equal(wifiSpan.roams, 0);

  h.emit("network", { kind: "changed", transport: "wifi", network: "200", ssid: "Home", bssid: "aa:bb:cc:dd:ee:01", time: "2026-12-21T12:02:10Z" });
  assert.equal(wifiSpan.bssid, "aa:bb:cc:dd:ee:01");
  assert.equal(wifiSpan.roams, 0);

  h.emit("network", { kind: "changed", transport: "wifi", network: "200", ssid: "Home", bssid: "aa:bb:cc:dd:ee:02", time: "2026-12-21T12:02:20Z" });
  assert.equal(wifiSpan.bssid, "aa:bb:cc:dd:ee:02");
  assert.equal(wifiSpan.roams, 1);

  // store_bssid 동적 변경: false로 바꾸면 이후 bssid는 null이고 roam도 늘지 않음
  h.setSettings({ store_bssid: false });
  h.emit("network", { kind: "changed", transport: "wifi", network: "200", ssid: "Home", bssid: "aa:bb:cc:dd:ee:03", time: "2026-12-21T12:02:30Z" });
  assert.equal(wifiSpan.bssid, null);
  assert.equal(wifiSpan.roams, 1);

  h.emit("network", { kind: "connected", transport: "wifi", network: "201", ssid: "Cafe", bssid: "11:22:33:44:55:66", time: "2026-12-21T12:03:00Z" });
  const cafeSpan = [...h.spans.values()].filter(s => s.output === "wifi")[1];
  assert.equal(cafeSpan.bssid, null);
});

test("phone-bluetooth: profile-only 연결 해제, store_address 동적 반영, null name 보존", async () => {
  const p = await load("phone-bluetooth");
  const h = makeHost({ settings: { store_address: true } });
  p.start(h.ctx);

  // profile-only connected with known name
  h.emit("bluetooth", { kind: "profile", state: "connected", profile: "a2dp", address: "AA:BB:CC:DD:EE:01", name: "Buds", time: "2026-12-21T12:00:00Z" });
  const dev1 = [...h.spans.values()].find(s => s.output === "connection");
  assert.equal(dev1.address, "AA:BB:CC:DD:EE:01");
  assert.equal(dev1.name, "Buds");

  // playing audio
  h.emit("bluetooth", { kind: "playing", playing: true, address: "AA:BB:CC:DD:EE:01", name: "Buds", time: "2026-12-21T12:00:10Z" });
  const aud1 = [...h.spans.values()].find(s => s.output === "audio");
  assert.equal(aud1.end, undefined);

  // later profile event with null name must NOT clobber "Buds"
  h.emit("bluetooth", { kind: "profile", state: "connected", profile: "headset", address: "AA:BB:CC:DD:EE:01", name: null, time: "2026-12-21T12:00:20Z" });
  assert.equal(dev1.name, "Buds");

  // disconnecting only one profile keeps device open
  h.emit("bluetooth", { kind: "profile", state: "disconnected", profile: "headset", address: "AA:BB:CC:DD:EE:01", time: "2026-12-21T12:00:30Z" });
  assert.equal(aud1.end, undefined);

  // disconnecting last profile closes audio immediately and schedules device close after HOLD
  h.emit("bluetooth", { kind: "profile", state: "disconnected", profile: "a2dp", address: "AA:BB:CC:DD:EE:01", time: "2026-12-21T12:01:00Z" });
  assert.equal(aud1.end, "2026-12-21T12:01:00Z");
  assert.equal(dev1.end, undefined);

  h.setNow("2026-12-21T12:02:00Z");
  h.tick();
  assert.equal(dev1.end, "2026-12-21T12:01:00Z");

  // store_address dynamically toggled to false
  h.setSettings({ store_address: false });
  h.emit("bluetooth", { kind: "acl", state: "connected", transport: "bredr", address: "11:22:33:44:55:66", name: "Watch", time: "2026-12-21T12:03:00Z" });
  const dev2 = [...h.spans.values()].filter(s => s.output === "connection")[1];
  assert.equal(dev2.address, null);
  assert.equal(dev2.name, "Watch");
});
