# 建立/移除 ADB 通道的端口反向映射，供手机 App 走 USB 发送数据。
#
# 用法（android_autopilot_app 目录下）：
#   powershell -ExecutionPolicy Bypass -File tools\adb_reverse.ps1                 # 建立 tcp:9101 -> tcp:9101
#   powershell -ExecutionPolicy Bypass -File tools\adb_reverse.ps1 -Status         # 只列出当前映射
#   powershell -ExecutionPolicy Bypass -File tools\adb_reverse.ps1 -Remove         # 移除映射
#   powershell -ExecutionPolicy Bypass -File tools\adb_reverse.ps1 -TcpPort 9102   # 改端口（电脑端也要同步改）
#
# adb 只转发 TCP，所以 ADB 通道下手机端所有帧（含 IMU/GNSS/PING 小帧）都走这一条 TCP，
# 手机端通道选“ADB”后车端 IP 固定 127.0.0.1，UDP 端口不参与。
param(
    [int]$TcpPort = 9101,
    [string]$Serial = '',
    [switch]$Status,
    [switch]$Remove
)
$ErrorActionPreference = 'Stop'

$adb = (Get-Command adb -ErrorAction SilentlyContinue)
if (-not $adb) {
    $candidate = 'C:\Android\platform-tools\adb.exe'
    if (Test-Path $candidate) { $adb = $candidate }
    else { throw 'PATH 中找不到 adb，也未找到 C:\Android\platform-tools\adb.exe' }
} else {
    $adb = $adb.Source
}
$common = @()
if ($Serial) { $common += @('-s', $Serial) }

$devices = (& $adb @common devices | Select-String -Pattern "`tdevice$")
if (-not $devices) {
    Write-Host '没有已连接且授权的设备。先在手机上允许 USB 调试，再执行 adb devices 确认。'
    exit 1
}

if ($Status) {
    Write-Host '当前 reverse 映射：'
    & $adb @common reverse --list
    exit 0
}

if ($Remove) {
    & $adb @common reverse --remove "tcp:$TcpPort"
    Write-Host "已移除 tcp:$TcpPort"
    exit 0
}

# 已存在时先删再建，避免端口被旧映射占住时报 "cannot bind listener"
& $adb @common reverse --remove "tcp:$TcpPort" 2>$null
& $adb @common reverse "tcp:$TcpPort" "tcp:$TcpPort"
if ($LASTEXITCODE -ne 0) { throw "adb reverse tcp:$TcpPort 建立失败" }

Write-Host "已建立 tcp:$TcpPort -> 电脑 tcp:$TcpPort（手机端通道选 ADB，车端 IP 127.0.0.1）"
Write-Host '启动接收端后，手机点“启动采集”即可，数据不再经过 Wi-Fi。'
& $adb @common reverse --list
