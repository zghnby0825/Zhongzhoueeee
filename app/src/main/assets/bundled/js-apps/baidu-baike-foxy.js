/*
 * 百度百科 · Foxy 输入法 JS 插件
 * 在 Foxy「JavaScript 插件」导入后，把 js.baidu_baike 加到键盘工具栏。
 * 作者：行之 https://github.com/qiuminal
 * 更新于2026-12-11 21:07 (+08:00)
   * 点工具栏按钮，查询当前输入框选中的短词；没有选区时可以手动输入。
 * 接口来源：Moon 的百度百科卡片客户端（只复用请求协议）。
 * https://github.com/AnkioTomas/moon/blob/1d78614d0114285420fbf02b9ba3dbcc13ec3846/book.koplugin/features/baike/client.lua
 */
(() => {
  "use strict";

  const HOST = "baike.baidu.com";
  const ENDPOINT = `https://${HOST}/api/openapi/BaikeLemmaCardApi`;
  const MAX_QUERY = 64;
  const MAX_DETAILS = 12;
  const NAME = "百度百科";
  const BAD_RESPONSE = "百度百科返回了无法识别的数据，请稍后重试。";
  const ENTITIES = {
    amp: "&", lt: "<", gt: ">", quot: '"', apos: "'", nbsp: " ", thinsp: " ",
    middot: "·", ndash: "–", mdash: "—", hellip: "…", ldquo: "“", rdquo: "”",
    lsquo: "‘", rsquo: "’", times: "×", deg: "°", plusmn: "±"
  };
  let lastQuery = "";

  function checkedQuery(value) {
    const word = typeof value === "string" ? value.trim() : "";
    if (!word) return {word: ""};
    if (word.length > MAX_QUERY * 2 || [...word].length > MAX_QUERY ||
        /[\u0000-\u001f\u007f-\u009f\u2028\u2029\ud800-\udfff]/u.test(word)) {
      return {word: "", note: `请输入不超过 ${MAX_QUERY} 个字符的单行词条。`};
    }
    return {word};
  }

  function requestUrl(word) {
    const key = encodeURIComponent(word).replace(/[!'()*]/g,
      c => "%" + c.charCodeAt(0).toString(16).toUpperCase());
    return ENDPOINT + "?scope=103&format=json&appid=379020&bk_length=600&bk_key=" + key;
  }

  function clip(text, limit) {
    if (text.length <= limit) return text;
    const chars = [...text];
    return chars.length <= limit ? text : chars.slice(0, limit - 1).join("") + "…";
  }

  function decodeEntities(text) {
    return text.replace(/&(#(?:x[\da-f]{1,6}|\d{1,7})|[a-z][a-z0-9]{1,15});/gi, (match, entity) => {
      const name = entity.toLowerCase();
      if (name[0] === "#") {
        const hex = name[1] === "x";
        const point = parseInt(name.slice(hex ? 2 : 1), hex ? 16 : 10);
        return point > 0 && point <= 0x10ffff && (point < 0xd800 || point > 0xdfff)
          ? String.fromCodePoint(point) : "";
      }
      return Object.prototype.hasOwnProperty.call(ENTITIES, name) ? ENTITIES[name] : match;
    });
  }

  // Native text nodes receive plain text only; never execute or render remote HTML.
  function plainText(value, limit, depth = 0) {
    if (Array.isArray(value)) {
      if (depth >= 2) return "";
      return clip(value.slice(0, 16).map(item => plainText(item, limit, depth + 1))
        .filter(Boolean).join("、"), limit);
    }
    if (typeof value !== "string" && typeof value !== "number") return "";
    const text = decodeEntities(String(value).slice(0, 8192))
      .replace(/<!--[^]*?-->/g, "")
      .replace(/<(script|style)\b[^>]*>[^]*?<\/\1\s*>/gi, "")
      .replace(/<sup[^>]*>\s*\d+\s*<\/sup>\s*(?=<a\b[^>]*\bname\s*=\s*["']?ref_)/gi, "")
      .replace(/<(?:br\b[^>]*|\/(?:p|div|li|tr)\s*)>/gi, "\n")
      .replace(/<\/?[a-z][^<>]*>/gi, "")
      .replace(/\r\n?|[\u2028\u2029]/g, "\n")
      .replace(/[\u0000-\u0008\u000b-\u001f\u007f-\u009f]/g, "")
      .split("\n").map(line => line.replace(/\s+/g, " ").trim())
      .filter(Boolean).join("\n");
    return clip(text, limit);
  }

  function parseCard(data) {
    const title = typeof data.title === "string" ? plainText(data.title, 100) : "";
    if (!title) return null;
    const abstract = plainText(data.abstract, 800);
    const details = [];
    if (Array.isArray(data.card)) {
      for (const item of data.card.slice(0, 80)) {
        if (!item || typeof item !== "object" || Array.isArray(item)) continue;
        const name = plainText(item.name, 48);
        const value = plainText(item.value, 220);
        if (name && value) details.push(`${name}：${value}`);
        if (details.length === MAX_DETAILS) break;
      }
    }
    if (!abstract && !details.length) return null;
    return {title, subtitle: plainText(data.desc, 120), abstract, details};
  }

  async function lookup(word) {
    let raw;
    try {
      raw = await foxy.http.request({
        url: requestUrl(word), method: "GET", headers: {Accept: "application/json"}
      });
    } catch (_) {
      return {note: "无法连接百度百科，请检查网络和插件联网授权后重试。"};
    }
    try {
      const reply = JSON.parse(raw);
      if (!reply || typeof reply.ok !== "boolean") return {note: BAD_RESPONSE};
      if (!reply.ok) {
        const status = reply.status;
        if (status === 429) return {note: "百度百科暂时限制查询频率，请稍后重试。"};
        const code = Number.isInteger(status) && status >= 300 && status < 600 ? `（HTTP ${status}）` : "";
        return {note: `百度百科请求失败${code}，请稍后重试。`};
      }
      if (typeof reply.body !== "string" || reply.body.length > 256 * 1024) return {note: BAD_RESPONSE};
      const body = JSON.parse(reply.body);
      if (!body || typeof body !== "object" || Array.isArray(body)) return {note: BAD_RESPONSE};
      const entry = parseCard(body);
      return entry ? {entry} : {note: "没有找到可显示的百科词条，请试试更常用的名称。"};
    } catch (_) {
      return {note: BAD_RESPONSE};
    }
  }

  function text(value, size = 13, bold = false, muted = false) {
    return {type: "text", text: value, size, bold, muted};
  }

  function button(id, label, style = "outlined") {
    return {type: "button", id, label, style};
  }

  // 结果页：标题与动作按钮同一行，正文紧随其后。
  // 1.1.0 曾把标题列、按钮行、scroll 排成三段式，按钮掉到标题下方，标题与
  // 正文之间白出一整行；scroll 又不限高，与对话框同高后相加超窗，留白被
  // 摊到各行之间（表现为「空白太多、按钮太靠下」）。拖动提示保留。
  function showResult(title, children, actions) {
    return foxy.ui.dialog.show({
      maxWidth: 380, maxHeight: 420, scrollable: false,
      layout: {type: "column", gap: 8, children: [
        {type: "row", gap: 6, align: "center", children: [
          {type: "column", gap: 2, weight: 1, children: [
            text(title, 16, true),
            text("拖动标题栏可移动窗口", 11, false, true)
          ]},
          ...actions
        ]},
        {type: "scroll", gap: 8, maxHeight: 340, children}
      ]}
    });
  }

  // 标题留在 scroll 外以支持拖动；scrollable:false 时，表单内容放进显式滚动区。
  // 按钮在滚动区之后，固定在右下方。
  function showQuery(word, note) {
    return foxy.ui.dialog.show({
      maxWidth: 380, maxHeight: 420, scrollable: false,
      layout: {type: "column", gap: 8, children: [
        {type: "column", gap: 2, children: [
          text(NAME, 16, true),
          text("拖动标题栏可移动窗口", 11, false, true)
        ]},
        {type: "scroll", gap: 6, maxHeight: 280, children: [
          {type: "input", id: "query", label: "词条", labelPlacement: "top", height: 44,
            value: word, placeholder: "例如：黑洞"},
          text(note || "查询的词条会发送给百度百科。", 12, false, !note)
        ]},
        {type: "row", gap: 8, align: "end", children: [
          button("close", "关闭"), button("search", "查询", "filled")
        ]}
      ]}
    });
  }

  // 换词回到输入页时清空词条，让用户直接输入新词。
  function queryView(word, note) {
    return showQuery(word, note);
  }

  function resultView(entry) {
    return showResult(`${NAME} · ${entry.title}`, [
      ...(entry.subtitle ? [text(entry.subtitle, 12, false, true)] : []),
      ...(entry.abstract ? [text(entry.abstract, 14)] : []),
      ...(entry.details.length ? [text("基本信息", 14, true), ...entry.details.map(line => text(line))] : [])
    ], [button("close", "关闭"), button("change", "换词查询", "filled")]);
  }

  async function search(word) {
    lastQuery = word;
    const {entry, note} = await lookup(word);
    return entry ? resultView(entry) : queryView(word, note);
  }

  foxy.plugin.register({
    id: "baidu-baike-foxy", name: NAME, version: "1.1.4", hosts: [HOST], features: [],
    configure(ui) {
      ui.switch("autoLookup", "打开时自动查询选区", true, {
        description: "点工具栏的「百度百科」后，将当前输入框选中的短词发送给百度百科；关闭后可先确认词条再点查询。"
      });
    }
  });

  foxy.app.register({
    id: "baidu_baike", label: NAME, permissions: ["editor.read_selection", "network.request"],
    async onOpen(context) {
      if (context.event === "open") {
        lastQuery = "";
        let selected;
        try {
          selected = await foxy.editor.getSelection();
        } catch (_) {
          return queryView("", "无法读取选区，请手动输入词条。");
        }
        const {word, note} = checkedQuery(selected);
        return word && (context.settings || {}).autoLookup !== "false"
          ? search(word) : queryView(word, note);
      }
      if (context.event === "search") {
        const {word, note} = checkedQuery((context.values || {}).query);
        return word ? search(word) : queryView("", note || "请先输入要查的词条。");
      }
      // 换词后清空词条，方便直接输入新词，不保留上一条。
      if (context.event === "change") { lastQuery = ""; return queryView(""); }
      lastQuery = "";
      return {close: true};
    }
  });
})();
