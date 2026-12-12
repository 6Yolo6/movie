# 性能实验的类加载证据

## 不变量

JVM 候选实验必须同时证明输入、实际加载类及其来源一致。编译成功、绑定目录存在、两臂响应相同，都不能单独证明候选被执行。

- 类路径根必须包含 `com/gying/movie/service/impl/<类名>.class`；不能把包目录绑定成类路径根。
- 基线来自现役不可变 JAR；候选只覆盖指定类家族，其余业务类与依赖保持现役字节码。
- 在工作负载开始前，按类的 `ProtectionDomain.CodeSource` 读取实际 class 字节并核对 SHA-256。来源和 SHA 任一不符立即失败，不允许回退到 JAR 后继续计时。
- 冻结公开输入、探针、候选类、JAR、依赖与脚本；前后核对生产容器身份。实验断网、无宿主端口、只读根、单臂顺序执行，退出后按专属标签和实例 ID 清理。

## 可复现入口

[驱动](../tools/maintenance/catalog_loaded_profile.py)默认只做计划与只读身份核验；显式 `--run` 才创建夹具。[Java 包装器](../tools/benchmarks/CatalogLoadedProfile.java)在实际类加载来源校验后调用既有片库探针，结果保留 `loadedClass.name/origin/sha256`。根目录、Java 17、摘要、资源设置、Unicode 全覆盖与无效指标拒绝由[定向回归](../tools/tests/test_catalog_loaded_profile.py)覆盖。

参数为 `--family`、`--mode`、`--input`、`--input-sha256`、`--runtime`、`--candidate-classes`、`--probe-classes`、`--java`、`--output`；`--pairs 3` 固定 AB/BA/AB。目录均使用真实存在的根，输出必须是仓库外新目录；每臂 2 CPU、1GiB 内存且无 swap、Java 堆 128–512MiB、临时目录 64MiB。

`contract`/`contract-shared`以[合成JDBC探针](../tools/benchmarks/CatalogResearchContractProfile.java)分别加载现役独立/共享分支，10条行覆盖五类JSON数组及缺失字段、截断/指纹、分页、调用者修改、15类查询、变更/删除刷新与旧代释放；只作行为等价检查，不能据其运行时间评估性能。两分支各与自己的基线比较，保留共享分支与独立分支原本不同的字段/评分语义。

`unicode` 模式用旧 Stream 判定作参考，覆盖全部 Unicode 码点块、固定 UTF-16 随机串、孤立代理项、归一化、停用词/概念扩展及 6,000 字符截断；这是等价性检验，不是性能样本。`legacy` 覆盖完整消费者、查询与分页文档摘要；`research-legacy` 是单消费者离线分配/活对象观察，不代表 HTTP P95、生产 RSS 或容量。

## 12月12日证据与裁决

证据根为 `E:/gying-tools/releases/performance-m0-20261208/`，本轮生产镜像 `4c409419…`、JAR SHA `4827a1aa…` 保持不变。

- 撤回 `catalog-research-compact-prototype-20261212/prototype-summary.json` 的收益裁决：旧 compact 臂把 `candidate/com/gying/movie/service` 当作类路径根，未加载候选，原回执保留并新增 `classpath-correction.json`。它不推翻其他使用正确根的共享快照/JFR 结果。
- 校正后的 `catalog-compact-loaded-full-20261212/summary.json` 明确加载候选 SHA `020f58ee…`；全部查询/18,324 文档摘要一致，完整预热活对象单对 340,568,408→319,104,224B（约少 20.5MiB）。这是原型线索，不是三对性能门禁或生产收益；原紧凑表示未发布，数组缺失态、共享分支和刷新边界仍须另验。
- tokenizer 只把逐 token 的 `codePoints().anyMatch` 换成码点循环；候选 SHA `97154864…`。`catalog-tokenizer-unicode-20261212/` 的 4,194 用例全部一致；`catalog-tokenizer-full-output-20261212/` 的全部查询、完整文档与影片字段摘要一致；现役 JAR 下 25 项 Java 回归及独立 compile 通过。
- `catalog-tokenizer-screen-20261212/` 三对 Research 初始化分配比 0.7965–0.7977、活对象比 0.9995–0.9997；进程 CPU 比 0.7724/0.8438/1.0495，第三对接近原 5% 上限。分配下降约 20.3% 可复现，CPU 不稳定且没有实质常驻内存收益；初始化含建索引、八次查询及校验，不是纯 tokenizer 或线上吞吐结论。

