# 共享 Qwen3-4B 基座：多头抽取 + 生成通道，替代 ollama 的设计方案

- 状态：提案（2026-12-03，已按用户确认的 4 项约束修订）
- 范围：grounding-model / AIMP / OR / packaging 四侧
- 结论先行：**技术可行，现有代码已完成大部分骨架**（同一 `Qwen3-4B` 4bit 基座、`AutoModel` + 多 LoRA、`/v1/grounding:generate` 通道、KV cache 贪心生成均已存在）。**生成模式必须功能全量对齐 ollama**（含密级/保管期限/开放状态/结案方式/自定义要素）；**ollama 最终移除，不存在引擎二选一**——同一基座上「LoRA 头抽取」与「基座生成（disable_adapter）」两条路径**并存、按请求选择**，无需服务级切换、无需重载基座。效果差异必须用已有基线 + holdout 实测锁定。

---

## 1. 目标与边界

### 1.1 目标

1. 生产只保留**一个本地模型基座**：`Qwen3-4B`，4bit 量化加载。
2. 同一基座上并存两类能力：
   - **判别式抽取**：multi LoRA 头（题名 / 责任者 / 文号 / 日期等），走 `/v1/grounding:extract`；
   - **生成式能力**：基座本体（`disable_adapter`）或专用生成 LoRA，走 `/v1/grounding:generate`。
3. **生成模式保留 ollama 模式全部功能**：所有要素（含密级、保管期限、开放状态、结案方式、客户自定义要素）都必须能产出，不允许因「超出神经字段」而留空。
4. 两条推理路径（LoRA 抽取 / 基座生成）**同实例并存**，按请求选择；不做服务级切换、不重载基座、不重启应用。
5. 目标态**移除 ollama**（运行时与 GGUF 都不再分发）；过渡期如需回退，可保留可选安装包，但不作为常态模式。

### 1.2 不在本方案内

- 不改变 OCR（RapidOCR）链路。
- 不改变规则推断类要素（审级、原/被告、第三人、代理人）。
- 不改变四级题名/材料类别词表口径。
- 不要求 GGUF 与 `Qwen3-4B` 底座版本严格对齐，只要求效果可对比（已有基线见 §3.1）。

---

## 2. 现状事实（代码级，已核实）

| 项 | 事实 | 位置 |
|---|---|---|
| 基座型号 | `Qwen3-4B`（`Qwen3ForCausalLM`，36 层，hidden 2560） | `A:\workshop-tmp\spec_poc\models\Qwen3-4B\config.json` |
| 基座形态 | 带 `chat_template`、`eos=<|im_end|>`；原始 bf16 约 7.94 GB | 同上 `tokenizer_config.json` |
| 加载方式 | 4bit `nf4 + double quant`，计算精度默认 bf16、可切 fp16 | `shared_base.py:330-380` |
| 抽取结构 | **multi 引擎用 `AutoModel`（`causal=False`）**；注释明确：`CausalLM` 包裹下 LoRA 头输出会碎片化，故多 adapter 必须走 `AutoModel` | `shared_base.py:301-330`、`multi_adapter.py:301` |
| 生成结构 | `TextCompleter` 同样 `causal=False`，与抽取**同一缓存键、同一实例** | `completion.py:45` |
| LoRA 生命周期 | 多 adapter 引擎**初始化时一次性注册** title/author/date/doc 头（各几 MB），非按请求懒加载 | `multi_adapter.py:301-309` |
| 路径选择 | `_adapter_ctx`：指定 adapter 时 `set_adapter`；未指定时 `disable_adapter()` **临时关闭全部 LoRA**，走基座本体 | `shared_base.py:100-180` |
| 生成算法 | 手写 `_greedy_generate`：**已带 KV cache**（`use_cache=True`、逐 token 传递 `past_key_values`），`do_sample=False`，无 temperature/top_p/stop | `shared_base.py:_greedy_generate` |
| 并发模型 | forward / generate 共用一把可重入锁，**同实例串行**；无 batch、无跨请求 prefix cache | `shared_base.py:4-11` |
| 生成端点 | `POST /v1/grounding:generate`，入参 `{prompt, max_new_tokens}`，返回 `{text, elapsed_ms}` | `service/app.py:139-157` |
| AIMP 生成封装 | `generate_text()` 原样转发 prompt（不传 head → 走 disable_adapter）；`generate()` 是 **schema 抽取**，要素超出能力时直接返回空 | `grounding_client.py:186-245` |
| 引擎判定 | `_is_grounding_engine()` 每次读 `ConfigManager` 内存配置；移除 ollama 后该分支可逐步清理 | `pipeline_manager.py`、`config_manager.py:420-470` |
| 能力边界 | 神经字段仅题名/责任者/文号/日期（+案由/对象/文种）；**密级、保管期限、开放状态「不进 schema」** | `grounding_client.py:22`、`field_bank/v1/court-casual.yaml` |

