# 原告 / 被告 稳定提取方案（评审稿）

> 目标：在**不改动现有抽取主流程**的前提下，为法院诉讼档案卷宗稳定产出「原告」「被告」两项卷级要素，
> 并让它们在卷级目录、RCP 对外接口返回值、定制接口字段组合（`{原告}` / `{被告}`）中都能直接使用。
>
> 本文档为方案评审稿，评审通过后再实施。涉及仓库：`ruyi-aimp`（抽取）、`OpenRefine/FilesExtension`（卷级汇总与列）、
> `ruyi-capability-platform`（模板默认项与对外接口）。

---

## 一、现状梳理（原告/被告在链路中走到了哪一步）

### 1.1 页级抽取（ruyi-aimp）

- 提示词第 7 条「当事人」**刻意只取姓名本身**，并明确要求剥掉「原告 / 被告 / 上诉人 / 被上诉人」等诉讼地位字样；
  页面上只有称谓没有姓名时留空。因此**页级 LLM 输出天然不含角色**（这是既有设计，不能直接改）。
- 角色信息的现有来源是 `pipeline_manager._fill_party_roles()`（纯规则，非 LLM）：
  - 触发条件：仅「卷宗封面」——页号 ≤ 3 且命中 ≥4 个封面栏目标签（`_COVER_LABELS`）；
  - 做法：对 OCR 全文跑正则 `_PARTY_ROLE_PATTERN`（`(原告|被告|上诉人|被上诉人|申请人|被申请人|第三人)\s*[:：]\s*(姓名片段)`）；
  - 产物：页级结果里追加内部键 `party_roles`（JSON 字符串，confidence 0.9），**不落任何数据列**
    （`BatchExtractionCommand` 明确「不追加列名未知的键」）。
- 结论：**随案卷宗（未整理、无封面）拿不到 `party_roles`**；封面缺失时整卷无角色来源。

### 1.2 卷级分件（OpenRefine FilesExtension）

- `BatchExtractionManager.firstPartyRoles(pageValues)` 取页级 `party_roles` 第一个非空值；
- 仅用于 `_party_side()` 区分「原告身份证明 / 被告身份证明」等按方成件的场景，**不参与卷级要素汇总**。

### 1.3 卷级汇总（BatchExtractionManager.VolumeSummary）

- 只累加 `ExtractionTemplate.VOLUME_LEVEL_ELEMENT_KEYS` 里的 7 个键：
  `anyou`、`dangshiren`、`shenji`、`jiean_fangshi`、`baoguan_qixian`、`miji`、`kaifang_zhuangtai`；
- `party_roles` 不在其中，**卷级行没有原告/被告的数据来源**。

### 1.4 对外接口（ruyi-capability-platform）

- 卷级行通过 `ExtractionService.volumes()` 原样回传（OR `extraction-result` 的列名 → 行值）；
- `TitleRenderer` **已经实现** `{原告}` / `{被告}`：
  - `{原告}` → `volume.get("原告")`，`{被告}` → `volume.get("被告")`；
  - `{当事人}` 还会用件级「责任者」就近匹配卷级原告/被告名单，拼成「原告+姓名」；
- `TitleDecomposer` 反算同样接收卷级行，可识别卷级变量；
- 但**卷级行当前不存在「原告」「被告」两列**，所以这两个变量恒为空。

### 1.5 缺口归纳

| 缺口 | 表现 |
|---|---|
| G1 触发面太窄 | `party_roles` 只在封面抽，随案卷/无封面卷永远为空 |
| G2 正则覆盖不足 | 只认「角色:姓名」；「原告郭长海」这类无冒号栏、或角色与姓名换行的情况漏掉 |
| G3 卷级无聚合 | 即使页级抽到 `party_roles`，卷级汇总也不读，卷级行无列 |
| G4 接口无值 | `{原告}`/`{被告}` 已支持但取不到值 |

---

## 二、规则可行性结论（实测）

### 2.1 实测方法

对 `g:\workshop\mock-data-gen\test\digest_real_*.json`（9 卷逐页 OCR 文本）统计：
行首角色词 + 冒号/空格 + 短姓名片段（≤30 字、剔除代理人/法定代表人/辩护人等行）的命中情况。

### 2.2 实测结果

| 卷 | 页数 | 命中页 | 角色行 | 角色分布 | 主要命中件 |
|---|---|---|---|---|---|
| 0158（二审·随案） | 61 | 2（3%） | 7 | 上诉人4 / 被上诉人3 | 民事上诉状、调解笔录 |
| 0241（二审·完整） | 61 | 2（3%） | 7 | 上诉人4 / 被上诉人3 | 民事上诉状、调解笔录 |
| 0287（二审） | 48 | 7（15%） | 23 | 上诉人14 / 被上诉人8 / 被告1 | 庭审笔录、原审判决书、上诉书、宣判笔录 |
| 0316（二审·举证卷） | 105 | 9（9%） | 25 | 上诉人14 / 被上诉人9 / 被告1 / 申请人1 | 庭审笔录、原审判决书、上诉书、仲裁裁决 |
| 0852（二审·改判） | 106 | 9（8%） | 25 | 同上 | 同上 |
| 1638（一审·调解） | 41 | 4（10%） | 8 | 原告3 / 被告5 | 民事起诉状、民事调解书、结案登记表 |
| 1836（一审） | 51 | 4（8%） | 8 | 原告3 / 被告5 | 民事起诉状、民事判决书、结案登记表 |
| 2158（一审） | 51 | 4（8%） | 8 | 原告3 / 被告5 | 民事起诉状、民事判决书、结案登记表 |
| 4821（一审） | 52 | 9（17%） | 29 | 原告12 / 被告17 | 庭审笔录、民事起诉状、判决书、宣判笔录 |

