# CognitaNexus DESIGN.md（基于 Perplexity 设计语言适配）

> 参考来源：`awesome-design-md/design-md/perplexity/DESIGN.md`（`analyzedBy: getdesign.md`, `https://getdesign.md/license`）
>
> 本文档定义 **CognitaNexus 学术成果分享平台** 的统一视觉与交互规范，供前端开发与 AI 智能体在新增或改版页面时直接遵循。

---

## 1. 核心设计理念

- **定位**：克制、高可信度的**学术知识检索与研究工作台**，不是消费级营销官网。
- **画布与层次**：以近白画布（`#fbfbfb` / `#ffffff`）为底，使用 `1px` 细线（`#d7dbdd` / `#eaeced`）与轻度灰阶填充区分区域，避免重阴影与多层浮起卡片。
- **文字优先**：以深青墨色（`#0b2833`）替代纯黑，提升长篇摘要与文献列表的阅读舒适度。
- **色彩克制**：主操作按钮使用石墨深灰（`#252525`），青色强调色（`#016a71` / `#dbeaea`）仅用于激活态、引用角标与关键徽章，禁止大面积渐变或装饰性彩色斑块。

---

## 2. 色彩系统（Design Tokens）

### 2.1 基础画布与文字
| Token | 色值 | 用途 |
| --- | --- | --- |
| `--cn-canvas` | `#fbfbfb` | 页面主背景画布 |
| `--cn-surface` | `#ffffff` | 文献卡片、详情面板、检索框底色 |
| `--cn-surface-subtle` | `#f3f3f3` | 左侧导航栏、次级区块、表格表头底色 |
| `--cn-surface-tonal` | `#ebebeb` | 次级按钮、悬停态、标签底色 |
| `--cn-ink` | `#0b2833` | 主标题、文献标题、核心正文 |
| `--cn-ink-muted` | `#475d65` | 作者列表、机构、期刊年份、摘要正文 |
| `--cn-ink-subtle` | `#839297` | 辅助说明、占位符、时间戳 |
| `--cn-hairline` | `#d7dbdd` | 面板主分割线、输入框边框 |
| `--cn-hairline-soft` | `#eaeced` | 列表项内部分割线 |

### 2.2 交互与强调色
| Token | 色值 | 用途 |
| --- | --- | --- |
| `--cn-primary` | `#252525` | 主要提交按钮（检索、认领提交、保存） |
| `--cn-on-primary` | `#fbfbfb` | 主按钮文字 |
| `--cn-accent` | `#016a71` | 激活导航、链接悬停、引用角标、选中态 |
| `--cn-accent-bright` | `#32b8c6` | 深色元素或图表高亮 |
| `--cn-accent-tint` | `#dbeaea` | 学科/关键词选中态、轻量提示徽章底色 |

### 2.3 业务语义色（仅用于真实状态与数据性质，禁止装饰）
| Token | 色值 | 适用场景 |
| --- | --- | --- |
| `--cn-positive` | `#016b1d` | 审核通过、已认领、`REAL` 真实数据标记 |
| `--cn-negative` | `#a23544` | 撤稿告警、审核驳回、错误提示 |
| `--cn-warn` | `#8a5a08` | 更正/关注告警、`MIXED` 混合数据、待治理积压 |
| `--cn-simulated` | `#6b3a8f` | `SIMULATED` 合成/演示数据标记 |

---

## 3. 字体排版规范

- **衬线体（学术标识）**：`Georgia, 'Songti SC', 'Source Han Serif SC', 'Noto Serif SC', serif`
  - **用途**：页面主标题（`28px–36px`）、**文献/成果标题**（`18px–22px`）、详情页摘要导读。
- **无衬线体（界面与正文）**：`system-ui, -apple-system, 'PingFang SC', 'Microsoft YaHei', sans-serif`
  - **用途**：导航、筛选器、按钮、作者与机构元信息、表格内容。
  - 字号阶梯：正文 `14px–16px`（行高 `1.5`）、辅助信息 `13px`、标签/脚注 `12px`、微标 `11px`。
