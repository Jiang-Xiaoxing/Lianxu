# 恋叙开放沙盒插件与技能开发规范（Schema v1）

这份文档面向开发者和 AI 助手，按本规范生成的文件可直接导入恋叙（扩展包 → 导入插件或技能）。

## 一、两种支持格式

1. **纯技能文档（`.md` / `.markdown`）**：单文件 Markdown，默认零权限、按需翻阅，仅用于给角色提供写作风格、领域知识或互动指南。
2. **完整扩展包（`.lxplugin.zip`）**：ZIP 压缩包（上限 `8 MiB`，解压总上限 `32 MiB`，单文件上限 `4 MiB`，最多 `512` 个文件，不允许符号链接与路径穿越），根目录必须包含 `manifest.json`。

### 推荐目录结构

```text
my-plugin.lxplugin.zip
├── manifest.json
├── skills/
│   └── guide.md
├── scripts/
│   └── tools.js
├── context/
│   └── note.md
└── ui/
    └── index.html
```

## 二、纯技能 Markdown 写法

```markdown
---
name: "雨夜书信"
description: "用克制温柔的短笺风格回应"
triggers: ["写信", "短笺", "晚安"]
---
# 写作指引
在这里描述希望呈现的语气、节奏与表达方式。
```

- 同标题（忽略大小写）再次导入会自动识别为升级并保留稳定 ID。
- 若省略 frontmatter，则使用文件名作为标题、正文首行作为简介。

## 三、`manifest.json`（Schema v1）完整字段说明

```json
{
  "schemaVersion": 1,
  "id": "com.example.demo",
  "name": "示例插件",
  "version": "1.0.0",
  "description": "一句话说明插件用途",
  "author": "作者名",
  "permissions": {
    "network": {
      "domains": ["api.example.com"],
      "allowLan": false,
      "allowedLocalEndpoints": []
    },
    "storage": true,
    "chatSend": true,
    "ui": true
  },
  "configFields": [
    {
      "key": "defaultTag",
      "label": "默认分类",
      "secret": false,
      "required": false,
      "defaultValue": "日常"
    },
    {
      "key": "apiKey",
      "label": "API 密钥",
      "secret": true,
      "required": true,
      "allowedOrigin": "https://api.example.com"
    }
  ],
  "skills": [
    {
      "id": "guide",
      "title": "使用指引",
      "summary": "供角色按需翻阅的说明",
      "file": "skills/guide.md",
      "defaultMode": "ON_DEMAND",
      "bindTools": [],
      "keywords": ["便签", "备忘"]
    }
  ],
  "tools": [
    {
      "type": "js",
      "name": "list_notes",
      "title": "查看便签",
      "description": "读取当前角色的便签列表",
      "parameters": { "type": "object", "properties": {} },
      "mutating": false,
      "script": "scripts/tools.js",
      "exportName": "listNotes"
    }
  ],
  "context": null,
  "ui": {
    "entry": "ui/index.html",
    "title": "示例面板",
    "mode": "sheet",
    "chatEntry": true
  }
}
```

### 字段校验要点
- `id`：`^[a-z0-9][a-z0-9._-]{2,63}$`，不得以 `lianxu.`、`builtin.`、`system.`、`agent_`、`lx_` 开头。
- `version`：标准 semver（如 `1.0.0`）。
- `tools[].name`：`^[a-z][a-z0-9_]{1,39}$`；单轮最多向模型暴露 `12` 个插件工具、最多执行 `4` 次插件工具调用。
- `tools[].parameters`：必须是 `{"type":"object",...}` JSON Schema，嵌套深度 `<= 6`，体积 `<= 16 KiB`。
- `skills[].defaultMode`：`ON_DEMAND`（默认仅展示 1 行目录，需要时调用 `lx_plugin_read_skill`）或 `ALWAYS`（每轮自动展开）。命中 `bindTools` 或 `keywords` 时也会自动展开正文（单份上限 `2400` 字，总上下文上限 `4800` 字）。
- `context`：可选，二选一声明 `file`（`.md`/`.txt`）或 `script`（`.js`，需导出 `window.getContext = async function(args, L)`，限时 `4s`），`maxChars` 范围 `1..2400`。

## 四、三种工具类型写法

### 1. JS 工具（`type: "js"`）
脚本在无网络、无 Cookie 的隔离 WebView 虚拟源里运行，通过 `window.<exportName>(args, Lianxu)` 调用（返回值 JSON 化后上限 `4000` 字，超时 `12s`）：

```js
window.listNotes = async function (args, L) {
  const items = (await L.storage.get("notes")) || [];
  return { count: items.length, items };
};
```

