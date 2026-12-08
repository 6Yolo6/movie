# 海报文件存储候选与迁移契约

[执行门禁](performance-execution.md#m2替换不必要的对象存储进程保留原图契约) · [当前部署](current-project-status.md) · [原图入口](../nginx/nginx.conf)

## 当前范围

这是 M2 的文件存储与 HTTP 读取候选，默认关闭，尚未部署或迁移对象。现役 Java `PosterStorageService` 和 Python crawler 继续写 MinIO，nginx 与发布器也继续从 MinIO 读取。不能仅开启此候选并改 nginx 就宣称迁移完成；写入适配、全量字节核验、增量收敛及回退仍是必须完成的后续工作。

候选沿用 Java、Spring 和现有 nginx 缓存。`app.poster-files.enabled=true` 同时创建 [FilePosterStore](../backend/src/main/java/com/gying/movie/service/impl/FilePosterStore.java) 与 [FilePosterController](../backend/src/main/java/com/gying/movie/controller/FilePosterController.java)；`app.poster-files.directory` 必须是专用绝对目录，父目录已存在，不能指向旧 MinIO 内部目录。生产原生 Docker 卷的初始化、权限和挂载另经完整运维门禁，本候选不会自行挂载或改写生产卷。

## 文件与并发契约

对象键是不可解释的标识，UTF-8 长度不超过 1,024 字节；存储路径仅使用键的 SHA-256，不把对象键直接拼成磁盘路径。因此大小写不同或包含特殊字符的 S3 键不会映射为同一个 Windows 文件名，也不会成为路径穿越。

专用根目录含 `.gying-poster-files-v1` 归属标记、`metadata/<key-sha256>.json`、`locks/<0..63>.lock` 和 `blobs/<key-sha256>/<random-version>.blob`。元数据记录原始键、不可变数据文件名、长度、独立内容 SHA-256、MIME、原始不带引号的 ETag、修改时间及受限对象响应头。multipart ETag 只作为不透明校验器保存，不当作内容摘要。`put(key, bytes, contentType)` 用于新图片；带流、原 ETag/时间/头的重载用于保留来源表示。

写入先完整流式写入私有临时文件并验证声明长度，对数据文件执行 `force(true)`，原子发布不可变版本并同步目录，最后原子替换且同步元数据目录。原子移动或目录同步不受支持时失败，不降级为普通覆盖。新建存储根、锁及数据目录的目录项也同步；这要求 Linux 原生文件系统，Windows 上的无同步单测不构成生产持久性证明。

64 个固定锁桶同时使用进程内锁和 POSIX 记录锁，写入与“读元数据并打开数据文件”受同一锁保护；跨语言接入须使用相同键哈希/桶编号及 `fcntl` 记录锁，不能以 `flock` 冒充互通。读取打开后持有文件句柄，即使旧版本在覆盖后被移除，原请求仍返回对应旧元数据的完整旧字节。元数据、锁或数据目录异常及符号链接替换拒绝访问，不能把存储损坏误记成对象不存在。

已提交新版本后清理上一数据文件，失败保留且记录延期；中止发生在数据落盘、元数据发布前可能遗留不可达数据文件。当前没有自动扫描/删除孤儿文件的工具，迁移与长期运行门禁必须计入这些文件并制定安全回收策略。不要手工扫描生产 MinIO 底层目录代替 S3 导出，也不要删除未核对元数据引用的 blob。

## HTTP 读取契约

候选 `/media/**` 仅允许现有 `mv/tv/ac/tmdb/manual` 图片命名空间与 AVIF/WebP/JPEG/PNG/GIF 扩展，拒绝 `.`、`..` 路径段、私有前缀、非图片和写方法。存储层可以保留其他原始键，但此入口不会公开它们。请求参数不能覆盖 MIME、响应头或变成 S3 列举操作。

冷读先按打开句柄校验长度和 SHA-256，再由 Spring 的 Resource/ResourceRegion 转换器流式输出相同字节。响应使用原 MIME、ETag、修改时间及允许的 `Cache-Control`、`Content-Disposition`、`Content-Encoding`、`Content-Language`、`Expires`、`x-amz-meta-*`；不允许元数据注入 Cookie、认证或跳转头。

显式处理强/弱 ETag、通配与列表，遵守 If-Match/If-Unmodified-Since 和 If-None-Match/If-Modified-Since 的优先级；If-Range 不匹配或是弱校验器时发送完整表示。Spring 负责单段、多段、后缀与不可满足 Range，HEAD 不发送正文。同秒同大小覆盖必须改变基于内容的校验器，不使用文件长度与秒级修改时间拼造 ETag。不存在返回 404；损坏或存储故障返回 503，不返回部分图片。

原型验证发现：简单 nginx 静态 alias 会丢掉来源 ETag 的条件请求语义；完整静态方案需要额外校验请求、内部字节服务、NJS 头恢复和删除竞争回退。该原型已在隔离环境验证，但尚未被采用或部署。当前先比较“现有 backend 在缓存未命中时流式读取 + 原 nginx 缓存”，没有新增常驻进程；只有字节/MIME/条件请求一致且固定预算下总体收益成立，才决定最终读入口，不提前承诺 nginx 内核直出收益。

## 可重复验证

本机 Java17 定向回归：`mvn -q -Dtest=FilePosterStoreTest,FilePosterControllerTest test`。真实目录同步和跨进程行为必须在原生 Linux 卷验证：

```text
python -X utf8 tools/tests/poster_files_linux.py
python -X utf8 tools/tests/poster_files_linux.py --run
```

默认只展示计划；`--run` 使用已缓存固定镜像、新建且带唯一归属标签的测试卷、无网络 Maven runner 和非 root 测试进程，不挂载生产数据。只移除本次核对标签的容器/测试卷，结果与日志保留于 Git 忽略的 `tmp/poster-files-linux-*`。测试包括真实 fsync、原图与头、同秒改写、并发、跨进程锁、已打开读者、符号链接拒绝、损坏拒绝，以及在数据/元数据持久化边界用独立子进程立即退出后的恢复；不等价于真实断电或宿主磁盘故障证明。

## 允许上线前的剩余门禁

1. 核对全部 Java/Python 写入与 nginx/publisher/备份读取者；迅雷 SDK 的独立云端 S3 上传仍需原依赖，不能因停 MinIO 就移除它。
2. 当前范围的加密备份、认证和隔离恢复通过；预算同时容纳原对象、新卷、备份、写入增量与回退保留期。全量从 S3 API 流式导出，核对每键、原始字节 SHA-256、长度、MIME、时间、ETag 和对象元数据，不能只比较数量或 ETag。
3. 全部写入者先接入共同适配协议。明确主存储、镜像写入失败、重试/幂等、每键互斥及中止恢复，未镜像成功的键不能悄悄参与切读。未解决双写不一致前保持 MinIO 主读。
4. 固定数据与 CPU/RAM/磁盘配额下比较冷/热读取、自然新增/覆盖、传输与后台 CPU/内存；既有 nginx 命中必须保留。当前测试未测出生产资源净节省，不计入实际收益。
5. 安全与备份入口随迁移更新，只暴露原图片路径，保留私有对象拒绝。切读后的新增/覆盖必须仍能在旧入口恢复；未追平时不承诺即时回退。自然周期通过后才单独停用旧 MinIO，删除旧副本另按对象清单确认。
