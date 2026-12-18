# CognitaNexus DESIGN.md（学术成果分享平台视觉规范）

> 参考来源：`awesome-design-md/design-md/perplexity/DESIGN.md`（`analyzedBy: getdesign.md`, `https://getdesign.md/license`）
>
> 本轮配色与排版参考 VibeFather 的《Academic Researcher Website》提示词。
>
> 本文档定义 **CognitaNexus 学术成果分享平台** 的统一视觉与交互规范，供前端开发与 AI 智能体在新增或改版页面时直接遵循。

---

## 1. 核心设计理念

- **定位**：克制、高可信度的**学术知识检索与研究工作台**，不是消费级营销官网。
- **画布与层次**：纸白（`#fafaf7`）铺底，白色承载内容，浅海军蓝填充分组和导航。面板与列表使用细线区分。
- **文字优先**：海军蓝（`#1c2b4a`）用于标题和链接，墨色（`#1f2430`）用于正文，灰蓝用于作者、发表出处和备注。
- **色彩克制**：主操作按钮使用海军蓝和白字，酒红主要用于导航激活、选中筛选、焦点和图谱路径高亮。

---

## 2. 色彩系统（Design Tokens）

### 2.1 基础画布与文字
| Token | 色值 | 用途 |
| --- | --- | --- |
| `--cn-canvas` | `#fafaf7` | 页面主背景画布 |
| `--cn-surface` | `#ffffff` | 文献卡片、详情面板、检索框底色 |
| `--cn-surface-subtle` | `#eef1f7` | 左侧导航栏、次级区块、列表悬停底色 |
| `--cn-surface-tonal` | `#e2e7f1` | 次级按钮、悬停态、标签底色 |
| `--cn-ink` | `#1f2430` | 核心正文 |
| `--cn-ink-muted` | `#5c6472` | 作者列表、机构、期刊年份、摘要正文 |
| `--cn-ink-subtle` | `#666d7a` | 辅助说明、占位符、时间戳 |
| `--cn-hairline` | `#d9d9d2` | 面板主分割线、输入框边框 |
| `--cn-hairline-soft` | `#ebeae4` | 列表项内部分割线 |

### 2.2 交互与强调色
| Token | 色值 | 用途 |
| --- | --- | --- |
| `--cn-primary` | `#1c2b4a` | 标题、链接及主要提交按钮 |
| `--cn-on-primary` | `#ffffff` | 主按钮文字 |
| `--cn-accent` | `#8c1c3e` | 激活导航、链接悬停、引用角标、选中态 |
| `--cn-accent-bright` | `#ad395b` | 深色元素或图表高亮 |
| `--cn-accent-tint` | `#f8edf1` | 学科/关键词选中态、轻量提示徽章底色 |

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
  - **用途**：DOI、BibTeX 引用键、任务 ID。
- **指标数字**沿用系统无衬线，使用 `lining-nums tabular-nums` 对齐。

---

## 4. 间距、圆角与布局结构

- **间距阶梯**：`4px` / `8px` / `12px` / `16px` / `24px` / `32px`。
- **圆角**：
  - 标签/引用角标：`4px–6px`
  - 常规按钮/输入框：`6px–8px`
  - 文献卡片/面板：`8px`
  - 核心检索框（Composer）：`12px`
  - 胶囊筛选/状态徽章：`9999px`
- **全局布局骨架**：
  1. **左侧固定窄导航栏**（`220px–240px`，桌面端可折叠，移动端收为抽屉）：分为「发现（首页/检索/热点/主题/机构/网络）」「学者工作台（门户/认领/投稿/收藏/通知）」「治理与运维（审核/采集/引用/审计/系统）」三组。
  2. **主内容区**：公共发现页容器最大宽度 `1120px`，摘要再按阅读行长限制，管理后台宽表沿用宽版容器。

---

## 5. 关键页面应用规则

1. **首页与检索页（`HomeView` / `SearchView`）**：居中双层检索框和 `1px` 细线边框+ 顶部/左侧分面筛选胶囊；检索结果以左文右指标的清晰条目展示，禁止无意义背景图。
2. **成果详情与引文（`AchievementDetailView` / `CitationOpsView`）**：衬线体展示论文标题，紧跟作者认领状态与数据性质徽章（`REAL/SIMULATED/MIXED`），引文导出区用等宽字体并提供一键复制与明确告警条。
3. **学者主页与合作网络（`ScholarDetailView` / `NetworkView`）**：顶部学者档案卡保持留白，网络图谱画布使用浅色画布和酒红路径高亮，路径逐跳证据以细线时间轴/列表呈现。
4. **管理与治理后台（`GovernanceView` / `ReviewView` / `IngestionView` / `OpsView`）**：统一使用 `1px` 边框表格、`tabular-nums` 指标列与语义色徽章，保持与前台一致的浅色专业感。

---

## 6. 并行开发 CSS Token 与基础组件 Class 契约（Day-1 防冲突约定）

