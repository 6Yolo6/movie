# Frontend

Next.js App Router 前端，使用 React、Ant Design、Zustand 和 i18next。依赖版本以 [package.json](package.json) 和锁文件为准；本仓库构建镜像使用 Node.js 22。

## 本地运行

先阅读[开发隔离要求](../docs/development.md#1-环境与隔离)，以下命令均在 `frontend/` 执行：

    npm ci
    npm run dev

在不含生产配置的检出目录创建 `.env.local`：

    NEXT_PUBLIC_API_URL=http://localhost:8880
    INTERNAL_API_URL=http://localhost:8880

- 浏览器使用 `NEXT_PUBLIC_API_URL`；生产构建留空以走 nginx 同域 `/api`。
- 服务端使用 `INTERNAL_API_URL`；生产 Compose 中连接内部 backend，不能把内部 Docker 主机名暴露为浏览器 API 地址。
- `NEXT_PUBLIC_*` 在构建时固化，修改运行时环境不等于改好了浏览器地址。

## 校验

依次执行，任一失败先处理，不把后续成功掩盖为整套通过：

    npx next typegen
    npx tsc --noEmit
    npm run lint
    npm run build

package 中 `start` 为 `next start`；生产容器则由 Dockerfile 使用 standalone 的 `node server.js`，不能把本地脚本等同线上部署。此 package 没有 `npm test`，浏览器入口和 Node 定向回归在[开发与测试](../docs/development.md#3-常规回归入口)。

## 选片、搜索和后台联动

- 首页展台支持按键、滑动和点选海报。浏览器返回时按影片 ID 恢复展台，原片已离榜则显示当前第一部。从片架进详情后返回可继续浏览原位置，新开首页从头开始。搜索框和移动端抽屉里的热词随片名长度展开，长词自动换行。清除按钮退出已提交的关键词搜索，Esc 仅收起热词。详情页可跳到资源区，未登录时会保留站内返回路径。
- 后台按 / 聚焦功能搜索，手机从全部功能进入。影片资料、资源、自动化与任务之间按影片 ID 跳转。同名影片按 ID 区分。切换设置页语言会保留编辑值，刷新前会提醒未保存的改动。
- 运行前端生产构建后，将 WEB_TEST_BUILD_DIR 指向 .next，设置 PLAYWRIGHT_MODULE 和 BROWSER_CHANNEL，再从仓库根目录运行 node tools/tests/admin-library.browser.cjs。接口由本地测试拦截，不需要真实账号或发布权限。

## 手机端检查

- 360/375/390/430px：卡片、长标题、筛选与分页不横向溢出，主要操作保留至少 44px 操作区。
- 检查中英、明暗主题、加载/失败/空状态，以及切换桌面宽度时草稿不丢失。
- 发布页面遵守[统一重试规则](../docs/social-publishing.md)；不能因小屏布局放开在途/不确定记录。
- 无水合错误与视口回归只是模拟浏览器证据，真机键盘、触摸和 iOS/Android 行为需要另行验收。

开发约定见[开发文档](../docs/development.md)，已部署范围见[当前项目状态](../docs/current-project-status.md)。
