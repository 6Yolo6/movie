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

字段审计在实际加载的原型中逐条验证18,324份文本可由已持有Film字段及原数组精确恢复，指纹全同；18,324份字符串值均不同，精确去重没有收益。HotSpot compact-string编码下的文本载荷估算18,792,264B（约17.9MiB），不含对象头且不是实测RSS收益。当时仅提出按需生成索引字段，未实施或申报收益；后续两个原型与新SHA门禁见下节，不能借用本段回执放行。

`E:/gying-tools/releases/performance-m0-20261208/catalog-research-compact-current-verification-20261213/final-review.json`与`current-evidence.zip`冻结1,004份源/原始回执/XML/曲线及两份被测thin JAR，压缩约6.10MiB，ZIP/SHA/XML独立复核通过；依赖缓存及完整运行时未复制。两个全套夹具和字段审计夹具已清理，生产身份/配置/数据保持；本批只交付工具与证据，不部署或外发，`productionReady=false`。

### 12月13日按需索引字段与构建成本

只延迟文本的原型`82928a5f…`虽然契约/全量文档一致、活对象少约25%，首对初始化CPU比1.0843超过原1.05，已否决；后两对不能抵消，没有启动SQL/全套/HTTP或同版本重跑，原失败字节保留。下一原型不是重试：独立分支同时延迟文本和指纹，删除加载时全库计算、导出时再次构造的重复工作；查询DTO跳过原本马上删除的索引字段，共享分支格式及评分/排序/刷新/缺失态保持。

新外部类`d2d83156…`绑定现役`772d80a2…`，两分支契约、全部18,324文档及查询摘要一致。三对单消费者活对象比0.73794/0.73759/0.73702，分配比0.99550/1.00569/0.94017，CPU比0.91267/1.01567/0.90279，原筛选门槛通过；完整消费者预热单对少43,171,688B（约41.17MiB）。第二对CPU仍增加约1.57%，筛选容差不等于生产净降耗，也不是RSS/P95证明。

新测试JAR`48a554b9…`仅变Research四类，未移用前驱通过结果：真实MySQL两臂各30项、来源/SHA及摘要一致；兼容全套各2,096项（1,962通过/134环境跳过/0失败错误）、161类XML/逐testcase与156完整响应一致，规范摘要仍为`1ce7ea10…`。7个未部署套件及明确旧API测试继续保留，不宣称整个HEAD或全部集成路径通过。

完整构建测试CPU125.767546→132.860259秒（约+5.64%），cgroup峰值922,206,208→754,311,168B（约-18.2%）；页缓存和两进程RSS仍分别计量，不能把峰值下降当生产内存收益或扣除JIT/GC后放行。CPU增加原样保留，`totalResourceGatePassed=false`；未启动本候选完整HTTP/任务峰值/恢复或生产发布，先处理源码产物与可维护构建边界。

原始输入/类/SHA、SQL、XML、完整响应及每秒曲线冻结于`E:/gying-tools/releases/performance-m0-20261208/catalog-research-lazy-index-prototype-20261213/final-review.json`与`candidate-evidence.zip`，987文件、6,326,541B（约6.03MiB），ZIP/SHA/XML/响应/资源数字独立重算一致。12个profile、3个SQL与2个全套夹具实际清理，96依赖复用不复制；生产身份、数据与配置保持。

### 12月13日生产源码与编译归属

选取现役280个类家族对应的完整主源码：以`4132247`为底，AI/Research/Snapshot/TextIndex/PosterStorage五文件使用匹配现役的`156838d`版本；两个未部署文件存储源不纳入。仅生成隔离审计树，不改工作树业务代码，不把该树称为整个HEAD。

在1GiB/2CPU、无swap/外网/生产挂载的fixture内，17.0.20编译成功生成484类；相对现役485类有64个原字节差异及一个未生成的`CatalogTextIndex$Posting`。本机既有17.0.1编译器模块经实际来源/SHA校验、显式96依赖后，也完整编译成功，480/485类原字节精确匹配；四个ApiSecurityFilter类及旧Posting仍未完全复现。临时编译器仅用于隔离归属诊断，生产JDK/编译配置保持，不能据此认定必须永久维护双编译器。