### 2.3 结论

1. **每卷都能命中角色栏**，一次命中即可确定整卷双方名单（角色栏是同一批名字重复出现）。
2. 角色栏集中在「起诉状 / 上诉状 / 判决书 / 调解书 / 结案登记表 / 庭审·宣判·调解笔录」等**必有文种**上，
   不依赖模型判断，OCR 文本即可正则召回。
3. 一审卷稳定产出「原告 / 被告」；二审卷稳定产出「上诉人 / 被上诉人」。
4. 因此 **规则路径可行，且不需要改 LLM 提示词**。真正要补的是「触发面」「正则覆盖」「卷级聚合」三处。

> 备注：0158 / 0241 的原审判决书页未进入命中件列表（该页角色行存在缩进/折行），但上诉状已稳定命中，
> 说明「每卷至少一处命中」的结论成立；扩展规则时需把「行首缩进 ≤ 2 空格」和「角色与姓名折行」一并纳入。

---

## 三、推荐方案（方案 A：纯规则，零提示词改动）

### 3.1 AIMP：把 `party_roles` 从「仅封面」扩到「角色栏页」

改造点集中在 `pipeline_manager._fill_party_roles()` 与调用点（`_fill_special_page_title`），**不改提示词、不改请求结构、不改页级输出列**。

**触发策略（最终实现口径，2026-11-02）**

- 保留封面路径（最高优先，命中即 `party_roles`，confidence 0.95）；
- 新增「文书首部角色栏」路径（任意页，confidence 0.85），逐行解析，满足全部条件才采信：
  1. 角色词位于**行首**或**紧挨分隔符**（`，,；;、` 或空格），正文里的「本院认为，原告…」不算；
  2. 角色词后紧跟 `：`/`:`（**冒号形式**，任意页可用）；
  3. **无冒号形式仅封面放行**（封面可能写成「原告 郭长海」）——文书正文里没有冒号的角色词
     一律不采信，避免「原告郭长海不服本院判决」被当成角色栏；
  4. 行长度 ≤ 80 字、单个姓名 token ≤ 20 字；
  5. **笔录 / 质证 / 核对 / 证据 / 清单 / 送达回证 / 发票 / 缴款 / 收据 / 身份证 /
     营业执照 / 执业证** 类页面**整页跳过**：这些页面的行首角色词是「发言人标记」或证据陈述，
     取值不是姓名（评审稿曾把笔录列入白名单，实测会大量误抽，最终改为整页跳过）；
  6. 姓名 token 按分隔符（`、，,；;：: 空白`）逐个校验：丢掉含数字/日期、性别/住址/证件等
     描述性片段（`出生/公民身份/身份号码/住所/住址/户籍/性别/年龄/工作单位/职务/律师/委托/代理/汉族/民族/法定代`）、
     陈述性用语、动词连接词（`诉称/辩称/不服/提交/认为/上诉/申请/本院/依法/判决/…/与/及/等`）
     以及含 `。！？《》()（）` 的片段。
- 括注别名同时记入一个角色：`上诉人（原审原告）：袁连顺` → `上诉人` 与 `原审原告` 都记；
  括注不在角色词表（如「委托代理人」）时只记主角色。

**角色词表**

```
原审原告 / 原审被告 / 被申请执行人 / 申请执行人 / 被上诉人 / 被申请人 / 被执行人 /
反诉原告 / 反诉被告 / 公诉机关 / 上诉人 / 申请人 / 自诉人 / 被害人 / 被告人 / 第三人 /
原告 / 被告
```

**跨页合并**

- AIMP 侧**不做跨页合并**：每页产出自己的 `party_roles`（页级内部键，JSON 字符串，
  `confidence` 封面 0.95 / 文书首部 0.85），由 OpenRefine 卷级汇总跨页/跨件归并（见 §3.2）。
  这样同一件内多份文书（判决书＋送达回证）各自的角色栏都能进入候选页，召回更完整。

**零提示词增量机制**

- `ruyi-capability-platform` 的模板 `customElements` 里的 key 会被注入 AIMP 提示词，
  若直接加 `yuangao` / `beigao` 会新增 LLM 输出要求；
- 因此把这两个 key 加入 `src/processors/extraction_processor.py` 的
  `RULE_INFERRED_ELEMENTS = ('shenji', 'yuangao', 'beigao')`：AIMP 在构造「附加要素」清单与
  期望输出键时**剔除**它们，既不进提示词、也不占 decode token；
- 页级结果里同时**不写** `yuangao` / `beigao`（只写内部键 `party_roles`），
  卷级两列完全由 OpenRefine 汇总产出。

**成本**：纯正则，逐页 O(文本行数)，无 LLM 调用、无 token 增长；对既有页级字段零影响。

### 3.2 OpenRefine：卷级聚合与新增两列

**聚合输入**

- 页级 `party_roles`（AIMP 逐页产出，这里按件扫描**全部页候选**后跨页/跨件归并）；
- 件级最终 `dangshiren`（已过围栏、已做错别字归并、题名/责任者已定稿）。

**聚合规则（最终实现口径）**