### 2.1 关键判断

- 「再加一个自回归头」不成立：`AutoModelForCausalLM` 自带 lm_head；但多 adapter 引擎用的是 `AutoModel`，生成由 `_greedy_generate` 借 tie 的 `embed_tokens` 投影完成——**能力在，但不是原生 `model.generate`**。
- **抽取与生成不是两种部署模式，而是同一实例上的两条路径**：`extract` 挂头，`generate` 禁用头。两者已在当前链路里交错运行（页级抽取 + 卷级分件/校对）。
- `GroundingLLMClient.generate()` 当前不做生成——它把 `options.grounding_text` 当作已给文本做 schema 抽取；真正生成只有 `generate_text()`。替代 ollama 的核心是：把原先走 ollama `generate(prompt)` 的**所有**要素调用，改走 `generate_text(prompt)` + 复用原提示词与解析器。

---

## 3. 效果差异：生成通道 vs ollama + 原生 Qwen3-4B 4bit

### 3.1 已有基线（不需要重新从零测）

| 基线来源 | 关键数据 |
|---|---|
| `ruyi-aimp/docs/dev/llm-model-benchmark.md` | `qwen3:4b` 判页准确率 **80.3%**（61 页、4 并发、3 轮），单请求 **0.23–0.34s**，decode **89 tok/s**；要素抽取 61 页 **82.1s@4 并发** |
| 同上 §5.3 | **调用模式影响巨大**：同一 qwen3:4b，`generate` 80.3% vs `chat` 65.6%（差 14.7 点）→ prompt 与调用方式强耦合，换通道必须重调 prompt |
| `ruyi-grounding-model/docs/downstream/aimp-court-pipeline-2026-11-09.md` | 首次端到端对比：件数 29→25、题名一致 11/23；根因是**分件需求未进通道 + 契约错配**（`generate()` 忽略 prompt），**不是模型抽取精度** |
| `ruyi-aimp/docs/dev/extraction_performance_optimization.md` | 端到端 **2.25s/页@max_workers=2**；纯 LLM 3 路并发 1.9×，但 OCR+LLM 跨进程争抢时端到端无收益 |

### 3.2 精度差异来源

| 差异来源 | 生成通道（共享基座） | ollama + GGUF | 影响 |
|---|---|---|---|
| 量化方式 | BnB `nf4 + double quant`，运行时反量化，计算 bf16/fp16 | GGUF `Q4_*`，llama.cpp 专用内核 | 同为 4bit，公开 benchmark 差异通常在小个位数；**以本机 M0 实测为准** |
| 底座版本 | `Qwen3-4B`（带 chat template） | 现部署 `qwen3:4b`（Q4_K_M） | 不要求同版本；用同一批 holdout 卷、同一提示词适配后比较 |
| 提示词与调用方式 | `generate_text` 会把 prompt 套 chat template（`apply_chat_template`） | 生产用 `/api/generate`（非 chat），已针对该模式调优 | **最大风险点**：模式差异曾致 14.7 点落差；生成通道需提供「原样 prompt / chat 模板」两种模式并逐要素调优 |
| 采样参数 | 现状贪心（`do_sample=False`），无温度/停止词 | 可设 temperature/top_p/stop/num_predict | 必须扩展契约，否则长输出不可控 |
| 结构化输出 | 纯文本，靠 AIMP 后置解析 | 同样纯文本解析 | 等价，前提是解析器复用 |

### 3.3 能力差异

- **等价（目标）**：开放生成、任意自定义要素、模板/提示词驱动抽取、跨页归纳（40k 上下文，受显存限制）。
- **现状缺口**：`generate_text` 无采样参数与 stop；`generate()` 对超能力要素直接返回空——必须改为路由到生成通道。
- **并存而非二选一**：抽取与生成在同一实例上按请求切换路径；串行锁只影响排队，不存在两引擎并行的取舍。