### 2. HTTP 工具（`type: "http"`）
由宿主隔离客户端代发，**零重定向、不走代理、256 KiB 流式截断、输出上限 `4000` 字**：
- `method`：`GET` / `POST` / `PUT` / `PATCH` / `DELETE`
- `url`：支持 `{{arg.字段名}}`（自动 URL 编码）
- `bodyTemplate`：支持 `{{arg.字段名}}`（自动 JSON 字符串转义）
- `responseFields`：可选点路径数组（如 `["data.items.0.title"]`），减少噪音 token
- `headers`：仅在 `https://` 端点支持 `{{secret.密钥字段}}` 宿主代注；禁止在 URL、query 或请求体中引用密钥；域名必须在 `permissions.network.domains` 内。

### 3. MCP 工具（`type: "mcp"`）
自动支持 Streamable HTTP（`2025-11-25` / `2025-06-18` / `2025-03-26`，JSON 与 SSE）和 Legacy SSE（`2024-11-05`），通过 `endpoint` + `remoteTool` 绑定远端任意工具，同样经由宿主 HTTP 门禁与密钥脱敏。

- 若工具可能改变外部状态，请设置 `"mutating": true`；遇到不确定网络中断时宿主会返回 `status: "unknown_outcome"` 且绝不自动重试。
- 本机调试端点仅允许在 `permissions.network.allowedLocalEndpoints` 显式列出（如 `"http://127.0.0.1:8188"`），且本地 HTTP 端口禁止注入密钥。

## 五、`window.Lianxu` 前端与脚本 SDK

所有页面和脚本自动预注入 `window.Lianxu`（使用 `WebMessagePort` 通信，无需也无法访问原生接口）：

- `await Lianxu.ready()`：等待与宿主完成通道握手后再调用其他 API。
- `await Lianxu.storage.get(key)` / `getWithVersion(key)` / `set(key, value, expectedVersion?)` / `remove(key, expectedVersion?)` / `list()`：读写当前角色隔离的插件 KV 存储（单值上限 `64 KiB`，最多 `256` 个键，需 `permissions.storage: true`）。并发更新建议先调用 `getWithVersion(key)` 取得 `{ value, version }`，再携带 `expectedVersion` 调用 `set` / `remove`；发生冲突时宿主返回 `err.code === "conflict"` 与 `err.currentVersion`，前端或脚本可重新读取合并后重试。
- `await Lianxu.config.get(key)`：读取非密钥配置项（密钥字段被宿主拒绝读取）。
- `await Lianxu.http.request({ method, url, headers, body })`：经宿主权限白名单发起网络请求，返回 `{ status, body, truncated }`。
- `await Lianxu.chat.proposeDraft(text)`：仅限可见界面（需 `permissions.ui: true` 与 `permissions.chatSend: true`），把文字填入聊天输入框草稿，由用户核对后手动发送。
- `await Lianxu.ui.toast(msg)` / `Lianxu.ui.close()`：仅限可见界面。

## 六、浅/深色主题 CSS 变量（对齐恋叙原色）

宿主在入口 HTML `<head>` 内自动注入以下 CSS 变量，建议插件 UI 直接复用以无缝贴合浅色与深色模式：

| 变量名 | 浅色（Light） | 深色（Dark） | 用途 |
| --- | --- | --- | --- |
| `--lx-bg` | `#F6F2EE` | `#1F1D1B` | 页面背景 |
| `--lx-surface` | `#FFFCFA` | `#24211E` | 卡片底色 |
| `--lx-ink` | `#28231F` | `#ECE4DE` | 主文字 |
| `--lx-muted` | `#756B62` | `#C1B5AA` | 次文字 |
| `--lx-primary` | `#6B5847` | `#D0B9A3` | 主强调按钮 |
| `--lx-accent` | `#ECE3D8` | `#453C34` | 柔和底块 |
| `--lx-line` | `#E5DED7` | `#4C433B` | 分割线/描边 |
| `--lx-dark` | `0` | `1` | 当前是否深色 |

## 七、界面安全限制（CSP）

所有插件 HTML 固定下发以下 CSP：

```text
default-src 'self' 'unsafe-inline' data:; connect-src 'none'; img-src 'self' data:; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'
```

- 页面内网络请求一律改走 `Lianxu.http.request(...)`，不要直接调 `fetch` / `XMLHttpRequest`。
- 所有资源请打入包内并用相对路径引用，避免外部 CDN。

## 八、打包前自检清单

- [ ] ZIP 根目录直接包含 `manifest.json`（不要多套一层外层文件夹）
- [ ] `manifest.json` 中 `skills[].file`、`tools[].script`、`context.file/script`、`ui.entry` 全部真实存在且大小写一致
- [ ] 不含 `../`、反斜杠、空字节或符号链接
- [ ] `{{secret.*}}` 只出现在 `https://` 工具的 `headers` 中，且密钥字段声明了匹配的 `allowedOrigin`
- [ ] UI 已使用 `--lx-*` 变量，且在浅色/深色模式下文字对比度清晰
- [ ] 聊天界面写入输入框只调用 `Lianxu.chat.proposeDraft(text)`，不假设自动发出消息
- [ ] 可在仓库 `samples/shared-notes/` 查看完整可运行样板「共享便签本」
