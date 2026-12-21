// 네트워크 수집기(안드로이드). network 소스가 주는 이벤트를 망별 구간으로 나눈다. 원본(raw) 이벤트 테이블은 두지 않는다.
//   wifi       와이파이 SSID 하나에 붙어 있던 동안(captive_portal·dns·private_dns·mtu 포함). 같은 SSID 안 AP 이동은 roams만 올림
//   wifi_ap    연결된 개별 AP(BSSID) 체류 구간(wifi_ap_hold_s 히스테리시스). 기존 wifi·signal 계약을 깨지 않고 AP별 체류를 보존
//   wifi_scan  주변 Wi-Fi AP 스캔 상위 N개(BSSID 집합이 바뀔 때만 저장)
//   cell_tower 기지국 셀 ID(변화 시에만 저장)
//   hotspot    핫스팟(테더링) 켜짐 구간
//   cellular   모바일 네트워크 연결
//   default    실제 인터넷 경로
//   signal     신호 단계(0~4) 구간
const HOLD = 60e3;
const wifi = {};      // network → { id, ssid, bssid, roams }
const wifiAp = {};    // network → { id, conn, ssid, bssid, freq, band, pending: { bssid, freq, band, since } }
const cell = {};      // network → { id, rat, pending: { rat, since, row } }
const signal = {};    // transport → { id, level, min, max, conn, pending: { level, since, min, max } }
const hotspots = {};  // iface → { id }
let route = null;     // { id, key }
let lastScanSig = null;
let lastCellSig = null;
const t = s => new Date(s).getTime();

const bandOf = f => !f ? null : f < 2500 ? "2.4GHz" : f < 5925 ? "5GHz" : f < 7200 ? "6GHz" : "60GHz";
const apHoldMs = ctx => {
  const s = ctx.settings && typeof ctx.settings.wifi_ap_hold_s === "number" ? ctx.settings.wifi_ap_hold_s : 60;
  return Math.max(0, s) * 1000;
};

function wifiRow(ev, keepBssid) {
  const f = ev.frequency_mhz;
  const link = ev.link && typeof ev.link === "object" ? ev.link : null;
  return {
    network: ev.network, ssid: ev.ssid, bssid: keepBssid ? ev.bssid : null, frequency_mhz: f,
    band: bandOf(f),
    standard: ev.standard, security: ev.security, link_speed_mbps: ev.link_speed_mbps,
    validated: ev.validated, metered: ev.metered, ip: ev.ip, gateway: ev.gateway,
    captive_portal: ev.captive_portal == null ? null : !!ev.captive_portal,
    dns: link && Array.isArray(link.dns) ? link.dns : null,
    private_dns: link ? (link.private_dns ?? null) : null,
    mtu: link && link.mtu != null ? link.mtu : null
  };
}
const cellRow = ev => ({ network: ev.network, carrier: ev.carrier, sim_slot: ev.sim_slot, rat: ev.rat, roaming: ev.roaming, validated: ev.validated, metered: ev.metered, ip: ev.ip,
  internet: ev.internet, purpose: ev.purpose });

function closeSignal(ctx, tr, at) { const s = signal[tr]; if (s) { ctx.span.close(s.id, at); delete signal[tr]; } }
function openSignal(ctx, tr, start, level, min, max, conn) {
  signal[tr] = { id: ctx.span.open("signal", { start, transport: tr, level, dbm_min: min, dbm_max: max, connection_id: conn }), level, min, max, conn, pending: null };
}

function closeWifiAp(ctx, net, at) {
  const a = wifiAp[net];
  if (a) { ctx.span.close(a.id, at); delete wifiAp[net]; }
}
function openWifiAp(ctx, net, conn, ssid, bssid, freq, start) {
  if (!bssid) return;
  const b = String(bssid).toLowerCase();
  const band = bandOf(freq);
  wifiAp[net] = {
    id: ctx.span.open("wifi_ap", { start, connection_id: String(conn), ssid: ssid ?? null, bssid: b, frequency_mhz: freq ?? null, band }),
    conn, ssid, bssid: b, freq: freq ?? null, band, pending: null
  };
}