### 3.4 速度与并发：能否与 ollama 拉平

现状（grounding 生成通道）：
- 已带 KV cache，但**每请求独立 prefill**，无跨请求 prefix cache；
- 单实例 RLock 串行，4 并发 = 排队；
- 无 batch 解码；
- 4bit BnB 反量化开销，Python 逐 token 解码。

ollama 侧（生产配置）：`OLLAMA_NUM_PARALLEL=4`、flash attention、q8 KV cache、llama.cpp 融合内核。

可优化路径（按收益/成本排序）：

| 手段 | 预期 | 成本 | 风险 |
|---|---|---|---|
| ① 批量解码：4 条 prompt 左 padding 合成一次前向，per-seq EOS | 4 并发吞吐接近线性 | 改 `_greedy_generate` 支持 batch | 显存 +4×KV；需压测 |
| ② 跨请求 prefix cache：卷级分件/校对的固定 system prompt 复用 KV | prefill 降为一次 | 自实现（transformers 无 APC） | 命中率取决于模板稳定性 |
| ③ fp16 compute（`GM_4BIT_COMPUTE_DTYPE=fp16`） | 3060 上长生成更快 | 已有开关 | 数值稳定性需验证 |
| ④ OCR/LLM 调度分离：避免混合负载争抢（已有实测无收益） | 端到端提升 | AIMP 调度改造 | 影响现有 max_workers=2 最优口径 |
| ⑤ vLLM（continuous batching + APC + 多 LoRA） | 最接近/超过 ollama | 抽取头为自定义 span 逻辑，迁移大 | 需另一套权重格式 |

**结论**：可以显著改善（①②叠加后 4 并发有望达到串行 2.5× 以上），但「与 ollama 拉平」必须由 M2 实测判定，不预先承诺。验收线建议：P95 ≤ ollama 基线 ×1.2；4 并发吞吐 ≥ 串行 ×2.5；显存峰值 ≤7.5 GB。

### 3.5 汇总

| 维度 | 结论 |
|---|---|
| 能力 | 目标是与 ollama **全功能对齐**（含卷级与自定义要素），不留空 |
| 精度 | 同底座同 4bit 量级；主风险是 prompt/调用模式，不是量化；用已有基线 + holdout 对比 |
| 速度 | 短字段抽取无差异；长生成需 batch/prefix cache 优化，拉平以实测为准 |
| 显存 | 生成与抽取共用同一 `AutoModel` 实例，不新增权重；batch 会增 KV |
| 工程成熟度 | 通道、KV cache、共享实例、双路径已在；缺采样参数、要素路由、并发优化 |

---

## 4. 目标架构

```
                 ┌──────────────────────────────────┐
                 │  grounding 服务 :8100             │
                 │  ┌────────────────────────────┐  │
   extract ──────┼─▶│ Qwen3-4B 4bit (AutoModel)  │  │
   (schema)      │  │  + title/author/... LoRA    │  │
                 │  │  + (可选) generate LoRA     │  │
   generate ─────┼─▶│  disable_adapter → 基座本体 │  │
   (prompt)      │  └────────────────────────────┘  │
                 └──────────────────────────────────┘
                          ▲            ▲
                          │            │
                      AIMP 路由     卷级分件/校对
```

### 4.1 运行形态

只有一个引擎：`extraction.engine: grounding`。两条路径按请求选择，不是部署模式。

| 配置 | 行为 |
|---|---|
| `generation_fallback: on`（默认） | 页级神经字段走 extract；其余要素走 generate（功能对齐 ollama） |
| `generation_fallback: off` | 仅神经抽取；卷级/自定义要素留空（不满足功能对齐，仅排障用） |
| 纯生成部署（不初始化抽取引擎） | 进程内不注册任何 LoRA，请求直接走基座本体 |

### 4.2 要素路由矩阵（全量对齐）

| 要素 | 通道 |
|---|---|
| 题名、责任者、文号、成文日期 | grounding extract（multi LoRA） |
| 案由、对象、文种 | grounding extract + 规则词表 |
| 审级、原/被告、第三人、代理人 | AIMP 规则（不占模型） |
| **结案方式、保管期限、密级、开放状态** | **generate**（不得留空） |
| 客户自定义要素 | **generate**（模板描述进 prompt） |
| 卷级分件、材料类别补判 | generate（现状已用 `generate_text`） |

