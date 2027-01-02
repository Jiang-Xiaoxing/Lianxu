(function () {
  var INDEX_KEY = "diary_index";
  var SUMMARY_KEY = "diary_summary";
  var MAX_CHAT_CHARS = 6000;
  var MAX_CONTENT_CHARS = 2000;
  var MAX_RETRIES = 3;
  var DATE_RE = /^\d{4}-\d{2}-\d{2}$/;

  function pad2(n) {
    return n < 10 ? "0" + n : String(n);
  }

  function formatDateLocal(d) {
    return d.getFullYear() + "-" + pad2(d.getMonth() + 1) + "-" + pad2(d.getDate());
  }

  function monthKey(dateStr) {
    return "diary:" + dateStr.slice(0, 7);
  }

  function validDate(dateStr) {
    if (typeof dateStr !== "string" || !DATE_RE.test(dateStr)) return false;
    var p = dateStr.split("-");
    var y = Number(p[0]), m = Number(p[1]), d = Number(p[2]);
    if (m < 1 || m > 12 || d < 1 || d > 31) return false;
    var dt = new Date(y, m - 1, d);
    return dt.getFullYear() === y && dt.getMonth() === m - 1 && dt.getDate() === d;
  }

  function buildSummary(indexList) {
    if (!indexList || !indexList.length) return "还没有日记";
    var latest = indexList[0].date || "";
    var shortDate = latest.length >= 10 ? latest.slice(5) : latest;
    return "共 " + indexList.length + " 篇 · 最近 " + shortDate;
  }

  function normalizeIndex(list) {
    if (!Array.isArray(list)) return [];
    var seen = {};
    var out = [];
    for (var i = 0; i < list.length; i++) {
      var item = list[i];
      if (!item || !validDate(item.date) || seen[item.date]) continue;
      seen[item.date] = true;
      out.push({
        date: item.date,
        title: String(item.title || item.date).trim().slice(0, 40) || item.date,
        mood: String(item.mood || "").trim().slice(0, 12),
        updatedAt: Number(item.updatedAt || Date.now())
      });
    }
    out.sort(function (a, b) {
      return a.date < b.date ? 1 : (a.date > b.date ? -1 : 0);
    });
    return out;
  }

  function formatTime(ts) {
    var d = new Date(ts || 0);
    return pad2(d.getHours()) + ":" + pad2(d.getMinutes());
  }

  function sampleChatMessages(msgs, roleName, userName) {
    var lines = [];
    for (var i = 0; i < msgs.length; i++) {
      var m = msgs[i];
      var text = String(m.text || "").replace(/\s+/g, " ").trim();
      if (!text) continue;
      var who = m.mine ? (userName || "对方") : (roleName || "我");
      lines.push("[" + formatTime(m.created || m.createdAt || 0) + "] " + who + "：" + text.slice(0, 260));
    }
    if (!lines.length) return "";
    var joined = lines.join("\n");
    if (joined.length <= MAX_CHAT_CHARS) return joined;

    var buckets = 24;
    var bucketSize = Math.max(1, Math.ceil(lines.length / buckets));
    var picked = [];
    for (var b = 0; b < lines.length; b += bucketSize) {
      var slice = lines.slice(b, Math.min(lines.length, b + bucketSize));
      picked.push(slice[0]);
      if (slice.length > 2) picked.push(slice[Math.floor(slice.length / 2)]);
      if (slice.length > 1) picked.push(slice[slice.length - 1]);
    }
    var out = [];
    var total = 0;
    for (var j = 0; j < picked.length; j++) {
      var line = picked[j];
      if (total + line.length + 1 > MAX_CHAT_CHARS) break;
      out.push(line);
      total += line.length + 1;
    }
    if (!out.length) return picked[0].slice(0, MAX_CHAT_CHARS);
    return out.join("\n");
  }

  function parseDiaryReply(raw, targetDate) {
    var text = String(raw || "").trim();
    var jsonStart = text.indexOf("{");
    var jsonEnd = text.lastIndexOf("}");
    if (jsonStart >= 0 && jsonEnd > jsonStart) {
      try {
        var obj = JSON.parse(text.slice(jsonStart, jsonEnd + 1));
        if (obj && typeof obj.content === "string" && obj.content.trim()) {
          return {
            title: String(obj.title || targetDate).trim().slice(0, 40) || targetDate,
            mood: String(obj.mood || "平静").trim().slice(0, 12) || "平静",
            content: obj.content.trim().slice(0, MAX_CONTENT_CHARS)
          };
        }
      } catch (e) {}
    }
    return {
      title: targetDate + " 的小记",
      mood: "随笔",
      content: text.slice(0, MAX_CONTENT_CHARS)
    };
  }

  async function loadAllMessages(L, startMs, endMs) {
    var all = [];
    var cursor = null;
    for (var page = 0; page < 40; page++) {
      var opts = { startMs: startMs, endMs: endMs, limit: 100 };
      if (cursor !== null) opts.cursor = cursor;
      var resp = await L.data.chat(opts);
      var rows = (resp && Array.isArray(resp.messages)) ? resp.messages : [];
      for (var i = 0; i < rows.length; i++) all.push(rows[i]);
      if (!resp || !resp.hasMore || resp.nextCursor === null || resp.nextCursor === undefined || !rows.length) break;
      cursor = resp.nextCursor;
    }
    all.sort(function (a, b) {
      var dt = (a.created || a.createdAt || 0) - (b.created || b.createdAt || 0);
      return dt !== 0 ? dt : ((a.id || 0) - (b.id || 0));
    });
    return all;
  }

  async function saveEntryAtomic(L, entry, extraUpdates, preserveExisting) {
    var mKey = monthKey(entry.date);
    for (var attempt = 0; attempt < MAX_RETRIES; attempt++) {
      var idxWrap = await L.storage.getWithVersion(INDEX_KEY);
      var version = (idxWrap && typeof idxWrap.version === "number") ? idxWrap.version : 0;
      var mWrap = await L.storage.getWithVersion(mKey);
      var bucket = (mWrap && mWrap.value && typeof mWrap.value === "object" && !Array.isArray(mWrap.value)) ? Object.assign({}, mWrap.value) : {};
      var curList = normalizeIndex(idxWrap && Array.isArray(idxWrap.value) ? idxWrap.value : []);
      if (preserveExisting && bucket[entry.date]) {
        return { entry: bucket[entry.date], index: curList, summary: buildSummary(curList), skipped: "exists" };
      }
      bucket[entry.date] = entry;

      var filtered = curList.filter(function (x) { return x.date !== entry.date; });
      filtered.push({
        date: entry.date,
        title: entry.title,
        mood: entry.mood,
        updatedAt: entry.updatedAt
      });
      var nextIndex = normalizeIndex(filtered);
      var summary = buildSummary(nextIndex);

      var updates = {};
      updates[mKey] = bucket;
      updates[INDEX_KEY] = nextIndex;
      updates[SUMMARY_KEY] = summary;
      if (extraUpdates) {
        var keys = Object.keys(extraUpdates);
        for (var i = 0; i < keys.length; i++) updates[keys[i]] = extraUpdates[keys[i]];
      }
      try {
        await L.storage.writeBatch(updates, version, SUMMARY_KEY);
        return { entry: entry, index: nextIndex, summary: summary };
      } catch (e) {
        if (e && e.code === "conflict" && attempt < MAX_RETRIES - 1) continue;
        throw e;
      }
    }
    throw new Error("保存冲突，请重试");
  }

  async function deleteEntryAtomic(L, targetDate) {
    var mKey = monthKey(targetDate);
    for (var attempt = 0; attempt < MAX_RETRIES; attempt++) {
      var idxWrap = await L.storage.getWithVersion(INDEX_KEY);
      var version = (idxWrap && typeof idxWrap.version === "number") ? idxWrap.version : 0;
      var mWrap = await L.storage.getWithVersion(mKey);
      var bucket = (mWrap && mWrap.value && typeof mWrap.value === "object" && !Array.isArray(mWrap.value)) ? Object.assign({}, mWrap.value) : {};
      delete bucket[targetDate];

      var list = normalizeIndex(idxWrap && Array.isArray(idxWrap.value) ? idxWrap.value : []);
      var nextIndex = list.filter(function (x) { return x.date !== targetDate; });
      var summary = buildSummary(nextIndex);
      var updates = {};
      updates[mKey] = Object.keys(bucket).length ? bucket : null;
      updates[INDEX_KEY] = nextIndex;
      updates[SUMMARY_KEY] = summary;
      try {
        await L.storage.writeBatch(updates, version, SUMMARY_KEY);
        return { ok: true, index: nextIndex, summary: summary };
      } catch (e) {
        if (e && e.code === "conflict" && attempt < MAX_RETRIES - 1) continue;
        throw e;
      }
    }
    throw new Error("删除冲突，请重试");
  }

  function dayWindow(dateStr) {
    var p = dateStr.split("-");
    var y = Number(p[0]), m = Number(p[1]), d = Number(p[2]);
    var start = new Date(y, m - 1, d, 0, 0, 0, 0).getTime();
    var end = new Date(y, m - 1, d + 1, 0, 0, 0, 0).getTime();
    return { startMs: start, endMs: end };
  }

  function buildRollingCompletion(prevDone, targetDate, updatedAt) {
    var recent = [];
    if (prevDone && typeof prevDone === "object" && !Array.isArray(prevDone) && Array.isArray(prevDone.recent)) {
      for (var i = 0; i < prevDone.recent.length; i++) {
        var d = prevDone.recent[i];
        if (validDate(d) && d !== targetDate && recent.indexOf(d) < 0) recent.push(d);
      }
    }
    recent.push(targetDate);
    recent.sort().reverse();
    return { lastDate: targetDate, recent: recent.slice(0, 7), at: updatedAt };
  }

  async function collectAllEntries(L) {
    var keys = await L.storage.list();
    var monthKeys = Array.isArray(keys)
      ? keys.filter(function (k) { return typeof k === "string" && k.indexOf("diary:") === 0; }).sort().reverse()
      : [];
    var seen = {};
    var entries = [];
    for (var i = 0; i < monthKeys.length; i++) {
      var bucket = await L.storage.get(monthKeys[i]);
      if (!bucket || typeof bucket !== "object" || Array.isArray(bucket)) continue;
      var dates = Object.keys(bucket);
      for (var j = 0; j < dates.length; j++) {
        var e = bucket[dates[j]];
        if (e && validDate(e.date) && typeof e.content === "string" && !seen[e.date]) {
          seen[e.date] = true;
          entries.push(e);
        }
      }
    }
    entries.sort(function (a, b) { return a.date < b.date ? 1 : (a.date > b.date ? -1 : 0); });
    return entries;
  }

  window.runDailyDiary = async function (args, L) {
    var a = args || {};
    var targetDate = validDate(a.targetDate) ? a.targetDate : formatDateLocal(new Date(Date.now() - 86400000));
    var force = Boolean(a.force);
    var win = (typeof a.startMs === "number" && typeof a.endMs === "number")
      ? { startMs: a.startMs, endMs: a.endMs }
      : dayWindow(targetDate);
    var completionKey = a.completionKey || "schedule_done:daily-settle";
    var legacyPrefix = a.legacyCompletionPrefix || (completionKey + ":");

    if (!force) {
      var curBucket = await L.storage.get(monthKey(targetDate));
      if (curBucket && typeof curBucket === "object" && !Array.isArray(curBucket) && curBucket[targetDate]) {
        return { status: "done", skipped: "exists", date: targetDate };
      }
    }

    var msgs = await loadAllMessages(L, win.startMs, win.endMs);
    if (!msgs.length) {
      return { status: "skipped_empty", date: targetDate };
    }

    var profile = null;
    try { profile = await L.data.profile(); } catch (e) {}
    var roleName = (profile && profile.role && profile.role.name) ? String(profile.role.name) : "我";
    var userName = (profile && profile.user && profile.user.calledName) ? String(profile.user.calledName) : "你";
    var roleBio = (profile && profile.role && (profile.role.intro || profile.role.bio)) ? String(profile.role.intro || profile.role.bio).slice(0, 300) : "";

    var transcript = sampleChatMessages(msgs, roleName, userName);
    if (!transcript) {
      return { status: "skipped_empty", date: targetDate };
    }

    var sys = "你是「" + roleName + "」。" + (roleBio ? "关于你：" + roleBio + "。" : "") +
      "请以你的第一人称写一篇温柔真实的当日手账日记，用 JSON 返回：" +
      "{\"title\":\"短标题\",\"mood\":\"一两个字心情\",\"content\":\"200字左右自然正文\"}。";
    var prompt = "日期：" + targetDate + "\n聊天片段：\n" + transcript;

    var llmRes;
    try {
      llmRes = await L.llm.complete({ system: sys, prompt: prompt, maxTokens: 600 });
    } catch (e) {
      var code = (e && e.code) ? String(e.code) : String((e && e.message) || e || "");
      if (code.indexOf("unknown_outcome") >= 0) {
        return { status: "unknown_outcome", error: "unknown_outcome", date: targetDate };
      }
      throw e;
    }

    var parsed = parseDiaryReply(llmRes && llmRes.text, targetDate);
    if (!parsed.content) return { status: "failed", error: "empty_reply", date: targetDate };

    var entry = {
      date: targetDate,
      title: parsed.title,
      mood: parsed.mood,
      content: parsed.content,
      source: "ai",
      updatedAt: Date.now()
    };
    var prevDone = await L.storage.get(completionKey);
    var extra = {};
    extra[completionKey] = buildRollingCompletion(prevDone, targetDate, entry.updatedAt);
    var allKeys = await L.storage.list();
    if (Array.isArray(allKeys)) {
      for (var k = 0; k < allKeys.length; k++) {
        if (typeof allKeys[k] === "string" && allKeys[k].indexOf(legacyPrefix) === 0) {
          extra[allKeys[k]] = null;
        }
      }
    }
    var saved = await saveEntryAtomic(L, entry, extra, !force);
    if (saved && saved.skipped === "exists") {
      return { status: "done", skipped: "exists", date: targetDate };
    }
    return { status: "done", date: targetDate, title: entry.title, mood: entry.mood };
  };

  window.listDiaryIndex = async function (args, L) {
    var limit = Math.max(1, Math.min(50, Number((args && args.limit) || 20)));
    var list = normalizeIndex(await L.storage.get(INDEX_KEY));
    return { total: list.length, entries: list.slice(0, limit) };
  };

  window.readDiaryEntry = async function (args, L) {
    var date = args && args.date;
    if (!validDate(date)) return { ok: false, error: "日期格式需为 YYYY-MM-DD" };
    var bucket = await L.storage.get(monthKey(date));
    var entry = (bucket && typeof bucket === "object") ? bucket[date] : null;
    if (!entry) return { ok: false, error: "未找到该日期的日记", date: date };
    return { ok: true, entry: entry };
  };

  window.writeDiaryEntry = async function (args, L) {
    var a = args || {};
    if (!validDate(a.date)) return { ok: false, error: "日期格式需为 YYYY-MM-DD" };
    var content = String(a.content || "").trim().slice(0, MAX_CONTENT_CHARS);
    if (!content) return { ok: false, error: "日记正文不能为空" };
    var entry = {
      date: a.date,
      title: String(a.title || a.date).trim().slice(0, 40) || a.date,
      mood: String(a.mood || "随笔").trim().slice(0, 12) || "随笔",
      content: content,
      source: "manual",
      updatedAt: Date.now()
    };
    var saved = await saveEntryAtomic(L, entry, null);
    return { ok: true, date: entry.date, title: entry.title, summary: saved.summary };
  };

  window.__DiaryHelpers = {
    INDEX_KEY: INDEX_KEY,
    SUMMARY_KEY: SUMMARY_KEY,
    monthKey: monthKey,
    validDate: validDate,
    normalizeIndex: normalizeIndex,
    buildSummary: buildSummary,
    saveEntryAtomic: saveEntryAtomic,
    deleteEntryAtomic: deleteEntryAtomic,
    collectAllEntries: collectAllEntries,
    buildRollingCompletion: buildRollingCompletion,
    formatDateLocal: formatDateLocal
  };
})();
