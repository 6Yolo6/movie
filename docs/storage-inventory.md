# M1 存储盘点与清理门禁

本工具只读取镜像、容器、引用材料、受管 Agent JAR、构建缓存和指定 VHDX 的元数据；不删除、移动、压缩或清理任何对象，不授权全局 `prune`。

## 复现

```powershell
python -X utf8 tools/maintenance/storage_inventory.py --agent-root D:/ai/local-ai-agent --release-root E:/gying-tools/releases --previous-inventory <先前保护清单.json> --vhdx <现有Docker数据VHDX> --output <新的仓库外清单.json>
```

刷新已有系统时使用 `--previous-inventory`。旧受保护镜像按完整 ID 继承，旧 JAR 按摘要和路径继承；摘要变化只会标记完整性问题，不自动降级为可删。

## 安全与成本

- 在查询文件元数据前排除 `data`、`logs`、私密账号/凭据、个人材料、`.env` 和自生成 `m1-*` 清单；`rg` 同样剪枝，大小写不敏感。
- 拒绝文件或父目录的符号链接/Windows reparse point；不得借别名读取已排除的目录。
- 每份引用正文只读取一次，不保留全库正文；JAR 使用 1MiB 流式摘要，拒绝读取时变化的文件。
- 镜像 ID、标签或层、容器及记录中的 Agent 身份变化时停止生成候选清单。容器每批最多 40 个，采集前后核对 ID、名称、镜像、状态、启动时间和 Compose 配置文件标签。批次漏项、重复或返回额外 ID 时拒绝结果。仅取这些字段，不导出容器环境。
- 引用按完整标签的大小写敏感子串匹配，先按前八字符分组跳过不可能命中的标签。连续十六进制串只接受 8 到 64 位，按已排序镜像 ID 二分定位，短摘要冲突时保留全部命中。超过 64 位的串整体忽略。
- 记录身份一致不证明现役 OS 进程或已加载 JAR；清理前仍须原受管身份门禁及独立复核。

## 指标与授权

`inspect` 逻辑大小、Docker 列表大小、引擎 `Size−SharedSize`、BuildKit 展示估算和 VHDX/宿主存储是不同口径，不能相加或直接换算净物理回收。

`candidateImageUsageComplete=false` 时独有层合计保持未知，不默认为零；`netReclaimableBytes` 不因有候选就成为可释放承诺。缓存引用或恢复用途缺证时不准入清理。

只读 HTML 报告不启动删除服务、不包含删除入口。候选清理必须另行确认完整镜像 ID 或精确路径、恢复来源和现役/回退依赖；VHDX 压缩单独确认并安排维护窗口。

## 回归

`python -X utf8 -m unittest tools.tests.test_storage_inventory -v` 覆盖路径排除、链接、保护继承、引用匹配、流式摘要、未知账目及运行态变化拒绝。Windows 实际符号链接用例需要创建权限；已通过的隔离 Linux 回归补充真实链接/FIFO验证。

## 盘点成本复核

12月14日用相同解释器、相同前驱清单与 Git 版本，按旧新、新旧、旧新顺序运行。旧源码 SHA `88f58127…`，新源码 `fdd4909c…`。先将 14,596 份引用分成 132 批，每份正文只读一次，逐文档核对三对结果。7,981 个镜像引用命中均一致。单独匹配中位 23.16 → 7.30 秒。

完整 `collect` 每次启用独立进程，关闭分析器。将容器及每镜像的容器名称排序，逐项比较镜像、层、引用、保护理由、JAR、容器、Agent 身份、前驱与汇总。六次摘要一致，`regular` 缺失快照与未知净回收均保留。墙钟三对分别为 110.10 → 97.25、126.62 → 106.41、116.61 → 93.51 秒，中位降低 16.61%。Python 进程 CPU 中位降 31.62%，峰值工作集降 5.08%。CPU 和峰值未覆盖外部命令及 Docker 引擎。首组带分析器的读取时间差异过大，进程 CPU 还增加 5.27%，保留诊断记录，未混入正式交叉对照。

仓库外 `E:/gying-tools/releases/performance-m0-20261208/` 下 `m1-reference-paired-20261214-0122.json` 和 `m1-inventory-paired-20261214-013428.json` 保存逐批数值。Windows 14 项通过、1 项链接权限跳过，隔离 Linux 15 项全过。后续清理仍须重新核对实际对象和恢复依赖。
