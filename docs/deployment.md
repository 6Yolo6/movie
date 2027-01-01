# 部署与回滚

[文档导航](README.md) · [当前项目状态](current-project-status.md) · [开发测试](development.md) · [迁移与恢复](../MIGRATION.md)

## 1. 选择正确流程

| 场景 | 使用范围 |
| --- | --- |
| 既有环境小功能、无需SQL或迁移 | 默认按下方轻量流程：相关测试 → 部署受影响服务 → 简短入口验收 |
| 涉及迁移或复杂运维的业务增量 | 完整流程：验证候选 → 固定镜像 → 只替换受影响服务 → 真实入口验收 |
| 新服务器、跨主机或灾难恢复 | [迁移手册](../MIGRATION.md)：隔离目标、恢复与数据切换 |
| 表结构或数据变更 | [数据库](database.md)：单独审查增量、备份与恢复路径 |
| 安全加固 | [安全导航](security/README.md)：完整门禁与逐项授权，不混入普通业务发布 |
| 仅文档整理 | 链接/格式/事实一致性检查后提交；不重建服务或执行 SQL |

**相关测试或适用门禁失败、目标不清、操作难回退时，停止相应动作。** G01–G11 与完整安全门禁属于完整流程范围；小功能按下方用户明确约定的轻量流程执行。历史业务发布不意味着风险已消除。实际版本、镜像和恢复检查点只在[当前状态](current-project-status.md)及对应部署报告维护。

### 小功能轻量上线

按用户2026-11-15约定及[项目指令](../AGENTS.md)，既有环境的小功能开发改进，无需SQL脚本/手工改库且无表结构、数据或持久状态迁移时，相关测试通过后直接上线：

1. 完成实现和相关测试，按需构建受影响服务；已通过检查只因新改动或失败重跑。
2. 沿用现有生产Compose与配置，仅部署受影响服务，保留旧镜像；需要时同步已有host镜像指向。
3. 一次简短复核变更功能、真实入口及有界启动日志，随后提交推送并简要更新相关状态。

跳过全套运维snapshot/readiness、全栈基线、完整源码/产物清单、新加密备份、SQL dump、恢复演练、全栈验收和大证据包。沿用现有日常备份计划，不逐次扩充发布目录；host镜像指向更新也无需完整XML/ACL基线和加密备份。只读取相关状态/配置，管理员登录仅用于实际需要的动作。

SQL/表结构/数据或不兼容持久状态迁移、基础设施/凭据/安全变更、破坏性或难回退操作采用完整流程。既有无关告警或引用文档中的全套清单不自动扩大小改动范围；升级流程须说明本次具体风险。应用正常读写数据库不因此升级流程。

## 2. 部署前必须具备

本节的全套基线、备份和门禁适用于完整流程；小功能以上述轻量流程为准。

- 明确目标主机、实际检出目录、分支/提交、维护窗口和服务清单；保留无关工作树改动，不把未审查内容构建进候选。
- 使用[运维 Skill](../.agents/skills/gying-project-ops/SKILL.md)建立脱敏快照，运行就绪检查；记录容器 ID、镜像 ID、启动时间、原有重启计数、UID、网络/端口及挂载。
- 比较**实际有效配置**与仓库目标配置。现役部署使用显式 Compose 项目名 `gying-movie`、`docker-compose.prod.yml` 与经审查的运行覆盖文件；不能让目录名推导为另一个 `movie` 项目。
- 按变更范围完成[测试](development.md)，先构建/验证候选，再替换线上。镜像使用唯一标签并核对 ID 或 digest；保留旧镜像及同一套运行参数。
- 准备适用本次窗口的[加密备份](security/backup-plan.md)，验证清单、大小、hash 与完整认证解密；涉及恢复能力的门禁还需隔离恢复验证，不能用“备份文件存在”代替。
- 协调相关写入方与在途任务：Resource Hub、网盘转存、backend 发布调度、宿主机频道计划及手工入口按影响范围核对。记录暂停前开关并准备恢复；不批量关闭无关任务，不重置旧 RUNNING/UNKNOWN。
- 发布状态机涉及 backend/publisher 联动，必须先阅读[发布运维](social-publishing.md)。不能单边降级，也不能在外部结果不确定时强行切换。

## 3. Compose 与最小替换

仓库没有默认 `docker-compose.yml`。以下为 **PowerShell 模板**，覆盖文件与受影响服务必须来自本次审查，不是通用一键部署脚本：

    $repo = git rev-parse --show-toplevel
    Set-Location -LiteralPath $repo
    $overlays = @('<按原顺序逐项列出经审查的全部现役覆盖文件>', '<本次候选覆盖文件>')
    $compose = @('-p', 'gying-movie', '-f', 'docker-compose.prod.yml')
    foreach ($file in $overlays) {
        if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { throw '缺少已审核的生产覆盖文件' }
        $compose += @('-f', $file)
    }
    docker compose @compose config --quiet
    if ($LASTEXITCODE -ne 0) { throw 'Compose 校验失败，停止部署' }
    docker compose @compose ps

