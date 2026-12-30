<#
.SYNOPSIS
    审计数字人工作台（Shenji Web）本机启动脚本。

.DESCRIPTION
    默认直接运行预构建的 target\shenji-p2.jar，只需要 JDK 17 或更高版本。
    JAR 不存在或指定 -Build 时，会先安装前端依赖、运行前端测试与构建，再执行 Maven 打包。
    服务只监听 127.0.0.1，默认地址为 http://127.0.0.1:8080/。

.PARAMETER Port
    监听端口，默认 8080。

.PARAMETER Build
    重新安装前端依赖、运行前端测试、构建前端并打包后端（包含 Maven 测试）。

.PARAMETER BuildSpecialist
    重新构建专项 Worker 的 Docker 镜像 shenji-specialist:1（需要 Docker）。

.PARAMETER Milvus
    尝试用 Docker Compose 启动可选的 Milvus 向量服务；不可用时回退到本地 SQLite 检索。

.EXAMPLE
    .\start-web.cmd
    .\start-web.ps1 -Port 8081
    .\start-web.ps1 -Build
    .\start-web.ps1 -Milvus
#>
param(
    [ValidateRange(1, 65535)] [int] $Port = 8080,
    [switch] $Build,
    [switch] $BuildSpecialist,
    [switch] $Milvus
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$jar = Join-Path $root 'target\shenji-p2.jar'

function Assert-Command([string] $name, [string] $hint) {
    if (-not (Get-Command $name -ErrorAction SilentlyContinue)) {
        throw "未找到 $name。$hint"
    }
}

function Build-Application {
    Assert-Command 'java.exe' '请安装 JDK 17 或更高版本并加入 PATH。'
    Assert-Command 'mvn.cmd' '从源码构建需要 Maven 3.9 或更高版本。'
    Assert-Command 'npm.cmd' '从源码构建需要 Node.js 20.19+（含 npm）。'

    Push-Location -LiteralPath (Join-Path $root 'frontend')
    try {
        & npm.cmd ci --no-audit --no-fund
        if ($LASTEXITCODE -ne 0) { throw '前端依赖安装失败（npm ci）。' }
        & npm.cmd test
        if ($LASTEXITCODE -ne 0) { throw '前端测试未通过（npm test）。' }
        & npm.cmd run build
        if ($LASTEXITCODE -ne 0) { throw '前端生产构建失败（npm run build）。' }
    } finally {
        Pop-Location
    }

    Push-Location -LiteralPath $root
    try {
        & mvn.cmd -B --no-transfer-progress clean package
        if ($LASTEXITCODE -ne 0) { throw '后端构建或测试未通过（mvn package）。' }
    } finally {
        Pop-Location
    }
}

Push-Location -LiteralPath $root
try {
    if ($Build -or -not (Test-Path -LiteralPath $jar -PathType Leaf)) {
        Build-Application
    }

    if ($BuildSpecialist) {
        Assert-Command 'docker.exe' '构建专项 Worker 需要 Docker Desktop 或兼容的 Docker 引擎。'
        # 让 Docker 自身的失败信息正常输出，再由退出码给出统一的友好提示。
        $ErrorActionPreference = 'Continue'
        & docker.exe build --tag shenji-specialist:1 (Join-Path $root 'specialist-worker')
        $dockerExit = $LASTEXITCODE
        $ErrorActionPreference = 'Stop'
        if ($dockerExit -ne 0) { throw '专项 Worker 镜像构建失败（shenji-specialist:1）。' }
    }

    # 已存在的本地专项镜像可直接用于专项工具；Docker 不可用或未配置时不影响基础功能。
    if (-not $env:SHENJI_SPECIALIST_WORKER_IMAGE -and (Get-Command docker.exe -ErrorAction SilentlyContinue)) {
        $ErrorActionPreference = 'Continue'
        $workerImage = & docker.exe image inspect shenji-specialist:1 --format '{{.Id}}' 2>$null
        $dockerExit = $LASTEXITCODE
        $ErrorActionPreference = 'Stop'
        if ($dockerExit -eq 0 -and $workerImage -match '^sha256:[a-f0-9]{64}$') {
            $env:SHENJI_SPECIALIST_WORKER_IMAGE = $workerImage
        }
    }

    # 为随仓库提供的两个 STDIO 审计工具注册本机配置（需在“连接器”中导入并批准后使用）。
    $node = Get-Command node.exe -ErrorAction SilentlyContinue
    if ($node) {
        $profiles = @{}
        if ($env:SHENJI_MCP_STDIO_PROFILES) {
            (ConvertFrom-Json $env:SHENJI_MCP_STDIO_PROFILES).PSObject.Properties |
                ForEach-Object { $profiles[$_.Name] = $_.Value }
        }
        $script = Join-Path $root 'mcp\audit-mcp.mjs'
        foreach ($name in @('audit-total', 'audit-days')) {
            if (-not $profiles.ContainsKey($name)) {
                $profiles[$name] = @{ command = $node.Source; args = @($script, $name) }
            }
        }
        $env:SHENJI_MCP_STDIO_PROFILES = ConvertTo-Json $profiles -Depth 6 -Compress
    }

    if ($Milvus) {
        Assert-Command 'docker.exe' 'Milvus 需要 Docker；可省略 -Milvus，使用默认的本地 SQLite 检索。'
        if ($env:SHENJI_MILVUS -ne 'true') { $env:SHENJI_MILVUS = 'true' }
        $ErrorActionPreference = 'Continue'
        & docker.exe compose -f (Join-Path $root 'docker\compose.yaml') up -d milvus
        $dockerExit = $LASTEXITCODE
        $ErrorActionPreference = 'Stop'
        if ($dockerExit -ne 0) {
            Write-Warning 'Milvus 未能启动，知识库检索将回退到本地 SQLite；其余功能不受影响。'
        }
    }

    $dataHome = if ($env:SHENJI_HOME) { $env:SHENJI_HOME } else { Join-Path $root '.shenji-data' }
    Write-Host "Shenji Web: http://127.0.0.1:$Port/"
    Write-Host "数据目录: $dataHome"
    & java.exe -jar $jar "--server.port=$Port"
    if ($LASTEXITCODE -ne 0) { throw 'Shenji Web 进程异常退出。' }
} finally {
    Pop-Location
}
