// win-naver-cafe 플러그인 시험(2026-11-24). 실행: node --test tools/plugin-tests/win-naver-cafe.test.mjs
// 실제 네이버에 묻는 시험은 NAVER_LIVE=1 일 때만(로그인 없이 공개 글만).
import { test } from "node:test";
import assert from "node:assert/strict";

async function load() {
  const url = new URL("../../plugins/win-naver-cafe/main.js", import.meta.url);
  return await import(url.href + "?t=" + Math.random());
}

/** routes: [정규식, (url, opts) => 응답 객체 | {status, text}] */
function host({ settings = {}, routes = [], secrets = null, live = false } = {}) {
  const events = [], state = {}, calls = [], logs = [];
  const pending = [];
  const ctx = {
    settings: { cafes: ["https://cafe.naver.com/chungkanggame"], interval_min: 30, fetch_body: true, ...settings },
    every() {},
    has: cap => cap === "timer" || cap === "http:apis.naver.com" || (!!secrets && cap.startsWith("secret:")),
    secrets: { get: k => secrets?.[k] ?? null },
    state: { get: k => state[k], set: (k, v) => { state[k] = v; } },
    event: { emit(o, row, opts) { assert.equal(o, "article"); events.push({ ...row, key: opts?.key }); } },
    log: (...a) => logs.push(a.join(" ")),
    http(url, opts, cb) {
      calls.push({ url, opts });
      if (live) {
        pending.push(fetch(url, { headers: opts.headers }).then(async r => cb({ status: r.status, ok: r.ok, text: await r.text() }),
          e => cb({ status: 0, ok: false, text: "", error: String(e) })));
        return;
      }
      const r = routes.find(([re]) => re.test(url));
      const body = r ? r[1](url, opts) : { status: 404, text: "" };
      const res = "status" in body ? { ok: body.status < 400, ...body } : { status: 200, ok: true, text: JSON.stringify(body) };
      queueMicrotask(() => cb(res));   // 실제 호스트처럼 비동기
    }
  };
  return { ctx, events, state, calls, logs };
}

const runPoll = (mod, ctx) => new Promise(res => mod.poll(ctx, res));

const gate = [/CafeGateInfo/, () => ({ message: { result: { cafeInfoView: { cafeId: 22694512, cafeUrl: "chungkanggame", cafeName: "청강 게임" } } } })];
const art = (id, o = {}) => ({ articleId: id, menuId: 62, menuName: "스쿨_알림", subject: "글" + id, writerNickname: "교수", writeDateTimestamp: 1795482057473 + id, openArticle: true, readCount: 1, commentCount: 0, likeItCount: 0, ...o });
const list = arts => [/ArticleListV2dot1/, () => ({ message: { result: { cafeName: "청강문화산업대학교 게임콘텐츠스쿨", articleList: arts } } })];

test("parseLine: 여러 주소 모양", async () => {
  const { parseLine } = await load();
  assert.deepEqual(parseLine("https://cafe.naver.com/chungkanggame"), { name: "chungkanggame", id: null, menus: [] });
  assert.deepEqual(parseLine("https://cafe.naver.com/chungkanggame 62,112"), { name: "chungkanggame", id: null, menus: [62, 112] });
  assert.deepEqual(parseLine("https://cafe.naver.com/f-e/cafes/22694512/menus/62"), { name: null, id: 22694512, menus: [62] });
  assert.deepEqual(parseLine("https://cafe.naver.com/ArticleList.nhn?search.clubid=22694512&search.menuid=7"), { name: null, id: 22694512, menus: [7] });
  assert.deepEqual(parseLine("chungkanggame 5"), { name: "chungkanggame", id: null, menus: [5] });
  assert.equal(parseLine(""), null);
  assert.equal(parseLine("https://cafe.naver.com/f-e/"), null);
});

test("htmlToText: 줄바꿈·엔티티·이미지", async () => {
  const { htmlToText } = await load();
  assert.equal(htmlToText("<p>안녕&nbsp;하세요</p><p>A &amp; B&#33;</p><img src=x><script>x()</script>"), "안녕 하세요\nA & B!\n[이미지]");
});

