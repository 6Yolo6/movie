# 元数据采集与每日视频转存

[当前配置](current-project-status.md#当前采集配置) · [Resource Hub](resource-hub.md) · [网盘工作流](cloud-drive-workflows.md) · [来源研究](evaluation/metadata-update-watch-20261115/sources/metadata-sources-research.md)

## 元数据采集

| 来源 | 采集策略 |
| --- | --- |
| TMDB | RANGE 按所选榜单、页码和页内偏移续采。自动任务最多扫描20条。配置起始页超过上游实测末页时记录空范围，24小时后才可复查该榜单 |
| GYING | RANGE 按所选榜单和页内偏移续采，每批最多20条。以完成凭证跳过已完成条目，部分失败有独立单条重试 |
| TVmaze | 从剧集变更源按 ID 和版本续采。新轮需同时满足排队间隔、实际详情预算起点和上游 `Retry-After` 时间 |
| TMDB→GYING | 新元数据同事务保存独立资源意图，按名称、类型、年份、季数与唯一canonical严格匹配；每24小时10次资源尝试，单项3次、失败至少24小时再试 |

Worker 按各平台的间隔轮换所选榜单，完成配置范围后从起始位置续采。TMDB 最近7天内已确认并完成同步的记录跳过详情请求，确认时间超出窗口后仍可能重新请求详情。RANGE 的轮询数、详情尝试数、已处理数和新建片库记录数分别统计。仅检查更新的 UPDATES 模式另用列表语义去重。现役配置见[当前配置](current-project-status.md#当前采集配置)，两种模式见[Resource Hub](resource-hub.md#元数据页码范围与断点续采)。

TVmaze 依据精确 IMDb/TVDB→TMDB 剧集身份补充元数据，保留已有中文及人工资料，记录上游版本、来源和 CC BY-SA 4.0 署名。新发现首播年份冲突进入延后复核，已有身份冲突沿原重试流程处理。管理页分别显示本轮失败、待处理、延后、其中需年份复核的数量、耗尽重试和覆盖缺口。耗尽重试仍留在待处理统计，本轮任务以本轮结果判定状态。

GYING元数据沿可信来源读取resources并保存P2P，种子下载/上传由归档任务完成；TMDB新增资源跟进也复用该链路，资源失败不重抓元数据。P2P_ARCHIVE只上传磁力文本/种子，不启动BT视频下载；旧视频、发现/发布队列不因Worker启用而恢复。ARCHIVE_QUEUED只表示入队，云端成功需独立任务结果。

## 三类每日视频转存

| 参数 | 约束 |
| --- | --- |
| 来源 | 三个本周热门榜 /hits/mv/week、/hits/tv/week、/hits/ac/week，以及首页“最近更新”；周榜缺失/错类型/非week失败，不回退综合榜 |
| enabled | 电影/剧集/动漫独立，默认true；受Resource Hub/Worker及对应网盘阶段控制 |
| intervalDays | 默认1天，范围1–365；现役频率见状态手册 |
| maxItems | 默认每来源各5部，范围1–20；同类周榜与最近更新按mid去重，默认每类最多10部、三类最多30部 |
| 时间 | 初始化/改频率或开关等待完整间隔；改数量不改下次时间 |

副作用前持久化nextRunAt及审计任务，每次最多领一类，失败/中断不每分钟重放。两个来源独立处理，一个来源失败不阻断另一个；整批保留失败状态及分来源结果。最近更新先读取首页完整有界列表，再筛选类型和前N部，不为未选影片补详情。当前使用单实例锁，多实例需DB租约。优先复用自有分享，夸克即时执行不登记每日追更，不自动排PanSou fallback。已有quark-auto-save追更独立运行，本页不改其周期，也不恢复停用的旧追更。

ADMIN config GET/PUT的weeklyTransferSchedules须完整包含mv/tv/ac；客户端运行时间、状态和任务ID忽略。受既有内部令牌保护的GET/PUT `/api/internal/resource-hub/gying-video-schedules` 复用相同校验和保存机制，仅管理这三类计划，不设置账号或其他Worker开关。sys_config键resource.hub.gying.weekly_transfer_schedules及任务WEEKLY_TRANSFER/GYING_WEEKLY保留兼容命名，不由普通Worker消费；审计payload记录intervalDays、maxItemsPerSource、来源和逐片结果。source认证GET /weekly-popular?typeCode=mv&limit=5及GET /recent?limit=100。

## 保存与历史清理

迅雷视频保存到配置根下的影片/来源子目录，逐文件确认完整预期集合与目标父目录；部分/不同视频失败，计划和文件ID持久保存，失败保留WAITING_SHARE。仅移动本轮尚未落位文件，不重转存；未知结果先远端核对。

历史目录、追更和已发布文件不批量清理。迁移前核ID/父目录/分享、保存清单并按批准小批执行。旧目录容量和失败流水从[Git原文](history/README.md#git-history)追溯，不能作为今天删除依据。

## 验收与回退

12月5日每日计划与最近更新已上线，三类频率、下次执行时间、自有流程及账号保持见[状态](current-project-status.md#当前采集配置)；定向测试、真实来源及入口通过不等于首轮视频已发布。应用回退保留现有配置和审计，旧版本仍按保存间隔执行周榜，但不包含最近更新；如需停止副作用，先关闭对应计划，不恢复历史队列。

10月5日三周榜真实GET及本机入口通过，实际首轮/完整公网与真实视频转存未全验；初次预计10月12日已过，仍按待验记录处理。[发布台账](history/releases.md#metadata-weekly-20261005)保留原检查点/回退边界。

11月15日 TMDB/GYING 在 UPDATES 模式下首轮各10次详情成功。11月19日 TVmaze 在当时的6小时配置下首轮9项关联、1项候选、0项失败。12月27日 RANGE 任务及新版 TVmaze 验收见[发布台账](history/releases.md#近期交付)。应用回退前暂停相应写入并核对旧 Worker 对游标、身份和上传检查点的兼容性，保留现有任务和数据。
