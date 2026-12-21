# 启动手机 App 数据到 ROS 2 / Foxglove 的桥接节点。
# 用法：powershell -ExecutionPolicy Bypass -File tools\run_ros2_bridge.ps1
# 可选参数：-UdpPort 9100 -TcpPort 9101 -FoxglovePort 8765 -FoxgloveHost 127.0.0.1
param(
    [int]$UdpPort = 9100,
    [int]$TcpPort = 9101,
    [int]$FoxglovePort = 8765,
    [string]$FoxgloveHost = '127.0.0.1'
)
$ErrorActionPreference = 'Stop'
$envDir = $env:CONDA_PREFIX
$ros2Dir = 'C:\dev\ros2_lyrical'
if (-not $envDir -or -not (Test-Path "$envDir\python.exe")) { throw "缺少 ROS 2 conda 环境：$envDir" }
if (-not (Test-Path "$ros2Dir\local_setup.ps1")) { throw "缺少 ROS 2 安装目录：$ros2Dir" }

$ros2Path = @(
    $envDir,
    "$envDir\Library\mingw-w64\bin",
    "$envDir\Library\usr\bin",
    "$envDir\Library\bin",
    "$envDir\Scripts",
    "$envDir\bin"
) -join ';'
$sysPath = ($env:PATH -split ';' | Where-Object { $_ -and $_ -notmatch 'miniconda|ros2_lyrical' }) -join ';'
$env:PATH = "$ros2Path;$sysPath"
$env:CONDA_PREFIX = $envDir
. "$ros2Dir\local_setup.ps1"
$wsSetup = Join-Path $PSScriptRoot '..\ros2_ws\install\local_setup.ps1'
if (-not (Test-Path $wsSetup)) { throw "缺少 phone_msgs 工作空间，请先编译 ros2_ws：$wsSetup" }
. $wsSetup

& "$envDir\python.exe" "$PSScriptRoot\ros2_bridge.py" `
    --udp-port $UdpPort --tcp-port $TcpPort `
    --foxglove-host $FoxgloveHost --foxglove-port $FoxglovePort
