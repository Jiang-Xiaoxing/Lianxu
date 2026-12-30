window.listNotes = async function (args, L) {
  var snap = await L.storage.getWithVersion("notes");
  var items = Array.isArray(snap && snap.value) ? snap.value : [];
  return { count: items.length, version: snap ? snap.version : 0, items: items };
};

window.addNote = async function (args, L) {
  var MAX_NOTES = 100;
  var text = String((args && args.text) || "").trim().slice(0, 120);
  if (!text) return { added: false, reason: "empty_text" };
  var note = {
    id: String(Date.now()) + "-" + String(Math.floor(Math.random() * 10000)),
    text: text,
    done: false
  };
  for (var attempt = 0; attempt < 3; attempt++) {
    var snap = await L.storage.getWithVersion("notes");
    var items = Array.isArray(snap && snap.value) ? snap.value.slice() : [];
    if (items.length >= MAX_NOTES) {
      return { added: false, reason: "limit_reached", count: items.length, message: "便签已满（最多 100 条），请先清理旧便签" };
    }
    var next = [note].concat(items);
    try {
      await L.storage.set("notes", next, snap ? snap.version : 0);
      return { added: true, note: note, count: next.length };
    } catch (e) {
      if (!e || e.code !== "conflict" || attempt === 2) throw e;
    }
  }
  return { added: false, reason: "conflict", message: "并发写入冲突，请稍后重试" };
};
