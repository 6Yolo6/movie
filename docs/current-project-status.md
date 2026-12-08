# 当前项目状态

更新时间：2026-12-08（Asia/Shanghai；本次复核网页模型测试，各项运行事实保留各自观测日期，详见[发布台账](history/releases.md)）。

[文档导航](README.md) · [部署与回退](deployment.md) · [发布台账](history/releases.md) · [问题台账](history/issues.md) · [模型配置](ai-model-providers.md)

## 当前目标

维护统一片库、自有资源及可追溯的采集、归档和发布，提供网页/QQ检索、推荐和有依据的AI回答。机制与操作步骤见专项手册；本文只保留当前配置、版本及未决事项。

## 运行架构

| 层 | 接线与位置 |
| --- | --- |
| 公网 | gyinghub.dpdns.org → Cloudflare Tunnel → 127.0.0.1:80 nginx → frontend/backend |
| 业务 | Java17 backend、Next.js frontend、Python gying-source、Node social-publisher |
| AI | 网页分流/加密队列 → 本机Agent 5000 → Ollama 21434；Router 5002、Vue 3000仅本机 |
| 数据与集成 | Windows MySQL、Redis、MinIO、PanSou、quark-auto-save、独立OpenClaw |
| 主机 | 仓库 D:/gying-movie/movie；Agent D:/ai/local-ai-agent；Docker数据 G:/dockerdesktop/wsl/DockerDesktopWSL |
| 部署 | 显式 -p gying-movie -f docker-compose.prod.yml，加各服务现役覆盖；私有配置在仓库外 |

QQBot每日推荐、原腾讯频道CLI、social-publisher分别维护。NapCat停用，旧secondary/qq-v3目标为enabled=0。Tunnel配置仍在 E:/gying-tools/cloudflared/config.yml；原计划任务运行cloudflared 2026.11.1，产物在 E:/gying-tools/releases/tunnel-stability-20261123/，固定HTTP/2、IPv4与loopback 20241。

11月26日QQ链路恢复：频道CLI因nvm切换留在旧Node全局目录，现使用LOCALAPPDATA下GYing/tools/tencent-channel-cli独立安装的1.0.10；扫码重新授权后登录及官方帖子读取通过，原每日09:00、3篇、间隔300秒计划启用，下一自然发帖待验。群机器人原连接期间有持续token刷新网络失败，12:57仅重启原OpenClaw恢复新连接；13:02及13:18后自然群消息/回复有官方200和消息ID，搜索后端认证、原插件/白名单/UTF-8文案保持，重连后错误0；30项离线发布回归通过。

11月27日群机器人恢复：05:27 QQ会话报4009超时，07:02用尽100次重连；12:33后凭证刷新成功，但收消息的WebSocket未自行恢复。20:13仅重启原OpenClaw容器；QQ鉴权与网关请求200、20:13:32收到READY，原镜像和配置保持。群内新消息回复待自然验证。

规则模式下，GYing-Tunnel独立固定到已验美国V6666，30秒主动健康检查；订阅增强、生成配置与运行态一致，普通代理选点不再牵连此出口。DIRECT及其他候选未通过实际7844握手/完整HA验收，只有一条已验出站，有效备用线路待补；回退见[发布台账](history/releases.md)。

11月27日公网恢复：Windows Tcpip 4231确认出站临时端口耗尽；格式工厂附带的BrightData服务一度占用约10,870个TCP套接字，其中10,033个为CLOSE_WAIT。该服务已停止并由自动改为手动启动。公网首页和影片列表API、源站及隧道就绪均返回200，未见新端口耗尽错误；隧道本次验收为3/4条连接，第4条因Cloudflare边缘连接重复仍在重试。

11月28日13:04复核：隧道4/4，公网首页及影片列表API均200。12:38–12:58的5次超时来自cloudflared虚拟DNS服务的探测，日志同期无隧道断连；后续一轮未再报错，系统与TUN DNS均解析出真实边缘地址。更新检查一次EOF后复测官方地址200；未重启或修改配置，未定位探测超时的上游环节。

