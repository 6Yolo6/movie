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