### 4.3 两条路径并存：无需切换、无需重载

- 同一 `AutoModel` 实例（`causal=False`），`_adapter_ctx` 的行为：
  - 显式指定 adapter → `set_adapter(name)`；
  - 未指定 → `disable_adapter()` 临时关闭全部 LoRA，走基座本体。
- 多 adapter 引擎在**初始化时一次性注册** title/author/date/doc 头（各几 MB），不是按请求懒加载；生成时是**禁用**，不是卸载。
- `TextCompleter` 默认 `head_ref` 为空，因此生成请求天然走 `disable_adapter`。
- 结论：
  1. 本方案必然同时需要抽取与生成 → LoRA 常驻、生成时禁用，**显存不变、无需任何切换动作**；
  2. 若某部署只做纯生成 → 不初始化多 adapter 引擎，进程内就不会注册 LoRA（这才是真正的「不加载」）；
  3. 唯一注意事项：`set_adapter` 是实例级状态、不会自动恢复，调用方必须每次显式指定头或走 disable 分支；当前由共享锁串行执行，顺序安全。

---

## 5. 改造链路

### 5.1 grounding-model

| 改动 | 文件 | 说明 |
|---|---|---|
| 生成契约扩展 | `contracts.py` | `CompleteRequest` 增加 `system/messages/temperature/top_p/stop/seed/response_format`，保持向后兼容 |
| 生成实现 | `inference/completion.py`、`shared_base._greedy_generate` | 采样参数、stop、batch 解码（左 padding、per-seq EOS）、prefix cache（按 system 前缀） |
| 端点 | `service/app.py` | 透传参数；超时；错误分类；健康暴露 `adapters/queue_depth/generate_ready` |
| 并发 | `service/app.py` | 抽取优先、生成低优先级队列；4 并发 batch 合并 |
| 生成 LoRA（可选） | 训练侧 | 卷级要素专用 adapter，经 `GM_GENERATE_HEAD` 挂载 |

### 5.2 AIMP

| 改动 | 文件 | 说明 |
|---|---|---|
| 生成调用 | `src/core/grounding_client.py` | `generate_text` 增加采样参数；新增 `generate_element(prompt, parser)`，统一重试/超时/空值语义 |
| 要素路由 | `src/core/pipeline_manager.py` | 按 §4.2 全量分流；复用 ollama 提示词与解析器；`generate()` 不再对超能力要素直接留空 |
| adapter 生命周期 | `src/core/grounding_client.py`、`pipeline_manager.py` | 生成不传 head（disable_adapter）；抽取每次显式指定头，避免实例级状态串用 |
| 启动依赖 | `start_service.py` | 移除 `ollama serve` 检查；只校验 grounding `/ready` |
| 模型管理 | `src/core/model_manager.py` | 移除 ollama 模型加载路径（或标记为可选回退） |
| 回归自检 | `test/run_batch_extraction.ps1` | 引擎检查接受 `multi*`；增加生成通道健康检查 |

### 5.3 OpenRefine

| 改动 | 说明 |
|---|---|
| 要素可用性提示 | 模板勾选界面/校验：grounding 模式下哪些要素由生成/规则承担 |
| 批量回归 | 引擎前置检查与日志 |
| 结果字段 | 无需变更（`missingFields` 语义已覆盖「未形成」） |
| 文档 | 本文档 |

### 5.4 RCP

无直接改动：SSO 直连通道不感知引擎。

### 5.5 packaging

| 改动 | 说明 |
|---|---|
| 程序包 | 移除 `ollama.exe`/DLL；`ollama_pin.json` 仅留作可选包构建校验 |
| 模型包 | 拆为「基础包（grounding 基座 + 头 + 版面/OCR）」与「可选生成包（ollama + GGUF）」；目标态只发基础包 |
| 安装器 | 可选组件；升级不涉及引擎切换配置 |
| 体积 | 基础包按裁剪后的 grounding 制品为准（当前制品根含训练中间产物，需先裁剪） |

---

## 6. 实施阶段

> 每阶段独立可验收，前一阶段不通过不进入下一阶段。

### M0 基线复核（复用已有数据，补齐缺口）

