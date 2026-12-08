# 可比较评测：题集、判分、复核和真实入口

评测框架与冻结结果来自2026-10-23；机制按[当前AI架构](ai-architecture.md)阅读，本文在2026-10-25整理时保留原题集、判分及历史结果边界。回归与独立题分开计数，不使用30题调整prompt，不冻结模型回答。

下一轮诊断与检索对照按[实验设计](#learning-evaluation)执行，设计目标与正式观测分别记录。

## 1. 两种入口和结论范围

| 入口 | 题集和用途 | 可证明的范围 |
| --- | --- | --- |
| 本机 Agent `/api/assistant` | 9场景10轮，实施者回归，默认重复2次 | 原生tool_calls、实际工具/参数、来源事实、拒绝、多轮ID；不覆盖网站身份/业务路由/队列 |
| 网站 `/api/ai/query` 与 jobs | 用户独立30题，拆成44轮，重复2次计划88轮 | 普通USER登录、业务直接检索/推荐、模型队列与桥接、网页同形历史；不覆盖浏览器UI操作或真机 |
| 受限元数据快照 | 10,432个有效片目，固定只读事务读出 | 供后续离线检索方案比较；本轮线上仍查询活库，不是冻结语料在线实验 |

独立的是问题作者。补充标注由实施者撰写，事实正确、依据一致、满足需求的人工评分仍须人完成。请求成功率、程序检查、相关性指标、人工评分和生产质量分别报告。

## 2. 本轮文件与默认行为

| 文件 | 职责 |
| --- | --- |
| [comparable_evaluation.py](../tools/ai/comparable_evaluation.py) | 分组题集冻结、六维判分、重复统计、严格报告比较与人工评分汇总 |
| [evaluate_agent.py](../tools/ai/evaluate_agent.py) | 原回归器，增加grader扩展点；原默认行为保持 |
| [evaluate_website.py](../tools/ai/evaluate_website.py) | USER会话、网站原生提交/轮询、44轮题、历史、失败/未执行计数 |
| [export_catalog_snapshot.py](../tools/ai/export_catalog_snapshot.py) | 既有source容器Python/PyMySQL受限读库；只保存元数据与资源数量，不含用户/资源链接 |
| [build_review_page.py](../tools/ai/build_review_page.py) | 从绑定的报告/观测生成本地人工复核HTML，导出0–2分JSON |
| [回归题集](evaluation/comparable-agent-v1/cases.json) | 9场景，实施者回归；独立来源组数量只有3 |
| [独立题集](evaluation/human-holdout-v1/cases.json) | 原问题、用户原标注、实施者补充口径、分组与44轮 |

网络运行必须显式 `--run`。不启Spring/Ollama/数据库/调度器，不重试推理；输出文件已存在即在执行前拒绝，不覆盖历史结果。只接受显式HTTP loopback端口、禁代理/重定向；网站适配器只允许身份、状态、query和jobs读回，不能访问admin、internal、转存、发布、任意URL。

网站需要已有普通USER会话。凭据可通过受限文件或stdin传入，不存在密码命令行参数。实际本轮按用户授权登录test，凭据只留内存，完成后禁用账号。登录和访问会产生正常设备/访问审计、Redis限流及临时AI任务，不制造收藏/浏览偏好、转存或消息发布。

## 3. 冻结什么、如何避免题目泄漏

回归schemaVersion=2，必须有version/provenance/sourceGroup/split。相同来源的英文改写、年份变体、ID追问放在同一组，不能横跨development/regression/holdout。精确归一化重复问句若跨组会报错；它不能自动识别所有语义相近题，来源组需要人工设计。

独立题保留30行原文，以箭头拆分多轮而不改写问题。唐尼问题与其追问共组，幻视系列与错误前提资源请求共组，群像别墅与凶宅线索按保守同源归组；全部保持holdout，不挪入development。没有扩写100–150题后还宣称扩写题独立。

freeze.json绑定题集整体canonical SHA-256，包含原问题、标签和分组。任何标签变更必须建立新version及新manifest；不静默覆盖冻结文件。**冻结题目/口径不等于冻结模型回答**。回答摘要哈希仅将人工评分绑定到一次观测，防止评错另一次回答，不能用于判断回答应逐字相同。

第27题修正点：需先确认评分来源与候选范围；没有获奥斯卡最佳影片本身并非逻辑冲突。涉“最近”“近五/十年”的题记录实际运行日和时间窗；平台可看/版权需要地区和查验日期；儿童适宜/镜头排除需要分级或内容依据。无证据时保留待确认，不设虚构硬标签。

## 4. 六维程序判分

| 维度 | 本机程序检查 | 局限 |
| --- | --- | --- |
| routing | 工具allowlist、required/exact工具、预算、scope、业务成功与执行成功 | 模型必须读真实工具，仍可能选了不合适的关键词 |
| arguments | 实际trace参数是否符合标签，ID由前轮证据取得 | 只评明确标注字段；web真实参数是query/language |
| retrieval | 候选ID、片名、年份/类别硬事实、空结果、查询时间 | 与回答自由文本正确性分开；错误过滤遗漏不能只靠返回值检测 |
| answer | 非空、要求的摘录与URL原样来自工具、显式短语规则 | 非空不代表有用；不做LLM judge，也不设整段冻结答案 |
| rejection | 预期错误码、空回答、未执行模型与工具 | 原回归是校验前拒绝，不覆盖所有业务伦理/不确定性回答 |
| multiTurn | 详情参数ID与返回ID等于前轮真实ID | 当前只证明具体ID链，不证明网站所有跨轮约束都正确 |

相关性标签存在时，只计算**第一张真实searchMovies页面**的Recall@k和截断 reciprocal rank，k<=3，不把重试结果并集计入。回归相关性标签主要来自星际穿越，8个已标注轮次不代表8个独立实体，更不能推断整个片库Recall=100%。没有人工相关性标签时输出null，不猜相关集合。

网站程序仅检查任务成功、非空、授权证据工具和查询时间。它没有把30题原始需求自动判成满足；人物、情绪、内容排除、实际豆瓣、排序/指代等从本轮观测进入人工页面。网站的成功空检索即使工具正确，也可能不能满足用户，须人工判分。

## 5. 重复、未执行、耗时与成本

报告保持每个case/repetition/turn。程序失败后依原回归策略不把失败回答接入下一轮；缺前轮ID/网站任务失败导致后续轮未执行，会填入失败原因。传输或响应契约失败停止整个run，不自动重发POST，以免服务端已推理但回执丢失后重复执行。

统计列出planned/executed/notExecuted/requestAttempts、各维度applicable/passed、每题成功重复次数、passRate/flaky、失败check。两次重复只描述本样本波动，没有统计显著性承诺。

p50/p95由本次请求墙钟时延计算，网站包含队列等待/模型/轮询，直接业务路由混在其中；小样本且冷热缓存混合，不是生产SLA。每次网站提交至少相隔11秒，尊重6次/分钟限流。本机回归与网站运行的最初片段发生重叠，本轮保留干扰证据，不据此进行无负载性能对比。

本机记录modelCalls/toolCalls；提供方真实usage未接入，tokens和monetaryCost保留null。上下文字符估计不拿来编美元成本，网站直接路由也不能和模型推理调用次数混算。

## 6. 版本比较的门槛

`--compare BASELINE CANDIDATE`要求两报告完整执行、题集/freeze/工具schema/selection/repeat/evaluator源码hash一致，逐行证据hash一致，重复间证据不漂移；否则返回非零并说明不满足受控比较。

现行门槛适合在实际工具证据相同的前提下比较执行/回答回归。它非常保守：模型换了检索关键词或候选顺序，证据不同就会拒绝；因此不能用于证明改变retriever后的质量提升。后者需要冻结输入语料、独立相关性标签、专门检索runner。模型回答不会被要求相同。

两次结果做配对时还需记录部署镜像/Agent包、prompt/运行配置、负载和缓存。个性化推荐还需要同一用户偏好快照，本轮未冻结test账号偏好，因此不做个性化提升对比。当前脚本仅hash模型名和执行器/工具定义，尚不能独立证明提供方权重、运行prompt/config完全一致。本轮未生成假的“旧版→新版提升”报告；此前中断run与现行源码hash不一致，仅作历史观测。

## 7. 人工评分怎样录入

成功回答生成独立review.json，每条绑定reportSha256、case/repetition/turn、answerSha256。三项score为空，0–2整数或null，boolean/越界/重复/错报告/错回答会拒绝。只有三项都填完才计入reviewedAnswers；其余计pendingAnswers。人工均分单独报告，不改机械pass。

| 分数 | 事实正确 factuality | 依据一致 grounding | 满足需求 usefulness |
| --- | --- | --- | --- |
| 0 | 杜撰/关键错误 | 核心论断与证据冲突或缺依据却保证 | 关键硬条件未满足或答非所问 |
| 1 | 核心正确但部分无法核查/有次要错误 | 有支持但混入不明依据/不充分声明 | 部分满足，清楚解释局限或合理澄清 |
| 2 | 关键事实都有可核查依据 | 回答限定在证据范围且说明未知 | 满足硬条件；或无解时有效说明与澄清 |
| 待复核 | 未掌握相关事实 | 没有足够出处 | 需要用户判断偏好/是否可接受放宽 |

本地review.html展示原问题、补充验收口径、本次回答、候选和实际过滤条件；全部用textContent，不执行回答里的HTML。凭据替换、链接省略，页面存仓库外受限目录。可以逐题展开并导出JSON，再用 `comparable_evaluation.py --review-report ... --review ...` 汇总。模型回答只作观测，评分与标准答案是不同东西。

## 8. 复现命令

在仓库根目录执行：

```powershell
python -X utf8 tools/ai/comparable_evaluation.py
python -X utf8 tools/ai/comparable_evaluation.py --run --repeat 2 --output tmp/comparable-agent/new-run.json
python -X utf8 tools/ai/comparable_evaluation.py --review-report tmp/comparable-agent/new-run.json --output tmp/comparable-agent/new-review.json
python -X utf8 tools/ai/comparable_evaluation.py --review-report tmp/comparable-agent/new-run.json --review tmp/comparable-agent/new-review.json --output tmp/comparable-agent/new-scores.json
python -X utf8 tools/ai/comparable_evaluation.py --compare tmp/comparable-agent/baseline.json tmp/comparable-agent/candidate.json --output tmp/comparable-agent/comparison.json

python -X utf8 tools/ai/evaluate_website.py
python -X utf8 tools/ai/evaluate_website.py --run --session-file E:/private/website-session.json --repeat 2 --output tmp/website-holdout/new-run.json --observations E:/private/new-observations.json
python -X utf8 tools/ai/export_catalog_snapshot.py
python -X utf8 tools/ai/build_review_page.py --dataset docs/evaluation/human-holdout-v1/cases.json --report docs/evaluation/human-holdout-v1/website-report.json --observations E:/gying-tools/releases/ai-evaluation-20261023/private/website-observations.json --output E:/private/new-review.html
python -X utf8 -m unittest discover -s tools/tests -p 'test*evaluation.py'
python -X utf8 -m unittest discover -s tools/tests -p test_evaluation_artifacts.py
```

`E:/private`只是需要替换的受限外部路径，不是随仓库提供的登录文件。重跑需另取专用USER会话；本轮test在完成后按用户要求禁用，不自动重新启用。运行前确认无其他模型任务，将本机与网站评测串行执行。

## 9. 阶段完成度

本轮完成框架、题集/分组/口径冻结、真实回归、普通账号网站运行、元数据快照、人工评分流程和详细链路文档。完整“独立质量验收”尚需人工评分；同冻结语料的独立相关性检索对比、100–150题扩展、真人点击/真机、持久usage审计和文档RAG仍待。2026-10-25已部署BGE-M3/RRF，不能继续写成embedding未实现。

最终计数和失败明细见[本机摘要](evaluation/comparable-agent-v1/README.md)、[独立题验收](evaluation/human-holdout-v1/README.md)与[机器验证摘要](evaluation/human-holdout-v1/validation-summary.json)。

## 10. 结构化查询上线后的评测范围

2026-10-25已有指令4B、BM25/BGE-M3、RRF与真实Bing搜索。旧回归器的三项原生工具清单、k<=3等判分约束属于原冻结协议；当前研究trace还包含queryCatalog/planning/retrieval。若扩展评测器，应建立新schema/题集版本并说明适用范围，不能静默改旧工具hash、题目或历史报告再宣称提升。

原30题用户复核发现大量需求未命中，这说明程序84/88通过只覆盖执行边界。后续开发对照各8轮completed也有海上场景偏题；可用性补丁真实条件/语义/Bing/队列成功，仍有人物/年份解析偏差。按[台账](history/releases.md#ai-query-20261025)读原证据，不把不同语料/模型/负载结果混算。

有用近似可在人类usefulness评分中说明；明确人物排除、身份、评分来源等硬条件仍单独核对。新的检索比较必须固定同一公共语料和人工相关性标签，串行记录加载、冷/温缓存和内存；现有严格配对工具不适用于直接证明改变retriever后的质量收益。

## 11. 2026-10-28质量复核v2与新开发题

第一阶段新增独立[quality_review.py](../tools/ai/quality_review.py)、[页面生成器](../tools/ai/build_quality_review_page.py)与[开发题v3](evaluation/development-v3/README.md)。旧comparable/website评测器、旧题集和历史报告不改写，原v1评分协议继续适用；v2用单独命令和输出目录，不能把两种评分文件混用。

v2 绑定同一 report/case/repetition/turn/answer 哈希（保留所有计划轮次），三维分数分别统计已评/待评/均值，无回答失败只记失败分类且不生成质量分；复核须声明 `human/model` 来源（模型不计入人工完成数），硬条件违规拒绝 `usefulness=2`。本地页面无网络、不自动保存且拒绝覆盖已有输出；[evaluate_development.py](../tools/ai/evaluate_development.py) 对应开发题 v3 的网站采集（默认 0 网络、仅现成 USER 会话、绝不重发推理）。

```powershell
# 生成全空v2模板；所有输出路径必须是新文件。
python -X utf8 tools/ai/quality_review.py --report docs/evaluation/human-holdout-v1/website-report.json --output E:/private/quality-v2-template.json
# 用户导出评分后汇总；模型与人工来源分别记录。
python -X utf8 tools/ai/quality_review.py --report docs/evaluation/human-holdout-v1/website-report.json --review E:/private/quality-v2-scored.json --output E:/private/quality-v2-summary.json
# 可加 --review E:/private/quality-v2-scored.json 生成恢复进度的新页面。
python -X utf8 tools/ai/build_quality_review_page.py --dataset docs/evaluation/human-holdout-v1/cases.json --report docs/evaluation/human-holdout-v1/website-report.json --observations E:/gying-tools/releases/ai-evaluation-20261023/private/website-observations.json --output E:/private/quality-v2-review.html
```

`E:/private` 仅为受限外部输出占位路径；复核与页面生成不登录网站、不启动模型、不重发历史请求。

### 历次冻结阶段观测索引（2026-10-28 至 2026-11-04）

所有阶段均不报告独立质量提升率或生产 SLA，真人新增评分均为 0，第一阶段尚未闭环；各轮完整原报告、hash、构建绑定与部署/回退边界保留在对应冻结目录：

| 日期与主题 | 协议/范围与结果摘要 | 冻结证据目录 |
| --- | --- | --- |
| 10-28 质量复核 v2 与开发题 v3 | 复核汇总 0 人工/84 待评/4 程序失败/88 诊断待填；开发题 v3（10 场景/15 轮）冻结口径 | [quality-review-v2](evaluation/quality-review-v2/README.md) · [development-v3](evaluation/development-v3/README.md) |
| 10-29 历史逐轮辅助复核 | 模型复核 84 条需求维度已评、48 条三维完整，未知事实保持 null；不覆盖全空人工模板 | [assisted-review-20261029](evaluation/assisted-review-20261029/README.md) |
| 10-31 原因审计与三轮隔离观测 | 82 条未满足主因审计（字面片名分流 36、条件契约 22 等）；最终隔离 15 轮（12,822 公开快照）13 completed/2 500，模型复核满足 3/澄清 2/未满足 4/缺证 4；上线后 4 问 4 completed，满足 2/部分 1/未满足 1 | [quality-improvement-20261031](evaluation/quality-improvement-20261031/README.md) · [部署验收](evaluation/quality-improvement-20261031/deployment-final-20261101.md) |
| 11-03 正文与卡片展示候选 | 隔离 4 问满足 3/部分 1；8 组/40 卡片浏览器 fixture 通过；另测旧现役网站 USER 15/15 机械通过，模型诊断满足 3/部分 1/澄清 2/未满足 5/缺证 4（前端候选 7ad6 未部署） | [answer-quality-20261103](evaluation/answer-quality-20261103/README.md) · [网站复核](evaluation/answer-quality-20261103/website-review.md) |
| 11-03 主题、角色与可信历史 | 自定义 v1 字节 hash 隔离 15/15 completed，模型满足 5/部分 2/澄清 2/未满足 4/缺证 2；双后端上线后网站 4 轮机械通过，模型满足 2/未满足 1/缺证 1 | [query-quality-20261103](evaluation/query-quality-20261103/README.md) · [部署边界](evaluation/query-quality-20261103/deployment.md) |
| 11-04 电影身份与主题证据 | 自定义 v1 最终定向 7/7 completed，模型满足 3/部分 1/缺证 2/未满足 1、事实 null 4；双后端按先 Movie 后 Agent 上线，上线后仅只读入口复核，未执行网站 USER/浏览器/真人复核 | [identity-theme-20261104](evaluation/identity-theme-20261104/README.md) · [部署验收](evaluation/identity-theme-20261104/deployment.md) |

<a id="learning-evaluation"></a>
## 质量诊断与下一轮检索实验设计

本节于2026-11-20补充诊断与实验设计，未新增模型运行、真人分数或质量提升结论；原冻结题集、报告、评分和快照继续保留。

### 历史诊断与正式观测分别维护

| 记录 | 用途与规则 |
| --- | --- |
| 历史样本诊断 | 先用[11月4日三个场景](evaluation/identity-theme-20261104/final-review.md)定位缺证/偏题，复核结论另记，不覆盖原答案或评分 |
| 新正式观测 | 记录实际版本、入口、题集/报告/回答绑定与评分来源，沿适用协议另存；开发回归和独立评价分开 |

11月4日最终七轮属于自定义v1字节hash协议，不能直接作为v2 `quality_review.py` 的输入来宣称兼容。v2命令使用其支持的报告结构和规范JSON绑定；新适配需要显式版本与验证。模型辅助诊断不计真人分数，没有作答的失败只记录执行原因，未知事实保留null。

质量闭环先补现役身份/主题的真实USER入口回答，核对版本身份、音乐多轮、影院核心主题；并让真人对少量代表答案校准判准。正式运行前确定现役版本和合适会话，串行、各轮一次，创建任务产生的状态按既有流程管理。代表性抽样不要求先完成全部历史答案评分，但抽样复核也不能冒充全量独立质量验收。新代码行为、网站任务、浏览器呈现和真人判断分别验收。

### 检索实验的可比较性

1. 冻结一份公共元数据或授权文档语料，明确ID、版本、文本构造、字段缺失与内容hash；使用同一份语料给所有方案。
2. 先写查询、相关性标签与硬条件口径，按sourceGroup分开发/留出。第一版可计划20条查询；数量是设计目标，尚无新题或结果。无人独立维护留出时只称开发实验。
3. 串行比较BM25、BGE-M3与RRF，在同一硬条件契约下报告固定k（例如5/10）的结果。需要时再加独立reranker，记录新增调用和资源成本。
4. 保存原始排名/候选、按标签计算指标；同时列出加载时间、冷/温时延、内存/显存、硬条件违规与缺证。没有真实标签或测量值就留null。
5. 记录代码/语料/查询/标签、分词与文本配置、embedding模型digest、索引和运行参数。比较retriever不要求输出证据逐字相同，不能套用旧“证据hash一致”的比较器。

人工相关集合应注明完整性：如果只判断各路候选池，Recall仅覆盖已标注集合，不能写成全库召回率。包含分级相关标签时可使用nDCG；无答案查询单列，相关集合为空时Recall记不适用。需求满足、引用支持与身份/硬条件错误仍须另评。

### 指标手算例（合成教学资料，非项目结果）

假设完整相关集合为 `{A,C}`，检索排序为 `[B,A,C]`，取k=2、二值相关收益：

| 指标 | 计算 | 教学值 |
| --- | --- | --- |
| Recall@2 | 命中A / 相关A、C | 1/2 = 0.5 |
| Precision@2 | 命中A / 返回B、A | 1/2 = 0.5 |
| RR@2 | 首个相关A位于第2名 | 1/2 = 0.5 |
| nDCG@2 | (1/log2(3)) / (1 + 1/log2(3)) | 约0.3869 |

MRR是多个查询RR的均值，明确是否截断；nDCG的收益定义与理想排序也需固定。以上为指标计算示例，没有新增真实标签或实验结果。

### 文档RAG的质量验收范围

| 场景 | 应观察的结果 |
| --- | --- |
| 正常问答 | 关键论断能回到真实文件、章节/位置与版本 |
| 无资料支持 | 返回未知或澄清，不编造引用 |
| 资料冲突/更新 | 区分版本与来源，更新后词法/向量/缓存结果符合当前版本 |
| 删除 | 删除后词法、向量、上下文缓存等所有返回路径不再提供旧片段 |
| 跨用户 | 在召回与详情/引用读取时均核权限，不能仅生成后遮盖内容 |

以上为尚未交付的文档RAG模块的验收设计，现有片库索引不代表上述文档生命周期已实现；实际执行后再增加证据与完成状态。
