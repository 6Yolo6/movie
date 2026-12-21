# 发布与恢复台账

日期均为原交付/观测时点；文档精简没有重部署或重验生产。[现役配置/镜像](../current-project-status.md) · [问题台账](issues.md) · [完整Git原文](README.md#git-history)

## 近期交付

| 日期 | 范围与最终结果 | 验证/恢复入口 |
| --- | --- | --- |
| 12月21日 Phase 4 覆盖索引提示、series 主键短路与 Research 无锁刷新 | 为 `MovieMetadataMapper`、`CatalogAiService`、`CatalogSearchIndexService`、`CatalogResearchService`、`CatalogSnapshotService` 的热点查询补充 MySQL 8.0 安全 `/*+ INDEX(...) */` 提示（缺失索引自动降级）；`CatalogSearchIndexService` 与 `CatalogSnapshotService` 增量构建 `series_name` O(1) 索引并在 `MovieController.series` 接入 30s 异步刷新缓存与 `<=500` 主键 `IN` 短路消除 18.5k 行全表扫描；`JsonStringListParser` 新增 `parseToArrayNode`，`CatalogResearchService.dataset()` 升级无锁快读与合并后台刷新（与 `CatalogAiService` 统一补齐 5 分钟 `MAX_STALE` 上界与 `refreshed<=0` 强制同步刷新护栏）；仅重部署 backend | 6 套 93 项核心 Java 单测全过（含 `JsonStringListParserTest.parseToArrayNodeMatchesJacksonReadTree` 与 `MovieControllerReadTest.seriesUsesIndexShortCircuitAndCachesRepeatedHits` 回归）；`gying-movie-backend-1` 11.41s 洁净启动、0 ERROR、0 `Out of sort memory`；线上 `series` 冷查 79.2ms→16.1–24.7ms（缺失名 17.8ms 零扫描返回 `[]`）、热命中 9.1–12.9ms，精选卡片 `tv`/`ac` 冷查 8.2/33.2ms、热命中 10.0–10.5ms，TTL 后首页 SWR 13.2ms，快照热态未缓存推荐 55.4ms（热命中 10.2ms、8 ID 一致）；本机与 nginx 入口 HTTP 200，`openclaw-openclaw-gateway-1` healthy，Baidu PIN 已同步；回退标签 `gying-movie-backend:rollback-perf-phase4-20261221`（`sha256:3b4ff03d...`），overlay `E:\gying-tools\releases\perf-phase4-20261221\backend-overlay.json` |
| 12月21日 Track B MySQL 热点覆盖索引上线 | 管理员会话在线执行 `backend/src/main/resources/db/migration_perf_hot_indexes.sql`（`ALGORITHM=INPLACE, LOCK=NONE`），新增 4 个覆盖索引：`resource_operation_log.idx_resource_op_user_view_cover`、`resource_link.idx_resource_link_active_movie_cover`、`movie_metadata.idx_movie_status_deleted_updated`、`movie_metadata.idx_movie_home_scored_cover`；无应用代码或镜像变更 | 前置加密备份 `G:\gying-backups\20261221T043032.752688Z\mysql.sql.age`（134,361,725B，SHA-256 `eecc55387493e9ae...`，`status: complete`）；`information_schema.STATISTICS` 核验 4 索引齐备；实测 `EXPLAIN ANALYZE`：`resource_operation_log` 205.6ms→0.062ms（>3,300×），`resource_latest` 子查询 140.3ms→31.98ms（4.4×），`featured_mv_page1` 382.3ms→183.9ms（2.1×），`selectHomeCards` 842.2ms→514.9ms（1.64×）；线上冷请求 `/api/movies/home` 636.7ms→519.8ms、精选卡片 mv/tv/ac 冷查 252.6/146.1/105.5ms，nginx 入口 HTTP 200、backend 0 ERROR；回滚 SQL 见迁移脚本注释 |
| 12月21日 Phase 3B 无阻塞后台刷新与快照解析优化 | 新增 `JsonStringListParser`（简单 JSON 字符串数组免 Jackson 快速解析与低基数词表复用）及 `BackgroundRefreshExecutor`（空闲自动归零 2 线程共享刷新池）；`BoundedTtlCache` 新增 `getOrComputeAsyncRefresh` 并接入 `MovieHomeService`、`MovieController.listCache`；`CatalogAiService` 与 `CatalogSearchIndexService` 改为无锁快读与 TTL 过期后台异步刷新（保留 `invalidate()` 同步一致性）；`MonitoringService.search()` 异步聚合热词 Redis 计数消除搜索线程 2 次同步 Redis 往返；仅重部署 backend | 15 套 146 项 Java 单测全过（新增 `JsonStringListParserTest`、`BoundedTtlCacheTest` 异步刷新与 `MonitoringServiceHotKeywordsTest` 异步聚合回归）；10.48s 洁净启动、0 ERROR、61 线程；30s TTL 过期后 `home` 43.1ms、`list(featured/card)` 14.2ms、`search` 12.9ms、`filters` 11.1ms，60s 过期后未缓存推荐 135.4ms→40.4ms（冷加载 ~3000ms→2306ms 且 8 ID 一致）；本机与 nginx 入口 HTTP 200、`openclaw` healthy、Baidu PIN 已同步；回退标签 `gying-movie-backend:rollback-perf-phase3b-20261221`（`sha256:13491b75...`）；Track B MySQL 索引 DDL 仍待本机管理员会话备份后执行 |
| 12月21日 QQ库内资源优先、多季合集核验与失效源识别修复 | 修复 `QqBotServiceImpl.prioritizeResourceChoices` 使有效库内资源（含 `USER` 等非 GYING 来源）优先于外部新发现候选进入首页；扩展 `SeasonSearchUtils` 识别“N季全”并完善 `QuarkAutoSaveClient.verifySeriesCollection` 支持常见蓝光/音轨/容量标签、纯系列首播年容器向第 1 季继承年份及同系列衍生电影分支；将夸克原分享目录读取“文件不存在/目录不存在”归类为 `SOURCE_EXPIRED` 避免回退失效原链；仅部署 backend | 6 套 468 项 Java 定向测试全过（新增真实“绝命毒师”多季+衍生电影树、库内非 GYING 排序优先与 `文件不存在` 跳过回归）；`gying-movie-backend-1` 16.3s 洁净启动、0 ERROR，本机影片接口 HTTP 200，`openclaw-openclaw-gateway-1` healthy，Baidu PIN 已同步；回退标签 `gying-movie-backend:rollback-qq-library-collection-20261221`（`sha256:4c6c993b...`） |
| 12月21日 Phase 3A 热路径优化 + 3B 索引迁移脚本 | A 线：扩展 `FilmSets` 预计算避免每次推荐重复分配排序数组与对数计算，`CatalogAiService.related()` 改为快照内 O(1) `filmById` 与 60s 单飞缓存，移除 `MovieHomeService.home()` 粗粒度 `synchronized`，仅重部署 backend；B 线：完成线上 `EXPLAIN ANALYZE` 审计并交付幂等在线覆盖索引脚本 `backend/src/main/resources/db/migration_perf_hot_indexes.sql`（含 4 索引与回滚语句，待 DBA 管理员会话与备份后执行） | 5 套 34 项 Java 单测全过（含 `CatalogAiServiceTest` 缓存与 404 回退验证）；线上相关推荐命中 55–67ms→11.9–18.1ms（累计较基线 ~22×）且 8 ID 顺序一致，`home` 热命中 15.9ms；16.8s 洁净启动、0 ERROR、59 线程、4 入口 HTTP 200、Baidu PIN 已同步；4 个目标索引名/字段已在线上 `information_schema` 核验零冲突；回退标签 `gying-movie-backend:rollback-perf-phase3a-20261221`（`sha256:0d529bcc...`） |
| 12月21日 Phase 2 推荐/HTTP客户端/缓存单飞优化 | 推荐引擎改用确定性有序特征向量、零分配排序集合与增量 MMR，新增单种子同分类快路径并缓存分类桶；新增 `SharedHttpClients` 与懒加载 Spring `ClientHttpRequestFactoryBuilder` 共享池并接入 6 处直建客户端；`BoundedTtlCache.getOrCompute` 增加按 key 单飞与失效代际防护并接入 `MovieController.listCache`；仅重部署 backend | 15 套 315 项 Java 单测全过（含 `CatalogRecommendationEngineTest` 等价性、`BoundedTtlCacheTest` 单飞、`SharedHttpClientsTest`）；线上 `recommendations?limit=8` 热响应 287–402ms→55–67ms（~5.7×）且 8 个片单 ID 顺序完全一致；`HttpClient-*-SelectorManager` 20→5、总线程 72→59；13.4s 洁净启动、0 ERROR、4 入口 HTTP 200、Baidu PIN 已同步；回退标签 `gying-movie-backend:rollback-perf-phase2-20261221`（`sha256:3fb43a1d...`） |
| 12月21日 Phase 0–1 性能与稳定性优化 | 修复 ResourceHubWorker 全行排序 `Out of sort memory` 并隔离自动同步异常；QQ 搜索候选扩展与多盘资源发现并行化（保留单盘独立查询与多关键词 GYING 去重）、可用原链前置短路与空保存目录离线复核、补充 4 项耗时埋点；百度/光鸭/夸克去除冗余往返并改渐进退避；失败归档增内存 ID 去重、按日批量 fsync 与统计缓存，启动延迟 60s；后端改并发周期 GC（300s），同步宿主 `.wslconfig` 与 OpenClaw 768m 上限，仅部署 backend | 22 套 756 项 Java 定向测试全过（新增 4 项）；`gying-movie-backend-1` 12.3s 洁净启动、0 ERROR、0 `Out of sort memory`，失败复盘 12,529 条 OK；本机与 nginx 5 入口（片库/首页/QQ health）均 HTTP 200，Baidu PIN 已同步，其余 9 容器未动；回退标签 `gying-movie-backend:rollback-perf-phase0-1-20261220`（`sha256:7209bab3...`）；未触碰既有无关失败测试 `QqQuarkAccountCleanupTest` |
| 12月20日 夸克合集放行与目录识别增强 | 多季剧集合集（内含合集目录或并列多季）与含目标续作/年份的同系列电影合集统一整份递归转存不再拦截；完善符号替字、拆字、排序前缀、`/`多英文别名、日漫字幕组假名音译、非拉丁原名季AI、次年发行名/外文译名电影AI及综艺加码与花絮校验；GYING 数据源页按成功/警告/失败区分结果并展示异常明细。更新 backend/frontend | Java 1018项定向通过（含全部Quark 553项、真实目录回归14项、GYING 187项、QQ Bot 237项）、前端生产构建与TS通过、nginx 影片/GYING后台/词条HTTP 200、backend 0 ERROR、Gateway healthy、Baidu PIN 已同步；回退 `gying-movie-backend:rollback-quark-collection-20261220` / `gying-movie-frontend:rollback-quark-collection-20261220` 保留，未主动触发真实转存或发群。 |
| 12月20日 失败记录统计与归档 | 后端持久化失败事件、15分钟有界补录、分类聚合、历史原因保留和当前状态查询上线；后台增加失败原因/网盘/记录类型/日期筛选、完整分页与只读管理导航。只读补录不调用网盘、AI、重试、清理或发布；首轮真实统计12477条、6类来源OK。 | Java 360项（13套，0 skip）、Node模型22项、真实中英×明暗×390/1280 8组、分页/搜索/刷新失败/部分采集11组、backend/frontend/nginx/公网影片入口/QQ health/启动ERROR0通过；回退 gying-movie-backend:rollback-transfer-failure-stats-20261220-r2 保留。Resource Hub既有sort-memory WARN单独记录，未改业务流程。 |
| 12月19日 QQ自有分享与光鸭完整流程 | 修复片库快返/候选页/库存选择绕过自有临时分享，按可证明来源进入QQ专用任务；成功且真实排程才附一分钟提示，异常仍原链。光鸭整目录转存/自有分享/精确回收及取消接通，修正回收dirType误判并恢复旧任务，只更新backend | 6套330项Java（复用未变检查）、真实QQ首次自有分享＋固定60秒清理、旧任务CLEANED、两影片候选与真实入口/QQ READY/启动ERROR0/PIN通过，Gateway同ID，未发群/网站。[工作流](../cloud-drive-workflows.md#qq-群和网站资源搜索) · [兼容回退](../current-project-status.md#当前部署与恢复基线) |
| 12月19日 光鸭来源与系列影片候选 | PanSou识别光鸭官方HTTPS分享，QQ光鸭偏好与单条原链交付，不创建该盘转存/分享/清理任务；系列短名先相关过滤再来源配额，备用不足补GYING，恰好同名电影仍列相关分季。夸克/百度一分钟与账号/意图保持，仅backend | 6套265项定向Java、指环王三季/光鸭原链选择/77条候选全页（GYING 62）/真实入口/QQ READY/启动ERROR0/PIN通过，Gateway同ID；光鸭账号完整操作另行实测，不代表后台自动化。[工作流](../cloud-drive-workflows.md#光鸭来源与系列影片候选) · [回退](../current-project-status.md#当前部署与恢复基线) |
| 12月18日 QQ完整召回与一分钟临时分享 | GYING按盘召回、跨页总上限300候选，优先且保备用；普通QQ国内/国外恢复第一夸克/百度自有临时分享，新任务固定1分钟、实际排程才提醒，旧deadline不重计；处理未完成回真实原链，明确错片/失效/敏感过滤保留。后台永久国内禁令、18条追更暂停和第二账号禁用保持，仅backend | 12套567项Java、真实入口/QQ召回与回复/QQ READY/启动ERROR0/PIN通过，Gateway同ID持续运行；夸克/百度10秒到期清理检查，UNKNOWN/删除意图不重放。1分钟不保证规避风控，真实转存/清理待自然验证。[工作流](../cloud-drive-workflows.md#qq-群和网站资源搜索) · [回退](../current-project-status.md#当前部署与恢复基线) |
| 12月18日 国产夸克限制与QQ资源分流 | 国产含港澳台/合拍及未知产地禁止夸克；QQ国内/未知和显式原始夸克链接回原链，国外沿首账号处理、失败回原链且禁第二账号替补，GYING加权，群内只展示资源结果。各盘开关/百度种子补全保持；18条国内/未知追更暂停，仅更新backend | 13套626项Java、真实入口/原链搜索与选择/QQ READY/启动ERROR0/PIN通过；第二账号内容已清，Cookie数组和历史意图保留。[规则](../cloud-drive-workflows.md#国产资源与夸克整改规则) · [回退](../current-project-status.md#当前部署与恢复基线) |
| 12月18日 后-H-Y-期混写目录识别 | `tmdb_tv_338938`《后会友期》的逐字中英首字母混写、画质/界面尾注和节目日期版本误拒已修，该实际来源双工作流目录回放完整保留147个节目视频；其它来源不借同名声明绕过身份/空目录检查。仅更新backend | 29套975项Java、该影片三个真实入口、QQ健康/启动ERROR0/PIN通过。[复盘补充](transfer-failures-20261217.md) · [回退](../current-project-status.md#当前部署与恢复基线)；未主动转存、分享或发群 |
| 12月18日 网盘目录识别与失败复盘 | `6XRwx`、`gying_tv_P4W2`、`tmdb_tv_310818`的发行名、续作S02、拼音/纯数字集号误拒已修，已核实多画质和同系列合集完整保留；未指定季数剧集按TV分流，失败按网盘/阶段/原因归档。仅更新backend | 27套926项Java、9项分类测试、14来源双工作流各250视频及错片/正常首季反例通过；三影片9入口HTTP200、QQ健康/启动ERROR0/PIN通过。[复盘与证据](transfer-failures-20261217.md) · [上一镜像及回退](../current-project-status.md#当前部署与恢复基线)；未主动转存、分享、发群或重放历史 |
| 12月16日 入库与 QQ 等待 | [相邻两日各 45 次自然入库](../service-activity.md#12月15日海报图源)均值 31.76 → 2.83 秒，25 张新图已逐张核对数据库、MinIO 和站点哈希 | [15 组隔离对照](../performance-execution.md#qq-wait-20261216)发现省略复查会改变清理调度或配图恢复，保留原后端。对照未触发真实转存或发布 |
| 12月15日 海报图源 | 旧域名 34 组下载全部失败。仅更新 gying-source 图源，精确镜像 81 项回归和 9 项隔离 HTTPS 测试通过 | 后端到 source 健康、启动日志、本机和公网筛选与海报均通过。下载原图哈希一致，写入用替身，真实入库与 QQ 耗时待观察。[窗口与验证](../service-activity.md#12月15日海报图源) · [回退](../current-project-status.md#当前部署与恢复基线) |
| 12月13日 QQ 首轮候选召回 | 本地副标题快捷命中会提前收窄候选，无本地匹配时也可能只展示总剧名；现裸系列短名在通用候选中补查完整剧名的 GYING 分季，保留原电影候选及显式季号/数字选择 | QQ 定向 130 项、全后端 2,286 项（191 环境跳过）通过；受认证本机 `search-reply` 首轮返回《力量之戒》三季、三部曲及相关候选。backend `sha256:48a098971ed40e174694cbc88892123e2ceecbc1a405bb1961b09417546045a4`；仅更新 backend，未发群消息或触发转存。[回退材料](../current-project-status.md#当前部署与恢复基线) |
| 12月13日 QQ年番与电影目录 | 76pD按绝对集号与同系列视频识别并保原86视频合集；1563608支持加密/谐音目录及电影画质版本，DTS5.1季数误判和旧错误类型缓存复核已修 | 593项、两次现役名称AI、五来源范围及线上JAR/六影片入口/QQ health/启动日志通过；仅backend上线，[一步回退](../current-project-status.md#当前部署与恢复基线)。群内真实新转存待自然验证 |
| 12月13日 机器人登录恢复 | Windows排除3978致OpenClaw未启动，同镜像/原登录与插件改回环23978，QQ READY；原恢复连续600秒稳定、任务返回0，恢复脚本62项、端口工具53项和入口锁5项通过 | [故障、日志和回退](../weekly-graceful-restart.md#2026-12-13-openclaw-登录恢复)；原退出容器与认证备份保留，下次12月20日09:30:30仍需手动登录 |
| 12月13日 M1空引擎语义取证 | 已有官方Linux CLI与四个运行时二进制闭包核验；独立空dockerd私有API、六namespace源码断言、6GiB上限文件/ext4、0.5CPU/384MiB/swap0及清理实际完成，峰值87.93MiB/无OOM、四生产身份保持 | 原重复pid键导致自动scope/预检false，保留原回执，另行语义审查接纳运行/隔离/清理证据；before namespace未留原值，字段修正未再执行。36文件55,878B原字节归档核验；regular排除查询仍被qz/1254阻断，无镜像导入、应用恢复、业务删除或部署。[证据与边界](../performance-execution.md#近期可执行工作单) |
| 12月13日 M1真实层字节门禁 | 最大旧OpenClaw的34序位/29独有blob全部压缩digest、gzip完整性与diffID通过；流式下载1.137GB/解压3.121GB，Windows/Linux各18项新工具回归、0.5CPU/128MiB/swap0与两设施清理通过。Agent OS PID/创建时点相符，命令行/加载JAR仍缺证 | 不落根文件系统、未导入镜像或更改生产；层字节可取不是独立/可运行恢复或未来可取承诺。regular引用、恢复与具体删除授权仍缺，无业务删除/部署/外发；[恢复分层与剩余门禁](../performance-execution.md#近期可执行工作单) |
| 12月13日 常驻等待/M1恢复取证 | 两版仅改source等待策略，77/80及77/86无跳过回归、48,000成功HTTP摘要/退出一致；401案例CPU1.21070/1.13716失败，停止空闲矩阵和上线，10设施清理。06:35账户ENV/原维护计划与脚本SHA核对通过，未来恢复未验 | M1刷新241镜像/211保护/30待审，旧208保护继承、候选集及2 JAR保持；最大旧镜像远端索引/平台config与本地层树一致、层HEAD可用，非实际恢复。113/12文件紧凑证据独立复核；生产不变，无删除/部署/重跑或外发。[等待裁决](../service-activity.md#12月13日常驻事件等待筛选)、[清单及剩余门禁](../performance-execution.md#近期可执行工作单) |
| 12月13日 M4静默窗口/解码裁决 | source3,531摘要/58.92小时保守静默95.32%、最长11.45小时；原始白名单压缩留存、流式硬上限/严格schema/逐步时钟差与53项工具回归通过。完整冷导入约40.96MB，不能叠加或当生产释放；首页5→3解码候选77/85回归及全部摘要一致 | 小页第三对CPU比1.19546失败，业务补丁已撤回，不扣成本/同版重跑/部署。93文件原证据与10文件322,439B最终归档独立复核、10设施清理、生产保持；静默非停机授权，账号/暖会话/原预算/恢复及跨代仍缺，下一自然维护前后摘要。[窗口与方法](../service-activity.md#12月13日保守空闲窗口与成本裁决) |
| 12月13日 单编译器整树/资源裁决 | 干净HEAD487源/POM原样/单17.0.20构建，原样2,145项（1,994通过/151跳过）通过。当前API memo整树两臂各2,147项（1,996通过/151跳过）、168类XML与156完整响应一致，基线501类复现、JAR仅Research四类变化；原57与mapper/显式到期契约分别保留 | CPU+6.19%、峰值-10.3%，停止本形态资源准入及完整HTTP，不抵消/扣除/同版重跑。685/866份原证据独立复核、4设施清理、生产保持，无部署/外发；普通薄JAR包装/现役兼容、新SHA性能/SQL与峰值恢复仍缺。[整树与下一边界](../performance-class-loading.md#12月13日唯一编译链与整树候选) |
| 12月13日 指纹复用/非调试契约 | 前驱热文档/dense重复SHA已定位；新d2e97278…/7dc9a491…恢复快照内复用，两分支/全量文档/刷新并发、三对原筛选、真实SQL各30项与兼容全套各2,096项（1,962通过/134跳过）、156完整响应通过。四安全类非调试契约一致、旧Posting静态引用仅自身 | 完整缓存活对象约-35.7%，非生产RSS；构建CPU+4.96%、峰值-17.0%，旧警告不关闭。1,105份原证据/探针失败及纠正/曲线独立复核，生产保持、无部署/外发；唯一可维护整树构建、完整HTTP/任务峰值/恢复和总资源仍缺。[契约与下一门禁](../performance-class-loading.md#12月13日指纹复用与非调试契约) |
| 12月13日 按需索引字段/源码归属 | 新原型两分支契约/全量文档/原三对筛选及真实SQL各30项通过；48a554b9…仅变Research四类，兼容全套各2,096项（1,962通过/134跳过）与156完整响应一致。280家族源码完整编译、旧编译器精确复现480/485类，20隔离设施清理 | 构建CPU约+5.64%、峰值约-18.2%，不扣成本或当生产RSS；四个安全类/旧Posting、统一构建及完整资源/恢复仍缺证，未启动候选完整HTTP/部署。987/955份约6.03/4.89MiB证据独立复核，原失败保留、生产不变。[字段与成本](../performance-class-loading.md#12月13日按需索引字段与构建成本)、[源码与下一门禁](../performance-class-loading.md#12月13日生产源码与编译归属) |
| 12月13日 Research现役验证/字段归因 | 当前772d80a2…下两分支契约/全量文档/三对原门槛筛选与真实MySQL各30项通过；测试JAR仅变四类。兼容全套各2,096项（1,962通过/134跳过/0失败错误）、161类XML/逐testcase与156完整响应一致；38项工具边界通过，18夹具清理 | 每秒曲线总峰值约+1.53%、总CPU比0.9652，旧+16.4%不扣除；非整个HEAD/完整HTTP/任务峰值或生产资源准入。18,324份文本/指纹精确恢复且值全不同，约17.9MiB只是载荷估算；下一按页文本/查询DTO机制未实施。1,004份约6.10MiB压缩必要证据独立复核，生产未变、无部署/外发。[来源与下一门禁](../performance-class-loading.md#12月13日现役验证与字段归因) |
| 12月12日 Research现役源码复现 | 772d80a2…的27片库类与旧基线逐字节一致，复用与现役96依赖逐SHA一致的缓存；有界Javac重编译冻结Research源，四类与原调试/参数元数据精确复现。9文件约1.74MiB独立核验，生产身份保持 | 首份发布目录依赖不完整未采用；不复制缓存或打包/部署，不启动SQL/HTTP/性能容器，不移用旧门禁。整树源产物差异、当前构建测试峰值及正式性能/SQL/任务恢复仍缺，原型不准生产。[范围与回执](../performance-class-loading.md#sql与http后续验证) |
| 12月12日 Research分层/兼容回归 | 原样57项及明确七处SQL/JDBC变体各59项通过；0bb8fbd2…/53207ac3…兼容全套各2,057项（1,923通过/134环境跳过/0失败错误），161类XML/逐testcase和156完整响应一致。892份原字节约16.65MiB压缩2.53MiB独立冻结复核，夹具清理 | 首份4个共同失败、两次基线编译失败及7个未部署套件保留，非整个HEAD/真实SQL准入；构建测试峰值约+16.4%，不能从成本账扣除。生产另换772d80a2…，旧回归不移用于新版本；先绑定新产物与可维护源码，性能/任务峰值/恢复仍缺，无部署/外发或收益申报。[证据与下一门禁](../performance-class-loading.md#sql与http后续验证) |
| 12月12日 QQ同名作品与电影来源 | E4YG为2007电影却命中2009八季剧集；2009《结婚大作战》广告的实际视频为2015影片。现先确认同名类型/年份，关联重复来源的历史失败并有限复核，确证错误直接中文说明、移除候选并继续找替代资源；电影不强加首季目录 | 17套件510项现役兼容回归、部署代码两拒/八季171视频原范围/2015纯内存正例、本机及公网六影片入口与QQ健康/启动日志通过；22:54:53仅backend上线。[回退原55层链及host PIN](../current-project-status.md#当前部署与恢复基线)，保留cff068…；目录树复用，真实群内新转存待自然验证 |
| 12月12日 Research SQL/HTTP边界 | 冻结JAR917e4d37…下真实MySQL两臂各30项摘要一致、加载来源/SHA及3容器清理通过；真实Spring冒烟11类各10次契约/恢复一致。正式矩阵因另一业务换至0bb8fbd2…中止，非性能裁决，18项设施清理；现役tests-only原57项两臂各53通过/4共同失败，0跳过 | 51项工具边界通过，默认计划只读。三处stub替换、输入/断言及原失败保留，25份约1.02MiB冻结证据复核；显式null/指纹/缓存后修改原docs边界已定位，完整回归未通过，先补保真契约，不改断言或启动新完整HTTP。现役绑定/峰值未验，不重跑已过SQL，不部署/外发或申报收益。[证据与下一门禁](../performance-class-loading.md#sql与http后续验证) |
| 12月12日 QQ节目类型与日期期数 | 默认S1真人秀沿用剧集目录检查，日期/期数文件误拒且回复裸英文；现电影、未分季节目、明确季数分别校验，支持上下期/先导/加更与画质编码，节目不强加第1季名称或目录 | 15套件466项现役兼容回归、部署代码复核后会友期三源及第四季一源接受/课程PDF与异节目拒绝，本机/公网与启动检查通过；仅backend，[回退原54层链](../current-project-status.md#当前部署与恢复基线)。原六目录证据复用，未真实转存或发QQ，群内新请求待自然验证 |
| 12月12日 Research紧凑契约/筛选 | 修复原型非数组JSON缺失态与现役共享API，两分支五类数组/15类查询/分页修改隔离/刷新/旧代释放及全量文档摘要一致，8项工具回归通过。新基线三对活对象少约14%、CPU比0.9461/1.0178/0.8870，分配增幅均≤5%，离线筛选通过 | 完整预热单对少约20.7MiB但热工作组墙钟增约11.5%；生产收益未证，只准SQL/回归/HTTP与峰值恢复验证。12个最终夹具清理、生产身份/JAR保持，候选仍在忽略目录与外部冻结证据，无部署/SQL写入/外发。[门槛与原回执](../performance-class-loading.md) |
| 12月12日 tokenizer新基线裁决 | HTTP预检期间另一交付更换backend JAR，旧候选被身份闸门拒绝；重验新基线三对摘要一致，但CPU比1.0620/1.1984/1.0283，前两对超5%，分配中位少约19.9%仍不足抵消，活对象基本不变 | 当前候选不准入，不进入HTTP/部署或同条件重跑。产物工具只准单个类变化、旧Posting原字节保留，7项产物边界及加载/HTTP协议合计40项回归、六容器清理通过；本轮无SQL/模型/外发或生产切换。下一Research紧凑契约；[最终证据](../performance-class-loading.md) |
| 12月12日 QQ首季候选与失败说明 | 母系列别名将2025续作混入2022首季候选，原年份保护正确；现重新校验缓存，对夸克全N部/部区间/裸两季验证目标季真实视频后整份转存，明确冲突直接中文说明且不依赖AI | 14套件409项现役兼容回归、线上代码三条实际候选拒绝/完整三部正例及本机/公网/启动日志通过；仅更新backend并保留前镜像，[一步回退](../current-project-status.md#当前部署与恢复基线)。群内真实新转存待自然验证，未重放旧任务或主动发QQ |
| 12月12日 B0类加载/分词筛选 | 新增实际类来源/SHA闸门，撤回旧紧凑Research错误挂载结论；正确加载后全量摘要一致、预热单对少约20.5MiB。tokenizer4,194项Unicode/全量文档与查询摘要、25项现役兼容Java回归及compile通过，三对初始化分配少约20.3% | CPU第三对接近5%上限、活对象基本不变；两候选未发布，正式HTTP/资源/恢复与入口未验。生产身份/JAR保持，专属夹具清理；仅工具/测试/文档交付，无业务部署或模型/SQL/外发。[协议、纠正与证据](../performance-class-loading.md) |
| 12月12日 S2重复工作筛选 | 部署包实际类的合成查询证明snapshot复用/mtime失效、模型前后guard、每任务0/1语义调用；构建5文本分批3请求、未变0、单变1，模型变化重算。11项已有构建测试通过，11,272索引文本指纹/完整文件SHA保持 | 配置27同步/向量仍本地；受管日志旧前缀SHA保持且embedding仍10次，非完整任务覆盖。10文件59,553B与独立数字/SHA通过，首次日志守卫失败保留。无真实推理/生产写入/部署，结束重复工作假设，保留原缓存/卸载；下一B0对象归因，M4自然观测。[证据与限制](../performance-execution.md#s2bge-m3-运行时实验) |
| 12月12日 M4周期/调用者复核 | source11:33同代40.36小时/303请求、忙时2.86%，比00:02新增95请求/1,892.21秒；三回执去重与SHA通过。12:03六个指定调用类/六publisher模块、97归档与框架默认已核；社会发布client没有显式HTTP超时配置 | 1MiB/180秒内530,644字节证据，前后身份及独立字节/数字核对通过；非七日、端到端或净收益，保留常驻/UNKNOWN/原超时。无部署、SQL、账号文件、业务HTTP或外发；下一S2先证重复工作，不改模型/索引/保活。[范围](../service-activity.md#12月12日调用者归属与预算)、[下一单元](../performance-execution.md#近期可执行工作单) |
| 12月12日 M4离线历史合并 | 35项工具/既有报告回归（含合成重启混合回执）通过；两份冻结累计回执去重为208请求而非414，原字节SHA与独立数字复核通过，最终代码逐字节复现报告。仅同代，跨代/七日自然样本仍缺，尾段与墙钟差异保持未知 | 固定32份/4MiB及窗口/单文件上限，路径/重解析点/损坏与计数冲突拒绝；新建输出，不读原日志或改线上服务/任务，无部署或外发。停止使用即可回原报告；[预算、复现与证据](../service-activity.md#离线历史合并) |
| 12月12日 M3/M4只读裁决 | task状态分组19,050行、估算18,998；三条代表SELECT根节点0.438/4.824/1.727ms，现有索引、无当前可领取项，digest权限1142。source同代28.84小时/208请求；publisher七日18条DB POSTED、自动目标启用、4条UNKNOWN保持。01:01核维护计划仅留同代62.31小时，后续改做跨代去重/缺口检验，不延后维护 | 未证持续SQL热点，不加列/索引；未证按需净收益，保留两服务。计划计时非CPU/P95、DB状态非独立远端核验，部分跨代窗口非完整七日；无DDL/状态/权限/生产部署、任务改动或外发。[SQL口径](../performance-execution.md#m312月12日任务查询测量)、[生命周期](../service-activity.md#12月12日-m4自然使用复核) |
| 12月11日 S1候选/恢复预检 | 官方8.0已EoL，8.4.13只列兼容候选、源无旧pending断言，ZIP仅HEAD；现役Win11专业版23H2过支持期、原认证选项在8.4移除，账号分布1142未知。12月6日49份历史认证回执匹配，本次SQL密文SHA/解密到空设备通过 | 全量限额核验无完整资源/退出放行回执、后续启动报错，停止；完整恢复/当前一致检查点/新写入回退未验。15份公开材料指纹及进程/配置/原策略独立核对通过，无下载程序包/升级/权限/防护改变，`readyForEngineUpgrade=false`；[下一门禁](../mysql-io-995.md#候选与恢复预检)，主线回M4 |
| 12月11日 S1引擎故障路径 | 原日志995/3776断言及AIO堆栈、PID8008/Windows异常与官方8.0.28同步重试缺陷对应；官方Bug30567295/33840645在8.0.29提供修复。12项Linux无跳过、Windows12项（1链接权限跳过）、真实事件/日志prefix/二进制/源指纹和独立复核通过 | 最初取消源仍未知，Security不可读/TaskScheduler当前禁用，不归因杀毒/磁盘；现役进程和原30/60秒恢复策略保持。无引擎升级、生产重启/故障注入或防护修改；修复落地版本非安装推荐，候选需独立异常/业务/资源/恢复门禁。[证据与复现](../mysql-io-995.md) |
| 12月11日 M1安全盘点刷新 | 排除数据/日志/账号/个人材料与链接，继承旧镜像ID及JAR摘要/路径保护，引用单遍/JAR流式读取；13项Linux无跳过、Windows13项（1链接权限跳过）及实际rg剪枝通过。20:58盘点238镜像/208保护/30待审，旧197保护不降级，2份70.88MB JAR候选不变 | 首次快照因运行态变动未作为执行基线，最终快照/源/容器/旧保护独立复核通过，原验证/恢复卷保持。引擎独有层账面9.34GB、净物理回收未知，regular缺snapshot1254；无删除/生产部署/压缩，具体授权及缓存/恢复/受管身份仍需门禁。[复现](../storage-inventory.md)、[只读报告与证据](../performance-capability-inventory.md#m1-保护与清理边界) |
| 12月11日 季目录与资源监控 | 修正 `S 4K` 误作第4季，剧集流程接入目录 AI，单季范围与季合集整份转存校验保持。<br>后台新增总数与四类状态的全量统计、完整分页；按真实 GYING 影片键复用单条/所选修复发布，异步轮询与刷新 | 后端201项、前端10+12项、TS/目标lint/构建通过；11678第1季6集、28,487条及默认20条末页1425/7条、ADMIN/no-store、真实入口与启动日志通过。<br>仅更新backend/frontend，保留原兼容镜像及[一步回退](../current-project-status.md#当前部署与恢复基线)；修复交互用模拟任务验收；目录 AI 单次主接口探测返回 HTTP 503、无季识别输出，未主动执行真实转存或发布 |
| 12月11日 M2全量止损/24小时观测 | 128原图/138文件/300目录的完整校验及S3重开通过；新合并全量19,687文件/40,425目录创建590.156秒、全部复制837.798秒，最终审计在原1,800秒门限失败，最后持久化12,640文件/26,554目录。随后清单与完整副本回执绑定守卫及最终47项Linux无跳过回归通过；source首次累计24小时206请求/忙时2.62% | 19:06独立复核临时设施清理、生产四身份/运行态、试验源hash及固定资源配额保持；完整S3重开/检查点回放未执行，无生产部署/迁移/原数据删除。当前形态结束，不重复同实现全量或扫描矩阵；[最终证据](../performance-capability-inventory.md#全量合并实现的最终裁决)、[后续工作单](../performance-execution.md#近期可执行工作单) |
| 12月11日 M2工具/M4契约 | 全量anchored创建/复制/时间恢复完成，最终审计超原30分钟预算，失败保留；新逐项完整校验合并目录恢复，现役Linux38项无跳过与868目录/6检查点核验通过，128MiB/swap0、设施独立清理及四服务保持。source同代22.43小时忙时2.29%，publisher六模块精确绑定Git，浏览器本已按需 | 9P合并7.388秒对旧分离样本14.442秒仅有界工具观察，不能证明全量时限/迁移/生产收益；完整文件重读、重开/回放与服务自然周期仍缺证。无应用部署、SQL/存储切换、删除原数据或真实外部发布；[证据与复现](../performance-capability-inventory.md#迁移工具的目录成本归因)、[后续门禁](../performance-execution.md#近期可执行工作单) |
| 12月11日 M2共同种子预检 | 18,359原图内容/表示核验和19,675文件/40,413目录种子冻结通过，实际1.47GB，6个scanner检查点约30KB；确认9P物理时间整秒，在自有共同fixture归一而不改原始内容。空间上界在2GiB内，但转移30分钟超时，同输入/重开/回放未过 | 11项协议回归10通过/1Windows跳过，最终自有fixture清理与生产保持通过；v1两个空宿主目录因策略拒绝保留，不换方式删除。无性能倍数或迁移；下一步只做迁移工具有界归因，[证据与复现](../performance-capability-inventory.md#共同种子与检查点预检) |
| 12月11日 source生命周期筛选 | 现役代码/镜像三进程loopback业务、双并发认证单飞与受控SIGTERM排空通过；冷请求约4.05秒、紧接暖请求约1秒，运行时账号重启后回到ENV，直接停止+ENV恢复不准入。实际backend客户端/账号控制器字节码与当前编译一致 | 九项协议回归/冻结来源/独立清理通过，source/backend/publisher保持，无生产部署或真实登录/发布。source继续常驻；写入/UNKNOWN、原预算唤醒及七日未验，下一主线先做M2同数据/cache输入可行性；[证据与复现](../service-activity.md#source首轮生命周期裁决)、[下一执行卡](../performance-execution.md#近期可执行工作单) |
| 12月11日 性能诊断/执行方案 | MinIO两臂18,359原图核验和一个完成周期通过，但实际扫描2,396/0对象，CPU不可比较，迁移不准入；fixture独立清理、源实例保持。source约5.5小时忙时8.78%，S2现存日志10次成功向量请求含9次诊断，仍非完整业务周期 | 复用14项扫描协议回归，冻结源码hash/相关文档检查通过；无生产部署、删除或外部发布。保留MinIO/常驻source/模型卸载策略，下一单元只做source生命周期可行性；[完整方案与预算](../performance-execution.md#近期可执行工作单)、[扫描证据与限制](../performance-capability-inventory.md#minio-隔离挂载与cpu诊断协议) |
| 12月10日 QQ网盘恢复 | 修复原分享者封禁漏诊、Cookie合法`+`被账号解析拒绝；QQ固定账号执行，官方明确登录失效且完整确认未写入时最多接替一次，转存完成只补分享。百度先TOKEN再INFO并透传安全错误，季合集全季转存保持 | 527项Java（复用未变部分）/35项Python通过；两夸克与百度官方验证正常、真实AI诊断200且证据通过、公网VPL8/API与启动ERROR0；仅backend/Quark上线、原配置与Baidu PIN保留。兼容旧镜像与回退见[当前状态](../current-project-status.md#当前部署与恢复基线)，群内新转存和异步回收待自然验证 |
| 12月10日 M4候选裁决/S2诊断 | publisher冻结14文件与现役Node22.23.2回归50项全过；无profiler三对48,000次响应一致，但7例CPU/1例P95失败，六项设施清理，当前形态不准入。现役BGE F16原参数中/英文三工况共九次，加载占84.9%–97.5%，服务端2.509–6.381秒；24项工具边界回归通过 | 无应用部署、配置/模型/索引/SQL变化；模型实例/摘要保持并自然卸载。首批客户端GetTickCount64计时降级、后续QPC与全部冻结源回执保留；非质量/容量准入。source继续自然观测，S2先定位加载内部成本。[证据与限制](../performance-execution.md#s2bge-m3-运行时实验) |
| 12月10日 M4 source调用观测 | 只叠加分钟聚合路由/忙时/连接观测；77项冻结现役回归、三对12案例响应/CPU/P95/占用门禁通过，19:11仅source轻量上线。内部健康/401/ENV账号、本机/公网入口、启动错误0与首120秒3份摘要计账通过 | 保持常驻/原存储与SQL；publisher49项回归通过但开销失败，未部署。12个profile设施清理、其他应用身份保持；旧source镜像及回退入口见[状态](../current-project-status.md#当前部署与恢复基线)，[观测与七日/生命周期限制](../service-activity.md) |
| 12月10日 搜索资源季合集 | 候选11533“5季合”漏判为单季；现支持阿拉伯/中文季数合集，搜索VPL8第四季时一次转存分享范围内全部五季，名称保留第1–5季合集，单季与2–5季边界保持 | 175项现役字节码兼容回归及compile、线上合集规则、本机/公网浏览器入口、包一致与启动ERROR0通过；未主动触发真实转存。旧镜像保留 `:rollback-search-collection-20261210`，回退脚本见[当前状态](../current-project-status.md#当前部署与恢复基线) |
| 12月9日 全后端协议/M4/S2续查 | 全后端三对60秒周期、10接口共60,000次成功调用完成；响应摘要/已列鉴权租约及加密重启恢复一致、设施已清理。流式250行初始化固定128MiB预算，33项堆/协议/计数器测试通过；生产未变 | RSS中位仅降7.2%，多案例CPU超限，推荐一批P95退化59.26ms，门禁失败不改GC参数。M4日志/任务计数不是占空比，publisher440.67MB；S2仅模型头/保留包代码，当前argv不可读、无推理/质量测试。[最终门禁与限制](../performance-execution.md#全后端60秒周期隔离协议) |
| 12月9日 B0-H与阶段方案 | 只读HotSpot计数，分离已用/空间容量与RSS；现役约180–183MiB/488MiB，120秒周期Full GC增2。当前生产JRE镜像的三对隔离验证、16项边界与配对门禁通过，未改线上参数/镜像或外发 | 并发周期候选占用+12.9%而拒绝；30组预热的10/30比例通过有限筛选，全片库预热后计时前cgroup约602→542MiB，仍无生产准入。原图清单去重上限仅0.119%。[完整方案与下一门禁](../performance-execution.md#b0-h先区别必要对象与jvm保留空间)；先完整业务/60秒/峰值/自然周期，再决定参数发布，原镜像/配置与恢复链保持 |
| 12月9日 MinIO隔离诊断/S1 | 同镜像原生卷/9P分别回读18,359原图约1.25GB，SHA/MIME/ETag通过；只对隔离副本取有界CPU profile，生产身份/挂载不变、临时设施清理。MySQL系统事件只读补查支持8.0.28断言崩溃但未找I/O取消者 | 两侧profile都含后台NSScanner，短窗/新cache不同，不能据此迁移或关闭扫描；保留MinIO/Next SSR/OpenClaw职责。36项边界、编译与扫描通过；[证据和限制](../performance-capability-inventory.md#minio-隔离挂载与cpu诊断协议)，MySQL[独立排查](../weekly-graceful-restart.md#2026-12-06-恢复后的数据库崩溃) |
| 12月9日 B0/M4被动观测 | 新增有界cgroup/进程/线程采样工具；30分钟六服务61点身份/配额稳定、无OOM/内存限额事件；OpenClaw实际QQ网关、启用扩展与backend/频道/publisher职责分开，生产未变 | MinIO无网卡增量仍耗82.78CPU秒，10/5分钟I/O续查不能靠块计数定位9P根因；backend约780.60MiB平坦。纠正迅雷SDK≠本机MinIO进程依赖；OpenClaw暂保留，无真实出站；[能力、测量与限制](../performance-capability-inventory.md)，隔离挂载/CPU诊断继续 |
| 12月9日 M2源身份校正/扩样 | 发现含源观察者两网络`minio`别名重名，旧同配额2.1倍结论撤销；改唯一别名及每次绕过实际上游断言，补GC/JIT/cgroup诊断与fixture-only扩样 | 20项边界/编译检查、80图三源与三批各1,040次契约通过。修正后MinIO/文件2.910/3.308ms、源CPU2.167/2.250ms、命中相同，未证明文件替代优势，继续关闭；生产/原图不变。旧回执保留并降级，优先B0/M4及原生MinIO可行性；[当前证据与限制](../poster-files.md#固定预算http影子比较) |
| 12月9日 M2恢复/HTTP影子 | 独立原图验证副本流式加密、完整认证解密和隔离恢复；80图HTTP影子补齐Range正文与清单边界，生产未部署/切换；旧含源性能对照后经DNS/源身份审计降级 | 恢复后18,359对象/1.25GB Java全量核验、pending0与16项边界通过。旧9.226→4.348ms不能证明同配额源身份，不再计2.1倍收益；原回执保留。加密归档与恢复卷占用计入额外4GiB预算，不当生产完整检查点或节省；[恢复证据](../poster-files.md#验证副本的加密与恢复)，当前性能见较新校正记录 |
| 12月9日 M2写入/原图核验 | Java/Python三模式适配，默认MinIO且文件读取单独关闭；持久pending防止半完成镜像被读取，跨进程锁、源GET核验恢复保持；公开原图复制到独立保留验证卷 | 后端1,617通过/155环境跳过、41项Java与70项Python隔离、5项复制协议及compile通过；18,359原图/1.25GB逐对象SHA/表示元数据及Java全量再读一致、pending0。生产镜像/PIN/入口不变，无数据删除；验证卷增加约1.44GB guest占用，不计收益。待备份恢复、生产镜像准备、最终增量和HTTP影子比较，见[台账](../performance-execution.md#8-阶段交付与下一执行单元) |
| 12月9日 M2候选/M1/M3 | 原图文件存储与HTTP冷读候选默认关闭，保留源MIME/ETag/元数据、原子发布/目录同步及跨进程锁；只读盘点18,359对象/1.25GB，M1分区列举150项约2.81GB；M3查询样本约93ms/轮暂不迁移 | 后端1,608通过/148环境跳过、25项Linux原生卷及17项静态nginx原型通过。未部署/迁移/删对象，Java/Python仍写MinIO；MinIO零流量短峰12.13%不是长期CPU结论，缓存/镜像账面数不是净物理回收。下一步写入适配/全量内容核验/恢复与影子对照，见[执行台账](../performance-execution.md#8-阶段交付与下一执行单元)与[存储契约](../poster-files.md) |
| 12月8日 M0-C离线决策 | 共享候选修复水位漏变更、AI/Research空值与JSON视图差异及空闲消费者保留旧代；新增冻结公开数据的独立JVM对照工具，候选继续关闭、不部署 | 全量后端1,731项（1,590通过/141环境跳过/0失败）、17项隔离MySQL及compile通过；18,324行三轮摘要一致、旧代释放，活对象少13.12%、初始化分配少38.25%，但周期SQL耗时估算升4.84倍，未通过上线门禁。生产镜像/PIN/数据/模型/索引保持；[实验与下一门禁](../performance-execution.md#8-阶段交付与下一执行单元) |
| 12月8日 M0桥接与M1盘点 | Agent Keep-Alive/有界长轮询正式切换，配置先确认后领取、旧协议回退与原回执恢复保持；M1只读生成镜像/JAR保护清单和静态报告 | Agent246项verify，21:58受管正常排空/独立升级，22:06空闲确认约13秒且版本21同步、真实网站问答单次attempt1成功；配置/索引/其他服务保持。盘点227镜像/19 JAR，30镜像/2 JAR待审；引擎非共享层账面9.34GB，实际回收未知，无删除。受管回退计划在 `E:/gying-tools/releases/performance-m0-20261208/agent/rollback/`。[执行台账](../performance-execution.md#8-阶段交付与下一执行单元) |
| 12月8日 M0首页与查询 | featured/recent_hot资源更新时间单次聚合；完整列表兼容，新增card与home投影，首页四块4→1请求；配置轮询可见单飞退避，后端增加兼容长轮询；无SQL/schema迁移，共享快照默认关闭 | 后端1,583执行通过/138环境跳过、14真实MySQL、12首页浏览器及2模型页通过；20:54两服务上线，首页159,285→34,471B、卡片36,635→8,019B，旧新排序/分页/详情、旧Agent版本21同步、公网/移动端/日志及host PIN通过。Agent246项verify通过但受管身份预检阻止升级；回退 `E:/gying-tools/releases/performance-m0-20261208/delivery.py rollback`，不恢复旧数据/state/模型。[后续门禁](../performance-execution.md#8-阶段交付与下一执行单元) |
| 12月8日网页模型测试 | 新增主站/各备用站已保存配置的独立测试、HTTP/耗时/安全错误显示及合成向量维度校验；修复测试30秒与网关30秒相撞，仅测试路由改45秒；不改版本18、Agent或索引 | 40项后端、2项网页、compile/package/ESLint/TS/构建及17项nginx回归通过；真实页面主站200/4.86秒、备用星驰403/0.98秒、BGE-M3 200/1024维，桌面/手机、公网入口和启动日志通过。星驰授权拒绝及主站延迟波动未解决；回退 `E:/gying-tools/releases/model-request-test-20261208/delivery.py rollback`，详见[现役状态](../current-project-status.md#当前部署与恢复基线) |
| 12月7日 全栈性能与内存优化 | 后端引入倒排搜索索引/有界TTL缓存/ICU对象池/解包镜像与G1回收调优，前端移除冗余依赖并重构共享布局与组件，爬虫/社交发布服务瘦身并限制堆/复用连接，nginx开启2 worker、upstream keepalive、gzip与`/media/`缓存；无SQL/schema迁移 | 后端1,557/1,557全量测试、爬虫测试及前端构建通过；四服务+nginx上线后启动日志0 ERROR、匿名管理401、Baidu host PIN原子同步。总内存990.2→557.4MiB，`/api/movies/filters` 782–869→9–14ms，搜索热查询351–429→12ms；保留`:rollback-20261207`与`E:/gying-tools/releases/perf-opt-20261207/deploy.py rollback`。[现役与回退](../current-project-status.md#当前部署与恢复基线) |
| 12月7日 文档版本控制范围 | 个人求职、面试与学习记录改为本地保留；补充忽略规则、取消旧路线跟踪，公共文档仅保留项目技术导航 | 检查忽略规则、提交树与文档链接；不改业务、部署或历史评测数据 |
| 12月7日响应null错误修复 | 修复Agent将API成功响应`error:null`误判失败；非null错误、截断/拒绝、工具与结构化校验保持，仅更新Agent后端 | 243项verify通过，19:36上线JAR0ecca4de…；Vue入口算术、只读文件工具和简短历史追问业务200，版本18同步、配置/索引/其他服务及启动日志通过。较长追问仍上游403，30秒单站预算未改；旧JAR66a5…保留，回退不恢复旧state。[现役与限制](../current-project-status.md#当前部署与恢复基线)。 |
| 12月7日模型主备交换 | 按用户授权将目录/聊天/研究的chatflow升为主站，星驰保留备用并显式设置原模型名；各站独立密钥与Responses配对保留，向量不变，无代码部署或重启 | 版本18真实同步、加密回读/600、管理入口200/匿名401及索引hash通过；新主站Responses含工具定义200/completed、算术正确。但实际Agent仍业务500，成功响应`error:null`被客户端误判，解析修复待授权，不能宣称助手恢复。回退使用管理员版本校验接口，不恢复旧state；[现役与限制](../current-project-status.md#当前部署与恢复基线)。 |
| 12月7日备用模型独立配置 | 目录/聊天/研究新增独立备用模型名及明确客户端标识，留空沿用主站；结构化校验、密钥隔离和总预算不放宽，三服务上线 | Movie25项及compile/package、Agent238项及最终39项、网页/构建和入口/日志/版本15通过，配置与索引保持。主站探针403；chatflow备用项目标识200、默认Python标识403，算术正确。同题8个合成夹具备用GPT8项/旧4B5项，中位4.69秒/2.89秒，仅小样本；原冻结记录保留，未改主备顺序。回退兼容性及客户端补丁顺序见[现役与回退](../current-project-status.md#当前部署与恢复基线)，[配置](../ai-model-providers.md)。 |
| 12月7日多源与Responses | 目录/聊天/研究新增主站+3备用、独立密钥/排序/30秒冷却及有界切换，增加Responses格式与工具ID兼容；三服务上线，用户GPT配置及本地向量保持 | Movie33项及compile、Agent235项复用检查和最终36项、网页测试/构建、入口/日志/600存储/版本10确认通过。外部重试及最简Responses请求仍403，助手同样失败，成功测试入口差异待核，不能宣称能力提升；未加备用密钥或重建索引。[配置](../ai-model-providers.md) · [现役与回退](../current-project-status.md#当前部署与恢复基线) |
| 12月7日三盘识别与网页模型 | 夸克、迅雷、百度按目标影片缩小范围并重读核验，新增管理员四用途模型编辑/加密保存/版本状态；Movie两服务及Agent同步已上线 | Movie 230项定向、Agent 221项verify及网页/Vue构建通过；原五分享4匹配1拒绝、管理员读写/匿名拒绝/私有存储/实际入口与启动日志通过，Access保护保留；Agent正常排空后独立升级，版本2同步与真实只读对话/追问通过，原本地模型和索引保持，未真实转存发布。[现役与回退](../current-project-status.md#当前部署与恢复基线) |
| 12月7日 目录与AI配置 | 修复《银翼杀手2049》数字片名误判年份；聊天/研究/向量和夸克目录支持本地或OpenAI兼容API，默认本地；仅升级backend/Agent，无迁移 | Movie53项、Agent217项、Vue/脚本回归；原分享4匹配/2099拒绝、本机/公网/启动日志及真实只读对话/追问通过；外部站点未启用，未重放发布。旧包/镜像保留；[配置](../ai-model-providers.md) · [现役与回退](../current-project-status.md#当前部署与恢复基线) |
| 12月6日重启后数据库恢复 | 自然登录恢复结束后MySQL因Windows I/O 995/断言崩溃，无故障动作，影片查询超时；原服务恢复后增加10分钟SQL/原容器/入口复检及有界崩溃重启，144项维护回归通过；10:24:56连续600秒稳定复检通过，原任务返回0 | [维护与回退](../weekly-graceful-restart.md#2026-12-06-恢复后的数据库崩溃)；底层I/O取消原因待定位，下次自然重启12月13日 |
| 12月5日 每日视频转存 | 三类视频计划由7天改为1天，周榜增加首页最近更新；每来源5部、同片去重、来源失败隔离，原第二夸克账号及停用旧追更保持 | 165项后端、3项前端定向及生产构建通过，线上首页三类各12部、计划回读、认证拒绝、包一致、入口与启动日志通过；旧前端夹具缺组件模拟在未改HEAD亦失败，未顺带修复。下次12月6日00:01:31，首轮发布待自然验证；[现役与回退](../current-project-status.md#当前部署与恢复基线) |
| 12月2日 QQ 候选编号 | 选中资源后剩余列表被压缩、提示范围变化，造成原序号选错资源；现保留页内原编号，并重列剩余候选和真实可选序号，分页不补位 | 85 项后端与18项网页/路由测试通过；已上线包一致、搜索及无效序号入口、本机/公网和启动日志通过，群内自然选择待观察。[现役与回退](../current-project-status.md#当前部署与恢复基线) |
| 11月29日 QQ 资源搜索 | 已清理旧分享被重新标为正常；现按清理记录和实际分享地址过滤，明确命中片名时原请求直接搜候选。仅更新后端，无数据迁移 | 111 项回归、原片名直接返回候选、替换分享仍可返回、本机/公网及启动日志通过；未在群里发测试消息。[现役与回退](../current-project-status.md#当前部署与恢复基线) |
| 11月29日周日重启恢复 | Windows TCP 排除 `8880` 导致后端启动及下游恢复中断；后端同镜像与原卷改为回环 `18880`，补分步回执、Docker限时重试和依赖隔离。原恢复任务手动补跑0，10容器、4本机AI、Worker和原任务开关、本机及公网入口通过；130项维护、14项扫码助手测试通过 | [故障及回退](../weekly-graceful-restart.md#2026-11-29-登录恢复故障)；下次自然重启及登录恢复待验 |
| 11月28日夸克账号切换 | 旧账号分享受限；备用账号移到首位，1,364条旧追更停用并保留记录。认证配置和服务入口200；首笔缺原图，22:53补入并确认，新分享待验 | 加密备份 `G:/gying-backups/quark-account-switch-20261128/`；`G:/gying-tools/quark-account-switch-20261128/switch.py` 回退保护通过只读校验，实际回退会恢复旧追更计划 |
| 11月28日迅雷/百度备用账号 | `e8b5dc1` 22:57发布；各三个加密备用栏位，主账号继续执行任务。6状态接口、3匿名拒绝、源站/公网、扫码助手和Worker回读通过 | [网盘手册](../cloud-drive-workflows.md#迅雷与百度备用账号)；按用户授权跳过完整门禁，遗留风险保留；旧镜像和回退见[状态](../current-project-status.md#当前部署与恢复基线) |
| 11月27日群机器人恢复 | QQ网关05:27会话超时4009，重试100次后于07:02停止重连；凭证刷新恢复未带动WebSocket重建。仅重启原OpenClaw容器，20:13 QQ官方200及READY，现役配置未变 | [运行状态](../current-project-status.md)；群内新消息回复待自然验证，重连耗尽后仍需重建连接 |
| 11月27日公网恢复 | BrightData积压约1万条CLOSE_WAIT，耗尽Windows TCP临时端口；停止服务并核实启动模式为手动。公网首页/影片列表API、源站及隧道就绪均200，未见新bind或Tcpip 4231/4227；HA 3/4，第4条仍在重试 | [现役与验收](../current-project-status.md)；G:/gying-tools/tunnel-socket-recovery-20261127/Set-BrightDataStart.ps1 的 `-RestoreOriginal` 可恢复自动启动，不立即运行服务 |
| 11月26日QQ恢复 | nvm切换导致频道CLI全局包不可见，另有频道授权失效；独立固定目录安装并扫码后登录/官方帖子读取通过，原09:00/3篇/300秒计划启用。OpenClaw原连接有持续token刷新网络失败，12:57仅重启原容器后自然群收发获官方200/消息ID，原插件/白名单保持、重连错误0；30项回归通过，下一自然频道发帖待验 | [频道依赖与恢复](../qq-channel-multi-drive.md#cli-依赖与登录恢复)；旧脚本 E:/gying-tools/releases/qq-cli-recovery-20261126/previous/，回退只恢复入口脚本并保留后续凭证/帖子 |
| 11月25日重启维护 | 11月15/22因夸克2262遗留RUNNING取消；认证SQL检查点后单行CAS标UNKNOWN待对账。控制器补锁前日志/限时等待/百度在途检查及Worker执行回执守护，126+8项及管理员启动诊断通过。49项加密备份认证后19:03:48重启、19:04:21.5实际启动，19:09自然登录恢复及Worker=true、两个恢复任务0；10原容器/4AI/5入口及启动日志通过，下一周日11月29日09:30:30 | [维护手册](../weekly-graceful-restart.md)；journal、认证备份及指纹CAS/旧脚本回退路径见手册 |
| 11月23日百度搜索 | 自动采集保持仅种子，临时搜索在清理开启时允许视频；修复来源fragment/异常提取码及暂不可用误报。215项、入口/会话/QQ存活、启动ERROR0通过 | [机制](../cloud-drive-workflows.md#百度永久归档与临时搜索)；旧1b6220ae镜像保留，E:/gying-tools/releases/qq-baidu-temporary-video-20261123/rollback.py默认只检查；官方挑战及真实群内转存/自然删除待验 |
| 11月23日 | cloudflared升级2026.11.1，固定HTTP/2/IPv4及独立已验节点；排除443测速通过但7844失败的候选，持久/生成配置同步。303秒内HA持续4、入口与匿名拒绝通过、新增错误0；只有一条已验出站 | [现役与验收](../current-project-status.md)；回退 E:/gying-tools/releases/tunnel-stability-20261123/Rollback-Tunnel.ps1（默认只检查，-Apply恢复原路由与9.1旧任务，保留后续配置改动保护） |
| 11月19日 | TVmaze接入并改6小时10次；backend/frontend现役1b6220ae…/a8e00af6…，22:35上线。首轮9关联/1候选/0失败，真实6小时轮次待验 | [现役与两旧镜像/覆盖](../evaluation/tvmaze-frequency-20261119/README.md) · [首轮](../evaluation/tvmaze-metadata-20261119/README.md) |
| 11月18日 | source f24203be…修单个LF/CRLF种子尾缀；17761成功及官方两文件/目录/账号通过，首自然18125成功，百度父恢复10分钟1条 | [source旧镜像/三age检查点](../evaluation/baidu-torrent-recovery-20261118/README.md) |
| 11月17日 | frontend一键去重上线；单次6组，6来源/别名/18历史，23资源/12任务保持；17,967→17,961、87→81，7旧阻塞保持 | [SQL检查点与实际结果](../evaluation/duplicate-one-click-20261117/README.md) |
| 11月15日22:27 | backend b8ef54e增加TMDB→GYING严格资源跟进；334项含18真实SQL通过，真实入口/host/daily收尾通过，自然资源上传待验 | [检查点/覆盖](../evaluation/tmdb-gying-followup-20261115/README.md) |
| 11月15日17:17/17:18 | 两应用1adbc33上线UPDATES，榜单前2页/24小时10详情，旧RANGE暂停；首18064/18065各10成功 | [七age/覆盖与首轮边界](../evaluation/metadata-update-watch-20261115/README.md) |
| 11月14日 | 两应用0ce354e上线GYING去重及TIME/SCORE；自然20详情成功、夸克7/百度7归档成功，线上正向重复跳过未实证 | [七age/固定覆盖](../evaluation/gying-collection-20261114/README.md) |
| 11月13日21:07 | 仅迅雷六工作流关闭；20任务15空间不足，精确配额受captcha阻断，保持暂停 | [配置/SQL两age与限定回退](../evaluation/xunlei-workflow-pause-20261113/README.md) |
| 11月13日13:31 | 原nginx/backend/MinIO恢复；消除固定IP冲突，端口/SSR/海报/20入口通过，内存和代理信任待处理 | [DPAPI原配置与恢复限制](../evaluation/entrypoint-recovery-20261113/README.md) |
| 11月11日 | backend65fd377可信TMDB/canonical修复；66组/380关联/512history/7legacy、MobLand两字段及67详情/67列表/6SSR通过。百度17650手动/17655自然成功，官方V5对账通过 | [数据/七age/未决UNKNOWN](../evaluation/duplicate-tmdb-binding-20261111/README.md) |
| 11月11日23:03 | 迅雷官方/risk初始化拦截修复；原两小时任务自然续期、官方200/同账户/原子写回，0密码提交 | [脚本/DPAPI旧状态](../evaluation/xunlei-token-refresh-20261111/README.md) |
| 11月10日23:09 | backend2f282d2加上传后及自有分享后逐文件/fileId守护；1442过/1Redis跳过，真实入口通过，当时真实归档仍未成功 | [七age/旧镜像](../evaluation/baidu-archive-file-guard-20261110/README.md) |
| 11月10日20:06 | backend0bba123兼容严格已完成Quark/P2P凭证；MobLand真实预览通过、当次未合并，原rawhash/selector失败有补证且不改写 | [七age/固定覆盖](../evaluation/mobland-merge-compat-20261110/README.md) |
| 11月10日16:10 | backendf8b0653修opaque上传ID；1425过/1Redis跳过、23GET通过，三个UNKNOWN保留。当日DBA追加元数据过程/全局SHOW_ROUTINE | [权限范围/七age/旧镜像](../evaluation/baidu-runtime-merge-metadata-20261110/README.md) |
| 11月9日22:49 | 两应用048795f上线全库扫描/临时搜索清理和上传分享兼容；真实ADMIN扫描15,366/144待审，临时删除/配额未实测 | [七age/pin后三age](../evaluation/baidu-search-duplicate-20261109/README.md) |
| 11月9日21:21 | 百度扫码GUI启动器上线；三次自然0可见窗口、exit0，原任务参数/ACL保持 | [宿主原像/回退工具](../evaluation/console-window-fix-20261109/README.md) |
| 11月9日13:54 | 两应用b55080d按GYING ID补种子；17584首次上传UNKNOWN，当次自动关闭，未重放 | [七age/pin后三age与原结果](../evaluation/baidu-torrent-backfill-20261109/README.md) |
| 11月9日01:22 | 两应用1a9ff55慢速补全；真实入口/ADMIN通过，01:34原扫码任务恢复Enabled/Ready/exit0 | [七age及会话/权限](../evaluation/baidu-backfill-20261109/README.md) |
| 11月9日00:32 | 两应用90defca百度/文件类型上线；用户建表，00:48专用账号官方扫码并加密导入；当次未转存/分享 | [结构/七age/登录检查点](../evaluation/baidu-file-selection-20261108/deployment/README.md) |
| 11月8日22:34 | 两应用6b4104f网盘独立工作流上线；真实ADMIN/入口通过，维护journal认证备份后收尾recovered | [六age/回退与维护边界](../evaluation/cloud-drive-workflows-20261108/deployment/README.md) |
| 11月5日 | 官方可查3自动+1手动微博；用户已找到旧创建日期帖子，无UI修复，3历史UNKNOWN保留 | [只读核查](../evaluation/weibo-readonly-20261105/README.md) |
| 11月3日23:04 | backendd24e08f修QQ第二部目录；仅2177重试成功、资源NORMAL/回复通过，未群内实发 | [五age/真实自有分享](../evaluation/qq-prada-transfer-20261103/README.md) |
| 11月2日22:56 | OpenClaw搜索错误即结束插件处理；17回归/实际插件/白名单/UTF8/helper通过，群内端到端待验 | [源/唯一runtime与证据](../evaluation/qq-search-error-20261102/README.md) |

## 早期必要记录

<a id="identity-theme-20261104"></a>
### 11月4日：电影身份与主题

Movie d6641e7/Agent6c277a4于22:39/22:42上线，入口与各停止窗口五/三age认证通过；新增身份历史阻断不兼容旧Movie。7轮完成仅满足3/部分1/缺证2/未满足1、真人0，第一阶段未完成。[固定产物/检查点](../evaluation/identity-theme-20261104/deployment.md)。

<a id="query-quality-20261103"></a>
### 11月3日：查询条件与可信历史

Agent15a2b8a/Movie13660c9于21:12/21:47上线，三/五age及入口通过；v2请求出现后禁止旧Movie自动回退。网站4机械通过但模型仅满足2/未满足1/缺证1；临时test已禁用/设备撤销。[部署](../evaluation/query-quality-20261103/deployment.md)、[网站复核](../evaluation/query-quality-20261103/website-review.md)。

<a id="tmdb-empty-range-20261102"></a>
### 11月2日：TMDB空范围冷却

fe042692两应用修复104轮空跑；自然17301记录EMPTY_RANGE，24小时冷却已验，跨日/增长待验。六age检查点 G:/gying-backups/tmdb-empty-range-20261102-20261102T110716.404280Z；回退旧backend会恢复空跑。[结果](../evaluation/tmdb-empty-range-20261102/README.md)。后续UPDATES已替代旧RANGE运行。

<a id="agent-quality-final-20261101"></a>
<a id="agent-quality-rollback-20261101"></a>
<a id="quality-improvement-20261031"></a>
### 10月31日–11月1日：质量改进与Agent回退

Movie22:58/Agent11月1日17:12最终上线；Agent上午候选核验失败已确认应用回退，后续成功单列。四问完成但满足2/未满足1/部分1、真人0。Movie检查点 G:/gying-backups/movie-quality-20261031-20261031T145725.979995Z；最终Agent三age G:/gying-backups/ai-agent-quality-20261031-20261101T091153.915087Z。原82条审计、三轮开发回答/评分和失败字节保持，[最终部署](../evaluation/quality-improvement-20261031/deployment-final-20261101.md)。

<a id="metadata-source-pause-20261029"></a>
### 10月29日：目录独立暂停

两应用支持六目录分别暂停，范围/游标/草稿保持，真实管理视口和入口通过；完整图片与直连fake-IP仍有边界。六age G:/gying-backups/metadata-source-pause-20261029T153345.685852Z；旧Worker回退先保护pause意图。[报告](../evaluation/metadata-source-pause-20261029/README.md)。

<a id="resource-recovery-20261029"></a>
### 10月29日：内存与入口恢复

backendc4b8955缓存懒加载/复用，heap768MiB/容器1280MiB，QQ/冷暖TTL/网页通过；Agent9cd1d2b当晚上线，评分排序/剧情遗漏保留。检查点 backend-recovery-20261029T095350.591530Z、ai-agent-final-20261029T125645.591658Z均在G:/gying-backups/；覆盖/旧镜像 E:/gying-tools/releases/ai-recovery-20261029-1750/。[结果](../evaluation/resource-recovery-20261029/README.md)。

<a id="restart-window-20261026"></a>
### 10月26日–28日：重启窗口与恢复

Python3.10不兼容.NET七位小数窗口，安装器改秒级+08:00并由实际Python预验；原09:30失败未确认同因。10月27日20:03真实重启、原登录恢复失败；10月28日迁Ollama至21434并手动恢复，原Worker/任务类型还原。脚本/回退 E:/gying-tools/releases/restart-window-20261026/，恢复材料 G:/gying-tools/restart-20261018/recovery-20261028/port-21434-recovery/；完整自然维护仍待验。[手册](../weekly-graceful-restart.md)。

<a id="ai-availability-20261025"></a>
### 10月25日：AI服务恢复

cd79797修独立WMI隐藏启动、Windows Job拒绝及有界30秒片库读取；真实只读队列/9入口通过，唯一终止原因和人物/年份偏差未闭环。Agent三age G:/gying-backups/ai-agent-20261025T091941.886931Z，旧JAR/脚本 E:/gying-tools/releases/ai-assistant-unavailable-20261025/；保留当前state/key。

<a id="ai-query-20261025"></a>
### 10月25日：结构化查询/语义索引

Movief209e87/Agent8a65287上线Schema/Bing/BGE-M3，23入口/游客页通过；8轮开发对照不等于全答对。15age G:/gying-backups/20261025T080048.799654Z，固定覆盖/旧镜像 E:/gying-tools/releases/ai-query-plan-v2-20261025/；原10,432留出、11,220对照和11,272索引分别保留。

<a id="ai-reliability-20261023"></a>
### 10月23日：加密队列与回执

Movie3052f2c/Agente11c631启用独立state/key、45秒lease和幂等回执；两终态跨平滑重启保持，真实在途故障未注入。G:/gying-backups/20261023T044352.387300Z、20261023T045302.843250Z各14age认证；旧包 E:/gying-tools/releases/ai-reliability-20261023/，保留新state/key。

<a id="manual-completion-20261023"></a>
### 10月23日：手动资源补齐

2b1809b两应用上线provider分流/原位修复/P2P同步，入口通过、当次未真实转存/发布。11age G:/gying-backups/20261023T132303.117468Z；覆盖/旧镜像 E:/gying-tools/releases/gying-manual-completion-20261023/。[机器摘要](../evaluation/gying-manual-completion-20261023/validation-summary.json)。

<a id="metadata-weekly-20261005"></a>
### 10月5日：元数据/三个周榜分离

e6dead5/1aaa401三服务上线，紧凑JSON适配既有列，无DDL；三类型真实GET和本机通过，实际周榜/完整公网/视频转存未全验。五age G:/gying-backups/20261005T032935.839103Z；旧backend/frontend gying-metadata-crawl-*:20261004a、source gying-series-search-source:20260929a，旧Worker可能恢复视频消费，先核兼容。

<a id="earlier-releases"></a>
## 更早来源

| 日期/事项 | 必要材料/限制 |
| --- | --- |
| 10月22采集进度/资源链接 | E:/gying-tools/releases/crawl-resource-links-20261022/；G:/gying-backups/20261022T132212.039731Z，9age，范围/游标保留 |
| 10月22 AI资料 | E:/gying-tools/releases/ai-research-20261022/；G:/gying-backups/20261022T053706.234649Z，7age，摘录与全文边界保留 |
| 10月21/22特征/BM25 | E:/gying-tools/releases/catalog-features-search-20261021/；G:/gying-backups/20261021T160733.115483Z，7age，合成题非独立泛化/CTR |
| 10月19/20桥接 | E:/gying-tools/releases/ai-assistant-20261019/；G:/gying-backups/ai-assistant-config-20261019-232528，旧Agent G:/local-ai-agent/backups/ai-catalog-20261019/before.jar |
| 10月19资源/P2P | 原resource-search-p2p-deployment-20261019.md从Git读取；账号/dbt不公开，NapCat不恢复 |
| 10月14访问身份 | E:/gying-tools/releases/access-identity-20261014/；G:/gying-backups/20261014T125228.430856Z，8age，旧NULL与新增列保留，回退不DROP |
| 10月13 Access | G:/gying-tools/security-20260926/access-enable-20261013-205517-925b9d；回退核精确归属，OTP/角色/origin JWT未全验 |
| 10月11优化/监控 | 原code-optimization-deployment-20261011.md、monitoring-resource-counts-20261011.md；UNKNOWN/认领/计数与UI机制已进现行手册 |
| 10月8来源身份/P2P | E:/gying-tools/releases/p2p-workflow-recovery-20261008/；utf8mb4_bin迁移2983行保留，旧58耗尽失败不重置 |
| 9月25恢复样本 | G:/gying-backups/20260925T030328.719395Z，19age/25表与MinIO隔离单图通过，完整异机恢复未验 |
| 9月14旧迁移 | migration-data/20260914-081539，旧回退E:/gying-data/gying-pre-deploy-20260914.sql；DPAPI限原主机账户，操作按现行[MIGRATION](../../MIGRATION.md) |

上述路径是原记录位置，本次未逐一验证存在或恢复可用性。已认证检查点与dry-run不等于跨服务原子快照、完整自然备份或异机恢复。所有应用回退保留当前SQL/data/state/key/上传意图，不重放UNKNOWN；G01–G11和许可/外部副作用限制持续有效。
