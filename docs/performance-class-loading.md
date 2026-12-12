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

下一B0工程回到已正确加载的Research紧凑表示：先补数组缺失态、混合JSON、共享分支及刷新契约，再判断其约20.5MiB单对对象线索是否有可重复净收益。该候选未被旧错误挂载结论否决，也未获生产准入；不同时组合tokenizer或重开失败共享/GC矩阵。