0. **累加时机**：`VolumeSummary.add()` 里在卷级要素循环之前单独调用 `collectPartyRoles(values, candidates)`；
   解析的是**该件的全部页候选**（`candidates["party_roles"]`），不是件级合并后的单一值——
   件级合并只保留置信度最高那一页，会漏掉一件内多份文书的角色栏。
   每个姓名按「姓名 → 出现过的件序号集合」记录（同一件多页只算一件）。
1. **每列只取第一个非空角色**的名单（按 §3.4 的角色顺序，保序），**不跨角色并集**：
   二审卷的「上诉人」可能原本是被告，与「原审原告」并成一列会把双方混起来。
2. 名字格式复用件级规范化：全角逗号分隔、去重保序。
3. 同一名字同时落在原告 / 被告两侧：比较它在两侧角色集合里**出现过的件数**，
   **>（严格大于）**对方才保留，平票两列都丢（宁空勿错），并记 info 日志。
4. **与件级最终当事人名单交叉校验**（`keepKnownParties`）：

   - 卷级 `partyNames` 整卷为空 → 不校验，角色栏就是唯一来源；
   - 姓名精确命中 → 采用；
   - 否则只在「等长且编辑距离 = 1」的近邻里找：**唯一近邻**按名单正字替换（手写材料错字），
     多个近邻或无匹配 → 丢弃（防 OCR 幻觉/正文误抽）。
5. 整卷一个角色都判不出时：该列留空（不臆造），走 `missingFields` 语义。

**来源页定位**

- 角色栏是页级内部键、不在卷级要素清单里，来源页登记在 `party_roles` 名下
  （`collectElementPages("party_roles", name, candidates, name)`，按「候选取值包含该姓名」筛选）；
- `pageSourcesFor("yuangao"/"beigao")` 回落到 `party_roles` 取值，并按全角逗号拆成多个姓名
  逐个合并去重，使卷级两列单元格可点击定位到角色栏所在页。

**列定义**

- `ExtractionTemplate.VOLUME_LEVEL_ELEMENT_KEYS` 增加 `yuangao`、`beigao`；
- `VOLUME_SUMMARY_COLUMNS` **不动**（要素列由模板 `customElements` 动态生成，新 key 自动出列）；
- `VolumeSummary` 增加两个聚合字段与来源页收集（复用 `collectElementPages`，
  按「名字包含」匹配页级候选），使卷级「原告 / 被告」单元格可点击定位到角色栏所在页。

**件级归属（统一逻辑，2026-11-02 追加）**

卷级名单定稿后，再给**每一件**算出该件自己的「原告」「被告」，供件题名格式化与按件区分使用
（询问笔录等每位当事人单独一份的材料因此能逐件区分）：

- 件内「出现过的姓名」来源三处：件级 `dangshiren`、该件各页级 `dangshiren` 候选、
  该件各页 `party_roles` 角色栏姓名；
- 与卷级最终名单**求交**（`piecePlaintiffs = 件内姓名 ∩ 卷级原告`，被告同理），顺序沿用卷级名单顺序；
- 卷级名单为空时件级也留空，不臆造；
- 件级两列为空是正常结果（本件与该角色无关），**不进 `missingFields`**；
- 落列 key：`piece_yuangao` / `piece_beigao`（件级要素，进 `sheet=inner`），
  只有模板登记了这两项才建列；旧项目/旧模板行为不变；
- `applyPiecePartyColumns` 在 `rebuildVolumeSummary` 写完卷级行后按件行号回填；
  件行号由 `writePieceRow → accumulateVolumeSummary → VolumeSummary.add(..., rowIndex)` 贯通。


**模板默认项**

`ruyi-capability-platform/src/main/resources/template-defaults/extraction-default.json`
的 `customElements` 增加两项（默认 include）：

```json
{ "name": "原告", "key": "yuangao", "action": "include",
  "description": "提取原告（或原审原告/上诉人）姓名或名称，多个用全角逗号分隔" },
{ "name": "被告", "key": "beigao", "action": "include",
  "description": "提取被告（或原审被告/被上诉人）姓名或名称，多个用全角逗号分隔" }
```

> 说明：`dangshiren` 的 description 里「并注明诉讼地位」与现行提示词（剥角色）不一致，本次不动，
> 只在原告/被告两项上明确角色口径。

### 3.3 接口返回与定制字段组合

**对外返回值**

- 卷级行（`sheet=volume`）自动多出 `"原告"`、`"被告"` 两列，值即上述聚合结果（全角逗号分隔）；
- 模板登记 `piece_yuangao` / `piece_beigao` 时，件级行（`sheet=inner`）多出 `"原告"`、`"被告"`
  （件内当事人与卷级名单求交，见 §3.2）；未登记时件级结构不变；
- 卷级空值走既有 `missingFields`（`[{key,name}]`）语义，不视为抽取失败；件级空值不进 `missingFields`。

**定制字段组合**

- `TitleRenderer` 的 `{原告}` / `{被告}` 在件级规则中**件级列优先、卷级兜底**，
  卷级规则仍取卷级列；列一出现即生效；
- `{当事人}` 的「责任者就近匹配原告/被告」逻辑同样自动生效（`roleOf()` 已实现）；
- `TitleDecomposer` 反算可继续使用 `volume` 中的新列做锚定；
- 注意既有口径差异：卷级列用**全角逗号**，`TitleRenderer.names()` 输出时统一为**顿号**——
  这是既有行为，本次不改，避免影响现有定制规则输出。

### 3.4 审级 / 案件类型口径映射（关键决策）