- 复用 `llm-model-benchmark.md` 的 ollama 基线；重跑 holdout 10 卷的 grounding 现状（含卷级要素覆盖率），对齐到同一批卷。
- 重点补齐：卷级要素（结案方式/保管期限/密级/开放状态）在 ollama 下的准确率与 grounding 生成通道的初测。
- 产出：两份 `benchmark/runs/<run_id>/report.md` + 差异表。
- 验收：差异可解释；确定 prompt/调用模式适配清单（参考 14.7 点教训）。

### M1 生成通道功能对齐

- 契约扩展、采样参数、stop、`generate_element` 路由；全部要素可达生成通道。
- 验收：无 ollama 环境跑完 1 卷，所有要素有值或显式「原文未提及」，不出现「超能力留空」。

### M2 性能优化与压测

- batch 4 解码、prefix cache、fp16 compute；抽取优先队列。
- 验收：P95 ≤ ollama 基线 ×1.2；4 并发吞吐 ≥ 串行 ×2.5；显存 ≤7.5 GB；无 OOM/死锁。

### M3 双路径正确性验证

- 确认抽取/生成在同实例上交错执行时 adapter 状态正确（每次显式指定或禁用，无串用）。
- 验证纯生成部署不初始化抽取头时，进程内确实不注册 LoRA。
- 验收：同一卷内抽取与生成交错 100 次，头输出无漂移；`/health` 暴露的 adapter 列表与配置一致。

### M4 端到端回归与打包

- 10 卷回归、并发压测、基础包拆分与安装器；ollama 相关路径清理。
- 验收：指标不低于 M0；全新机器仅装基础包可跑通全部功能；无 ollama 依赖。

### M5 灰度

- 灰度一批生产卷，观察精度/吞吐/显存；回滚仅需装回旧版基础包（不涉及模式切换）。
- 验收：灰度无阻塞问题。

---

## 7. 风险与对策

| 风险 | 对策 |
|---|---|
| prompt/调用模式差异导致精度落差（曾 14.7 点） | 生成通道提供「原样 prompt / chat 模板」双模式，逐要素调优；M0 锁定清单 |
| 4bit BnB 生成质量不达标 | M0 先测；不达标则训生成 LoRA 或对关键要素保留小模型 |
| 串行锁/无 batch 导致吞吐不达标 | M2 batch + prefix cache；不达标再评估 vLLM |
| adapter 状态串用（实例级 `set_adapter` 不自动恢复） | 每次调用显式指定头或 disable_adapter；锁内顺序执行；M3 回归验证 |
| 契约扩展破坏现有调用 | 新字段全部可选，默认行为不变；先加后切 |
| 打包裁剪误删版面/OCR 模型 | 安装后自检清单（模型 SHA/必需文件） |

---

## 8. 已确认约束与遗留问题

### 8.1 已确认（2026-12-03 用户裁定）

1. **功能**：生成模式必须保留 ollama 模式全部功能，密级/保管期限/开放状态/结案方式/自定义要素不得留空。
2. **模式**：不存在引擎二选一；同一基座抽取/生成两条路径按请求选择；ollama 目标态移除，无需服务级切换或重载基座。
3. **性能**：以「与 ollama 拉平」为目标，允许 prefill、4 并发、batch 等优化；以 M2 实测判定，不预先承诺。
4. **版本**：不强制 GGUF 与 `Qwen3-4B` 版本对齐，效果可比即可；复用已有基线（§3.1）。

### 8.2 遗留问题（需 M0 给出答案）

1. 生产并发上限与可接受 P95（用于设定 M2 验收线）。
2. 生成通道在卷级要素上的初测精度（无现成数据）。
3. 纯生成部署（不初始化抽取头）是否为实际生产形态。
4. 可选 ollama 回退包是否随主安装器分发，还是独立下载。

---

## 9. 交接边界（供「ollama 替代」专项 Agent 使用）

> 2026-12-03 分工：本专项由另一个 Agent 执行改造与验证；本仓/本线程继续负责 grounding multi LoRA 抽取优化。双方以本文档为 SSOT，不共用分支、不互改对方文件。

### 9.1 分工

