# 服务调用观测与按需运行门禁

[阶段方案](performance-execution.md#m4用能力和总成本决定服务是否存在) · [当前版本](current-project-status.md#当前部署与恢复基线) · [能力边界](performance-capability-inventory.md#m4调用观测与边界)

## 已交付范围

12月10日只给现役gying-source增加可关闭的聚合观测，保持常驻、原账号配置、SQL、MinIO及请求协议。`GYING_ACTIVITY_ENABLED`默认false，现役覆盖启用true。发布产物从12月7日现役镜像只叠加HTTP服务单元和观测模块；HEAD中的文件存储候选未带入。

publisher观测候选仅保存在源码和隔离实验中，`SOCIAL_ACTIVITY_ENABLED`默认false；现役publisher未更新。原候选49项回归通过但开销失败；纳秒计数延后序列化、复用URL的下一候选在现役Node22.23.2中50项全过，正式三对仍有7例CPU/1例P95失败，当前形态停止准入、不部署，不重复同条件矩阵。源码覆盖扫码轮询、CLI、浏览器和会话恢复，不能以省略完成/断连监听换低开销。

仓库的两个开关都默认关闭；现役source由单服务覆盖启用。发布必须沿用已记录的固定产物，不能从包含默认关闭存储/共享/Research/推荐实验的全工作树直接构建生产。publisher观测也不因代码已入库而获得启用资格。

## 累计摘要契约

source每约60秒及正常启停各输出一条`service_activity` JSON，不逐请求输出观测日志；原上游错误类别保留。每次进程启动产生新generation，纳秒来自单调时钟，墙钟只用于定位时间。

| 字段 | 解释 |
| --- | --- |
| `uptimeNs` | 当前generation自监控初始化以来的时长 |
| `busyNs` | 至少一个非health请求在执行的区间并集；重叠请求不重复累加 |
| `connectionBusyNs` | 至少一个HTTP连接存续的区间并集，包含保活等待 |
| `active/peakActive` | 当前/历次非health请求并发；不是CPU占用 |
| `connections/peakConnections` | HTTP连接数；空闲保活与业务工作分开 |
| `requests` | 固定方法/路由类别的累计开始、结束、在途、峰值、状态类别、完成/断连/异常、耗时总和及最大值 |
| `emitFailures` | 输出失败或队列已满丢弃的摘要数；累积计数仍保留，但故障期间并发轨迹可能缺失 |

路由只使用固定标签；动态ID、原URL、query、请求/响应正文、账号和凭据不进入摘要。方法仅GET/POST/OTHER，最多51种组合。单条摘要不随请求总数增长；测试以全部组合及21位计数估算约23.4KB，实际负载按已有10MiB×3日志轮转约束，空间不够保留完整七日就记为证据不足，不扩大配额。source只有一个最多容纳一条待输出摘要的队列，输出线程为daemon；堵塞不阻塞接收循环或无限延长退出。

HTTP请求在handler完成后结束；断连不会把仍执行中的工作提前结束。source当前业务在同步handler内完成，但backend、网盘及其他进程的后续工作不包含在source忙时中。异常退出最后一段未输出时无法恢复，不能把缺失当空闲。

## 结果与限制

现役Python3.12.14/Node22.23.2运行时分别验证冻结来源：source77项无跳过全部通过；publisher49项全部通过。当前HEAD crawler另有95项，77通过/18项独立存储环境跳过，不能替代生产候选的77项证据。

固定1CPU/256MiB、无网络/生产卷/端口，每臂四类各2,000请求、另200预热、4并发及Connection:close；AB/BA/AB共96,000次计时请求，响应摘要逐案一致。服务子进程CPU与RSS/进程高水位单列，观测器与服务仍共享同一配额。source12例CPU比率0.584–0.954、RSS最大1.0016倍、进程高水位最大1.0069倍、P95均未增加；候选每臂8,801个请求开始/结束一致，空闲退出/汇总/零丢弃通过。它只证明这些合成读与拒绝工况下汇总替代方法日志没有退化，不代表生产CPU收益或真实占空比。

publisher12例CPU比率0.500–1.983，多例CPU及P95失败；不按平均收益放行、不归零GC/JIT成本。十二个临时容器独立核验已清理，生产账号/任务/发布未被探测。原始回执和冻结源码在仓库外`E:/gying-tools/releases/performance-m0-20261208/service-activity-*20261210/`，保留失败构建和缺少测试Dockerfile的回执，不覆盖。

下一publisher候选使用同一生产基础镜像与全部覆盖文件hash绑定的标签，14份冻结文件和现役运行时回归逐hash一致。无CPU profiler的AB/BA/AB、四类各2,000次/臂共48,000次响应摘要一致，退出/OOM/计账和RSS/进程高水位通过；CPU比率0.676–1.935，7例失败，第二对missing的P95增4.542ms超门禁。六个fixture已独立核验清理，source/publisher生产身份保持。回执为同根`service-activity-publisher-optimized-overhead-v1-20261210/result.json`，当前候选结束，不用先前单对health诊断重裁正式失败。

19:11:51（Asia/Shanghai）仅source轻量部署通过；真实内部DNS的健康/匿名401/认证账号配置读取、本机与公网页面/API及有界启动日志通过，账号仍来自ENV且保持。3份线上摘要覆盖约120.31秒、3次验收请求、最大间隔60.23秒、在途/连接/丢弃均0；不是自然忙闲基线。backend/frontend/publisher实例、镜像、启动时间未变，未触发真实采集、转存、登录或发布。

12月11日00:40读取同一source启动代约19,828.85秒：103次请求、忙时并集1,740.54秒（8.78%）、峰值并发2、摘要丢弃0、最大间隔60.36秒，末时请求/连接均0。包含45次ingest、47次movie读取与2次publish接口调用；3次ingest断连不证明业务失败或应重放，计数增量只定位在00:09–00:10、00:21–00:22、00:23–00:24分钟边界，均早于其他交付00:37的后端重建。回执同根`service-activity-natural-20261211-0040.json`与`service-activity-abort-bounds-20261211.json`；这只覆盖约5.5小时且不独立验证远端发布，不能裁决停服务。源码已有8/16连接池和登录/PoW暖会话，不能重复实现连接复用或假设退出后账号ENV足以恢复全部会话。

## 读取与回退

`python -X utf8 tools/maintenance/service_activity_report.py --output <新的仓库外JSON路径>`只从现役source最近12,000行读取并校验白名单摘要，不落盘原业务日志。输出按generation区分累计窗口、请求数、忙时并集与已知缺口。它拒绝计数回退、未知字段、动态标签或不一致计账；七日完整标志要求同代含start、覆盖七日、间隔不超90秒且没有已知输出丢弃。重启、轮转或缺测不能推断为0。

现役版本与旧镜像统一见状态手册。回退命令：`python -X utf8 tools/maintenance/service_activity_release.py --output E:/gying-tools/releases/performance-m0-20261208/service-activity-release-20261210 --rollback`。仅恢复source旧固定镜像和观测false，保留当前SQL/对象/任务；先核对空闲与原账号ENV边界，新增运行态账号配置或在途工作时不能直接重启。现役Compose链和回退覆盖位于该仓库外目录。

## 下一验收

继续取得source真实调用者、10分钟/6小时/24小时任务及七日覆盖；例行重启须按启动代保留覆盖/缺口证明，不为同代七日标志停掉重启。缺少账号登录/外部发布周期时单列未测。publisher当前观测形态停止准入，不启动按需迁移；只有新的可复现成本机制及完整计账证据才重入筛选。

只有首次业务就绪、并发唤醒、原响应预算、扫码/子进程存续、在途排空、持久会话和UNKNOWN恢复全部证明，并在同预算轨迹重放中取得净资源收益，才评估按需运行。观测模块、健康启动、两分钟空闲及历史任务次数均不能单独批准停止source或publisher。
