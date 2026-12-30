# 更新记录

本项目按 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 的格式记录里程碑；版本号沿用 Maven 工程当前版本。

## [0.1.0-SNAPSHOT] - 2026-12-17（收尾交付）

### 新增

- `start-web.cmd`：一键启动包装脚本，避免 PowerShell 执行策略拦截 `.ps1`。
- `.env.example`：可选环境变量速查清单（本项目不会自动加载 `.env`）。
- `.editorconfig`、`.gitattributes`：统一编码、缩进与行尾约定。
- `docs/验收指南.md`、`docs/交付说明.md`、`docs/能力对照与验收记录.md`：可直接交付的验收、能力与验证记录。
- 将银行流水核对测试所需的三份虚构 Excel 夹具内置到 `src/test/resources/fixtures/bank-reconciliation/`，测试不再依赖仓库外的 `../outputs` 目录。

### 变更

- 重写 `README.md`：按“简介 → 功能 → 技术栈 → 快速开始 → 配置 → 使用 → 结构 → 测试 → 安全 → 边界 → FAQ”的标准结构组织，全部链接改为仓库内文档。
- 整理目录：`audit-mcp.mjs`、`connectors.json` 归入 `mcp/`；`compose.yaml`、`audit-etcd.yaml` 归入 `docker/`；`P2验收.md` 更名为 `docs/验收指南.md` 并按当前实现更新。
- `start-web.ps1`：
  - 默认不再强制设置 Ollama、嵌入端点或 Milvus 相关环境变量；未配置这些可选项时使用本地 SQLite 与全文检索即可。
  - 新增 `-Milvus` 开关，按需通过 `docker/compose.yaml` 启动 Milvus。
  - `-Build` 现在会在打包前执行前端测试（`npm test`），并用 `mvn clean package` 做干净构建。
  - 保留本机 Node.js 的 STDIO 审计工具自动注册与已存在专项镜像的自动绑定。
- `frontend/package.json` 新增 `npm test` 脚本。
- `.gitignore` 补齐 IDE、系统文件与临时日志忽略项。

### 修复

- 前端单测中已过时的 `<Creation key=` 断言改为当前实现的 `<Creation mode=` / `/creations/` 断言，`npm test` 恢复通过。
- 移除测试中对缺少夹具时“静默跳过”的假设，夹具缺失会直接失败。

### 清理

- 归档并移出工作区：`.runtime/`（历史日志、旧 JAR 备份）、`.shenji-data/`（旧运行库与工作区数据）、`.idea/`、`target/` 旧构建产物、`frontend/node_modules/`、`frontend/dist/`、重复的 `examples/Milvus审计案例.zip`。
- 工作区仅保留源码、文档、样例与一个最终构建的 `target/shenji-p2.jar`。

[0.1.0-SNAPSHOT]: #
