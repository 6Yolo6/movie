# 接口文档

[导航](README.md) · [静态路由清单](security/api-inventory.md) · [发布规则](social-publishing.md)

管理接口要求 ADMIN，普通用户接口按各方法要求 JWT。响应依接口返回对象、数组或分页结构，不能统一假定 `{code,message,data}`。本文是源码契约；真实验收见[当前状态](current-project-status.md)。完整旧说明见[整理前原文](history/README.md#git-history)。

## 影片与用户内容

| 接口 | 契约 |
| --- | --- |
| `GET /api/movies/list`、`/filters?category=`、`/series?name=`、`/{id}` | 公开分页、动态筛选、系列及详情；详情仅展示可见资源 |
| `GET /api/movies/list?view=full\|card` | 默认 full 保持完整列表契约；card 仅返回卡片字段，不含简介/演员；未知 view 返回 400。featured/recent_hot 保留原业务排序，并在全部排序键并列时按数据库 ID 升序稳定分页 |
| `GET /api/movies/list?sort=` | 先对全部匹配影片排序再分页。`time` 按入库时间，`updated` 按最近的公开资源更新时间（无值时用影片更新或入库时间），`release` 按首个上映或首播日期（缺失时用年份），`popular` 取站内和 TMDB 热度较大值，`rating` 优先豆瓣，`imdb` 按 IMDb，`featured` 沿用推荐。`disk`、`magnet` 分别按网盘、磁力条数降序，排除待审、失效、已删、百度临时资源及账号下载路径。 |
| `GET /api/movies/filters?category=mv&compact=true` | 分类页默认显示类型、地区、语言和年份。每类最多返回 20 项，按可用宽度显示一行。标签优先中文，组内按本分类影片数排序，年份从当年往前排。首次搜索选项或展开时省略 `compact`，获取完整列表，保留外文标签及未来年份。 |
| `GET /api/movies/home` | 公开返回 recentHot/mv/tv/ac 四个独立分页对象：轮播 8 条，三类各 30 条及完整总数；仅轮播保留完整简介。首页一次请求，筛选/加载更多继续走 card 列表。缓存策略为 `public, max-age=30, stale-while-revalidate=60` |
| `GET /api/movies/series?name=&view=seasons` | 按季号和影片 ID 返回 `id/season/titleCn/titleEn`，省略视图时返回完整资料。无筛选的分类推荐首屏可复用首页同类 30 张卡片。 |
| `GET /api/movies/hot-searches` | 默认 days=7、limit=10；范围 1–30/1–20；返回 `[{keyword,count}]`，Redis 空/故障回退 SQL，与影片搜索共用限流 |
| `GET /api/movies/{id}/recommendations` | 默认 8、范围 1–12；排除自身/停用/软删除；无候选空数组，非法 ID 400、不存在 404 |
| `POST /api/favorites/toggle?movieId=` | 登录后可传 `favorited=true` 或 `false` 指定收藏状态，重复请求返回当前状态。省略时切换。 |
| `POST /api/favorites/selected` | 登录后提交最多 100 个影片 ID 的数组，按原顺序返回本人已收藏的 ID 并去重。 |
| `GET /api/favorites/hot`、`tmdb-hot`、`mine` | 支持 `view=card` 精简字段，默认 `full`。收藏榜 `period=day/week/month/all`，本人收藏按时间与 ID 倒序分页。 |
| `GET /api/comments/{relateId}`、`POST /api/comments` | 评论/回复；提交默认 GENERAL，白名单清洗，默认 5 次/分钟 |
| `POST /api/comments/{id}/upvote`、`DELETE /api/comments/{id}` | 点赞、隐藏；服务端校验所有权/权限 |
| `GET /api/notifications`、`PUT /api/notifications/{id}/read`、`/read-all` | 本人通知、单条/全部已读 |

## 资源

- `POST /api/resources`：PUBLISHER/ADMIN；管理员免 `resource.max.per.user` 总量，其他间隔/重复校验仍执行。质量字段 `quality/subtitle/fileSize/versionNote`。
- `GET /mine`、`DELETE /{id}`：本人投稿/软删除；`POST /{id}/report` 举报。
- `GET /{id}/bindings`：本人资源或 ADMIN；返回绑定影片、资源 ID 与 `bindingVersion`。同系列/URL/类型/provider 且上传者相同或一侧空的历史组可合并；两个非空不同上传者不合并。
- `PUT /{id}`：先读 bindings，再传 `bindingVersion`、最多 50 个 `bindMovieIds`。已有绑定原位更新，只新增新绑定，不删除取消勾选历史行；版本陈旧或目标冲突 409，成功 `{message,updatedBindings,boundCount}`。
- 管理读取 `/admin/all`、`/admin/invalid-checks`；审核 `PUT /{id}/audit`、`/batch/audit`；健康 `PUT /admin/{id}/link-status`；检测 `POST /admin/invalid-checks/scan`。
- 本人投稿 `GET /api/resources/mine` 支持 `keyword`。管理资源与举报同样在分页前按影片、链接和投稿者联查，举报还可匹配举报人。
- 单条 `POST /admin/{id}/repair-invalid` 按 QUARK/XUNLEI 修复 INVALID/SUSPECTED_INVALID；批量 `POST /admin/repair-invalid` 返回 jobId，轮询 `GET /admin/repair-invalid/jobs/{jobId}`。自有新分享可访问、url_hash/link_status=NORMAL、任务与可选 GYING 同步分别核验。[修复规则](resource-hub.md#失效资源单条修复)。

本节相对路径均基于 `/api/resources`；其余管理删除/表单/候选接口见静态清单。

## 网页资源搜索

| 接口/约束 | 行为 |
| --- | --- |
| `POST /api/resource-search/query` | 登录后提交 `{keyword, mode, previousJobId}`，关键词 1–80 字符。默认 `DISK` 网盘，`MAGNET` 查站内磁力。202 响应含任务 ID、模式和状态。 |
| `GET /api/resource-search/jobs/{jobId}` | 仅本人；不存在/过期/重启丢失/他人均 404；QUEUED/RUNNING/SUCCEEDED/FAILED |
| 容量与恢复 | 并发 2、等待 8、缓存 200，满载 429。完成任务在内存保留 15 分钟。显式模式下仅复用本人相同模式、关键词和前序的在途请求，冲突返回 409。 |
| 续查 | 网页选择和翻页携带 `previousJobId`，按本人、模式和最新成功回复核对。磁力候选有效 5 分钟，按片名、年份和季号筛选，每页 10 条。 |
| 前端 | `/resource-search?mode=magnet` 直达磁力。模式切换保留输入，按模式显示和清除历史。标签页保留最近 20 轮，每种模式仅最新回复可操作。轮询失败可续查原任务。 |
| 搜索频率 | `resource.search.rate_limit_per_minute` 默认 5、范围 1–60；资源选择/翻页不计，选影片/重新搜/其他资源计；网页与 QQ bucket 独立 |

抽屉入口游客可见，游客提示登录且不调用 API；详情无资源时跳 `/resource-search?q=<片名>&auto=1`，q 截断 80 字符。GYING 超时 3/20 秒，连接/5xx/429/鉴权失败熔断 30 秒；AUTO/QQ 回退 PanSou，显式 GYING 管理任务如实失败。

### 资料检索与临时分享

登录后提交“考公 行测”“考研 政治”“电子书 猎魔人”或“资料 Python”。任务完成后，`reply` 最多列出 10 个带序号和网盘标签的候选，`links` 为空。只有一项时也要选择。5 分钟内点击候选或用同一接口提交 `{"keyword":"2"}` 选择第 2 项。网盘筛选保留原序号和期限，换题或后端重启后须重新搜索。

选中后只转存该项。目录和自有分享核验通过、清理期限已保存后，返回临时链接、适用的提取码和北京时间到期时间。网页到期撤下链接。若提示尚未核验完成，在候选有效期内重发同一序号可复核原任务。重新输入搜索词只刷新候选。

### 网页搜索：库内资源优先与仅二维码

精确片名先返回已审核/活动/未删除/NORMAL 的库内资源，包含人工资源；同名年份或类型冲突先确认。搜索中文片名时可省略间隔号。同一完整片名有电影和剧集时，即使短片名已有资源，也先列出各版本。快路径只读，不等待来源/验活/转存；明确要求其他资源才进入外部候选。网盘链接可直接打开或复制，提供适用的提取码。磁力链接按版本展示，可复制或调用下载工具。地址不超过 1000 个 UTF-8 字节时可显示二维码。QQ 待上映/TRAILER 也先检查有效库内资源。

## Resource Hub

管理员复核使用 `GET /api/admin/resource-hub/tasks`（taskId、movieId）或 `GET /api/admin/resource-hub/discoveries`（discoveryId、resourceLinkId、movieId、taskId）。参数可选，同时给出时在分页前取交集，保留临时记录隔离。`GET /api/admin/resource-hub/links/{id}/review` 可带 movieId，只读未删除链接的编号、影片、名称、链接状态及检查错误，未命中时 data 为空。

基础 `/api/admin/resource-hub`，完整方法见[路由清单](security/api-inventory.md)。

失败复盘接口：`GET /api/admin/monitoring/transfer-failures`（ADMIN、no-store）。支持 `provider/category/kind/movieId/q/from/to/page/size` 筛选，返回历史失败事件、当前状态、原因分类、网盘/来源/记录类型/日期聚合、采集状态与分页信息。该接口只读，不触发网盘、AI、重试、清理或发布。

本轮候选实现支持 QUARK/XUNLEI/BAIDU；生产部署与真实账号验收记录另见项目状态。`config.driveWorkflows` 按网盘独立配置发现、转存、分享、GYING 发布和 `videoEnabled/torrentEnabled`。夸克、迅雷缺省沿用两类文件均开启，百度缺省两类均关闭；两类都关闭仍可保存配置和采集影片元数据。种子归档只保存小型 `.torrent` 与磁力文本，不触发离线视频下载。字段、兼容和回退见[网盘工作流](cloud-drive-workflows.md)。

`POST transfers/run` 要求 ADMIN，body 为 `{provider:"QUARK"|"XUNLEI"|"BAIDU",limit?:1–20}`，按已保存的阶段与文件类型配置执行一批单盘任务；结果合并 `submitted/skipped/failed/errors`，同批数量不超过 limit。未知 provider、非整数/越界 limit、额外字段、重复键和尾随 JSON 均拒绝；资源中心或该盘转存关闭、两类文件都关闭时返回 409。配置保存、扫码登录完成均不自动执行转存或发布。

| 类别 | 主要相对路径 |
| --- | --- |
| 配置/调度 | GET overview/config/tasks/worker/status；PUT config；POST worker/run-once |
| 元数据 | POST tmdb/metadata-sync、tmdb/metadata-sync/{taskId}/run |
| 发现 | POST discover、discover/{taskId}/run；GET discover/jobs/{jobId}、discoveries |
| 发布/重跑 | POST discoveries/{id}/publish、discoveries/publish、discoveries/{id}/retry-share-publish、discoveries/batch/publish、discoveries/batch/retry-share-publish、discoveries/retry-discovered |
| 校准/频道 | POST discoveries/reconcile（dryRun=true、limit 默认 2000）；discoveries/{id}/qq-channel-post、discoveries/batch/qq-channel-post（runNow=true） |
| 转存 | POST transfers/run、quark/transfers/submit、quark/transfers/{taskId}/submit、baidu/transfers/{taskId}/submit；GET baidu/transfers |
| 百度账号 | GET baidu/session；POST baidu/login（空 body 或 `{}`） |
| 补资源 | GET missing-resources；POST missing-resources/{movieId}/resolve、missing-resources/batch/resolve；source=GYING/PANSOU，批量最多 20 部 |
| 清理 | POST cleanup/duplicate-tmdb、cleanup/mismatched-resources；先 dryRun=true |

发现筛选 `keyword/movieId/taskId/status/source/sortOrder/page/size`。内部 `/api/internal/resource-hub` 的定向 p2p sync、发现发布、双盘任务 run、ingest/health 需内部认证，公网拒绝；百度登录助手新增的两条内部回调使用专属一次性 ticket/nonce，见下文。高频 Worker 的元数据政策与独立队列见[资源中心](resource-hub.md)，不能由旧接口字段推断自动视频消费已启用。

单片手选使用 `discover`、`discoveries/{discoveryResultId}/save-selected` 和 `discover/jobs/{jobId}`。管理员放弃未发草稿用 `POST /api/admin/social-publishing/logs/{logId}/discard-tieba-draft`。详见[发布流与重新核对](social-publishing.md#影片发布流与错误复核)。

### 每日视频转存计划

ADMIN config 的 `weeklyTransferSchedules` 及内部认证的 GET/PUT `/api/internal/resource-hub/gying-video-schedules` 管理相同三类计划。内部 PUT body 为完整 mv/tv/ac 计划数组；间隔1–365天、每来源1–20部，只保存开关/间隔/数量，忽略客户端时间、状态和任务ID。修改间隔或开关后等待完整间隔，不立即发布。默认每天从周榜和首页最近更新各取前5部、按同类mid去重；分来源失败隔离、审计持久化及回退边界见[视频转存手册](metadata-weekly-transfer.md)。

### 重复候选审核与合并

ADMIN 全库扫描仍使用 `POST cleanup/duplicate-tmdb?dryRun=true&limit=100&page=1`，可选参数 `movieId` 按任一侧完整 ID 区分大小写过滤，匹配后先过滤再分页，返回筛选 ID 和筛选后的候选数。候选不等于已确认重复。旧扫描接口拒绝 `dryRun=false`。审核流程见[重复影片合并](duplicate-movie-merge.md)。

| 方法 | 请求与结果 |
| --- | --- |
| POST duplicates/preview | `{pairs:[{fromMovieId,toMovieId}]}`，1–20 对且每个 ID 批次只出现一次；返回 `reviewId/expiresAt/canMerge/items`，逐组列出阻断原因和关联迁移数量 |
| POST duplicates/merge | `{reviewId,idempotencyKey,confirmed:true}`，UUID key；同一管理员、十分钟有效审核和最新快照校验；全批事务，成功返回 `status/merged/items/replayed` |
| GET duplicates/history?limit=20 | 仅当前管理员审核历史，包含审核 ID、状态和创建/完成时间 |

`fromMovieId` 是归并后软删除的记录，`toMovieId` 是保留记录。已成功审核可用同 key 幂等回读；超时、状态变化或关联变化须重新预览。响应未知时保留原 review/key，不创建另一批重复提交。

### 百度未知种子任务待审

ADMIN `POST baidu/backfill/defer-unknown` 接受精确 `{taskId,childId,revision}`。仅将当前 UNKNOWN 子任务的来源身份、资源选择、原 payload SHA、操作者和时间记入父任务待审历史并推进游标，原子任务保持。状态或租约已变返回 409。状态接口追加 `revision/deferredCount/deferredItems`，列表最多返回最近 20 条；可在自动补全暂停时执行，操作保持原自动开关。同片未决提交仍阻止新上传。

### 百度专用账号扫码登录与网盘备用账号

备用账号接口为 `GET /api/admin/resource-hub/backup-accounts/{xunlei|baidu}/{slot}`，`slot` 为 1–3。ADMIN 通过 `PUT …/xunlei/{slot}`（`{authorization}`）保存迅雷备用凭证，通过 `POST …/baidu/{slot}/login`（空请求或 `{}`）请求独立扫码。响应只含状态；备用凭证与主账号独立，保存和扫码均不会启用备用账号。

`GET baidu/session` 和 `POST baidu/login` 要求 ADMIN，统一返回 `ApiResponse.data`：`configured`、`state`、`ticketId`、`expiresAt`、`accountName`、`lastValidatedAt`、`failureCode`。时间为毫秒时间戳，未设置字段为 null；state 为 DISCONNECTED/PENDING/WAITING_SCAN/CONNECTED/FAILED/EXPIRED。`accountName` 脱敏，返回值不含 Cookie、密码、二维码材料或 nonce。`configured` 只表示已保存会话元数据，实际云盘任务仍会校验账号和会话有效性。

页面首次进入只读状态。管理员点击扫码后，由运行服务的电脑打开百度官方登录窗口；有效期 10 分钟，页面仅在 PENDING/WAITING_SCAN 且未过期时每 5 秒查询。失败、过期、离开页面后停止自动轮询；连接成功只刷新账号配置状态，不改文件类型或阶段开关。`POST baidu/login` 只接受空 body 或空对象；额外字段、重复键、尾随 JSON 均拒绝。

宿主助手回调 `POST /api/internal/resource-hub/baidu/login-state` 和 `POST /api/internal/resource-hub/baidu/session`，由服务验证 ticket/nonce、时效、状态和一次性导入约束；助手不持有管理员 JWT。会话加密保存，公共接口不导出凭据。这两条路由不通过公网 nginx 暴露，不能用管理员页面的静态 guard 检查替代内部边界的动态验收。

`GET baidu/transfers` 返回分页任务，隐藏 request/response payload 和 leaseOwner；`POST baidu/transfers/{taskId}/submit` 为显式单任务重试。百度转存先确认目的文件与大小、再核对自有分享可用性，之后才写入可发布的资源。百度种子归档保持 TORRENT 类型和独立目录；文件、转存、分享或账号关闭时保留任务与重试预算。分享提交结果不确定时只查询已有分享，不再次创建；没有真实百度账号、转存或发布验收时，不宣称本轮候选已通过上线验证。

### GYING 自动目录独立暂停

`PUT /api/admin/resource-hub/gying/sources/{source}/pause` 要求 ADMIN；source 精确为 `HITS_MOVIE/HITS_TV/HITS_ANIME/CSCORE_MOVIE/CSCORE_TV/CSCORE_ANIME`。body 必须仅有一个布尔字段 `{ "paused": true|false }`；缺失、null、非对象、重复键、尾随 JSON、额外字段、非布尔值或未知/小写来源均 400，认证在参数校验前执行。成功返回 `{code:"OK",message:"OK",data:{source,paused}}`。

只写对应 `resource.hub.gying.auto_sync_paused.{source}`。GET config 和 overview.config 的 `gyingAutoSyncPausedSources` 返回六个标记，缺键 false，读取不创建暂停行。接口不重写其他五标记、总开关、范围或任务游标。Worker 保留暂停目录的待执行自动 RANGE 任务；进行中的批次正常结束，进度显示 PAUSED 不改数据库任务状态。手动单页、TMDB、单条重试及独立周榜沿用各自契约。

本站 TMDB 七来源保留现有 `1–500` 页码验证、范围和游标。TMDB [通用错误码22](https://developer.themoviedb.org/docs/errors) 写明 1–500；[官方论坛](https://www.themoviedb.org/talk/668b027390c809787099e77d) 的可见索引摘要区分普通列表/Discover 500 与 Trending 1000。本轮不扩展 Trending，只核论坛索引摘要，未真实请求第 501/1000 页。官方响应的 `total_pages` 历史示例不是当前目录规模，也不能单独作为接口可请求上限；不新增 GYING 50 页限制。

## GYING

基础 `/api/admin/gying-source`；所有写操作有实际副作用，ensure 不都等于纯元数据。

- GET/PUT account 只公开配置状态、切换运行时账号；GET candidates/recent、trailers、catalog；异步 GET jobs/{jobId}。
- POST recent/ensure：`{typeCode,mid}` 数组最多 60；movies/{typeCode}/{mid}/ensure、trailers/ensure、catalog/ensure、ingest 等见清单。
- POST published-resources/check、repair、sync；sync 按 source_id/URL 去重。repair-by-ids 接受最多 100 个 panlist.id，只修当前账号精确且明确 INVALID 项。
- POST movies/{movieId}/metadata/sync：严格匹配 canonical，补双源身份/季号，不导入资源；poster/repair：GYING 本季优先，TMDB 本季回退。
- POST posters/repair：无 body 补缺（limit 默认 50、最多 100）；`{movieIds,refreshExisting}` 最多 100，刷新已有必须显式 1–100 ID，空选择不扩成全库。
- POST movies/{movieId}/seasons/ensure：异步；GYING `includeResources=false`，TMDB 唯一真实季/官方合集回退。仅有效已审核 NORMAL 合集的明确季范围复用 URL/提取码；单季/未知/失效/fid 不扩散，不转存、不额外外发。电影续集仅元数据。mode=METADATA_AND_EXISTING_COLLECTION 或 METADATA_ONLY_COLLECTION；status=COMPLETED/PARTIAL/SKIPPED，返回 created/refreshed/bound/missingSeasons/warnings/items，新增绑定来源 COLLECTION_BINDING。

source 内部搜索 `/search`、目录 `/catalog`、BT `/bt/{btId}` 与认证 `/torrent-file/{typeCode}/{mid}/{btRef}` 见[P2P](gying-p2p-collection.md)。GYING 网盘外发固定 `POST /res/pan/add`，`binds[0][dir]=mv|tv|ac`、`binds[0][id]=外部影片ID`，不拼进路径。

### 网站与 QQ 共用的拒绝关键词

基础词库 `backend/src/main/resources/moderation/search-blocklist.txt`：普通归一化子串、`@token` 英文边界；`qq.bot.blocked_keywords` 动态追加，空值不关闭基础库。NFKC/大小写/空白/标点/零宽归一化；入口、名称、旧选择/翻页/切换均复查，拒绝清上下文。仍需人工审核，不能保证识别全部伪装。

## QQ 自动化

- `/api/qq-bot/health` 仅最小存活；search-reply/onebot 需 Authorization 或 X-QQ-Bot-Token 头，不能用旧 query token。keyword/userKey 最多100字符，userKey 保留5分钟上下文；公网均拒绝。onebot 历史兼容，NapCat已停用。
- `/movie`、`/search`、搜/找（含无空格）先回进度，再给影片候选；选影片只导元数据并给最多 10 个资源，夸克优先；仅选单资源序号才按 provider 转存并返回最终自有分享。不支持“夸克10”批量；失效/无视频/平台拦截保留候选供另选。
- QQ 群的新搜索需要 @机器人。被 @ 后可直接发片名，或使用“搜/找 片名”。未 @ 的普通闲聊和新搜索静默返回；已有有效候选上下文可不 @ 回复序号、网盘筛选或翻页。资料检索使用显式“考公/考研/电子书/资料 关键词”命令。资料先列出夸克或百度候选，5 分钟内可直接回复序号，选中后才转存并核验[自有临时分享](#资料检索与临时分享)。光鸭暂停新候选和新转存，既有任务保留恢复与清理。
- 管理员中台只读接口 `GET /api/admin/automation/overview` 返回六类状态计数、最近事件和巡检快照。`GET /api/admin/automation/events` 与总览都支持 `domain`、`status`、`limit`（1–100，默认 50），筛选只影响事件。资源链接按 `link_status` 统计，排除软删除，空状态归入 `UNKNOWN`。
- `GET /api/admin/automation/movies?q=…` 搜索有效影片，支持精确 ID、片名、别名和系列名，最多 15 条。未命中返回空数组。读取发布流使用 `GET /api/admin/automation/flow?movieId=…`，返回影片 ID、可用片名与按时间倒序的事件及各目标操作或阻断原因。未知影片返回 404。每类最多 30 条，任一类超限时 `truncated=true`。无事件不能证明从未发布。
- 自动化总览返回 `tiebaFollowUp`，最多 5 条最近的贴吧 PENDING、PREPARE_FAILED 或 UNKNOWN 记录。可执行操作以影片发布流重新计算的 `choice` 为准。
- 管理员通过 `POST /api/resources/admin` 录入的 `ADMIN_MANUAL` 网盘分享可直接用于单片操作，免转存，允许 `auto_collected=0` 或 `validated_at` 为空。微博操作为 `SEND_OWNED`，贴吧操作为 `SEND`。限已审核、启用、未删除、状态正常、无举报或检查错误的分享，网盘与正式 HTTPS 链接须匹配。旧手工发现及重试不再转存。
- 贴吧结案保留 `FAILED`。日志的 `queue.resolution` 为 `TIEBA_NOT_POSTED`（人工核实未发出）或 `TIEBA_DRAFT_DISCARDED`（放弃草稿）。目标启用且该片只有一条已结记录时，发布流返回 `kind=BLOCKED`、对应的 `reason` 和原 `logId`。关联事件的 `retryBlockedReason` 使用同一码，`retryEligible=false`、`failureCode=null`。
- `POST /api/admin/automation/action` 需要 `movieId`、完整的 `choice`、`confirmed=true`。贴吧发帖还需 `confirmedForum`，`REVIEW_TIEBA` 另需人工核实未发且不在审核并传 `confirmedNotPosted=true`。执行前重查版本、资源、目标与历史，发生变化时刷新后再确认。只有 POSTED 表示发帖成功。
- GYING 单次手动同步选项 `SYNC_ONCE` 另需 `confirmedManualSync=true`，不变更自动配置。接收后返回 `SYNCING` 与 `jobId`，用 `GET /api/admin/automation/gying-sync/{jobId}` 查询。同片同时只执行一项。`SYNCED` 表示已核验，`SHARED_RESOURCE` 表示保护原资源，`UNKNOWN` 或 `UNCONFIRMED` 先人工核对。发布流的 `gyingSyncId` 和 `gyingReceipt` 分别表示进行中的任务和历史核验回执。
- `CHECK_TIEBA_LINK` 仅复检原网盘分享和可见视频，无需输入吧名，不建任务或发帖。返回 `CHECKED` 或 `CHECK_FAILED`。复检通过后另行确认发送。贴吧发送前的 `SHARE_UNAVAILABLE` 表示分享失效或无可用视频，`SHARE_CHECK_FAILED` 表示检查未获确认。进入草稿准备后、实际提交前拦截记为 `PREPARE_FAILED`。
- `POST /api/admin/automation/health/check` 手动检查网盘及平台，30 秒内复用快照，不触发告警和链接维护。
- `GET /api/admin/automation/events/{domain}/{id}` 返回所选事件和按时间排列的关联记录，优先按任务或资源 ID 关联，无共享强关联字段时按影片 ID 查找。超过 100 条保留所选事件与最近 99 条，`truncated=true`。重试资格仅提示，实际操作由服务端按目标重新校验。[账号巡检](social-publishing.md#账号巡检与告警)
- 失败的夸克资源发现事件可带 `directoryReview`。仅有 `reason` 表示缺少当次快照。完整快照另含 `visited`、`directoryLimit`、`depthLimit`、`complete`、`candidates` 和 `ai`，详见[目录复核](social-publishing.md#夸克目录复核)。
- 管理员 `GET /api/admin/qq-automation/gying-push/preview` 返回开关、映射检查与每群脱敏内容和上次回执状态，不触发推送。`PUT /api/admin/qq-automation/config` 的 `botGyingPushEnabled` 默认关闭。启用后向已保存的推荐群主动发送，见[推送规则](social-publishing.md#gying-发布成功后推送到群)。
- `/api/admin/qq-automation` 管理 overview/config/bot-searches/channel-posts；每日推荐属于 backend，模板/目标/官方权限先核对。`POST /api/admin/qq-automation/daily-recommendation/run` 会真实发送，必须核对目标、官方主动消息权限及当前授权。
- 模板变量 `title/year/genres/rating/summary/resources/detailUrl`；默认不含 localhost 详情地址。原频道 CLI 与独立发布器分开。[发布规则](social-publishing.md)。

## 多平台发布

基础 `/api/admin/social-publishing`：overview、QQ 账号扫码/状态/删除、微博 login/status、targets CRUD、publish-next、logs/retry，全部完整路径见清单。

- `overview` 的 `legacyQqPaused` 表示旧频道开关和队列同时满足切换条件。批量和自动发布跳过未满足条件的 QQ 目标，单目标手动发布仍可出站。[切换限制](social-publishing.md#qq-频道切换)
- 管理员 `POST tieba/login` 启动百度 passport/Tieba 官方扫码，`GET tieba/login-status` 轮询状态。二维码响应 `Cache-Control: no-store`，扫码本身不等于授权，只有贴吧页面明确登录才返回 `AUTHORIZED`。登录不会自动启用发帖，发帖开关仍由目标配置控制。
- 管理员 `POST targets/{id}/confirm-tieba` 传入 `{"confirmedForum":"目标吧名"}`，确认后会实际发帖。每次只向已启用、账号为 default 且在允许名单内的指定吧发送。`overview` 的 `publisher.tieba.forums` 提供各吧独立的就绪状态。定时同步支持每批 1 至 3 条，间隔固定为 3600 秒。普通 publish-next、批量和通用日志重试仍禁用贴吧。[多吧限制](social-publishing.md#贴吧多目标发布)
- 微博自有资源入口为 `GET targets/{id}/weibo-owned-preview` 和 `POST targets/{id}/weibo-owned/{resourceId}`。前者只读并返回脱敏主机，后者重新核对指定资源 ID，只有明确 `POSTED` 才代表成功。预览支持 `GYING_PUBLISHED` 和 `ADMIN_MANUAL`，普通自动候选仍限 `RESOURCE_HUB`。站内资源确认须由管理员逐条操作。
- 其他平台普通 retry 仅限 PENDING/PREPARE_FAILED 且目标存在并启用。POSTED、UNKNOWN 等均返回 409 并保留原状态。内部 publisher `POST /posts/{logId}` 受 `X-Internal-Token` 保护，POSTED 返回已有结果。HTTP 200 仍可能是 ok=false/status=UNKNOWN。runNow=false 仍可写队列，空目标数组遍历全部符合条件的启用目标。账号删除会删凭据并停目标、保留日志。[状态与回滚](social-publishing.md)
- 发布器内部 `POST /resources/{id}/check-share` 仅接收正整数资源 ID，使用 `X-Internal-Token` 认证。结果含 `resourceId`、`movieId`、`provider`、`urlHash` 和 `status`（`AVAILABLE` / `UNAVAILABLE` / `INDETERMINATE`）。迅雷通过后端内部 `POST /api/internal/resource-hub/resources/{id}/check-xunlei` 只读核验。

## 认证与账号

| 接口（基础 `/api/auth`） | 契约 |
| --- | --- |
| POST login | 用户名优先，未命中且含 @ 再按小写邮箱；5 分钟 10 次；返回 JWT |
| GET registration-policy；POST email-code/register | 注册策略/邀请码；用户名 3–50 且无 @；邮箱码 60 秒冷却、IP 每小时 10 次；密码至少 12 字符且最多 72 UTF-8 字节 |
| PUT profile | nickname 1–20 码点、无控制字符；空白旧昵称展示回退用户名；用户名不可自行改 |
| POST reset-password/code；POST reset-password | 登录用户绑定邮箱发码，返掩码邮箱；`{password,emailCode}` 校验后吊销全部设备；缺邮箱/无效码 400 |
| POST email/code；PUT email | `{email}` 发码、`{email,emailCode}` 更换；90 天冷却 429、重复 409、相同 400；返更新时间/可改时间 |
| GET me/devices；DELETE devices/{id} | 本人资料/设备；me 包含昵称/邮箱/冷却时间/emailVerificationEnabled |

验证码 register/reset-password/change-email 独立前缀、均 5 分钟。邮件服务未配置时当前代码 `emailVerificationEnabled=false`，验证码验证直接放行；部署需核对策略。

## 后台监控

ADMIN、no-store；直接 JSON。overview 今日/14 天、date/timeZone；请求/4xx/5xx 只计 event_type=API，页面浏览另计、访客按 PAGE_VIEW 的 visitor_hash 去重。

`GET /api/admin/monitoring/logs`：type=access/searches/resourceOperations/qqSearches/socialPosts 时返 `{records,total,page,size,pages}`；省略 type 兼容旧多数组。q ≤100 为字面子串（%/_/! 不扩通配）、size 1–100、超页钳制、空页 1；非法 type/status 400。status=all/success/failure，发布另有 pending/attention。访问日志实际 IP/UA（UA ≤1024 码点），旧值 null，禁止伪造头回填；字段契约见[数据库](database.md#5-访问日志客户端身份)，原[身份验收](history/releases.md#earlier-releases)保留历史范围。hot-searches?date&limit 指定日 Redis 回退 SQL。

发布摘要 POSTED/FAILED+PREPARE_FAILED/PENDING+PREPARING+PUBLISHING/UNKNOWN 分开；成功率只除已发布+失败。资源数量按可见内容：DISK、MAGNET/TORRENT（含网盘种子归档）、ONLINE、未知分别计，保留 0 和 >99。

## 其他管理接口

- `/api/admin/users`：分页 keyword 匹配用户名/昵称/邮箱；POST `{username,email,password,role}`，role 仅 USER/PUBLISHER、默认 USER，独立注册策略；201，重复 409、非法 400、鉴权 401/403。
- PUT users/{id}：昵称 1–20、用户名 3–50、规范邮箱唯一；USER/PUBLISHER、不能改本人角色。password：重置后吊销全部设备，返 sessionsRevoked/self。enabled/role/impersonate 等见清单，不能从摘要推断无副作用。
- GET config：未配置搜索/评论频率只返虚拟默认 5；PUT config/{key} 为 text/plain，搜索 1–60、评论 1–120，非法 400、缺键保存时新增。
- 评论/举报/邀请管理路径见静态清单。

## AI 片库助手

`/api/ai/**` 网站 JWT，游客 401；确定性检索/推荐独立于模型。接口响应不含模型名称。

| 接口 | 契约 |
| --- | --- |
| GET status | available/busy、catalogAvailable=true |
| POST query；GET jobs/{id} | message 1–1000；history ≤8 条、偶数且 user/assistant 交替，总预算 10000 字符；可选 requestKey/previousJobId，未知字段 400；直接结果 200 SUCCEEDED，模型队列 202；6 次/分钟、任务仅本人 |
| DELETE jobs/{id} | 取消本人模型任务，终态 FAILED；跨用户 404，旧回执拒绝；当前生产已部署，网页 Abort 不自动调用取消 |
| GET search | keyword 1–60；page/size 默认 1/20、size 1–30、有效页钳制；kind=search；30 次/分钟 |
| GET natural-search | query 1–1000、同分页与搜索 bucket；kind=natural_search、filters/indexVersion/catalogTruncated；非法范围/时长 400，空 total=0/pages=0/page=1 |
| GET recommendations | 本人收藏/90 天衰减浏览，最多 12、featureVersion；10 次/分钟；排除收藏/已看、冷启动保留 |
| POST views | 仅 `{movieId}`，1–64字母数字下划线连字符，额外字段400；30次/分钟，30分钟SQL去重（无唯一约束）；返ok/recorded |

自然搜索执行已识别类型/分类/年份范围/评分/最长分钟/排除类型/有限主创地区语言；近几年=当前年起五个日历年，高分≥8，评分取存量最大值；缺失/单集时长不通过最大时长。ICU/BM25+有限主题扩展，片库快照 TTL 60 秒/最多 50000、达到上限标注截断，返回原文片段/理由，不保证任意口语理解。[实现与评测边界](ai-architecture.md#4-bm25embedding-与融合)。

query 可选 `requestKey` 为本人直接结果/模型队列提供保留窗口内幂等，8–64 位字母数字下划线连字符；同键换内容 409。`previousJobId` 只引用本人尚未过期的成功任务，由服务端建立候选和计划上下文，失效/跨用户 404。仅明确片名与简单泛推荐直接返回，复杂条件/联网/追问进入结构化研究。内部固定 `/api/internal/ai/catalog/query` 受桥接认证；网站任务另核 job/lease，受控本机直连可空任务上下文。接口及模型均不能执行任意 SQL/URL。

生产已启用加密队列/回执、续期租约和有界 attempt；不配置状态文件的环境仍只有内存状态。取消、幂等/恢复及保留期限见[执行可靠性](ai-architecture.md#7-租约回执与恢复)，分流与研究见[AI架构](ai-architecture.md)。

内部 `POST /api/internal/ai/poll` 只接受 `{appliedVersion:非负整数}` 与既有桥接令牌，最多一个等待请求、最长12秒；任务/配置变化提前唤醒。配置变化先返回配置，确认版本后才领取任务；超时刷新在线确认，旧claim/model-settings保留兼容。公网nginx拒绝该路由。现役Agent已使用此协议及Keep-Alive，空闲不再单独heartbeat/settings；任务期间仍独立续租。