| 场景 | 原告列 | 被告列 |
|---|---|---|
| 民事 / 行政 一审 | `原告` | `被告` |
| 民事 / 行政 二审 | 优先 `原审原告`；取不到时用 `上诉人` | 优先 `原审被告`；取不到时用 `被上诉人` |
| 刑事自诉 | `自诉人` | `被告人` |
| 刑事公诉 | `公诉机关` | `被告人` |
| 执行 / 其他 | `申请执行人`（无则 `申请人`） | `被申请执行人`（无则 `被执行人`） |

实现为两个集中式常量（在 `BatchExtractionManager.VolumeSummary` 里，按顺序取**第一个非空角色**）：

```java
PLAINTIFF_ROLE_ORDER = [公诉机关, 自诉人, 原告, 原审原告, 上诉人, 申请执行人, 申请人]
DEFENDANT_ROLE_ORDER = [被告人, 被告, 原审被告, 被上诉人, 被申请执行人, 被执行人]
```

调整二审 / 刑事 / 公诉口径时**只改这两个列表**（顺序即优先级），不动抽取与汇总主流程。

- 依据：`party_roles` 的键本身就是角色名，按上表归并即可；
- 二审「上诉人 / 被上诉人」不等于一审的「原告 / 被告」（上诉人可能是原审被告），
  所以优先取原审文书中的角色栏，取不到才退回上诉人称谓，并在日志中留痕。

---

## 四、可选方案 B：提示词搭车（默认关闭，仅作兜底）

> 仅在 A 方案判不出、且业务明确要求「必须有值」时才启用；**默认关闭**，不影响现有响应时间。

**做法**：在同一次当事人抽取里多输出一个键，不新增请求、不新增字段说明：

页级输出 JSON 增加一项：

```json
"party_roles": {"原告": ["姓名"], "被告": ["姓名"]}
```

提示词只在原第 7 条末尾追加一句（约 35 字）：

```
若本页有"原告：/被告："等角色栏，另输出 party_roles（无角色栏时给 null）；只照录栏内姓名，不得从正文推断。
```

**成本评估**

- prefll：约 +35 token（提示词长度增量 <1%）；
- decode：每页多输出约 10–20 token，页均耗时增幅约 1%–3%；
- 风险：模型会从正文「原告称……」推断角色 → 必须复用 A 方案的**行首/短名/白名单校验**，
  校验不过按 null 处理（校验是纯规则，可完全复用）。

**开关**：`party_role_llm_fallback: false`（配置项），A 方案上线后先不做。

---

## 五、兼容性与回归边界

1. **不改抽取主流程**：页级请求/响应结构、件级列、卷级既有 7 个要素的取值逻辑全部不变；
   新增的只是 `party_roles` 的触发面（内部键）与两个卷级要素列。
2. **不改既有当事人语义**：`dangshiren` 仍只存姓名、不带角色、全角逗号；错别字归并与低频去噪逻辑不动。
3. **非诉讼档案不受影响**：`_fill_special_page_title` 已按 `archive_sub_category` 以「诉讼档案」结尾限定；
   其他门类（文书、科技等）走不到 `party_roles` 分支。
4. **存量项目**：模板 `customElements` 已固化在项目 metadata，新建项目才自动带「原告 / 被告」列；
   存量项目不自动加列（不迁移、不重算），避免破坏已验收数据。
5. **回归基线**：0158 / 0241 / 4821 三卷重跑，逐项比对件级题名/页区间/既有卷级要素，
   要求除新增两列外**其余字段零变化**。

---

## 六、实施步骤（评审通过后）

1. **AIMP**
   - `pipeline_manager._fill_party_roles`：触发面扩展为「封面 + 文书首部角色栏页」，加 §3.1 的 6 条约束；
   - 跨页合并与冲突消解；日志记录命中页与丢弃原因；
   - 单测：`test/` 下新增角色栏抽取用例（含正文「原告不服」负例、核对页正例、跨角色冲突）。
2. **OpenRefine**
   - `ExtractionTemplate.VOLUME_LEVEL_ELEMENT_KEYS` 增 `yuangao` / `beigao`；
   - `VolumeSummary` 增聚合、来源页、与件级名单交叉校验；
   - `VolumeSummaryTest` 增原告/被告用例（含缺封面、二审角色、冲突丢弃）。
3. **RCP 平台**
   - `extraction-default.json` 增两项模板默认要素；
   - 验证 `missingFields` 自动包含新列（如实现是从「卷级要素列清单」推导，则无需改代码）；
   - `SSO-Integration-Guide.md` §4.8 卷级要素列表补「原告 / 被告」，
     并说明「上诉人 / 被上诉人」归并口径与空值语义（附加式变更，不升 `api_version`）；
   - `examples/sso-demo` 的 volume 样例暂不补两列（已入库样例是旧项目真实导出；
     新项目响应多出两列，按列名取值即可，README 已写明）。
4. **验证**
   - 三卷回归（0158/0241/4821）＋ `VolumeSummaryTest` ＋ AIMP 单测；
   - 定制接口实测：配置 `{原告}、{被告}` 变量，确认输出与卷级列一致。

---

## 七、决策结论（2026-11-02 已确认）

| # | 决策点 | 结论 |
|---|---|---|
| D1 | 二审 / 刑事的角色口径 | **按 §3.4 映射表归并**：二审优先「原审原告/原审被告」（来源原审判决书等原审文书），取不到再退回「上诉人/被上诉人」；刑事自诉「自诉人/被告人」、公诉「公诉机关/被告人」；执行「申请执行人/被申请执行人」 |
| D2 | 存量项目补列 | **只对新建项目生效**；存量项目不迁移、不重算，避免破坏已验收数据 |
| D3 | LLM 搭车兜底（方案 B） | **暂不做**，保持默认关闭；等真实客户卷宗出现规则判不出的样本再评估 |
| D4 | 卷级列名 | **固定两列「原告」「被告」**；刑事/二审实际角色按 §3.4 归入，接口文档说明口径 |