11月28日21:51夸克账号切换：旧账号被上游限制新建分享，已将已验证的备用账号移到首位。1,364条旧追更已停用，记录和旧账号保留。认证配置、夸克管理页及QQ后端健康检查返回200，22:11群内首笔新请求因新账号根目录缺少 `救星小窝基地.jpg` 未生成分享；22:53补入原图并读回确认，重试分享待验证。

## 已具备能力

| 领域 | 当前能力 | 说明 |
| --- | --- | --- |
| 片库与页面 | 分类、收藏/评论/通知、审核、软删除、国际化/主题/响应式 | [API](api.md)、[知识导读](project-guide.md) |
| AI与推荐 | 复杂查询计划、人物核对、BM25+BGE-M3/RRF、指令4B、Bing来源、多轮候选和推荐理由；模型支持本地或外部兼容API配置 | [架构](ai-architecture.md)、[模型配置](ai-model-providers.md)、[评测](ai-evaluation.md)；质量与点击收益尚无完整结论 |
| AI Harness | 加密任务/回执、requestKey、45秒可续期lease、有限重试、取消和幂等恢复 | [应用级Harness](ai-architecture.md#harness-scope) · [恢复契约](ai-architecture.md#7-租约回执与恢复) |
| 元数据 | TMDB/GYING榜单增量、TVmaze剧集变更、来源身份和语义指纹去重 | [采集手册](metadata-weekly-transfer.md) |
| 网盘/P2P | 按盘独立工作流、自有分享、磁力文本/种子归档、百度逐文件校验 | [网盘手册](cloud-drive-workflows.md)、[P2P](p2p-cloud-archive.md) |
| 重复治理 | 全库扫描、预览审核、分批合并、永久旧ID别名和关联历史 | [合并规则](duplicate-movie-merge.md) |
| 主机维护 | 独立后台启动、迅雷会话续期、百度无控制台扫码、优雅重启/登录恢复 | [迅雷](xunlei-token-sync.md)、[重启](weekly-graceful-restart.md) |

11月25日周日重启已修复并实测完成：11月15/22任务被夸克2262遗留RUNNING阻塞，认证SQL检查点后单行CAS标UNKNOWN待远端对账，原请求/响应、次数及身份保持。控制器补锁前日志、限时锁等待、百度在途检查及Worker执行回执守护，126项维护测试、8项时间校验及管理员计划参数诊断通过。18:55启动维护，49项加密备份完整认证，19:03:48系统接受重启，主机19:04:21.5启动；19:09:20自然登录恢复完成，19:09:23 Worker恢复true，两个恢复任务均返回0。10个原容器同ID/镜像、4个本机AI服务、5个本机/公网入口及启动日志通过，无未完恢复；原周日计划启用，下一次11月29日09:30:30。

11月29日周日重启已执行；Windows 启动后 TCP 排除范围覆盖宿主后端端口 `8880`，首次登录恢复中断。后端同镜像/原卷改为回环 `18880`，AI、OpenClaw及百度扫码引用已同步。原计划任务手动补跑返回0，10个容器、4个本机AI、Worker=true、原三项宿主任务以及本机/公网入口均通过，Tunnel ready为200（启动时3/4、复核4/4连接）。恢复脚本已补分步记录、限时重试和依赖隔离；12月6日自然登录链路已执行，后续数据库崩溃见下条。[故障及回退](weekly-graceful-restart.md#2026-11-29-登录恢复故障)。

12月6日09:42登录恢复完成后，09:45:55 MySQL 8.0.28因Windows I/O 995及InnoDB断言退出，源站/公网影片查询超时；09:57原服务启动并完成数据库自身崩溃恢复，SQL、入口及Worker=true已核实。现役恢复流程增加10分钟连续复检，MySQL故障动作设为30/60秒两次重启；144项维护回归通过，10:24:56完成连续600秒稳定复检、任务返回0，结果见[维护回执](weekly-graceful-restart.md#2026-12-06-恢复后的数据库崩溃)。数据库触发I/O取消的原因仍待定位，下次自然重启为12月13日09:30:30。

11月28日22:57发布迅雷和百度备用账号：每盘三个加密栏位，主账号仍执行任务。六个状态接口、公网新页面资源、匿名拦截和百度扫码助手检查通过，真实录入及扫码待用户操作。

## 配置与安全

### 当前采集配置

| 来源/任务 | 保存的频率与额度 | 范围 |
| --- | --- | --- |
| TMDB | 24小时一轮，最多10次详情尝试 | UPDATES；每日电影/剧集趋势及即将上映，各所选榜前2页 |
| GYING | 24小时一轮，最多10次详情尝试 | UPDATES；时间顺序电影/剧集/动漫，各所选榜前2页 |
| TVmaze | 6小时一轮，最多10次详情尝试 | 剧集变更ID/上游版本；可配置1–720小时，代码默认24小时 |
| TMDB→GYING资源跟进 | 独立预算每24小时10次，单项最多3次，失败至少24小时后再试 | 新TMDB元数据严格匹配GYING，再交既有P2P归档；未上映延后 |
| 百度存量种子补全 | enabled=true，每10分钟1条 | 父17583；11月18日阻塞恢复，原deferred UNKNOWN保留 |
| 迅雷网盘工作流 | 六开关全部false | 11月13日暂停，保持关闭 |
| GYING视频转存发布 | 电影/剧集/动漫均启用，每1天、每来源5部 | 周榜与首页最近更新，同片去重，每类最多10部；仍使用原第二夸克账号（当前首位），1,364条旧追更保持停用 |

12月5日保存并回读三类每日计划；下次到期均为12月6日00:01:31（Asia/Shanghai），Worker每60秒按类顺次领取，实际开始可能略晚。旧首轮失败审计18604/18605/18606保留，本次未立即触发转存或发布；首页最近更新真实读取电影/剧集/动漫各12部，新的自然发布结果待观察。

Worker=true，每60秒检查到期；TMDB/GYING旧RANGE游标和CSCORE暂停图保留，当前使用UPDATES。榜单前2页和请求上限不代表全库已采完；仅集数/清晰度/资源变化仍需手动刷新。TVmaze只补剧集元数据，按精确跨库ID关联，不近似猜片；保留中文/人工字段及TVmaze、CC BY-SA 4.0署名。

- 私有.env、Cookie、JWT/API key、备份私钥和完整inspect只保存在受限外部位置。
- 安全最近记录仍为58 PASS/11 FAIL/1 UNKNOWN，G01–G11未关闭；专用DB/MinIO身份、IPv6、轮换、Access/origin JWT和异机恢复见[风险表](security/risk-register.md)。
- 三应用仍共用gying_app@%；11月10日获准追加全局只读SHOW_ROUTINE，可读取所有库的过程/函数定义，不能描述为仅本库权限。
- 应用非root、nginx/backend为loopback；Quark/MinIO绑定和共享网络等遗留风险保留。Access管理路径策略已启用，本人OTP、角色及origin JWT验收未闭环。

## 当前部署与恢复基线

12月8日网页模型测试已上线：`/admin/ai-models` 按用途、主站/备用站独立测试已保存配置，显示HTTP、耗时和安全结果；模型测试总预算30秒，专用网关45秒，其他API限时保持。配置版本18同步及加密原字节保持，本次不更新Agent、不重建索引或转存发布。

12月7日本轮升级backend/frontend及本机Agent：三盘目录、聊天和研究支持独立主站及最多三个备用站点，每个备用站点可配置独立模型名，留空沿用主站；新增明确项目客户端标识，密钥隔离、30秒冷却、有界切换和Chat Completions/Responses保持。随后按用户授权交换三用途主备，当前配置版本18已由Agent确认同步；保持各站独立密钥及原参数，向量不跨站切换。账号与每日视频计划保持，未重建索引。

| 服务 | 固定产物 | 最后记录的上线时间 |
| --- | --- | --- |
| backend | sha256:a6d378d219994e64cb467b2d662d48dd22fe8fe1ea14ccac7d1a1f40b2a5d60d | 2026-12-08 13:28:13；只读合成模型测试接口 |
| frontend | sha256:9d1ad258ad812511ea382406ca7b957700aefa464c9365cd794e8c6819b4dcbe | 2026-12-08 13:28:35；逐站测试与安全结果显示 |
| gying-source | sha256:3d799f289cabf478960ae376ba79d1ff4246b9c68265121edee78d8bad3d98f8 | 2026-12-07 23:25:38；依赖与连接复用/内存优化 |
| 本机Agent | JAR 0ecca4de61ed89ded83274a3d0749991b6229030b1368ac963c60b14e089d07b | 2026-12-07 19:36:02；成功响应error:null兼容修复 |
| social-publisher | sha256:355833bd5dc9546dc21ad2b4da8852988e756b512d7e7284dbc4c1af50a623ee | 2026-12-07 23:25:40；V8堆约束与HTTP连接复用 |
| 模型/索引 | 目录/影视/聊天主站均为chatflow、gpt-6.1-sol、Responses；星驰保留为备用并显式配置原模型名，本地BGE-M3索引11,272条 | 索引SHA f74cb9c6afd7c5b029305a3c0a141a3d1348eb5116285fb7de43bcdbc9b43eb4 |

| 回退对象 | 保留材料 |
| --- | --- |
| 12月8日网页模型测试 | 前后端旧镜像 `7befce7e…` / `a2f49e56…` 保留 `:rollback-model-test-20261208` 标签；`python E:/gying-tools/releases/model-request-test-20261208/delivery.py rollback` 同步恢复原nginx测试路由及Baidu host PIN，不恢复模型配置、SQL或索引 |
| 12月7日性能优化四服务 | 原四镜像均保留 `:rollback-20261207` 标签（backend `65f02482…`、frontend `70d8629b…`、gying-source `f24203be…`、social-publisher `8b6dd6e7…`）；须先回退12月8日版本，再执行 `python E:/gying-tools/releases/perf-opt-20261207/deploy.py rollback`（含同步恢复宿主机 Baidu `expectedBackendImage` PIN 与重载 nginx），不改配置/state/审计 |
| backend（历史模型路由阶段） | sha256:cd63a10afde950f13fa2322ca777c052c85e16fea5d0a5d9768ad7975714b116；需先退回 `65f02482…` 后再用 `E:/gying-tools/releases/model-route-names-20261207/client/deploy.py rollback` |
| frontend（历史模型路由阶段） | sha256:60f29fd52a7cb9c92eaa1ec615e82289db34a7ea8055904e2a7ec6c641a2bc34；退回 `70d8629b…` 后按父目录顺序回退 |
| 11月28日两应用覆盖 | 历史回退脚本 `E:/gying-tools/releases/drive-backup-accounts-20261128/release.py` 仍探测旧端口 `8880`，不可直接执行；如需进一步回退，须先核对现役端口 `18880` 和备用扫码票据兼容性 |
| gying-source（更早阶段） | 旧镜像76fe318b24b1…；覆盖及三age认证检查点见[百度恢复](evaluation/baidu-torrent-recovery-20261118/README.md) |
| Agent | 上一JAR 66a5a2f7…及历史包保留在`.local/runtime/backend`；按当前受管身份正常排空，恢复匹配不可变JAR再独立启动，不恢复旧state或索引；上一版包含客户端标识但仍误判error:null，回退后可能恢复该故障；沿用既有加密备份 |
| 日常/灾备 | 沿用[加密备份计划](security/backup-plan.md)；已记录的dry-run不等于完整自然备份或异机恢复 |

12月7日发布验收：Movie25项定向及compile/package、网页表单/ESLint/TS/生产构建通过；Agent238项verify及最终39项协议/同步回归通过。独立模型名发送、留空继承、密钥/排序隔离、客户端标识和旧路由兼容通过；管理入口、部署包编辑器、匿名拒绝、600存储、当时版本15确认和启动日志通过，发布阶段配置原字节、索引及其他服务保持。原星驰主站流式探针仍403；当时chatflow备用项目标识请求200，17×19正确且约2.95秒，默认Python标识403。同一8个合成夹具备用GPT8项严格匹配、复用旧本地4B基线5项，中位耗时4.69秒/2.89秒，备用两题约26–30秒；仅小样本，非完整生产或真人能力评估，原目录20秒预算保持。

12月7日响应解析修复验收：Agent兼容成功响应`error:null`，非null错误仍拒绝、脱敏且不自动切换。243项verify通过，仅Agent后端19:36上线；实际Vue入口算术、只读文件工具及简短历史追问均业务200/completed，版本18真实同步、模型配置原字节、600存储、索引hash、其他服务及启动日志保持。较长追问仍出现上游403（31–34秒），不能据简短用例宣称复杂追问稳定，原30秒单站预算未改。无真实转存或发布；配置回退须经管理员接口按最新版本恢复原主备，应用回退不恢复旧state或索引。[脱敏验收](E:/gying-tools/releases/responses-null-20261207/acceptance.json)。

12月7日全栈性能优化验收：后端全量1,557/1,557单测、爬虫单测及前端生产构建通过；四服务与nginx平滑更新后启动日志零ERROR，未授权管理接口保持401，宿主机Baidu `expectedBackendImage` PIN已原子同步。实测五服务总内存从990.2MiB降至557.4MiB（-43.7%，backend 712.8→393.1MiB、镜像1.18GB→408MB），`/api/movies/filters`由782–869ms降至9–14ms，搜索热查询由351–429ms降至12ms（新关键词28–80ms），`/media/`海报缓存命中25.7→4.8ms，`/`与列表gzip压缩率62%–77%；高负载长稳内存曲线待自然运行观测。

当前SQL、来源身份、别名、任务审计、上传文件及state/key在应用回退时保留；有新身份历史、百度未决意图或不兼容进度时禁止直接启动旧消费者。早期检查点和旧版本从[发布台账](history/releases.md)及[Git原文](history/README.md#git-history)追溯。

## 仍需处理

| 事项 | 下一步与边界 |
| --- | --- |
| 自然元数据轮次 | TVmaze真实6小时间隔、版本变化/积压，以及TMDB→GYING新资源上传仍待自然观测；11月19日22:37最后回读仍是18190，不能据预计时间补记次轮成功 |
| 百度 | 自动采集仅种子；临时搜索视频在清理开启时允许，成功后10分钟清理。22日QQ7/8仍CHALLENGE_REQUIRED需官方验证；来源格式误报已修。17584/17606/17622等deferred UNKNOWN保留 |
| 重复影片 | 11月11日66组、11月17日新增6组已成功；7组运行态/清理/身份阻塞及排除理由保留，候选不等于已确认重复 |
| 主机/依赖 | 11月13日入口已恢复；内存压力、Quark2262远端结果及APP_TRUSTED_PROXIES精确地址失配未解决，MinIO/backend本进程完整业务链仍有验收边界 |
| AI | 电影身份/核心主题与联网相关性仍缺证；11月4日7轮为部署前开发观测，模型满足3/部分1/缺证2/未满足1、真人0，第一阶段未完成；下一步见[质量诊断与实验设计](ai-evaluation.md#learning-evaluation) |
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
| 12月8日网页模型测试 | 40项后端定向、compile/package、2项网页回归、ESLint/TS/构建及17项隔离nginx检查通过；桌面/手机真实按钮：主站Responses结构化200/4.86秒，星驰403/0.98秒，本地BGE-M3 200/1024维/7.96秒；公网首页/API200、管理Access302及启动日志通过，版本18及配置原字节保持 | 星驰仍拒绝请求，不能充当有效备用；本次真实影视查询成功约36.47秒，但主站延迟波动，简单测试不证明复杂查询稳定；状态页模型列表探测曾offline后online，无真实转存/发布 |
| 11月23日隧道 | 官方SHA-256/签名及唯一进程通过；09:53–09:58共303秒，56次HA均4，主页/API/图片及匿名拒绝通过，新增请求/连接错误0 | context canceled表示请求取消，不能单独判掉线；有效备用线路待补 |
| 11月19日TVmaze | 接入156项/频率调整108项后端定向，前端11项、构建/隔离Linux/视口/本机公网入口通过；首18190为10尝试、9关联、1候选、0失败 | 90待后续预算；6小时自然轮次未复验 |
| 11月18日百度恢复 | source61项回归；17761两文件45,961B及官方内容/目录/账号核验通过，首自然18125四文件255,864B成功 | 后者未再次逐文件独立官方核验；父103处理/84成功/19跳过/2历史失败为当时快照 |
| 11月17日去重 | frontend37项回归及入口通过；单次6组、6来源/别名/18历史，23资源/12目标任务保持，12新旧详情通过 | 全库17,967→17,961、候选87→81仅当次观测，7阻塞未合并 |

各轮只保留最终结果和必要限制，详细失败、原始报告与回退位置见[发布台账](history/releases.md)；本次文档整理只检查编码、链接和事实一致性。
