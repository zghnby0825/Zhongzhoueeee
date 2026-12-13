/*
 * 2048 · Foxy 输入法单文件 JS 插件 1.0.3
 * 作者：行之 https://github.com/qiuminal
 * 更新于：2026-12-12 18:07 (+08:00)
 * 功能/命令/权限：js.xingzhi_2048；经典 4×4 合并玩法，底部 ⇦⇧⇩⇨，左右主题填充、上下描边。逐步自动存档、收起续局、五字称谓、最高分及纪录时间，达到 2048 后可继续。完全离线，不读写编辑器，仅隐式 ui.dialog；原生方格配色与形状随 Foxy 主题。
 */
(() => {
  "use strict";

  const SAVE_KEY = "game2048Save";
  const DIRECTIONS = ["left", "up", "down", "right"];
  let session = null;
  let savedRaw = null;
  let queue = Promise.resolve();
  let generation = 0;
  let storageUncertain = false;
  let uncertaintyEpoch = 0;
  let damagedSave = false;
  let salutation = "";

  const storageAvailable = () => !!foxy.settings && typeof foxy.settings.set === "function";
  const blank = () => ({v: 1, grid: new Array(16).fill(0), score: 0, best: 0, moves: 0,
    won: false, keepPlaying: false, over: false, newRecord: false, bestAt: 0});
  const copy = s => ({...s, grid: s.grid.slice()});

  function readSalutation(value) {
    if (typeof value !== "string") return "";
    return Array.from(value.slice(0, 4096)
      .replace(/[\u0000-\u001f\u007f-\u009f\u200b-\u200f\u202a-\u202e\u2060-\u2069\ufeff]/gu, "")
      .replace(/\s+/gu, " ").trim()).slice(0, 5).join("");
  }

  // 每次生成固定两次随机调用；不通过随机重试寻找空格。
  function unitRandom() {
    const value = Math.random();
    return Number.isFinite(value) ? Math.max(0, Math.min(0.9999999999999999, value)) : 0;
  }
  function spawn(s) {
    const empty = [];
    for (let i = 0; i < 16; i++) if (s.grid[i] === 0) empty.push(i);
    if (!empty.length) return;
    const index = empty[Math.floor(unitRandom() * empty.length)];
    s.grid[index] = unitRandom() < 0.9 ? 2 : 4;
  }
  function fresh(previous) {
    const s = blank();
    if (previous) { s.best = previous.best; s.bestAt = previous.bestAt; }
    spawn(s);
    spawn(s);
    return s;
  }
  function isOver(grid) {
    for (let i = 0; i < 16; i++) {
      if (!grid[i]) return false;
      if (i % 4 < 3 && grid[i] === grid[i + 1]) return false;
      if (i < 12 && grid[i] === grid[i + 4]) return false;
    }
    return true;
  }

  // 从移动方向近端读四条线，单次合并后的结果不能在同一步再次合并。
  function indexAt(direction, line, offset) {
    if (direction === "left") return line * 4 + offset;
    if (direction === "right") return line * 4 + 3 - offset;
    if (direction === "up") return offset * 4 + line;
    return (3 - offset) * 4 + line;
  }
  function slide(s, direction) {
    const next = copy(s);
    let gained = 0, changed = false;
    for (let line = 0; line < 4; line++) {
      const input = [], output = [];
      for (let offset = 0; offset < 4; offset++) {
        const value = s.grid[indexAt(direction, line, offset)];
        if (value) input.push(value);
      }
      for (let i = 0; i < input.length; i++) {
        if (i + 1 < input.length && input[i] === input[i + 1]) {
          const value = input[i] * 2;
          if (!Number.isSafeInteger(value)) return {limit: true};
          output.push(value);
          gained += value;
          i++;
        } else output.push(input[i]);
      }
      while (output.length < 4) output.push(0);
      for (let offset = 0; offset < 4; offset++) {
        const index = indexAt(direction, line, offset);
        next.grid[index] = output[offset];
        if (s.grid[index] !== output[offset]) changed = true;
      }
    }
    if (!changed) return {changed: false};
    if (!Number.isSafeInteger(s.score + gained) || !Number.isSafeInteger(s.moves + 1)) return {limit: true};
    next.score += gained;
    next.moves++;
    if (next.score > next.best) {
      next.best = next.score;
      next.newRecord = true;
      const now = Date.now();
      next.bestAt = Number.isSafeInteger(now) && now >= 0 ? now : 0;
    }
    spawn(next);
    next.won = next.won || next.grid.some(value => value >= 2048);
    next.over = isOver(next.grid);
    return {changed: true, next};
  }

  function validTile(value) {
    if (!Number.isSafeInteger(value) || value < 0) return false;
    if (value === 0) return true;
    if (value < 2) return false;
    // 避免 Math.log2 在大整数邻近 2 的幂时舍入成整数。
    while (value > 1 && value % 2 === 0) value /= 2;
    return value === 1;
  }

  function decode(raw) {
    if (typeof raw !== "string" || !raw || raw.length > 4096) return null;
    try {
      const d = JSON.parse(raw);
      if (!d || d.v !== 1 || !Array.isArray(d.grid) || d.grid.length !== 16) return null;
      if (!d.grid.every(validTile)) return null;
      for (const key of ["score", "best", "moves", "bestAt"]) {
        if (!Number.isSafeInteger(d[key]) || d[key] < 0) return null;
      }
      for (const key of ["won", "keepPlaying", "over", "newRecord"]) {
        if (typeof d[key] !== "boolean") return null;
      }
      if (d.score % 4 || d.best % 4 || d.best < d.score || (!d.best && d.bestAt !== 0)) return null;
      if (d.grid.filter(Boolean).length < 2) return null;
      if (d.moves === 0 && (d.score !== 0 || d.grid.filter(Boolean).length !== 2 ||
        d.grid.some(value => value > 4))) return null;
      if (d.won !== d.grid.some(value => value >= 2048) || (d.keepPlaying && !d.won)) return null;
      if (d.over !== isOver(d.grid)) return null;
      if (d.newRecord && (d.score === 0 || d.score !== d.best)) return null;
      // 只取已验证字段，忽略外部附加属性，快照大小始终有界。
      return {v: 1, grid: d.grid.slice(), score: d.score, best: d.best, moves: d.moves,
        won: d.won, keepPlaying: d.keepPlaying, over: d.over, newRecord: d.newRecord, bestAt: d.bestAt};
    } catch (_) { return null; }
  }

  function statusText(s) {
    const address = salutation ? salutation + "，" : "";
    if (s.won && !s.keepPlaying) return address + "达成 2048！可继续挑战。";
    if (s.over) return address + "游戏结束，再来一局吧！";
    return "";
  }

  function show(s, note = "") {
    const board = [];
    for (let r = 0; r < 4; r++) {
      const cells = [];
      for (let c = 0; c < 4; c++) {
        const value = s.grid[r * 4 + c];
        // 规范无按钮高度/字号字段；使用三行标签尝试增加原生按钮的内容高度。
        // 所有空格与数字格使用相同行数，避免随棋局变化发生高度跳动；需真机确认。
        cells.push({type: "button", id: "c" + r + "_" + c,
          label: "\u00a0\n" + (value ? String(value) : "\u00a0") + "\n\u00a0",
          weight: 1, style: value ? "filled" : "outlined"});
      }
      board.push({type: "row", gap: 4, children: cells});
    }
    const content = [
      {type: "row", gap: 6, align: "center", children: [
        {type: "column", weight: 1, children: [{type: "text", text: "2048", size: 20, bold: true}]},
        {type: "button", id: "restart", label: "新游戏", style: "outlined"},
        {type: "button", id: "fold", label: "收起", style: "outlined"}
      ]},
      {type: "text", text: "得分 " + s.score + " · 最高 " + s.best +
        (s.newRecord ? " · " + (salutation ? salutation + "，" : "") + "新纪录！" : ""),
        size: 12, muted: true}
    ];
    const status = note || statusText(s);
    if (status) content.push({type: "text", text: status, size: 12, muted: !note});
    // 为四行三行标签留出约 320 dp，底栏在棋盘 scroll 外始终可操作。
    const playArea = [{type: "scroll", gap: 4, maxHeight: 340, children: board}];
    if (s.won && !s.keepPlaying && !damagedSave) playArea.push({type: "row", align: "end", children: [
      {type: "button", id: "continue", label: "继续挑战", style: "filled"}
    ]});
    playArea.push({type: "row", gap: 6, align: "center", children: [
      {type: "button", id: "move_left", label: "⇦", style: "filled", weight: 1},
      {type: "button", id: "move_up", label: "⇧", style: "outlined", weight: 1},
      {type: "button", id: "move_down", label: "⇩", style: "outlined", weight: 1},
      {type: "button", id: "move_right", label: "⇨", style: "filled", weight: 1}
    ]});
    content.push({type: "column", gap: 12, children: playArea});
    return foxy.ui.dialog.show({maxWidth: 380, maxHeight: 640, scrollable: false,
      layout: {type: "column", gap: 6, children: content}});
  }

  function blockedNote() {
    if (storageUncertain) return "存档结果不确定，请收起后重新打开核对，再继续操作。";
    if (!storageAvailable()) return "当前 Foxy 不支持自动存档，请更新客户端后继续。";
    if (damagedSave) return "存档损坏或版本不兼容，尚未覆盖；点新游戏将替换旧存档。";
    return "";
  }
  async function commit(next, token) {
    if (!storageAvailable() || storageUncertain) return show(session || blank(), blockedNote());
    const raw = JSON.stringify(next);
    try {
      const result = await foxy.settings.set(SAVE_KEY, raw);
      if (result === false) throw new Error("save rejected");
      savedRaw = raw;
    } catch (_) {
      // 也可能写入后才抛错；锁住此会话，下次打开读取持久记录，不自动重放。
      savedRaw = null;
      storageUncertain = true;
      uncertaintyEpoch++;
      if (token !== generation) return {close: true};
      return show(session || blank(), "存档失败，本步结果未确认，请收起后重新打开核对。" );
    }
    if (token !== generation) return {close: true};
    session = next;
    damagedSave = false;
    return show(session);
  }

  async function handle(context, token, openEpoch) {
    if (token !== generation) return {close: true};
    const event = context && context.event;
    if (event === "open") {
      // 此 open 的设置快照若早于不确定写盘，不能用它解锁或恢复旧棋盘。
      if (storageUncertain && openEpoch !== uncertaintyEpoch) return show(session || blank(), blockedNote());
      storageUncertain = false;
      damagedSave = false;
      const settings = context && context.settings || {};
      salutation = readSalutation(settings.salutation);
      const raw = savedRaw === null ? settings[SAVE_KEY] : savedRaw;
      session = decode(raw);
      if (session) {
        savedRaw = raw;
        return show(session, blockedNote());
      }
      if (raw !== undefined && raw !== null && raw !== "") {
        damagedSave = true;
        return show(blank(), blockedNote());
      }
      return commit(fresh(null), token);
    }
    const blocked = blockedNote();
    if (blocked && !(damagedSave && event === "restart" && storageAvailable() && !storageUncertain)) {
      return show(session || blank(), blocked);
    }
    if (event === "restart") return commit(fresh(session), token);
    if (!session) return show(blank(), blockedNote());
    if (event === "continue") {
      if (!session.won || session.keepPlaying) return show(session);
      const next = copy(session);
      next.keepPlaying = true;
      return commit(next, token);
    }
    const direction = typeof event === "string" && event.startsWith("move_") ? event.slice(5) : "";
    if (!DIRECTIONS.includes(direction) || session.over || (session.won && !session.keepPlaying)) return show(session);
    const result = slide(session, direction);
    if (result.limit) return show(session, "已达到安全数值上限，本步未执行。可开始新游戏。");
    if (!result.changed) return show(session);
    return commit(result.next, token);
  }

  foxy.plugin.register({id: "xingzhi-2048", name: "2048", version: "1.0.3", hosts: [], features: [],
    configure(ui) {
      ui.text("salutation", "您的称谓", "", {
        description: "最多 5 个字；达成 2048、刷新纪录和游戏结束时使用，留空不称呼。"
      });
      ui.text(SAVE_KEY, "棋局存档（自动管理）", "", {
        description: "自动保存棋盘、分数、最高纪录和纪录时间，请勿手动编辑。卸载插件将清除。",
        visibleWhen: {key: SAVE_KEY, value: "__internal_only__"}
      });
    }
  });
  foxy.app.register({id: "xingzhi_2048", label: "2048", permissions: [],
    onOpen(context) {
      const event = context && context.event;
      if (["fold", "close", "cancel", "dismiss"].includes(event)) {
        generation++;
        session = null;
        return Promise.resolve({close: true});
      }
      if (event === "open") generation++;
      const token = generation;
      const openEpoch = uncertaintyEpoch;
      // 每个回调都在前一个快照处理完后开始，避免连点覆盖新状态。
      const work = queue.then(() => handle(context, token, openEpoch));
      queue = work.catch(() => {});
      return work;
    }
  });
})();