function settle(ctx, now) {
  for (const tr in signal) {
    const s = signal[tr], p = s.pending;
    if (!p || now - t(p.since) < HOLD) continue;
    ctx.span.close(s.id, p.since);
    openSignal(ctx, tr, p.since, p.level, p.min, p.max, s.conn);
  }
  for (const n in cell) {
    const c = cell[n], p = c.pending;
    if (!p || now - t(p.since) < HOLD) continue;
    ctx.span.close(c.id, p.since);
    cell[n] = { id: ctx.span.open("cellular", Object.assign({ start: p.since }, p.row)), rat: p.rat, pending: null };
  }
  const apHold = apHoldMs(ctx);
  for (const n in wifiAp) {
    const a = wifiAp[n], p = a.pending;
    if (!p || now - t(p.since) < apHold) continue;
    ctx.span.close(a.id, p.since);
    openWifiAp(ctx, n, a.conn, a.ssid, p.bssid, p.freq, p.since);
  }
}

function onSignal(ctx, ev) {
  const tr = ev.transport;
  const conn = tr === "wifi" ? (wifi[ev.network] || {}).id || null : (cell[ev.network] || {}).id || null;
  if (tr === "wifi" && !conn) return;
  const d = ev.dbm == null ? null : ev.dbm;
  const s = signal[tr];
  if (!s || s.conn !== conn) {
    if (s) ctx.span.close(s.id, ev.time);
    openSignal(ctx, tr, ev.time, ev.level, d, d, conn);
    return;
  }
  const add = (o, v) => { if (v != null) { o.min = o.min == null ? v : Math.min(o.min, v); o.max = o.max == null ? v : Math.max(o.max, v); } };
  if (ev.level === s.level) {
    const before = s.min + "," + s.max;
    if (s.pending) { add(s, s.pending.min); add(s, s.pending.max); s.pending = null; }
    add(s, d);
    if (s.min + "," + s.max !== before) ctx.span.update(s.id, { dbm_min: s.min, dbm_max: s.max });
  } else if (s.pending && s.pending.level === ev.level) add(s.pending, d);
  else { s.pending = { level: ev.level, since: ev.time, min: d, max: d }; }
}

function onWifiAp(ctx, ev, connId, keepBssid) {
  if (!keepBssid || !ev.bssid) return;
  const b = String(ev.bssid).toLowerCase();
  const a = wifiAp[ev.network];
  if (!a || a.conn !== connId) {
    if (a) ctx.span.close(a.id, ev.time);
    openWifiAp(ctx, ev.network, connId, ev.ssid, b, ev.frequency_mhz, ev.time);
    return;
  }
  if (a.bssid === b) {
    a.pending = null;
    if (a.freq !== (ev.frequency_mhz ?? null)) {
      a.freq = ev.frequency_mhz ?? null;
      a.band = bandOf(a.freq);
      ctx.span.update(a.id, { frequency_mhz: a.freq, band: a.band });
    }
    return;
  }
  const hold = apHoldMs(ctx);
  if (hold <= 0) {
    ctx.span.close(a.id, ev.time);
    openWifiAp(ctx, ev.network, connId, ev.ssid, b, ev.frequency_mhz, ev.time);
    return;
  }
  if (!a.pending || a.pending.bssid !== b) a.pending = { bssid: b, freq: ev.frequency_mhz ?? null, band: bandOf(ev.frequency_mhz), since: ev.time };
  else a.pending.freq = ev.frequency_mhz ?? null;
}

function onWifi(ctx, ev, keepBssid) {
  const c = wifi[ev.network];
  if (ev.kind === "lost") {
    if (!c) return;
    ctx.span.close(c.id, ev.time); delete wifi[ev.network];
    closeWifiAp(ctx, ev.network, ev.time);
    if (signal.wifi && signal.wifi.conn === c.id) closeSignal(ctx, "wifi", ev.time);
    return;
  }
  const r = wifiRow(ev, keepBssid);
  if (c && c.ssid === ev.ssid) {
    if (c.bssid != null && r.bssid != null && c.bssid !== r.bssid) { c.roams++; c.bssid = r.bssid; }
    else if (c.bssid == null && r.bssid != null) { c.bssid = r.bssid; }
    r.roams = c.roams;
    ctx.span.update(c.id, r);
    onWifiAp(ctx, ev, c.id, keepBssid);
    return;
  }
  if (c) {
    ctx.span.close(c.id, ev.time);
    closeWifiAp(ctx, ev.network, ev.time);
    if (signal.wifi && signal.wifi.conn === c.id) closeSignal(ctx, "wifi", ev.time);
  }
  r.roams = 0; r.start = ev.time;
  const id = ctx.span.open("wifi", r);
  wifi[ev.network] = { id, ssid: ev.ssid, bssid: r.bssid, roams: 0 };
  onWifiAp(ctx, ev, id, keepBssid);
}

