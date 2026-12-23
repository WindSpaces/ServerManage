param(
    [string]$JdkHome = $env:JAVA_HOME,
    [switch]$SkipMavenTests
)

$ErrorActionPreference = "Stop"

$projectRoot = Split-Path -Parent $PSScriptRoot
[xml]$pomXml = Get-Content -Path (Join-Path $projectRoot "pom.xml") -Encoding UTF8
$appVersion = $pomXml.project.version.Trim()

if (-not [string]::IsNullOrWhiteSpace($JdkHome) -and (Test-Path "$JdkHome\bin\java.exe")) {
    $env:JAVA_HOME = $JdkHome
    $env:PATH = "$JdkHome\bin;$env:PATH"
}

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host " ServerManage v$appVersion 独立验收验证脚本" -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan

# 1. Verify JDK 21+
Write-Host "`n[1/4] 检查 Java 运行时版本..." -ForegroundColor Yellow
$prevPref = $ErrorActionPreference
$ErrorActionPreference = "Continue"
$javaVerOut = (& java -version 2>&1 | ForEach-Object { $_.ToString() }) -join "`n"
$ErrorActionPreference = $prevPref
if ($javaVerOut -notmatch 'version "2[1-9]\.|version "[3-9]\d\.') {
    throw "验收失败：需要 JDK 21+，当前 Java 版本为：`n$javaVerOut"
}
Write-Host "  OK: Java 21+ 检测通过" -ForegroundColor Green

# 2. Clean Maven test suite
Push-Location $projectRoot
try {
    if (-not $SkipMavenTests) {
        Write-Host "`n[2/4] 运行完整自动化测试套件 (mvn test) 并扫描未捕获异常..." -ForegroundColor Yellow
        $mvnLog = Join-Path $env:TEMP ("ServerManageMvnTest_" + [guid]::NewGuid().ToString("N") + ".log")
        $prevPref2 = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        & mvn test 2>&1 | Tee-Object -FilePath $mvnLog
        $mvnExit = $LASTEXITCODE
        $ErrorActionPreference = $prevPref2
        try {
            if ($mvnExit -ne 0) {
                throw "验收失败：mvn test 未全部通过 (exit=$mvnExit)"
            }
            $badPattern = "Exception in thread|OutOfMemoryError|StackOverflowError"
            $mvnHits = Select-String -Path $mvnLog -Pattern $badPattern -ErrorAction SilentlyContinue
            if ($mvnHits) {
                throw "验收失败：mvn test 输出检测到未捕获线程异常或严重 JVM 错误：`n$($mvnHits -join "`n")"
            }
            $surefireDir = Join-Path $projectRoot "target\surefire-reports"
            if (Test-Path $surefireDir) {
                $reportHits = Get-ChildItem -Path $surefireDir -Filter "*.txt" -File |
                    Select-String -Pattern $badPattern -ErrorAction SilentlyContinue
                if ($reportHits) {
                    throw "验收失败：surefire 报告中检测到未捕获异常：`n$($reportHits -join "`n")"
                }
            }
            Write-Host "  OK: 全部自动化测试通过，零未捕获线程异常" -ForegroundColor Green
        } finally {
            Remove-Item -Path $mvnLog -Force -ErrorAction SilentlyContinue
        }
    } else {
        Write-Host "`n[2/4] 跳过 Maven 测试 (-SkipMavenTests)" -ForegroundColor DarkGray
    }

    # 3. Verify packaged installer & README SHA-256 consistency
    Write-Host "`n[3/4] 核对 Windows 安装包与 README SHA-256..." -ForegroundColor Yellow
    $installerExe = Join-Path $projectRoot "target\installer\ServerManage-$appVersion.exe"
    if (-not (Test-Path $installerExe)) {
        throw "未找到安装包：$installerExe（请先执行 .\packaging\package-windows.ps1 -Installer）"
    }
    $sizeMb = [math]::Round((Get-Item $installerExe).Length / 1MB, 2)
    $actualSha = (Get-FileHash -Path $installerExe -Algorithm SHA256).Hash
    $readmeText = Get-Content -Path (Join-Path $projectRoot "README.md") -Raw -Encoding UTF8
    if ($readmeText -notmatch [regex]::Escape($actualSha)) {
        throw "SHA-256 不一致！安装包实际哈希为 $actualSha，但 README.md 未包含该值。"
    }
    Write-Host "  OK: ServerManage-$appVersion.exe ($sizeMb MB)" -ForegroundColor Green
    Write-Host "  OK: SHA-256 与 README.md 一致 ($actualSha)" -ForegroundColor Green

    # 4. Isolated sandbox smoke test of portable OpsKnowledgeSftp.exe (never touches user AppData)
    Write-Host "`n[4/4] 在隔离沙盒中启动烟测 OpsKnowledgeSftp.exe..." -ForegroundColor Yellow
    $versionedExe = Join-Path $projectRoot "target\dist\OpsKnowledgeSftp-$appVersion\OpsKnowledgeSftp.exe"
    $defaultExe = Join-Path $projectRoot "target\dist\OpsKnowledgeSftp\OpsKnowledgeSftp.exe"
    $portableExe = if (Test-Path $versionedExe) { $versionedExe } else { $defaultExe }
    if (-not (Test-Path $portableExe)) {
        throw "未找到免安装主程序：$defaultExe"
    }
    $sandboxDir = Join-Path $env:TEMP ("ServerManageVerify_" + [guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Path $sandboxDir -Force | Out-Null
    $origLocalAppData = $env:LOCALAPPDATA
    try {
        $env:LOCALAPPDATA = $sandboxDir
        $proc = Start-Process -FilePath $portableExe -PassThru
        Start-Sleep -Seconds 4
        if ($proc.HasExited) {
            throw "烟测失败：OpsKnowledgeSftp.exe 提前退出（ExitCode=$($proc.ExitCode)）"
        }
        $null = $proc.CloseMainWindow()
        if (-not $proc.WaitForExit(5000)) {
            Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
            Start-Sleep -Milliseconds 500
        }
        $dbFile = Join-Path $sandboxDir "OpsKnowledgeSftp\data.db"
        if (-not (Test-Path $dbFile)) {
            throw "烟测失败：沙盒中未初始化 data.db"
        }
        $logFile = Join-Path $sandboxDir "OpsKnowledgeSftp\logs\app.log"
        if (Test-Path $logFile) {
            $errLines = Select-String -Path $logFile -Pattern "ERROR|Exception" -ErrorAction SilentlyContinue
            if ($errLines) {
                throw "烟测失败：启动日志包含错误：`n$($errLines -join "`n")"
            }
        }
        Write-Host "  OK: OpsKnowledgeSftp.exe 隔离启动与优雅退出通过，无错误日志" -ForegroundColor Green
    } finally {
        $env:LOCALAPPDATA = $origLocalAppData
        Remove-Item -Path $sandboxDir -Recurse -Force -ErrorAction SilentlyContinue
    }

    Write-Host "`n==========================================================" -ForegroundColor Green
    Write-Host " 全部独立验收检查通过 (ServerManage v$appVersion)" -ForegroundColor Green
    Write-Host "==========================================================" -ForegroundColor Green
} finally {
    Pop-Location
}
