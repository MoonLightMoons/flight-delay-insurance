# 前端启动与联调

前端基于 Vue 3、TypeScript、Vite，业务接口统一使用 `/api`。完整后端以 `business` 配置启动，详见[后端联调手册](../docs/design/backend.md)。

```powershell
cd frontend
npm ci
$env:API_PROXY_TARGET='http://127.0.0.1:8080'
npm run dev
```

打开 Vite 输出的本机地址。使用后端分配的旅客、运控员或保险管理员账号登录。前端随请求携带 Bearer 令牌，由后端校验角色和资源归属。历史统计由从库提供，条款检索须单独配置相应服务。精算助手通过后端白名单工具查询，当前界面采用关键词匹配和主动选择工具。

在地址后添加 `?demo=1` 可进入独立浏览器演示模式，全部业务数据为测试样本。点击「实际接口」切回真实登录。不需要为演示模式配置数据库。

构建检查使用 `npm run build`。本地隔离联调环境可设置 `VITE_LOCAL_TEST=true`，在界面标示人工测试数据。

可选浏览器回归测试使用 `npm install --no-save --package-lock=false playwright-core@1.66.0`，安装后执行 `npm run build` 和 `node --test tests/policy.test.cjs`。默认使用本机 Microsoft Edge，也可用环境变量 `CHROME_PATH` 指定 Chromium 可执行文件。