现役 `/tmp/hsperfdata_gying/1` 已可读，允许列表内的12个JVM参数与既有baseline逐项一致；先前不可用观察不再作为当前阻塞。原型仍在忽略目录；没有修改生产tokenizer、给JRE加工具、强制GC或调整GC参数。

后续HTTP预检期间，另一业务交付将backend更换为镜像`d7f2fe2a…`、JAR `917e4d37…`。原`4827a1aa…`基线候选未通过产物身份闸门，尚未创建HTTP夹具；不能把旧筛选绑定到新JAR。19个相关片库/ICU类逐字节不变，仍为新JAR补三对同协议筛选，回执为`catalog-tokenizer-screen-current-20261212/`：响应摘要全部一致，分配比0.8014/0.8115/0.7977，CPU比1.0620/1.1984/1.0283，活对象基本不变。前两对CPU超过原5%上限，且分配未逐对达到20%筛选要求。**当前tokenizer候选不准入，停止HTTP矩阵和同条件重跑，不以旧基线的通过结果抵消失败**；计时包括JIT/GC/验证，未据此断言稳态回归根因。

[tokenizer产物工具](../tools/maintenance/catalog_tokenizer_artifact.py)重算六份原始回执与加载来源/SHA，只允许替换现有外部类；现役残留的旧`Posting`内部类保持原字节，不删除/改动。旧基线生成的实验JAR只变一个条目，未部署；新基线被工具直接拒绝。7项产物边界及加载/HTTP协议合计40项回归通过，六个筛选容器清理；无本轮业务部署、SQL/模型/任务修改或外发。原始失败文件与`final-review.json`保留，不申报HTTP/P95/生产RSS或整机收益。

Research紧凑表示随后修复两处真实契约缺口：非数组JSON保持字段缺失（SQL null与解析失败仍按原规则），共享分支仅使用现役存在的`films/text` API并保留原字段/评分，不调用未发布共享API。仅编译Research类家族，候选外部类SHA`ce66eeea…`，没有合并tokenizer或此前Research算法候选。五种数组、分页/修改隔离、15类查询、dense旧指纹拒绝、刷新及旧代释放在两分支分别与现役摘要一致；最终回执为`catalog-research-compact-contract-v2-20261212/`、`catalog-research-compact-contract-shared-v2-20261212/`，8项驱动回归通过。

新JAR/现役JRE下完整查询与18,324文档摘要一致，完整预热单对活对象340,706,224→318,956,320B（约少20.7MiB）；该单对热工作组墙钟反而增约11.5%，不能据局部内存收益推断加速。预先冻结的单消费者门槛为活对象至少降10%、CPU与分配各不增超5%；三对活对象比0.8596/0.8596/0.8582、分配比1.0269/1.0141/0.9587、CPU比0.9461/1.0178/0.8870，摘要全同，离线筛选通过。第二对CPU仍增约1.8%、第一对分配增约2.7%，5%只作筛选容差，未证明生产总资源不增加。

回执`catalog-research-compact-full-current-20261212/`与`catalog-research-compact-screen-current-20261212/final-review.json`绑定前置gate文件、来源SHA和原始结果，12个本轮最终夹具清理、生产身份保持。**只准进入真实SQL/完整回归与HTTP/峰值/恢复验证，不准生产发布**；下一步特别验证分页文档按需组装是否增加请求分配和P95，不能以释放缓存后低内存替代相同预热与任务周期。原型源保留在忽略目录及外部冻结证据，未改跟踪业务源码，不组合失败tokenizer或重开失败共享/GC矩阵。

## SQL与HTTP后续验证

12月12日[紧凑产物工具](../tools/maintenance/catalog_compact_artifact.py)逐份重算原始契约/完整文档/三对筛选，只允许Research四个类变化，其余JAR条目及编译元数据保持。不能把旧JAR的筛选自动移到新生产版本。

