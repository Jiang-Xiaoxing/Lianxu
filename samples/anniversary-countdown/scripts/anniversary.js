(function () {
  var ITEMS_KEY = "anniversary_items";
  var SUMMARY_KEY = "anniversary_summary";
  var MAX_RETRIES = 3;
  var MAX_ITEMS = 60;
  var DATE_RE = /^\d{4}-\d{2}-\d{2}$/;

  function pad2(n) {
    return n < 10 ? "0" + n : String(n);
  }

  function isLeapYear(y) {
    return (y % 4 === 0 && y % 100 !== 0) || (y % 400 === 0);
  }

  function parseParts(dateStr) {
    if (typeof dateStr !== "string" || !DATE_RE.test(dateStr)) return null;
    var p = dateStr.split("-");
    var y = Number(p[0]), m = Number(p[1]), d = Number(p[2]);
    if (m < 1 || m > 12 || d < 1 || d > 31) return null;
    var dt = new Date(y, m - 1, d);
    if (dt.getFullYear() !== y || dt.getMonth() !== m - 1 || dt.getDate() !== d) return null;
    return { y: y, m: m, d: d };
  }

  function formatDateLocal(d) {
    return d.getFullYear() + "-" + pad2(d.getMonth() + 1) + "-" + pad2(d.getDate());
  }

  function utcMidnightMs(y, m, d) {
    return Date.UTC(y, m - 1, d);
  }

  function diffDays(fromParts, toParts) {
    return Math.round((utcMidnightMs(toParts.y, toParts.m, toParts.d) - utcMidnightMs(fromParts.y, fromParts.m, fromParts.d)) / 86400000);
  }

  function annualTarget(year, month, day) {
    var d = (month === 2 && day === 29 && !isLeapYear(year)) ? 28 : day;
    return { y: year, m: month, d: d };
  }

  function computeStatus(item, todayStr) {
    var today = parseParts(todayStr) || parseParts(formatDateLocal(new Date()));
    var target = parseParts(item && item.date);
    if (!target) return { days: 0, label: "日期无效", shortLabel: "日期无效", nextDate: "" };
    var mode = (item.mode === "since" || item.mode === "countdown" || item.mode === "annual") ? item.mode : "since";
    if (mode === "since") {
      var passed = diffDays(target, today);
      if (passed >= 0) {
        return {
          days: passed,
          label: passed === 0 ? "就是今天" : ("第 " + (passed + 1) + " 天"),
          shortLabel: passed === 0 ? "今天" : ((passed + 1) + " 天"),
          nextDate: item.date
        };
      }
      var left = -passed;
      return { days: left, label: "还有 " + left + " 天", shortLabel: "还有 " + left + " 天", nextDate: item.date };
    }
    if (mode === "countdown") {
      var remain = diffDays(today, target);
      if (remain > 0) return { days: remain, label: "还有 " + remain + " 天", shortLabel: "还有 " + remain + " 天", nextDate: item.date };
      if (remain === 0) return { days: 0, label: "就是今天", shortLabel: "今天", nextDate: item.date };
      return { days: -remain, label: "已过 " + (-remain) + " 天", shortLabel: "已过 " + (-remain) + " 天", nextDate: item.date };
    }
    // annual (handles Feb 29 -> Feb 28 in non-leap years)
    var candidate = annualTarget(today.y, target.m, target.d);
    var delta = diffDays(today, candidate);
    if (delta < 0) {
      candidate = annualTarget(today.y + 1, target.m, target.d);
      delta = diffDays(today, candidate);
    }
    var nextStr = candidate.y + "-" + pad2(candidate.m) + "-" + pad2(candidate.d);
    return {
      days: delta,
      label: delta === 0 ? "就是今天" : ("还有 " + delta + " 天"),
      shortLabel: delta === 0 ? "今天" : ("还有 " + delta + " 天"),
      nextDate: nextStr
    };
  }

  function normalizeItems(list) {
    if (!Array.isArray(list)) return [];
    var seen = {};
    var out = [];
    for (var i = 0; i < list.length; i++) {
      var it = list[i];
      if (!it || typeof it.title !== "string" || !parseParts(it.date)) continue;
      var title = it.title.trim().slice(0, 24);
      if (!title) continue;
      var mode = (it.mode === "since" || it.mode === "countdown" || it.mode === "annual") ? it.mode : "since";
      var id = String(it.id || (title + "_" + it.date)).slice(0, 48);
      if (seen[id]) continue;
      seen[id] = true;
      out.push({
        id: id,
        title: title,
        date: it.date,
        mode: mode,
        pinned: Boolean(it.pinned),
        updatedAt: Number(it.updatedAt || Date.now())
      });
    }
    out.sort(function (a, b) {
      if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
      return a.date < b.date ? -1 : (a.date > b.date ? 1 : 0);
    });
    return out;
  }

  function pickHero(items, todayStr) {
    if (!items || !items.length) return null;
    for (var i = 0; i < items.length; i++) {
      if (items[i].pinned) return items[i];
    }
    var upcoming = items.filter(function (x) { return x.mode !== "since"; }).map(function (x) {
      return { item: x, st: computeStatus(x, todayStr) };
    }).filter(function (p) { return p.st.label !== "日期无效" && p.st.label.indexOf("已过") !== 0; });
    if (upcoming.length) {
      upcoming.sort(function (a, b) { return a.st.days - b.st.days; });
      return upcoming[0].item;
    }
    return items[0];
  }

  function buildSummary(items, todayStr) {
    var hero = pickHero(items, todayStr);
    if (!hero) return "还没有纪念日";
    var st = computeStatus(hero, todayStr);
    return (hero.title.slice(0, 10) + " " + st.shortLabel).slice(0, 26);
  }

  async function upsertAtomic(L, payload, todayStr) {
    var title = String((payload && payload.title) || "").trim().slice(0, 24);
    if (!title) return { ok: false, error: "标题不能为空" };
    var date = String((payload && payload.date) || "").trim();
    if (!parseParts(date)) return { ok: false, error: "日期需为 YYYY-MM-DD" };
    var mode = (payload.mode === "since" || payload.mode === "countdown" || payload.mode === "annual") ? payload.mode : "since";
    var pinned = Boolean(payload.pinned);
    var id = String(payload.id || ("ann_" + Date.now().toString(36) + "_" + Math.random().toString(36).slice(2, 6))).slice(0, 48);

    for (var attempt = 0; attempt < MAX_RETRIES; attempt++) {
      var wrap = await L.storage.getWithVersion(ITEMS_KEY);
      var version = (wrap && typeof wrap.version === "number") ? wrap.version : 0;
      var cur = normalizeItems(wrap && Array.isArray(wrap.value) ? wrap.value : []);
      var idx = -1;
      for (var i = 0; i < cur.length; i++) {
        if (cur[i].id === id || (cur[i].title === title && cur[i].date === date)) {
          idx = i;
          break;
        }
      }
      var next = cur.slice();
      if (pinned) {
        for (var j = 0; j < next.length; j++) next[j] = Object.assign({}, next[j], { pinned: false });
      }
      var entry = { id: idx >= 0 ? next[idx].id : id, title: title, date: date, mode: mode, pinned: pinned, updatedAt: Date.now() };
      if (idx >= 0) next[idx] = entry;
      else {
        if (next.length >= MAX_ITEMS) return { ok: false, error: "纪念日已满（最多 " + MAX_ITEMS + " 个）" };
        next.push(entry);
      }
      var normalized = normalizeItems(next);
      var summary = buildSummary(normalized, todayStr);
      var updates = {};
      updates[ITEMS_KEY] = normalized;
      updates[SUMMARY_KEY] = summary;
      try {
        await L.storage.writeBatch(updates, version, SUMMARY_KEY);
        return { ok: true, item: entry, items: normalized, summary: summary };
      } catch (e) {
        if (e && e.code === "conflict" && attempt < MAX_RETRIES - 1) continue;
        throw e;
      }
    }
    throw new Error("保存冲突，请重试");
  }

  async function pinAtomic(L, id, todayStr) {
    for (var attempt = 0; attempt < MAX_RETRIES; attempt++) {
      var wrap = await L.storage.getWithVersion(ITEMS_KEY);
      var version = (wrap && typeof wrap.version === "number") ? wrap.version : 0;
      var cur = normalizeItems(wrap && Array.isArray(wrap.value) ? wrap.value : []);
      var next = normalizeItems(cur.map(function (it) { return Object.assign({}, it, { pinned: it.id === id }); }));
      var summary = buildSummary(next, todayStr);
      var updates = {};
      updates[ITEMS_KEY] = next;
      updates[SUMMARY_KEY] = summary;
      try {
        await L.storage.writeBatch(updates, version, SUMMARY_KEY);
        return { ok: true, items: next, summary: summary };
      } catch (e) {
        if (e && e.code === "conflict" && attempt < MAX_RETRIES - 1) continue;
        throw e;
      }
    }
    throw new Error("操作冲突，请重试");
  }

  async function deleteAtomic(L, id, todayStr) {
    for (var attempt = 0; attempt < MAX_RETRIES; attempt++) {
      var wrap = await L.storage.getWithVersion(ITEMS_KEY);
      var version = (wrap && typeof wrap.version === "number") ? wrap.version : 0;
      var cur = normalizeItems(wrap && Array.isArray(wrap.value) ? wrap.value : []);
      var next = cur.filter(function (it) { return it.id !== id; });
      var summary = buildSummary(next, todayStr);
      var updates = {};
      updates[ITEMS_KEY] = next;
      updates[SUMMARY_KEY] = summary;
      try {
        await L.storage.writeBatch(updates, version, SUMMARY_KEY);
        return { ok: true, items: next, summary: summary };
      } catch (e) {
        if (e && e.code === "conflict" && attempt < MAX_RETRIES - 1) continue;
        throw e;
      }
    }
    throw new Error("删除冲突，请重试");
  }

  async function importAtomic(L, incoming, todayStr) {
    var clean = normalizeItems(incoming);
    if (!clean.length) return { ok: false, error: "没有可导入的有效纪念日" };
    for (var attempt = 0; attempt < MAX_RETRIES; attempt++) {
      var wrap = await L.storage.getWithVersion(ITEMS_KEY);
      var version = (wrap && typeof wrap.version === "number") ? wrap.version : 0;
      var cur = normalizeItems(wrap && Array.isArray(wrap.value) ? wrap.value : []);
      var merged = normalizeItems(clean.concat(cur)).slice(0, MAX_ITEMS);
      var summary = buildSummary(merged, todayStr);
      var updates = {};
      updates[ITEMS_KEY] = merged;
      updates[SUMMARY_KEY] = summary;
      try {
        await L.storage.writeBatch(updates, version, SUMMARY_KEY);
        return { ok: true, count: clean.length, items: merged, summary: summary };
      } catch (e) {
        if (e && e.code === "conflict" && attempt < MAX_RETRIES - 1) continue;
        throw e;
      }
    }
    throw new Error("导入冲突，请重试");
  }

  window.listAnniversaries = async function (args, L) {
    var todayStr = formatDateLocal(new Date());
    var items = normalizeItems(await L.storage.get(ITEMS_KEY));
    return {
      today: todayStr,
      summary: buildSummary(items, todayStr),
      items: items.map(function (it) {
        return Object.assign({}, it, computeStatus(it, todayStr));
      })
    };
  };

  window.upsertAnniversary = async function (args, L) {
    var todayStr = formatDateLocal(new Date());
    return await upsertAtomic(L, args || {}, todayStr);
  };

  window.__AnniversaryHelpers = {
    ITEMS_KEY: ITEMS_KEY,
    SUMMARY_KEY: SUMMARY_KEY,
    formatDateLocal: formatDateLocal,
    parseParts: parseParts,
    isLeapYear: isLeapYear,
    computeStatus: computeStatus,
    normalizeItems: normalizeItems,
    pickHero: pickHero,
    buildSummary: buildSummary,
    upsertAtomic: upsertAtomic,
    pinAtomic: pinAtomic,
    deleteAtomic: deleteAtomic,
    importAtomic: importAtomic
  };
})();
