# Windows 每周优雅重启

每周日 09:30（Asia/Shanghai，Windows 计划 `09:30:30`）执行优雅维护重启。交流电且 ASUS 已登录、手动登录，不设自动登录或空密码。[历史排障全文见 Git 原文](history/README.md#git-history)。

## 控制边界

- 仅周日 `09:30–09:39` 启动、`10:30` 前发重启，过窗取消（`StartWhenAvailable=false`）；校验主机/时区/配置/MySQL/入口/白名单/宿主任务/AI/备份，失败取消且不强杀业务。
- 窗口内对在途业务（含元数据/转存/百度清理）最多等待 5 分钟自然空闲，未停任何服务前重检窗口与完整 preflight；独立 `attempt-log` 落盘，锁占用限时等待 30 秒。
- 记录ID/镜像/开关/原生MySQL-Redis启动类型；仅暂停Tunnel/原频道/Xunlei任务新调度。原已停止但Auto的mysqlzt/Redis暂Manual，恢复类型不主动启动。
- 本机AI实例握手停frontend/router/backend；旧Ollama实例无安全控制台时，应用停/连接清零/模型卸载后保进程待正常关机，不宣称提前退出。
- 容器按nginx/frontend/OpenClaw/backend/publisher/source/Quark/诊断/PanSou/MinIO/Redis排空（`social-publisher` 与 `quark-auto-save` 均为 `init: true`，Quark 使用 `SIGINT`）；业务 `docker stop --timeout -1` 防自动 SIGKILL，worker 写同请求/ID/启动会话完成收据。控制器超时取消，恢复等匹配收据，不凭暂时 stopped 启动造成迟到误停。
- 诊断gying-xunlei-path-probe-20261006唯一例外不恢复：精确ID/镜像/命令hash/restart=no，核PID1唯一tail后SIGTERM子进程；留容器/文件且停止，不能自动重建/删。

仅忽略两条精确旧在途，任字段/更新时间改变即不忽略；其他在途取消，不改任务：

| 表 | ID / 状态 / 更新时间 |
| --- | --- |
| resource_hub_task | 3426 / RUNNING / 2026-09-28 19:56:43 |
| xunlei_transfer_task | 434 / RUNNING / 2026-09-28 20:45:54 |

全部停后新age备份/认证共享15分钟预算；自有worker握手在独立Windows Job，超时只终止本Job备份进程与匹配随机label/名称/只读挂载/无网的归档容器，不动业务。失败manifest maintenance_aborted、取消重启进恢复；成功要求清单/hash/每age完整认证到空设备。正常停MySQL/DockerDesktop，shutdown /r /t 0不带/f，未保存应用可阻止关机；不自动恢复DB。

## 恢复与失败

OS锁协调控制器/watchdog/登录恢复，保可重试日志；未完Docker停止保守等待。ASUS登录90秒后启MySQL/Desktop，等引擎响应，按依赖恢复基线原运行且同ID/镜像容器。Docker启动短时出错有界重试，每次重查身份；只有已重启、同镜像且原容器已完成关停的显式后端或OpenClaw端口维修回执，可绑定一次人工替换。例行恢复不重建容器、不启动NapCat、不重置队列。

每步写 `recoverySteps`，失败保留具体组件、原因及受阻依赖，独立步骤继续执行。先确认本机首页与影片API，再恢复原任务开关，按原状态启动Tunnel；OpenClaw或本机AI单项失败不阻止Tunnel启动。QQ频道和迅雷只恢复调度；最终核对原服务、本机及公网入口和Tunnel ready。系统自身Auto行为另记，不设自动登录。

`--recover` 完成初始恢复后，按当前启动会话连续复检10分钟：每20秒间隔检查原容器身份/运行状态、MySQL服务及认证只读SQL、本机首页和配置的源站/公网入口。持续正常才写 `verification.phase=stable` 并让计划任务返回0；短时失败重置稳定窗口，连续两次失败保留可重试失败记录。已退出的MySQL最多补恢复两次，次数持久化；单轮观察上限30分钟，运行中的数据库不被强制重启。历史启动或其他新维护任务会阻止旧观察器操作服务，已取消的夹具不参与恢复目标选择。

配置 `mysqlCrashRecovery=true` 时，仅为原Windows `MySQL` 服务启用故障动作：第一次崩溃30秒后重启，第二次60秒后重启，后续停止自动重启；连续24小时无故障后重置计数。正常维护停机保留其正常停止行为。首次设置前备份原策略，已有自定义故障动作须审查后处理，不覆盖；该设置不改变数据库版本、数据、账号或其他服务。

## 安装、检查和撤销

配置 `G:/gying-tools/restart-20261018/config.json` 引受限凭据，runtime/config/log ACL仅ASUS/SYSTEM/Administrators。只读技术readiness报告在途但不要求此刻空闲：

```powershell
python -X utf8 tools/maintenance/weekly_restart.py --config G:/gying-tools/restart-20261018/config.json --readiness
& tools/maintenance/Install-WeeklyRestart.ps1 -ConfigFile G:/gying-tools/restart-20261018/config.json
```

已安装不重复Apply；安装拒同名/先恢复后每周，UAC/精确XML及同分钟非负偏移校验，失败只撤本轮新任务。取消未来只禁GYing Weekly Graceful Restart；未完日志保留Maintenance Recovery先恢复，stateRoot保存日志。手动恢复有实际状态变化：

```powershell
python -X utf8 G:/gying-tools/restart-20261018/runtime/weekly_restart.py --config G:/gying-tools/restart-20261018/config.json --recover
python -X utf8 -m unittest discover -s tools/maintenance/tests -v
```

不以当前生产--execute/--rehearse补测试；完整安装/撤销及身份/预算证明从原文核验。

## 2026-12-13 OpenClaw 登录恢复

09:36:52 Windows启动后，宿主3978被TCP排除范围3952–4051覆盖；09:38登录恢复仅OpenClaw启动失败，其他依赖与入口已恢复。现以原3814fb1f…镜像及全部环境/卷/插件/网络配置，仅将回环3978改23978，容器内3978和原18789/18790保持，原退出容器留作回退。

QQ官方连接已进入READY，原 `GYing Maintenance Recovery` 补跑于12:53:48完成连续600秒稳定复检并返回0；恢复脚本62项、端口工具53项和入口锁5项通过。先保原后端身份完成恢复，随后单独上线目录识别后端。回执保留历史baseline，并重读原/新容器身份、同镜像和全部配置，仅将Docker默认OOM布尔值null/false等价归一；其余变化拒绝。下次自然重启12月20日09:30:30，仍需ASUS手动登录。

恢复日志 `G:/gying-tools/restart-20261018/state/20261213-093015/state.json`；沿用晨间认证备份 `G:/gying-backups/20261213T013057.524010Z`，本次原容器/创建请求另有age认证密文。端口工具及原脚本副本在 `E:/gying-tools/releases/qq-directory-recognition-20261213/openclaw-port-repair/`；3978仍受排除时不得恢复原端口，不恢复NapCat、不重放任务。

## 2026-12-06 恢复后的数据库崩溃

09:38:40 Windows 启动、09:42:19 登录任务返回 0 后，09:45:55 MySQL 8.0.28 因 Windows I/O 995 及 `os0file.cc:3776` 断言崩溃（未配故障动作导致查询超时）；09:57 启动原服务完成自身崩溃恢复，底层 I/O 取消原因仍待定位。现役已启用上文 10 分钟连续复检与 `mysqlCrashRecovery=true`（30/60 秒两次重启），144 项回归通过，10:24:56 连续 600 秒稳定窗口通过（`state/20261206-093019/state.json` 的 `verification`）。回退：原脚本/配置在 `G:/gying-tools/restart-20261018/recovery-20261206/`，原策略在 `state/mysql-failure-actions.before.json`；先设 `mysqlCrashRecovery=false`，再在管理员会话调用 `windows_service_recovery.py` 的 `restore_policy`。下次自然重启 `12月13日 09:30:30`（仍需 ASUS 手动登录）。

12月9日S1只读核对12月6日09:30–10:30系统/应用事件：09:45:58的Application Error 1000及09:46:05的WER 1001均为`mysqld.exe 8.0.28.0`、异常`80000003`、偏移`0000000001042f42`，支持断言后进程崩溃，未识别是谁取消I/O。窗口中两次7040启动类型变化属于另一个停用的`mysqlzt`服务，不可当作现役MySQL被停的证据；未命中磁盘/存储警告也不能排除驱动或防护软件原因。脱敏回执为`E:/gying-tools/releases/performance-m0-20261208/mysql-995-windows-events-20261209.json`；未改服务策略、引擎、数据或防护设置。

12月11日S1补齐原日志/官方源码：进程8008的995后进入8.0.28同步重试，`SyncFileIO::execute(slot)`在3776行对正常`ERROR_IO_PENDING`断言，真实AIO堆栈与同PID的Windows断点异常一致。官方Bug30567295及33840645在8.0.29修复该处理路径；取消源仍未知，不能归因于杀毒/磁盘或直接安装旧修复版本。12项Linux无跳过回归、Windows事件/PID、二进制/日志prefix/源指纹和原30/60秒恢复策略独立核对通过；现役bootstrap6340/child26156保持，未重启、注入故障、升级或改防护。候选升级需独立Windows异常路径/业务/资源/恢复门禁，见[诊断与验证方法](mysql-io-995.md)。

## 2026-11-29 登录恢复故障

周日重启后 Windows TCP 排除范围 `8845–8944` 占用宿主 `127.0.0.1:8880`，导致后端无法绑定、旧脚本中断。已将后端同镜像/原卷宿主映射改为 `127.0.0.1:18880`（容器内仍 `8880`），同步 `.env` `BACKEND_PORT`、维护配置 `backendHostPort`、本机 AI `gyingBaseUrl`、百度扫码助手与 OpenClaw（后续补丁须显式传 `-SearchUrl http://host.docker.internal:18880/api/qq-bot/search-reply`）。09:52 手动补跑恢复返回 0，10 容器/4 AI/入口与 Tunnel 均通过；证据 `state/20261129-093019/state.json`，回退副本 `recovery-20261129/`（`8880` 仍被排除时禁止改回）。

## 早期维护与恢复索引

| 日期 | 关键变化与最终结果 | 证据与回退位置 |
| --- | --- | --- |
| 2026-11-25 | 夸克 2262 遗留 RUNNING 按全行指纹单行 CAS 标 UNKNOWN（远端待对账）；补锁前日志、30 秒锁等待、百度在途检查与 Worker 回执守护。126+8 项通过；18:55 实测重启（49 项 age 认证通过），19:09 ASUS 自然登录恢复与 Worker=true 均返回 0 | journal `state/20261125-185517/state.json`；备份 `G:/gying-backups/20261125T105609.041231Z`；修复证据 `fix-20261125/`；安装回退 `oneoff-installation-20261125-184907/`（`repair_stale_quark.py --rollback` 默认只检查） |
| 2026-10-28 | 10月27日 20:02 真实重启后因 Windows TCP 排除 `11402–11501` 占用 Ollama `11434` 导致恢复失败；统一经 `.local/environment.json` 的 `ollamaPort` 切至 `21434` 并完成 `--recover` 与 9 入口/AI 复核 | `G:/gying-tools/restart-20261018/recovery-20261028/port-21434-recovery/`；检查点 `G:/gying-backups/20261027T120113.606809Z`（`11434` 仍被排除时禁止改回） |
| 2026-10-19–27 | 初始 UAC 任务注册、`social-publisher`/`quark-auto-save` 补 `init: true`、修复 `local-common.ps1` 退出竞态（Agent `e3d97f6`）与带 Worker 暂停保护的 `Install-QuiescedRestart.ps1` | `installation-20261019-215841`、`scheduled-20261027-2000/` 及 Git 历史 |
