# 性能阶段依赖与能力清单

[阶段方案](performance-execution.md#5-阶段执行顺序) · [当前运行](current-project-status.md) · [发布与重试](social-publishing.md)

整理于2026-12-09。以本地提交源码、运行时镜像/只读配置和计划任务枚举作证；没有重放QQ消息、触发转存/发布、启动任务或探测私有对话。启用配置只证明可用路径，不等于窗口内有业务流量或已端到端验收。

## 网关与调度边界

| 能力 | 所有者及证据 | 当前事实与裁决 |
| --- | --- | --- |
| QQ 群接入与业务检索 | OpenClaw启用唯一`qqbot` channel，1.7.2受保护插件负责官方消息接入、slash命令和GYing查询；实际配置指向backend `/api/qq-bot/search-reply`。backend提供搜索/上下文业务，另有旧OneBot入站适配；`QQ_BOT_ENABLED=true`不证明旧OneBot客户端仍在使用，NapCat保持停用。 | 这是传输网关与业务服务的分层链路，不是可互换的两个群机器人。运行配置另启用`codex`插件；不能仅因共享片库/LLM就停用OpenClaw而丢失其消息入口、命令路由与扩展执行。 |
| OpenClaw QQBot 安全与恢复 | 运行时配置有`plugins.allow`三项、插件`entries`两项、唯一`plugins.load.paths`；运行镜像 `ghcr.io/openclaw/openclaw:2026.6.11`，health=healthy，RestartCount=0。插件包仅一份并启用channel。 | 唯一插件路径、非命令消息前缀分流、管理员命令白名单与未授权拒绝守卫已在实际加载副本中读到；仓库脚本同时负责同步受保护运行副本、UTF-8搜索进度和群图片回复。本次没有实发消息，活体端到端仍待自然观察。 |
| QQ 每日推荐 | backend `QqDailyRecommendationScheduler`每60秒按配置检查，使用`QqOfficialBotClient`官方API；容器运行环境中`QQ_BOT_ENABLED=true`，配置版本/接收群和自然出站另按现有状态手册审计。 | 后端专属调度，不由OpenClaw cron或social-publisher代替。部署变更可能引发群外部副作用，性能采样不触发调度或手动发送。 |
| QQ 频道发布 | 宿主任务`GYing QQ Channel Auto Post`为Ready，Daily触发、单一PowerShell入口；当次已读下一计划时间并确认任务身份。 | 在主机脚本和腾讯频道 CLI 调度，独立于OpenClaw实时群插件、backend QQBot每日推荐及social-publisher。任务计划存在/ready不证明当天实际官方帖子成功；真实发送不可用于探活。 |
| 多平台 QQ/微博发布 | backend与独立`social-publisher`双侧，目标/日志/两发布状态卷由自己的状态机协调。 | 不属于OpenClaw或 QQBot频道消息的可互换worker。状态`PUBLISHING/UNKNOWN`及外部发布审计不允许为停服务而重放或直接重置。 |
| Web AI与本机Agent | Next.js→backend任务状态机→Agent主动领取/续期→模型/片库；Agent受管独立进程。 | 不能将活跃OpenClaw Gateway和影视Research Agent仅因都含LLM而合并；认证/任务所有权、工具权限、持久状态和超时恢复不同。 |
| 动态影片详情HTML | `frontend/src/app/movie/[id]/page.tsx`是实际服务端组件，按ID以`no-store`请求backend，区分404和后端失败，再将完整详情交给客户端组件；根layout提供Metadata及AntdRegistry。 | “页面全部use client”不符合当前源码。直接静态导出会失去按新ID读取、刷新后404/失败与详情HTML契约，约70MiB进程内存不能作为零成本可删除预算。保留Next服务端，后续只针对实测的重复请求/浏览器工作优化。 |

生产OpenClaw本次被动窗口中，60个非loopback网络采样区间有51个存在字节增量、9个为零；这只证明一般网卡活动，不能归因到QQ群消息、插件或具体工具。运行配置、容器healthy和固定插件路径证明启用/就绪，不证明能力调用频率及群内用户接受度。

## M4调用观测与边界

12月9日13:19（Asia/Shanghai）只读数据库汇总：近七天有233条已开始的Resource Hub任务；按创建日期选出的16条social_post_log当前为POSTED。任务墙钟包含backend/网盘/远端等待、可能重叠，不是source进程的忙时；POSTED是已记录状态，不是本次独立远端核验。当前还有4条RUNNING/UNKNOWN任务汇总与4条不确定发布记录，未重置或重放。回执`E:/gying-tools/releases/performance-m0-20261208/service-work-audit-20261209.json`只保留时间/来源/状态计数，不含payload、用户、目标地址、正文或凭据。

当前两个容器从12月7日起运行，日志并不覆盖完整七天。source已有155个GET、60个POST方法响应事件，但现役日志不记录路由、状态或持续时间；这些事件不能区分health与业务，也不保证Docker日志时间等于请求完成时间。publisher只有启动日志，零匹配不能推断没有请求或没有发布。旧标准HTTP日志解析得到0，仅表示格式未匹配，方法事件复审另存`service-duty-log-review-20261209.json`，不改写原`service-duty-log-20261209.json`。

源账号读取performance_schema累计Worker摘要被1142拒绝，触发器权限也未观察到；不能据不可见数据认定SQL没有成本或生产不存在触发器，不为性能审计增加权限。source/publisher占空比、冷启动、扫码/互斥/在途恢复和总资源门禁尚未成立，当前继续常驻。后续应取得有界完整调用/持续时间与自然周期证据，不以任务频次简单除以七天替代忙时测量。

同日只读镜像核对：publisher440,671,481B、source74,711,476B、frontend67,218,214B，现役身份未变。旧publisher1.61GB不是本轮起点；这些是镜像逻辑大小，共享层/宿主物理回收另计。既有Chromium、腾讯CLI与持久会话仍属于实际功能依赖，不能只为数字删除。镜像回执为同根`m4-image-size-current-20261209.json`。

M4较新交付：12月10日19:11只上线source分钟聚合观测，保留常驻与原存储；冻结现役77项回归和三对12案例全部门禁通过，首120秒3份摘要/零丢弃成立。publisher原49项回归候选开销失败；延后序列化/复用URL的下一候选现役运行时50项全过，正式无profiler48,000次仍有7例CPU/1例P95失败，当前形态停止准入、现役未变。七日及首次业务/会话/在途恢复继续未验；保留source自然观测，不重复失败形态。工具、原始回执、结果口径和读取/回退见[调用观测手册](service-activity.md)。

## M2 对象存储删除条件

必须区分**MinIO SDK依赖与本机MinIO服务依赖**。`P2pCloudArchiveClient.uploadXunleiStorage`用SDK直连迅雷返回的云端HTTPS端点与临时凭据，域名受provider白名单限制，不使用本机poster endpoint。停止本机MinIO不会因此破坏这条云端上传链路；保留SDK即可，不需要重写迅雷上传器。之前把“SDK仍需保留”推成“本机服务不能移除”是错误推论，已纠正。

目前生产Java/Python海报写入、nginx `/media/`、发布图片消费者与备份仍依赖本机MinIO；未经[完整搬迁契约](poster-files.md#允许上线前的剩余门禁)验收不能停用。如果这些本机消费者全部迁出并通过一致性、恢复、净资源与维护门禁，本机服务可以移除而仍保留迅雷SDK。当前保留服务的理由是本机消费者尚未迁移且文件候选未证实净收益，不是云端SDK阻止关停。

下一条可测路线是只改MinIO**自有海报数据**的绑定/挂载层，不改其S3 API、迅雷动态外域请求、backend/S3写者或nginx URL。先在相同已缓存 MinIO镜像与固定CPU/RAM配置下，用全量公开对象的验证副本测原生Docker卷和现役Windows共享目录；已有1.25GB副本仅能证明对象可恢复，不能因为回执存在就承担额外重复数据而直接生产切换。若候选需新增超过已有验证/备份盘预算的完整复制、无法在线回退或无一致性检查点，则停止并继续调查现役挂载/MinIO CPU的根因。只有明确预期收益、系统可在线回退和预算获批后，才建立受保护的正式迁移清单，原源保留到自然写/恢复门禁通过后。

上述重新界定不等同于已经验证原生MinIO卷性能、实际零流量、关停能力、完整链路恢复或业务目标百倍；这些继续未决。

## 30 分钟只读资源观测

`tools/maintenance/runtime_cost_sample.py`读现有容器cgroup CPU、匿名与文件缓存内存、OOM/限额、I/O累计及网卡计数；后续版本还读取PID1进程I/O和线程CPU。原始30分钟版本未含I/O/线程字段，不回填旧样本。工具不产生HTTP请求、不调整容器、不登录网盘/模型、不写/清理对象。61行样本与身份回执在`E:/gying-tools/releases/performance-m0-20261208/runtime-cost-clean-30m-20261209/`；首次与文件树盘点重叠的部分窗口`runtime-cost-30m-20261209/`终止后保留，不作为基线。长周期任务、真实用户流量、JVM活对象与进程内堆不能由本窗分离；峰值是容器生命周期高水位，不是窗口峰值。

| 服务 | 内存中位；末值匿名 / 文件缓存 | 全窗CPU；每核均值 | 网卡无字节窗口 | 窗口内OOM/内存限额事件 |
| --- | --- | --- | --- | --- |
| backend | 780.60MiB；766.74 / 7.67MiB | 24.89s；1.383% | 0/60 | 0 |
| MinIO | 203.75MiB；131.16 / 67.61MiB | 82.78s；4.599% | 60/60 | 0 |
| OpenClaw Gateway | 332.91MiB；242.75 / 79.88MiB | 11.13s；0.618% | 9/60 | 0 |
| frontend | 69.55MiB；59.41 / 5.28MiB | 2.14s；0.119% | 60/60 | 0 |
| gying-source | 88.73MiB；74.39 / 11.32MiB | 2.80s；0.155% | 59/60 | 0 |
| social-publisher | 86.82MiB；73.62 / 8.70MiB | 2.30s；0.128% | 60/60 | 0 |

百分比以单核为100%，不是整机占比；backend已在窗口开始前约780MiB且此窗基本平坦，不能解释为新泄漏或优化后下降。MinIO在60个30秒无非loopback收/发增量区间仍耗82.78CPU秒；与旧65秒12.13%瞬时峰值是不同窗口/口径。零网卡字节不证明无内部磁盘、Unix/loopback调用。OpenClaw此窗约333MiB且仍提供独有网关能力，不因空闲CPU低就关停。

另两轮无业务请求窗口：10分钟MinIO耗21.27CPU秒（3.545%单核），40区间网卡与cgroup块I/O增量为0，但`/proc/1/io.read_bytes`增量21,378,762B，读调用25,556、写调用19,921、写字节0。5分钟线程窗口耗20.40CPU秒（6.798%），同样无网卡/块I/O增量，进程读13,487,155B；多个Go线程均名`minio`，按名称合计1,375 jiffies并不能定位某个goroutine，且会漏掉短命线程。9P不是普通块设备，块I/O为0不能推成没有文件系统工作；计数器不足以判定具体CPU根因。回执分别为同根`runtime-cost-minio-io-10m-20261209/`和`runtime-cost-minio-threads-5m-20261209/`。

该窗口的应用镜像/PID/启动时间/配额始终完全一致，容器OOM/max事件增量皆为0。运行采样脚本的每轮Docker exec/读取开销包含于目标cgroup的操作计数；没有增加监控sidecar或真实流量。结果不是RPS/分位延迟、完整6/24小时任务周期、进程GC后保留曲线或可删除实例的净成本。

能力配置与实际插件的脱敏回执为同根`capability-inventory-20261209.json`；不包含账号ID、白名单成员、密钥、对话或实际消息正文。采样工具后续完善了独立loopback计数、必需字段拒绝、源指纹与中断时`complete=false`回执；旧观测不具备的字段保持缺失，不回填或冒充新版本数据。

复用命令：`python -X utf8 tools/maintenance/runtime_cost_sample.py --output <仓库外新目录> --duration 1800 --interval 30`。时长限制60–1,800秒、间隔15–60秒；按实际容器ID读取，每轮核对镜像/启动/配额，计数器回退或缺字段就失败。`processIo`/线程只属于PID1，不代表有启动器的容器内全部子进程；cgroup CPU/内存属于整个容器。每次源文件及SHA、原始JSONL与结果均保留；一分钟`runtime-sampler-final-smoke-20261209/`验证新回执/loopback读取，不作为额外性能基线。

## MinIO 隔离挂载与CPU诊断协议

实际MinIO为`RELEASE.2025-09-07T16-13-09Z`、提交`07c3a429bfed433e49018cb0f78a52145d4bedeb`。按该提交核对`ProfileHandler`和`madmin-go v3.0.109`：`POST /minio/admin/v3/profile?duration=...&profilerType=cpu`会先停掉所有既有profiler，超时/断连会停止本次profile。它不是无状态的只读GET，当前不在生产调用，也不开放诊断权限或更改Prometheus认证。官方源码快照、hash及现役版本命令证据在仓库外`minio-profile-source-20261209/`。

[minio_idle_compare.py](../tools/maintenance/minio_idle_compare.py)和[隔离worker](../tools/benchmarks/minio_idle_worker.py)使用已缓存的同一MinIO镜像、临时随机账号、内部网络及唯一run别名；worker拒绝`minio`、`minio-server`、localhost和非fixture主机，不接收生产凭据。每个MinIO限1CPU/256MiB、worker限1CPU/128MiB，两种挂载顺序运行，不同时保留两份数据；不连接生产网络、修改原服务、改图或外发。`/data`与`/root/.minio`一并使用新原生卷或新9P目录，宿主底层G/E磁盘不同，不能把差异全部归因到协议。隔离服务复用旧root UID只是为了控制运行条件，不代表生产身份问题已解决。

命令为`python -X utf8 tools/maintenance/minio_idle_compare.py --copy <原图验证副本目录> --output <仓库外新目录> --idle-seconds 60 --profile-seconds 60`；默认80图，可加`--full-copy`使用18,359图原始清单，上限30,000对象/2GiB。每键从验证副本读出、核SHA，S3 PUT后再GET逐字节核SHA/MIME/ETag，服务器修改时间是本次导入时间，不冒充来源mtime。最多新增一份2GiB临时数据，另留64MiB诊断空间；已有副本、归档和恢复材料保留。测试后只清理经标签/绝对路径/归属标记验证的本次临时数据/卷/网络/容器；原图、验证副本、恢复卷与profile结果均不删除。

未加profile的空闲窗口按累计cgroup CPU、loopback/网卡和I/O差分计时；之后另取5–60秒CPU profile，ZIP最多8MiB、解压profile最多16MiB，存储在仓库外。解析器只读取bounded protobuf字段、函数/调用栈与CPU权重，不解包任意路径或保存敏感内存；相应边界、端点拒绝与归属清理均有测试。新数据域的scanner缓存、导入时间、预热、执行次序和原生产运行期不同，单轮结果不当生产P95、完整周期或迁移/恢复验收。

80图初试两侧都未重现现役4–7%单核CPU：原生卷60.375秒耗0.324CPU秒，9P耗0.521CPU秒；30秒profile前者只有0.07采样CPU秒、后者0，采样稀疏不做倍数推断。结果为同根`minio-idle-mount-20261209/result.json`，临时设施已清理。完整规模另作对照，不能用80图结果批准生产切换。scanner源代码同时承担数据统计、生命周期/复制和heal检查；关闭它、延迟校验或降低扫描频率不能在“不牺牲功能/稳定性”的约束下作为无损收益。

完整规模随后完成：两侧各18,359对象/1,250,296,400B的S3回读SHA/MIME/ETag通过，现役源身份/镜像/启动不变，所有本次临时数据/卷/容器/网络已移除。无profile的原生窗口60.453秒耗3.058CPU秒，9P窗口60.407秒耗0.302CPU秒；各无loopback/网卡流量。后续独立60秒CPU采样，原生6.75采样CPU秒中`NSScanner/scanFolder`包含3.16秒（46.8%），9P1.74秒中包含1.06秒（60.9%）；同一调用链多个函数的包含时间不能相加。两种挂载都存在后台扫描，短窗恰好落在哪个扫描阶段会显著改变数值，不能据原生窗口CPU更高反向宣称9P更优，也不能宣称换原生卷消除生产CPU。

回执为`E:/gying-tools/releases/performance-m0-20261208/minio-idle-full-mount-20261209/result.json`，原始profile、解析结果、执行源码及其SHA均保留；每轮都在新对象/新scanner缓存上运行，导入后只等10秒，再观察一分钟，尚未比较完整扫描周期、相同已成熟cache的CPU/成功工作量或生产进程函数分布。测得的是隔离副本的具体扫描开销，现役CPU归因仍未闭环。当前裁决：**保留原MinIO挂载与扫描行为，停止将原生挂载列为已经证实的优化**；进一步投入须先用完整周期和相同后台工作量作比较，不为已建立实验而推进生产迁移。

12月11日完整周期协议：在上述同镜像、配额及全量副本限制内加`--full-copy --scanner-cycles 1 --scanner-seconds 1800`；每臂准备最多30分钟，随后等待scanner空闲边界，再观察指定完成周期，扫描含预热最多30分钟。先核对fixture MinIO PID1身份，只记录其全部线程CPU秒、工作计数与有界I/O；探针开销计入。Prometheus公开认证仅用于无宿主端口的隔离内部网络，生产配置不变。v3会省略合法零计数，协议仅以v2显式零并重新读取v3作补证；未知/非零缺失、负数、非有限值、重复或小数均拒绝，不把缺失当零。

02:44–03:16（Asia/Shanghai）两臂分别完成18,359对象/1,250,296,400B的SHA/MIME/ETag核验及一个完成周期：

| 挂载 | 开始/完成周期增量 | 目录/对象/版本增量 | 测量墙钟 | MinIO PID1 CPU |
| --- | --- | --- | --- | --- |
| 原生卷 | 1 / 1 | 4,794 / 2,396 / 0 | 25.05秒 | 3.34秒 |
| 9P | 1 / 1 | 1 / 0 / 0 | 20.06秒 | 0.18秒 |

两臂开始计时时累计已完成6/21轮；新cache与不同导入耗时导致扫描历史不同，完成一个周期不等于遍历所有18,359对象。**实际工作量不等，`comparable=false`、CPU倍数为空、`migrationAdmitted=false`**；不能据3.34/0.18秒宣称任一挂载更优，也不按对象数归一化或自动追加轮次。`passed=true`只表示两臂对象/身份/周期协议完成，不是性能或迁移准入。原回执和冻结源码在同根`minio-scanner-full-cycle-v4-20261211/`；缺零计数的早期失败回执保持原字节。源MinIO实例/镜像/启动不变，独立标签枚举确认本次容器/卷/网络均已清理，原图验证与恢复卷保留。当前继续保持生产MinIO原挂载/扫描，不重跑同形态短窗；只有能控制同一后台工作量和成熟cache的新假设才重开比较。

## 共同种子与检查点预检

12月11日按现役提交补核`data-usage-cache.go`/`xl-storage.go`/`data-usage.go`：目录跳过依赖持久化`NextCycle`与路径hash，周期模数16；cache版本8使用zstd/MessagePack，主文件与`.bkp`均参与恢复，另有`.bloomcycle.bin`及background-heal状态。只复制图片或只等相同完成轮次，不能形成共同扫描输入。源码/hash在同根`minio-common-input-source-20261211/`。

共同种子工具只使用自有fixture，原验证卷只读，不接生产网络或开放宿主端口。全量S3导入后停止fixture，冻结原始数据域与scanner状态，逐文件核验后转移，最后才重开S3审计和检查点回放；MinIO1CPU/256MiB、worker1CPU/128MiB，数据2GiB、检查点64MiB，每阶段30分钟。跨平台挂载只接受已观察到的Docker Desktop路径映射并逐项比较真实来源/读写范围，不放宽到任意路径。

首次挂载/清理名称校验失败未导入对象；v1的容器/卷/网络已清理，但两个空宿主目录的删除被策略拒绝，保持原路径且未换方法删除。v2完成18,359原图的S3内容/MIME/ETag核验，检查点复制失败；独立小诊断确认9P写入时间会截断到整秒，而非NTFS理论100ns。v3在两侧测量前只把自有fixture物理mtime归一到整秒，未改原图或`xl.meta`内容；这不是生产时间精度/数据迁移变更。失败回执均保留。

| v3已验证项 | 结果 |
| --- | --- |
| 原始S3输入 | 18,359对象 / 1,250,296,400B，内容/MIME/ETag通过；S3修改时间为fixture导入时间，不冒充原来源时间 |
| 停止后的原生种子 | 19,675文件 / 40,413目录，payload1,258,127,932B，实际分配1,466,744,832B |
| scanner检查点 | 6文件 / 30,138B；完整输入SHA`939a26364bc4f32145144dffce095f8e63ddefd3d1ca8eee12d576ac9472309a` |
| 4KiB分配单位下保守空间上界 | 2,111,750,144B，含64MiB检查点预算；低于2GiB，但不是完整转移的实测峰值 |
| 完整转移/重开/回放 | 转移达30分钟预算后停止，未取得完整输入一致、S3重开或回放证据，不进入性能矩阵 |

11项协议回归中10项通过、1项POSIX小文件用例在Windows跳过；实际Linux检查点复制已执行，但不把它替代完整转移验证。v2/v3自有容器/卷/网络及数据目录独立确认已清理，原验证/恢复卷与生产MinIO保持。最终回执为同根`minio-common-seed-v3-20261211/`，时间诊断为`minio-timestamp-diagnostic-20261211/`及`minio-timestamp-seconds-20261211/`；本轮没有生产迁移、CPU倍数或新增生产收益。

下一步仅对迁移工具的目录创建/路径校验/复制阶段作有界归因，减少重复9P元数据工作须保持路径与校验安全；有可复现的改进再运行全量，不延长原时限、不删除必要输入、不重复原实现导入。[复现工具](../tools/maintenance/minio_seed_profile.py)与[worker](../tools/benchmarks/minio_seed_worker.py)以`--copy <原验证目录> --output <新的仓库外目录> --run`运行；默认只打印协议，仍`migrationAdmitted=false`。

### 迁移工具的目录成本归因

12月11日以冻结种子SHA`939a2636…`等距选择512个目录，补齐父目录及真实scanner路径共868个目录，复制6个检查点文件/30,138B；无S3导入、外网、生产挂载或宿主端口，worker1CPU/128MiB、临时数据64MiB、每阶段60秒。目录创建/分配检查/时间恢复三阶段，原路径实现9P合计75.653秒，其中重复`resolve/is_symlink`安全路径检查62.240秒，占82.3%；同窗原生卷三阶段0.938秒。它定位了工具成本，不证明全部30分钟超时都来自此项。

保持拒绝逃逸、所有层级链接和非目录父路径后，单遍`lstat`实现三阶段42.792秒；进一步以Linux `openat2`的`RESOLVE_BENEATH|RESOLVE_NO_SYMLINKS|RESOLVE_NO_MAGICLINKS`约束已验证根目录，文件操作锚定目录描述符，三阶段15.625秒。检查点复制分别0.645/0.440/0.337秒。各为单轮诊断，源顺序固定原生→9P，不能称稳定4.84倍或生产收益；完整转移仍未由这些样本证明。新路径API仅用于自有Linux实验，不引入业务服务或弱化缺少内核能力时的拒绝。

全量anchored首轮仍未准入：S3输入18,359对象/1,250,296,400B通过，停止种子19,675文件/40,413目录、payload1,258,117,068B、实际分配1,466,728,448B；检查点6文件/19,334B，输入SHA`5adbd290f5eab514734b592606bed33ddf7575c4f983596af5e8e0ee34535ef6`。该种子不同于上文v3，不混合两次状态或摘要。

| 全量转移阶段 | 墙钟 / worker CPU | 已取得证据 |
| --- | --- | --- |
| 创建与分配检查 | 378.917 / 42.505秒 | 全部40,413目录及父目录分配检查 |
| 逐文件复制 | 672.962 / 84.147秒 | 全部19,675文件复制核验后才删除自有原生源；复制527.386秒、父目录检查104.158秒 |
| 目录时间恢复 | 221.707 / 25.857秒 | 全部目录时间恢复 |
| 最终完整输入审计 | 未完成 | controller约1,802.2秒达到原1,800秒阶段预算；没有完整输入一致、重开S3或检查点回放证明 |

旧审计一次性构造第二份全量inventory及规范化JSON，代码层面存在重复分配；原全量调用没有中间进度和完整OOM/swap/I/O归因，**不能认定零条目已审计或把超时全部归因于内存**。回执`minio-common-seed-anchored-v1-20261211/`保留失败原字节；采样宿主正向增长1,323,704,320B低于2GiB，不是连续绝对峰值。Docker VHDX实际分配104,052,293,632B保持，guest清理不等于宿主回收；本次设施独立清理、原验证/恢复卷和生产四服务保持。

最终工具以逐行规范化摘要兼容旧JSON字节契约，用引用原行的索引逐项消耗验证，不再生成另一份完整inventory；anchored模式把目录时间恢复、命名空间遍历和文件SHA/长度/时间核验合为一遍，文件读取与目录操作均锚定已验证描述符。纯验证仍拒绝目录时间漂移，合并恢复只作用于自有fixture，链接/FIFO/多余/缺失/重复路径、超时和分配上界均不放宽。worker强制128MiB/swap0，宿主VHDX实际分配与目标盘剩余量另计；重开S3审计仍要求全部18,359对象，不回退到80图。

12月11日17:38最终38项在现役Python镜像全部通过、无跳过，包含真实Linux小种子转移、检查点故意损坏后回放、原始文件不变和完整命名空间拒绝；19,675/40,413形状的额外内存低于32MiB用例是**模拟文件系统**，不冒充全量磁盘验证。868目录/6检查点两侧均完成全部子集核验；原生合并阶段0.038秒、9P7.388秒，旧分离样本9P3.995+10.447=14.442秒，非同时对照，不作为稳定倍数或生产收益。worker cgroup峰值19,533,824B、OOM0，128MiB/swap0保持。

仅按目录线性外推合并阶段约344秒，加旧全量创建/复制约1,396秒，**尚未包含全量非检查点文件最终重读**；创建样本7.70→9.97秒也表明墙钟波动，不能证明完整阶段有足够余量。本单元不追加全量导入；下一次须先取得有界非检查点文件校验及资源成本，再决定是否用新机制重开一次全量。同输入/重开/回放未全过前不进入扫描矩阵或生产迁移。

原始归因为`minio-transfer-probe-v1/v2/v3-20261211/`；最终冻结worker SHA`64d484b1…`、38项运行时回归、子集结果及独立清理在`minio-transfer-preflight-v10-20261211/`，均在既有release根目录。修正前失败预检保留回执，不覆盖旧结果。复现`python -X utf8 tools/maintenance/minio_transfer_profile.py --seed <冻结种子目录> --output <新目录> --directory-api path|anchored --run`；不加`--run`只给协议，`completed=true`仅指有界子集，`fullTransferProven/migrationAdmitted`仍false。