为保证两位前端成员从第一天起**完全并行**、互不阻塞，统一约定以下 CSS 变量名与基础类名；在 `styles.css` 落地前即可直接在各 View 中使用这些变量名：

```css
:root {
  /* 画布与线条 */
  --cn-canvas: #fafaf7;
  --cn-surface: #ffffff;
  --cn-surface-subtle: #eef1f7;
  --cn-surface-tonal: #e2e7f1;
  --cn-hairline: #d9d9d2;
  --cn-hairline-soft: #ebeae4;

  /* 文字 */
  --cn-ink: #1f2430;
  --cn-ink-muted: #5c6472;
  --cn-ink-subtle: #666d7a;

  /* 交互与强调 */
  --cn-primary: #1c2b4a;
  --cn-on-primary: #ffffff;
  --cn-accent: #8c1c3e;
  --cn-accent-bright: #ad395b;
  --cn-accent-tint: #f8edf1;

  /* 语义状态 */
  --cn-positive: #016b1d;
  --cn-negative: #a23544;
  --cn-warn: #8a5a08;
  --cn-simulated: #6b3a8f;
}
```

- **通用基础类名约定**：
  - 容器与卡片：`.cn-panel`（白底 + `1px solid var(--cn-hairline)` + `8px` 圆角）
  - 按钮：`.cn-btn-primary`（`--cn-primary` 底）、`.cn-btn-tonal`（`--cn-surface-tonal` 底）、`.cn-btn-outline`
  - 表格：`.cn-table`（`1px` 底边框、浅海军蓝悬停态、数字列 `font-variant-numeric: tabular-nums`）
  - 状态徽章：`.cn-badge` 配合 `.cn-badge--ok` / `.cn-badge--warn` / `.cn-badge--danger` / `.cn-badge--simulated`

---

## 7. 「去土味」视觉升级六条铁律（2026-12-06 专项修正，全员必守）

针对现有前端“新旧样式缝合、老宋体锯齿、字符图标廉价、首屏双搜索框堆砌”的问题，后续改版必须严格执行以下 6 条规则：

1. **彻底移除 `SimSun`（老宋体），重构高质感字体层级**
   - 严禁在 `--serif` 中回退到 Windows 点阵感 `SimSun`；统一改为 `'Newsreader', 'Source Serif 4', Georgia, 'Noto Serif SC', 'Source Han Serif SC', 'Songti SC', 'PingFang SC', 'Microsoft YaHei UI', sans-serif`。
   - 首页主标题用 `30px–42px`、字重 `600`。公共页一级标题用 `26px–34px`，文献条目用 `18.5px–19px`，正文用 `14.5px–15px`。
2. **禁用 Unicode 杂符充当图标，全站统一线性 SVG 图标**
   - 删除侧边栏与按钮中的 `◎ ❖ ⌕ ◈ ▤ ☍ ◔ ⚙` 等基线不一的特殊字符，统一使用 `<CnIcon>` 组件（`16px–18px`、`1.5px` 描边、圆角端点，对齐 Perplexity / Lucide 极简风）。
3. **首屏单焦点留白与真·双层 Composer 检索台**
   - 首页（`/`）只显示正文的检索框，首屏按视口保留 `32px–64px` 的段落间距。
   - 检索框必须做成**双层圆角容器**（`12px` 圆角和 `1px` 边框）：上层为无边框宽敞输入区，下层左放模式/年份轻量胶囊（「搜成果 / 语义探索 / 搜学者」），右放 `36px` 海军蓝箭头提交按钮。
   - 移除首页生硬的长段“口径免责声明”与内联原生输入框，改为简练研究引导语 + 4～6 个热门学科/示例检索胶囊；顶栏全宽黄/红状态横幅收敛为右上角轻量状态胶囊（Popover 查看修订水位详情）。
4. **清理“2010 教务后台风”灰头卡片与粗顶边线**
   - 废弃旧 `.panel-head` 的灰底条与 `.metric` 顶部的 `2px` 粗灰线；所有卡片统一为白底、细线和 `8px` 圆角，内边距 `16px–24px`，标题与副标题在卡片内自然留白排列。
5. **导航栏降噪与搜索入口收口**
   - 将 `/indexed`（Kùzu 高速/向量检索）融合进统一的「成果检索」页模式切换，不再在左侧挂两个令人困惑的搜索菜单；
   - 左侧栏默认仅平铺「发现」与「学者工作台」，将 9 个治理/运维入口收纳进可折叠（或仅管理员展开）的「治理与运维」分组。
6. **现代无竖线数据表格与统一空态**
   - 后台列表页去除密集方框感：采用静音小字号表头（`12px`、`#5c6472`）、行间 `1px` 细线、行高 `44px–52px`、浅海军蓝悬停态（`#eef1f7`）与 `tabular-nums` 对齐数字；空态统一采用柔和线性 SVG 图标 + 简明引导语。


