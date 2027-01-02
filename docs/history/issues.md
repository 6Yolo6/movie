# 问题台账

只保留可复用根因和未解决事项；日期为原观测时间。本次整理没有新增生产复验。[现行状态](../current-project-status.md) · [发布台账](releases.md) · [排障步骤](../../.agents/skills/gying-project-ops/references/troubleshooting.md)

## case-index

本台账接收脱敏的线上 QQ 群反馈。每条记录保留日期、现象、最小复现、反例、证据范围、根因状态、修复/回退、回归测试和面试可提炼点。用户报告、代码回放、生产观测和已证实根因分开标注。重复出现时更新原条目并写明上次防护为何没有拦住。

### ai-agent-offline

- 2027-01-01 用户报告 AI 助手显示服务不可用。现场 Agent 5000 拒绝连接，Ollama 21434 未监听，受管记录均早于最近一次 Windows 启动。网站后端运行，模型文件存在，密钥卷可读。未取得用户当次请求的状态码。
- 需推理的任务在桥接心跳过期后提交会返回 503，5xx 对外统一显示服务不可用。简单片库查询可直接完成，首页可访问也无法证明助手在线。见[离线提交与在线领取回归](../../backend/src/test/java/com/gying/movie/service/impl/AiAssistantServiceTest.java)。
- 在 TeamGateway 核对端口、上次受管实例与 JAR 后，经 `scripts/start-local.ps1 -Services ollama,backend` 的独立启动流程恢复两项。`stop-local.ps1 -CheckOnly` 通过，仅监听回环。Agent 已连接网站后端，模型状态复查在线。本机 `gying` 问答 10.2 秒查到《星际穿越》（2014）及导演诺兰。登录网页提交与轮询未验。
- [维护恢复](../weekly-graceful-restart.md)依赖维护记录，普通开机仍需核对受管进程与实际问答。本次未改自启、模型配置或密钥。未确定先前进程退出原因。

### catalog-snapshot-arrays

- 2027-01-01 分类筛选回归时，隔离 MySQL 复现共享片库快照与独立检索结果不一致。JSON 字段为 `null` 或 `{}` 时快照漏字段，类型或导演缺失会改变检索文本和指纹。未确认线上影响。
- 解析器只在抛出异常时补空数组，合法的非数组值会漏过。现统一补为空数组，合法数组保留原值。[隔离 MySQL 回归](../../backend/src/test/java/com/gying/movie/service/impl/CatalogAiMySqlTest.java)覆盖非数组、混合数组和空元素，18 项通过。未修改历史数据。

### qq-extra-title-word