> 后续调整提示：D1 的映射表是集中式常量（见实施时的角色归并表），二审、刑事、公诉等口径若需调整，
> 只改映射表与接口文档，不动抽取与汇总主流程。

---

## 八、实施记录（2026-11-02 完成）

### 8.1 代码改动清单

| 仓库 / 文件 | 改动 |
|---|---|
| `ruyi-aimp/src/core/pipeline_manager.py` | `_fill_party_roles` 重写为逐行解析；新增 `_parse_role_lines`、`_role_name_tokens`、`_role_markers` 与角色/描述/陈述词表；调用点 `_fill_special_page_title` 先按页题名调一次（`cover=False`），封面分支再以 `cover=True` 调一次（封面置信度 0.95 覆盖） |
| `ruyi-aimp/src/processors/extraction_processor.py` | `RULE_INFERRED_ELEMENTS = ('shenji', 'yuangao', 'beigao', 'piece_yuangao', 'piece_beigao')`，这些 key 不进提示词、不占 decode token |
| `OpenRefine/.../ExtractionTemplate.java` | `VOLUME_LEVEL_ELEMENT_KEYS` 增 `yuangao`、`beigao`；`VOLUME_SUMMARY_COLUMNS` 未动（卷级列由 `customElements` 动态生成） |
| `OpenRefine/.../BatchExtractionManager.java` | `VolumeSummary` 增 `roleNamePieces`、角色顺序常量、`collectPartyRoles`、`parsePartyRoles`、`resolvePartyRoles`、`firstRoleNames`、`rolePieceSet`、`keepKnownParties`、`canonicalPartyName`、`putPartyColumn`；`pageSourcesFor` 回落 `party_roles`；`add()` 中单独累加角色栏 |
| `OpenRefine/.../module/scripts/index/import-from-local-dir.js` | `Refine.EXTRA_ELEMENTS` 增「原告」「被告」两项（默认勾选，提示词为空说明口径） |
| 前端 i18n / 抽取规则对话框 | `el-plaintiff`、`el-defendant`（含 prompt 说明）、`LABELS.yuangao/beigao` |
| `ruyi-capability-platform/.../template-defaults/extraction-default.json` | `customElements` 在「当事人」后增 `yuangao` / `beigao`（include） |
| `ruyi-capability-platform/docs/SSO-Integration-Guide.md` | §4.8 卷级列表与示例补「原告 / 被告」、归并口径表、空值语义；§4.8.1 说明卷级定制规则可引用 `{原告}` `{被告}` |
| `examples/sso-demo/README.md` | 说明新增两列、`missingFields` 语义；样例为旧项目导出（不含两列） |
| `OpenRefine/test/run_batch_extraction.ps1` | `$CourtCustomElements` 增 `yuangao`/`beigao`（直接驱动 OR 的系统测试用；描述留空） |
| `ruyi-capability-platform/.../static/app.js` | 模板编辑界面：`yuangao`/`beigao` 的描述框清空并禁用，占位提示「规则汇总，不调用模型（暂未接线）」 |
| `ruyi-capability-platform/.../customization/TitleRenderer.java` | `{原告}` / `{被告}` 改为**件级优先、卷级兜底**（`firstNames(row, volume, key)`） |
| `ruyi-capability-platform/.../template-defaults/extraction-default.json` | 件级再增 `piece_yuangao` / `piece_beigao`（include，描述留空） |
| `OpenRefine/test/run_batch_extraction.ps1` | `$CourtCustomElements` 再增 `piece_yuangao`/`piece_beigao` |
| `ruyi-aimp/.../extraction_processor.py` | `RULE_INFERRED_ELEMENTS` 增 `piece_yuangao` / `piece_beigao`（同样不进提示词） |
| `OpenRefine/.../BatchExtractionManager.java`（件级归属） | `VolumeSummary` 增 `piecePlaintiffs` / `pieceDefendants` / `piecePagePartyNames` / `pieceRowIndexes`；新增 `collectPiecePageParties`、`resolvePiecePartyColumns`、`pieceHasName`、`applyPiecePartyColumns`；`add()` 增带 `rowIndex` 重载并透传 |

### 8.2 测试

- `VolumeSummaryTest`：新增 6 个用例（一审角色栏、二审原审优先、冲突/未知名丢弃、当事人为空时不校验、卷级页定位、未归并噪声不得放行角色栏），全套通过；
- `ruyi-aimp/test/test_volume_level_element_constraints.py` 第 18 段「角色栏抽取」16 项：全套 155/155 通过。

### 8.4 健壮性补强（2026-11-02）

1. **签名/盖章栏不采信**（AIMP）：`_ROLE_SIGNATURE_PAREN_WORDS = ('签名','签字','签章','盖章','捺印')`。
   `_parse_role_lines` 遇到角色词**紧后括注**含这些词时跳过该标记——落款「被告（签名）：王振华」是签署位，
   不是当事人身份栏。只认紧后 0–12 字括注，所以「被告：王振华（签名）」不受影响。
   - 实测：SZ05-2025-M1-4821 第 27 页（件「协议」）`party_roles` 把法定代表人王振华记成被告，修复后消失。
   - 边界：整卷只有落款签名栏、没有首部身份栏的极端件会漏抽该角色；卷级跨件累积 + 下述第 2 条校验兜底。
