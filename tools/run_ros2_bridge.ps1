# 兼容旧入口：转发到 tools\start_ros2.ps1，参数保持一致。
# 用法：powershell -ExecutionPolicy Bypass -File tools\run_ros2_bridge.ps1
param(
    [int]$UdpPort = 9100,
    [int]$TcpPort = 9101,
    [int]$FoxglovePort = 8765,
    [string]$FoxgloveHost = '127.0.0.1'
)
$ErrorActionPreference = 'Stop'
& "$PSScriptRoot\start_ros2.ps1" -UdpPort $UdpPort -TcpPort $TcpPort `
    -FoxglovePort $FoxglovePort -FoxgloveHost $FoxgloveHost
