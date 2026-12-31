# 多平台发布与重试运维

[API](api.md#多平台发布) · [部署](deployment.md) · [现状](current-project-status.md) · [完整旧说明](history/README.md#git-history)

## 1. 服务边界

独立服务 `social-publisher` 负责 QQ 频道、微博和灰度贴吧。三平台使用各自的账号卷，共用发布目标与日志。backend QQBot/OpenClaw 负责群搜索和每日推荐。原频道的宿主 tencent-channel-cli/bridge 独立维护。NapCat 保持停用。

### QQ 频道切换

新频道以 `social-publisher` 为发布入口。切换前应先核实新账号、目标和发帖权限，再经授权暂停旧调度并核实旧队列。仅当 `qq.channel.auto_post.enabled` 显式为 false，且旧日志没有 PENDING、PREPARING、PUBLISHING 或 UNKNOWN 时，才允许启用新 QQ 自动计划、批量处理或执行自动批次。管理员单目标手动发布仍可出站。该判断仅读取数据库开关与队列，不检查或停用 Windows 任务，不保证跨两套日志去重。任务与开关应分别核验。恢复旧调度前应核实新旧任务和队列，按授权恢复数据库开关与 Windows 任务 `GYing QQ Channel Auto Post`。参见[当前运行状态](current-project-status.md)。

## 2. 状态机与重试边界

在管理页的“多平台发布”中点击“发下一条”，系统先查该目标可安全处理的待发或准备失败记录。无此类记录时，才从 `RESOURCE_HUB` 中按影片选择有效资源，排除该目标已有受保护记录的影片。`GYING_PUBLISHED` 等其他来源不参与选片。没有候选时返回 `SKIPPED`，不会新建待发记录。发布目标区保留本页上一次请求的结果。批量汇总将准备失败、处理中和待核对分别计数，遇到未知结果先到平台核对。

同一 `social_post_log.id` 有外发保护，同片跨版本仍可能出现重复。

| 状态 | 含义 / 管理普通retry |
| --- | --- |
| PENDING | 未认领；允许且目标存在/启用 |
| PREPARE_FAILED | 确认发送前失败，或微博明确认证拒绝且无外部结果；同上 |
| PREPARING | 认领准备；拒绝，崩溃不自动释放 |
| PUBLISHING | 外发前持久状态；拒绝，超时不证明未发 |
| UNKNOWN | 发送/回执/记账不明；拒绝，先核远端 |
| POSTED | 已确认；管理拒绝，查看结果 |
| 历史FAILED/空/未知 | 无证据未发；拒绝/保审计 |

### 不同入口，不同响应

管理logs/{id}/retry除前两态均409（含POSTED），不重置；内部posts/{logId}条件UPDATE唯一认领，POSTED返已有。PENDING/PREPARE_FAILED→PREPARING→持久PUBLISHING→外发→POSTED；边界后错误UNKNOWN，DB失败可留在途，回执丢失可能已POSTED，不能覆盖。HTTP200可能ok=false/status=UNKNOWN，须业务/审计/获批远端核验。无租约过期/批量重置，不能新建另一任务规避阻断。

### 登录恢复与身份验证

微博在发送前用实际会话读取side/cards，并用feed/allGroups检查明确的身份验证限制。登录失效保留PREPARE_FAILED及`[WEIBO_AUTH_REQUIRED]`标记；只有确定未接受的认证拒绝可从发送边界回到安全失败态。网络超时、不明403/回执/风控和历史通用UNKNOWN不能据此重放。重新登录后启用自动目标可在同日按原批次/间隔恢复同一安全记录；优先已排队的日志，失败即停止批次。身份验证提示需要用户在微博处理，不能靠重新登录盲发。

内部认证`GET /accounts/weibo/session-status`提供脱敏会话更新时间；实际发帖前还要执行只读预检，健康配置不能当远端账号权限证明。当前候选/实机与尚未部署范围见[11月1日修复](evaluation/publishing-recovery-20261101/README.md)。

### 微博配图

QQ、微博与贴吧共用海报准备逻辑。下载不跟随重定向，输入最多 15 MiB、3200 万像素，等比缩至 1200×1600 以内并转为 JPEG。微博在登录及权限预检通过后上传图片，取得有效 `pic.pid` 后才进入 PUBLISHING 并带 `pic_id` 提交正文。无海报可走文本流程。有图时准备或上传失败会停止，发出后缺少可验证的帖子回执则保留 UNKNOWN。临时图片用后清理。

### 贴吧单目标灰度

新版 /c/c/thread/add_pc 和旧版 /f/commit/thread/add 只接受贴吧同源 POST 的成功回执和有效主题 ID。提交前编辑器或海报准备超时提示尚未提交。已进入提交阶段后结果未知时，按尝试时间核对指定吧、账号贴子及审核通知。未找到标题不能单独作为重试依据。

- `TIEBA_ENABLED` 默认 false。独立 Chromium 目录预期为 `/data/tieba-accounts/default`，根目录由 `TIEBA_ACCOUNTS_ROOT` 指定，账号固定为 `default`。`/admin/automation` 已接入百度 passport/Tieba 官方来源的扫码登录弹窗，使用独立持久化 profile 和统一占用锁，不读取 Edge Cookie，也不要求粘贴密码、Cookie 或 Token。扫码本身不会授权，只有回到贴吧根页面并确认明确登录状态才返回 `AUTHORIZED`。新版首页需同时确认同源个人入口和同一可见账户菜单中的“个人主页 / 账号设置 / 退出登录”，旧版 `PageData.user.is_login` 仍兼容。已有 profile 会先只读检查，重启后无需无故重扫。贴吧 403、安全验证、验证码、非官方来源、过期二维码和未确认状态均安全失败并清理二维码/上下文。登录成功仍不会自动开启发帖。生产独立卷权限已核对为 0700，备份和恢复覆盖仍待核实。
- 手动发布需逐次确认目标吧名，定时发布每天一条。账号登录、目标吧及编辑权限均须通过，标题不超过 30 个字符，正文不超过 2000 个字符。图片和草稿在提交前准备。已发一条后至少间隔一小时，有在途或 UNKNOWN 时阻断。验证码、风控或网络超时需人工核实，不自动补发。
- 在自动化中台 → 多平台发布 → 目标列表打开“贴吧发布”和“每日定时”，设置发布时间后保存。停用时可以先保存计划。普通 publish-next、批量和通用日志重试仍跳过贴吧。新版吧页核对账户菜单、吧名与编辑权限。

- 新版配图使用正文工具栏“图片”的文件选择器。只有同源 POST 上传成功、返回图片编号、正文成图加载完成且文字与原始段落一致才可提交。隐藏的视频封面和上传中的临时图都不算成图。若提示尚未提交，检查具体失败阶段，修复后通过目标“发下一条”再次确认原记录。
- 账号就绪和能否发布分开判断。内部认证 `GET /health` 的 `tieba.publication` 每次实时查库。只有 `CLEAR` 放行，`COOLDOWN` 给出剩余秒数，`PREPARING`、`PUBLISHING`、`UNKNOWN` 给出阻塞日志编号。入队前、认领后各查一次，未知结果不会自动到期。
- 确认某次尝试未发出且决定放弃该条时，运维可在发布器内部调用经认证的 `POST /posts/{logId}/confirm-tieba-not-posted`，传 `targetId`、`confirmedForum`、`expectedUpdatedAt`（库内原时间，格式 `yyyy-MM-dd HH:mm:ss`）及 `confirmedNotPosted=true`。仅限匹配的默认账号、指定吧、无回执且仍为 UNKNOWN 的原记录。成功后以 `FAILED` 和 `[TIEBA_NOT_POSTED]` 保留核实前时间与原因，不补发、不重置当日计划、不新增冷却，同目标同片继续去重。409 时重新核实原记录。

### 每日同步

微博和贴吧各自到点运行，先处理可恢复队列。选新片时优先上次运行以来经 GYING 回读确认的发布和修复记录（首次取最近 24 小时），其余按影片 updated_at 倒序。仅选通过审核、有效且已验证的 RESOURCE_HUB 和 GYING_PUBLISHED 正式网盘资源。每个目标单独按影片去重，已发、在途、结果未知均不重复创建。定时任务使用 [DAILY_SYNC] 标记，发送前复核开关及资格。没有回填历史发布事件。

### 微博站内自有资源逐条确认

普通微博目标点击“发下一条”并明确返回无候选时，页面只读打开同一目标的站内预览，不自动创建任务或提交外发。批量请求、排队、准备失败、UNKNOWN、网络错误和其他跳过原因不会打开该预览。管理员仍可通过 `GET /api/admin/social-publishing/targets/{id}/weibo-owned-preview` 只读预览一个符合条件的 `GYING_PUBLISHED` 资源。候选必须处于 ACTIVE、未软删除、NORMAL、审核通过、自动采集、DISK、存在 `source_ref`、已验证且无检查错误/举报，并且 provider 与 HTTPS 分享地址匹配。结果按影片去重，只返回脱敏分享主机，不返回分享 URL。预览为空时返回 `candidate: null`。

确认发布使用 `POST /api/admin/social-publishing/targets/{id}/weibo-owned/{resourceId}`，服务端会重新按指定资源 ID 查询，队列已有在途记录、资源失效或同片存在其它保护记录时拒绝。手动自有资源带 `[MANUAL_WEIBO_OWNED]` 标记，状态转移到 `PREPARE_FAILED` 或 `UNKNOWN` 时保留该标记。只有明确 `POSTED` 才显示成功，传输失败或未确认结果仍需人工核验。在自动化中台的多平台发布页，找到微博目标并点“预览站内资源”。预览不会建任务。无普通候选、排队、处理中和结果未知的排查见[发布反馈](history/issues.md#weibo-empty)。

### publish-next 也有副作用

runNow=true真实出站；false仍可建队列、非dry-run；空目标数组会遍历全部启用目标，跳过贴吧及受旧频道保护的 QQ 目标。候选过滤/唯一键不提供同片所有版本全局去重。

## 3. 遇到不确定结果时

停止该条重试；按授权暂停相关调度，保状态/日志；只读核目标/账号/logId/时间/片与版本/外部地址；确认已发/未发/未知后审精确恢复。未知继续阻断，不能据HTTP或超时猜没发。实现[backend](../backend/src/main/java/com/gying/movie/service/impl/SocialPublishingService.java)/[publisher](../social-publisher/publish-task.mjs)/[UI策略](../frontend/src/lib/socialPublishing.ts)。

## 4. 凭据、账号与健康检查

SOCIAL_PUBLISHER_BASE_URL/TOKEN内部8093不入Tunnel。QQ_CHANNEL_ACCOUNTS_ROOT=/data/qq-accounts，账号2–32字母数字下划线连字符，独立扫码目录；微博WEB_COOKIE/XSRF_TOKEN/FINGERPRINT/CLIENT_VERSION/USER_AGENT仅外部注入。移除账号删凭据/停目标但保日志，先范围/备份。health匿名仅存活，认证详细ready不等真实帖子；验证码/频控/失效停止盲重试，不能用试发探活。

### 账号巡检与告警

`/admin/automation` 汇总资源任务、资源发现、资源链接、QQ 搜索、频道发帖和社交发布。打开和刷新只读取数据库与内存快照。外链保留 HTTPS 主机和路径。事件详情的重试提示不含贴吧。社交日志只有处于 PENDING 或 PREPARE_FAILED、目标启用且无外发或清理疑点时才提示可重试。其余流程回原入口人工核实。

- 「账号健康」分网盘和发布平台。夸克按账号列出，光鸭标为暂停，QQ 机器人只核对配置。未检查不表示已登录。定时巡检关闭时也可点手动检查，30 秒内复用结果，不触发通知、修改连续失败计数或维护链接。
- `QQ_BOT_ACCOUNT_ALERT_ENABLED` 默认 false。启用后启动两分钟首次巡检，间隔 `QQ_BOT_ACCOUNT_ALERT_INTERVAL_MS` 默认 300000。百度仅核对已保存身份，夸克逐账号验证，迅雷仅使用已存会话。QQ 频道与微博采用发布服务健康状态，不能据此认定真实发帖权限。贴吧关闭时标记为未配置，正在使用账号目录时标记为等待，明确掉线时提示重新登录。
- 仅明确 EXPIRED / UNAUTHORIZED 或连续两次 ERROR 告警。QQ 官方 C2C 接收人由 `QQ_BOT_ALERT_USER_OPENID` 指定，站内通知使用独立的 `QQ_BOT_ALERT_SITE_USER_ID`。生产不启用 NapCat，保留空的兼容配置。没有接收人不会发消息。按账号和渠道分别冷却，`QQ_BOT_ACCOUNT_ALERT_COOLDOWN_MS` 默认 21600000，重启后重新计数。
- GYING 配置可读不等于登录有效。有配置时每 30 分钟复用已发布链接检查，最多 200 条，`updateLocal=false`，仅返回统计和实际检查时间。失败按实际检查次数累计。修复仍需在 GYING 来源页手动确认。

### 影片发布流与错误复核

后台桌面端常驻分组导航，手机通过快捷栏或全部菜单切换。总览可选最近影片，或按片名、别名、系列名或完整 ID 检索，选中片库结果后加载。发布流按影片汇集六类记录，点影片看全部，点 GYING、微博、贴吧、QQ 频道节点看分支和事件详情。每类只取最近 30 条，平台无记录仅指当前范围无证据。GYING 只认 GYING_PUBLISHED，另列当前链接状态。QQ 频道同时展示旧频道和社交发布记录，UNKNOWN 保留人工核对。

平台卡片按目标提供同步、补发、重试或显示无法执行的原因。只使用已审核、已验证且无举报或检查错误的永久自动采集分享。站内自有分享仅用于 GYING 同步或微博自有资源路径。GYING 同步先严格回读资源，读取失败或已发布记录无法匹配时停止。补发和重试绑定影片、目标、资源与原记录，提交时重新校验。贴吧还需确认吧名。已发、在途、结果未知、旧频道冲突或目标关闭时不能直接重发。确认会真实发布。

中台可以复制脱敏错误摘要。任务、资源发现和链接的详情通过记录编号与影片 ID 直接定位资源中心，表格上方可以选中、复制完整错误，剪贴板受限时自动选中文本。可以查看同片记录或清除定位。记录已恢复时显示最新状态，记录不存在时不自动放宽筛选。

### 夸克目录复核

在统一总览选择「资源发现」和「失败」，打开详情查看「目录识别复核」。部分夸克电影和剧集识别失败会保留扫描数量、深度和数量上限、完整性、最多 8 个脱敏目录名及 AI 选择状态。优先核实扫描是否完整，再核对片名、年份、季数和资源范围。「复核资源发现记录」按发现记录编号和影片 ID 直达资源中心，不会触发转存、修复或重新匹配。

快照仅在当前后端进程中可查，最多 256 条，查询期限为 24 小时。重启、过期、记录变化或历史记录缺少快照时只展示可识别的原始失败分类，不推断目录和 AI 结论。匹配策略保持不变。

## 5. 部署、凭据更新与回滚

固定新旧镜像/配置；记录目标/状态/在途，backend-publisher-UI策略协调；凭据变更前核实 MySQL、各启用平台的账号卷和外部配置的备份与恢复。无在途证据不足/UNKNOWN未核/状态持续变即停切换。凭据改变逐服务recreate验加载；旧版本不懂新状态不直接回退，新审计/远端帖子保留，旧dump不覆盖、状态不回PENDING。恢复先关闭自动化；仅明确账号/目标/保留内容获批才真实试发。[部署流程](deployment.md)。

## 6. 手机界面与验收

/admin/automation小屏可编辑目标/日志卡片、44px/长文本/分页/切屏草稿；UI禁用不代backend校验。开发Node/SQL/mock浏览器见[回归](development.md#3-常规回归入口)，[10月11部署](history/releases.md#earlier-releases)非真机/真实账号出站验收。