2. **交叉校验基线同源**（OpenRefine）：`resolvePartyRoles(knownParties)` 接收 `mergePartyNames` 之后的最终名单，
   `keepKnownParties` / `canonicalPartyName` 不再读未归并的 `partyNames`。此前卷级「当事人」列已按件间重复度
   剔除的单次噪声，仍能作为基线放行角色栏姓名（王振华即由此混入）。名单为空时依旧不校验。
3. **回归（RCP 第三方接口方式，项目 REG-YG3-1102d/1102e）**：4821 被告恢复为「苏州恒盛精密机械有限公司」；
   0158「郭长海，郭秀萍 / 郭秀梅，郭建军」、0241「袁连顺，袁凤莲 / 袁凤仙，袁凤鸣」不变。

### 8.5 原告 / 被告提示词：未接线（重要）

- `RULE_INFERRED_ELEMENTS = ('shenji','yuangao','beigao')`：`extraction_processor` 组装请求时会把这三个 key
  从 elements 列表剔除（L2109）并跳过附加要素清单（L2143），**不进提示词、不占 decode token**。
  因此 `customElements` 里 `yuangao`/`beigao` 的 `description` 只是占位文案，**不会发给模型**。
- 防误解措施：RCP 模板库（`extraction-rules-01`）与内置默认模板 `extraction-default.json` 的这两项 `description`
  已置空；模板编辑界面描述框清空并禁用；`test/run_batch_extraction.ps1` 同步留空。
- 后端不因空描述报错：平台 `saveExtractionTemplate` 不校验 `description`；OR `CustomElementType.validate`
  仅对 `action=adjust` 要求非空；AIMP 直接忽略这两个 key 的描述。
- **以下两段文案仅存档备查，未实施，勿当作已生效提示词**：
  - 原告：由文书首部角色栏纯规则汇总（不调用模型）：一审取「原告」，二审优先「原审原告」、取不到再退回「上诉人」，刑事自诉取「自诉人」、公诉取「公诉机关」；多个姓名用中文全角逗号隔开。
  - 被告：由文书首部角色栏纯规则汇总（不调用模型）：一审取「被告」，二审优先「原审被告」、取不到再退回「被上诉人」，刑事取「被告人」；多个姓名用中文全角逗号隔开。

### 8.6 已知边界（口径约束，不是缺陷）

1. 二审卷若卷内**没有**原审文书（只有上诉状/答辩状），按 D1 退回「上诉人 / 被上诉人」栏目，
   此时「原告」列实际是上诉人——上诉人可能是原审被告，方向可能与真实诉讼地位相反；
2. 整卷当事人抽取为空时，角色栏直接采信、不做交叉校验；
3. 件级「原告」「被告」是**件内当事人与卷级名单的交集**；卷级判错时件级会跟着错（同一口径，不另起判断）；
4. 方案 B（LLM 搭车兜底）未实现，开关不引入。

### 8.7 第三人 / 代理人扩展（2026-11-05）

编目模板需要「第三人{第三人}身份证」「原告{原告}委托{代理人}[律师]执业证」这类题名，
按同一套纯规则口径新增两个字段：

| 字段 | 页级来源（AIMP） | 卷级归并（OpenRefine） | 校验 |
| --- | --- | --- | --- |
| `disanren`（第三人） | 沿用 `party_roles` 的「第三人」键（`_ROLE_ALT` 原生支持） | `THIRD_ROLE_ORDER` | 与卷级「当事人」名单交叉校验（同原被告） |
| `dailiren`（代理人） | 新增独立结果键 **`agent_roles`**：`_ROLE_ALT` 加「委托诉讼代理人/委托代理人/诉讼代理人/代理人/辩护人」，`_fill_party_roles` 把代理人类键从 `party_roles` 剥离 | `AGENT_ROLE_ORDER`（取第一个非空角色） | 不做当事人名单交叉校验；仅长度 2–8、剔除机构后缀、去重 |

关键约束：

- **代理人不能混入 `party_roles`**：下游 `_party_side`、`merge_item_groups` 会遍历
  `party_roles` 全部键判方，律所/代理律师被当成一方会破坏分件；
- 两字段同原被告一样**件级 + 卷级**：件级取「件内出现过的姓名」与卷级名单求交；
- 卷级两列为空时同样进 `missingFields`（新增项目），件级为空是正常结果；
- 「其他诉讼参与人」姓名当前不可得（`_ROLE_ALT` 无证人/鉴定人等词，`dangshiren` 提示词明确排除），
  模板先去掉 `{责任者}` 只出通用件名，需求登记在
  `ruyi-capability-platform/docs/TODO-未实现功能登记清单.md` UNIMPL-006。

## 九、统一实体注册表方案（当事人 / 代理人 / 法院等，2026-12-02 提案）

> 背景：证据清单方别判定、身份证明分件、卷级原被告列、笔录分件等多处各自做「姓名比对」，
> 容忍度与噪声处理不一致；实测同一卷 OCR 错字（「吴敏→员敏」「福建闽建→福建间建」）
> 在一处能纠正、在另一处判不出。用户提出：应为所有当事人（原/被/第三人/上诉人/被上诉人…）
> 与法院等实体建立专门的集合，先按众数收敛出唯一名称，再在唯一名称上「选举」角色。

