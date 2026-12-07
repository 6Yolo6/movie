# AI 模型切换

项目的模型分两处配置，不能只改网页中的显示名称：

| 用途 | 服务与配置 | 默认 |
| --- | --- | --- |
| 工作区聊天、影视研究、语义向量 | 本机 `local-ai-agent` 的 `.local/model-providers.json` | 本地 Ollama；1.7B / 指令 4B / BGE-M3 |
| 夸克电影目录辅助识别 | Movie backend 私有运行环境 | 本地 Ollama 指令 4B |

Agent 配置说明见另一仓库 `docs/model-providers.md`。支持 `OLLAMA` 或 `OPENAI`（OpenAI 兼容外部 HTTPS API，也可接本机 LM Studio/vLLM 等兼容服务）；聊天、研究、向量独立配置。默认继续使用原本地模型。外部向量必须指定固定版本并另建匹配索引，不自动覆盖生产 BGE-M3 索引。

## 夸克目录识别

通过 backend 的现役私有 env 配置，Compose 的 backend `env_file` 会传入这些变量。保持既有覆盖层，只替换 backend；不要全栈重建或改变账号。

```dotenv
QUARK_DIRECTORY_AI_ENABLED=true
QUARK_DIRECTORY_AI_PROVIDER=OPENAI
QUARK_DIRECTORY_AI_BASE_URL=https://your-provider.example/v1
QUARK_DIRECTORY_AI_MODEL=your-structured-model
QUARK_DIRECTORY_AI_API_KEY_FILE=/app/private/model-api.key
QUARK_DIRECTORY_AI_STRUCTURED_MODE=JSON_SCHEMA
QUARK_DIRECTORY_AI_TIMEOUT_SECONDS=20
```

密钥文件须以独立只读挂载提供给容器，路径是容器内路径；不要写入镜像或 Git，也不要公网开放配置接口。本机兼容服务可使用 `http://host.docker.internal:<端口>/v1` 或回环地址，无密钥可省略认证。`OLLAMA` 使用原地址、不带 API 前缀。空 API 路径补 `/v1`，自定义前缀保留；外部地址必须 HTTPS，禁止 URL 凭据、查询参数与重定向。

默认 `JSON_SCHEMA`；站点仅支持 JSON 对象模式时可显式设为 `JSON_OBJECT`。无论 provider 如何，AI 只在确定性目录识别失败后参与，并须通过真实观测的目录 ID、片名、年份、续作和视频内容证据校验。超时、无效输出或证据不足仍拒绝转存，不允许将合集或其他续作误当目标片。

切换为外部站点意味着影片及目录证据将发送给该服务，须先确认其隐私策略。未提供站点/密钥时，本次上线仅增加可配置能力，不启用外部调用。API 密钥可由受保护环境提供 `QUARK_DIRECTORY_AI_API_KEY`，推荐独立私有文件；页面与验收报告不显示密钥。

## 数字片名与年份

影片标题中的数字不能当成发行年份：例如《银翼杀手2049》发行于 2017 年。目录匹配先排除完整目标片名中的数字，再核对目录/视频的发行年份；《银翼杀手2099》剧集和 1982 年原作仍不接受。资源识别通过不代表已执行转存或外部发布，真实发布按既有工作流授权和状态机处理。
