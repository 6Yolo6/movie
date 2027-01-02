# 当前项目状态

更新时间为 2027-01-02（Asia/Shanghai）。

[文档导航](README.md) · [部署与回退](deployment.md) · [发布台账](history/releases.md) · [问题台账](history/issues.md) · [模型配置](ai-model-providers.md)

## 当前目标

维护统一片库、自有资源及可追溯的采集、归档和发布，提供网页/QQ检索、推荐和有依据的AI回答。机制与操作步骤见专项手册；本文只保留当前配置、版本及未决事项。

## 运行架构

| 层 | 接线与位置 |
| --- | --- |
| 公网 | gyinghub.dpdns.org → Cloudflare Tunnel（HTTP/2、IPv4、loopback 20241）→ 127.0.0.1:80 nginx（2 worker、gzip、`/media/`缓存）→ frontend/backend |
| 业务 | Java17 backend（宿主回环 `127.0.0.1:18880`）、Next.js frontend、Python gying-source、Node social-publisher |
| AI | 网页分流/加密队列 → 本机Agent 5000 → Ollama 21434；Router 5002、Vue 3000仅本机 |
| 数据与集成 | Windows MySQL、Redis、MinIO、PanSou、quark-auto-save、独立OpenClaw |
| 主机 | 仓库 D:/gying-movie/movie；Agent D:/ai/local-ai-agent；Docker数据 G:/dockerdesktop/wsl/DockerDesktopWSL |
| 部署 | 显式 -p gying-movie -f docker-compose.prod.yml，加各服务现役覆盖；私有配置在仓库外 |