现代编译器下四个安全类的指令投影一致，但投影未覆盖全部属性；现役ApiSecurityFilter外部类没有LocalVariableTable，而完整编译有，另三内部类原字节也不同。该线索不等于完整类等价，更不解释新Research候选的CPU增加。下一步统一可维护的源码/产物构建及处理遗留类边界，不长期靠手工补丁、降低编译诊断信息或多轨业务实现完成准入。

## 12月13日指纹复用与非调试契约

先从前驱冻结回执归因，不重跑性能失败版本：构建测试CPU增量7,092,713µs，首次观测测试JVM前的增量区间为[-1,105,189,432,557]µs，之后为[6,660,156,8,197,902]µs。增量主要发生在测试JVM启动后；这排除了“仅前置编译增加”解释，但不定位到具体测试、JIT或GC，也不能扣除任何成本。原+5.64%警告不关闭；原ZIP/SHA与推导见`catalog-build-cpu-attribution-20261213/result.json`。

[CatalogClassContractProfile.java](../tools/benchmarks/CatalogClassContractProfile.java)补查四个安全类：仅排除源文件/源调试扩展、行号及局部变量调试属性，保留代码、字段/描述符、方法参数名、注解、bootstrap及nest关系。四类非调试契约一致、未知属性为空；10项合成自测覆盖实际代码/参数/注解/nest/bootstrap变化不能被抹掉、未知属性、引用边界和modified UTF-8。这是诊断归属，不改变生产调试信息或授权替换安全类。旧`CatalogTextIndex$Posting`是无Serializable接口的私有static record，485个项目class的静态/字面量引用仅它自己，JAR资源无引用；任意动态反射未覆盖，仍不直接授权删除。原始结果在`catalog-class-contract-20261213/results/result.json`，统一可维护整树构建仍未闭环。

### 真实重复工作与最小新机制

[catalog_fingerprint_work.py](../tools/maintenance/catalog_fingerprint_work.py)默认只生成计划；`--run`仅在隔离fixture中以计数JCA provider委托原SUN SHA-256，核实际应用class来源/SHA，原class字节不变。计数不是延迟/CPU测试，不部署provider。现役`772d80a2…`与前驱`d2d83156…`的完整页和响应摘要一致，但前驱将初始化工作转移成重复热工作：

| 工作量 | 现役SHA次数 | 前驱按需版本 | 新快照缓存版本 |
| --- | --- | --- | --- |
| 首次200条文档页 | 18,324 | 200 | 200 |
| 32次同一热文档页 | 0 | 6,400 | 0 |
| 32次dense查询 | 0 | 640 | 0 |
| 32次重复dense候选查询 | 0 | 2,560 | 0 |

首屏指纹计算次数约少91.6倍，不是端到端加速91.6倍；全部文档仍需要全部指纹。原helper清单裸class名/G1参数校正和首个失败回执保留，未把错误协议的结果并入比较。

新外部原型`d2e97278…`让当前Dataset拥有有界IdentityHashMap指纹缓存，首次文档导出复用已构造的文本，后续读取不再算SHA；不把缓存放进ResearchEntry的record组件，否则会破坏未变更刷新时的equals复用。共享分支直接使用原指纹，TTL、筛选、排序、缺失态和公共响应保持。缓存最多等于当前docs数量；新Dataset替换时旧缓存一起释放，不另设全局缓存、过期放宽或ID跨代复用。

两分支契约、18,324文档及完整legacy摘要一致；全缓存/刷新/8线程首次访问契约通过：全量缓存18,324项，未变更刷新复用原Dataset且0次SHA，变更刷新新Dataset只缓存首200项、指纹改变且拒绝旧dense，旧Dataset可回收；8线程首次访问总计200次SHA且响应一致。首个并发探针对FrozenJdbc独立changedSummary的generation遗漏已纠正，原失败保留，候选源码和门槛未改，已通过的其他契约/计数未重跑。

三对原单消费者筛选通过：活对象比0.737020/0.737644/0.737759，分配比0.983151/0.978727/0.974340，CPU比0.971813/0.953757/0.874725。完整填满指纹缓存后的单消费者活对象124,257,808→79,869,608B（约-35.7%），只补足最坏缓存占用边界，不是生产RSS、完整HTTP或额外可叠加收益。17项计数/协议/刷新/并发/清理工具回归通过。

### 新产物回归与仍未放行的门禁

