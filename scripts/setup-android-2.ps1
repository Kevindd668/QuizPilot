# 继续初始化：用国内镜像拉 gradle，然后装 SDK 组件
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$Root    = 'D:\Android'
$SdkRoot = "$Root\Sdk"
$Tmp     = "$Root\_download"
$Log     = "$Root\setup.log"
$Ver     = '8.7'

function Say($m) {
  ("[{0}] {1}" -f (Get-Date -Format 'HH:mm:ss'), $m) | Tee-Object -FilePath $Log -Append
}

Say "RESUME setup (mirror mode)"

# ---------- gradle 镜像下载 ----------
$gz = "$Tmp\gradle-$Ver-bin.zip"
$mirrors = @(
  "https://mirrors.cloud.tencent.com/gradle/gradle-$Ver-bin.zip",
  "https://mirrors.huaweicloud.com/gradle/gradle-$Ver-bin.zip"
)

if (-not (Test-Path $gz) -or (Get-Item $gz).Length -lt 50MB) {
  foreach ($m in $mirrors) {
    try {
      Say "trying $m"
      Invoke-WebRequest -Uri $m -OutFile $gz -TimeoutSec 900 -UseBasicParsing
      if ((Get-Item $gz).Length -gt 50MB) { Say "gradle downloaded: $([math]::Round((Get-Item $gz).Length/1MB,1)) MB"; break }
    } catch {
      Say "  failed: $($_.Exception.Message)"
    }
  }
}

$gradleDir = "$Root\gradle-$Ver"
if (-not (Test-Path "$gradleDir\bin\gradle.bat")) {
  if (Test-Path $gradleDir) { Remove-Item $gradleDir -Recurse -Force }
  Expand-Archive -Path $gz -DestinationPath $Root -Force
  Say "gradle -> $gradleDir"
} else { Say "gradle already present" }

# ---------- 接受许可 ----------
$sdkmanager = "$SdkRoot\cmdline-tools\latest\bin\sdkmanager.bat"
Say "accepting licenses ..."
$answers = @(); 1..60 | ForEach-Object { $answers += 'y' }
$answers | & $sdkmanager --sdk_root=$SdkRoot --licenses 2>&1 | ForEach-Object { Say "  $_" }

# ---------- 安装组件 ----------
Say "installing platform-tools / android-34 / build-tools 34.0.0 ..."
& $sdkmanager --sdk_root=$SdkRoot 'platform-tools' 'platforms;android-34' 'build-tools;34.0.0' 2>&1 |
  ForEach-Object { Say "  $_" }

Say "=== installed ==="
& $sdkmanager --sdk_root=$SdkRoot --list_installed 2>&1 | ForEach-Object { Say "  $_" }

Say "DONE"