test("새 글만, 오래된 것부터, 본문 붙여서", async () => {
  const mod = await load();
  const h = host({ routes: [gate, list([art(3), art(2), art(1, { blindArticle: true })]),
    [/articles\/(\d+)/, url => ({ result: { article: { contentHtml: `<p>본문 ${url.match(/articles\/(\d+)/)[1]}</p>` } } })]] });
  h.state["last:22694512:all"] = 1;
  await runPoll(mod, h.ctx);
  assert.deepEqual(h.events.map(e => e.article_id), [2, 3]);
  assert.equal(h.events[0].body, "본문 2");
  assert.equal(h.events[0].body_status, "ok");
  assert.equal(h.events[0].cafe_name, "청강 게임");
  assert.equal(h.events[0].key, "22694512:2");
  assert.equal(h.events[0].url, "https://cafe.naver.com/f-e/cafes/22694512/articles/2");
  assert.equal(h.events[0].time, new Date(1795482057473 + 2).toISOString());
  assert.equal(h.state["last:22694512:all"], 3);
  assert.equal(h.state["cafe:chungkanggame"].id, 22694512);
  // 다시 돌면 아무것도 안 낸다
  h.events.length = 0;
  await runPoll(mod, h.ctx);
  assert.equal(h.events.length, 0);
});

test("게시판을 고르면 게시판마다 따로 묻고 따로 기억", async () => {
  const mod = await load();
  const h = host({ settings: { cafes: ["https://cafe.naver.com/f-e/cafes/22694512/menus/62 112"], fetch_body: false },
    routes: [list([art(10)])] });
  await runPoll(mod, h.ctx);
  const lists = h.calls.filter(c => /ArticleList/.test(c.url)).map(c => c.url.match(/menuid=(\d+)/)?.[1]);
  assert.deepEqual(lists, ["62", "112"]);
  assert.equal(h.calls.some(c => /CafeGateInfo/.test(c.url)), false);
  assert.equal(h.events.length, 2);
  assert.equal(h.events[0].body_status, "skipped");
  assert.equal(h.state["last:22694512:62"], 10);
  assert.equal(h.state["last:22694512:112"], 10);
});

test("회원 전용 글: 쿠키 없으면 login_needed, 있으면 쿠키를 보낸다", async () => {
  const mod = await load();
  const denied = [/articles\//, () => ({ status: 401, text: JSON.stringify({ errorCode: "0004", reason: "멤버 공개" }) })];
  const h = host({ routes: [gate, list([art(5, { openArticle: false })]), denied] });
  await runPoll(mod, h.ctx);
  assert.equal(h.events[0].body_status, "login_needed");
  assert.equal(h.events[0].body, null);
  assert.equal(h.calls[0].opts.headers.Cookie, undefined);

  const h2 = host({ secrets: { nid_aut: "A", nid_ses: "S" }, routes: [gate, list([art(5)]), denied] });
  await runPoll(mod, h2.ctx);
  assert.equal(h2.events[0].body_status, "no_access");
  assert.equal(h2.calls[0].opts.headers.Cookie, "NID_AUT=A; NID_SES=S");
});

test("카페를 못 찾거나 목록이 깨져도 멈추지 않는다", async () => {
  const mod = await load();
  const h = host({ settings: { cafes: ["nosuchcafe", "https://cafe.naver.com/f-e/cafes/1"] },
    routes: [[/CafeGateInfo/, () => ({ message: { result: {} } })], [/ArticleList/, () => ({ status: 500, text: "oops" })]] });
  await runPoll(mod, h.ctx);
  assert.equal(h.events.length, 0);
  assert.equal(h.logs.length, 2);
});

test("실제 청강 카페(NAVER_LIVE=1)", { skip: process.env.NAVER_LIVE !== "1" }, async () => {
  const mod = await load();
  const h = host({ live: true, settings: { cafes: ["https://cafe.naver.com/chungkanggame 62"] } });
  await runPoll(mod, h.ctx);
  assert.ok(h.events.length > 0, h.logs.join("\n"));
  const ok = h.events.filter(e => e.body_status === "ok");
  assert.ok(ok.length > 0 && ok[0].body.length > 0);
  console.log(`${h.events.length}개, 본문 ok ${ok.length}, 상태 ${[...new Set(h.events.map(e => e.body_status))]}, 예: ${ok.at(-1).subject} / ${ok.at(-1).body.slice(0, 80).replace(/\n/g, " ")}`);
});