新测试JAR`7dc9a491…`仅变Research四类；真实MySQL两臂各30项、来源/SHA和摘要一致。首份全套中候选1失败/58错误均来自诊断探针反射旧私有`document(ObjectMapper)`签名，156响应未生成，因此该轮不能作等成功工作量性能比较。另建目录只让诊断序列化支持明确的新签名、使用单行临时map；业务源码/JAR、原测试名/断言、输入行、配置与限额不变，原XML/日志/曲线和失败保留，不改断言放行。

纠正后两臂现役兼容全套各2,096项（1,962通过、134环境跳过、0失败/错误），161类XML、逐testcase状态和156完整响应一致，规范摘要`1ce7ea10…`。7个未部署套件和明确旧API测试继续保留，不声称整个HEAD或全部集成路径通过；未把134项跳过算通过。

每秒曲线保留父Maven/子测试RSS及cgroup全成本：116/119个样本，构建测试CPU139.218412→146.122590秒（约+4.96%），cgroup峰值925,241,344→767,672,320B（约-17.0%）。未超过5%筛选容差不等于资源不增加，峰值下降不能抵消CPU增加；不扣诊断/JIT/GC成本，不重跑同版找更好的数字。前驱+5.64%和更早+16.4%峰值警告原样保留。

`E:/gying-tools/releases/performance-m0-20261208/catalog-research-fingerprint-memo-20261213/`的`final-review.json`、`candidate-evidence.zip`和`independent-review.json`冻结1,105文件、39,551,294B原字节，压缩9,157,793B，ZIP SHA`182442f6…`；原XML、完整响应、曲线、源码/类、纠正记录及清理独立复核通过。仅去掉两份summary中重复嵌入的文档副本，保留每臂原始result及摘要指纹/清理回执，不复制96依赖缓存；没有扩1200文件/40MiB预算。生产实例/镜像/启动/JAR保持，无部署或真实外发。

下一单元先选定唯一受管编译链和干净的现役兼容源树，保留调试/参数元数据，完成整树构建、可解释的class差异/遗留引用与相关回归；不能长期维护手工JAR补丁或双编译器。此后才决定本候选的足样本完整HTTP、任务/模型峰值、恢复和总资源验收。当前仅计数/缓存契约、离线筛选、真实SQL和现役兼容单元门禁通过；`singleMaintainableBuildGatePassed=false`、`headSourceRegressionPassed=false`、`fullHttpGatePassed=false`、`totalResourceGatePassed=false`、`productionReady=false`。

源码、类池、编译器来源、原失败、反汇编与回执冻结于`E:/gying-tools/releases/performance-m0-20261208/catalog-production-source-audit-20261213/final-review.json`及`source-evidence.zip`，955文件、5,129,885B（约4.89MiB）；字节、480个匹配及5个缺口独立复核，三个源码夹具实际清理。类池去除相同字节重复，未复制96依赖或把临时编译器二进制收入归档；`completeSourceArtifactGatePassed=false`、统一构建/HTTP/总资源/恢复仍未放行，无部署或外发。

## 12月13日唯一编译链与整树候选

[CatalogClassTreeProfile.java](../tools/benchmarks/CatalogClassTreeProfile.java)复用原非调试规范化，逐类核已有17.0.20整树产物，不重编应用或重跑性能版本：484类中420原字节一致、4仅调试差异、60有非调试差异；60类均存在concat lowering变化，共63个方法。没有未知属性。`String.valueOf(Object)`转换和bootstrap配方变化仍标为需要行为回归，不能抹去转换后称为生产等价；4项新合成自测及原10项自测在同一JDK通过。结果见`catalog-class-tree-modern-20261213/results/result.json`，原四安全类/旧Posting边界保持。

### 干净HEAD而不是拼接旧源码

从`cea9db8`的Git对象逐字节导出全部487份生产源码、资源、POM及测试，不读dirty业务树、不用Git archive换行转换，不覆盖五份旧源码或排除七个未部署套件。使用既有固定17.0.20/Maven镜像、离线只读依赖缓存、单臂1GiB/2CPU和96MiB临时目录运行`mvn test jar:jar`；POM未改，编译保留Java17调试/参数元数据。完整2,145项（1,994通过/151环境跳过/0失败错误）、167份XML通过，包括原Research57项、Snapshot10项、TextIndexView3项及当前FilePoster套件。