### 9.1 现状：已有的分散机制

| 位置 | 机制 | 观察范围 | 比对容忍度 |
| --- | --- | --- | --- |
| AIMP `_parse_role_lines` / `_fill_party_roles` | 纯规则解析页首角色栏，写 `party_roles` / `agent_roles`；封面置信度 0.95、文书首部 0.85 | 单页 | 不做跨页归并 |
| AIMP `_party_side` | 页级当事人命中封面名单判方 | 单页 + 封面名单 | `in` 包含比对，无错字容错 |
| OR `VolumeSummary.collectPartyRoles` | 逐件累加角色栏候选，记录「姓名 → 件集合」 | 整卷 | 无 |
| OR `distinctPartyNames` | 有重复时剔除只出现一次的姓名 | 整卷 | 按件计数 |
| OR `mergePartyNames` | 等长、编辑距离 1、**从未同件共现**、取件数多的近邻归并错字 | 整卷 | 仅等长替换 |
| OR `resolvePartyRoles` / `keepKnownParties` | 按角色顺序取第一个非空角色；同名跨列按件数裁决；与卷级当事人名单交叉校验 | 整卷 | 等长编辑距离 1 |
| OR `canonicalPartyName` | 角色栏姓名对齐到卷级名单 | 整卷 | 等长编辑距离 1 |
| OR 证据清单方别链（本轮新增） | 标题 → 提交人栏 → 清单页责任者 → 材料页责任者众数 | 清单 + 材料页 | 4–7 字容 1、8 字以上容 2 |
| RCP `CatalogClassifier` | 按 `party`（原告/被告/第三人）选三级类别 | 单件 | 依赖上游已归一 |

问题不在「没有机制」，而在**同一件事有 4 套姓名归一/容错实现**，且各自只看链路的一段：

1. **容错口径不一致**：`闽建/间建` 在证据清单链能过，在 `_party_side`、`mergePartyNames` 过不了；
2. **候选不共享**：封面角色栏、页级 `dangshiren`、`responsible_party`、证据清单行名各自为政，
   没有一处能看到「这卷出现过哪些姓名、各来自哪页、各出现多少次」；
3. **只收当事人**：法院、检察院、代理机构等机构名没有类型，法院责任者可能被当成一方；
4. **角色只到原/被/第三人/代理人**：上诉人、被上诉人、申请人等仅在归并顺序里出现，未形成实体；
5. **决策不可追溯**：为什么丢了某姓名、为什么判成被告，只散落在不同日志里。

### 9.2 结论：有必要，且可实现

**必要性**：中高。它不新增抽取能力，而是把已有信号集中裁决，直接改善三类已发生的错误：
证据清单类别空/错方、身份证明件并错方、卷级原被告列被噪声污染。
按「先唯一名称、再选角色」的顺序，也比现在「边抽边判方」更稳。

**可行性**：高。所有原始观察都已在链路里产生，OR `VolumeSummary` 又已经按「件」累计过
姓名与来源页，具备做卷级注册表的天然位置；改动可保持现有输出列与 `party_roles` 契约不变。

**边界**：注册表只做「归一 + 选举 + 类型标注」，不替代分件、不改客户词表、不引入 LLM。

### 9.3 方案：`VolumeEntityRegistry`（卷级实体注册表）

#### 9.3.1 数据模型

```
EntityObservation {
  surface      // 原始写法，如「福建闽建第五建筑工程有限公司」「员敏」
  kind         // PERSON | ORG | COURT | PROCURATORATE | UNKNOWN
  source       // COVER_ROLE | PAGE_ROLE | PAGE_PARTY | RESPONSIBLE_PARTY
               // | EVIDENCE_TITLE | EVIDENCE_SUBMITTER | PIECE_TITLE | DOC_HEADER
  pageIndex    // 卷内页序（1-based）
  pieceNo      // 所属件（可空，分件前为空）
  roleHint     // 原告/被告/第三人/上诉人/被上诉人/申请人/代理人/空
  confidence   // 来源置信度（封面 0.95、判决/起诉状 0.9、普通页 0.8、证据行 0.7）
}

CanonicalEntity {
  name         // 规范名（众数代表）
  kind
  aliases      // 归并到它的其他写法（含 OCR 变体）
  observations // 计数、来源分布、出现件集合
  roleVotes    // 角色 → 加权票数（按来源与件去重）
  role         // 选举结果（PARTY 才有）
}
```

#### 9.3.2 归一（先收敛唯一名称）

1. **规范化**：去首尾空白与称谓（原告/被告/上诉人…）、繁转简、统一括号与分隔符；
2. **分组**：同 `kind` 内才允许归并；机构名与自然人名不跨类型；
3. **相似判定**（统一一套，替换现有 4 套）：
   - 精确或包含；
   - 编辑距离：4–7 字容 1、8 字以上容 2；**短人名（2–3 字）不放宽**；
   - **从未同件/同页共现**（兄弟姐妹会并列出现，错字不会）；
4. **代表名选举**：以「件 + 来源权重」计票，不以原始页数计票（避免一份长文书刷票）；
   票数严格最多者当选；平票保留原样、不强行合并（宁空勿错）；
5. 现有 `mergePartyNames` 的「等长替换」规则作为其中一种特例保留，不再单独实现。

#### 9.3.3 角色选举（在唯一名称上选）

1. 角色票 = 该实体在各观察上的 `roleHint`，按来源权重与出现件去重累加；
2. **原审优先**：沿用 `PLAINTIFF_ROLE_ORDER` / `DEFENDANT_ROLE_ORDER`
   （原审原告 → 上诉人；原审被告 → 被上诉人），不另立口径；
