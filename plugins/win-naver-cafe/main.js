// 네이버 카페 새 글 수집기(2026-11-24). 카페 웹이 쓰는 apis.naver.com/cafe-web JSON을 주기적으로 읽는다.
// 설정 cafes: "주소 [게시판ID,…]" 줄 목록. 카페·게시판마다 마지막으로 본 글 번호를 state에 두고 그보다 큰 글만 낸다.
// 본문: 공개 글은 로그인 없이, 회원 전용 글은 비밀값 nid_aut·nid_ses(네이버 로그인 쿠키)가 있어야 읽힌다.
const API = "https://apis.naver.com/cafe-web";
const HEADERS = {
  "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Safari/537.36",
  "Referer": "https://cafe.naver.com/",
  "Origin": "https://cafe.naver.com",
  "Accept": "application/json"
};
const PER_PAGE = 50;

let busySince = 0;

/** "https://cafe.naver.com/chungkanggame 62,112" → { name, id, menus } */
export function parseLine(line) {
  const parts = String(line || "").trim().split(/\s+/);
  if (!parts[0]) return null;
  const head = parts[0];
  let id = null, name = null;
  const menus = [];
  let m = head.match(/\/cafes\/(\d+)/) || head.match(/[?&](?:search\.)?clubid=(\d+)/i);
  if (m) id = Number(m[1]);
  m = head.match(/\/menus\/(\d+)/) || head.match(/[?&](?:search\.)?menuid=(\d+)/i);
  if (m) menus.push(Number(m[1]));
  if (id == null) {
    m = head.match(/cafe\.naver\.com\/([A-Za-z0-9_-]+)/);
    name = m ? m[1] : (/^[A-Za-z0-9_-]+$/.test(head) ? head : null);
    if (name && /^\d+$/.test(name)) { id = Number(name); name = null; }
    if (name === "f-e" || name === "ca-fe") name = null;
  }
  if (id == null && !name) return null;
  for (const p of parts.slice(1))
    for (const x of p.split(","))
      if (/^\d+$/.test(x.trim())) menus.push(Number(x.trim()));
  return { name, id, menus: [...new Set(menus)] };
}