- 2027-01-01 群反馈搜“欢迎来到龙餐馆”提示无可信影片。生产日志有 3 次首轮 NO_METADATA。按查询条件只读复查，《欢迎来龙餐馆》（2026）在 24 条本地记录中排第 6。
- 旧版回放复现。前缀能查到影片，后续要求片名包含完整搜索词，多出的“到”使该片被过滤。常规检索无结果时改为[提示相近片名](../cloud-drive-workflows.md#qq-群和网站资源搜索)，确认前不查资源。“欢迎来到龙旅馆”和指定其他季数不按此规则纠正。
- [搜索回归](../../backend/src/test/java/com/gying/movie/service/impl/QqBotServiceImplTest.java)等 321 项通过。线上镜像用 15 条脱敏片名隔离回放，QQ 和网页均只提示目标影片，选中后才返回模拟资源。后端直连健康 200，nginx 和公网均按预期 404，启动日志无错误。未实发群消息或验证真实分享。[回退](../current-project-status.md#当前部署与恢复基线)

### automation-publishing-queue

- 2027-01-01 用户报告《复仇者联盟5》贴吧提示处理在途队列却缺入口，微博重复提示无可用资源。线上两个吧各有一条其他影片的[草稿失败](#tieba-draft-check)占队。本片仅有一个已审核的手工夸克链接，缺已验证的正式自有分享。旧界面仅展示阻塞原因。
- 按吧展示原片、日志、重试与确认放弃。仅允许关闭确定未提交且无回执的草稿，保留历史和同目标去重。版本变化、结果未知、已有回执均拒绝。[MySQL 回归](../../backend/src/test/java/com/gying/movie/service/impl/AutomationCenterMySqlTest.java) · [发布页回归](../../tools/tests/social-publishing.browser.cjs)
- 该片手工源可读，与已失效的历史候选不同。旧版把同目录另一视频的 10bit 和内封双字尾注判为片名冲突。完整片名与年份一致时可识别这类画质版本，异片仍拦截。新版两层复读识别 1080p、2160p 两个视频。[目录回归](../../backend/src/test/java/com/gying/movie/client/QuarkEnglishMovieSelectionTest.java)
- 线上已登录页核对两吧操作可用，手工入口进入同片，微博显示转存指引。选择单条后才后台转存并核验入库。批量重试按同片同源查历史时也排除手选任务。保留两条原草稿，视频内容、真实转存和发帖待核。[手选回归](../../tools/tests/admin-resource-review-ui.cjs) · [回退](../current-project-status.md#当前部署与恢复基线)
- 2027-01-02 复发。用户反馈同片手工链接转存失败，生产任务记录显示夸克禁止转存自己的分享。生产只读复查原目录能读到两个视频。上次修复只处理了版本识别，仍将管理员已持有的分享当成外部来源。现直接信任审核通过的手工原件，同片同分享换提取码或目录也跳过转存，普通投稿和异常资源继续受限。[防重复转存](../../backend/src/test/java/com/gying/movie/service/impl/ResourceDiscoveryServiceImplTest.java) · [QQ 选择](../../backend/src/test/java/com/gying/movie/service/impl/QqBotServiceImplTest.java)
- 上线后生产构建只读回放确认微博和两个贴吧目标均选中本片手工原件。旧失败任务保留。更新前打开的页面需重新载入。[手工发布](../social-publishing.md#影片发布流与错误复核)

### tieba-live-share-check

- 2027-01-02 用户报告贴吧当天帖子链接失效。两条已有发帖回执的分享在库内均为 NORMAL，上次验证在 12 月 22 日。只读复查一条子目录为空，另一条标称 17 项，实际只有一张图片且缓存仍称有效。缺少发帖时刻的目录快照，失效时间待查。
- 旧版核对库内状态、草稿和平台回执，漏掉了分享目录的实时检查。新版入队前和点击前直接读网盘目录，要求可见的非空视频。限流、超时和验证挑战中止本次发布。提交前再次比对草稿和原记录，提交后回执不明须人工核实。[目录回归](../../social-publisher/share-check.test.mjs) · [编辑器回归](../../social-publisher/tieba-editor.test.mjs)
- 线上复查两个问题分享均被拦截，含视频的手工分享通过。旧帖需逐条核对并另行处理。[并发回归](../../social-publisher/publish-task.mysql.integration.mjs) · [镜像回退](../current-project-status.md#当前部署与恢复基线)

### tieba-closed-history

- 2027-01-02 用户反馈同一条记录同时提示核对发送和已放弃草稿。线上查到人工核实未发的原记录，同片另一吧已有回执。两种结案共用 `FAILED` 和标记，原回归只覆盖弃稿。发布流把失败转为待核对，日志按标记显示弃稿，事件又命中了旧诊断。
- 由后端核对平台、状态、回执和含合法原时间的完整前缀，区分「已核实未发出」与「已放弃草稿」。两者保留同吧同片去重，其他影片可继续排队。仅有标记、时间错误或回执冲突仍需核实。
- 用线上构建和两条记录只读回放，前者无需核对且不可重试，后者显示已发。[目标操作](../../backend/src/test/java/com/gying/movie/service/impl/AutomationActionServiceTest.java) · [桌面与手机回归](../../tools/tests/social-publishing.browser.cjs) · [回退](../current-project-status.md#当前部署与恢复基线)

### tieba-draft-check

- 2027-01-02 18:11 复发。两吧同片都在配图后报正文不一致，均无提交回执。前次修复只处理空格，未覆盖图片从行内占位符变成独立块的时序。拦截回放看见链接所在段临时增加两个零宽字符，历史失败瞬间的 DOM 缺失，具体差异待证。
- 四行样例以链接收尾，改为独立空段插图、等待成图并在提交前再次核对。改链接、改提取码、删图仍拦截。真实编辑器拦截回放通过，模拟上传和目录结果，发帖请求为零。差异日志仅记段号、段数和长度。[浏览器回归](../../social-publisher/tieba-editor.test.mjs) · [回退](../current-project-status.md#当前部署与恢复基线)

- 2027-01-02 生产观测到一条正文核对失败的记录，11:37 同一条已有发布回执。新提示定位到正文，首次具体差异与后续重试来源待查。
- 2027-01-01 用户报告“贴吧草稿核对失败”。17:35 两个吧各有一条 PREPARE_FAILED，均无回执。旧版将五项核对合并提示，现场未留存编辑器内容，具体触发项待证。
- 禁网 Chromium 回放 Quill 2.0.3，示例“样片 Example”插图后经 HTML 重绘，普通空格变为不换行空格，旧校验误拦。含空格 5 例复现，仅换行等 4 例通过。此前配图夹具只追加图片，遗漏了重绘。
- 新版逐项提示并接受原位置的空格转换。[编辑器回归](../../social-publisher/tieba-editor.test.mjs)验证增删字、空格数变化、链接替换、丢空行和零宽字符仍被拦截。两吧上线后只读检查就绪，原记录未重放，真实发帖待验。[回退](../current-project-status.md#当前部署与恢复基线)

### tieba-daily-resume

- 2027-01-02 用户反馈“快乐加载”每日三帖只发一帖。生产两吧计划分别为三帖和两帖，共用一小时冷却。当天 #408 在 10:00:43 成功，#409 在 11:37:25 成功。16:28 和 18:11 创建的 #413、#414 均为草稿核对失败，没有外部回执。
- 旧调度先标记当日已运行，收到新回执后在进程内计时一小时。[10:50 至 11:34 的查库故障和服务重启](#docker-forwarding)覆盖了首吧第二帖的预计时间 11:00:43。异常或重启会中断续发，缺少当时的回调日志，具体停止点待证。另一吧 11:34 准备失败，11:37 同一条记录收到回执，重试来源待证。
- 现按新回执保存批次进度，每分钟复核。[重启回归](../../backend/src/test/java/com/gying/movie/service/impl/SocialPublishingServiceTest.java)覆盖冷却顺延、三帖上限和回执异常停批，[隔离 MySQL](../../backend/src/test/java/com/gying/movie/service/impl/AutomationCenterMySqlTest.java)验证同一进度只认领一次。两条失败记录均为手工分享，两个目标可自动恢复的队列均为空。旧批次未补发，下一轮实际续发待验。[恢复说明](../social-publishing.md#每日同步) · [回退](../current-project-status.md#当前部署与恢复基线)

### tieba-forum-access

- 2027-01-01 上线后再次反馈开关禁用。生产两吧均就绪，同地址旧标签页只显示主吧，第二个开关禁用，新标签页逐吧显示且开关可用。此前回归从新页面启动，未覆盖升级前已打开的页面。核对草稿后重新加载原页，确认第二个开关可用且仍关闭，三项目标配置未变。未保存或发帖。
- 2027-01-01 用户报告新增“网盘资源”无法开启贴吧发布。目标与计划已保存，旧版仅检查主吧，其他吧一律不可启用。改为逐吧校验允许名单和编辑权限，共用账号冷却。未列入或无权限的吧仍不可开启。
- 两个吧在生产通过编辑器检查。新吧和 QQ 群推送保持关闭，未试发。发布器 68 项、后端 72 项（含[多吧调度](../../backend/src/test/java/com/gying/movie/service/impl/SocialPublishingServiceTest.java)和[消息汇总](../../backend/src/test/java/com/gying/movie/service/impl/QqGyingPushServiceTest.java)）、[隔离数据库](../../backend/src/test/java/com/gying/movie/service/impl/AutomationCenterMySqlTest.java) 8 项及[浏览器模拟](../../tools/tests/social-publishing.browser.cjs) 45 项通过。群推送按成功发布、当前资源和目标群筛选，回执不明的同批不重发。管理页本机 200、公网 Access 302，未登录预览 401，三服务启动日志无错误。[回退](../current-project-status.md#当前部署与恢复基线)

### docker-forwarding

- 2027-01-02 用户反馈“读取失败，请刷新后重试”。10:50 首页数据、10:51 中台概览均返回 504。宿主 MySQL 直查正常，容器连接宿主 3306 超时，后端连接池总数降为 0，发布器同样失联。首页 HTML、QQ 健康与缓存命中仍可成功，旧探活漏掉了实际查库路径。
- 排除在途任务后正常停服，按[套接字记录](#docker-sockets)恢复 Docker 和原容器，11:34 后登录概览和单片流返回 200。复查需验证评论分页的 HTTP 200 与分页结构。新版[首页](../../tools/tests/home-loading.browser.cjs)和[中台](../../tools/tests/admin-automation-ui.cjs)支持局部重读，覆盖挂起、504、错片与 503。首次断连诱因待查。
- 12:02 隔离数据库测试期间 WSL 引擎退出，自动恢复后容器内首页和接口 200，宿主 80、5005 空响应，公网 502。两个端口仍指向旧容器地址，上次重启只修复了当时的映射。核对身份和在途后依次重启原 nginx、quark-auto-save，宿主和公网首页 200，夸克入口 302，原卷保留。
- 后续串行限内存验证通过。宿主曾出现提交内存紧张，退出与资源压力、测试之间的因果关系待查。再次恢复时逐端口对照容器内、宿主与公网响应。[排障步骤](../../.agents/skills/gying-project-ops/references/troubleshooting.md)
- 2027-01-01 复发。构建出现内存分配错误，WSL 引擎短时不可用，退出原因待查。恢复后容器内首页与 API 为 200，宿主入口空响应，公网 502。上次动态地址修复只处理容器网络，未覆盖宿主端口转发失效。
- 原 nginx 容器重启后首页恢复，后端 18880 仍空响应。限并发构建，切换后端并重载 nginx 后直连、本机和公网均 200，未重放帖子。后续监控宿主提交内存，恢复时逐端口验证，参见[故障排查](../../.agents/skills/gying-project-ops/references/troubleshooting.md)。

### search-hot-term-clipping

- 2026-12-31 用户反馈搜索框热词显示不全。旧版桌面入口的 8 个热词都被裁剪。图标样式误选中整个搜索区的按钮，连“沙丘 2”也用 18px 字号挤在 40×40px 内。搜索图标本身应保留该尺寸。
- 固定尺寸仅用于表单图标，热词按内容展开。原测试只校验文字和点击，[回归](../../tools/tests/hot-search-filters-ui.cjs)现检查文字边界、长词换行与完整提交。164 项前端测试通过，公网桌面和手机视口的 8 个热词均完整显示，启动日志无错误。[回退](../current-project-status.md#当前部署与恢复基线)

### home-poster-crop

- 2027-01-02 用户反馈首页主图放大模糊，底部缩略图拥挤。以同一张 384×576 竖图回放旧版，1440 像素视口下 cover 将图片放到约 888 像素宽，仅露出原图高度的 36%。原测试覆盖选片和跳转，遗漏了图片尺寸和遮挡。
- 主海报按原比例完整展示，点两侧预览或圆点切换影片。相同视口实测主图 264×396，390 像素视口为 167×250。单片隐藏翻页控件，有无英文片名切换时按钮位置稳定。[首页回归](../../tools/tests/home-loading.browser.cjs)检查图片边缘、中央和热门入口可点击。[回退](../current-project-status.md#当前部署与恢复基线)

### catalog-return-position

- 2026-12-31 在生产入口切至第二部，进入详情并定位资源，返回首页后又显示第一部。展台下标随组件卸载而丢失，异步加载的片架也错过浏览器恢复滚动的时机。
- 将影片 ID 和来源片架位置保存在当前历史记录。榜单换序仍选中原片，离榜回到首部，新开首页独立。见[首页回归](../../tools/tests/home-loading.browser.cjs)和[详情往返](../../tools/tests/movie-related-navigation.browser.cjs)。

### admin-settings-language

- 2027-01-01 中英文切换时复现设置草稿丢失。之前只处理请求依赖，组件库在有无 locale 配置之间切换仍会重新挂载整页。两种语言都传明确的 locale，切换后保留草稿，主动撤销可恢复旧值。[桌面和移动端回归](../../tools/tests/admin-library.browser.cjs)

- 2026-12-31 隔离浏览器复现。系统设置将数值 5 改为 8 后切换语言，配置被重读，未保存项消失。原因是翻译对象变化重新触发配置请求，响应覆盖草稿。
- 将翻译提示与请求依赖分开。中英文首载各读取一次，切换语言及取消刷新保留 8，点撤销才恢复 5。见[后台回归](../../tools/tests/admin-library.browser.cjs)。未在生产修改设置。

### catalog-search-clear

- 2026-12-31 浏览器复现。桌面端提交关键词后点击清除，原生输入框已空但网址与结果仍保留关键词。现在清除时同步已提交的查询，Esc 仅收起热词，清除未提交的草稿保留分类筛选。见[搜索回归](../../tools/tests/hot-search-filters-ui.cjs)。

### docker-sockets

- 2027-01-02 重启卡住，停机后访问 sailor-ingest.sock 返回 WinError 1920。核对两个目录仅有 5 个零字节运行时套接字，保留为 %LOCALAPPDATA%/Docker/run.pre-restart-20270102-113027 和 %LOCALAPPDATA%/docker-secrets-engine.pre-restart-20270102-113027。引擎恢复，原 10 个容器运行，6 个回退容器停用。此次未复现旧套接字阻止启动。[关联故障](#docker-forwarding)
- **日期与现象**：2026-12-28 至 12-29。Docker Desktop 异常退出，dockerDesktopLinuxEngine 不存在，生产容器全部不可用。
- **已证实的启动阻塞**：backend 日志两次报 sailor-ingest.sock 重命名到 .stale 时文件无法访问，随后又报 docker-secrets-engine/engine.sock 相同错误。检查到的是 0 字节运行时 reparse-point 套接字。保留目录后重新生成，Docker 引擎恢复。
- **首次退出边界**：12-29 04:10 附近有 Codex 更新的应用终止事件，尚未证明它是 Docker 首次退出的根因。不能把套接字阻塞已修复写成异常退出根因已闭环。
- **安全恢复**：确认 Docker/WSL 已停，只把运行时目录改名保留，未删除卷、镜像、VHDX 或 reset。保留目录为 %LOCALAPPDATA%/Docker/run.pre-restart-20261229-123720 和 %LOCALAPPDATA%/docker-secrets-engine.pre-restart-20261229-123944。原 10 个容器恢复，6 个回退容器保持停止。
- **防复发**：故障前后先采集 backend、Desktop、VM、Windows 事件和 WSL 状态。将首次退出与后续启动失败分开记录。重启后必须验证真实本机/公网入口、隧道 ready、数据库和容器日志。
- **面试提炼**：运行时套接字是可重建状态，业务卷和虚拟磁盘是持久状态。恢复动作要按风险分层、保留原目录、限制改动面，并用真实入口验收。

### qq-metadata-download

- **12月30日晚**　线上严格详情回读《河谷镇》第一、二季各 4 条夸克和 2 条迅雷候选。仅验证解析。无真实转存或群消息，不能推断链接有效。回归见 test_tabbed_resources_preserve_cloud_and_bt_and_reject_failed_tabs。

- **12月29日 · QQ 用户反馈与复现**　《我家有喜》选片提示无法建立可信元数据。生产只读复核 tv/0Ryk 的片名、2012 年有效，下载接口曾返回整数。旧采集逻辑对非对象调用 .get()，导致详情整体失败，QQ 选片返回 NO_METADATA。无法从这一现象推断有可用分享。
- **修复与反例**　普通详情保留独立元数据，下载异常时不凭空生成分享。元数据本身缺失仍留空。同步前严格读取资源，异常时停止。上线首测网络超时，重试读到片名、年份及空资源数组，严格接口返回 502。未实发 QQ 或入库。见[采集回归](../../crawler/test_gying_crawler.py)和[同步回归](../../backend/src/test/java/com/gying/movie/service/impl/GyingSourceWorkflowServiceTest.java)。

### automation-catalog

- **12月30日晚部署偏差**　临时部署只带基础配置及镜像，漏掉后端 AI 密钥卷及采集活动配置。恢复原生产覆盖链、撤下临时内部触发接口，检查只读挂载、宿主 pin、QQ 健康及 nginx 入口。今后对比服务实际环境键和挂载后再切换。
  - 2027-01-01 再现。仅加载基础文件和 filters01-r2 镜像层时，配置语法正确且片库返回 200，但后端缺少 AI 只读密钥卷，两项状态路径与原配置不符，百度宿主仍固定旧镜像。上次仅提醒核对，单覆盖文件模板仍会遗漏历史配置。
  - 沿用前端记录的完整配置追加 r2，仅重建后端，恢复原卷并同步宿主镜像标识。已验队列、模型文件存在、密钥只读可读、发布计划及记录未变。新增[部署前检查](../deployment.md#3-compose-与最小替换)，精简配置被拒，完整配置通过。未执行模型写入或外部推理。

- **12月29日 · 反馈与代码复现**　原中台将输入当影片 ID，空事件也显示发布流。未提供按目标操作，定时巡检关闭时看不出各账号状态。旧回归只覆盖已知影片和已有快照。
- **修复与反例**　从有效片库选择，随意文本无匹配返回空，未知 ID 拒绝加载。独立手动检查按网盘和平台分组。确认后才执行指定目标，已发、结果未知、失效资源、错误吧名和版本变化均不发。见[查询测试](../../backend/src/test/java/com/gying/movie/service/impl/AutomationCenterMySqlTest.java)、[操作测试](../../backend/src/test/java/com/gying/movie/service/impl/AutomationActionServiceTest.java)及[页面回归](../../tools/tests/admin-automation-ui.cjs)。

### gying-shared-publication

- **2026-12-31 · 合集名称异常**　用户报告漫威合集变成单片名。线上回读时两条夸克分别绑定 66 和 11 部，另一条迅雷仅绑定 1 部但标题为合集。远端仍显示合集，本地有单片名，无法据此追溯当时的写入者。旧逻辑把单页地址匹配当作独占，采集时丢弃绑定数。
- **防护与反例**　普通发布只复用。远端多绑定、未知、合集标题、本地跨片同址、同编号或子绑定均拒绝单片覆盖。独占且原记录未变时允许人工同步，换链保留原名。见 [采集回归](../../crawler/test_gying_crawler.py)、[工作流](../../backend/src/test/java/com/gying/movie/service/impl/GyingSourceWorkflowServiceTest.java) 与 [隔离库](../../backend/src/test/java/com/gying/movie/service/impl/AutomationCenterMySqlTest.java)。
- **独立故障 · 单片同步 503**　账号列表读取超过 20 秒，写前失败。单片改后台执行并查询同一任务，保留普通读取超时。读取失败不写，结果未知不重提。见 [操作回归](../../backend/src/test/java/com/gying/movie/service/impl/AutomationActionServiceTest.java)。

- **上线后只读观察**　12 月 31 日 19:14，宿主机和容器请求 GYING 首页均为 502，账号列表及严格详情也读取失败。普通详情空列表不足以证明资源缺失。保留原记录，恢复后先比对账号和原编号，禁止把查询失败当成缺失而补发。

### gying-weekly-source

- **12月30日晚线上复验**　按原每类每来源 10 部提前执行一次并恢复次日原时间。19808/19809/19810 新增发布 2/2/6，10 条 GYING_PUBLISH 成功且 ACTIVE、NORMAL、已验证。另有 18 条已发布、10 条重复、5 条旧分享待修、9 条无可转存来源、5 条未启用，ZnR9Z、GnVK、okk3 报 IllegalStateException，具体原因未确认。单片未完成即令整个来源和批次 FAILED，不能据此认定零发布。回归见 GyingWeeklyTransferServiceTest。

- **2026-12-30 · 定时转存连续失败**：12月29日和30日的电影、剧集、动漫 GYING_WEEKLY 任务均失败。12月30日榜单和最近更新已返回片单，随后多个影片出现 BadGateway，源站日志同时出现上游 RuntimeError。旧采集器只请求 `/res/downurl/{type}/{mid}`，新版详情页实际按 `?tab=pan` 和 `?tab=bt` 分区请求，接口会返回数字 0。
- **处理与边界**：采集器改为分别读取 pan/bt 分区并合并，严格模式仍拒绝空或错误响应。采集测试 85 项通过，18 项环境跳过，生产采集服务 `tabfix31` 运行且重启次数为0。当时未验真实发布，后续见下。

### duplicate-entry

- **12月30日 21:33 · 生产核验**　用户手动清空回收站后，三条任务仍处于六小时退避。加密备份后仅提前 21、22、23 的核验，正式服务确认原目录和回收站均无对应对象，三条 SUCCEEDED，临时资源 DELETED，发现副本 IGNORED。未重复提交删除。
- **合并复查**　原审核仍阻断已清理百度记录、五条首次夸克读失败、一条保留侧已换链的分享及六条剧集榜单历史。补齐逐项证据校验，正向只读回放无阻断。未确认清理、错目录、已开始写入、反向迁移换链记录仍拒绝。见[百度证据回归](../../backend/src/test/java/com/gying/movie/service/impl/MovieMergeBaiduEvidenceTest.java)和[合并事务回归](../../backend/src/test/java/com/gying/movie/service/impl/MovieDuplicateMergeMySqlTest.java)。

- **12月30日晚**　23 次检查含只读对账，不代表 23 次提交。三条原路径均不存在，回收站精确匹配。21、22 各提交一次单目录永久删除，返回 132，22 明确要求验证，远端仍有对象。23 未重提。此前仅保存通用未确认摘要，无法区分身份验证与异步等待。保留 PURGE_UNKNOWN 和合并阻断，需官方验证后按原 ID 复核，禁止全量清空或直接置成功。反例和门禁见 BaiduTemporaryCleanupClientTest。

- 12月30日复核，Yded 的发现任务已成功。源条目仍有三条 PURGE_UNKNOWN，最近一次只读检查为 PURGE_UNCONFIRMED。待远端清理结果可证实并结案后，按授权方向 tmdb_tv_224377 → Yded 重新预览。未重复清理或改写状态。

- **12月29日 · 反馈与生产只读核对**　去重入口藏在手动修复下方。tmdb_tv_224377 与 Yded 同为 2026 剧集第一季，实际元数据隔离回放命中英文别名和演职员。Yded 有 2 条正常正式资源，建议保留。另一条有 3 条百度临时清理 PURGE_UNKNOWN，Yded 有 PENDING 发现任务，按现行规则阻断。未改库，重复入库起因未确认。
- **修复与反例**　原扫描覆盖全库，缺少按 ID 定位。新增独立标签和精确查询，筛选时禁用批量，换 ID 清除选择。异年、异季、部分 ID 不匹配。见[扫描回归](../../backend/src/test/java/com/gying/movie/service/impl/MovieDuplicateScannerServiceTest.java)和[审核回归](../../frontend/tests/duplicate-scanner.test.mjs)。待临时清理与发现任务各自核实后再预览，保留未知状态。

### hub-error-review

- **12月29日 · 用户反馈与代码复现**　中台“查看错误”只跳到资源中心或按影片筛失败，同片两条记录仍要人工查找。表格省略长错误，只能悬浮查看。旧回归只检查链接，漏掉了目标页查询和复制。
- **修复与反例**　任务、发现、链接按编号和影片共同定位。恢复为 DISCOVERED 的记录也能找到，冲突编号或未命中不展开全表。摘要可复制，资源中心支持错误全文复制和选中。见[跳转](../../tools/tests/admin-automation-ui.cjs)与[目标页回归](../../tools/tests/admin-resource-review-ui.cjs)。回退需同时撤下前后端覆盖。

### quark-plan-destination

- **12月29日 · 生产观测**　《超感猎杀 第一季》一次 QQ 临时转存返回 QUARK_FILE_PLAN_DESTINATION。重试前未找到目标目录，错误码覆盖目录预检、创建与写后复核，无法还原首次失败的具体步骤。与选错季分开处理。
- **恢复与边界**　确认原账号、路径、无在途和用户授权后仅重试原任务一次。源为两季合集，源、目标及新分享逐项核对名称和字节数一致，两季各 12 个视频。发现记录恢复，未发群或发帖。后台直提未生成自动清理记录，保留原文件与分享。后续可细化脱敏阶段码。
- **反例与回归**　目标混入额外文件或同名不同大小必须停止，禁止清空目录或自动扩大重试。见[转存校验](../../tools/tests/test_quark_account_routing.py)与[中台分类](../../backend/src/test/java/com/gying/movie/service/impl/AutomationCenterServiceTest.java)。

### quark-movie-directory-identity

- 2027-01-01 群反馈《特技狂人》第二次选夸克返回源链接。生产观测为同片不同源，19:22 第一项自有分享成功，到期清理。19:26 另一项 `IDENTITY` 失败并回退源链接。19:46 再选第一项成功。另一个来源失效单独处理。
- 只读回放第二个来源，旧版两次复现。目录名逐字插入相同字母，完整年份和画质后带日期。唯一视频仅用三个英文首字母，旧版遗漏同版小字幕提供的完整英文片名。新规则结合路径、年份、技术尾注与发行组，三层各读两次，确定一个目录含一个视频和一个字幕。仅有首字母、错片错年错季或复读变化仍拒绝。
- 历史失败的来源复核失败或超额时让已确认的候选优先，保留唯一来源兜底。见[目录回归](../../backend/src/test/java/com/gying/movie/client/QuarkEnglishMovieSelectionTest.java)与[候选回归](../../backend/src/test/java/com/gying/movie/service/impl/QqBotServiceImplTest.java)。新分享与群回复待自然验收。[回退](../current-project-status.md#当前部署与恢复基线)

### qq-triage

- 12月30日补充《河谷镇》站内有视频的反馈。第一、二季详情各显示 6 条网盘记录，下载接口 HTTP 200 仅返回数字 0，严格模式拒绝解析。其他发现多次返回同一失效分享。此前只核本库类型，无法证明站点没有视频。当前第一季有两条合规种子网盘链接，无视频时回复“暂无视频资源”并附去重链接和提取码，第二季不得串用第一季链接。见 QqBotServiceImplTest.noVideoReplyAddsOnlyCurrentGyingSeedShareLinksAndCodes。未复现上游可用视频列表。

- **片名识别/候选缺失**：用户反馈“指环王”时，库内资源没有排在前面。代码已有候选排序测试，但排序不等于目标影片已进入候选。排查顺序是关键词归一化、影片身份与年份/季消歧、库内资源审核与有效性过滤、候选合并、最终排序。
- **2026-12-30 · 处理进展**：QQ无可选网盘视频时，回复明确区分磁力/种子归档与可转存视频，并在常规来源均无可选结果后增加一次限定Telegram补查；错季候选继续过滤。未验证补充频道实际命中率。
- **2026-12-29 · “河谷镇”回复无资源**：用户报告片库里有资源，生产日志显示 23:32:11 的“河谷镇”和 23:35:34 的“河谷镇 第一季”均命中 `tmdb_tv_69050` 后返回 `NO_RESOURCE`，23:36:39 的第二季命中 `tmdb_tv_69050_s2` 且无资源。第一季的 3 条库内行虽为 ACTIVE、审核通过、NORMAL，但类型是 MAGNET 或 `GYING_P2P_ARCHIVE` 的 TORRENT。QQ 临时转存链路只接受 `type=DISK` 云盘资源，现有回归也明确排除种子归档，因此“资源中心有行”不等于“QQ 可直接返回的网盘资源”。此前一次夸克候选随后报告“好友已取消了分享”，不能当作可用资源。最小反例是已审核的 DISK 夸克/迅雷分享应继续显示，第二季无资源应继续返回无资源。此次未重放群消息、未修改资源或任务状态。
- **同名电影/剧集误认**：哈利·波特与魔法石同时存在 2026 剧集和 2001 电影。不能只看标题命中，要保留年份、媒体类型和编号选择。
- **目录识别错片/错季**：已记录以他人之名、第二个信号、云初令以及后会友期混写目录。常见根因是发行名、拼音/首字母、年份、S02 与默认 season=1、画质尾注和副本编号被混在身份判断里。修复必须保留错片、错季、空目录和合法多版本反例。
- **AI 助手**：previousJobId 只接受同用户、已成功且仍保留的服务端任务，历史候选由服务端重建，最多四轮并受 10000 字符预算和 TTL 约束。用户自己提交的 history 不构成可信候选身份。超时、取消、过期和模型/桥接 403 要分别记录。
- **记录动作**：后续群反馈只记脱敏关键词、时间窗、用户意图、机器人原答、期望结果、资源/目录阶段和是否真实重放。原始 QQ 号、群号、链接、Cookie、Token 和完整会话不进入仓库。

### weibo-empty

- **12月31日复发 · 贴吧四字标题无回执**　用户核实未发。线上先是 PREPARE_FAILED，配图修复后的另一次尝试为 UNKNOWN。上次验证止于上传和草稿，遗漏标题下限。真实编辑器拦截出站回放中，四字标题触发字数错误且无提交请求，补年份后产生一次请求。旧尝试无请求记录可追溯，不能据超时直接认定未发。
  - 新版标题按 5 至 31 字检查。经核实和授权，工作流仅补发原记录一次，回执 POSTED，账号内可读。旧版本确认、已有回执、同片多条历史及结果未核实均不得重发。见[编辑器回归](../../social-publisher/tieba-editor.test.mjs)和[并发认领](../../social-publisher/publish-task.mysql.integration.mjs)。
- **12月31日复检原分享**　线上一条 NORMAL 迅雷资源残留旧检查错误，阻止补发。之前只判断错误字段，未提供单独复检入口。保存目标后旧页面返回 409，刷新后按原网盘与地址复检有效才消除旧错误。复检不触发发布，结果不明、举报或版本变化不更新。见[工作流回归](../../backend/src/test/java/com/gying/movie/service/impl/AutomationActionServiceTest.java)。

- **12月31日贴吧海报准备超时**　线上新记录 PREPARE_FAILED。旧测试只覆盖空编辑器和纯文字。实测隐藏的视频封面输入框选图后没有正文上传请求，正文工具栏“图片”则返回成功码和图片编号。旧检查只找 HTTPS 缩略图，实际正文组件使用 HTTP 预览，且直接读取段落会多出空行。已改为核对上传回执、成图和原文段落。授权海报配模拟正文通过提交前校验，未发帖。缺图片编号、错误码或正文变化均停止，见 [浏览器回归](../../social-publisher/tieba-editor.test.mjs)。

- **12月31日复发 · Tieba cooldown or unresolved post**　线上仅一条贴吧 UNKNOWN，已超过 15 小时，仍拦截其他影片。上次修正回执识别无法追溯旧请求，冷却与待核实共用提示，等待不会解除 UNKNOWN。用户明确核实第二次未发后，单条结案为不可重试的 FAILED，保留原时间及原因，线上从 UNKNOWN 转为 CLEAR，未重发。反例为已有回执、在途、版本变化或仍处冷却期的记录。回归见 [隔离 MySQL](../../social-publisher/publish-task.mysql.integration.mjs) 和 SocialPublishingServiceTest。

- **12月30日晚贴吧再次 UNKNOWN**　首次经用户核实未发出，19:57 重新尝试后在指定吧、个人贴子列表均未见标题，无明确回执。页面新版使用 /c/c/thread/add_pc，原监听只认 /f/commit/thread/add，且提交前 Playwright 超时会误记 UNKNOWN。前次检查仅验证登录及空编辑器，无法追溯本次实际失败阶段。现按同源 POST、成功码及唯一有效主题 ID 判断，明确提交前准备超时为 PREPARE_FAILED。见 publish-task.test.mjs。第二次结果曾误设为可重试，已恢复 UNKNOWN，未第三次发送。

- 12月30日微博 09:00 计划已触发，旧自动规则仅选 RESOURCE_HUB，经目标去重后为零。手动预览没有覆盖定时链路。新增两平台按已确认 GYING 发布事件优先、影片更新时间倒序补位，UNKNOWN 按目标阻断。隔离回归见 AutomationCenterMySqlTest.dailyPublishingPrioritizesVerifiedGyingUpdatesThenFallsBackToNewestMovie。
- 贴吧新版首页能登录，吧页仍依赖旧 PageData 和旧编辑器，且自动计划在三层被禁用。新版指定吧名和空编辑器只读回放 READY，错吧名继续拒绝。见 SocialPublishingServiceTest.scheduledTiebaRechecksForumAndPublishesOneDailyChoice 和 social-publishing.browser.cjs，未试发。

- **日期与现象**：2026-12-29。用户看到微博界面“待处理”后没有后续。生产只读复核显示基础候选 289 部，但按目标和已有记录去重后普通自动候选为 0。
- **当前边界**：354 条 POSTED、4 条 UNKNOWN 保留，未重放 UNKNOWN。新增站内资源预览只读查询 604 部，未真实上传或发帖。
- **防复发**：页面区分无候选、排队、处理中、准备失败和待核对。只有明确 POSTED 才显示成功。

## 已解决或已有明确处理

| 问题 | 根因/处理 | 最终范围 |
| --- | --- | --- |
| 百度种子补全阻塞 | 11月18日单个LF/CRLF尾缀兼容，BTIH取原info字节并严格校验上传内容 | 17761保留三次失败审计后成功，官方两文件/目录/账号通过；父恢复10分钟1条，首18125成功 |
| TMDB空范围重复跑 | 11月2日配置360–500超过实测131页；新增末页/24小时冷却 | 首EMPTY_RANGE已验；11月15日起旧RANGE暂停，不继续作为当前采集故障 |
| 重复影片漏检/错绑 | 全库分页扫描、季与ID消歧、可信TMDB绑定及canonical消费者修复 | 11月11日66组+MobLand两字段、11月17日6组完成；7阻塞仍保留 |
| [入口502/空响应](#docker-forwarding) | 11月13日Docker恢复后nginx固定IP冲突、backend/MinIO宿主端口异常 | 动态网络/原容器正常重启后真实入口通过；WSL退出根因和资源压力未闭环 |
| 百度扫码黑窗 | 11月9日每分钟任务的控制台进程链；改GUI无控制台启动器 | 原参数/任务权限保持，三次自然观察0可见窗口、exit0 |
| 迅雷Token刷新 | 11月11日官方/risk初始化误拦截，精确修正导航/iframe等待 | 原两小时任务自然续期、同账号/原子写回/官方200通过 |
| QQ搜索错误落入AI | 11月2日插件发送失败后继续分流 | 失败即结束插件处理；真实helper通过，群内端到端另验 |
| QQ目录选错影片 | 11月3日第二部目录识别修复 | 仅2177重试成功、自有分享/资源NORMAL/回复通过；未群内实发 |
| 后端OOM/AI不可用 | 10月29日缓存按快照复用，heap768MiB/容器1280MiB；10月25日独立后台启动和有界30秒片库读取 | 冷/暖/TTL读取与入口通过，长期峰值和唯一终止原因仍有边界 |
| 访问日志大量4xx | 10月18日657条中655为旧错误评论GET | 正确GET /api/comments/{relateId}、POST /api/comments；正常401/404/405保留 |

## 未解决与待自然验证

| 事项 | 现有结论与下一步 |
| --- | --- |
| QQ 夸克目标目录变化 | 12月16日[隔离复现](../performance-execution.md#qq-wait-20261216)新分享后目标视频消失且 PanSou 无法检查时，临时选择仍可能返回链接。未确认线上发生。需分别验证已发布正常链接的降级、新转存确认无媒体、暂时读取失败及恢复，避免把目标变化误判为原分享失效 |
| 元数据 | TVmaze6小时实际轮次、版本变化/积压，TMDB→GYING新资源下载/上传，跨日重复跳过仍待自然观测；最后TVmaze回读11月19日22:37为18190 |
| 百度QQ挑战 | 11月22日QQ7/8为CHALLENGE_REQUIRED、尚无转存计划，需官方页面验证；23日来源fragment/提取码导致的BAIDU_NOT_READY误报已修。本地CONNECTED仍不代表上游实时有效，真实临时视频/自然删除待验 |
| 历史未知任务 | Quark2262远端结果、百度17584/17606/17622及原transport UNKNOWN保留，先精确只读对账；旧58条耗尽失败/旧RUNNING不批量重置 |
| 重复候选 | 7组仍被运行态、临时清理或身份冲突阻断，历史及新增不同影片的排除理由保留；不得凭名称自动合并 |
| 主机内存/代理信任 | 11月13日提交使用约85%为当时样本；资源耗尽原因、APP_TRUSTED_PROXIES精确地址失配待处理，不扩大网段信任 |
| MinIO/宿主路径 | 11月10日published-port异常有证据，后续peer健康/认证对象读取及11月13日恢复通过；未代backend本进程全部读取/上传 |
| AI质量 | 电影身份/核心主题、人物/年份边界、联网相关性仍不足；11月4日7轮完成但满足3/部分1/缺证2/未满足1、真人0，第一阶段未完成 |
| AI可靠性/计划 | 网站真实用户、在途回执/工具中间步骤、自然TTL/跨owner、长期usage/成本、增量索引、文档RAG/API Key/影视MCP仍待完善；边界见[AI架构](../ai-architecture.md)与[评测设计](../ai-evaluation.md#learning-evaluation) |
| 迅雷 | 11月13日六工作流全关；近20任务15条空间不足，精确容量受captcha阻断。密码/验证码/短信及独立refresh自然结果未闭环 |
| 重启/备份/恢复 | 10月27日实际重启、10月28日手动恢复及11月8日journal收尾有证据；完整自然维护/备份、异机/系统身份/离线私钥仍待验 |
| QQ/周榜/发布 | 官方主动消息、群内端到端、周榜自然出站、临时删除/配额、跨版本去重未全验；GYING两个发布RuntimeError与配图复制/分享原因未明 |
| 微博/UI/邮件 | 11月5日官方可查3自动+1手动帖子；列表按创建时间且不轮询，用户已找到帖子，尚无UI修复。3历史UNKNOWN、旧准备失败、他人可见性/真机/部分事务/Gmail免费域拒收保留 |
| 旧服务异常 | 10月18日QQ三次空值500、10月17日GYING三个503仍缺脱敏复现；后续正常请求不证明该边界修复 |
| 安全 | G01–G11、专用身份/IPv6/Cookie与key轮换/Access/origin JWT/共享网络等见[风险登记](../security/risk-register.md)，业务交付不关闭风险 |

旧5xx脱敏聚合位置为 G:/gying-tools/restart-20261018 下 readonly-aggregates、refs-and-5xx、5xx-followup、runtime-evidence、comment-route-probes；完整过程按[Git来源](README.md#git-history)读取。

### tieba-login-state

- **日期与现象**：2026-12-29。用户完成贴吧扫码后，页面仍提示“百度或贴吧需要额外验证”。
- **已证实根因**：官方首页切换到新版 UI，PageData.user.is_login 不再提供。独立 profile 的首页 HTTP 200，头像、同源“我的”入口，以及悬停后的“个人主页 / 账号设置 / 退出登录”同一菜单均可见。旧实现只认旧字段，因此把已登录状态误报为 VERIFICATION_REQUIRED。
- **修复与边界**：仅在官方根路径、无验证码或挑战、HTTP 成功，并同时确认新版账户菜单和同源个人入口时返回 AUTHORIZED。已有 profile 先只读检查，避免重启后无故要求重扫。贴吧发帖开关仍关闭，不会因登录而发帖。
- **回归与未验证**：发布器 60 项测试、浏览器模拟通过。生产部署后只读检查现有卷，不点击退出、不发帖。真实账号菜单改版、验证挑战和备份恢复仍需后续人工复核。
