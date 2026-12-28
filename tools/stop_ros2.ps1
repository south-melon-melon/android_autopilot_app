# 停止本工程启动的 ROS 2 桥接节点（ros2_bridge.py）与 ros2 CLI 守护进程。
# 用法：powershell -ExecutionPolicy Bypass -File tools\stop_ros2.ps1
param(
    [int]$UdpPort = 9100,
    [int]$TcpPort = 9101,
    [int]$FoxglovePort = 8765
)
$ErrorActionPreference = 'Stop'
$envDir = $env:CONDA_PREFIX
$ros2Dir = 'C:\dev\ros2_lyrical'

$stopped = @()
$procs = Get-CimInstance Win32_Process | Where-Object {
    $_.Name -match '^pythonw?\.exe$' -and $_.CommandLine -and $_.CommandLine -match 'ros2_bridge\.py'
}
foreach ($p in $procs) {
    try {
        Stop-Process -Id $p.ProcessId -Force -ErrorAction Stop
        $stopped += "ros2_bridge.py(pid=$($p.ProcessId))"
    } catch {
        Write-Warning "结束进程失败 pid=$($p.ProcessId): $_"
    }
}

$daemonStopped = $false
$daemonNotRunning = $false
if ($envDir -and (Test-Path "$ros2Dir\Scripts\ros2.exe")) {
    try {
        $env:COLCON_PYTHON_EXECUTABLE = "$envDir\python.exe"
        $env:CONDA_PREFIX = $envDir
        $env:PATH = "$envDir;$env:PATH"
        if (Test-Path "$ros2Dir\local_setup.ps1") { . "$ros2Dir\local_setup.ps1" }
        $out = & "$ros2Dir\Scripts\ros2.exe" daemon stop 2>&1
        $txt = ($out | Out-String).Trim()
        if ($LASTEXITCODE -eq 0) {
            if ($txt -match 'not running') {
                $daemonNotRunning = $true
            } else {
                $daemonStopped = $true
                if ($txt) { Write-Host $txt }
            }
        }
    } catch {
        Write-Warning "ros2 daemon stop 失败: $_"
    }
}
if (-not $daemonStopped -and -not $daemonNotRunning) {
    $daemons = Get-CimInstance Win32_Process | Where-Object {
        $_.Name -match '^pythonw?\.exe$' -and $_.CommandLine -and $_.CommandLine -match 'ros2-daemon'
    }
    foreach ($p in $daemons) {
        try {
            Stop-Process -Id $p.ProcessId -Force -ErrorAction Stop
            $stopped += "ros2-daemon(pid=$($p.ProcessId))"
        } catch {
            Write-Warning "结束 ros2-daemon 失败 pid=$($p.ProcessId): $_"
        }
    }
}

Start-Sleep -Milliseconds 300
if ($stopped.Count -gt 0) {
    Write-Host ("已停止: " + ($stopped -join ', '))
} else {
    Write-Host "未发现运行中的 ros2_bridge.py 或 ros2-daemon"
}
if ($daemonStopped) { Write-Host "已停止: ros2 daemon" }
elseif ($daemonNotRunning) { Write-Host "ros2 daemon 未运行" }

$ports = @($UdpPort, $TcpPort, $FoxglovePort)
foreach ($port in $ports) {
    $listeners = Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue
    if ($listeners) {
        Write-Host "端口 $port 仍被占用: pid=$((($listeners | Select-Object -ExpandProperty OwningProcess) -join ', '))"
    } else {
        Write-Host "端口 $port 已释放"
    }
}
