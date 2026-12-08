# 海报文件存储候选与迁移契约

[执行门禁](performance-execution.md#m2替换不必要的对象存储进程保留原图契约) · [当前部署](current-project-status.md) · [原图入口](../nginx/nginx.conf)

## 当前范围

这是 M2 的文件存储、HTTP读取和Java/Python写入候选，默认关闭，尚未部署或切换生产对象。现役 Java `PosterStorageService` 和 Python crawler 继续写 MinIO，nginx 与发布器也继续从 MinIO 读取。不能仅开启此候选并改 nginx 就宣称迁移完成；全量字节核验、增量收敛及回退仍是必须完成的后续工作。

候选沿用 Java、Spring 和现有 nginx 缓存。`app.poster-files.enabled=true` 创建 [FilePosterStore](../backend/src/main/java/com/gying/movie/service/impl/FilePosterStore.java)；只有另设 `app.poster-files.read-enabled=true` 才创建 [FilePosterController](../backend/src/main/java/com/gying/movie/controller/FilePosterController.java)。镜像准备阶段保持读开关关闭，不让不完整副本成为正式读取入口。`app.poster-files.directory` 必须是专用绝对目录，父目录已存在，不能指向旧 MinIO 内部目录。生产原生 Docker 卷的初始化、权限和挂载另经完整运维门禁，本候选不会自行挂载或改写生产卷。

## 文件与并发契约

对象键是不可解释的标识，UTF-8 长度不超过 1,024 字节；存储路径仅使用键的 SHA-256，不把对象键直接拼成磁盘路径。因此大小写不同或包含特殊字符的 S3 键不会映射为同一个 Windows 文件名，也不会成为路径穿越。

专用根目录含 `.gying-poster-files-v1` 归属标记、`metadata/<key-sha256>.json`、`pending/<key-sha256>.json`、`locks/<0..63>.lock` 和 `blobs/<key-sha256>/<random-version>.blob`。元数据记录原始键、不可变数据文件名、长度、独立内容 SHA-256、MIME、原始不带引号的 ETag、修改时间及受限对象响应头。multipart ETag 只作为不透明校验器保存，不当作内容摘要。`put(key, bytes, contentType)` 用于新图片；`importFrom/import_from`先取得同键锁再打开来源GET快照，原字节与响应头来自同一表示，避免先GET再等锁把新写入覆盖成旧副本。

写入先完整流式写入私有临时文件并验证声明长度，对数据文件执行 `force(true)`，原子发布不可变版本并同步目录，最后原子替换且同步元数据目录。原子移动或目录同步不受支持时失败，不降级为普通覆盖。新建存储根、锁及数据目录的目录项也同步；这要求 Linux 原生文件系统，Windows 上的无同步单测不构成生产持久性证明。

64 个固定锁桶同时使用进程内锁和 POSIX 记录锁，写入与“读元数据并打开数据文件”受同一锁保护；跨语言接入须使用相同键哈希/桶编号及 `fcntl` 记录锁，不能以 `flock` 冒充互通。读取打开后持有文件句柄，即使旧版本在覆盖后被移除，原请求仍返回对应旧元数据的完整旧字节。元数据、锁或数据目录异常及符号链接替换拒绝访问，不能把存储损坏误记成对象不存在。

已提交新版本后清理上一数据文件，失败保留且记录延期；中止发生在数据落盘、元数据发布前可能遗留不可达数据文件。当前没有自动扫描/删除孤儿文件的工具，迁移与长期运行门禁必须计入这些文件并制定安全回收策略。不要手工扫描生产 MinIO 底层目录代替 S3 导出，也不要删除未核对元数据引用的 blob。

## Java/Python写入与恢复

Java `app.poster-files.write-mode` 与 Python `GYING_POSTER_WRITE_MODE` 使用同样的 `minio/mirror/files` 三种值，默认都是 `minio`。Python文件路径由 `GYING_POSTER_FILES_DIRECTORY` 指定；[poster_files.py](../crawler/poster_files.py)和Java实现使用相同格式、键哈希、64桶及POSIX记录锁。两进程必须挂载同一原生卷并使用相同UID/GID；跨语言HTTP回调不参与写入，不产生backend↔crawler依赖环。

| 模式 | 写入顺序与失败行为 | 适用阶段 |
| --- | --- | --- |
| `minio` | 原MinIO写入；不读写候选文件层 | 默认/现役 |
| `mirror` | 同键锁内先暂存新字节并持久化pending，上传MinIO，读取其实际ETag/时间/MIME，再持久发布文件元数据并清pending；两侧完成才返回键 | 影子准备及切读后的回退保留期 |
| `files` | 只写文件，不初始化MinIO客户端或访问旧桶；有pending的键拒绝纯文件覆盖 | 完成全部迁移门禁后，尚未默认启用 |

MinIO与文件不是原子事务。上传已完成但响应/HEAD丢失、进程中止或本地发布失败时，MinIO可能已是新表示；保守保留pending，业务不返回该次成功，文件读取与纯文件写入对该键拒绝。不能删除标记“修好”它；必须保持原读入口，从MinIO在同键锁内重新GET导入并核验，或完整重试镜像发布，成功持久化后才清标记。中止后的pending和孤儿文件均进入切换审计；存在未决标记就不能切换或宣称即时回退。

Java上传/TMDB/季海报使用同一适配器。Python仍保留原prefix列举和尺寸/扩展优先级：`mirror`遇到已存在MinIO海报先导入其实际GET表示再返回；`files`仅对原有限候选键进行文件存在性/完整性检查，不做全目录扫描。失败不把未镜像的键登记为成功；正常`minio`链路保持。

## HTTP 读取契约

候选 `/media/**` 仅允许现有 `mv/tv/ac/tmdb/manual` 图片命名空间与 AVIF/WebP/JPEG/PNG/GIF 扩展，拒绝 `.`、`..` 路径段、私有前缀、非图片和写方法。存储层可以保留其他原始键，但此入口不会公开它们。请求参数不能覆盖 MIME、响应头或变成 S3 列举操作。

冷读先按打开句柄校验长度和 SHA-256，再由 Spring 的 Resource/ResourceRegion 转换器流式输出相同字节。响应使用原 MIME、ETag、修改时间及允许的 `Cache-Control`、`Content-Disposition`、`Content-Encoding`、`Content-Language`、`Expires`、`x-amz-meta-*`；不允许元数据注入 Cookie、认证或跳转头。

显式处理强/弱 ETag、通配与列表，遵守 If-Match/If-Unmodified-Since 和 If-None-Match/If-Modified-Since 的优先级；If-Range 不匹配或是弱校验器时发送完整表示。Spring 负责单段、多段、后缀与不可满足 Range，HEAD 不发送正文。同秒同大小覆盖必须改变基于内容的校验器，不使用文件长度与秒级修改时间拼造 ETag。不存在返回 404；损坏或存储故障返回 503，不返回部分图片。

原型验证发现：简单 nginx 静态 alias 会丢掉来源 ETag 的条件请求语义；完整静态方案需要额外校验请求、内部字节服务、NJS 头恢复和删除竞争回退。该原型已在隔离环境验证，但尚未被采用或部署。当前先比较“现有 backend 在缓存未命中时流式读取 + 原 nginx 缓存”，没有新增常驻进程；只有字节/MIME/条件请求一致且固定预算下总体收益成立，才决定最终读入口，不提前承诺 nginx 内核直出收益。

## 可重复验证

本机 Java17 定向回归：`mvn -q -Dtest=FilePosterStoreTest,FilePosterControllerTest,PosterStorageServiceTest test`。真实目录同步和跨进程行为必须在原生 Linux 卷验证：

```text
python -X utf8 tools/tests/poster_files_linux.py
python -X utf8 tools/tests/poster_files_linux.py --run
```

默认只展示计划；`--run` 使用已缓存固定镜像、新建且带唯一归属标签的测试卷、无外部网络的临时MinIO及仅共享其loopback的Maven/Python runner，非root、不挂载生产数据或凭据。临时桶使用随机fixture身份和归属标记，与生产对象无关。只移除本次核对标签的容器/测试卷，结果与日志保留于 Git 忽略的 `tmp/poster-files-linux-*`。测试包括真实fsync、原图与头、同秒改写、并发、Java/Python互读与记录锁、真实MinIO镜像、已打开读者、符号链接/损坏拒绝，以及数据/元数据/源写入后独立子进程立即退出的恢复；不等价于真实断电或宿主磁盘故障证明。

## 公开原图的验证副本

[poster_copy.py](../tools/maintenance/poster_copy.py)默认只读列举并输出计划；`--execute --output <仓库外新目录>` 从现有本机MinIO仅GET公开图片，不改源对象、桶策略、账号或正式入口。工具新建唯一标签的原生验证卷，接收进程无网络、1CPU/256MiB上限，不接收MinIO凭据；宿主以有界流传输，每张图分别在源流和落盘后计算SHA-256，核对长度、MIME、ETag、时间及允许元数据。限制最多30,000对象/2GiB，单对象不超过64MiB，开始前核验原生文件系统剩余空间。原始S3响应头来自同一GET快照；遇到标签、对象锁或加密等未承接语义即停止。

工具保存前后列表、每键摘要/元数据清单、worker源码hash及最终回执；验证卷保留，容器退出后移除，只删除本次标签核验过的容器。即使返回完整，也只表示复制窗口内逐对象验证与前后列表一致，不证明全局事务快照或不存在同秒改写；不能直接把验证卷接到生产。实际切换仍需全部写入者进入镜像、备份/恢复、pending审计和最终增量收敛；未完成继续MinIO主读。

[poster_copy_audit.py](../tools/maintenance/poster_copy_audit.py)对已完成回执及卷归属进行核验后，使用当前编译的Java读取器逐对象比对同一清单，包含SHA-256、长度和所有保存的表示元数据。参数为`--copy <副本输出目录> --output <新审计目录> --java <Java17路径> --libraries <现有runtime lib目录>`；无网络、1CPU/256MiB容器和128MiB Java堆，不携带MinIO凭据，不改正式入口，审计后保留验证卷。Java读取器初始化时可补齐其格式的目录/锁并同步，故仅用于独立验证卷，不作为生产卷的只读检查命令。

## 允许上线前的剩余门禁

1. 核对全部 Java/Python 写入与 nginx/publisher/备份读取者；迅雷 SDK 的独立云端 S3 上传仍需原依赖，不能因停 MinIO 就移除它。
2. 当前范围的加密备份、认证和隔离恢复通过；预算同时容纳原对象、新卷、备份、写入增量与回退保留期。全量从 S3 API 流式导出，核对每键、原始字节 SHA-256、长度、MIME、时间、ETag 和对象元数据，不能只比较数量或 ETag。
3. 全部写入者先接入共同适配协议。明确主存储、镜像写入失败、重试/幂等、每键互斥及中止恢复，未镜像成功的键不能悄悄参与切读。未解决双写不一致前保持 MinIO 主读。
4. 固定数据与 CPU/RAM/磁盘配额下比较冷/热读取、自然新增/覆盖、传输与后台 CPU/内存；既有 nginx 命中必须保留。当前测试未测出生产资源净节省，不计入实际收益。
5. 安全与备份入口随迁移更新，只暴露原图片路径，保留私有对象拒绝。切读后的新增/覆盖必须仍能在旧入口恢复；未追平时不承诺即时回退。自然周期通过后才单独停用旧 MinIO，删除旧副本另按对象清单确认。
