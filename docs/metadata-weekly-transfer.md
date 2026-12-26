# 元数据采集与每日视频转存

[当前配置](current-project-status.md#当前采集配置) · [Resource Hub](resource-hub.md) · [网盘工作流](cloud-drive-workflows.md) · [来源研究](evaluation/metadata-update-watch-20261115/sources/metadata-sources-research.md)

## 元数据增量

| 来源 | 现役策略 |
| --- | --- |
| TMDB | RANGE全量采集，热门电影/热门剧/即将上映电影范围100–150页；每12小时轮询一个来源，三个来源轮换，单来源约每36小时轮到一次 |
| GYING | RANGE全量采集，TIME电影/剧集/动漫范围1–2页；每12小时轮询一个来源，三个来源轮换，单来源约每36小时轮到一次 |
| TVmaze | 剧集变更ID/时间戳，3小时/最多10次详情；12月26日最新观测：83条待处理、16条延后；最近一轮处理3条、失败4条、跳过289条，已重试耗尽的候选会使该轮标记失败，但后续轮次继续处理 |
| TMDB→GYING | 新元数据同事务保存独立资源意图，按名称、类型、年份、季数与唯一canonical严格匹配；每24小时10次资源尝试，单项3次、失败至少24小时再试 |

Worker每60秒检查到期。TMDB和GYING各自全局至少间隔12小时才创建下一条范围任务，三个来源轮换，因此同一来源约每36小时轮到一次。GYING用持久化完成凭证跳过已完成项目；TMDB此处是RANGE模式，仍对当前页条目请求详情并更新时间。TMDB三来源、每来源51页，按每12小时轮询一项估算完整巡回约76.5天。GYING每页48条、每任务最多20条，三来源、每来源两页，按每页约三项估算完整巡回约9天。Worker完成范围后会回到起点继续循环。TMDB RANGE每轮仍会请求详情并更新时间，未变化内容也可能重复写入。榜单排序/热度/评分变化不重抓详情，仅集数/清晰度/资源变化仍需手动刷新。请求页数上限或前2页重复不代表上游全库已采完。

TVmaze使用精确IMDb/TVDB→TMDB剧集身份，不近似猜片；保留已有中文/人工资料，记录上游版本、来源和CC BY-SA 4.0署名。只补元数据，不自动排视频转存。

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

11月15日TMDB/GYING首轮各10详情成功；11月19日TVmaze首轮9关联/1候选/0失败、现役6小时配置已验。真实6小时轮次、后续新TMDB资源上传和长期积压待自然观测。应用回退暂停相应写入并保留当前SQL、游标、身份/上传检查点；旧Worker兼容性先核，不清队列或恢复旧dump。
