# 启动手机 App 数据到 ROS 2 / Foxglove 的桥接节点。
# 用法：powershell -ExecutionPolicy Bypass -File tools\start_ros2.ps1
# 可选参数：-UdpPort 9100 -TcpPort 9101 -FoxglovePort 8765 -FoxgloveHost 127.0.0.1
param(
    [int]$UdpPort = 9100,
    [int]$TcpPort = 9101,
    [int]$FoxglovePort = 8765,
    [string]$FoxgloveHost = '127.0.0.1'
)
$ErrorActionPreference = 'Stop'
if (-not $env:CONDA_PREFIX) { throw '请先激活包含 ROS 2 依赖的 conda 环境。' }
$py = Join-Path $env:CONDA_PREFIX 'python.exe'
$ros2Dir = 'C:\dev\ros2_lyrical'
if (-not (Test-Path $py)) { throw "缺少 py312 解释器：$py" }
if (-not (Test-Path "$ros2Dir\local_setup.ps1")) { throw "缺少 ROS 2 安装目录：$ros2Dir" }

$env:COLCON_PYTHON_EXECUTABLE = $py
$env:CONDA_PREFIX = Split-Path -Parent $py
$sysPath = ($env:PATH -split ';' | Where-Object { $_ -and $_ -notmatch 'miniconda|ros2_lyrical' }) -join ';'
$env:PATH = ((@("$ros2Dir\bin", "$ros2Dir\Scripts") + @($sysPath)) -join ';')
. "$ros2Dir\local_setup.ps1"
$wsSetup = Join-Path $PSScriptRoot '..\ros2_ws\install\local_setup.ps1'
if (-not (Test-Path $wsSetup)) { throw "缺少 phone_msgs 工作空间，请先编译 ros2_ws：$wsSetup" }
. $wsSetup

& $py "$PSScriptRoot\ros2_bridge.py" `
    --udp-port $UdpPort --tcp-port $TcpPort `
    --foxglove-host $FoxgloveHost --foxglove-port $FoxglovePort