- **等宽体（技术与引用标识）**：`ui-monospace, SFMono-Regular, Menlo, Consolas, monospace`
  - **用途**：DOI、BibTeX 引用键、任务 ID、统计数字（配合 `tabular-nums` 对齐）。

---

## 4. 间距、圆角与布局结构

- **间距阶梯**：`4px` / `8px` / `12px` / `16px` / `24px` / `32px`。
- **圆角**：
  - 标签/引用角标：`4px–6px`
  - 常规按钮/输入框/表格容器：`8px`
  - 文献卡片/面板：`12px`
  - 核心检索框（Composer）：`16px–20px`
  - 胶囊筛选/状态徽章：`9999px`
- **全局布局骨架**：
  1. **左侧固定窄导航栏**（`220px–240px`，桌面端可折叠，移动端收为抽屉）：分为「发现（首页/检索/热点/主题/机构/网络）」「学者工作台（门户/认领/投稿/收藏/通知）」「治理与运维（审核/采集/引用/审计/系统）」三组。
  2. **主内容区**：最大阅读宽度 `960px–1120px`（列表与详情页保持舒适阅读行宽），管理后台宽表可扩展至 `1280px`。

---

## 5. 关键页面应用规则

1. **首页与检索页（`HomeView` / `SearchView`）**：居中大检索框（`20px` 圆角、`1px` 细线边框、无重阴影）+ 顶部/左侧分面筛选胶囊；检索结果以左文右指标的清晰条目展示，禁止无意义背景图。
2. **成果详情与引文（`AchievementDetailView` / `CitationOpsView`）**：衬线体展示论文标题，紧跟作者认领状态与数据性质徽章（`REAL/SIMULATED/MIXED`），引文导出区用等宽字体并提供一键复制与明确告警条。
3. **学者主页与合作网络（`ScholarDetailView` / `NetworkView`）**：顶部学者档案卡保持留白，网络图谱画布使用浅白底 + 深青节点高亮（`#016a71`），路径逐跳证据以细线时间轴/列表呈现。
4. **管理与治理后台（`GovernanceView` / `ReviewView` / `IngestionView` / `OpsView`）**：统一使用 `1px` 边框表格、`tabular-nums` 指标列与语义色徽章，保持与前台一致的浅色专业感。

---

## 6. 并行开发 CSS Token 与基础组件 Class 契约（Day-1 防冲突约定）

为保证两位前端成员从第一天起**完全并行**、互不阻塞，统一约定以下 CSS 变量名与基础类名；在 `styles.css` 落地前即可直接在各 View 中使用这些变量名：

```css
:root {
  /* 画布与线条 */
  --cn-canvas: #fbfbfb;
  --cn-surface: #ffffff;
  --cn-surface-subtle: #f3f3f3;
  --cn-surface-tonal: #ebebeb;
  --cn-hairline: #d7dbdd;
  --cn-hairline-soft: #eaeced;

  /* 文字 */
  --cn-ink: #0b2833;
  --cn-ink-muted: #475d65;
  --cn-ink-subtle: #839297;

  /* 交互与强调 */
  --cn-primary: #252525;
  --cn-on-primary: #fbfbfb;
  --cn-accent: #016a71;
  --cn-accent-bright: #32b8c6;
  --cn-accent-tint: #dbeaea;

  /* 语义状态 */
  --cn-positive: #016b1d;
  --cn-negative: #a23544;
  --cn-warn: #8a5a08;
  --cn-simulated: #6b3a8f;
}
```

- **通用基础类名约定**：
  - 容器与卡片：`.cn-panel`（白底 + `1px solid var(--cn-hairline)` + `12px` 圆角）
  - 按钮：`.cn-btn-primary`（`--cn-primary` 底）、`.cn-btn-tonal`（`--cn-surface-tonal` 底）、`.cn-btn-outline`
  - 表格：`.cn-table`（`1px` 底边框、表头 `--cn-surface-subtle`、数字列 `font-variant-numeric: tabular-nums`）
  - 状态徽章：`.cn-badge` 配合 `.cn-badge--ok` / `.cn-badge--warn` / `.cn-badge--danger` / `.cn-badge--simulated`