3. 同一姓名同时高票落入原告/被告时，按出现件数裁决；仍相同则两列都丢；
4. 选举结果必须与卷级当事人集合一致（`keepKnownParties` 语义并入注册表）；
5. 输出仍为现有 `party_roles` JSON（原告/被告/第三人/代理人键），外部契约不变。

#### 9.3.4 类型标注（法院等）

- `COURT` / `PROCURATORATE` / `ORG` 由「机构后缀 + 来源」判定：
  抬头/落款中的 `XX人民法院`、`XX人民检察院`、`XX公安局` 等；
- 用途一：**防串列**——法院/银行/律所名称不得进入 `party_roles` 的原被告列；
- 用途二：校验法院制作文书的责任者（现在 `extraction_quality` 只做局部检查）；
- 用途三（后续）：为定制字段 `{法院}` 提供稳定取值；本期不新增对外字段。

#### 9.3.5 接入点

| 消费方 | 现在 | 改为 |
| --- | --- | --- |
| OR 卷级原告/被告/第三人/代理人列 | `resolvePartyRoles` + 4 套比对 | `registry.resolveRoles()` |
| OR 证据清单方别 | 标题 → 提交人 → 责任者 → 众数（本轮新增） | `registry.resolveSide(observations)` |
| OR 身份证明/笔录分件 | 传 `party_roles` 给 AIMP | 传注册表归一后的 `party_roles`（含别名） |
| AIMP `_party_side` | 包含比对 | 优先用请求里的规范名与别名表；无别名时退回同一容错函数 |
| RCP 三级类别 | 读 `party` | 不变（上游已归一） |

注册表本身挂在 `VolumeSummary`（卷级汇总）内，分件前用 `bootstrap(pageValues)` 建初版，
分件后补入 `piece/responsible_party/evidence` 观察并 `finalize()`；两阶段共用同一实例。

### 9.4 分阶段实施（每步可独立回归）

| 阶段 | 内容 | 预期影响 |
| --- | --- | --- |
| P0 | 本文档定稿口径与数据模型 | 无代码 |
| P1 | OR 抽出统一 `EntityNameMatcher`（替换 `mergePartyNames` / `canonicalPartyName` / `evidenceSide` 的相似判定） | 行为应基本不变，先跑 4/10 卷回归确认 |
| P2 | OR 新增 `VolumeEntityRegistry`（观察 → 归一 → 角色选举），先只接管卷级原被告列，输出仍走 `party_roles` | 修正错字导致的漏判/错方；输出契约不变 |
| P3 | 证据清单方别、身份证明分件改用注册表 | 清单内类别填充率提升、件不并错方 |
| P4 | 增加 `COURT/ORG` 类型与防串列校验；AIMP 消费别名表 | 法院名不再混入当事人列 |
| P5 | 10/23 卷与 benchmark 回归，补单测（错字、平票、法院名、短人名不误并） | 指标对比，确认无回退 |

### 9.5 风险与约束

1. **误并**：兄弟姐妹/同名不同人只差一字。用「从未同件共现 + 严格众数 + 类型一致 + 平票不动」
   四重约束；仍裁决不了就不合并、不猜角色。
2. **观测偏差**：某来源（如证据清单行名）噪声大。按来源权重计票，且角色票按件去重，不按页数。
3. **性能**：单卷候选姓名通常 < 50，两两比对可忽略；不做全库索引。
4. **兼容**：`party_roles` JSON、卷级列名、件级列均不变；新增的注册表明细只进项目 metadata
   （调试用），不升 API 版本。
5. **不做**：不改客户词表、不新增对外字段、不引入 LLM、不改变「宁空勿错」的总原则。

### 9.6 验收标准

- AH01「员敏/吴敏」、FJ01「闽建/间建」两类 OCR 错字：证据清单类别正确、卷级原被告列正确；
- 短人名（2–3 字）不因容错被误并；兄弟姐妹并列出现时不合并；
- 法院/银行/律所名称不出现在原告/被告/第三人列；
- 4 卷与 10 卷回归的分件边界、四级题名指标不低于当前基线（PDA 0.8511 / 边界 F1 0.9115）；
- 平票、无候选时输出为空，并能在项目 metadata 中看到「为何留空」。

### 9.7 先行落地（2026-12-02，注册表的最小可用部分）

在正式建 `VolumeEntityRegistry` 前，先落地了「全卷角色栏聚合」这一最关键的能力，
用于证据清单方别判定：

- `BatchExtractionManager.aggregatedPartyRoleMap(pageValues)`：逐页解析 `party_roles`，
  按「姓名 → 方别 → 出现页数」计票，同名跨方平票视为歧义；角色名按
  `PLAINTIFF/DEFENDANT/THIRD_ROLE_ORDER` 归一到原告/被告/第三人；
- 证据清单方别链改为：标题 → 提交人栏 → 清单页责任者比对**全卷聚合名单** →
  材料页责任者众数 → 所属件方别；
- 责任者比对抽为 `samePartyName`：4–7 字容 1 字、8 字以上容 2 字，短人名不放宽；
- 实测修复：HN02 封面漏被告公司（只在判决书/答辩状角色栏出现）导致被告清单被判成原告；
  FJ01「闽建/间建」OCR 错字导致判不出方别。

后续 P1–P4 再把该聚合逻辑收敛为独立注册表，并扩展到代理人/法院等实体类型。



