/*
 * Today · Foxy 输入法单文件 JS 插件 1.0.7 · C 可配置缓存版
 * 作者：行之 https://github.com/qiuminal
 * 更新于2026-12-12 02:11 (+08:00)
 * 工具栏命令：js.today；只需 network.request，不读取或修改编辑器。
 * 今日热点：01  新闻标题；往年今日：2008  历史事件。
 * Moon 首页两栏共用 GET https://api.ankio.net/myrl?type=json。
 * 缓存时间可设 0～12 整数小时，默认 3；填 0 则不缓存。
 * 接口依据：用户手机上的 book.koplugin/online/{base,myrl}.lua
 * 公开参考（只复用接口协议，自行实现 JS，不移植 Lua 控件）：
 * https://github.com/AnkioTomas/moon/blob/1d78614d0114285420fbf02b9ba3dbcc13ec3846/book.koplugin/online/myrl.lua
 * 需要支持 scroll / scrollable 的新版 Foxy；颜色由输入法主题控制。
 */
(() => {
  "use strict";

  const HOST = "api.ankio.net";
  const ENDPOINT = `https://${HOST}/myrl?type=json`;
  const MAX_BODY = 256 * 1024;
  const MAX_ITEMS = 8;
  const MAX_SCAN = 256;
  const MAX_TITLE = 280;
  const BAD_RESPONSE = "日报接口返回了无法识别的数据，请稍后重试。";
  const ENTITIES = {
    amp: "&", lt: "<", gt: ">", quot: '"', apos: "'", nbsp: " ",
    ensp: " ", emsp: " ", thinsp: " ", middot: "·", ndash: "–", mdash: "—",
    hellip: "…", ldquo: "“", rdquo: "”", lsquo: "‘", rsquo: "’"
  };
  let session = null;

  const record = value => value !== null && typeof value === "object" && !Array.isArray(value);
  const own = (obj, key) => Object.prototype.hasOwnProperty.call(obj, key);
  const text = (value, size = 14, bold = false, muted = false) => ({type: "text", text: value, size, bold, muted});
  const button = (id, label, style = "outlined", weight) => ({type: "button", id, label, style, ...(weight ? {weight} : {})});
  const pad = n => String(n).padStart(2, "0");

  function today(timestamp) {
    const date = timestamp === undefined ? new Date() : new Date(timestamp);
    return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`;
  }

  function dateLabel(value) {
    if (typeof value !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return "";
    const [year, month, day] = value.split("-").map(Number);
    const leap = year % 4 === 0 && (year % 100 !== 0 || year % 400 === 0);
    const days = [31, leap ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];
    return year >= 1 && month >= 1 && month <= 12 && day >= 1 && day <= days[month - 1] ? value : "";
  }

  function decode(value) {
    return value.replace(/&(#(?:x[\da-f]{1,6}|\d{1,7})|[a-z][a-z0-9]{1,15});/gi, (match, key) => {
      const name = key.toLowerCase();
      if (name[0] !== "#") return own(ENTITIES, name) ? ENTITIES[name] : match;
      const hex = name[1] === "x";
      const cp = parseInt(name.slice(hex ? 2 : 1), hex ? 16 : 10);
      return cp > 0 && cp <= 0x10ffff && (cp < 0xd800 || cp > 0xdfff) ? String.fromCodePoint(cp) : "";
    });
  }

  // Bounded, native plain text only. No HTML rendering, remote scripts or subrequests.
  function clean(value) {
    if (typeof value !== "string") return "";
    return decode(value.slice(0, 8192))
      .replace(/<!--[\s\S]*?(?:-->|$)/g, "")
      .replace(/<(script|style|noscript|template)\b[^>]*>[\s\S]*?(?:<\/\1\s*>|$)/gi, "")
      .replace(/<\/?[a-z][^<>]*>/gi, " ")
      .replace(/[\u0000-\u001f\u007f-\u009f\u200b-\u200f\u202a-\u202e\u2066-\u2069\ufeff]/g, " ")
      .replace(/[\ud800-\udfff]/gu, "") // Remove lone surrogates; paired Unicode survives /u.
      .replace(/\s+/g, " ").trim();
  }

  function clipped(value) {
    const points = [...value];
    return points.length > MAX_TITLE ? points.slice(0, MAX_TITLE - 1).join("") + "…" : value;
  }

  function yearLabel(value) {
    if (typeof value === "number" && Number.isInteger(value)) value = String(value);
    const year = clean(value);
    return /^(?:公元前\s*)?\d{1,4}年?$/.test(year) ? year.replace(/年$/, "") : "";
  }

  function parsePage(payload, field) {
    const rows = payload[field];
    if (!Array.isArray(rows)) return {status: "error", note: BAD_RESPONSE};
    const entries = [];
    let shortened = false, skipped = 0;
    for (const row of rows.slice(0, MAX_SCAN)) {
      const title = clean(field === "news" ? row : record(row) ? row.title : null);
      const year = field === "history" && record(row) ? yearLabel(row.year) : "";
      if (!title || (field === "history" && !year)) { skipped++; continue; }
      if (entries.length >= MAX_ITEMS) { shortened = true; break; }
      const value = clipped(title);
      if (value !== title || (typeof (field === "news" ? row : row.title) === "string" &&
          (field === "news" ? row : row.title).length > 8192)) shortened = true;
      entries.push({title: value, year});
    }
    if (rows.length > MAX_SCAN) shortened = true;
    // A genuinely empty array is a cacheable empty result; wholly invalid rows are an error.
    if (rows.length && !entries.length) return {status: "error", note: BAD_RESPONSE};
    return {status: "ok", entries, shortened, skipped};
  }

  function failure(note) {
    return {pages: {news: {status: "error", note}, history: {status: "error", note}}, sourceDate: ""};
  }

  async function fetchDaily() {
    let raw;
    try {
      raw = await foxy.http.request({url: ENDPOINT, method: "GET", headers: {Accept: "application/json"}});
    } catch (_) {
      return failure("无法获取日报，请检查网络、Today 的联网权限及 api.ankio.net 域名授权后重试。");
    }
    try {
      // Foxy returns a JSON string envelope, whose body is a second JSON string.
      if (typeof raw !== "string" || raw.length > MAX_BODY * 2 + 8192) return failure(BAD_RESPONSE);
      const reply = JSON.parse(raw);
      if (!record(reply) || typeof reply.ok !== "boolean" || !Number.isInteger(reply.status) ||
          reply.status < 100 || reply.status > 599 ||
          reply.ok !== (reply.status >= 200 && reply.status < 300)) return failure(BAD_RESPONSE);
      if (!reply.ok) {
        if (reply.status === 429) return failure("日报接口暂时限制访问频率（HTTP 429），请稍后再试。");
        if (reply.status >= 300 && reply.status < 400) {
          return failure(`日报接口返回跳转（HTTP ${reply.status}），插件未继续访问。请稍后重试。`);
        }
        return failure(`日报请求失败（HTTP ${reply.status}），请稍后重试。`);
      }
      if (typeof reply.body !== "string") return failure(BAD_RESPONSE);
      if (reply.body.length > MAX_BODY) return failure("日报数据过大，为避免卡顿已停止解析。");
      const root = JSON.parse(reply.body);
      if (!record(root)) return failure(BAD_RESPONSE);
      if (own(root, "code") && root.code !== 200 && root.code !== "200") {
        return failure("日报服务暂时不可用，请稍后重试。");
      }
      // Online.decode in Moon supports both {code:200,data:{...}} and a bare daily object.
      const payload = own(root, "data") ? root.data : root;
      if (!record(payload)) return failure(BAD_RESPONSE);
      return {pages: {news: parsePage(payload, "news"), history: parsePage(payload, "history")},
        sourceDate: record(payload.date) ? dateLabel(payload.date.ymd) : ""};
    } catch (_) {
      return failure(BAD_RESPONSE);
    }
  }

  function contentNodes(state) {
    const page = state.pages[state.active];
    const children = [];
    const sourceDate = state.dates[state.active];
    if (sourceDate && sourceDate !== state.today) {
      children.push(text(`数据日期：${sourceDate}（与本次打开日期不同）`, 12, false, true));
    }
    if (!page || page.status === "error") {
      children.push(text(page ? page.note : "正在获取日报…"));
      if (page) children.push({type: "row", align: "end", children: [button("retry", "重试")]});
      return children;
    }
    if (!page.entries.length) {
      children.push(text(state.active === "news" ? "暂无今日热点。" : "暂无往年今日事件。"));
    } else {
      // The Moon endpoint caps both arrays at eight rows. A muted marker and a
      // normal-weight title stay visually distinct without creating nested cards.
      for (let i = 0; i < page.entries.length; i++) {
        const entry = page.entries[i];
        const mark = state.active === "news" ? pad(i + 1) : entry.year;
        children.push({type: "row", gap: 8, align: "center", children: [
          text(mark, 13, false, true),
          {...text(entry.title), weight: 1}
        ]});
      }
    }
    if (page.shortened) children.push(text(`篇幅较长，最多显示前 ${MAX_ITEMS} 条；过长标题已截短。`, 12, false, true));
    if (page.skipped) children.push(text("部分条目字段无效，已略过。", 12, false, true));
    return children;
  }

  function viewSpec(state) {
    return {maxWidth: 380, maxHeight: 420, scrollable: false,
      layout: {type: "column", gap: 8, children: [
        {type: "row", gap: 6, align: "center", children: [
          {type: "column", weight: 1, children: [text((state.salutation ? state.salutation + "，" : "") + "今天是" + state.today, 16, true)]},
          button("close", "关闭")
        ]},
        // Reserve 140 dp for the title, two-tab action row, gaps and host insets.
        {type: "scroll", gap: 8, maxHeight: 280, children: contentNodes(state)},
        {type: "row", gap: 8, align: "center", children: [
          button("news", "今日热点", state.active === "news" ? "filled" : "outlined", 1),
          button("history", "往年今日", state.active === "history" ? "filled" : "outlined", 1)
        ]}
      ]}};
  }

  // Settings are declared ordinary strings; each value is limited to 4096 characters.
  // Three 3800-unit chunks suffice for two bounded eight-row lists, including astral text.
  const CACHE_KEYS = ["dailyChunk0", "dailyChunk1", "dailyChunk2"];
  const HOUR_MS = 60 * 60 * 1000;
  function salutation(settings) {
    return typeof settings.salutation === "string" ? [...clean(settings.salutation)].slice(0, 5).join("") : "";
  }
  function cacheHours(settings) {
    const value = settings.cacheHours;
    if (typeof value !== "string" || !/^\d{1,16}$/.test(value.trim())) return 3;
    const hours = Number(value.trim());
    return Number.isInteger(hours) && hours >= 0 && hours <= 12 ? hours : 3;
  }
  let cacheWrites = Promise.resolve();
  function checksum(value) {
    let hash = 2166136261;
    for (let i = 0; i < value.length; i++) hash = Math.imul(hash ^ value.charCodeAt(i), 16777619);
    return (hash >>> 0).toString(16);
  }
  function restoreDaily(state, settings) {
    // Calendar day wins over TTL. A 12-hour cache never grants yesterday a grace period.
    if (state.cacheHours === 0) return;
    try {
      const manifestText = settings.dailyManifest;
      if (typeof manifestText !== "string" || manifestText.length > 512) return;
      const manifest = JSON.parse(manifestText);
      if (!record(manifest) || manifest.v !== 2 || manifest.day !== state.today) return;
      if (!Number.isSafeInteger(manifest.fetchedAt) || manifest.fetchedAt <= 0 ||
          today(manifest.fetchedAt) !== state.today) return;
      const age = Date.now() - manifest.fetchedAt;
      if (age < 0 || age >= state.cacheHours * HOUR_MS ||
          !Number.isInteger(manifest.count) || manifest.count < 1 || manifest.count > 3) return;
      let raw = "";
      for (let i = 0; i < manifest.count; i++) {
        const chunk = settings[CACHE_KEYS[i]];
        if (typeof chunk !== "string" || chunk.length > 3800) return;
        raw += chunk;
      }
      if (checksum(raw) !== manifest.checksum) return;
      const saved = JSON.parse(raw);
      if (!record(saved) || saved.day !== state.today || saved.sourceDate !== state.today ||
          saved.fetchedAt !== manifest.fetchedAt || !record(saved.pages)) return;
      const pages = {};
      for (const field of ["news", "history"]) {
        const page = saved.pages[field];
        if (!record(page) || page.status !== "ok" || !Array.isArray(page.entries) ||
            !page.entries.length || page.entries.length > MAX_ITEMS ||
            typeof page.shortened !== "boolean" || !Number.isInteger(page.skipped) || page.skipped < 0) return;
        const entries = [];
        for (const entry of page.entries) {
          if (!record(entry) || typeof entry.title !== "string" || !entry.title.trim() ||
              [...entry.title].length > MAX_TITLE || typeof entry.year !== "string" ||
              (field === "history" ? yearLabel(entry.year) !== entry.year : entry.year !== "")) return;
          // Re-sanitize settings content rather than trusting user-editable storage.
          const title = clipped(clean(entry.title));
          if (!title) return;
          entries.push({title, year: entry.year});
        }
        pages[field] = {status: "ok", entries, shortened: page.shortened, skipped: page.skipped};
      }
      state.pages = pages;
      state.dates = {news: state.today, history: state.today};
      state.times = {news: saved.fetchedAt, history: saved.fetchedAt};
    } catch (_) { /* Missing, old or corrupt cache is a miss, never a permanent error. */ }
  }
  function persistDaily(state) {
    const work = cacheWrites.then(async () => {
      if (state.cacheHours === 0 || !foxy.settings || typeof foxy.settings.set !== "function" ||
          session !== state || today() !== state.today ||
          !["news", "history"].every(field => state.pages[field] && state.pages[field].status === "ok" &&
            state.pages[field].entries.length && state.dates[field] === state.today)) return;
      // A partial retry must not renew the age of the older successful page.
      const fetchedAt = Math.min(state.times.news, state.times.history);
      const age = Date.now() - fetchedAt;
      if (!Number.isSafeInteger(fetchedAt) || fetchedAt <= 0 || today(fetchedAt) !== state.today ||
          age < 0 || age >= state.cacheHours * HOUR_MS) return;
      const raw = JSON.stringify({day: state.today, sourceDate: state.today, fetchedAt, pages: state.pages});
      if (raw.length > 11400) return;
      const count = Math.ceil(raw.length / 3800);
      // Commit the manifest last. A partial write cannot be restored as a complete cache.
      for (let i = 0; i < count; i++) {
        if (session !== state || today() !== state.today) return;
        await foxy.settings.set(CACHE_KEYS[i], raw.slice(i * 3800, (i + 1) * 3800));
      }
      if (session !== state || today() !== state.today) return;
      await foxy.settings.set("dailyManifest", JSON.stringify({v: 2, day: state.today, fetchedAt, count, checksum: checksum(raw)}));
    });
    // Storage failure must not prevent news from being displayed or require a second click.
    cacheWrites = work.catch(() => {});
    return cacheWrites;
  }

  async function ensureLoaded(state) {
    if (state.pending) return state.pending;
    if (state.pages.news && state.pages.history) return;
    state.pending = (async () => {
      const result = await fetchDaily();
      const receivedAt = Date.now();
      if (session !== state) return;
      for (const field of ["news", "history"]) {
        if (!state.pages[field] || state.pages[field].status === "error") {
          state.pages[field] = result.pages[field];
          state.dates[field] = result.sourceDate;
          state.times[field] = receivedAt;
        }
      }
      // Display results before waiting for disk writes, while this handler is alive.
      if (session === state && state.today === today() && state.cacheHours > 0) {
        try { await foxy.ui.dialog.update(viewSpec(state)); } catch (_) { /* Final return is the fallback. */ }
        await persistDaily(state);
      }
    })();
    try { await state.pending; }
    finally { state.pending = null; }
  }

  foxy.plugin.register({id: "today-foxy", name: "Today", version: "1.0.7", hosts: [HOST], features: [],
    configure(ui) {
      ui.text("salutation", "您的称谓", "", {
        description: "例如：亲爱的小主。最多 5 个字，超出只取前 5 个；留空则不显示。"
      });
      ui.number("cacheHours", "缓存时间（小时）", "3", {
        description: "保存拉取结果，在设定时间内不再向服务器请求新内容。填 0 则不缓存；非 0～12 的值按 3 处理。"
      });
      // Storage fields must stay declared for foxy.settings.set, but never appear to users:
      // cacheHours can only hold 0..12, so this condition is unreachable.
      for (const key of [...CACHE_KEYS, "dailyManifest"]) {
        ui.text(key, key, "", {visibleWhen: {key: "cacheHours", value: "hidden"}});
      }
    }
  });
  foxy.app.register({
    id: "today", label: "Today", permissions: ["network.request"],
    onOpen: async function onOpen(context) {
      const event = context.event;
      const currentDay = today();
      // Invalidate yesterday's in-memory session before even considering persistent TTL.
      const rollover = session && session.today !== currentDay && ["news", "history", "retry"].includes(event);
      if (event === "open" || rollover) {
        const settings = context.settings || {};
        session = {today: currentDay, active: "news", pages: {news: null, history: null},
          dates: {news: "", history: ""}, times: {news: 0, history: 0}, pending: null,
          cacheHours: cacheHours(settings), salutation: salutation(settings)};
        restoreDaily(session, settings);
      } else if (event === "close" || !session || !["news", "history", "retry"].includes(event)) {
        session = null;
        return {close: true};
      }
      const state = session;
      if (event === "news" || event === "history") state.active = event;
      if (event === "retry" && !state.pending && state.pages[state.active] &&
          state.pages[state.active].status === "error") {
        for (const field of ["news", "history"]) {
          if (state.pages[field] && state.pages[field].status === "error") state.pages[field] = null;
        }
      }
      // update is an awaited native host call; show may only build a return value.
      // Keep this onOpen alive until HTTP completes. Never detach a UI refresh.
      // The public spec does not promise that update can create a cold-start dialog.
      if (!state.pages[state.active]) {
        try { await foxy.ui.dialog.update(viewSpec(state)); }
        catch (_) { /* Unsupported initial update: the final return still renders results. */ }
      }
      if (session !== state) return session ? foxy.ui.dialog.show(viewSpec(session)) : {close: true};
      if (state.today !== today()) return onOpen({...context, event: state.active});
      await ensureLoaded(state);
      if (session !== state) return session ? foxy.ui.dialog.show(viewSpec(session)) : {close: true};
      // If midnight passed during HTTP/UI work, acquire the new day's data before returning.
      if (state.today !== today()) return onOpen({...context, event: state.active});
      return foxy.ui.dialog.show(viewSpec(state));
    }
  });
})();
