# 审计数字人工作台 · Shenji Web

面向审计与专业核查场景的**本地优先 AI 工作台**：把对话、文件工作区、知识库、工作流、专项工具箱、数据库查询和可追溯的审计底稿放在同一个界面里。所有内置样例均为虚构数据。

![审计数字人工作台首页](docs/images/home.png)

<p>
  <img alt="Java" src="https://img.shields.io/badge/Java-17%2B-007396" />
  <img alt="Spring Boot" src="https://img.shields.io/badge/Spring%20Boot-4.2.0-6DB33F" />
  <img alt="React" src="https://img.shields.io/badge/React-19.2-61DAFB" />
  <img alt="SQLite" src="https://img.shields.io/badge/SQLite-3.51-003B57" />
</p>

## 目录

- [项目简介](#项目简介)
- [功能特性](#功能特性)
- [技术栈](#技术栈)
- [快速开始](#快速开始)
- [配置说明](#配置说明)
- [使用指南](#使用指南)
- [项目结构](#项目结构)
- [测试与验证](#测试与验证)
- [安全与合规](#安全与合规)
- [已知边界](#已知边界)
- [常见问题](#常见问题)
- [文档与交付物](#文档与交付物)

## 项目简介

审计数字人工作台以对话为入口。用户可以直接描述审计目标并上传资料，由智能体选择内置 Skill 或工作流；也可以在同一个对话框里选定场景。助手回复下方保留核查结果、执行时间线、原表证据和交付物，后续消息可以继续使用同一对话的冻结文件版本。切换工作模式后可同时查看项目文件和对话。

- **开箱即用**：交付包内含预构建的 `target/shenji-p2.jar`，只需要 JDK 17 或更高版本即可启动，无需数据库服务、无需 API Key、无需联网即可用本地模拟模型完成银行流水核对等基础验收。
- **本地优先**：数据默认保存在项目下的 `.shenji-data/`（SQLite + 工作区文件），联网、云模型、Milvus、Docker 沙箱均为可选能力。
- **可追溯**：核查结果保留源表行号、冻结的输入版本、工具调用与审批记录，可生成七种格式的交付物。
- **单机单进程**：服务只监听 `127.0.0.1`，打开浏览器即用；不依赖外部数据库或缓存服务。

## 功能特性

| 模块 | 能力 |
| --- | --- |
| 对话与智能体 | 自动识别通用问答、联网搜索、知识库问答、审计执行、外部委派与工作流；内置银行流水核对、工程造价复核、数据疑点核查三个 Skill；低/中/高/超级四档推理，超级模式并行运行资料核验与独立复核子任务；执行前人工确认、驳回、重试与 SSE 断线续传 |
| 审计底稿与交付 | 同一审计结果生成 XLSX、DOCX、PPTX、PDF、HTML、Markdown、JSON 七种格式；保留匹配 / 待复核 / 未匹配明细与原表证据；缺列等业务问题会拦截而不产出正式交付物 |
| 文件工作区 | 目录导入、中文路径、表格 / Word / PDF 预览；文本与可编辑 Word 正文段落按基准版本保存、回看差异；源表行可打开对应输入文件 |
| 知识库与记忆 | 多库管理、分块与索引重建、RAG / Wiki 收录、统一搜索；默认 SQLite 全文检索与本地向量回退，可接 OpenAI 兼容 Embeddings；可选 Milvus。长期事实可增删改，支持 `/compact` 压缩与 `/clear` 清理活跃上下文 |
| 工作流 | React Flow 画布、模板与 `.flow.json` 导入、版本发布、逐节点时间线与人工复核、断点续跑；三个入口（画布 / 对话 / MCP）复用同一发布版本与冻结资料；提供项目 Bearer 令牌保护的 MCP 服务 |
| 工具箱 | 财务账套查看、报销审核、表格合并、模糊匹配、OCR、语音转写、旧文档转换、文本抽取、脱敏还原、图像相似度、篡改辅助检测、DXF 图纸审计、GIS 空间分析、网页正文取证，共 14 项（部分依赖 Docker 专项 Worker） |
| 数据库 | 导入 SQLite 并只读查看表结构与行数据；PostgreSQL 只读账号 + 授权视图的远端查询与快照；工作流数据库节点使用同一只读服务与冻结版本 |
| 模型 | 离线本地模拟模型；内置 DeepSeek（读取进程环境变量）；在「设置 → 模型」新增 DeepSeek、OpenAI、OpenAI 兼容模型；可选 Ollama；API Key 本机加密保存 |
| 上下文与扩展 | 自定义 Skill / 智能体（草稿、发布、启用、版本）；MCP Streamable HTTP / STDIO、A2A、ACP 文本委派；工具掩码与调用记录；随附两个本地 STDIO 审计工具（金额精确合计、日期间隔） |
| 联网与多模态 | Brave Search 或 SearXNG 联网搜索；限定域名 HTTPS 网页取证；AI 创作（图片生成、图片识别、语音转写、文字朗读，需 `DASHSCOPE_API_KEY`） |
| 设置与界面 | 外观（含深色）、通知、运行时、模型、记忆、知识库、工具、工作流、沙箱、数据库、GIS 地图、身份与认证；响应式布局适配 375px 窄屏 |

## 技术栈

- **后端**：Java 17+、Spring Boot 4.2.0、Spring MVC、Spring Security、Spring JDBC、Flyway、SQLite JDBC 3.51.2.0、Spring AI 2.1.0（DeepSeek / OpenAI）、Spring AI Alibaba Graph 2.1.0.1、MCP Java SDK 2.2.0、PDFBox 3.0.7、Apache POI 5.5.1、commons-csv 1.14.1、jsoup 1.23.1、PostgreSQL JDBC 42.7.5、JNA 5.18.1
- **前端**：React 19.2、Vite 7.3.8、Tailwind CSS 4.3、Radix UI、@xyflow/react 12.10、react-markdown、DOMPurify、lucide-react
- **运行时**：Node.js `^20.19.0 || >=22.12.0`（仅构建/开发时需要）、Maven 3.9+（仅构建时需要）、JDK 17+（运行与构建）
- **可选组件**：Docker（Milvus、专项 Worker、脚本沙箱）、Ollama（本地模型 / 嵌入）、Brave Search / SearXNG、PostgreSQL 只读库

已在本轮交付环境验证：Windows 10/11、Windows PowerShell 5.1、Eclipse Temurin JDK 21.0.13.1、Maven 3.9.16、Node.js 24.16.0、npm 11.13.0。构建目标为 Java 17 字节码。

## 快速开始

**从 GitHub 克隆后首次启动**需要 JDK、Node.js 和 Maven。仓库不提交 `target/`。Windows 用户可运行 `start-web.cmd` 自动构建。已有旧 JAR 时请运行 `start-web.cmd -Build`，否则会继续使用旧版本。下文提到的预构建包和历史校验和仅对应 2026-12-17 的交付包。

### 环境要求

| 场景 | 需要安装 |
| --- | --- |
| 直接运行交付包 | Windows + PowerShell 5.1+ + JDK 17+ |
| 从源码重新构建 | 上述环境 + Node.js 20.19+（或 22.12+）+ Maven 3.9+，首次构建需访问 npm / Maven 仓库 |
| 非 Windows 系统 | 可用 `java -jar target/shenji-p2.jar` 手动启动（不经过 `.ps1` 脚本） |
| 可选能力 | Docker Desktop（Milvus / 专项工具 / 沙箱）、Ollama（本地模型）、相应服务的 API Key |

### 一键启动（推荐）

在本目录双击 `start-web.cmd`，或在终端执行：

```powershell
.\start-web.cmd
# 等价写法（若 PowerShell 执行策略允许运行脚本）：
.\start-web.ps1
```

- 看到 `Shenji Web: http://127.0.0.1:8080/` 后打开该地址。
- 默认只需 JDK：脚本直接启动随包提供的 `target/shenji-p2.jar`。若 JAR 不存在（例如只拷贝了源码），会自动执行完整构建。
- 停止服务：在启动窗口按 `Ctrl+C`。
- 首次启动会自动创建运行数据目录 `.shenji-data/`，无需手工建库或执行迁移。

`start-web.ps1` 参数：

| 参数 | 说明 |
| --- | --- |
| `-Port <1-65535>` | 监听端口，默认 `8080` |
| `-Build` | 重新构建：`npm ci` → `npm test` → `npm run build` → `mvn clean package`（含后端测试） |
| `-Milvus` | 通过 `docker/compose.yaml` 启动可选 Milvus；失败时给出警告并回退本地 SQLite 检索 |
| `-BuildSpecialist` | 重新构建专项 Worker 的 Docker 镜像 `shenji-specialist:1`（需要 Docker） |

示例：`.\start-web.cmd -Port 8081`、`.\start-web.ps1 -Build`、`.\start-web.ps1 -Milvus`。

也可以直接启动预构建 JAR（端口取 `--server.port` 或环境变量 `PORT`）：

```powershell
java -jar target/shenji-p2.jar --server.port=8080
```

### 首次使用（离线 1 分钟体验）

1. 打开 <http://127.0.0.1:8080/>。首次运行会自动创建「默认项目」（也可点「新建项目」另建），模型保持默认的「本地模拟模型」。
2. 首页选择「银行流水核对」，点「载入审计样例」，再发送。
3. 等待任务完成，查看匹配 5 行、待复核 3 行、未匹配 4 行的结果，以及源表行号、执行时间线和下载的 Excel 底稿。
4. 更多场景（工程造价、数据疑点、缺金额列拦截、人工确认、七种交付、工作流、知识库、MCP）见 [验收与演示指南](docs/验收指南.md)。

> 本地模拟模型只用于离线流程验收；真实语义分析、联网与工具调用需要配置可用的云模型或 Ollama（见 [配置说明](#配置说明)）。

### 从源码构建

```powershell
.\start-web.ps1 -Build
```

等价的手工步骤（在项目根目录）：

```powershell
cd frontend
npm ci
npm test
npm run build
cd ..
mvn -B --no-transfer-progress clean package
```

- `mvn package` 会把 `frontend/dist` 打入 JAR 的 `static/`，产物为 `target/shenji-p2.jar`。
- 如果 PowerShell 因执行策略无法运行 `npm.ps1`，请改用 `npm.cmd`（启动脚本已使用 `.cmd` 入口规避）。
- 仅想跳过测试时可用 `mvn -DskipTests package`，但交付前建议运行完整测试。

### 开发模式

```powershell
# 终端 1：后端，默认 http://127.0.0.1:8080
mvn spring-boot:run

# 终端 2：前端热更新，http://127.0.0.1:5173
cd frontend
npm ci
npm run dev
```

Vite 将 `/api` 代理到 `http://127.0.0.1:8080`；可用环境变量 `SHENJI_BACKEND` 指向其他后端地址。

## 配置说明

### 数据目录

| 项 | 默认值 | 说明 |
| --- | --- | --- |
| 数据目录 | `./.shenji-data/`（可用 `SHENJI_HOME` 修改） | 包含 `shenji.sqlite3`、`workspace-blobs/`、`model-vault.key`（非 Windows 上保存自配模型密钥的 AES-GCM 主密钥）等 |
| 备份 | 停止服务后复制整个数据目录 | 运行中请勿手工修改 SQLite 文件 |
| 重置 | 停止服务后删除数据目录，再次启动自动重建 | 会清空项目、任务、知识库与自配模型凭据，请先备份 |

### 环境变量

所有可选项均有离线默认路径；**未配置时不会阻塞启动**。完整带注释的示例见 [.env.example](.env.example)（本项目不会自动加载 `.env`，请设置为系统或当前终端的环境变量）。修改环境变量后需重启服务。

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `SHENJI_HOME` | `./.shenji-data` | 运行数据目录；相对路径以启动时的工作目录为准 |
| `PORT` | `8080` | `java -jar` 直接启动时的端口；`start-web.ps1` 用 `-Port` |
| `DEEPSEEK_API_KEY` | 未设置 | 内置 DeepSeek 模型档案的 API Key（仅从启动进程环境读取） |
| `SHENJI_DEEPSEEK_MODEL` | `deepseek-flash` | 内置 DeepSeek 模型 ID |
| `SHENJI_DEEPSEEK_BASE_URL` | `https://api.deepseek.com` | 内置 DeepSeek API 地址 |
| `SHENJI_OLLAMA_MODEL` | 未设置 | 设置后在界面注册 Ollama 模型档案（地址 `http://127.0.0.1:11434/v1`） |
| `SHENJI_EMBED_URL` | 未设置 | 知识库默认嵌入端点完整 URL；设置后默认知识库设置使用 HTTP + `bge-m3` + 此变量 |
| `SHENJI_MILVUS` | 未设置（按关闭处理） | `true` 时启用 Milvus；服务不可用自动回退 SQLite 向量。用 `start-web.ps1 -Milvus` 可自动拉起随附服务 |
| `SHENJI_BRAVE_SEARCH_API_KEY` | 未设置 | Brave Search 凭据；与 SearXNG 同时配置时优先 |
| `SHENJI_SEARXNG_URL` | 未设置 | 自建 SearXNG 地址（需启用 JSON 输出；HTTPS 或本机 HTTP） |
| `SHENJI_WEB_FETCH_HOSTS` | `www.audit.gov.cn,www.gov.cn,www.mof.gov.cn,www.stats.gov.cn` | 允许网页正文取证的 HTTPS 域名，逗号分隔 |
| `SHENJI_PDF_FONT` | 自动探测系统字体 | 缺少可用中文字体时，指向可嵌入的 TTF 文件 |
| `SHENJI_MCP_STDIO_PROFILES` | 未设置 | 本机可信 STDIO MCP 程序注册表（JSON）。启动脚本会在检测到 Node.js 时自动追加 `audit-total`、`audit-days` |
| `SHENJI_ACP_PROFILES` | 未设置 | 本机可信 ACP 适配器注册表（JSON：`command`、`args`、`envRefs`） |
| `SHENJI_CONNECTOR_*` | — | 「外部连接」引用的凭据环境变量名必须以该前缀开头 |
| `SHENJI_WORKFLOW_WORKER_IMAGES` | 未设置 | 脚本节点运行时到本地 Linux 镜像完整 `sha256:` ID 的 JSON 映射（`python` / `node` / `shell`） |
| `SHENJI_SPECIALIST_WORKER_IMAGE` | 未设置 | 专项 Worker 镜像完整 `sha256:` ID；启动脚本发现本地 `shenji-specialist:1` 时自动设置 |
| `SHENJI_WORKFLOW_DOCKER` | `docker` | 容器 CLI 可执行文件名 |
| `SHENJI_WORKFLOW_DOCKER_HOST` | Windows 为 `npipe:////./pipe/dockerDesktopLinuxEngine`；其他系统为 `unix:///var/run/docker.sock` | 仅允许本机容器服务地址 |
| `DASHSCOPE_API_KEY` | 未设置 | 「AI 创作」四项多模态能力的通义千问凭据 |
| `SHENJI_BACKEND` | `http://127.0.0.1:8080` | 仅 Vite 开发服务器使用，指定 `/api` 代理目标 |

> `start-web.ps1` 不再强制设置 Ollama、嵌入端点或 Milvus 环境变量。需要本地模型/语义检索时，请按上表显式设置。云端模型的 API Key 建议在「设置 → 模型」中保存（本机加密，不上传）；或只把 `DEEPSEEK_API_KEY` 放进启动进程环境。

## 使用指南

- **对话**：在首页直接输入目标并上传资料，或选择场景（银行流水核对、工程造价审计、数据疑点核查、财务报表分析、会议纪要分析）。输入框可切换联网模式、推理模式、模型和运行设置（本轮知识库 / 技能 / 连接器 / 人工确认）。
- **任务与证据**：回复下方「执行过程」「工具调用」展示意图、工具状态、搜索来源、词元统计；任务记录保留运行摘要、审批按钮与交付物下载。
- **工作区**：在项目中管理文件与版本，编辑文本或 Word 正文并提交新版本、比较差异；明细中的源行可直达输入文件预览。
- **知识库**：建库 → 上传工作区资料或从项目选择 → 设置分块 → 索引 → 试搜；检索命中保留原文定位与版本引用。
- **工作流**：新建模板或导入 `.flow.json` → 预检 → 发布固定版本 → 在画布 / 对话 / MCP 运行。详见 [验收指南](docs/验收指南.md) 与画布内提示。
- **恢复与排障**：任务状态、SSE 重连游标、审批与运行事件保存在 SQLite 中；进程重启后可继续未完成任务。

## 项目结构

```text
shenji-web/
├─ src/
│  ├─ main/java/cn/shenji/web/     # 后端：audit, capability, config, context, database,
│  │                               #       graph, intent, knowledge, model, project,
│  │                               #       run, search, toolbox, workflow, workspace
│  ├─ main/resources/              # application.yml、Flyway 迁移、内置 Skill、能力目录
│  └─ test/                        # JUnit 测试与内置虚构夹具（src/test/resources/fixtures）
├─ frontend/                       # React + Vite 前端（src、public/samples、vite.config.js）
├─ specialist-worker/              # 可选专项 Worker：Dockerfile、worker.py
├─ mcp/                            # audit-mcp.mjs（STDIO 工具）与 connectors.json（导入样例）
├─ docker/                         # compose.yaml、audit-etcd.yaml（可选 Milvus）
├─ examples/                       # 自定义 Skill 示例、Milvus 知识库验收脚本与案例
├─ docs/                           # 验收指南、交付说明、能力对照记录、界面截图
├─ start-web.ps1 / start-web.cmd   # 一键启动 / 构建入口
├─ pom.xml                         # Maven 工程（finalName = shenji-p2）
├─ .env.example                    # 可选环境变量速查
├─ .editorconfig / .gitattributes / .gitignore
├─ CHANGELOG.md
└─ README.md
```

运行时生成、不纳入交付源文件的目录：`target/`（保留最终 JAR 时也仅保留 `shenji-p2.jar`）、`frontend/node_modules/`、`frontend/dist/`、`.shenji-data/`、`*.log`。

## 测试与验证

[自动验收流程](.github/workflows/acceptance.yml) 在推送和拉取请求时运行。完整打包必须先构建前端，单独运行 Maven 不会生成静态资源。可在 PowerShell 中按顺序执行以下命令，每步成功后继续。

```powershell
npm.cmd --prefix frontend ci
npm.cmd --prefix frontend test
npm.cmd --prefix frontend run build
$env:AUDIT_TEST_NODE = (Get-Command node.exe).Source
mvn.cmd -B -ntp clean verify
python scripts/smoke.py
```

冒烟脚本需要 Python 3.10+，使用临时数据目录和随机本机端口，检查健康接口、首页脚本和样式、创建中文项目及重启后读取。PDF 测试需要中文 TrueType 字体，缺少时会跳过，可通过 `SHENJI_PDF_FONT` 指定。人工验收和可选服务见[验收指南](docs/验收指南.md)。

```powershell
# 后端测试（JUnit 5 + Spring Boot Test + 内嵌 HTTP 端口）
mvn -B -ntp test

# 前端测试（Node 内置测试运行器）
cd frontend
npm test

# 前端生产构建
npm run build
```

- 本轮收尾验证结果、构建环境与冒烟记录见 [docs/交付说明.md](docs/交付说明.md)。
- Maven 测试默认有 1 项按环境变量跳过的联调用例 `AuditStdioTest`（见 `src/test/java/cn/shenji/web/capability/AuditStdioTest.java`）。如需实跑随附 STDIO 工具：

  ```powershell
  $env:AUDIT_TEST_NODE = (Get-Command node).Source
  mvn -B -ntp -Dtest=AuditStdioTest test
  ```

- 测试夹具已随项目内置，不依赖仓库外目录或真实业务数据；核心规则测试使用 `src/test/resources/fixtures/` 下的虚构 Excel。

## 安全与合规

- **仅本机访问**：服务绑定 `127.0.0.1`，没有为本地界面提供多用户登录。请勿直接暴露到局域网或公网；如需远程使用，请在其前增加带认证和 TLS 的反向代理。
- **凭据**：`DEEPSEEK_API_KEY` 等只从启动进程环境读取，不写入数据库；在界面保存的模型 API Key 使用 Windows DPAPI（非 Windows 使用本机 AES-GCM）加密，密钥文件位于数据目录，请与数据目录一并妥善备份、不要提交到版本库。
- **外部数据边界**：联网搜索会把查询词发给所选搜索服务；使用云端模型、云端嵌入或 AI 创作时，相关上下文/资料会发送到相应服务，请先脱敏并确认授权。离线基础功能不会外发数据。
- **工具与沙箱**：外部 MCP / A2A / ACP 连接默认未批准，需逐条编辑批准；脚本沙箱与专项 Worker 以无网络、只读根文件系统、非特权用户运行；STDIO/ACP 本机程序由管理员在启动环境中注册，请只登记可信程序。
- **数据与结论**：所有样例和演示数据均为虚构；AI 输出可能存在错误，审计结论、底稿和报告必须由具备资质的专业人员复核，不构成正式审计意见或法律意见。
- **上传限制**：常规附件单文件 50 MB、单次请求 100 MB；AI 创作输入文件 8 MB、文本 1000 字。

## 已知边界

- 启动、构建脚本面向 Windows PowerShell；其他系统可手动运行 JAR。
- 远端 Agent 采用单轮文本委派。完整造价 XML、财报两期四表勾稽、会议纪要专题和多家银行流水标准化匹配属于后续阶段。
- MySQL、SQL Server、Oracle、神通、远端 Wiki、金审身份等需在具备授权环境的现场联调；WPS 专有格式、真实嘈杂音频与其他 CAD/GIS 格式需按脱敏样本逐项验证。
- 「AI 创作」依赖 `DASHSCOPE_API_KEY`；未配置时仅这四项不可用。
- 语义检索/向量能力依赖已配置的嵌入端点；Milvus、专项 Worker、脚本沙箱依赖 Docker。它们都不可用时，基础对话、规则审计、知识库全文检索与底稿生成仍可用。
- 能力对照与现场联调清单见 [docs/能力对照与验收记录.md](docs/能力对照与验收记录.md)。

## 常见问题

<details>
<summary><strong>提示“无法加载文件 …npm.ps1，因为在此系统上禁止运行脚本”</strong></summary>

PowerShell 执行策略禁止运行 `.ps1`。请使用 `start-web.cmd`（内部以 `powershell.exe -ExecutionPolicy Bypass -File` 启动），或在该终端只对当前进程放行：`powershell -ExecutionPolicy Bypass -File .\start-web.ps1`。执行 `npm` 时请改用 `npm.cmd`。
</details>

<details>
<summary><strong>端口 8080 已被占用 / 想换端口</strong></summary>

运行 `.\start-web.cmd -Port 8081`，然后访问 `http://127.0.0.1:8081/`。启动失败时请查看终端里的 Java 错误信息。
</details>

<details>
<summary><strong>提示“该数据目录已有一个正在运行的审计工作台”</strong></summary>

同一 `SHENJI_HOME` 只允许一个进程运行。请先停止另一个实例，或为本次启动设置另一个数据目录（如 `$env:SHENJI_HOME='D:\audit-data-b'`）。
</details>

<details>
<summary><strong>没有 API Key 能用吗？</strong></summary>

可以。默认的「本地模拟模型」不联网、不需要密钥即可完成规则审计、页面与底稿流程；真实模型问答需配置 DeepSeek/OpenAI/兼容模型或 Ollama。
</details>

<details>
<summary><strong>模型调用失败 / 搜索不可用 / 嵌入失败</strong></summary>

- 模型：在「设置 → 模型」检查模型地址、模型 ID 与 API Key，或先切回本地模拟模型；Ollama 需先启动本机 `ollama serve` 且已拉取对应模型。
- 搜索：设置 `SHENJI_BRAVE_SEARCH_API_KEY` 或 `SHENJI_SEARXNG_URL` 后重启服务，界面会显示当前搜索提供方。
- 嵌入/语义检索：确认 `SHENJI_EMBED_URL` 指向可用的 OpenAI 兼容 `/embeddings` 端点并在知识库设置中保存后重建索引；否则继续使用全文检索。
</details>

<details>
<summary><strong>Docker / Milvus / 专项工具不可用</strong></summary>

Docker 为可选依赖。未启动 Docker 时不会影响基础功能；`-Milvus` 启动失败会警告并回退 SQLite。专项工具与脚本沙箱还需要按 [验收指南](docs/验收指南.md) 构建/绑定本地镜像。
</details>

<details>
<summary><strong>导出的 PDF 中文显示为方框或乱码</strong></summary>

设置 `SHENJI_PDF_FONT` 指向可嵌入的中文字体 TTF（例如 `C:/Windows/Fonts/simhei.ttf`）后重启服务；也可安装常见中文字体（如思源黑体、等线、黑体）后重试。
</details>

<details>
<summary><strong>如何备份或彻底重置？</strong></summary>

停止服务后复制或删除 `.shenji-data/` 即可（若自定义了 `SHENJI_HOME`，操作对应目录）。重置会清空项目、任务、工作区文件、知识库与保存的模型密钥。详见 [配置说明](#配置说明)。
</details>

## 文档与交付物

| 文档 | 内容 |
| --- | --- |
| [docs/验收与演示指南](docs/验收指南.md) | 启动自检、离线验收清单、模型/联网/知识库/工作流/MCP/专项工具的可选联调步骤 |
| [docs/交付说明](docs/交付说明.md) | 本次收尾交付的范围、清理清单、验证环境、测试与冒烟记录、JAR 校验和 |
| [docs/能力对照与验收记录](docs/能力对照与验收记录.md) | 2026-12-11 的功能验收存档与能力对照，含现场联调范围 |
| [CHANGELOG.md](CHANGELOG.md) | 本次收尾交付的变更记录 |
| [.env.example](.env.example) | 所有可选环境变量及说明 |
| [examples/](examples/) | 自定义 Skill 与 Milvus 知识库验收脚本 |

交付状态：**0.1.0-SNAPSHOT 收尾版 · 2026-12-17**。交付包保留完整源码、文档、虚构样例与最终构建的 `target/shenji-p2.jar`；历史运行数据、日志与旧构建产物已移出工作区。
