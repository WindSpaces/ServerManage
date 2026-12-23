param(
    [string]$JdkHome = $env:JAVA_HOME,
    [string]$WixHome = $env:WIX_HOME,
    [switch]$Installer,
    [switch]$SkipTests
)

$ErrorActionPreference = "Stop"

if ([string]::IsNullOrWhiteSpace($JdkHome) -or -not (Test-Path "$JdkHome\bin\jpackage.exe")) {
    throw "未找到 JDK 21 的 jpackage.exe。请设置 JAVA_HOME 或通过参数指定：.\packaging\package-windows.ps1 -JdkHome `"C:\path\to\jdk-21`""
}

$env:JAVA_HOME = $JdkHome
$env:PATH = "$JdkHome\bin;$env:PATH"
if (-not [string]::IsNullOrWhiteSpace($WixHome) -and (Test-Path $WixHome)) {
    $env:PATH = "$WixHome;$env:PATH"
}

$projectRoot = Split-Path -Parent $PSScriptRoot
[xml]$pomXml = Get-Content -Path (Join-Path $projectRoot "pom.xml") -Encoding UTF8
$appVersion = $pomXml.project.version.Trim()
if ([string]::IsNullOrWhiteSpace($appVersion)) {
    throw "无法从 pom.xml 读取应用版本号"
}
$mainJarName = "ops-knowledge-sftp-$appVersion.jar"

Push-Location $projectRoot
try {
    Write-Host "==> 1. 清理构建产物并运行 Maven 打包 (v$appVersion)..."
    $inputDir = Join-Path $projectRoot "target\jpackage-input"
    if (Test-Path $inputDir) {
        Remove-Item -Recurse -Force $inputDir
    }
    if ($SkipTests) {
        mvn package -DskipTests
    } else {
        mvn package
    }
    if ($LASTEXITCODE -ne 0) {
        throw "Maven 构建失败"
    }

    $mainJar = Join-Path $projectRoot "target\$mainJarName"
    $distDir = Join-Path $projectRoot "target\dist"
    $stageDir = Join-Path $projectRoot "target\dist-stage"
    $finalAppDir = Join-Path $distDir "OpsKnowledgeSftp"

    Copy-Item -Path $mainJar -Destination $inputDir -Force
    if (Test-Path $stageDir) {
        Remove-Item -Recurse -Force $stageDir
    }
    New-Item -ItemType Directory -Force -Path $stageDir | Out-Null

    Write-Host "==> 2. 使用 jpackage 生成 Windows 免 Java 自包含应用镜像..."
    & "$JdkHome\bin\jpackage.exe" `
        --type app-image `
        --name "OpsKnowledgeSftp" `
        --app-version "$appVersion" `
        --vendor "OpsAssistant" `
        --description "SFTP 文件管理与个人升级知识库桌面应用" `
        --input $inputDir `
        --main-jar "$mainJarName" `
        --main-class "com.opsassistant.app.Launcher" `
        --dest $stageDir `
        --java-options "-Dfile.encoding=UTF-8" `
        --java-options "-Xmx768m"

    if ($LASTEXITCODE -ne 0) {
        throw "jpackage 打包失败"
    }

    $stagedAppDir = Join-Path $stageDir "OpsKnowledgeSftp"
    New-Item -ItemType Directory -Force -Path $distDir | Out-Null

    $replacedAll = $false
    if (Test-Path $finalAppDir) {
        try {
            Remove-Item -Recurse -Force $finalAppDir -ErrorAction Stop
            Move-Item -Path $stagedAppDir -Destination $finalAppDir -Force
            $replacedAll = $true
        } catch {
            Write-Host "检测到旧 runtime 文件正被系统索引/缓存占用，自动保留现有 runtime 并刷新 app 程序与依赖..." -ForegroundColor Yellow
        }
    } else {
        Move-Item -Path $stagedAppDir -Destination $finalAppDir -Force
        $replacedAll = $true
    }

    if (-not $replacedAll) {
        try {
            $finalAppSub = Join-Path $finalAppDir "app"
            if (Test-Path $finalAppSub) {
                Remove-Item -Recurse -Force $finalAppSub -ErrorAction Stop
            }
            Copy-Item -Recurse -Force (Join-Path $stagedAppDir "app") $finalAppSub -ErrorAction Stop
            Copy-Item -Force (Join-Path $stagedAppDir "OpsKnowledgeSftp.exe") (Join-Path $finalAppDir "OpsKnowledgeSftp.exe") -ErrorAction Stop
            Copy-Item -Force (Join-Path $stagedAppDir "OpsKnowledgeSftp.ico") (Join-Path $finalAppDir "OpsKnowledgeSftp.ico") -ErrorAction SilentlyContinue

            # Restore all runtime files (skipping only identical MSVC DLLs temporarily locked by shell extensions)
            $stagedRuntime = Join-Path $stagedAppDir "runtime"
            $finalRuntime = Join-Path $finalAppDir "runtime"
            New-Item -ItemType Directory -Force -Path $finalRuntime | Out-Null
            Get-ChildItem -Path $stagedRuntime -Recurse | ForEach-Object {
                $rel = $_.FullName.Substring($stagedRuntime.Length).TrimStart('\')
                $dest = Join-Path $finalRuntime $rel
                if ($_.PSIsContainer) {
                    New-Item -ItemType Directory -Force -Path $dest | Out-Null
                } else {
                    $parent = Split-Path -Parent $dest
                    if (-not (Test-Path $parent)) { New-Item -ItemType Directory -Force -Path $parent | Out-Null }
                    try {
                        Copy-Item -Force -Path $_.FullName -Destination $dest -ErrorAction Stop
                    } catch {
                        if (-not (Test-Path $dest)) { throw }
                    }
                }
            }
        } catch {
            $altAppDir = Join-Path $distDir "OpsKnowledgeSftp-$appVersion"
            Write-Host "检测到 OpsKnowledgeSftp.exe 正在运行，不强制关闭用户窗口，已将新版本免安装镜像输出至：$altAppDir" -ForegroundColor Yellow
            if (Test-Path $altAppDir) {
                Remove-Item -Recurse -Force $altAppDir
            }
            Move-Item -Path $stagedAppDir -Destination $altAppDir -Force
            $finalAppDir = $altAppDir
        }
    }

    Remove-Item -Recurse -Force $stageDir -ErrorAction SilentlyContinue

    $exePath = Join-Path $finalAppDir "OpsKnowledgeSftp.exe"
    Write-Host ""
    Write-Host "免安装版镜像打包完成：" -ForegroundColor Green
    Write-Host "  $exePath" -ForegroundColor Cyan

    if ($Installer) {
        if (-not (Get-Command "candle.exe" -ErrorAction SilentlyContinue) -or -not (Get-Command "light.exe" -ErrorAction SilentlyContinue)) {
            throw "未找到 WiX Toolset (candle.exe / light.exe)。请安装 WiX 3.14 并将其目录加入 PATH 或通过 -WixHome 指定。"
        }
        $installerDir = Join-Path $projectRoot "target\installer"
        if (Test-Path $installerDir) {
            Remove-Item -Recurse -Force $installerDir
        }
        New-Item -ItemType Directory -Force -Path $installerDir | Out-Null

        Write-Host "==> 3. 使用 jpackage + WiX 生成 Windows 单文件安装包 (.exe)..."
        & "$JdkHome\bin\jpackage.exe" `
            --type exe `
            --name "ServerManage" `
            --app-version "$appVersion" `
            --vendor "OpsAssistant" `
            --description "Linux SSH/SFTP Manager, Live Terminal Monitor and AI Knowledge Base" `
            --input $inputDir `
            --main-jar "$mainJarName" `
            --main-class "com.opsassistant.app.Launcher" `
            --dest $installerDir `
            --java-options "-Dfile.encoding=UTF-8" `
            --java-options "-Xmx768m" `
            --win-dir-chooser `
            --win-menu `
            --win-menu-group "ServerManage" `
            --win-shortcut `
            --win-shortcut-prompt `
            --win-per-user-install `
            --win-upgrade-uuid "9c4c2f2d-7d5b-4a38-9c6b-3f8d72e41b01"

        if ($LASTEXITCODE -ne 0) {
            throw "jpackage Windows 安装包构建失败"
        }

        $installerExe = Join-Path $installerDir "ServerManage-$appVersion.exe"
        $sizeMb = [math]::Round((Get-Item $installerExe).Length / 1MB, 2)
        $sha256 = (Get-FileHash -Path $installerExe -Algorithm SHA256).Hash
        Write-Host ""
        Write-Host "Windows 安装包构建完成！" -ForegroundColor Green
        Write-Host "  文件：$installerExe ($sizeMb MB)" -ForegroundColor Cyan
        Write-Host "  SHA-256：$sha256" -ForegroundColor Yellow
    } else {
        Write-Host "整个 target\dist\OpsKnowledgeSftp 目录可复制到未安装 Java 的 Windows 10/11 电脑上直接双击运行。"
    }
} finally {
    Pop-Location
}
