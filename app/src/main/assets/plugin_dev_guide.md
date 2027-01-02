# 恋叙开放沙盒插件与技能开发规范（Schema v2）

这份文档面向开发者和 AI 助手，按本规范生成的文件可直接导入恋叙（扩展包 → 导入插件或技能）。Schema v1 包仍完全兼容。

## 一、两种支持格式

1. **纯技能文档（`.md` / `.markdown`）**：单文件 Markdown，默认零权限、按需翻阅。
2. **完整扩展包（`.lxplugin.zip`）**：ZIP 压缩包（上限 `8 MiB`，解压总上限 `32 MiB`，单文件上限 `4 MiB`，最多 `512` 个文件，不允许符号链接与路径穿越），根目录直接包含 `manifest.json`。

```text
my-plugin.lxplugin.zip
├── manifest.json
├── skills/
│   └── guide.md
├── scripts/
│   └── main.js
├── context/
│   └── note.md
└── ui/
    └── index.html
```

## 二、`manifest.json`（Schema v2）字段说明

```json
{
  "schemaVersion": 2,
  "id": "com.example.diary",
  "name": "每日日记",
  "version": "1.0.0",
  "description": "一句话说明插件用途",
  "author": "作者名",
  "permissions": {
    "network": { "domains": [], "allowLan": false, "allowedLocalEndpoints": [] },
    "storage": true,
    "chatSend": false,
    "ui": true,
    "data.chat": true,
    "data.memory": false,
    "data.profile": true,
    "data.inner": false,
    "data.worldBook": false,
    "llm": true,
    "schedules": true
  },
  "configFields": [],
  "skills": [
    {
      "id": "guide",
      "title": "使用指引",
      "summary": "供角色按需翻阅的说明",
      "file": "skills/guide.md",
      "defaultMode": "ON_DEMAND",
      "bindTools": [],
      "keywords": ["日记"],
      "catalog": true,
      "keywordExpand": true
    }
  ],
  "schedules": [
    {
      "id": "daily-settle",
      "kind": "daily",
      "script": "scripts/main.js",
      "export": "runDailyDiary",
      "description": "每天整理前一日对话",
      "requireChatActivity": true
    }
  ],
  "tools": [
    {
      "type": "js",
      "name": "list_entries",
      "title": "翻看目录",
      "description": "读取当前角色的条目目录",
      "parameters": { "type": "object", "properties": {} },
      "mutating": false,
      "script": "scripts/main.js",
      "exportName": "listEntries"
    }
  ],
  "context": null,
  "ui": {
    "entry": "ui/index.html",
    "title": "每日日记",
    "mode": "page",
    "openMode": "fullscreen",
    "slots": ["roleDetail", "settings", "chatTools"],
    "slotLabel": "日记本",
    "roleSummaryKey": "diary_summary"
  }
}
```

### 校验与权限要点
- `schemaVersion`：仅支持整数 `1` 或 `2`；未知权限键严格拒绝。
- v2 新增权限（默认均 `false`）：`data.chat`、`data.memory`、`data.profile`、`data.inner`、`data.worldBook`、`llm`、`schedules`。涉及联网、读角色数据、`llm` 或 `schedules` 时，安装预览要求用户查看权限与源码并手动勾选确认。
- **四插槽（`ui.slots`）**：`chatTools`（默认）、`roleDetail`、`settings`、`messageMenu`（须同时开启 `data.chat`）。`roleSummaryKey` 指向轻摘要键，供角色资料页 O(1) 展示。
- **三容器（`ui.openMode`）**：`sheet`（80% 抽屉）、`fullscreen`（全屏暖纸页）、`dialog`（居中弹窗）。
- **定时任务（`schedules`）**：`kind` 为 `"daily"`，最多 `4` 项，`export` 为挂载在 `window` 上的异步函数名。可选 `requireChatActivity: true`（须同时开启 `permissions.data.chat`），仅在声明且已授权时跳过前一日无可见消息的空日。完成标记建议单键滚动存储在 `schedule_done:<scheduleId>`（宿主同时兼容清理旧的 `schedule_done:<scheduleId>:YYYY-MM-DD` 键）。脚本返回 `{"status":"done"}`、`{"status":"skipped_empty"}` 或 `{"status":"unknown_outcome"}`；`unknown_outcome` 不会自动重投。
- **工具（`tools`）**：支持 `js`、`http`、`mcp` 三种类型；工具名匹配 `^[a-z][a-z0-9_]{1,39}$`。