所有应用类实际从整树编译目录加载，501个class与生成薄JAR内容逐字节一致，薄JAR SHA`704709e7…`。构建CPU198.816803秒、峰值902,569,984B、162个资源样本全部计账；这是一次干净构建，不与旧tests-only回执相除报收益。`catalog-clean-head-build-20261213/`冻结685文件、14,422,229B原字节，压缩4,046,447B、ZIP SHA`7de754f5…`，Git对象/XML/JAR与生产身份独立复核通过。**干净HEAD的唯一编译链已证明可构建和回归，不等于它已经部署或与现役全部路径等价。**

### 当前API整合与真正的整树对照

将指纹memo机制接入当前HEAD共享接口：用`researchFilms()`、`researchText()`，共享分支返回`sharedCatalog.current().researchView()`并保持服务自身`cached`为空。两臂使用完整相同HEAD源树、JDK/Maven/依赖和相同真实RowMapper测试变体，业务源只差Research一文件；每臂都整树编译并生成JAR，**没有手工JAR overlay或永久双编译器**。原Research57项已在干净HEAD原样执行；两臂的mapper变体明确保留SQL NULL省略、导出全文指纹和夹具自动刷新差异，不能称为原样测试。另两项真实行快照契约不自动推进时钟，验证TTL前不变、显式到期后替换及返回值修改隔离；当前Snapshot/View套件直接使用其原夹具，未借自动刷新隐藏共享行为。

新基线/候选薄JAR为`384a6fd1…`/`54f458cd…`，候选Research外类`962dda0e…`，不是前驱`7dc9a491…`/`d2e97278…`。两臂各2,147项（1,996通过/151环境跳过/0失败错误）、168份XML，保留全部原HEAD用例名和执行状态，仅增加上述两项；156完整响应逐项一致，规范摘要仍为`1ce7ea10…`。基线501类精确复现干净HEAD编译类；两臂JAR除Research四类外全部条目内容一致、无删除，测试class与各自JAR绑定通过。原型源码仍在忽略目录及外部证据，不合入dirty业务树。

### 资源裁决仍然不准入

整树构建测试CPU172.161837→182.824054秒（**+6.19%**），峰值999,718,912→896,618,496B（约-10.3%），147/152个样本；同成功工作量下CPU超过既有5%筛选容差，峰值下降不能抵消。只读重算原曲线，10,662,217µs增量中首次观测测试进程前区间为[554,406,1,780,384]µs，之后为[8,881,833,10,107,811]µs；后段仍含父Maven工作，不能直接归因具体测试、JIT/GC或诊断探针。没有扣除成本、延长预热、改门槛或同版重跑；前驱+4.96%/+5.64%警告不关闭，旧活对象收益不能移用到新SHA。

`E:/gying-tools/releases/performance-m0-20261208/catalog-unified-memo-build-20261213/`冻结866文件、24,665,000B原字节，压缩6,829,874B、ZIP SHA`9e7c3e4e…`；完整源/测试变体/原响应/XML/两JAR/曲线独立复核通过，3个本轮构建和1个类诊断设施已清理，生产实例/镜像/启动/JAR未变。`resource-decision.json`明确停止本候选资源准入及完整HTTP矩阵，优先于`final-review.json`中未加资源条件的下一动作文本，原回执不覆盖。

本轮闭环的是干净HEAD与新候选的**单编译器整树构建、当前API回归和源/JAR类归属**。`jar:jar`生成的普通薄JAR没有部署所需入口，尚未执行正常package/repackage及提取流程；现役兼容、当前SHA的筛选/真实SQL、完整HTTP、任务/模型峰值和恢复均不能借旧通过结果放行。当前`singleCompilerWholeSourceCandidateGatePassed=true`、`sourceArtifactClassGatePassed=true`，但`runnableProductionPackagingGatePassed=false`、`productionArtifactCompatibilityGatePassed=false`、`resourceAdmissionPassed=false`、`fullHttpMatrixAuthorized=false`、`productionReady=false`。后续仅在有新的成本机制或确证测量缺陷时重开不同候选；否则保留现役表示，将工程转到独立的M4自然生命周期/M1保护与恢复门禁，不为清CPU警告重复同版实验。
