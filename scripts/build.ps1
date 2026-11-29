# 编译脚本：直接调用本地 gradle，不依赖 wrapper
param(
  [ValidateSet('debug', 'release', 'clean')]
  [string]$Task = 'debug'
)

$ErrorActionPreference = 'Stop'
$Gradle  = 'D:\Android\gradle-8.7\bin\gradle.bat'
$Project = Join-Path $PSScriptRoot '..'

if (-not (Test-Path $Gradle)) {
  Write-Host "找不到 gradle：$Gradle" -ForegroundColor Red
  Write-Host "先运行 scripts\setup-android.ps1 完成环境初始化" -ForegroundColor Yellow
  exit 1
}

$tasks = switch ($Task) {
  'debug'   { @('assembleDebug') }
  'release' { @('assembleRelease') }
  'clean'   { @('clean') }
}

Write-Host "==> gradle $($tasks -join ' ')" -ForegroundColor Cyan
& $Gradle -p (Resolve-Path $Project) @tasks --no-daemon

if ($LASTEXITCODE -ne 0) {
  Write-Host "编译失败，退出码 $LASTEXITCODE" -ForegroundColor Red
  exit $LASTEXITCODE
}

$apkDir = Join-Path $Project "app\build\outputs\apk"
if (Test-Path $apkDir) {
  Get-ChildItem $apkDir -Recurse -Filter *.apk |
    Select-Object @{n = 'APK'; e = { $_.FullName } }, @{n = 'MB'; e = { [math]::Round($_.Length / 1MB, 2) } } |
    Format-Table -AutoSize
}