/** 카페 에디터 HTML → 읽을 수 있는 텍스트 */
export function htmlToText(html) {
  let s = String(html || "");
  s = s.replace(/<(script|style)[\s\S]*?<\/\1>/gi, "");
  s = s.replace(/<br\s*\/?>/gi, "\n").replace(/<\/(p|div|li|h[1-6]|tr|blockquote)>/gi, "\n");
  s = s.replace(/<img[^>]*>/gi, "[이미지]");
  s = s.replace(/<[^>]+>/g, "");
  s = s.replace(/&nbsp;/g, " ").replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&quot;/g, "\"").replace(/&#39;|&apos;/g, "'")
    .replace(/&#(\d+);/g, (_, n) => String.fromCharCode(Number(n)))
    .replace(/&#x([0-9a-f]+);/gi, (_, n) => String.fromCharCode(parseInt(n, 16)))
    .replace(/&amp;/g, "&");
  s = s.replace(/[ \t​]+\n/g, "\n").replace(/\n[ \t​]+/g, "\n").replace(/\n{3,}/g, "\n\n");
  return s.trim();
}

function parseJson(text) { try { return JSON.parse(text); } catch (e) { return null; } }

function cookieHeader(ctx) {
  if (!ctx.secrets || !ctx.has("secret:nid_aut") || !ctx.has("secret:nid_ses")) return null;
  const aut = ctx.secrets.get("nid_aut"), ses = ctx.secrets.get("nid_ses");
  return aut && ses ? `NID_AUT=${aut}; NID_SES=${ses}` : null;
}

function get(ctx, url, cb) {
  const headers = { ...HEADERS };
  const cookie = cookieHeader(ctx);
  if (cookie) headers.Cookie = cookie;
  ctx.http(url, { headers }, res => cb(res, parseJson(res.text), !!cookie));
}

/** 비동기 작업을 하나씩 차례로 */
function series(items, step, done) {
  let i = 0;
  const next = () => { if (i >= items.length) return done(); const it = items[i++]; step(it, next); };
  next();
}

function resolveCafe(ctx, c, cb) {
  if (c.id != null) return cb({ id: c.id, url: null, name: null });
  const cached = ctx.state.get("cafe:" + c.name);
  if (cached && cached.id) return cb({ id: Number(cached.id), url: cached.url ?? null, name: cached.name ?? null });
  get(ctx, `${API}/cafe2/CafeGateInfo.json?cluburl=${encodeURIComponent(c.name)}`, (res, j) => {
    const v = j && j.message && j.message.result && j.message.result.cafeInfoView;
    if (!v || !v.cafeId) { ctx.log("warn", `카페를 못 찾음: ${c.name} (HTTP ${res.status}${res.error ? " " + res.error : ""})`); return cb(null); }
    const info = { id: v.cafeId, url: v.cafeUrl || c.name, name: v.cafeName || null };
    ctx.state.set("cafe:" + c.name, info);
    cb({ id: info.id, url: info.url, name: info.name });
  });
}

function fetchBody(ctx, cafeId, articleId, cb) {
  get(ctx, `${API}/cafe-articleapi/v2.1/cafes/${cafeId}/articles/${articleId}?useCafeId=true`, (res, j, withCookie) => {
    const r = j && (j.result || j);
    const art = r && r.article;
    if (art && typeof art.contentHtml === "string") return cb(htmlToText(art.contentHtml), "ok");
    const code = r && r.errorCode;
    if (code === "0004" || res.status === 401 || res.status === 403) return cb(null, withCookie ? "no_access" : "login_needed");
    ctx.log("warn", `본문 실패 ${cafeId}/${articleId}: HTTP ${res.status} ${code || res.error || ""}`);
    cb(null, "error");
  });
}

function emitArticle(ctx, info, a, body, status) {
  const time = new Date(Number(a.writeDateTimestamp) || Date.now()).toISOString();
  ctx.event.emit("article", {
    time,
    cafe_id: info.id, cafe_url: info.url || null, cafe_name: info.name || null,
    menu_id: a.menuId ?? null, menu_name: a.menuName ?? null,
    article_id: a.articleId, subject: a.subject ?? null, writer: a.writerNickname ?? null,
    url: `https://cafe.naver.com/f-e/cafes/${info.id}/articles/${a.articleId}`,
    body, body_status: status, open: a.openArticle ?? null,
    read_count: a.readCount ?? null, comment_count: a.commentCount ?? null, like_count: a.likeItCount ?? null
  }, { key: `${info.id}:${a.articleId}` });
}

function pollBoard(ctx, info, menuId, done) {
  const stateKey = `last:${info.id}:${menuId ?? "all"}`;
  const last = Number(ctx.state.get(stateKey) || 0);
  const url = `${API}/cafe2/ArticleListV2dot1.json?search.clubid=${info.id}` + (menuId != null ? `&search.menuid=${menuId}` : "") +
    `&search.queryType=lastArticle&search.page=1&search.perPage=${PER_PAGE}`;
  get(ctx, url, (res, j) => {
    const r = j && j.message && j.message.result;
    if (!r || !Array.isArray(r.articleList)) { ctx.log("warn", `글 목록 실패 ${info.id}/${menuId ?? "all"}: HTTP ${res.status} ${res.error || ""}`); return done(); }
    if (!info.name && r.cafeName) info.name = r.cafeName;
    const fresh = r.articleList.filter(a => a && a.articleId > last && !a.blindArticle).sort((x, y) => x.articleId - y.articleId);
    const withBody = ctx.settings.fetch_body !== false;
    let maxOkId = last;
    let blocked = false;
    const record = (a, body, status) => {
      emitArticle(ctx, info, a, body, status);
      if (status === "login_needed" || status === "error") {
        blocked = true;
      } else if (!blocked && a.articleId > maxOkId) {
        maxOkId = a.articleId;
      }
    };
    const finishBoard = () => {
      if (maxOkId > last) ctx.state.set(stateKey, maxOkId);
      if (fresh.length) ctx.log(`${info.name || info.id} ${menuId ?? "전체"}: 새 글 ${fresh.length}개`);
      done();
    };
    if (!withBody) {
      for (const a of fresh) record(a, null, "skipped");
      finishBoard();
      return;
    }
    series(fresh, (a, next) => {
      fetchBody(ctx, info.id, a.articleId, (body, status) => {
        record(a, body, status);
        next();
      });
    }, finishBoard);
  });
}

export function poll(ctx, done = () => {}) {
  const now = Date.now();
  if (busySince && now - busySince < 10 * 60 * 1000) return done();
  busySince = now;
  const lines = (ctx.settings.cafes || []).map(parseLine).filter(Boolean);
  series(lines, (c, next) => resolveCafe(ctx, c, info => {
    if (!info) return next();
    const boards = c.menus.length ? c.menus : [null];
    series(boards, (m, nextBoard) => pollBoard(ctx, info, m, nextBoard), next);
  }), () => { busySince = 0; done(); });
}

export default {
  start(ctx) {
    busySince = 0;
    const min = Math.max(5, Number(ctx.settings.interval_min) || 30);
    ctx.every(`${min}m`, () => poll(ctx));
    poll(ctx);
  },
  stop(ctx) { busySince = 0; }
};