| 角色 | 范围 |
|---|---|
| **专项 Agent（对方）** | 生成通道功能对齐（全部要素）、生成采样参数、batch/prefix cache 性能、AIMP 要素路由与启动依赖、打包去 ollama、M0–M5 验证 |
| **本线程（我方）** | multi LoRA 抽取优化：头训练/推理、`field_bank`、文种词典、版面规则、卷级分件质量、实体归一（OR `VolumeEntityRegistry`） |

### 9.2 对方任务包

| 编号 | 任务 | 验收 |
|---|---|---|
| T1 | 生成契约扩展：`contracts.py` 增加可选 `system/messages/temperature/top_p/stop/seed/response_format` | 旧请求不带新字段时行为不变 |
| T2 | 生成通道功能对齐：AIMP 对密级/保管期限/开放状态/结案方式/自定义要素全部走 `generate_text`，不再留空 | 无 ollama 环境跑完 1 卷，所有要素有值或显式「原文未提及」 |
| T3 | prompt 双模式：支持「原样 prompt / chat 模板」并逐要素调优 | 对照 `llm-model-benchmark.md` 的 14.7 点教训，给出适配清单 |
| T4 | 性能：batch 4 解码、prefix cache、fp16 compute、抽取优先队列 | P95 ≤ ollama×1.2；4 并发吞吐 ≥ 串行×2.5；显存 ≤7.5 GB |
| T5 | 去 ollama：启动检查、模型加载、打包与安装器 | 全新机器仅装基础包可跑通；无 `ollama serve` 依赖 |
| T6 | 验证：M0 基线复核 → M1 功能 → M2 性能 → M4 回归 | 10 卷回归指标不低于 M0；差异可解释 |

### 9.3 文件所有权（避免冲突）

| 归属 | 文件 |
|---|---|
| 对方独占 | `ruyi-grounding-model/src/grounding_model/contracts.py`、`inference/completion.py`、`shared_base.py` 的 `_greedy_generate` / `acquire`、`service/app.py`；`ruyi-aimp/src/core/grounding_client.py`、`pipeline_manager.py` 的生成路由、`start_service.py`、`model_manager.py`；`packaging/` |
| 我方独占 | `ruyi-grounding-model/src/grounding_model/inference/multi_adapter.py`、`court_span.py`、`field_bank/`、文种词典与版面规则；`ruyi-aimp` 抽取头相关推理参数（不改生成通道）；OR `VolumeEntityRegistry` / `BatchExtractionManager` |
| 只读共享 | 上述对方独占文件中，我方只读不写；确需改动先在本线程说明并由对方实施 |

- 分支：**双方共用 `feat/grounding-replace-ollama`**（grounding-model 与 ruyi-aimp 同名）；OR / RCP 保持生产分支不动。见 §9.6。
- 先合并 T1 契约（全可选字段），再并行其余任务，避免接口反复。

### 9.4 启动指令（可直接粘贴给对方 Agent）

```text
任务：把 ruyi-grounding-model 的生成通道做成 ollama+qwen3:4b 的完全替代，并验证效果对齐。

背景与边界（必读）：
- 设计文档：g:\workshop\RUYI\OpenRefine\docs\design\grounding-shared-base-generation-design.md
  重点读 §2 现状事实、§3 差异、§4 双路径、§5 改造链路、§6 阶段、§9 交接边界。
- 底座 Qwen3-4B 4bit（AutoModel，causal=False），抽取/生成共用同一实例：
  抽取 set_adapter，生成 disable_adapter；无需切换服务或重载模型。
- 你负责 T1–T6（见 §9.2）；不要改 multi_adapter.py、field_bank/、文种词典、OR 实体注册表（我方负责）。
- 分支：feat/grounding-generate-replace-ollama；三仓 + ruyi-grounding-model 分别提交。

硬性要求：
1. 功能全量对齐：密级/保管期限/开放状态/结案方式/客户自定义要素必须由生成通道产出，不得留空。
2. 先扩展契约（全可选字段），保持旧调用不变。
3. 复刻 ollama 的调用模式（/api/generate 非 chat）做对照；引用 llm-model-benchmark.md 的 generate vs chat 14.7 点差异，逐要素调 prompt。
4. 性能目标：P95 ≤ ollama×1.2；4 并发吞吐 ≥ 串行×2.5；显存 ≤7.5 GB；不达标如实报告，不虚报。
5. 验证用 holdout 10 卷 + mock-data-gen benchmark cli，产出 report.md 与对比表。

验收：M0 基线 → M1 功能 → M2 性能 → M4 回归，每阶段给出数据与结论。
```

