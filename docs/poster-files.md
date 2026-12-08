# 海报文件存储候选与迁移契约

[执行门禁](performance-execution.md#m2替换不必要的对象存储进程保留原图契约) · [当前部署](current-project-status.md) · [原图入口](../nginx/nginx.conf)

## 当前范围

这是 M2 的文件存储、HTTP读取和Java/Python写入候选，默认关闭，尚未部署或切换生产对象。现役 Java `PosterStorageService` 和 Python crawler 继续写 MinIO，nginx 与发布器也继续从 MinIO 读取。不能仅开启此候选并改 nginx 就宣称迁移完成；全量字节核验、增量收敛及回退仍是必须完成的后续工作。

候选沿用 Java、Spring 和现有 nginx 缓存。`app.poster-files.enabled=true` 创建 [FilePosterStore](../backend/src/main/java/com/gying/movie/service/impl/FilePosterStore.java)；只有另设 `app.poster-files.read-enabled=true` 才创建 [FilePosterController](../backend/src/main/java/com/gying/movie/controller/FilePosterController.java)。镜像准备阶段保持读开关关闭，不让不完整副本成为正式读取入口。`app.poster-files.directory` 必须是专用绝对目录，父目录已存在，不能指向旧 MinIO 内部目录。生产原生 Docker 卷的初始化、权限和挂载另经完整运维门禁，本候选不会自行挂载或改写生产卷。

## 文件与并发契约

对象键是不可解释的标识，UTF-8 长度不超过 1,024 字节；存储路径仅使用键的 SHA-256，不把对象键直接拼成磁盘路径。因此大小写不同或包含特殊字符的 S3 键不会映射为同一个 Windows 文件名，也不会成为路径穿越。

专用根目录含 `.gying-poster-files-v1` 归属标记、`metadata/<key-sha256>.json`、`pending/<key-sha256>.json`、`locks/<0..63>.lock` 和 `blobs/<key-sha256>/<random-version>.blob`。元数据记录原始键、不可变数据文件名、长度、独立内容 SHA-256、MIME、原始不带引号的 ETag、修改时间及受限对象响应头。multipart ETag 只作为不透明校验器保存，不当作内容摘要。`put(key, bytes, contentType)` 用于新图片；`importFrom/import_from`先取得同键锁再打开来源GET快照，原字节与响应头来自同一表示，避免先GET再等锁把新写入覆盖成旧副本。

写入先完整流式写入私有临时文件并验证声明长度，对数据文件执行 `force(true)`，原子发布不可变版本并同步目录，最后原子替换且同步元数据目录。原子移动或目录同步不受支持时失败，不降级为普通覆盖。新建存储根、锁及数据目录的目录项也同步；这要求 Linux 原生文件系统，Windows 上的无同步单测不构成生产持久性证明。

64 个固定锁桶同时使用进程内锁和 POSIX 记录锁，写入与“读元数据并打开数据文件”受同一锁保护；跨语言接入须使用相同键哈希/桶编号及 `fcntl` 记录锁，不能以 `flock` 冒充互通。读取打开后持有文件句柄，即使旧版本在覆盖后被移除，原请求仍返回对应旧元数据的完整旧字节。元数据、锁或数据目录异常及符号链接替换拒绝访问，不能把存储损坏误记成对象不存在。

已提交新版本后清理上一数据文件，失败保留且记录延期；中止发生在数据落盘、元数据发布前可能遗留不可达数据文件。当前没有自动扫描/删除孤儿文件的工具，迁移与长期运行门禁必须计入这些文件并制定安全回收策略。不要手工扫描生产 MinIO 底层目录代替 S3 导出，也不要删除未核对元数据引用的 blob。

## Java/Python写入与恢复

Java `app.poster-files.write-mode` 与 Python `GYING_POSTER_WRITE_MODE` 使用同样的 `minio/mirror/files` 三种值，默认都是 `minio`。Python文件路径由 `GYING_POSTER_FILES_DIRECTORY` 指定；[poster_files.py](../crawler/poster_files.py)和Java实现使用相同格式、键哈希、64桶及POSIX记录锁。两进程必须挂载同一原生卷并使用相同UID/GID；跨语言HTTP回调不参与写入，不产生backend↔crawler依赖环。

| 模式 | 写入顺序与失败行为 | 适用阶段 |
| --- | --- | --- |
| `minio` | 原MinIO写入；不读写候选文件层 | 默认/现役 |
| `mirror` | 同键锁内先暂存新字节并持久化pending，上传MinIO，读取其实际ETag/时间/MIME，再持久发布文件元数据并清pending；两侧完成才返回键 | 影子准备及切读后的回退保留期 |
| `files` | 只写文件，不初始化MinIO客户端或访问旧桶；有pending的键拒绝纯文件覆盖 | 完成全部迁移门禁后，尚未默认启用 |

MinIO与文件不是原子事务。上传已完成但响应/HEAD丢失、进程中止或本地发布失败时，MinIO可能已是新表示；保守保留pending，业务不返回该次成功，文件读取与纯文件写入对该键拒绝。不能删除标记“修好”它；必须保持原读入口，从MinIO在同键锁内重新GET导入并核验，或完整重试镜像发布，成功持久化后才清标记。中止后的pending和孤儿文件均进入切换审计；存在未决标记就不能切换或宣称即时回退。

Java上传/TMDB/季海报使用同一适配器。Python仍保留原prefix列举和尺寸/扩展优先级：`mirror`遇到已存在MinIO海报先导入其实际GET表示再返回；`files`仅对原有限候选键进行文件存在性/完整性检查，不做全目录扫描。失败不把未镜像的键登记为成功；正常`minio`链路保持。

## HTTP 读取契约

候选 `/media/**` 仅允许现有 `mv/tv/ac/tmdb/manual` 图片命名空间与 AVIF/WebP/JPEG/PNG/GIF 扩展，拒绝 `.`、`..` 路径段、私有前缀、非图片和写方法。存储层可以保留其他原始键，但此入口不会公开它们。请求参数不能覆盖 MIME、响应头或变成 S3 列举操作。

冷读先按打开句柄校验长度和 SHA-256，再由 Spring 的 Resource/ResourceRegion 转换器流式输出相同字节。响应使用原 MIME、ETag、修改时间及允许的 `Cache-Control`、`Content-Disposition`、`Content-Encoding`、`Content-Language`、`Expires`、`x-amz-meta-*`；不允许元数据注入 Cookie、认证或跳转头。

显式处理强/弱 ETag、通配与列表，遵守 If-Match/If-Unmodified-Since 和 If-None-Match/If-Modified-Since 的优先级；If-Range 不匹配或是弱校验器时发送完整表示。Spring 负责单段、多段、后缀与不可满足 Range，HEAD 不发送正文。同秒同大小覆盖必须改变基于内容的校验器，不使用文件长度与秒级修改时间拼造 ETag。不存在返回 404；损坏或存储故障返回 503，不返回部分图片。

原型验证发现：简单 nginx 静态 alias 会丢掉来源 ETag 的条件请求语义；完整静态方案需要额外校验请求、内部字节服务、NJS 头恢复和删除竞争回退。该原型已在隔离环境验证，但尚未被采用或部署。当前先比较“现有 backend 在缓存未命中时流式读取 + 原 nginx 缓存”，没有新增常驻进程；只有字节/MIME/条件请求一致且固定预算下总体收益成立，才决定最终读入口，不提前承诺 nginx 内核直出收益。

## 可重复验证

本机 Java17 定向回归：`mvn -q -Dtest=FilePosterStoreTest,FilePosterControllerTest,PosterStorageServiceTest test`。真实目录同步和跨进程行为必须在原生 Linux 卷验证：

```text
python -X utf8 tools/tests/poster_files_linux.py
python -X utf8 tools/tests/poster_files_linux.py --run
```

默认只展示计划；`--run` 使用已缓存固定镜像、新建且带唯一归属标签的测试卷、无外部网络的临时MinIO及仅共享其loopback的Maven/Python runner，非root、不挂载生产数据或凭据。临时桶使用随机fixture身份和归属标记，与生产对象无关。只移除本次核对标签的容器/测试卷，结果与日志保留于 Git 忽略的 `tmp/poster-files-linux-*`。测试包括真实fsync、原图与头、同秒改写、并发、Java/Python互读与记录锁、真实MinIO镜像、已打开读者、符号链接/损坏拒绝，以及数据/元数据/源写入后独立子进程立即退出的恢复；不等价于真实断电或宿主磁盘故障证明。

## 公开原图的验证副本

[poster_copy.py](../tools/maintenance/poster_copy.py)默认只读列举并输出计划；`--execute --output <仓库外新目录>` 从现有本机MinIO仅GET公开图片，不改源对象、桶策略、账号或正式入口。工具新建唯一标签的原生验证卷，接收进程无网络、1CPU/256MiB上限，不接收MinIO凭据；宿主以有界流传输，每张图分别在源流和落盘后计算SHA-256，核对长度、MIME、ETag、时间及允许元数据。限制最多30,000对象/2GiB，单对象不超过64MiB，开始前核验原生文件系统剩余空间。原始S3响应头来自同一GET快照；遇到标签、对象锁或加密等未承接语义即停止。

工具保存前后列表、每键摘要/元数据清单、worker源码hash及最终回执；验证卷保留，容器退出后移除，只删除本次标签核验过的容器。即使返回完整，也只表示复制窗口内逐对象验证与前后列表一致，不证明全局事务快照或不存在同秒改写；不能直接把验证卷接到生产。实际切换仍需全部写入者进入镜像、备份/恢复、pending审计和最终增量收敛；未完成继续MinIO主读。

[poster_copy_audit.py](../tools/maintenance/poster_copy_audit.py)对已完成回执及卷归属进行核验后，使用当前编译的Java读取器逐对象比对同一清单，包含SHA-256、长度和所有保存的表示元数据。参数为`--copy <副本输出目录> --output <新审计目录> --java <Java17路径> --libraries <现有runtime lib目录>`；无网络、1CPU/256MiB容器和128MiB Java堆，不携带MinIO凭据，不改正式入口，审计后保留验证卷。Java读取器初始化时可补齐其格式的目录/锁并同步，故仅用于独立验证卷，不作为生产卷的只读检查命令。

## 验证副本的加密与恢复

[poster_copy_recovery.py](../tools/maintenance/poster_copy_recovery.py)只处理已完成且归属明确的原图验证副本，不归档生产MinIO内部目录。默认计划模式，参数为`--copy <原副本目录> --output <仓库外新备份目录> --key-config <已有受限运维配置>`；增加`--execute`才创建归档和新的隔离恢复卷。配置仅使用已有`age`、`ageIdentity`及`backupConfig`指向的公钥路径，私钥保持仓库外，不打印凭据或生成明文宿主归档。

工具先核对清单数量、字节、唯一键、摘要和卷标签，冻结清单指纹；将只读挂载的副本流式送入现有加密备份工具。完整认证解密通过后，再直接解密到无网络的独立原生卷；恢复使用1CPU/128MiB临时进程，只有新卷初始化短暂取得目录权限能力。归档最多2GiB，归档与恢复的额外预算为4GiB，原副本和旧备份均不清理。提取回执的`javaFullAuditPending=true`如实保留，必须另运行`poster_copy_audit.py --copy <恢复输出目录> ...`取得全量Java核验结论，不能回写旧回执伪造验证时序。

12月9日验证副本归档为1,311,736,680B，完整认证解密及隔离提取通过；后续Java核对18,359对象/1,250,296,400B，原字节、SHA和全部表示元数据一致、pending=0。归档与恢复回执在`G:/gying-backups/poster-files-verification-20261209/`，最终Java回执在`E:/gying-tools/releases/performance-m0-20261208/poster-recovery-java-audit-accepted-20261209/`。它证明独立原图副本可恢复，不证明当前MySQL、配置、账号、任务状态和正在变化的MinIO具备同一生产恢复点；新增归档/恢复卷的占用不能记作节省。

## 固定预算HTTP影子比较

[poster_http_shadow.py](../tools/maintenance/poster_http_shadow.py)编译[最小Spring探针](../tools/benchmarks/PosterHttpShadow.java)，调用当前实际文件存储/控制器，不运行真实数据库、Redis、调度器或发布。参数为`--copy <验证副本目录> --output <仓库外新目录> --java <Java17路径> --libraries <现有runtime lib目录> --samples 80 --minio-native-volume`。两个候选源各限1CPU/256MiB，Java堆128MiB，同一临时nginx限64MiB，使用已缓存固定镜像、随机fixture身份和同样的缓存配置；每个源使用含run ID的唯一DNS别名，逐个缓存绕过响应断言nginx实际上游IP/端口与已核验容器一致。不能只凭相同字节/ETag认定请求打到候选源。只清理本次归属核验后的临时容器、网络和MinIO样本卷，原图验证卷保留。

可选`--include-source`仅匿名GET当前公开原图：临时nginx观察者接入现有nginx→MinIO网络，不更改生产容器或权限。现役MinIO仍使用真实9P挂载及原配额，因此这部分是在线只读观测，不是控制了全部资源变量的实验。工具禁止私有路径、超预算样本和不支持的multipart ETag/扩展对象头；本次样本不能外推这些表示的生产性能。

源身份审计发现，早先含现役源的观察者同时加入两个都声明`minio`别名的网络，未断言最终上游地址；因此此前“原生MinIO 9.226ms→文件4.348ms、同配额快2.1倍”不成立为受控结论。无法逐请求证明旧流量去了哪个源，不追认其身份，也不改写原回执。审计为`E:/gying-tools/releases/performance-m0-20261208/poster-shadow-origin-audit-20261209.json`；旧tmpfs、宿主转接和重名网络样本均保留，但不计入受控收益。

修正后使用五个命名空间的80张原图/5,136,548B，按大小边界和确定性抽样，三轮交替源站顺序。每入口240次缓存绕过/240次命中；每次绕过均核对实际源身份。完整字节/SHA、MIME/ETag、文件与现役源的原mtime、HEAD、304正文/校验器、Range正文/长度/Content-Range及If-Range回退通过。这不是清除OS页缓存后的磁盘冷读，也不是生产流量分布。

| 入口 | 绕过缓存中位 / 样本95分位，ms | 绕过缓存最大值，ms | 缓存命中中位，ms |
| --- | --- | --- | --- |
| 同配额原生卷MinIO | 2.985 / 4.145 | 10.125 | 1.734 |
| 原生卷Java文件候选 | 4.260 / 5.913 | 34.705 | 1.773 |
| 现役9P MinIO只读观测 | 9.028 / 14.866 | 18.855 | 1.824 |

再以`--repetitions 13 --warmup-rounds 2`扩展，每源每种缓存工况三批各1,040次、合计3,120次，禁止该负载读取生产源。每次绕过仍核对上游身份；相同配额、数据与代码指纹的无JFR结果如下：

| 入口 | 绕过缓存中位 / 样本95分位，ms | 绕过最大，ms | 命中中位，ms | 源CPU/绕过请求，ms |
| --- | --- | --- | --- | --- |
| 原生MinIO | 2.910 / 3.943 | 21.999 | 1.711 | 2.167 |
| Java文件候选 | 3.308 / 4.595 | 29.624 | 1.711 | 2.250 |

CPU由同源cgroup累计量按成功请求归一，含少量探针/短暂空闲，不是全链路CPU。文件候选未显示读路径或CPU优势，命中基本相同；仍有尾部尖峰。未附加JFR的前一批隔离扩样方向一致（3.040/3.384ms）。最小Java并非现有backend的增量内存，不将其RSS与MinIO相减宣称净收益。源观测与样本原生MinIO的对象规模、配置、配额和运行期不同，只提出“先验证原生挂载保留S3”的假设，不把约三倍差异全部归因于9P。

`--diagnostics`仅在无生产凭据的隔离Java记录GC/安全点日志和最多16MiB JFR；日志旋转最多保留一个4MiB历史文件及当前文件，不附加生产JVM。工具记录cgroup CPU/限额/内存事件、GC和编译计数及请求时间。诊断批次存在GC/JIT/CFS开销，但最大请求尖峰未与GC重叠，不能直接归因于GC；时间关联还受宿主/guest时钟精度限制，采样分配权重不作精确总量，诊断耗时不当无探针基线。

最终回执分别为`E:/gying-tools/releases/performance-m0-20261208/poster-http-origin-verified-20261209/result.json`与`poster-http-steady-verified-20261209/result.json`；诊断材料为同根`poster-http-profile-20261209/`。每轮记录源码/编译类/清单指纹、计时和上游身份；两最终目录的`sources/`另保留与预运行指纹逐字节匹配的执行源码/类，`source-freeze.json`如实记后续归档时间，不改写原回执。原读观测轮源运行态不变，临时设施全部清理。结论是保持文件候选关闭，不按旧2.1倍结论进入生产迁移；先核保留MinIO的原生卷路线及现有backend增量资源/维护成本。

## 允许上线前的剩余门禁

1. 核对全部 Java/Python 写入与 nginx/publisher/备份读取者；迅雷 SDK 的独立云端 S3 上传仍需原依赖，不能因停 MinIO 就移除它。
2. 当前生产范围的加密备份、认证和隔离恢复通过；已完成的验证副本恢复不替代此门禁。预算同时容纳原对象、新卷、备份、写入增量与回退保留期。全量从 S3 API 流式导出，核对每键、原始字节 SHA-256、长度、MIME、时间、ETag 和对象元数据，不能只比较数量或 ETag。
3. 全部写入者先接入共同适配协议。明确主存储、镜像写入失败、重试/幂等、每键互斥及中止恢复，未镜像成功的键不能悄悄参与切读。未解决双写不一致前保持 MinIO 主读。
4. 固定数据与 CPU/RAM/磁盘配额下比较冷/热读取、自然新增/覆盖、传输与后台 CPU/内存；既有 nginx 命中必须保留。解释尾部、测现有backend增量成本，并评估锁/同步/未决恢复/备份接线的维护负担。已校正的源身份与扩样对照未证明文件替代具备读性能、净资源或维护优势，文件生产迁移不获准；原生MinIO路线也须同规模及完整迁移门禁，不能把小样本当正式存储验收。
5. 安全与备份入口随迁移更新，只暴露原图片路径，保留私有对象拒绝。切读后的新增/覆盖必须仍能在旧入口恢复；未追平时不承诺即时回退。自然周期通过后才单独停用旧 MinIO，删除旧副本另按对象清单确认。