## 三、`window.Lianxu` SDK（Schema v2）

- `await Lianxu.ready()`：握手完成后再调用。
- `Lianxu.initialParams`：打开容器时注入的安全初始参数（如 `messageMenu` 传入 `{ messageId }`）。
- `Lianxu.storage`（单角色上限 `2 MiB`、256 键、单值 `64 KiB`）：
  - `get(k)` / `getWithVersion(k)` / `set(k, v, expectedVersion?)` / `remove(k, expectedVersion?)` / `list()`
  - `writeBatch(updates, expectedVersion?, summaryKey?)`：同文件原子批写（值为 `null` 表示删除），可选同步刷新 `summaryKey` 轻摘要侧车（`< 1 KiB`）。
- `Lianxu.data`（按角色隔离并校验对应权限）：
  - `chat({ startMs, endMs, cursor, limit })` / `chatMessage(messageId)`：消息对象含 `id`、`mine`、`text`、`created`（毫秒时间戳），可选 `hasImage`、`stickerLabel`。
  - `memory({ cursor, limit })` / `profile()`（`role` 含 `id`、`name`、`intro`、可选 `birthday`/`age`；`user` 含 `calledName`、可选 `birthday`/`age`）/ `inner()` / `worldBook()`
- `Lianxu.llm.complete({ system, prompt, maxTokens })`：
  - 独立单线程、零重试、无工具调用、输入 `<= 8000` 字、输出 `<= 1000` tokens；`CONTEXT` 模式禁用。
  - 由宿主按运行模式强制执行每 `(插件, 角色, 日期)` 共享限额（后台/工具每日 `3` 次，可见 `UI` 模式总计每日 `6` 次）；模型未配置或变更时直接返回错误且不扣额度。
- `Lianxu.config.get(k)`：读取非密钥配置。
- `Lianxu.http.request({ method, url, headers, body })`：经宿主白名单、零重定向与密钥代注。
- `Lianxu.chat.proposeDraft(text)`：填入聊天输入框草稿（须 `ui` + `chatSend`）。
- `Lianxu.ui`（仅可见界面）：`toast(msg)`、`close()`、`copyText(text)`（`<= 128 KiB`）、`exportTextFile(fileName, content)`（SAF，`<= 2 MiB`）、`importTextFile()`（SAF UTF-8 预检，`<= 2 MiB`）。

## 四、浅/深色主题 CSS 变量

宿主在入口 HTML `<head>` 自动注入以下 `:root` 变量（不覆盖插件内部样式）：

| 变量名 | 浅色 | 深色 | 用途 |
| --- | --- | --- | --- |
| `--lx-bg` | `#F6F2EE` | `#1F1D1B` | 页面背景 |
| `--lx-surface` | `#FFFCFA` | `#24211E` | 卡片底色 |
| `--lx-ink` | `#28231F` | `#ECE4DE` | 主文字 |
| `--lx-muted` | `#756B62` | `#C1B5AA` | 次文字 |
| `--lx-primary` | `#6B5847` | `#D0B9A3` | 主强调色 |
| `--lx-accent` | `#ECE3D8` | `#453C34` | 柔和底块 |
| `--lx-line` | `#E5DED7` | `#4C433B` | 分割线/描边 |
| `--lx-dark` | `0` | `1` | 深色标记 |
| `--lx-scheme` | `light` | `dark` | 配色方案名 |

## 五、安全限制（CSP）与打包自检

HTML 固定下发 `connect-src 'none'`、`frame-src 'none'` 等严格 CSP，所有网络请求须走 `Lianxu.http.request(...)`。

- [ ] ZIP 根目录直接包含 `manifest.json`
- [ ] 清单引用的全部脚本、技能与 HTML 文件真实存在且大小写一致
- [ ] 不含 `../`、反斜杠、空字节或符号链接
- [ ] 可在仓库 `samples/shared-notes/`（v1）与 `samples/daily-diary/`（v2）参考官方样板