function onWifiScan(ctx, ev) {
  const st = ctx.settings || {};
  if (st.wifi_scan_enabled === false || !st.store_bssid && st.store_bssid === false) return;
  const topN = Math.max(1, typeof st.wifi_scan_top_n === "number" ? Math.floor(st.wifi_scan_top_n) : 15);
  const raw = Array.isArray(ev.aps) ? ev.aps : [];
  const aps = raw
    .filter(a => a && a.bssid)
    .map(a => ({ bssid: String(a.bssid).toLowerCase(), ssid: a.ssid ?? "", rssi: a.rssi ?? null, frequency_mhz: a.frequency_mhz ?? null }))
    .sort((a, b) => (b.rssi ?? -999) - (a.rssi ?? -999))
    .slice(0, topN);
  const sig = aps.map(a => a.bssid).sort().join(",");
  if (sig === lastScanSig) return;
  lastScanSig = sig;
  ctx.event.emit("wifi_scan", { time: ev.time, aps, ap_count: aps.length, source: ev.source ?? "cache" });
}

function onCellTower(ctx, ev) {
  const st = ctx.settings || {};
  if (st.cell_tower_enabled === false) return;
  const cells = Array.isArray(ev.cells) ? ev.cells : [];
  const sig = cells.map(c => `${c.type ?? ""}:${c.mcc ?? ""}:${c.mnc ?? ""}:${c.tac ?? ""}:${c.ci ?? ""}`).sort().join("|");
  if (!sig || sig === lastCellSig) return;
  lastCellSig = sig;
  ctx.event.emit("cell_tower", { time: ev.time, cells, cell_count: cells.length });
}

function onHotspot(ctx, ev) {
  const st = ctx.settings || {};
  if (st.hotspot_enabled === false) return;
  const iface = ev.iface || "ap0";
  const cur = hotspots[iface];
  if (ev.enabled) {
    if (!cur) hotspots[iface] = { id: ctx.span.open("hotspot", { start: ev.time, enabled: true, iface }) };
  } else if (cur) {
    ctx.span.close(cur.id, ev.time);
    delete hotspots[iface];
  }
}

function onCell(ctx, ev) {
  const c = cell[ev.network];
  if (ev.kind === "lost") {
    if (!c) return;
    ctx.span.close(c.id, ev.time); delete cell[ev.network];
    if (signal.cellular && signal.cellular.conn === c.id) closeSignal(ctx, "cellular", ev.time);
    return;
  }
  const r = cellRow(ev);
  if (!c) { cell[ev.network] = { id: ctx.span.open("cellular", Object.assign({ start: ev.time }, r)), rat: ev.rat, pending: null }; return; }
  if (ev.rat === c.rat || c.rat == null) { c.rat = ev.rat; c.pending = null; ctx.span.update(c.id, r); return; }
  if (!c.pending || c.pending.rat !== ev.rat) c.pending = { rat: ev.rat, since: ev.time, row: r };
  else c.pending.row = r;
}

function onDefault(ctx, ev) {
  const key = [ev.transport, ev.network, ev.label].join("|");
  if (route && route.key === key) return;
  if (route) ctx.span.close(route.id, ev.time);
  route = { id: ctx.span.open("default", { start: ev.time, transport: ev.transport, network: ev.network, label: ev.label }), key };
}

export default {
  start(ctx) {
    ctx.on("network", ev => {
      settle(ctx, t(ev.time));
      if (ev.kind === "signal") return onSignal(ctx, ev);
      if (ev.kind === "default") return onDefault(ctx, ev);
      if (ev.kind === "wifi_scan") return onWifiScan(ctx, ev);
      if (ev.kind === "cell_tower") return onCellTower(ctx, ev);
      if (ev.kind === "hotspot") return onHotspot(ctx, ev);
      const keepBssid = !(ctx.settings && ctx.settings.store_bssid === false);
      if (ev.transport === "wifi") onWifi(ctx, ev, keepBssid);
      else if (ev.transport === "cellular") onCell(ctx, ev);
    });
    ctx.every("1m", () => settle(ctx, t(ctx.now())));
  },
  stop(ctx) {
    const now = ctx.now();
    for (const n in wifi) { ctx.span.close(wifi[n].id, now); delete wifi[n]; }
    for (const n in wifiAp) closeWifiAp(ctx, n, now);
    for (const n in cell) { ctx.span.close(cell[n].id, now); delete cell[n]; }
    for (const tr in signal) closeSignal(ctx, tr, now);
    for (const i in hotspots) { ctx.span.close(hotspots[i].id, now); delete hotspots[i]; }
    if (route) { ctx.span.close(route.id, now); route = null; }
  }
};