### 9.5 协同节奏

- 对方每完成一个阶段，把 `benchmark/runs/<run_id>/report.md` 路径回传；我方以同一批卷评估 LoRA 抽取指标，避免各测各的。
- 接口变更（contracts）先合并再并行；任何跨所有权文件改动，先在本线程/对方线程说明，不直接改。
- 不为对方预建分支或提交占位代码；交接以文档 + 启动指令为准。

---

## 9.6 单分支按文件分工协作模式（2026-12-03 确认）

> 不建 worktree、不做双分支并行。前提：双方改造的文件集合不重叠（见 §9.3），隔离靠「文件所有权 + 提交纪律」，不靠分支。

### 9.6.1 基线与分支

| 仓库 | 分支 | 说明 |
|---|---|---|
| `ruyi-grounding-model` | `feat/grounding-replace-ollama` | 双方同分支：对方改生成段，我方改抽取段 |
| `ruyi-aimp` | `feat/grounding-replace-ollama` | 仅对方改（生成路由/启动/模型管理） |
| `OpenRefine` | 保持 `feat/court-four-level-piece-split` | 只提交设计文档；我方 OR 改动另议 |
| `ruyi-capability-platform` | 保持生产分支 | 本专项不改 |

- 切分支前先保证四仓工作区干净、已推送，基线一致。
- A 盘通过 `git fetch dev` 同步对应分支，仅做运行验证，**不提交**。

### 9.6.2 文件分工（硬边界）

| 归属 | 文件 |
|---|---|
| 对方 | `contracts.py`、`inference/completion.py`、`shared_base.py` 的 `_greedy_generate`/`acquire`、`service/app.py`；AIMP `grounding_client.py`、`pipeline_manager.py` 生成路由、`start_service.py`、`model_manager.py`；`packaging/` |
| 我方 | `inference/multi_adapter.py`、`court_span.py`、`field_bank/`、文种词典、版面规则；OR 实体注册表/批量抽取（另行分支） |
| 只读共享 | 对方清单内的文件我方只读；我方清单内的文件对方只读。确需改动先说明，由所有权方实施 |

### 9.6.3 提交纪律（单工作区必须）

1. 只 `git add <自己的文件>`；**禁止 `git add -A` / `git add -u` / `git commit -a`**。
2. 每次 commit 前 `git status` 确认没有对方半成品被 stage。
3. commit message 带归属前缀：`[gen]`（对方）、`[lora]`（我方）、`[docs]`。
4. 小步提交，一个逻辑改动一次提交，不攒大批。
5. 提交后立即 push；对方/我方各自 `git pull --rebase`（同分支）。
6. 发现误提交：只 revert 自己的 commit，不整分支回退。

### 9.6.4 测试互不干扰

- 对方改 AIMP 期间，我方只跑 grounding 服务级/单测，不跑端到端批量。
- 对方跑端到端/压测时，我方不重启 grounding 服务、不改模型或 `field_bank`。
- 双方用同一批 holdout 卷与同一 `benchmark/runs` 目录规范，便于对比。

### 9.6.5 升级隔离的条件

出现任一情况，改为 worktree/独立 clone：

- 需要改对方清单内的文件（或反之）；
- 双方同一天都要跑端到端回归；
- 发生过一次误提交/误回滚造成互相污染。

单分支的代价是提交历史交错，回滚只能按 commit 精确摘除，不能整分支回退。

---

## 9.7 生成吞吐 A/B 基线测试（交接改造侧，2026-12-03）

### 9.7.1 背景与假设

改造侧冒烟数据：并发 1、`max_new_tokens=512` 时约 **40–44 s/页**，生成通道约 **8 tok/s**；每页在抽取之外还要生成一次 9 要素。

代码核实结论：

- 当前默认是 **bf16 compute**，不是 fp16——`ruyi-grounding-model/src/grounding_model/inference/shared_base.py` 的 `GM_4BIT_COMPUTE_DTYPE` 缺省 `bfloat16`，启动命令未设置该变量；
- RTX 3060（GA106）的 bf16 为半速路径，fp16 才是原生 tensor core 全速；
- 次要开销：`_greedy_generate` 逐 token 手写循环、每步 CPU 同步、全局锁串行、`stop` 只在解码后截断（不提前停）。

