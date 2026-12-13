/*
 * 汉典 · Foxy 输入法单文件 JS 插件 1.1.0
 * 作者：行之 https://github.com/qiuminal
 * 更新于2026-12-11 21:05 (+08:00)
 * 导入后在工具栏添加「汉典」，命令 js.zdic_lookup。
 * 点按钮查询选中的字词；无选区时手动输入。只读，不改原文。
 * 仅 GET https://zdic.net/hans/<编码字词>；不加载网页脚本、广告或资源。
 * 单字只取基本解释，词语只取词语解释；正文下滑，标题可拖动窗口。
 * 需要支持 scroll / scrollable 的新版 Foxy；按钮颜色由宿主主题控制。
 */
(() => {
  "use strict";
  const HOST = "zdic.net";
  const MAX_QUERY = 64;
  const MAX_HTML = 512 * 1024;
  const MAX_DEFS = 80;
  const BAD_RESPONSE = "汉典返回了无法识别的数据，请稍后重试。";
  const ENTITIES = {amp: "&", lt: "<", gt: ">", quot: '"', apos: "'", nbsp: " ",
    ensp: " ", emsp: " ", thinsp: " ", middot: "·", mdash: "—", ndash: "–",
    hellip: "…", ldquo: "“", rdquo: "”", lsquo: "‘", rsquo: "’", times: "×"};
  let lastQuery = "";

  function checkedQuery(value) {
    const word = typeof value === "string" ? value.trim() : "";
    if (!word) return {word: ""};
    if (word === "." || word === ".." || word.length > MAX_QUERY * 2 ||
        [...word].length > MAX_QUERY ||
        /[\u0000-\u001f\u007f-\u009f\u2028-\u202e\u2066-\u2069\ud800-\udfff]/u.test(word)) {
      return {word: "", note: `请输入不超过 ${MAX_QUERY} 个字符的单行字词，不要输入网址。`};
    }
    return {word};
  }

  function requestUrl(word) {
    return `https://${HOST}/hans/` + encodeURIComponent(word).replace(/[!'()*]/g,
      c => "%" + c.charCodeAt(0).toString(16).toUpperCase());
  }

  function decode(text) {
    return text.replace(/&(#(?:x[\da-f]{1,6}|\d{1,7})|[a-z][a-z0-9]{1,15});/gi, (match, key) => {
      const name = key.toLowerCase();
      if (name[0] !== "#") return Object.prototype.hasOwnProperty.call(ENTITIES, name) ? ENTITIES[name] : match;
      const hex = name[1] === "x", cp = parseInt(name.slice(hex ? 2 : 1), hex ? 16 : 10);
      return cp > 0 && cp <= 0x10ffff && (cp < 0xd800 || cp > 0xdfff) ? String.fromCodePoint(cp) : "";
    });
  }

  function attrs(tag) {
    const out = Object.create(null);
    const re = /([a-z_:][\w:.-]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))/gi;
    let m;
    while ((m = re.exec(tag))) out[m[1].toLowerCase()] = decode(m[2] === undefined ? (m[3] === undefined ? m[4] : m[3]) : m[2]);
    return out;
  }
  const hasClass = (node, name) => (" " + (node.attrs.class || "").replace(/\s+/g, " ") + " ").includes(" " + name + " ");

  // Only the selected, explicitly labelled section is parsed. No whole-page text fallback.
  function sectionHtml(html, id, label) {
    const re = /<\/?section\b(?:[^"'<>]|"[^"]*"|'[^']*')*>/gi;
    let match, start = -1, depth = 0;
    while ((match = re.exec(html))) {
      const closing = /^<\//.test(match[0]);
      if (start < 0) {
        if (closing) continue;
        const a = attrs(match[0]);
        if (a.id === id && a["data-section"] === label) { start = re.lastIndex; depth = 1; }
      } else {
        depth += closing ? -1 : 1;
        if (!depth) return html.slice(start, match.index);
      }
    }
    return "";
  }

  function ignored(tag, a) {
    if (/^(script|style|iframe|object|embed|svg|button|ins|noscript|template|form|nav|aside|audio|video)$/.test(tag)) return true;
    const markers = (a.class || "") + " " + (a.id || "");
    return /(?:^|[\s_-])(?:ad|ads|advert|advertisement|adsbygoogle|sponsor|sponsored|feedback|copyright)(?:$|[\s_-])/i.test(markers) ||
      Object.keys(a).some(k => /^data-ad-/.test(k)) ||
      /\bdisplay\s*:\s*none\b|\bvisibility\s*:\s*hidden\b/i.test(a.style || "") ||
      a["aria-hidden"] === "true";
  }

  // Small bounded HTML tokenizer; no DOM, eval, remote JS, or network subresources.
  function tree(html) {
    const root = {attrs: {}, children: []};
    const stack = [{tag: "", node: root, skip: false}];
    const re = /<\/?([a-z][\w:-]*)\b(?:[^"'<>]|"[^"]*"|'[^']*')*>/gi;
    let m, pos = 0, count = 0;
    function appendText(end) {
      const top = stack[stack.length - 1];
      if (!top.skip && end > pos) top.node.children.push(html.slice(pos, end));
    }
    while ((m = re.exec(html))) {
      if (++count > 12000) throw new Error("html-limit");
      appendText(m.index);
      const tag = m[1].toLowerCase(), closing = /^<\//.test(m[0]);
      pos = re.lastIndex;
      if (closing) {
        for (let i = stack.length - 1; i > 0; i--) {
          if (stack[i].tag === tag) { stack.length = i; break; }
        }
        continue;
      }
      const a = attrs(m[0]), top = stack[stack.length - 1];
      const skip = top.skip || ignored(tag, a);
      const node = {tag, attrs: a, children: []};
      if (!skip) top.node.children.push(node);
      if (!/^(area|base|br|col|embed|hr|img|input|link|meta|param|source|track|wbr)$/.test(tag) && !/\/\s*>$/.test(m[0])) {
        if (stack.length >= 64) throw new Error("html-depth");
        stack.push({tag, node, skip});
      }
    }
    appendText(html.length);
    return root;
  }

  function plain(node) {
    if (typeof node === "string") return decode(node);
    if (node.tag === "br") return "\n";
    return node.children.map(plain).join("");
  }
  function clean(node) {
    return plain(node).replace(/\r\n?|[\u2028\u2029]/g, "\n")
      .replace(/[\u0000-\u0008\u000b-\u001f\u007f-\u009f\u200b-\u200f\u202a-\u202e\u2066-\u2069\ufeff]/g, "")
      .split("\n").map(line => line.replace(/\s+/g, " ").trim()).filter(Boolean).join("\n");
  }
  function clip(text, limit) {
    const chars = [...text];
    return chars.length > limit ? chars.slice(0, limit - 1).join("") + "…" : text;
  }
  function walk(node, fn) {
    if (typeof node === "string") return;
    if (fn(node) === false) return;
    for (const child of node.children) walk(child, fn);
  }

  function parseEntry(body, word) {
    const single = [...word].length === 1;
    const label = single ? "基本解释" : "词语解释";
    // Raw-text elements can contain fake tags. Remove them before seeking any section.
    const safe = body.replace(/<!--[\s\S]*?(?:-->|$)/g, "")
      .replace(/<(script|style|noscript|template)\b[^>]*>[\s\S]*?(?:<\/\1\s*>|$)/gi, "");
    const section = sectionHtml(safe, single ? "jbjs" : "xxjs", label);
    if (!section) return null;
    const root = tree(section), blocks = [];
    let py = "", total = 0, truncated = false;
    walk(root, node => {
      if (hasClass(node, single ? "jbjs-reading__py" : "xxjs-reading__py")) {
        py = clip(clean(node), 100);
        return false;
      }
      if (hasClass(node, single ? "jbjs-item__def" : "xxjs-item__def")) {
        const value = clean(node);
        if (value) {
          if (blocks.length >= MAX_DEFS || total >= 24000) { truncated = true; return false; }
          const text = clip(value, 650);
          if (text !== value) truncated = true;
          blocks.push({py, text}); total += text.length;
        }
        return false;
      }
    });
    if (!blocks.length) return null;
    return {word, label, blocks, truncated};
  }

  async function lookup(word) {
    let raw;
    try {
      raw = await foxy.http.request({url: requestUrl(word), method: "GET", headers: {Accept: "text/html"}});
    } catch (_) {
      return {note: "无法连接汉典，请检查网络和插件联网授权后重试。"};
    }
    try {
      const reply = JSON.parse(raw);
      if (!reply || typeof reply.ok !== "boolean" || !Number.isInteger(reply.status) ||
          reply.ok !== (reply.status >= 200 && reply.status < 300)) return {note: BAD_RESPONSE};
      if (!reply.ok) {
        if (reply.status === 404) return {note: "汉典没有收录这个字词，请检查写法或换词查询。"};
        if (reply.status === 429) return {note: "汉典暂时限制查询频率，请稍后重试。"};
        if (reply.status === 403) return {note: "汉典暂时拒绝访问（HTTP 403），请稍后重试或检查网络环境。"};
        if (reply.status >= 300 && reply.status < 400) return {note: "汉典返回了跳转，插件没有继续访问（HTTP " + reply.status + "）。请稍后重试。"};
        return {note: `汉典请求失败（HTTP ${reply.status}），请稍后重试。`};
      }
      if (typeof reply.body !== "string") return {note: BAD_RESPONSE};
      if (reply.body.length > MAX_HTML) return {note: "汉典页面过大，为避免卡顿已停止解析。"};
      const entry = parseEntry(reply.body, word);
      return entry ? {entry} : {note: "未找到可显示的基础释义：可能未收录、该栏目为空，或页面结构已变化/访问受限。可换词查询或稍后重试。"};
    } catch (_) { return {note: BAD_RESPONSE}; }
  }

  const text = (value, size = 14, bold = false, muted = false) => ({type: "text", text: value, size, bold, muted});
  const button = (id, label, style = "outlined") => ({type: "button", id, label, style});
  const row = children => ({type: "row", gap: 8, align: "end", children});

  // Keep the title and actions outside the explicit scroll node, matching the
  // working Baidu query layout while preserving HanDian's no-hint-text design.
  function queryView(word, note) {
    return foxy.ui.dialog.show({maxWidth: 380, maxHeight: 420, scrollable: false,
      layout: {type: "column", gap: 8, children: [
        text("汉典", 16, true),
        {type: "scroll", gap: 6, maxHeight: 280, children: [
          {type: "input", id: "query", label: "字词", labelPlacement: "top", height: 44,
            value: word, placeholder: "例如：行、一望无际"},
          text(note || "查询字词会发送给汉典；仅显示基础释义，不改原文。", 12, false, !note)
        ]},
        {type: "row", gap: 8, align: "end", children: [
          button("close", "关闭"), button("search", "查询", "filled")
        ]}
      ]}});
  }

  function resultView(result) {
    const definitions = [];
    let py = null;
    result.blocks.forEach((item, index) => {
      if (item.py && item.py !== py) definitions.push(text(item.py, 13, true));
      py = item.py;
      // One node per complete sense; numbering replaces the old page numbers.
      definitions.push(text(`${index + 1}. ${item.text}`));
    });
    if (result.truncated) definitions.push(text("篇幅较长，部分释义已截短。", 12, false, true));
    // 1.0.2 的排布：标题与 关闭/换词 同一行，正文紧随其后。曾照搬百度 1.1.0
    // 的「标题列 + 按钮行 + 正文」三段式：按钮掉到标题下面，标题与释义之间
    // 白出一整行。滚动区高度必须小于对话框高度，否则二者相加超出窗口，
    // 宿主会把留白摊到各行之间（规范里明确提醒的坑）。
    return foxy.ui.dialog.show({maxWidth: 380, maxHeight: 420, scrollable: false,
      layout: {type: "column", gap: 8, children: [
        {type: "row", gap: 6, align: "center", children: [
          {type: "column", gap: 2, weight: 1, children: [
            text("汉典 · " + result.word, 16, true),
            text(result.label, 12, false, true)
          ]},
          button("close", "关闭"), button("change", "换词", "filled")
        ]},
        {type: "scroll", gap: 8, maxHeight: 340, children: definitions}
      ]}});
  }

  async function search(word) {
    lastQuery = word;
    const found = await lookup(word);
    return found.entry ? resultView(found.entry) : queryView(word, found.note);
  }

  foxy.plugin.register({
    id: "zdic-foxy", name: "汉典", version: "1.1.7", hosts: [HOST], features: [],
    configure(ui) {
      ui.switch("autoLookup", "打开时自动查询选区", true, {
        description: "点工具栏的「汉典」后，将选中的字词发送给 zdic.net；关闭后先预填，点击查询才联网。"
      });
    }
  });
  foxy.app.register({
    id: "zdic_lookup", label: "汉典", permissions: ["editor.read_selection", "network.request"],
    async onOpen(context) {
      if (context.event === "open") {
        lastQuery = "";
        let selected;
        try { selected = await foxy.editor.getSelection(); }
        catch (_) { return queryView("", "无法读取选区，请手动输入字词。"); }
        const checked = checkedQuery(selected);
        return checked.word && (context.settings || {}).autoLookup !== "false"
          ? search(checked.word) : queryView(checked.word, checked.note);
      }
      if (context.event === "search") {
        const checked = checkedQuery((context.values || {}).query);
        return checked.word ? search(checked.word) : queryView("", checked.note || "请先输入要查的字词。");
      }
      // 换词后清空词条，方便直接输入新词，不保留上一条。
      if (context.event === "change") { lastQuery = ""; return queryView(""); }
      lastQuery = "";
      return {close: true};
    }
  });
})();
