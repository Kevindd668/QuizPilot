# 初始化 Android 构建环境（后台运行）
# 1) 下载 commandline-tools  2) 下载 gradle  3) 解压  4) 接受许可  5) 装 SDK 组件

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$Root      = 'D:\Android'
$SdkRoot   = "$Root\Sdk"
$GradleVer = '8.7'
$Tmp       = "$Root\_download"
$Log       = "$Root\setup.log"

New-Item -ItemType Directory -Path $Root, $SdkRoot, $Tmp -Force | Out-Null

function Say($msg) {
  $line = "[{0}] {1}" -f (Get-Date -Format 'HH:mm:ss'), $msg
  $line | Tee-Object -FilePath $Log -Append
}

Say "START setup"

# ---------- 1. commandline-tools ----------
$cmdZip = "$Tmp\cmdline-tools.zip"
if (-not (Test-Path $cmdZip) -or (Get-Item $cmdZip).Length -lt 100MB) {
  Say "downloading commandline-tools (153 MB) ..."
  Invoke-WebRequest -Uri 'https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip' -OutFile $cmdZip -TimeoutSec 1800 -UseBasicParsing
}
Say ("commandline-tools zip: {0:N1} MB" -f ((Get-Item $cmdZip).Length / 1MB))

$cmdExtract = "$Tmp\cmdline"
if (Test-Path $cmdExtract) { Remove-Item $cmdExtract -Recurse -Force }
Expand-Archive -Path $cmdZip -DestinationPath $cmdExtract -Force

$latestDir = "$SdkRoot\cmdline-tools\latest"
if (Test-Path $latestDir) { Remove-Item $latestDir -Recurse -Force }
New-Item -ItemType Directory -Path $latestDir -Force | Out-Null
Move-Item "$cmdExtract\cmdline-tools\*" $latestDir -Force
Say "cmdline-tools -> $latestDir"

# ---------- 2. gradle ----------
$gradleZip = "$Tmp\gradle-$GradleVer-bin.zip"
if (-not (Test-Path $gradleZip) -or (Get-Item $gradleZip).Length -lt 50MB) {
  Say "downloading gradle $GradleVer ..."
  Invoke-WebRequest -Uri "https://services.gradle.org/distributions/gradle-$GradleVer-bin.zip" -OutFile $gradleZip -TimeoutSec 1800 -UseBasicParsing
}
Say ("gradle zip: {0:N1} MB" -f ((Get-Item $gradleZip).Length / 1MB))

$gradleDir = "$Root\gradle-$GradleVer"
if (-not (Test-Path "$gradleDir\bin\gradle.bat")) {
  if (Test-Path $gradleDir) { Remove-Item $gradleDir -Recurse -Force }
  Expand-Archive -Path $gradleZip -DestinationPath $Root -Force
  Say "gradle -> $gradleDir"
}

# ---------- 3. 接受许可 ----------
$sdkmanager = "$latestDir\bin\sdkmanager.bat"
$answers = @(); 1..40 | ForEach-Object { $answers += 'y' }
Say "accepting licenses ..."
$answers | & $sdkmanager --sdk_root=$SdkRoot --licenses 2>&1 | ForEach-Object { Say "  $_" }

# ---------- 4. 安装组件 ----------
Say "installing platform-tools, android-34, build-tools;34.0.0 ..."
& $sdkmanager --sdk_root=$SdkRoot 'platform-tools' 'platforms;android-34' 'build-tools;34.0.0' 2>&1 | ForEach-Object { Say "  $_" }

Say "installed packages:"
& $sdkmanager --sdk_root=$SdkRoot --list_installed 2>&1 | ForEach-Object { Say "  $_" }

Say "DONE"