**假设**：把 compute dtype 切到 fp16 即可显著提升生成吞吐；若成立，再叠加「stop 提前停 + 降上限」继续压。

### 9.7.2 A/B 变量与控制条件

| 项 | A 组（基线） | B 组（实验） |
|---|---|---|
| `GM_4BIT_COMPUTE_DTYPE` | 不设（bf16） | `fp16` |
| 其他环境变量 | 完全相同 | 完全相同 |
| 模型/量化/adapter | 完全相同 | 完全相同 |
| prompt / `max_new_tokens` / `temperature` | 完全相同 | 完全相同 |
| 服务端口 | 8100 | 8100（两组**串行**，不可同驻） |

### 9.7.3 执行步骤

```powershell
# 公共环境（两组一致）
$env:PYTHONPATH            = 'src'
$env:GM_ARTIFACTS_ROOT     = 'A:\workshop-tmp\spec_poc'
$env:GM_L1_ROOT            = 'A:\workshop-tmp\l1\qwen3'
$env:GM_DOC_HEAD           = 'A:\workshop-tmp\spec_poc\head_casual13_d'

# A 组：bf16 基线
Remove-Item Env:GM_4BIT_COMPUTE_DTYPE -ErrorAction SilentlyContinue
python -m grounding_model.service --port 8100 --engine multi
# 等 GET /ready 返回 ready 后再测，首次加载时间不计入

# B 组：fp16
$env:GM_4BIT_COMPUTE_DTYPE = 'fp16'
python -m grounding_model.service --port 8100 --engine multi
```

请求（两组用**同一段真实 9 要素 prompt**，从 AIMP 日志中取最近一次页面抽取的完整 prompt；先用下面的最小 prompt 验证链路）：

```powershell
$body = @{
  prompt          = '<与 A 组完全相同的 9 要素 prompt>'
  max_new_tokens  = 512
  temperature     = 0
  response_format = 'json'
} | ConvertTo-Json -Depth 5
$r = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:8100/v1/grounding:generate' `
     -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body))
"elapsed_ms=$($r.elapsed_ms) chars=$($r.text.Length)"
```

每组重复 3 次取中位数，记录：`elapsed_ms`、输出字符数、是否跑满 512。

> tok/s 需要生成 token 数：请改造侧在 `_greedy_generate` 返回前打印 `len(generated)`（或直接返回该值到日志），A/B 两组用同一口径；在此之前以 `elapsed_ms` 对比为准。

### 9.7.4 判据

| 结果 | 结论 |
|---|---|
| B 组 `elapsed_ms` ≤ A 组 × 0.67（提升 ≥1.5×） | fp16 成立，保留 `GM_4BIT_COMPUTE_DTYPE=fp16` 为默认，进入 9.7.5 |
| 提升 < 1.2× | fp16 不是主因，转查内核/循环开销，不盲目改默认 |
| B 组出现 NaN、乱码、异常输出 | 回退 bf16，记录现象，改用 `GM_ATTN_IMPL=eager` 复测一次 |

目标：A 组 40–44 s/512 时，B 组期望 15–25 s/512。

### 9.7.5 B 组成立后的后续项（同属改造侧）

1. **stop 提前停**：解码循环内增量解码并匹配 stop，命中即 break（当前只在结束后裁剪，可能白跑大量 token）。
2. **降上限**：9 要素兜底从 2048 降到 512；卷级分件按实际页数设。
3. `torch.no_grad()` 换 `torch.inference_mode()`；fp16 统一后去掉每步 `hs.to(w.dtype)`。
4. **锁优先级**：抽取请求优先，生成批次让路，避免单页生成拖住整卷。
5. 以上完成后再做 T4 的 **batch 4 / prefix cache**，只测吞吐，不混入单请求延迟结论。

### 9.7.6 结果回传

- 结果写入 `benchmark/runs/YYYYMMDD-gen-ab-fp16/`（A/B 各一份 JSON + 汇总表）。
- 回传：A/B 中位数 `elapsed_ms`、tok/s（若有）、是否跑满上限、是否保留 fp16 默认、异常现象。
- 文件所有权按 §9.6.2：`completion.py`、`shared_base.py`、`app.py` 由对方实施；我方只读复核，不直接改。
