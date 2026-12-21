// phone-network 플러그인 시험(wifi_ap 로밍 분할, captive_portal/dns, wifi_scan, cell_tower, hotspot)
import { test } from "node:test";
import assert from "node:assert/strict";

async function load() {
  const url = new URL("../../plugins/phone-network/main.js", import.meta.url);
  return (await import(url.href + "?t=" + Math.random())).default;
}

function host(settings = {}) {
  const spans = {}; const byOut = {}; const events = {}; const handlers = {}; const timers = [];
  let seq = 1; let nowIso = "2026-12-21T00:00:00Z";
  const ctx = {
    settings: { store_bssid: true, wifi_ap_hold_s: 60, wifi_scan_enabled: true, wifi_scan_top_n: 2, cell_tower_enabled: true, hotspot_enabled: true, ...settings },
    on(src, fn) { handlers[src] = fn; },
    every(_d, fn) { timers.push(fn); },
    span: {
      open(out, row) { const id = `${out}-${seq++}`; const r = { id, out, ...row }; spans[id] = r; (byOut[out] ??= []).push(r); return id; },
      update(id, p) { Object.assign(spans[id], p); },
      close(id, end) { spans[id].end = end; }
    },
    event: { emit(out, row) { (events[out] ??= []).push(row); } },
    now: () => nowIso
  };
  return { ctx, byOut, events, send: ev => handlers.network(ev), tick: iso => { nowIso = iso; timers.forEach(fn => fn()); } };
}

test("wifi는 SSID 세션 유지 + wifi_ap는 60초 히스테리시스 분할 + captive_portal/dns 저장", async () => {
  const p = await load(), h = host();
  p.start(h.ctx);
  h.send({
    time: "2026-12-21T00:00:00Z", kind: "connected", transport: "wifi", network: "100",
    ssid: "chungkang", bssid: "AA:BB:CC:00:00:01", frequency_mhz: 5180, captive_portal: false,
    link: { dns: ["8.8.8.8"], private_dns: "dns.google", mtu: 1500 }
  });
  assert.equal(h.byOut.wifi.length, 1);
  assert.equal(h.byOut.wifi[0].captive_portal, false);
  assert.deepEqual(h.byOut.wifi[0].dns, ["8.8.8.8"]);
  assert.equal(h.byOut.wifi[0].private_dns, "dns.google");
  assert.equal(h.byOut.wifi[0].mtu, 1500);
  assert.equal(h.byOut.wifi_ap.length, 1);
  assert.equal(h.byOut.wifi_ap[0].bssid, "aa:bb:cc:00:00:01");

  // 20초 뒤 BSSID 변경: 아직 분할 안 됨
  h.send({ time: "2026-12-21T00:00:20Z", kind: "changed", transport: "wifi", network: "100", ssid: "chungkang", bssid: "AA:BB:CC:00:00:02", frequency_mhz: 5200 });
  h.tick("2026-12-21T00:00:50Z");
  assert.equal(h.byOut.wifi_ap.length, 1);
  assert.equal(h.byOut.wifi[0].roams, 1);

  // 60초 경과: wifi_ap 분할됨, wifi 세션은 그대로 1개
  h.tick("2026-12-21T00:01:25Z");
  assert.equal(h.byOut.wifi.length, 1);
  assert.equal(h.byOut.wifi_ap.length, 2);
  assert.equal(h.byOut.wifi_ap[0].end, "2026-12-21T00:00:20Z");
  assert.equal(h.byOut.wifi_ap[1].bssid, "aa:bb:cc:00:00:02");

  // lost 시 wifi + wifi_ap 둘 다 닫힘
  h.send({ time: "2026-12-21T00:05:00Z", kind: "lost", transport: "wifi", network: "100" });
  assert.equal(h.byOut.wifi[0].end, "2026-12-21T00:05:00Z");
  assert.equal(h.byOut.wifi_ap[1].end, "2026-12-21T00:05:00Z");
});

test("wifi_scan은 상위 N개만, 변화가 있을 때만 저장", async () => {
  const p = await load(), h = host({ wifi_scan_top_n: 2 });
  p.start(h.ctx);
  const aps = [
    { bssid: "00:00:00:00:00:01", ssid: "A", rssi: -80 },
    { bssid: "00:00:00:00:00:02", ssid: "B", rssi: -45 },
    { bssid: "00:00:00:00:00:03", ssid: "C", rssi: -60 },
  ];
  h.send({ time: "2026-12-21T00:00:00Z", kind: "wifi_scan", aps });
  h.send({ time: "2026-12-21T00:10:00Z", kind: "wifi_scan", aps }); // 중복
  assert.equal(h.events.wifi_scan.length, 1);
  assert.deepEqual(h.events.wifi_scan[0].aps.map(a => a.ssid), ["B", "C"]);
  h.send({ time: "2026-12-21T00:20:00Z", kind: "wifi_scan", aps: [{ bssid: "00:00:00:00:00:04", ssid: "D", rssi: -50 }] });
  assert.equal(h.events.wifi_scan.length, 2);
});

test("cell_tower 변화 감지 및 hotspot 구간 open/close", async () => {
  const p = await load(), h = host();
  p.start(h.ctx);
  h.send({ time: "2026-12-21T00:00:00Z", kind: "cell_tower", cells: [{ type: "lte", mcc: "450", mnc: "08", tac: 1, ci: 100 }] });
  h.send({ time: "2026-12-21T00:05:00Z", kind: "cell_tower", cells: [{ type: "lte", mcc: "450", mnc: "08", tac: 1, ci: 100 }] });
  assert.equal(h.events.cell_tower.length, 1);
  h.send({ time: "2026-12-21T00:10:00Z", kind: "hotspot", enabled: true, iface: "ap0" });
  h.send({ time: "2026-12-21T00:40:00Z", kind: "hotspot", enabled: false, iface: "ap0" });
  assert.equal(h.byOut.hotspot.length, 1);
  assert.equal(h.byOut.hotspot[0].end, "2026-12-21T00:40:00Z");
});