- [SQL驱动](../tools/maintenance/catalog_research_sql_contract.py)与[真实JDBC探针](../tools/benchmarks/CatalogResearchSqlProfile.java)默认仅计划；显式`--run`才创建断网、无宿主端口、标记隔离的MySQL。`catalog-research-compact-sql-v2-20261212/summary.json`两臂各30项通过，摘要`c4d32623…`一致，MySQL 8.0.46、实际类来源/SHA及冻结源复核通过，3个容器已清理。覆盖SQL null/JSON scalar/混合数组、审核/失效/软删除、零评分、指纹、调用者隔离、刷新复用、事务回滚及外部提交；仅证明冻结JAR`917e4d37…`的SQL/JDBC契约，不是现役性能或完整回归。
- `catalog-research-compact-http-smoke-20261212/`真实Spring两臂11类各10次，响应及已列鉴权/lease/加密重启恢复一致、18项设施清理；样本不足，`fullFixtureGatePassed=false`。随后正式矩阵因另一业务发布使生产JAR变为`0bb8fbd2…`而停止，`catalog-research-compact-http-paired-20261212/`为`complete=false/productionChanged=true`，18项设施均清理；这是版本失效中止，不是候选性能失败，也不是三对66,000次已完成。
- 现役JAR的31个相关片库/ICU类与冻结基线字节一致，只作结构兼容线索，不豁免现役产物/完整回归门禁。工具补齐精确挂载、标记父MySQL、30项/摘要/加载来源和失败清理非零退出，12项定向及产物/加载/HTTP边界合计51项通过；探针原字节未改，已通过SQL不重复运行。下一步先闭环原有测试的真实RowMapper输入及现役产物绑定，再决定新的完整HTTP矩阵；候选仍未发布，不申报生产RSS或百倍收益。

当时现役`0bb8fbd2…`的首份tests-only复制只替换原57项测试的三处JDBC stub，使两臂调用实际RowMapper；测试名、断言及原文档输入保持。两臂均53通过/4失败、0错误/跳过，57项执行状态及59次查询/176行SQL输入一致。四个共同失败已取证：SQL NULL在mapper后省略而不是显式NullNode；生产指纹由完整embedding文本而不是summary派生；两项测试在缓存建立后直接修改原docs，而映射后的缓存仍是初始快照。不能将真实行映射视为无损替代原Mock，不据此宣称生产缺陷或修改断言放行。中间文档仅`mediaIdentity`添加阶段不同，该回执不证明完整响应等价。实验候选`53207ac3…`只变四类、其余条目/编译元数据复核通过，仍不绑定旧筛选；`catalog-research-compact-regression-20261212/final-review.json`的25份约1.02MiB源/原始行/报告及原失败保持，未复制依赖缓存或运行时，生产未变。后续分层验证见下行，不能以共同失败或局部内存收益豁免门禁。

12月12日分层回归追加：原样`d5620e`的57项文档基线在`0bb8fbd2…`下全部通过；另建真实RowMapper的SQL套件，两臂57项原方法及2项普通服务的实际TTL/调用者修改隔离全部通过，156份完整返回值/异常逐项一致，仅排除返回顶层`queriedAt`，原回执摘要`ca48a953…`。SQL变体只作七处已列修正：三个stub、fixture列变化后推进测试时钟、两处从实际导出文档取得dense指纹，以及一处严格要求SQL缺失字段而非显式null；原显式null断言仍在原样基线中，未改成“null或missing皆可”。还修正旧适配将JSON别名数组转为空串的数据损失。当时生产Research类保持；`catalog-research-compact-regression-v2-20261212/final-review.json`的30份约3.46MiB原样/SQL源、响应、加载日志与XML已冻结，旧失败未覆盖。这是Research边界回归，不是全后端或性能准入。

随后`0bb8fbd2…`/`53207ac3…`两臂现役兼容全套各执行2,057项：1,923通过、134环境跳过、0失败/错误，161个应跑测试类XML齐全，逐testcase状态一致；Research的156份完整响应仍一致。独立复核按原JSONL顺序、仅删除`result.queriedAt`、UTF-8排序键与紧凑分隔符重算摘要`1ce7ea10…`，原回执及其摘要保留。范围明确排除7个未部署海报/共享视图套件，Snapshot和CatalogAi MySQL测试采用`156838d`的匹配API版本；两次先行基线编译失败、0测试和原日志保留，不宣称整个HEAD通过。134项真实SQL/Redis集成路径仍未验。

完整编译/测试cgroup峰值776,400,896→903,458,816B（约+16.4%），这是构建测试而非生产RSS，但不能从总成本账扣除或用同配额证明资源不增加。`E:/gying-tools/releases/performance-m0-20261208/catalog-research-compact-full-regression-v3-20261212/final-review.json`与`evidence.zip`冻结892份原字节约16.65MiB、压缩约2.53MiB，ZIP/SHA/XML/响应/来源及夹具清理独立复核通过；没有复制依赖缓存或运行时。复核时另一业务已将生产换至`772d80a2…`，因此仅旧产物单元/回归门禁通过，`headSourceRegressionPassed=false`、`realSqlGatePassed=false`、`productionReady=false`。下一单元先绑定新产物与可维护源码，再评估当前SQL/性能/HTTP及任务峰值/恢复；不挪用`917e4d37…`筛选，不重跑旧失败矩阵，不部署或申报生产收益。