按运行容器的 `com.docker.compose.project.config_files` 与[部署与恢复基线](current-project-status.md#当前部署与恢复基线)核对完整顺序。不同服务可能停在不同版本。只切换镜像时，逐项比对环境、挂载与端口，若出现意外差异就停止。基础文件加最新镜像层也能通过语法检查，但可能漏掉中间层。

现役后端替换前，用 PowerShell 7 在内存中核对私有存储。禁止把完整配置写入聊天或日志。切换后复核实际只读挂载和密钥可读性，将百度宿主 `expectedBackendImage` 同步到已核验的运行镜像 ID。

    $cfg = docker compose @compose config --format json | ConvertFrom-Json -AsHashtable
    if ($LASTEXITCODE -ne 0 -or -not $cfg) { throw '无法读取合并配置' }
    $svc = $cfg.services.backend
    $key = @($svc.volumes | Where-Object { $_.target -ceq '/run/gying-ai' })
    $valid = $key.Count -eq 1 -and $key[0].read_only -and
        $cfg.volumes[$key[0].source].name -ceq 'gying-movie_ai-state-key' -and
        $svc.environment.APP_AI_STATE_KEY_FILE -ceq '/run/gying-ai/queue.key' -and
        $svc.environment.APP_AI_STATE_FILE -ceq '/app/data/ai-state/queue.bin'
    Remove-Variable cfg,svc,key
    if (-not $valid) { throw 'AI 私有存储配置不完整，停止部署' }

在候选、备份、写入协调及门禁均满足后，按清单替换：

    $affected = @('<本次受影响服务名>')
    docker compose @compose up -d --no-deps --no-build --pull never @affected
    if ($LASTEXITCODE -ne 0) { throw '替换未完成，保留现场并按回退方案处理' }

- 覆盖文件必须将清单内每个服务固定到已验证镜像；`--no-build --pull never` 不会替你固定标签内容。
- 不把不带服务清单的 `up -d --build` 当作日常升级；不要隐式启动 `embedded-deps`，已有外部依赖不得被替换或重复创建。
- 环境变量修改需要核对实际容器加载。前端 `NEXT_PUBLIC_API_URL` 是构建参数：生产保持空值走同域，SSR 的 `INTERNAL_API_URL` 指向内部 backend。
- 替换上游后，nginx 需要刷新容器地址。通常只校验和重载，不为此重建 nginx 或其他依赖：

    docker compose @compose exec -T nginx nginx -t
    if ($LASTEXITCODE -ne 0) { throw 'nginx 配置无效，不执行重载' }
    docker compose @compose exec -T nginx nginx -s reload
    if ($LASTEXITCODE -ne 0) { throw 'nginx 重载失败，检查真实入口与回退条件' }

## 4. 验收：由内到外

| 层级 | 必须核对 |
| --- | --- |
| 运行身份与配置 | 实际镜像/产物 hash、UID、环境摘要、挂载、端口/网络与审查一致 |
| 内部读取链路 | backend → DB/Redis/MinIO/source/publisher；frontend SSR → backend |
| 本机入口 | nginx 首页、详情、公共 API 和图片；不能只看容器 running |
| 公网入口 | 同样的真实页面/接口；匿名管理 API 拒绝，内部/QQ 路径不暴露 |
| 受影响 UI | 中英/明暗主题、手机和桌面、加载/失败路径及控制台错误 |
| 任务与外部副作用 | 目标、发布日志及有关任务与维护前基线对照，区分原调度自然运行和人工测试 |
| 未改服务 | 容器身份、启动/重启计数及配置保持基线；不假设所有历史重启计数都为零 |

连续观察窗口与日志检查要记录具体时间。HTTP 200、单测、mock API 和视口截图不是同一种证据；尤其[发布状态](social-publishing.md)需读取业务结果，不通过试发帖子验证健康。

真实转存、修复、扫码账号变更、群消息或发帖须另有明确范围和授权；没有执行则写“未验收”，不能写成功。Tunnel/代理出现间歇故障时保留独立问题，不归功于无关应用上线。

## 5. 回滚与退出条件

- 应用回滚前重新核对这段窗口内的数据、目标配置和外部结果；触发回退守护时先保留证据，不能自动恢复 SQL 或状态表。
- 仅应用故障且数据契约兼容：恢复记录过的旧镜像和有效配置，只替换受影响服务并重载 nginx，再完成同样的真实入口验收。
- 发布状态机联动回退按[发布文档](social-publishing.md#5-部署凭据更新与回滚)执行；新记录可能让旧版本不再安全。
- `movie_source_identity.external_id` 的 `utf8mb4_bin` 在应用回滚时保留，详见[数据库](database.md#4-外部来源-id-大小写)。
- 数据或外部副作用不兼容时停止自动回退，另行评审恢复/前向修复；禁止删除卷、清空历史、重放队列或全局 Docker 清理。
- 按维护前记录恢复被临时暂停的开关，保留原本禁用的项目；不能为了验收擅自启用新的发布计划。

## 6. 记录与交接

轻量交付通常3–5行：日期、变化/根因、最终测试/入口结果、必要回退/待办；只更新相关手册和一条台账，不默认新建长篇日期报告。已通过检查复用，只有新改动、失败或具体未决问题才补验。完整流程部署报告至少写清提交、构建日/上线日、实际镜像与服务范围、备份及回退位置、测试种类/数量/skip、入口与日志观察、外部操作是否发生、未完成门禁。随后只更新[当前状态](current-project-status.md)的相关章节，历史材料进[历史索引](history/README.md)。

Resource Hub、P2P、迅雷会话和 QQ 的操作详情从[文档导航](README.md)进入，避免在本部署手册重复可变配置和真实发布命令。