- **QQ / 频道**：1月1日核对 QQBot 每日推荐关闭，GYING 更新群推送也处于关闭状态。已保存的 1 个群与允许名单及官方映射匹配。验收时近 24 小时有 2 部影片的 2 条合格发布。主动消息权限及群内送达未验证。[预览与启停](social-publishing.md#gying-发布成功后推送到群)。原腾讯频道 CLI 1.0.10（位于 `LOCALAPPDATA/GYing/tools/tencent-channel-cli`）于12月28日暂停。`qq.channel.auto_post.enabled=false`，Windows 任务 `GYing QQ Channel Auto Post` 为 Disabled，原计划每日 09:00 发 3 篇、间隔 300 秒。12月29日复核待发、处理中和未知均为 0。保留账号、配置和历史记录。新 `social-publisher` QQ 账号和目标仍为 0，尚未切换。NapCat 停用，旧 secondary/qq-v3 为 `enabled=0`。
- **贴吧 / 微博**　1月2日两吧均启用每日 10:00 计划，目标“快乐加载”最多 3 条、“网盘资源”最多 2 条，共用一小时冷却。两吧当天各有 1 条成功回执。复查两条已发帖关联的夸克分享时均未找到可用视频，旧帖待处理。手工草稿 #413、#414 在提交前失败，定时任务会跳过这两条记录。微博 09:00 每批 3 条、间隔 500 秒。微博当日 3 条有回执，发布在途 0，仍有 4 条历史 UNKNOWN。[贴吧定时续跑](history/issues.md#tieba-daily-resume) · [发布前核验](history/issues.md#tieba-live-share-check) · [历史结案](history/issues.md#tieba-closed-history)
- **Docker Desktop**　1月2日容器到宿主 MySQL 的连接恢复。随后 WSL 引擎退出，自动恢复后重启原 nginx 和 quark-auto-save 修复端口转发。本机、实际查库与公网入口通过。首次断连和引擎退出诱因待查。[排障记录](history/issues.md#docker-forwarding)
- **隧道与网络**：cloudflared 2026.11.1（`E:/gying-tools/cloudflared/config.yml`，产物 `E:/gying-tools/releases/tunnel-stability-20261123/`），规则模式独立组 `GYing-Tunnel → DIRECT`；保留 `argotunnel.com`、两段边缘 IPv4 分流及 fake-IP 过滤。12月17日21:43只重启原隧道任务后，HTTP/2连接4/4、本机/公网首页与筛选API均200；原美国V6666节点健康检查失败，有效备用线路仍待补。BrightData停用/手动启动沿用11月28日记录。
- **网盘主账号**：普通QQ国内/国外/未知产地均可使用第一夸克账号或现有百度账号生成自有临时分享，光鸭独立QQ临时流程已上线，当前新任务保留1分钟；第二夸克账号不参与替补，Cookie数组保持。后台永久国内/未知产地夸克禁令及1,382条持久追更停用保持。各盘工作流、百度种子补全、迅雷原关和备用栏位保持。

## 已具备能力

| 领域 | 当前能力 | 说明 |
| --- | --- | --- |
| 片库与页面 | 分类、倒排检索/有界TTL缓存、收藏/评论/通知、审核、软删除、国际化/主题/响应式 | [API](api.md)、[知识导读](project-guide.md) |
| AI与推荐 | 复杂查询计划、人物核对、BM25+BGE-M3/RRF、指令4B、Bing来源、多轮候选和推荐理由；模型支持本地或外部兼容API配置 | [架构](ai-architecture.md)、[模型配置](ai-model-providers.md)、[评测](ai-evaluation.md)；质量与点击收益尚无完整结论 |
| AI Harness | 加密任务/回执、requestKey、45秒可续期lease、有限重试、取消和幂等恢复 | [应用级Harness](ai-architecture.md#harness-scope) · [恢复契约](ai-architecture.md#7-租约回执与恢复) |
| 元数据 | TMDB/GYING 榜单范围轮询、TVmaze 剧集变更、来源身份去重 | [采集手册](metadata-weekly-transfer.md) |
| 网盘/P2P | 按盘独立工作流、自有分享、季合集整份转存、单季目录规则/AI、磁力文本/种子归档、百度逐文件校验 | [网盘手册](cloud-drive-workflows.md)、[P2P](p2p-cloud-archive.md) |
| 运营监控 | 访问/业务日志、资源有效/失效/疑似/未知全量统计与分页，复用 GYING 所选修复发布 | [资源看板](cloud-drive-workflows.md#资源有效性看板) |
| 重复治理 | 全库扫描、预览审核、分批合并、永久旧ID别名和关联历史 | [合并规则](duplicate-movie-merge.md) |
| 主机维护 | 独立后台启动、迅雷会话续期、百度无控制台扫码、优雅重启/登录恢复 | [迅雷](xunlei-token-sync.md)、[重启](weekly-graceful-restart.md) |

- **每周优雅重启现态**：12月13日重启后OpenClaw宿主3978落入Windows TCP排除范围3952–4051，现已同镜像/原登录与插件迁至回环23978（容器内3978、18789/18790不变），QQ READY；原登录恢复在12:53:48连续600秒稳定通过，随后单独更新本次后端。后端仍用18880，MySQL 30/60秒有界恢复策略保持，底层I/O995取消源仍待定位；下次自然重启12月20日09:30:30，仍需ASUS手动登录。详见[本次恢复与回退](weekly-graceful-restart.md#2026-12-13-openclaw-登录恢复)。

## 配置与安全

### 当前采集配置

| 来源/任务 | 保存的频率与额度 | 范围 |
| --- | --- | --- |
| TMDB | 每12小时轮询一个榜单，保存上限30，自动 RANGE 单任务最多扫描20条 | 每日电影趋势、每日剧集趋势和即将上映电影，配置第100–150页。即将上映电影观测到47页，处于空范围复查状态 |
| GYING | 每12小时轮询一个榜单，单任务最多扫描20条 | TIME 电影、剧集、动漫，第1–2页 |
| TVmaze | 每3小时一轮，最多10次详情尝试 | 按变更 ID 和版本采集。12月28日 12:55 任务 19726 处理10项，失败0项。98项待处理，均未耗尽重试。12项延后，其中11项缺少精确 TMDB ID，1项需年份复核。变更窗口 `day`，覆盖缺口为 `false` |
| TMDB→GYING资源跟进 | 独立预算每24小时10次，单项最多3次，失败至少24小时后再试 | 新TMDB元数据严格匹配GYING，再交既有P2P归档；未上映延后 |
| 百度存量种子补全 | enabled=true，每10分钟1条 | 父17583；11月18日阻塞恢复，原deferred UNKNOWN保留 |
| 迅雷网盘工作流 | 六开关全部false | 11月13日暂停，保持关闭 |
| GYING视频转存发布 | 三类每日计划及各盘开关保留；夸克国外资源仅配置首账号 | 后台永久国内及未知产地不走夸克；QQ临时分享独立，百度种子补全及旧夸克追更1,382条停用保持 |

12月5日保存并回读三类每日计划；下次到期均为12月6日00:01:31（Asia/Shanghai），Worker每60秒按类顺次领取，实际开始可能略晚。旧首轮失败审计18604/18605/18606保留，本次未立即触发转存或发布；首页最近更新真实读取电影/剧集/动漫各12部，新的自然发布结果待观察。

Worker 已启用，每60秒检查到期。TMDB 和 GYING 均启用 RANGE，三榜正常轮换时，同榜约36小时再访。12月28日 12:53–12:55，两源各扫描20条，失败均为0。TMDB 电影趋势新增18条，下一页102。GYING 电影新增5条，下次从第1页偏移40继续。详情去重和空范围判断见[采集手册](metadata-weekly-transfer.md#元数据采集)。

- 私有.env、Cookie、JWT/API key、备份私钥和完整inspect只保存在受限外部位置。
- 安全最近记录仍为58 PASS/11 FAIL/1 UNKNOWN，G01–G11未关闭；专用DB/MinIO身份、IPv6、轮换、Access/origin JWT和异机恢复见[风险表](security/risk-register.md)。
- 三应用仍共用gying_app@%；11月10日获准追加全局只读SHOW_ROUTINE，可读取所有库的过程/函数定义，不能描述为仅本库权限。
- 应用非root、nginx/backend为loopback；Quark/MinIO绑定和共享网络等遗留风险保留。Access管理路径策略已启用，本人OTP、角色及origin JWT验收未闭环。

## 当前部署与恢复基线

影视资源中心提供概览、自动设置、手动操作和网盘工作流。QQ 群内新搜索须 @机器人，普通闲聊静默忽略。影视按片名搜索，同名电影和剧集分列。网页与 QQ 的资料搜索只列带网盘标签的编号候选，5 分钟内选中后才转存该项并核验自有临时分享。光鸭暂停新增搜索和转存，保留旧任务恢复与清理。此前夸克任务 19729 在 13:01:34 完成回收并确认链接失效。本次仅验收候选，未发起新的真实转存。[QQ 与资料操作](cloud-drive-workflows.md#qq-群和网站资源搜索)

2026年12月20日 失败记录统计与归档已上线：新增 /api/admin/monitoring/transfer-failures，按夸克/百度/迅雷、来源记录、QQ搜索和后台任务分开统计；每15分钟有界补录，失败事件写入持久化 JSONL，重试后的历史原因仍保留，并显示当前记录状态。失败原因按目录、年份、类型、范围、空文件、认证、网络、分享、清理、配额、平台限制、配置和未知分类；原始 URL、Cookie、Token、用户标识脱敏。后台支持完整分页、按影片/网盘/分类/记录类型/日期筛选和管理导航，不会触发修复、转存、分享或发布。gying_ac_Ybb7 有8条夸克目录范围失败，tmdb_movie_1003596 有7条电影目录识别失败，均可复盘。后端/前端窄部署验收：Java 360项、前端模型22项、管理页面中英×明暗×390/1280 8组及分页/异常/部分采集11组通过；12月20日20:14只读复核后台接口总计12478条、6类数据源OK、QQ health和启动ERROR0通过；Java 17全量Maven compile通过。上线镜像 backend sha256:96f1ede7d66fc9012b25e0d5e1f45a709d07ca36515bf5a4429d9281fe8c249 / JAR 4cd76b5a09b2d71f8ad1684efd4e76dc45c72113a0c00e7a2a2d3804acd71461，frontend sha256:fb1bd0739cc7ab667d3198fe5dbb8e432766ee3ff5be8d0aba00d72ef0bc36f7；统计修复轮次将单轮归档限制为每次最多两批各100条，以保持管理接口响应。资源中心既有 Out of sort memory WARN 是原有调度查询告警，未改动其业务流程。详见失败统计接口（api.md#resource-hub）与失败复盘（cloud-drive-workflows.md#失败记录归档与定时统计）。

12月19日 QQ自有临时分享与光鸭完整流程已上线：修复片库快返、候选页及库存选择直出原链，库存按来源回溯进入专用任务；成功确认自有分享和真实60秒排程才提示及时保存，原链要求及失败兜底保留。光鸭整目录转存、自有分享及到期回收/取消已实测；旧清理任务沿已提交操作恢复，回收行不再误要求dirType=4。6套330项Java（复用未变检查）、真实QQ首次自有分享/60秒清理、洛基和奇异博士候选入口、旧任务CLEANED、backend/nginx/公网及启动日志/PIN通过；Gateway同ID持续运行，未发群消息或发布网站。详见[工作流](cloud-drive-workflows.md#qq-群和网站资源搜索)。
系列短名先过滤相关片名再分配来源名额，GYING替换本地同名后补齐空余名额；本地恰好同名电影不再吞掉相关剧集，指环王首轮保留力量之戒三季。夸克/百度一分钟新任务、第一账号、第二夸克禁用及历史意图保持。

12月18日 QQ完整召回与一分钟临时分享已上线：GYING按网盘召回数十条候选，跨页可选总上限300、优先本源并保留备用；普通QQ国内/国外恢复自有临时分享，第一夸克账号与百度保持、第二夸克禁用。新任务首次确认后固定1分钟，仅实际排程成功回复清理提醒；旧10分钟标记和已排deadline不重计、不复活，10秒检查夸克/百度到期清理任务。目录不确定或账号处理失败回真实原链，明确错片、失效及敏感过滤保留，群内不展示内部诊断。后台永久国内/未知禁令及18条新增追更暂停保持。12套567项Java、真实入口/QQ召回与回复核验/QQ READY/启动ERROR0/PIN通过，Gateway持续运行且身份未变。真实转存与到期删除待自然验证；1分钟不保证规避平台风控。详见[工作流](cloud-drive-workflows.md#qq-群和网站资源搜索)。

12月18日上一轮国产夸克限制与QQ分流记录：后台永久国产/合拍/未知产地禁用夸克，原1,364条及后来18条追更停用并保留记录，第二账号不参与替补。该轮13套626项、入口/QQ READY/启动日志/PIN验收通过；当时国内QQ仅原链策略已由下述本轮临时分享策略替代，永久限制与追更暂停保持。[规则](cloud-drive-workflows.md#国产资源与夸克整改规则)。

12月18日 后-H-Y-期混写目录识别已上线：`tmdb_tv_338938`《后会友期》按逐字汉字/拼音首字母对齐识别“后-H-Y期”等混写，完整核验节目日期、上下期及真心话版式、画质目录界面说明，该实际来源双工作流目录回放完整保留147个节目视频。29套975项Java回归、该影片backend/nginx/公网入口、QQ健康、启动ERROR0与宿主PIN通过。仅更新backend；其它缺身份/无视频来源仍按真实证据拒绝，未主动转存或分享。详见[工作流](cloud-drive-workflows.md#目录范围识别与失败恢复)及[复盘补充](history/transfer-failures-20261217.md)。

12月18日 网盘目录识别与失败复盘已上线：定时转存与QQ共用片名、年份、集号和完整子树核验，支持电影外文发行名、拼音/同音目录、未指定季数剧集及已证实续作，保留已核实的多画质和同系列前季。27套926项Java与9项分类测试通过；14份实际来源双工作流各完整保留250视频，错片夹带与正常首季反例通过。backend/nginx/公网三影片9入口HTTP200、QQ健康、启动ERROR0与宿主PIN通过。详见[失败复盘与策略](history/transfer-failures-20261217.md)及下表回退；真实转存、分享与群消息未主动探测，待自然请求验证。

12月13日 QQ 首轮候选召回已修复：无数字裸系列名在通用候选搜索中也会按完整剧名补查 GYING 分季，不再依赖先命中本地片库；副标题快捷命中同样列出相关电影与剧集候选，明确季号/数字仍按原选择路径处理。QQ 定向 130 项、全后端 2,286 项（191 项环境跳过）通过；受认证的本机 `search-reply` 对“指环王”首轮返回《力量之戒》三季及相关电影。仅更新 backend，OpenClaw 健康状态保持；回退镜像 `efc38fbae25c676125d6b6a89855bdbbf9e333b23da6e4c2f8f43cab245ba34d` 与原 pin 副本保留，未发群消息或触发转存。

12月13日 QQ 年番与电影目录识别已上线：`76pD`《牧神记 年番3》按元数据第105–156集与同系列视频证明识别，已有105–112集即可接受，并保留原合集的86个视频整份递归转存；不要求第一季或等到全集更新完。`tmdb_movie_1563608`《什么意思夫妇》的加密/谐音目录、具名电影与4K/HDR/SDR/DV画质版本可有限AI辅助辨认，DTS5.1不再误判为第5季，旧错误类型缓存按共享两来源预算复核。593项兼容回归、两次现役名称AI和五来源范围验收通过；线上JAR绑定、六影片入口、QQ health及有界启动日志通过，群内真实新转存待自然验证。

12月12日 QQ 同名作品与电影来源识别已修复：先确认电影/剧集及年份，电影不强加首季目录；按完整来源关联历史失败并有限复核，确证错误改为中文具体原因并继续寻找替代候选。17 套件 510 项现役兼容回归、部署代码复核两条实际来源冲突与同剧八季 171 视频原分享范围、本机/公网六影片入口、QQ 健康与启动日志通过；仅更新 backend，群内新转存待自然验证。

12月12日 QQ 节目范围识别已修复：电影不因历史 season=1 进入季目录；无显式季数的真人秀等节目使用独立片名/年份/期数范围校验，不创建“第1季”名称或目录。支持日期、上下期、先导、加更与有限编码标签，明确第四季保留季约束；失败提示直接说明节目或视频范围，无裸英文。15 套件 466 项现役兼容回归、部署代码对两份真实目录证据的四接受/两拒绝、本机/公网及启动检查通过；只更新 backend，真实新转存仍待自然验证。

12月12日 QQ 首季搜索与失败回复已修复：重新校验已发现/失败缓存的年份和季数，夸克“全三部”“1-3部”及裸“两季”先验证真实目标季视频，再按原分享整份转存；明确年份/片名冲突及合集核验失败直接中文说明，不调用诊断 AI。14 套件 409 项现役兼容回归、线上代码复核三条错误候选与完整三部正例、本机/公网入口和启动日志通过；仅更新 backend，群内新请求的真实转存仍待自然验证。

12月11日单季目录与资源监控已上线，仅更新 backend/frontend，Baidu host PIN 已同步。单季按完整影片元数据及视频季集标记校验，目录 AI 可辅助辨认简称；同片季合集仍整份转存。后台新增全量资源状态统计、完整分页及 GYING 所选修复发布；最终验收见下表，兼容回退见本节。

QQ指定账号执行与失败诊断已上线：近期失败包含原分享者封禁，Cookie标识合法字符解析已修复。两夸克账号、百度INFO/TOKEN正常，目录模型真实单次诊断HTTP200且证据校验通过；527项Java（复用未变部分）、35项Python、本机/公网VPL8入口与启动日志通过。仅更新backend和Quark，群内新转存及异步回收/配额仍待自然验证。

12月10日搜索资源计数式季合集识别已上线：在12月8日现役镜像上只替换季合集识别字节码；175项现役兼容回归、线上第1–5季识别、本机及公网页面/影片接口和启动日志通过，原分享范围与单季边界保持。

12月8日20:54 M0 前后端、21:58 Agent 已上线：featured资源时间单次聚合、卡片/首页聚合、Keep-Alive与有界长轮询。首页JSON 159,285→34,471B（-78.36%），卡片36,635→8,019B（-78.11%）；22:06真实只读问答attempt1成功，空闲确认约13秒一次。共享快照默认关闭，不计算未测内存收益；验收与M1只读盘点见[执行台账](performance-execution.md#8-阶段交付与下一执行单元)。

12月8日网页模型测试已上线：`/admin/ai-models` 按用途、主站/备用站独立测试已保存配置，显示HTTP、耗时和安全结果；模型测试总预算30秒，专用网关45秒，其他API限时保持。配置版本18同步及加密原字节保持，本次不更新Agent、不重建索引或转存发布。

21:14 只读回读模型配置为版本 21，Agent 已应用：目录/聊天/研究均为 chatflow / gpt-6.1-sol / Responses，当前三个用途均无备用站点，向量仍本地 BGE-M3。本轮发布没有修改模型配置；版本18和星驰备用属于此前观测。每日视频计划、主备账号与本地索引未由本轮重建。
12月26日恢复 `/admin/ai-models` 私有存储：backend 已挂载既有只读 `gying-movie_ai-state-key` 卷并配置 `/app/data/ai-state/queue.bin`；保留 AI 队列，旧模型密文移存 `queue.bin.models.pre-rebuild-20261226`，仓库外密文备份见 `E:\gying-tools\backups\ai-model-config-pre-rebuild-20261226-123522`。当时重置为空白配置。1月1日已观测到 Agent 加载聊天与影视研究模型，其他用途和备用站点未逐项核对；Compose 覆盖与回退入口见 `E:\gying-tools\releases\ai-model-private-storage-20261226-123522\services-overlay.json`。

| 服务 | 固定产物 | 最后记录的上线时间 |
| --- | --- | --- |
| backend | sha256:03ed57344747eb7c1b018e0e527504b0412111d03b10073f91a5a12a48ff49ae | 1月2日 18:36 resume02-r1，贴吧批次按新回执保存当日进度，冷却后可跨重启续跑。 |
| quark-auto-save | sha256:c64f53ac32959e4b7c704f7666cd39b7328470134ec0978009b4a60dfb500867 | 1月2日 12:09 重启原容器恢复宿主 5005 转发，入口返回登录跳转 302。 |
| frontend | sha256:e5b7d444a5ad68ffe1d49d068f7ff9cf8c90084df7c26197e5932230fd9a4e2d | 1月2日 17:43 direct02-r1，贴吧发帖、重试、复检、核实补发与放弃草稿单击执行。 |
| gying-source | sha256:16b666da558cd916c6f150346e169c7051f98140844ac50ee5125732672edbef | 12月31日 scope31-r1，读取账号绑定数，编辑前复核原记录。 |
| 本机Agent | JAR 888a847f41d6f6f6f08f0146d8c6ac51b87d12fee4b06514edb6741f2ba211c2 | 2027-01-01 14:10 恢复既有 Agent 与 Ollama。受管检查、模型状态及本机影视问答通过。[故障记录](history/issues.md#ai-agent-offline) |
| social-publisher | sha256:d107b0139106d6adc750d96ba9a870ac0450e963572199c6720ff233f5a0fa43 | 1月2日 18:36 resume02-r1，贴吧使用独立段落配图，等待成图并复核原文与图片。 |
| 模型/索引 | 12月12日13:50只读配置27/Agent27同步，向量为本地OLLAMA/bge-m3、无备用；目录/影视/聊天的21版观测见上文，未由本次刷新。BGE-M3索引11,272条/1024维保持，未重建 | 本次完整文件SHA仍为f74cb9c6afd7c5b029305a3c0a141a3d1348eb5116285fb7de43bcdbc9b43eb4；公开文本指纹逐项验证，模型digest兼容。配置非本轮修改；[S2证据范围](performance-execution.md#s2bge-m3-运行时实验) |

| 回退对象 | 保留材料 |
| --- | --- |
| 中台操作、去重与采集 | 在 hub-flow 后追加 E:/gying-tools/releases/center-20261229/services-overlay.json。三服务均保留 rollback-center-20261229（backend f0a3f928580d、frontend dae0d02e4c3f、gying-source 5b1cf71b22a7）。确认无在途后撤该层，仅恢复上述三服务，同步百度宿主镜像、校验并重载 nginx。保留发布历史及清理状态。 |
| 1月2日 贴吧配图与定时续跑 | 在 direct02 后追加 E:/gying-tools/releases/resume02-20270102/services-overlay.json。排空在途后撤下该层，用 rollback-resume02-20270102 恢复 backend、social-publisher 到 manual02-r1，同步宿主镜像并校验和重载 nginx。旧版忽略待续进度。 |
| 1月2日 贴吧单击操作 | 在 forum02 后追加 E:/gying-tools/releases/direct02-20270102/services-overlay.json。撤下该层，使用 rollback-direct02-20270102 恢复 frontend forum02-r1，校验并重载 nginx。 |
| 1月2日 贴吧确认 | 在 manual02 后追加 E:/gying-tools/releases/forum02-20270102/services-overlay.json。撤下该层，使用 rollback-forum02-20270102 恢复 frontend manual02-r1，校验并重载 nginx。 |
| 1月2日 手工原件与贴吧分享核验 | 在 closed02 后追加 E:/gying-tools/releases/manual02-20270102/services-overlay.json。排空任务后撤下该层，用 rollback-manual02-20270102 恢复 backend reel01-r4、frontend reel01-r9、social-publisher reel01-r1，同步百度宿主镜像并校验和重载 nginx。保留发布历史。 |
| 1月2日 贴吧结案与读取重试 | 在 gallery02 后追加 E:/gying-tools/releases/closed02-20270102/services-overlay.json。确认无在途任务后撤下末层，按 rollback-closed02-20270102 恢复 backend reel01-r3 和 frontend reel01-r8，同步百度宿主镜像标识，校验并重载 nginx。保留原发布记录。 |
| 1月2日 首页海报 | 在 reel01 后追加 E:/gying-tools/releases/gallery02-20270102/services-overlay.json。撤下末层可单独将 frontend 退到 reel01-r6（rollback-gallery02-20270102），校验并重载 nginx。 |
| 1月1日 片库与发布流 | 在 draft01 后追加 E:/gying-tools/releases/reel01-20270101/services-overlay.json。确认无在途任务并核对手选候选后撤下此层，用 rollback-reel01-20270101 恢复 backend filters01-r2 和 frontend filters01-r1，同步百度宿主 pin，校验并重载 nginx。旧版缺少手选任务隔离，回退前需核对未完成记录。重启后重新搜索。 |
| 1月1日 贴吧草稿 | 在 filters01-r2 后追加 E:/gying-tools/releases/draft01-20270101/services-overlay.json。确认无在途发布及待续批次后撤下此层，仅恢复 social-publisher 到 groups01-r1（rollback-draft01-20270101），保留发布历史和三平台账号卷。 |
| 1月1日 分类筛选 | 在 title01 的完整生产配置后，依次追加 E:/gying-tools/releases/ 下 filters01-20270101、filters01-r2-20270101 的 services-overlay.json。确认无在途任务后，撤下末层可仅将 backend 退回 filters01-r1。完整回退撤下两层，按 rollback-filters01-20270101 恢复 backend title01-r1 和 frontend groups01-r1。保留 AI 只读密钥卷，同步百度宿主镜像标识，检查并重载 nginx。 |
| 1月1日 相近片名 | 在 groups01 后追加 E:/gying-tools/releases/title01-20270101/services-overlay.json。确认无在途任务后撤下该层，仅将 backend 退回 groups01-r1（rollback-title01-20270101），同步百度宿主 pin，校验并重载 nginx。重启后需重新搜索获取候选序号。 |
| 1月1日 贴吧与 QQ 群 | 在 hot31 后追加 E:/gying-tools/releases/groups01-20270101/services-overlay.json。回退前关群推送和新增吧，确认无在途、待续批次或未决发帖。先撤下 title01，再撤下 groups01，以 rollback-groups01-20270101 保留的三镜像恢复 backend、frontend、social-publisher，同步百度宿主 pin，校验并重载 nginx。保留回执和群进度。 |
| 12月31日 热搜词显示 | 在 cinema31d 后追加 E:/gying-tools/releases/hot31-20261231/services-overlay.json。撤下该层可退回 cinema31-r4（rollback-hot31-20261231），只替换 frontend，校验并重载 nginx。 |
| 12月31日 前端改版 | scope31 后依次追加 E:/gying-tools/releases/ 下 cinema31-20261231、cinema31c-20261231、cinema31d-20261231 的 services-overlay.json。撤末层回到 cinema31-r3（rollback-cinema31d-20261231），仅替换 frontend，校验并重载 nginx。完整回退本轮改版可撤三层，原版保留 rollback-cinema31-20261231。 |
| 12月31日 GYING 共享保护 | forum31 后依次追加 E:/gying-tools/releases/film31b-20261231 和 scope31-20261231 下的 services-overlay.json。回退前先确认无在途，暂停 GYING 编辑、修复和相关自动写入。撤末层，按 rollback-scope31-20261231 还原 backend、frontend、gying-source，核对百度宿主 pin 并校验重载 nginx。旧版缺少共享保护。 |
| 12月31日贴吧补发 | 在 picture31-20261231 后追加 E:/gying-tools/releases/forum31-20261231/services-overlay.json。旧版仅支持每批 1 条。回退前先用当前后台停用该计划并保存为 1 条，核对无在途、未决及待续批次，保留已发记录。撤末层，仅重建 backend、frontend、social-publisher，三镜像保留 rollback-forum31-20261231 标签，同步百度宿主 pin 并检查重载 nginx。 |
| 12月31日贴吧配图 | 在 tieba31-20261231 后追加 picture31-20261231/services-overlay.json。回退前确认没有在途，撤末层，仅重建 social-publisher，旧镜像保留为 rollback-picture31-20261231。 |
| 12月31日贴吧 | gying-tabfix31-20261230 后依次追加 receipt30-20261230、merge-20261230、tieba31-20261231 的 services-overlay.json。回退前核对无在途，撤末层，仅重建 backend 与 social-publisher，保留 rollback-tieba31-20261231 标签，同步百度宿主 pin 并校验重载 nginx。保留结案历史，旧版会把结案后一小时计作冷却。 |
| 12月30日去重审核 | 在 gying-tabfix31-20261230 后追加 merge-20261230/services-overlay.json。回退时核对无在途后撤该层，仅恢复 backend 到 rollback-merge30-20261230，同步百度宿主 pin 并校验重载 nginx。保留清理、审核和别名历史。 |
| 12月30日每日同步 | search-20261230 后追加 daily-20261230 和 daily-qq-20261230 两层 services-overlay.json。仅回退 QQ 可撤末层回到 backend daily30-r1。整体回退先核对无在途及 DAILY_SYNC 未结记录，撤两层，使用三服务 rollback-daily30-20261230 标签，同步百度宿主 pin 并校验重载 nginx。 |
| 12月30日资源兜底与中台修复 | 在 center-20261229 后追加 E:/gying-tools/releases/search-20261230/services-overlay.json。当时 backend b4c4044afcce、frontend e3fdad2e5dcf，分别保留 rollback-search30b-20261230。确认无在途后撤该层，仅恢复 backend/frontend，同步百度宿主镜像、校验并重载 nginx。Yded 发现任务已成功，保留清理证据、未知清理状态和发布历史。 |
| 影片发布流与错误复核 | 在 social-fix29 后追加 `E:/gying-tools/releases/hub-flow-20261229/services-overlay.json`。前后端分别保留 `rollback-hub-flow-20261229`（backend `2f2e310473fa`、frontend `f2d1faeb3aa7`）。确认无在途后撤该层，仅恢复这两个服务，同步百度宿主镜像并检查、重载 nginx。 |
| 贴吧扫码与微博逐条确认 | 在 publishing-20261228 后追加 `E:/gying-tools/releases/social-20261229/services-overlay.json`。三个 `rollback-social-20261229` 标签对应 backend `a46cf0330fb7`、frontend `fa48f1ec346c`、发布器 `b2f603643f62`。先核查在途、手动标记及未确认外部结果，旧版本无法隔离手动资源，存在不兼容记录时停止回退。安全时撤末层并核对镜像，仅替换三服务、同步百度宿主镜像、测试并重载 nginx，保留全部卷与审计。 |
| 贴吧与微博界面修复 | 覆盖层 `E:/gying-tools/releases/social-fix29-20261229/services-overlay.json` 仅替换 frontend 与 social-publisher。回退标签 `rollback-social-fix29-20261229` 保留旧镜像，后端不重启。回退前检查无在途、贴吧发帖关闭、微博 UNKNOWN 保留，按同一覆盖链只替换两服务并重载 nginx。 |
| 多平台发布与目录复核 | 在 automation-read 后追加 `E:/gying-tools/releases/publishing-20261228/services-overlay.json`。三服务均保留 `rollback-publishing-20261228`，对应 backend `82e18e749b0c`、frontend `12791a37bc9e`、发布器 `8ca5c786949b`。排除在途及待核实的新增发布后撤下该层，核对解析镜像，仅替换三服务，同步百度宿主镜像指向并重载 nginx。保留账号卷、审计和历史 UNKNOWN。仅回退本次前端时，将该覆盖层的 frontend 镜像改为 `gying-movie-frontend:rollback-publishing-results-20261229`（r2，`43a56473a5ed`），核对后只替换 frontend 并重载 nginx。r1 的回退标签为 `gying-movie-frontend:rollback-publishing-ui-followup-20261229`，指向 `sha256:597e1ca1ae41d3053e62ae4c007c9f745c566871c18d4b2c8e376419b42993af`。 |
| 自动化中台 | 原覆盖链在 search-choices 后追加 `E:/gying-tools/releases/automation-20261228/services-overlay.json` 和 `automation-read-20261228/services-overlay.json`。前后端均保留 `rollback-automation-read-20261228`（中台首版）和 `rollback-automation-20261228`（上线前）。排除在途后按需撤下末一层或两层，仅替换两应用，同步百度宿主镜像指向、重载 nginx。保留发布历史，未知结果禁止重放。 |
| 影视与资料候选 | 保留 `gying-movie-backend:rollback-search-choices-20261228`，对应 `materials-owned-20261228-r1`（`49fc4016a7cc`）。现役覆盖链在资料自有转存版后追加 `E:/gying-tools/releases/search-choices-20261228/services-overlay.json`。回退前排除在途和待复核资料任务，撤下最后一层覆盖，仅替换 backend，同步百度宿主镜像指向并重载 nginx。回退后资料搜索会自动转存。 |
| 资料自有转存与 QQ 静默 | 两应用均保留 `rollback-materials-owned-20261228`，对应 `tvmaze-qq-20261227-r1`。新覆盖与 QQ 源、运行副本回退文件在 `E:/gying-tools/releases/materials-owned-20261228/`。回退前先排除在途或待复核的 `QQ_MATERIAL_TRANSFER`，旧版无法接管。沿用原覆盖链、同步百度宿主镜像指向并恢复对应 QQ 插件。 |
| TVmaze 与 QQ 计时 | backend 和 frontend 各保留 `rollback-tvmaze-qq-20261227-r1`，对应上版 `materials-20261226-r3`。沿现役 Compose 覆盖链，仅将两应用换成回退镜像并同步百度宿主镜像指向。部署覆盖在 `E:/gying-tools/releases/tvmaze-qq-20261227/services-overlay.json`，按[部署与回退](deployment.md)复核入口与任务检查点 |
| 本次QQ自有临时分享与光鸭流程 | `gying-movie-backend:rollback-qq-owned-share-final-20261219`保留b11自有临时分享兼容基线；`python -B -X utf8 E:/gying-tools/releases/qq-owned-share-final-20261219/release.py rollback`仅恢复backend及宿主PIN，保留payload v1、账号、目录和所有提交/清理意图。回退恢复光鸭旧任务状态读取策略，QQ库存回复与回收修复保留，存在未完成光鸭任务时不退到更早不支持该任务的镜像 |
| 本次光鸭来源与系列候选 | `gying-movie-backend:rollback-guangya-source-20261218` 保留 `sha256:cb4d9540c70a0cc837ae25b55a13a2d3c9e4bc756dee2c08f327a0d04a666d29`；`python -B -X utf8 E:/gying-tools/releases/guangya-source-20261218/release.py rollback` 仅回退backend及宿主PIN，保留既有QQ配置、历史任务/清理意图和独立光鸭实验；不启用第二夸克账号或恢复追更 |
| 本次QQ召回与短期分享 | `gying-movie-backend:rollback-qq-recall-retention-20261218` 保留 `sha256:c97f09bd3b4128aee831b5a2714ce8cb830b35a5b9d3dbfe238cf833f9b41cc0`；`python -B -X utf8 E:/gying-tools/releases/qq-recall-retention-20261218/release.py rollback` 仅回退backend及宿主PIN，回退前按外部交付配置脚本进入全局原链模式；保留已排deadline、临时标记、UNKNOWN/删除意图，不启用第二账号或恢复追更 |
| 本次国产转存与QQ分流 | `gying-movie-backend:rollback-domestic-drive-policy-20261218` 保留 `sha256:17cdb1adfdefcb47e58e8de2bc466878b32e278b1d0058a87f79fcfd39fa2884`；`python -B -X utf8 E:/gying-tools/releases/domestic-drive-policy-20261218/release.py rollback` 仅回退backend及宿主PIN，须按外部保护保持机器人离线。新QQ配置回退只恢复全局原链安全模式，不启用第二账号或恢复夸克追更；SQL/任务/账号意图保留 |
| 本次混写节目目录 | `gying-movie-backend:rollback-mixed-title-20261218` 保留 `sha256:0e4fa340ffcb892e6bb3d6fd7d71abe7ef1b2d263a811578aa5299512385edff`；仓库根执行 `python -B -X utf8 E:/gying-tools/releases/mixed-title-20261218/release.py rollback`，沿现役Compose仅回退backend并同步宿主百度扫码助手PIN；保留任务、保存目录、账号绑定及UNKNOWN意图 |
| 本次网盘目录识别 | `gying-movie-backend:rollback-drive-directory-20261217` 保留 `sha256:ca5189442a0b3a6f4195cc8a0788de610f86f8ee36401a03a2e331b5922d4674`；仓库根执行 `python -B -X utf8 E:/gying-tools/releases/drive-directory-20261217/release.py rollback`，沿现役Compose仅回退backend并同步宿主百度扫码助手PIN；保留当前SQL、任务、保存目录、账号绑定及UNKNOWN意图 |
| 12月15日 海报图源 | `gying-source:rollback-poster-20261215` 指向 `e2e0ddbb…`。仓库根执行 `python -B -X utf8 E:/gying-tools/releases/performance-m0-20261208/poster-origin-20261215/deliver.py rollback`，校验空闲和账号后仅回退 source，保留观测，不重放入库 |
| 12月14日 QQ 目录核验 | `gying-movie-backend:rollback-qq-season-failures-20261214` 指向 `05ea0148…`，仅回退本次后端并同步宿主扫码助手镜像指向。[原发布记录](history/qq-season-failures-20261214.md) |
| 本次QQ首轮候选召回 | 保留backend `efc38fbae25c676125d6b6a89855bdbbf9e333b23da6e4c2f8f43cab245ba34d`；恢复外部pin `E:/gying-tools/releases/qq-candidate-recall-20261213/backend-overlay-before-first-round-candidates-20261213.json` 后沿现役Compose链仅替换backend；无SQL、账号或任务迁移 |
| 本次QQ年番与电影目录 | 保留backend `e9571d192905…`；`python -X utf8 E:/gying-tools/releases/qq-directory-recognition-20261213/delivery.py rollback` 仅恢复后端和原56层Compose链并同步Baidu host PIN，保留任务、账号和原分享状态 |
| 本次OpenClaw端口恢复 | 原退出容器 `openclaw-openclaw-gateway-1-port-rollback-552c8ca45d60` 与原镜像3814fb1f…保留；脚本回退在 `E:/gying-tools/releases/qq-directory-recognition-20261213/openclaw-port-repair/previous-runtime/`；3978仍受排除时不得切回原端口，原10分钟恢复日志与认证备份保留 |
| 本次QQ电影来源修复 | 保留 backend `cff0680576…`；`python E:/gying-tools/releases/qq-movie-directory-20261212/delivery.py rollback` 只恢复后端和原 55 层 Compose 链并同步 Baidu host PIN；影片、任务、账号与原分享状态保持 |
| 本次QQ节目范围修复 | 保留 backend `d7f2fe2a…`；`python E:/gying-tools/releases/qq-media-scope-20261212/delivery.py rollback` 只恢复后端和原 54 层 Compose 链并同步 Baidu host PIN；影片、任务、账号与原分享状态保持 |
| 本次QQ首季候选修复 | 保留 backend `4c409419…`；`python E:/gying-tools/releases/qq-season-year-20261212/delivery.py rollback` 只恢复后端和原 53 层 Compose 链，并同步 Baidu host PIN；前端/Quark、SQL、任务与账号状态保持 |
| 本次季目录/资源监控 | 保留 backend `eac549d0…` / frontend `411e895a…`；`python E:/gying-tools/releases/season-monitor-20261211/delivery.py rollback` 仅恢复这两服务并同步 Baidu host PIN，沿用现役 Compose；SQL/任务、模型配置及 Quark 保持 |
| 本次QQ网盘恢复 | 保留backend `1ebdf898…` / Quark `78a624a8…` 的账号绑定兼容组合；`python E:/gying-tools/releases/qq-uid-compat-20261211/delivery.py rollback`沿用原Compose并同步Baidu host PIN。更早 `22a7dbd3…` / `4d97439c…` 有新QQ账号/执行标记时禁止恢复，不覆盖任务或Cookie |
| 12月10日 source调用观测 | 旧source镜像`3d799f289cab…`保留`:rollback-activity-20261210`；`python -X utf8 tools/maintenance/service_activity_release.py --output E:/gying-tools/releases/performance-m0-20261208/service-activity-release-20261210 --rollback`恢复原Compose链/观测false，SQL/对象/任务保持，先确认在途及账号ENV边界 |
| 12月10日 搜索资源季合集 | 前backend镜像 `73eef19053bc…` 保留 `:rollback-search-collection-20261210`；`python E:/gying-tools/releases/search-collection-20261210/delivery.py rollback` 只恢复后端并同步Baidu host PIN，保留当前SQL/state/网盘文件 |
| 12月8日 M0 前后端 | 旧镜像 a6d378d2… / 9d1ad258…保留 `:rollback-performance-m0-20261208`；`python E:/gying-tools/releases/performance-m0-20261208/delivery.py rollback` 沿用原Compose并同步Baidu host PIN，保留当前SQL/state/模型配置和索引 |
| 12月8日网页模型测试 | 前后端旧镜像 `7befce7e…` / `a2f49e56…` 保留 `:rollback-model-test-20261208` 标签；`python E:/gying-tools/releases/model-request-test-20261208/delivery.py rollback` 同步恢复原nginx测试路由及Baidu host PIN，不恢复模型配置、SQL或索引 |
| 12月7日性能优化四服务 | 原四镜像均保留 `:rollback-20261207` 标签（backend `65f02482…`、frontend `70d8629b…`、gying-source `f24203be…`、social-publisher `8b6dd6e7…`）；须先回退12月8日版本，再执行 `python E:/gying-tools/releases/perf-opt-20261207/deploy.py rollback`（含同步恢复宿主机 Baidu `expectedBackendImage` PIN 与重载 nginx），不改配置/state/审计 |
| backend（历史模型路由阶段） | sha256:cd63a10afde950f13fa2322ca777c052c85e16fea5d0a5d9768ad7975714b116；需先退回 `65f02482…` 后再用 `E:/gying-tools/releases/model-route-names-20261207/client/deploy.py rollback` |
| frontend（历史模型路由阶段） | sha256:60f29fd52a7cb9c92eaa1ec615e82289db34a7ea8055904e2a7ec6c641a2bc34；退回 `70d8629b…` 后按父目录顺序回退 |
| 11月28日两应用覆盖 | 历史回退脚本 `E:/gying-tools/releases/drive-backup-accounts-20261128/release.py` 仍探测旧端口 `8880`，不可直接执行；如需进一步回退，须先核对现役端口 `18880` 和备用扫码票据兼容性 |
| gying-source（更早阶段） | 旧镜像76fe318b24b1…；覆盖及三age认证检查点见[百度恢复](evaluation/baidu-torrent-recovery-20261118/README.md) |
| Agent | 上一JAR 0ecca4de…及历史包保留在`.local/runtime/backend`；按当前受管身份正常排空后恢复，不恢复旧state/索引。受管回退脚本/固定计划在 `E:/gying-tools/releases/performance-m0-20261208/agent/rollback/`，执行前核对当前PID与计划hash；先退Agent再退Movie时兼容旧claim。沿用既有加密备份 |
| 日常/灾备 | 沿用[加密备份计划](security/backup-plan.md)；已记录的dry-run不等于完整自然备份或异机恢复 |

当前SQL、来源身份、别名、任务审计、上传文件及state/key在应用回退时保留；有新身份历史、百度未决意图或不兼容进度时禁止直接启动旧消费者。存在QQ账号或执行标记时只可恢复识别该标记的后端/夸克组合。早期检查点和旧版本从[发布台账](history/releases.md)及[Git原文](history/README.md#git-history)追溯。

## 仍需处理

- 百度临时清理任务 21、22、23 原目录均已移入回收站，同账号、同路径、同目录 ID 的对象仍在。21、22 精确删除返回 132，平台要求验证，23 未重提。仅在远端核实对象消失后允许结案。
- 百度清理任务 21、22、23 已全部成功。tmdb_tv_224377 → Yded 线上只读合并检查无阻断，待管理员创建新预览并执行。
- 12月30日 20:50–21:01 手动提前执行三类 GYING_WEEKLY，共 10 条新增发布回读成功。3 个批次均含未完成项，详见[台账](history/issues.md#gying-weekly-source)。下次计划恢复 12月31日 12:55、12:58、13:00。

| 事项 | 下一步与边界 |
| --- | --- |
| 资料搜索与光鸭暂停 | OpenClaw 插件的独立帮助仍显示旧版自动转存提示，实际搜索已要求先选序号。此前夸克实测样本无需提取码。12 月 28 日只读复核发现百度资料任务 19734 已确认分享并进入清理，分享详情查询出现 404 和 BAIDU_API_NEG_21_OWN_SHARE_DETAILS，现为 FAILED/REVIEW。链接失效未确认，保留任务，不重放写入或删除。夸克 19732、19733 在计划阶段被拒，后者达到扫描上限。网页登录后的完整转存和 QQ 群内收发未独立验收。光鸭仅保留旧任务恢复与清理。 |
| 采集与资源跟进 | 12月28日三源元数据均成功。独立的 GYING 电影、剧集和动漫转存任务 19724、19727、19728 均标记 FAILED，含4条已发布待修复和3条失败，未重放。TMDB→GYING 新资源上传仍待观察。 |
| 百度 | 当前专用账号INFO/TOKEN已验证正常；自动采集仅种子；临时搜索视频在清理开启时允许；QQ新任务1分钟，旧10分钟标记和已排deadline保持。22日QQ7/8仍CHALLENGE_REQUIRED需官方验证；来源格式误报已修。17584/17606/17622等deferred UNKNOWN保留 |
| 重复影片 | 11月11日66组、11月17日新增6组已成功；7组运行态/清理/身份阻塞及排除理由保留，候选不等于已确认重复 |
| M1 恢复预检 | 12月13日 08:45 的回执含重名 PID 键，保留 `scopePassed=false`。09:23 另一独立空引擎预检通过。12月14日四个旧后端镜像的追加层摘要复现，父镜像分别加载各自 320 个应用类。一个代表镜像已独立导入并核对 JAR。第 20 秒的容器存活记录无法证明 Spring 就绪。[空引擎](performance-execution.md#12月13日维护后复核)、[追加层与类加载](performance-execution.md#m1-layer-20261214) |
| 主机/依赖 | 11月13日入口已恢复；内存压力、Quark2262远端结果及APP_TRUSTED_PROXIES精确地址失配未解决，MinIO/backend本进程完整业务链仍有验收边界 |
| AI | 电影身份/核心主题与联网相关性仍缺证；11月4日7轮为部署前开发观测，模型满足3/部分1/缺证2/未满足1、真人0，第一阶段未完成；下一步见[质量诊断与实验设计](ai-evaluation.md#learning-evaluation) |
| 性能后续 | [调优总览与七日请求分布](performance-execution.md#perf-current)已更新。12 月 28 日只读统计中 QQ 占 2xx API 累计耗时 84.05%，13:48–17:23 新增 14 条完成事件，两次至少 10 秒的请求均在资料选择阶段。先隔离拆分该路径，继续收集候选发现样本。12 月 27 日隔离基线 90,000 次、Research 分档 9,000 次成功，混合负载与产品 SLO 未建立，候选 P95 超限未部署。M0-C 继续关闭。采集报告内存优化仅影响离线工具。 |
| 镜像与 JAR 清理 | 12月14日 01:25 盘点 14,596 份引用，246 个镜像中 220 个保护、26 个待审，14 个容器、19 份 JAR 共 674,340,179 B。原 216 项保护保留，3 项因引用转为保护，实际释放 0 B。候选引擎独有层账面 4,760,948,813 B，逻辑合计 9,340,390,316 B。22:51 引擎已有 248 个镜像，执行任何清理前须重新核对引用。regular 缺 snapshot 1254，净物理回收未知。VHDX 文件长度 104,052,293,632 B。具体删除未授权，无清理或压缩。[恢复来源](performance-execution.md#12月14日-m1候选恢复来源)、[盘点对照](storage-inventory.md#盘点成本复核) |
| 接口耗时 | 12月9日至13日共 2,601 条 2xx API 记录，QQ 搜索回复 209 次占累计时长 84.25%。换版后截至 14日 17:14 的 28 条服务完成事件中，6 次资源选择占 59.64%。网页片库读的相关推荐与首页合计占该组 70.20%。相关推荐跨 JVM 仅 413/417 项相同，暂停。首页单独 SQL 中位 398.27 → 244.06 毫秒。完整 HTTP 矩阵 66,000 次输出、样本和资源通过，CPU/P95 超限，保留现役。[分段](performance-execution.md#qq-stage-order-20261214)、[排名](performance-execution.md#相关推荐筛选实验)、[首页](performance-execution.md#home-sql-http-20261214) |
| QQ 读取新鲜度 | 12月14日现役 source 隔离验证显示，首次快照缺入库字段，跳过资源读取会让 3 类异常输入从零提交变成入库。现役 Java 248 项回归通过，分季第二次读取可恢复新候选。28 条完成记录中未命中该重复查询路径。保留独立读取和失败重试。[验证范围](performance-execution.md#qq-metadata-read-20261214) |
| QQ 成功回复 | 12月14日 18:50–23:02，`05ea0148…` 的 23 条服务完成记录共 276.811 秒，同窗 23 条 HTTP 200 共 302.104 秒。两次最长成功回复共 132.883 秒，各对应一条同片百度临时任务，任务合计 114.361 秒。五日旧样本没有同类首次成功。23:39 后新版另行计时。缺共同请求标识，保留回复前复查。[时间与证据](performance-execution.md#qq-success-20261214) |
| MySQL I/O995 | 12月11日原日志/源码/AIO堆栈/PID支持官方Bug30567295致命重试缺陷；最初取消源未知，12项Linux及独立核对通过。候选8.4.13源码已无旧断言，但现役Win11专业版23H2过支持期、旧认证选项在8.4移除、账号分布1142未知；12月6日历史49份认证回执匹配，本次只SQL密文SHA/认证通过，完整限额核验未放行/恢复未验。15份公开材料/进程/配置/原策略复核通过，`readyForEngineUpgrade=false`。现役8.0.28、bootstrap6340/child26156及30/60秒策略保持，未升级/重启/改防护或权限；[诊断与预检](mysql-io-995.md#候选与恢复预检) |
| MinIO共同输入/服务生命周期 | 12月11日128原图文件探针、清单回执绑定守卫和最终47项Linux回归通过；唯一的新合并全量19,687文件/40,425目录创建及复制通过，但原1,800秒门限内仅持久化审计12,640文件/26,554目录，重开/回放未执行，不准入迁移。独立清理、生产四身份/运行态与128MiB/swap0保持，当前形态结束，不重复同实现全量或扫描矩阵。source同代首次覆盖24小时、206请求/忙时2.62%，非七日/每条外部定时链证明；publisher浏览器本已按需，扫码/CLI内存状态阻止直接停进程。保留MinIO/两服务，下一单元M1/M4，见[最终裁决](performance-capability-inventory.md#全量合并实现的最终裁决)与[生命周期](service-activity.md#publisher生命周期的源码边界) |
| M4 自然使用 | 12月14日 23:02 复核前代 62.32 小时/517 次请求，后代 37.39 小时/216 次、忙时 959.654 秒，19 次入库均 2xx。两代累计 99.71 小时，保守静默 96.08%，距七日仍缺 68.29 小时。代际间隙、账号和暖会话恢复仍待验证。publisher 的 18 条 POSTED 与 4 条 UNKNOWN 沿用 12 日 00:02 观察。两服务常驻。[分代复核](service-activity.md#source-20261214-2302)、[等待策略](service-activity.md#12月13日常驻事件等待筛选) |
| M4 海报传输 | 12月14日现役 source 镜像隔离 HTTPS 回环 9 项全过。调用方 120 秒超时时尚未提交，随后替身数据库提交一次，处理器总时长 124.118 秒，监控记一次 aborted/5xx。历史写入、图源与出站原因未核，保留原预算、重试和证书策略，未知结果禁止重放。[证据与限定](service-activity.md#12月13日采集与海报等待) |
| M1 候选恢复来源 | 12 月 14 日核对 10 月 29 日加密镜像与四个候选的 28 个共享层。扣除 24 个增量数据块后账面差额 321.67 MB，若为此额外保留旧整包则反增约 1.17 GB。另用同 ID 留存镜像和临时 MySQL、Redis 通过两轮启动及 13 个 HTTP 请求。独立恢复产物至业务的连续验证、MinIO 和原数据恢复仍缺。原 14 个容器身份保持，未释放空间。[来源与预算](performance-execution.md#m1-shared-20261214)、[验收范围](performance-execution.md#m1-http-20261214) |
| M3任务查询 | 12月12日状态分组累计19,050行，估算18,998行；代表metadata/P2P/follow-up SELECT根节点约0.44/4.82/1.73ms、已有索引且当下无可领取项。累计digest权限1142，长期CPU/锁热点未证；不增加列/索引、不改JSON/重试/Redis/no-store。[测量口径](performance-execution.md#m312月12日任务查询测量) |
| B0类加载/紧凑表示 | 12月13日干净cea9db8的487源/单17.0.20整树构建、原样2,145项（1,994通过/151跳过）与167类XML通过，无旧源覆盖/套件排除。当前API memo新962dda0e…/54f458cd…两臂各2,147项（1,996通过/151跳过/0失败错误）、168类XML与156响应一致；原57、显式mapper变体及两项无自动时钟契约分别保留，JAR仅Research四类变化，源/JAR类归属闭环。构建CPU+6.19%、峰值-10.3%，旧警告及旧SHA的活对象/SQL边界保留，不抵消或移用；普通薄JAR非部署入口。685/866份证据独立复核、4设施清理、生产保持；停止本候选资源准入和完整HTTP/部署，同版不重跑。可部署包装/现役兼容、新SHA筛选/SQL、总资源/任务峰值/恢复仍缺；有新成本证据才重开，否则转独立M4/M1。[整树与资源裁决](performance-class-loading.md#12月13日唯一编译链与整树候选) |
| JVM资源候选 | B0-H三对真实60秒周期、10接口共60,000次成功调用完成，响应摘要/已列契约一致；RSS中位约778.46→722.44MiB，仅降7.2%，多案例CPU超限，推荐一批P95退化59.26ms。门禁失败、候选结束不发布；生产JRE/堆上限/GC参数保持，任务/模型峰值及自然周期仍未覆盖，见[最终裁决](performance-execution.md#全后端60秒周期隔离协议) |
| Research请求成本 | M0-R离线12场景三对筛选通过；生产兼容产物1,602通过/134环境跳过，独立compile及同字节码回归通过。正式三对66,000次HTTP响应/已列契约/资源通过，但CPU/P95超门禁，完整候选不准入、不部署。54项设施清理、冻结来源/JAR及门禁重算一致；单对22,000次CPU归因完成、18项设施清理，只定位成本落点、不重裁旧失败。[范围、产物与放行条件](performance-execution.md#m0-rresearch只执行本次请求需要的工作) |
| 推荐重复工作 | M0-P只渲染最终解释/信号并增量复用冗余度，空结果跳过无用协同聚合；原权重/过滤/排序/同系列规则保持，无跨请求缓存。同JVM逐位、三对1,500次离线筛选、现役兼容产物1,725项（1,706通过、19环境跳过）与83项必需真实SQL通过；正式72,000次HTTP响应/已列契约/资源/恢复一致，但逐案例CPU与Research P95门禁失败，候选不准入/部署。54项设施清理、生产身份未变；不全局舍入、扣JIT/GC或降低门禁。[证据与下一验证](performance-execution.md#m0-p推荐只解释最终结果复用已计算的冗余度) |
| 片库可靠变化检测 | 12月10日34个保护触发器经DEFINER入口核验，“零可见=无触发器”推断撤回。账本SQL三对54,120次成功，读CPU少53.9%–86.6%，但单行写CPU增0.9%–52.8%、binlog增15.62%、表文件约15.11MiB；47项定向全过，独立暂存全量1,799通过/33环境跳过及compile通过。搜索提前加载使独用活对象14.16→114.94MiB，按需接管修复后与现役接近；AI独用仍95.40→164.84MiB（约+73%），三对摘要一致但占用失败。12月13日当前源码三对profile摘要一致：共享使初始化分配降36%、保留堆仅降12.8%，但未变刷新慢4.46倍、热工作组慢8%；FrozenJdbc不含实际SQL。新编译106项定向与独立MySQL 36项通过，但净成本仍未证明，M0-C继续不准入、SQL/共享开关保持关闭、生产无DDL/部署。[门禁与证据](performance-execution.md#m0-c统一数据所有权不能放宽新鲜度) |
| 低占空比/向量实验 | publisher观测候选50项回归通过但正式7例CPU/1例P95失败，不部署，见[调用观测](service-activity.md)。S2原策略九次服务端2.509–6.381秒、加载占84.9%–97.5%仍为历史诊断；12月12日日志前缀延伸后embedding仍10次。部署包离线查询/建库缓存与失效验证、11项已有构建测试及独立SHA/数字通过；每任务0/1次语义调用，未证重复向量热点。保持原批处理/缓存/CPU卸载、模型/索引/配置；当前argv不可读，完整真实任务/资源/质量未验，不申报生产收益。[范围与复现](performance-execution.md#s2bge-m3-运行时实验) |
| 安全/维护 | G01–G11、完整自然备份/重启/登录恢复、异机与离线私钥验证未闭环 |
| QQ/发布/UI | 真实群内端到端、主动消息权限、周榜、临时删除/配额、外部发布、真机/部分真实事务、Gmail免费域拒收仍待处理 |

工具中间步骤、长期usage/成本和增量索引等仍属待完善能力，架构边界见[AI架构](ai-architecture.md)，完整未决清单见[问题台账](history/issues.md)。Wikidata、IMDb、Trakt尚未接入，许可与选型见[来源研究](evaluation/metadata-update-watch-20261115/sources/metadata-sources-research.md)。

## 长期不变量

- movie_metadata/resource_link/movie_source_identity为主模型；外部ID与canonical分开，utf8mb4_bin及关联历史保持。
- 分享验证后入库；未知身份待审，合并先预览/授权，优先软删除和关联迁移。
- UNKNOWN/PUBLISHING/旧FAILED不批量重置；恢复先关自动化，不用旧dump覆盖在线数据、不删除卷或恢复NapCat。
- 任务注册/实际运行、HTTP/业务完成、程序/人工质量、mock/真实、备份/恢复分别成立。

## 验收

| 日期 | 已验结果 | 仍有的边界 |
| --- | --- | --- |
| 12月12日 QQ同名作品/电影来源 | 17 套件 510 项现役兼容回归通过；部署代码拒绝 E4YG 电影/剧集混选及《结婚大作战》2009/2015年份冲突，同剧八季 171 视频保持原范围，正确2015影片纯内存正例通过；backend/nginx/公网六影片接口均200、QQ健康与启动日志0 ERROR通过 | 两条实际来源使用此前官方只读扫描的冻结目录树复核；未主动发QQ或转存，群内新转存待自然验证 |
| 12月11日 季目录/资源监控 | 后端 201 项定向兼容测试通过，候选 JAR 与上线包一致；前端 10 项离线、12 项监控模型、TS/目标 lint 与生产构建通过；11678 原分享内第1季6集识别、全量统计和默认20条末页1425、ADMIN/no-store、真实页面/API入口与启动日志通过；修复入口单条/所选任务模拟和手机页面通过 | 目录 AI 主接口单次实时探针返回 HTTP 503（上游服务不可用），未返回季识别输出；11678 已按规则识别。修复交互采用模拟任务验收 |
| 12月8日 M0桥接/M1盘点 | Agent246项verify，管理员受管正常停止旧8884/独立启动新25608，保护配置/索引/其他服务hash通过；版本21已应用，空闲确认12.995–13.002秒，真实网站只读问答单次SUCCEEDED/attempt1/39.437秒/2证据。M1扫描10,632份引用材料、227镜像及19 JAR，保护与候选清单/静态HTML已生成 | 单次问答非模型质量/长稳证明；M1无删除授权或动作，9.34GB为引擎非共享层账面、非净回收承诺。完整Docker缓存统计缺快照，image-only只读统计可用 |
| 12月8日 M0前后端 | 后端1,583项执行通过/138环境跳过，另14项真实MySQL全部通过；前端构建/TS、2项模型页与12项首页浏览器回归通过。首页/卡片字节减少78.36%/78.11%；三轮旧新ID/总数对照、无重叠分页、完整详情、no-store/匿名401/内部公网404、旧Agent版本21同步、桌面390px无溢出、公网首页/API200和启动日志通过；Baidu PIN同步 | 三次回环样本非P95/容量；后端新首页642/11.8/8.0ms，旧并行四请求815/38/21ms，不承诺尾延迟倍数。共享快照未启用，完整长稳/自然周期与模型质量另验。全仓lint有既存测试display-name错误，改动页面lint无错误 |
| 12月8日网页模型测试 | 40项后端定向、compile/package、2项网页回归、ESLint/TS/构建及17项隔离nginx检查通过；桌面/手机真实按钮：主站Responses结构化200/4.86秒，星驰403/0.98秒，本地BGE-M3 200/1024维/7.96秒；公网首页/API200、管理Access302及启动日志通过，版本18及配置原字节保持 | 星驰仍拒绝请求，不能充当有效备用；本次真实影视查询成功约36.47秒，但主站延迟波动，简单测试不证明复杂查询稳定；状态页模型列表探测曾offline后online，无真实转存/发布 |
| 12月7日 全栈性能优化 | 后端1,557/1,557全量单测、爬虫单测及前端构建通过；四服务+nginx启动0 ERROR、匿名401、Baidu PIN同步。5服务总内存990.2→557.4MiB（-43.7%，backend镜像1.18GB→408MB），`/api/movies/filters` 782–869→9–14ms，搜索热查询351–429→12ms（新词28–80ms），`/media/`缓存25.7→4.8ms，gzip减重62%–77% | 高负载长稳内存曲线及后续自动任务周期待自然观测 |
| 12月7日 模型路由与error:null修复 | Agent 243项verify、Movie 25项及前端构建通过；独立备用模型名/客户端标识/error:null兼容通过，版本18同步、600存储、Vue入口算术/只读工具/简短追问200、匿名401与启动日志通过（[脱敏验收](E:/gying-tools/releases/responses-null-20261207/acceptance.json)） | 较长追问仍现上游403（31–34秒），30秒单站/20秒目录预算未改；8夹具仅小样本，非生产或真人评估；无真实转存/发布 |
| 11月23日隧道 | 官方SHA-256/签名及唯一进程通过；09:53–09:58共303秒，56次HA均4，主页/API/图片及匿名拒绝通过，新增请求/连接错误0 | context canceled表示请求取消，不能单独判掉线；有效备用线路待补 |
| 11月19日TVmaze | 接入156项/频率调整108项后端定向，前端11项、构建/隔离Linux/视口/本机公网入口通过；首18190为10尝试、9关联、1候选、0失败 | 90待后续预算；6小时自然轮次未复验 |
| 11月18日百度恢复 | source61项回归；17761两文件45,961B及官方内容/目录/账号核验通过，首自然18125四文件255,864B成功 | 后者未再次逐文件独立官方核验；父103处理/84成功/19跳过/2历史失败为当时快照 |
| 11月17日去重 | frontend37项回归及入口通过；单次6组、6来源/别名/18历史，23资源/12目标任务保持，12新旧详情通过 | 全库17,967→17,961、候选87→81仅当次观测，7阻塞未合并 |

各轮只保留最终结果和必要限制，详细过程、历史恢复流水与回退入口见[发布台账](history/releases.md)；纯文档整理不刷新运行观测日期。
