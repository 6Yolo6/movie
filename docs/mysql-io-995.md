# S1：Windows MySQL I/O 995 独立诊断

本项与架构重构、SQLite替换和性能参数调节分开。12月11日只读核对现役二进制、原错误日志、Windows事件与官方源码；不重启数据库、不注入生产故障、不修改驱动/防护/恢复策略，也未升级引擎。

## 已证实的故障路径

12月6日数据库进程8008在09:39:01启动，09:39:10就绪；09:45:55.015首次记录Windows错误995，09:45:55.126首次记录`os0file.cc:3776`断言，09:45:58的Application Error 1000记录同一PID8008、MySQL8.0.28.0、异常`80000003`。保留的三份日志中，该窗口有4个995和4个3776断言标记；多线程日志可交错，不能把每个标记对应成独立故障或精确线程顺序。

| 层级 | 证据与含义 |
| --- | --- |
| Windows取消 | [错误995](https://learn.microsoft.com/en-us/windows/win32/debug/system-error-codes--500-999-)是`ERROR_OPERATION_ABORTED`：线程退出或应用请求可能取消I/O，不自动等于磁盘损坏或杀毒软件干预 |
| 旧版重试 | [8.0.28源码](https://github.com/mysql/mysql-server/blob/mysql-8.0.28/storage/innobase/os/os0file.cc)将取消错误作为可重试错误，等待100ms后，Windows AIO handler调用`SyncFileIO::execute(slot)` |
| 二次致命路径 | 该Slot同步helper在3776行断言`ret || GetLastError() != ERROR_IO_PENDING`；AIO句柄的重试返回正常pending（Windows997）就会触发断言，下游等待pending完成的分支无法接管 |
| 真实堆栈 | 原日志包含`SyncFileIO::execute → os_aio_windows_handler → os_aio_handler → fil_aio_wait → io_handler_thread`，与源码及Windows崩溃PID/断点异常对应 |
| 官方修复 | [Bug30567295提交c79224e…](https://github.com/mysql/mysql-server/commit/c79224e38561f96aa1273f1e7e3cc357ad1b829e)明确指出995后的同步重试会触发断言，改用ReadFile/WriteFile重新排队并循环等待；[8.0.29发行说明](https://docs.oracle.com/cd/E17952_01/mysql-8.0-relnotes-en/news-8-0-29.html)列出该修复及Bug33840645的同步/overlapped处理修复 |

因此，**“取消错误被旧版重试处理放大为崩溃”的已知引擎缺陷有真实日志与官方源码支持**。这不是已经确定了最初是谁取消I/O；8.0.29仅为修复落地版本，不是本次直接安装推荐。现役仍为8.0.28.0，二进制SHA`02716a5bc6d074b43a17323f3d031ae13faadd9347a7475571370ca9a5a3e89a`。

## 仍未证明

- 启动至首次995之间没有所读日志中的SHUTDOWN记录，不证明没有线程退出或内部取消调用。
- System中两个7040属于停用的`mysqlzt`，不是现役MySQL停止操作；NTFS98是启动期信息级记录，不能据此排除其他存储问题。
- Defender窗口内只有所选配置变化事件，没有取消者/线程信息，不足以归因或免责；不修改排除项和防护设置。
- TaskScheduler日志当前禁用，空查询不能证明当时无任务；Security日志本次不可读，缺口保持未知，不绕过权限。
- 未复现最初取消源、未验证新版在真实Windows异常路径与全业务/资源门禁下通过，未批准引擎升级或宣称性能倍数。

现役服务bootstrap PID6340与数据库child PID26156均自12月6日09:56:59恢复后保持；30/60秒两次重启、24小时重置的原有故障恢复策略只读核对一致。正常运行或有界恢复不能替代引擎缺陷修复证明。

## 候选与恢复预检

12月11日后续只读预检把下一步从“选择新版后直接试升级”收窄为先解决配置、平台与恢复缺口。官方网页、源码和Windows ZIP的HEAD只证明候选存在；本次没有下载程序包、验证其签名/二进制指纹、运行升级检查器或恢复数据库。

| 门禁 | 本次证据与裁决 |
| --- | --- |
| 版本路线 | [8.0官方发行说明](https://docs.oracle.com/cd/E17952_01/mysql-8.0-relnotes-en/)明确该系列于2026年4月、8.0.46达到EoL，不能把8.0.29或8.0.46作为长期终点。[8.4发行说明](https://docs.oracle.com/cd/E17952_01/mysql-8.4-relnotes-en/)列8.4.13于10月20日发布、8.4.13.1未发布；选择8.4 LTS的8.4.13作为本轮兼容候选，不预先选择跨过8.4的新系列 |
| 故障修复来源 | [8.4.13官方源码](https://github.com/mysql/mysql-server/blob/mysql-8.4.13/storage/innobase/os/os0file.cc)已无旧Slot同步helper/pending断言，保留异步重排队和pending等待。官方Windows ZIP的HEAD为200、281,154,912B；源码形态和下载元数据不能证明实际二进制、原生异常路径或全业务通过 |
| 宿主平台 | 现役Windows 11专业版23H2、build22631.5335；[微软生命周期](https://learn.microsoft.com/en-us/lifecycle/products/windows-11-home-and-pro)列该版支持截止2025年11月11日（页面UTC时点为次日06:59:59），已过期。MySQL平台矩阵本次HTTP403，未确认精确平台支持，不能宣称候选在现役主机受支持；操作系统维护独立评估，不自动更新/重启 |
| 配置与认证 | 现役`my.ini`的`[mysqld]`含`default-authentication-plugin=mysql_native_password`，只读SQL也确认该默认值；[8.4移除清单](https://docs.oracle.com/cd/E17952_01/mysql-8.4-en/added-deprecated-removed.html)删除`default_authentication_plugin`，[native认证说明](https://docs.oracle.com/cd/E17952_01/mysql-8.4-en/native-pluggable-authentication.html)指出插件默认禁用，原配置不能直接复制。账号插件分布查询被1142拒绝，保持未知、不提权；不得据默认值推断所有账号。需授权维护身份仅输出插件计数，再在隔离副本验证所有现有客户端；兼容启用或认证迁移另审，不自动改账号/凭据 |
| 恢复来源 | 指定备份根中最新日期检查点为12月6日01:31UTC、距观测约133.8小时，49份共4,096,440,538B；其历史49份完整认证回执与维护journal匹配。本次仅122,367,274B的SQL密文SHA及流式认证解密到空设备通过；无明文落盘、未恢复库，不证明后续写入或现役配置可恢复。全量限额核验未获得通过资源/退出门禁的完整回执，随后限额子进程启动报错，已停止，不标作49份本次复验成功 |
| 升级与回退 | 本机PATH/现役bin未发现MySQL Shell，8.0.28到指定目标的[升级预检](https://docs.oracle.com/cd/E17952_01/mysql-8.4-en/upgrade-prerequisites.html)和所需中间步骤未验。[跨系列回退](https://docs.oracle.com/cd/E17952_01/mysql-8.4-en/downgrading.html)列逻辑导出/恢复或复制及功能限制，不能让旧exe直接打开升级后的datadir；当前一致检查点、全量隔离恢复及切换后新写入回退均未闭环 |

当前裁决为`readyForEngineUpgrade=false`：原生Windows异常、业务、固定资源、认证兼容、平台与恢复门禁均不能从已有源码/SQL解密通过推断。保持现役MySQL及1/1事务/binlog持久性设置和原30/60秒恢复策略；不以放宽持久性或账户权限换升级成功。

本轮冻结公开材料与脱敏回执在`E:/gying-tools/releases/performance-m0-20261208/mysql-upgrade-preflight-20261211/`，包括`additional-official-sources.json`、`official-upgrade-rules.json`、`native-and-backup-preflight.json`、`configuration-preflight.json`与`preflight-review.json`。独立复核15份公开材料指纹、现役进程/配置及恢复策略保持；失败全量核验不作为放行证据，不继续同形态重跑。下一单元回到M4调用者与自然周期；S1在平台、受限元数据与恢复预算有具体方案后续进。

## 下一验证与止损

1. 先核对当前受支持Windows发行版的官方补丁来源、二进制指纹和已知限制，选择包含上述修复的候选；不长期维护自行修改的MySQL分叉。
2. 在现有硬件/既有实验预算内分时验证，由最新一致备份恢复隔离数据；不同时增加第二套常驻数据库，不改缓冲池、事务落盘或binlog持久性参数来换数字。预算不成立就停止。
3. 覆盖原生Windows取消后重排队/完成、读写结果一致、崩溃恢复，以及现有必需SQL/事务、软删除/合并别名、定时写入、转存/QQ兼容回归；不得在生产触发取消或重放UNKNOWN发布。
4. 同口径比较启动/稳态/任务峰值、CPU秒、尾延迟、失败及数据/配置恢复；只读源码或健康检查不作为新版业务/资源准入。自然重启按原计划执行，不为观测延期。
5. 任何实际版本升级按完整运维流程取得最新数据/加密配置检查点和可验证恢复来源，明确切换后写入的回退方案。保留旧exe不代表能对升级后的datadir直接降级；未通过恢复/兼容/资源门禁不部署。

本项预计收益是避免已知异常重试路径导致的停机，当前没有可核算的吞吐/RAM/磁盘收益，不计入“全系统100倍”。最初取消源的进一步追踪若需要启用事件审计/ETW或管理员权限，单列授权、固定预算和恢复动作，不自动改生产观测配置。

## 证据与复现

冻结源码、官方提交/发行说明、三份日志的有界摘要、所选Windows事件、最终归约及独立复核在`E:/gying-tools/releases/performance-m0-20261208/mysql-995-source-and-log-20261211/`。不导出原日志、SQL、账号、命令行或凭据。12项Linux回归无跳过、Windows12项（1个实际链接权限用例跳过）、PowerShell语法及真实事件采集通过；测试fixture限1CPU/128MiB/swap0，已独立确认移除。

先运行`tools/maintenance/mysql_io_windows.ps1 -StartUtc 2026-12-06T01:30:00Z -EndUtc 2026-12-06T02:30:00Z`并将JSON输出保存在新的仓库外路径。再运行`python -X utf8 tools/maintenance/mysql_io_audit.py --log-root <现役error-log目录> --source-root <冻结官方源码目录> --windows-receipt <上述JSON> --start 2026-12-06T01:30:00Z --end 2026-12-06T02:30:00Z --output <新的仓库外JSON>`。

`knownEngineRetryAssertionPathSupported`、`cancellationOriginEstablished`和`engineFixDeployed`分别成立；本轮只有第一项true。日志prefix摘要和原始事件时间保留，Windows100ns时间只在比较时截到微秒；无自身时间戳的堆栈仅关联前一日志时间，不冒充精确事件时点。