同日现役源码复现：`772d80a2…`的27个片库类与`0bb8fbd2…`逐字节一致，差异限于另项QQ交付；首份发布目录的依赖缓存不完整，未将它当作实际classpath。复用与现役96个依赖逐SHA一致的既有缓存，以128MiB堆上限/2逻辑处理器/120秒超时Javac重编译409行冻结Research源，四类精确复现`ce66eeea…`家族，Java17及原调试/参数元数据保持；这些限制不是全进程RSS或CPU配额观测。`catalog-research-compact-current-artifact-20261212/preparation.json`与`final-review.json`的9文件约1.74MiB、源/类/依赖及前后生产身份独立核对通过；没有复制依赖、打包候选或启动SQL/HTTP/性能容器。只补齐原型源码与当前依赖绑定，不能移用旧测试/筛选，整树源产物差异、当前构建测试峰值及正式性能/SQL/任务恢复门禁仍未闭环，`productionReady=false`。

### 12月13日现役验证与字段归因

`156838d`的Research源在当前96依赖下精确重建现役三类，原型源精确重建四类；HEAD仍含未部署的共享视图API，不能整体构建dirty tree或用兼容夹具冒充整个HEAD回归。[加载驱动](../tools/maintenance/catalog_loaded_profile.py)与[SQL驱动](../tools/maintenance/catalog_research_sql_contract.py)新增显式`--libraries`，默认仍为`runtime/lib`，文件集合/SHA及运行后变化仍严格核对；复用既有96依赖而非复制或建立隐式目录链接。六项新增依赖边界及原相关产物/SQL回归共38项通过，SQL修改后26项相关检查复核通过。

重新绑定`772d80a2…`，未沿用旧通过回执：独立/共享两分支契约、全部18,324文档与查询摘要一致；三对单消费者活对象比0.8599/0.8602/0.8603、分配比1.0407/1.0330/0.9804、CPU比0.8354/0.9061/0.8645，原门槛下筛选通过。完整预热单对活对象少约20.9MiB，仍不是生产RSS或P95；真实MySQL两臂各30项、摘要及来源/SHA一致。当前测试JAR`9225b04b…`仅变Research四类；12个profile与3个SQL夹具已清理。

最新四个QQ业务测试文件纳入后，两臂现役兼容全套各2,096项（1,962通过、134环境跳过、0失败/错误），161类XML、逐testcase状态及156完整响应一致，独立摘要仍为`1ce7ea10…`。Snapshot/CatalogAi MySQL测试仍明确使用匹配的`156838d`版本，7个未部署套件及准备阶段0测试失败保留，不能宣称整个HEAD或全部SQL集成已过。每秒曲线记录父Maven/子测试RSS与cgroup：总峰值916,389,888→930,394,112B（约+1.53%），总CPU比0.9652；候选最终峰值在测试退出边界内首次观测到，不能据其事后RSS分配因果或扣除GC/JIT/编译成本。旧+16.4%原回执仍保留；当前总资源不增、完整HTTP、任务峰值与恢复门禁未闭环。

字段审计在实际加载的原型中逐条验证18,324份文本可由已持有Film字段及原数组精确恢复，指纹全同；18,324份字符串值均不同，精确去重没有收益。HotSpot compact-string编码下的文本载荷估算18,792,264B（约17.9MiB），不含对象头且不是实测RSS收益。下一最小机制为只常驻指纹、独立分支按导出页生成文本，查询DTO不构造马上删除的索引字段；共享分支仍须保留原文本格式。尚未实施，新SHA必须重过相关门禁，不能复用当前通过回执或据此申报额外收益。

`E:/gying-tools/releases/performance-m0-20261208/catalog-research-compact-current-verification-20261213/final-review.json`与`current-evidence.zip`冻结1,004份源/原始回执/XML/曲线及两份被测thin JAR，压缩约6.10MiB，ZIP/SHA/XML独立复核通过；依赖缓存及完整运行时未复制。两个全套夹具和字段审计夹具已清理，生产身份/配置/数据保持；本批只交付工具与证据，不部署或外发，`productionReady=false`。
