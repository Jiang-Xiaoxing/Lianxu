(function () {
  var LIST_KEY = "quotes_list";
  var SUMMARY_KEY = "quote_summary";
  var MAX_RETRIES = 3;
  var MAX_QUOTES = 180;
  var MAX_TEXT = 400;
  var MAX_NOTE = 80;

  function pad2(n) {
    return n < 10 ? "0" + n : String(n);
  }

  function formatDate(ts) {
    var d = new Date(Number(ts || Date.now()));
    return d.getFullYear() + "-" + pad2(d.getMonth() + 1) + "-" + pad2(d.getDate());
  }

  function formatDateTime(ts) {
    var d = new Date(Number(ts || 0));
    return formatDate(ts) + " " + pad2(d.getHours()) + ":" + pad2(d.getMinutes());
  }

  function makeId(text, ts) {
    var h = 0;
    var s = String(text || "") + "|" + String(ts || 0);
    for (var i = 0; i < s.length; i++) {
      h = ((h << 5) - h + s.charCodeAt(i)) | 0;
    }
    return "q_" + Math.abs(h).toString(36) + "_" + String(Number(ts || Date.now())).slice(-6);
  }

  function normalizeList(list) {
    if (!Array.isArray(list)) return [];
    var seen = {};
    var out = [];
    for (var i = 0; i < list.length; i++) {
      var item = list[i];
      if (!item || typeof item.text !== "string") continue;
      var text = item.text.trim().slice(0, MAX_TEXT);
      if (!text) continue;
      var msgId = (item.messageId !== null && item.messageId !== undefined) ? Number(item.messageId) : null;
      var key = (msgId && isFinite(msgId)) ? ("m:" + msgId) : ("t:" + text);
      if (seen[key]) continue;
      seen[key] = true;
      var created = Number(item.created || item.createdAt || Date.now());
      out.push({
        id: String(item.id || makeId(text, created)).slice(0, 48),
        text: text,
        note: String(item.note || "").trim().slice(0, MAX_NOTE),
        speaker: String(item.speaker || "").trim().slice(0, 24),
        messageId: (msgId && isFinite(msgId)) ? msgId : null,
        created: created
      });
    }
    out.sort(function (a, b) {
      return (b.created || 0) - (a.created || 0);
    });
    return out;
  }

  function buildSummary(list) {
    if (!list || !list.length) return "还没有收藏";
    return "共 " + list.length + " 句";
  }

  async function saveQuoteAtomic(L, quote) {
    var cleanText = String((quote && quote.text) || "").trim().slice(0, MAX_TEXT);
    if (!cleanText) return { ok: false, error: "金句内容不能为空" };
    var created = Number((quote && (quote.created || quote.createdAt)) || Date.now());
    var msgId = (quote && quote.messageId !== null && quote.messageId !== undefined) ? Number(quote.messageId) : null;
    var entry = {
      id: String((quote && quote.id) || makeId(cleanText, created)).slice(0, 48),
      text: cleanText,
      note: String((quote && quote.note) || "").trim().slice(0, MAX_NOTE),
      speaker: String((quote && quote.speaker) || "").trim().slice(0, 24),
      messageId: (msgId && isFinite(msgId)) ? msgId : null,
      created: created
    };

    for (var attempt = 0; attempt < MAX_RETRIES; attempt++) {
      var wrap = await L.storage.getWithVersion(LIST_KEY);
      var version = (wrap && typeof wrap.version === "number") ? wrap.version : 0;
      var current = normalizeList(wrap && Array.isArray(wrap.value) ? wrap.value : []);
      var existingIdx = -1;
      for (var i = 0; i < current.length; i++) {
        if ((entry.messageId !== null && current[i].messageId === entry.messageId) || current[i].text === entry.text) {
          existingIdx = i;
          break;
        }
      }
      var next;
      if (existingIdx >= 0) {
        next = current.slice();
        var old = next[existingIdx];
        next[existingIdx] = Object.assign({}, old, {
          note: entry.note || old.note,
          speaker: entry.speaker || old.speaker
        });
        entry = next[existingIdx];
      } else {
        if (current.length >= MAX_QUOTES) {
          return { ok: false, error: "金句本已满（最多 " + MAX_QUOTES + " 句）" };
        }
        next = [entry].concat(current);
      }
      var normalized = normalizeList(next);
      var summary = buildSummary(normalized);
      var updates = {};
      updates[LIST_KEY] = normalized;
      updates[SUMMARY_KEY] = summary;
      try {
        await L.storage.writeBatch(updates, version, SUMMARY_KEY);
        return { ok: true, entry: entry, list: normalized, summary: summary, existed: existingIdx >= 0 };
      } catch (e) {
        if (e && e.code === "conflict" && attempt < MAX_RETRIES - 1) continue;
        throw e;
      }
    }
    throw new Error("保存冲突，请重试");
  }

  async function deleteQuoteAtomic(L, id) {
    for (var attempt = 0; attempt < MAX_RETRIES; attempt++) {
      var wrap = await L.storage.getWithVersion(LIST_KEY);
      var version = (wrap && typeof wrap.version === "number") ? wrap.version : 0;
      var current = normalizeList(wrap && Array.isArray(wrap.value) ? wrap.value : []);
      var next = current.filter(function (x) { return x.id !== id; });
      var summary = buildSummary(next);
      var updates = {};
      updates[LIST_KEY] = next;
      updates[SUMMARY_KEY] = summary;
      try {
        await L.storage.writeBatch(updates, version, SUMMARY_KEY);
        return { ok: true, list: next, summary: summary };
      } catch (e) {
        if (e && e.code === "conflict" && attempt < MAX_RETRIES - 1) continue;
        throw e;
      }
    }
    throw new Error("删除冲突，请重试");
  }

  async function importQuotesAtomic(L, incoming) {
    var cleanIncoming = normalizeList(incoming);
    if (!cleanIncoming.length) return { ok: false, error: "没有可导入的有效金句" };
    for (var attempt = 0; attempt < MAX_RETRIES; attempt++) {
      var wrap = await L.storage.getWithVersion(LIST_KEY);
      var version = (wrap && typeof wrap.version === "number") ? wrap.version : 0;
      var current = normalizeList(wrap && Array.isArray(wrap.value) ? wrap.value : []);
      var merged = normalizeList(cleanIncoming.concat(current)).slice(0, MAX_QUOTES);
      var summary = buildSummary(merged);
      var updates = {};
      updates[LIST_KEY] = merged;
      updates[SUMMARY_KEY] = summary;
      try {
        await L.storage.writeBatch(updates, version, SUMMARY_KEY);
        return { ok: true, count: cleanIncoming.length, list: merged, summary: summary };
      } catch (e) {
        if (e && e.code === "conflict" && attempt < MAX_RETRIES - 1) continue;
        throw e;
      }
    }
    throw new Error("导入冲突，请重试");
  }

  window.listFavoriteQuotes = async function (args, L) {
    var a = args || {};
    var keyword = String(a.keyword || "").trim().toLowerCase();
    var limit = Math.max(1, Math.min(50, Number(a.limit || 20)));
    var list = normalizeList(await L.storage.get(LIST_KEY));
    var filtered = keyword
      ? list.filter(function (x) {
          return (x.text || "").toLowerCase().indexOf(keyword) >= 0 ||
            (x.note || "").toLowerCase().indexOf(keyword) >= 0 ||
            (x.speaker || "").toLowerCase().indexOf(keyword) >= 0;
        })
      : list;
    return { total: filtered.length, quotes: filtered.slice(0, limit) };
  };

  window.saveFavoriteQuote = async function (args, L) {
    var a = args || {};
    return await saveQuoteAtomic(L, {
      text: a.text,
      note: a.note,
      speaker: a.speaker,
      created: Date.now()
    });
  };

  window.__QuoteHelpers = {
    LIST_KEY: LIST_KEY,
    SUMMARY_KEY: SUMMARY_KEY,
    formatDate: formatDate,
    formatDateTime: formatDateTime,
    normalizeList: normalizeList,
    buildSummary: buildSummary,
    saveQuoteAtomic: saveQuoteAtomic,
    deleteQuoteAtomic: deleteQuoteAtomic,
    importQuotesAtomic: importQuotesAtomic
  };
})();
