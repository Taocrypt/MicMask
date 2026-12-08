# MicMask 电脑版升级测试（CI windows runner，管理员、无 UAC）。
#   A 复现（只记录，不判失败）：装 alpha.1 → 再装 alpha.2（旧版本号方案，两版 ProductVersion 都是 0.1.0），看退出码 / 日志 / 截图
#   B alpha.1 → 新 MSI          C alpha.2 → 新 MSI          D alpha.2 → 应用内更新路径（新版 MicMask.exe --apply-update=新 MSI）
#   E alpha.1 → 新 EXE 安装包（参数经 jpackage 外壳转给 msiexec）
#   F alpha.2 装在自选目录（带空格）→ 应用内更新路径：应沿用自选目录（程序把「应用和功能」里的 InstallLocation 作为 INSTALLDIR 传给 msiexec）
#   G alpha.2 装在自选目录 → 直接装新 MSI（不传 INSTALLDIR，= 双击新 MSI）：应仍在自选目录（新 MSI 读旧版 jpackage 写的 HKLM\Software\Taocrypt\MicMask\0.1.0 RM_RF…）
#   I alpha.3 装在自选目录 → 直接装新 MSI：同上（读 …\0.1.103）；并检查新版写了固定键 HKLM\Software\Taocrypt\MicMask「InstallDir」（以后的版本靠它）
#   J 新 MSI 装在自选目录 → 再装同一个新 MSI 的 EXE 外壳（不传 INSTALLDIR，走修复/重装路径）：仍在自选目录
# 每个升级场景校验：退出码 0/3010、「应用和功能」里只剩一个 MicMask 且 DisplayVersion = 新 MSI 版本、安装目录里的程序报告新显示版本、%APPDATA%\MicMask 设置保留，
#   且新程序读到的 Beacon 安装 ID（赞助绑定用的设备 ID，--iid-out）= 升级前写入的值。
#   H 卸载后重装（同一新 MSI）：安装 ID 不变（设置在 %APPDATA%，MSI 不删）；卸载后 AppCDS 存档被删掉。
# alpha.6 之后的版本每个升级场景还检查安装时生成了 app\micmask.jsa（CheckCds）。
param(
  [Parameter(Mandatory)] [string]$NewMsi,
  [Parameter(Mandatory)] [string]$NewExe,
  [Parameter(Mandatory)] [string]$NewVersion,      # 显示版本，如 0.1.0-dev.15
  [Parameter(Mandatory)] [string]$UpdaterExe,      # 新版 MicMask.exe（管理员解包目录里的），走应用内更新的启动安装路径
  [Parameter(Mandatory)] [string]$OldDir,          # 里面有 alpha1.msi / alpha2.msi / alpha2-setup.exe
  [Parameter(Mandatory)] [string]$Out
)
$ErrorActionPreference = 'Stop'
New-Item -ItemType Directory -Force $Out | Out-Null
$fails = New-Object System.Collections.Generic.List[string]
$sum = New-Object System.Collections.Generic.List[string]
function Say($s) { Write-Host $s; $sum.Add($s) }
function Fail($s) { Write-Host "::error::$s"; $fails.Add($s); $sum.Add("FAIL $s") }

Add-Type -AssemblyName System.Windows.Forms, System.Drawing
function Shot($name) {
  try {
    $b = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
    $bmp = New-Object System.Drawing.Bitmap $b.Width, $b.Height
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.CopyFromScreen($b.Location, [System.Drawing.Point]::Empty, $b.Size)
    $bmp.Save((Join-Path $Out "$name.png"), [System.Drawing.Imaging.ImageFormat]::Png)
    $g.Dispose(); $bmp.Dispose()
  } catch { Write-Host "截图失败：$_" }
}
function Windows() { (Get-Process | Where-Object { $_.MainWindowTitle } | ForEach-Object { "$($_.ProcessName):$($_.MainWindowTitle)" }) -join ' | ' }

function MsiProps($path) {
  # WindowsInstaller COM 在 pwsh 7 里 InvokeMember 会报 DISP_E_TYPEMISMATCH（参数被包成 PSObject）：交给 Windows PowerShell 5.1 读
  $ps = @'
param($p)
$i = New-Object -ComObject WindowsInstaller.Installer
$db = $i.GetType().InvokeMember('OpenDatabase', 'InvokeMethod', $null, $i, @($p, 0))
$r = @{}
foreach ($k in 'ProductVersion', 'ProductCode', 'UpgradeCode') {
  $v = $db.GetType().InvokeMember('OpenView', 'InvokeMethod', $null, $db, @("SELECT Value FROM Property WHERE Property='$k'"))
  [void]$v.GetType().InvokeMember('Execute', 'InvokeMethod', $null, $v, $null)
  $rec = $v.GetType().InvokeMember('Fetch', 'InvokeMethod', $null, $v, $null)
  $r[$k] = $rec.GetType().InvokeMember('StringData', 'GetProperty', $null, $rec, 1)
  [void]$v.GetType().InvokeMember('Close', 'InvokeMethod', $null, $v, $null)
}
$r | ConvertTo-Json -Compress
'@
  $f = Join-Path $env:RUNNER_TEMP 'msiprops.ps1'; Set-Content $f $ps -Encoding UTF8
  $j = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $f ([string]$path)
  if ($LASTEXITCODE -ne 0 -or -not $j) { throw "读 MSI 属性失败：$path $j" }
  $o = $j | ConvertFrom-Json
  return @{ ProductVersion = $o.ProductVersion; ProductCode = $o.ProductCode; UpgradeCode = $o.UpgradeCode }
}
function Entries() {
  @(Get-ChildItem 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall', 'HKLM:\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall', 'HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall' -ErrorAction SilentlyContinue |
    ForEach-Object { Get-ItemProperty $_.PSPath } | Where-Object { $_.DisplayName -eq 'MicMask' })
}
function EntriesText() { (Entries | ForEach-Object { "$($_.PSChildName) v$($_.DisplayVersion) @ $($_.InstallLocation)" }) -join '; ' }
function Msi([string[]]$argv, $name, $timeoutSec = 300) {
  $log = Join-Path $Out "$name.log"
  $p = Start-Process msiexec.exe -ArgumentList ($argv + @('/l*v', "`"$log`"")) -PassThru
  $null = $p.Handle
  if (-not $p.WaitForExit($timeoutSec * 1000)) { $p.Kill(); return -1 }
  return $p.ExitCode
}
function Install($msi, $name, $dir = $null) { $a = @('/i', "`"$msi`"", '/qn'); if ($dir) { $a += "INSTALLDIR=`"$dir`"" }; Msi $a $name }
function InstallLocation() { $e = Entries | Select-Object -First 1; if ($e) { [string]$e.InstallLocation } else { '' } }
function SameDir($a, $b) { $a.TrimEnd('\').ToLower() -eq $b.TrimEnd('\').ToLower() }
function UninstallAll() {
  foreach ($e in Entries) { $c = Msi @('/x', $e.PSChildName, '/qn') "uninstall-$($e.PSChildName)"; Write-Host "卸载 $($e.PSChildName) -> $c" }
  Get-Process msiexec -ErrorAction SilentlyContinue | Where-Object { $_.SessionId -ne 0 } | Stop-Process -Force -ErrorAction SilentlyContinue
}
function LogErrors($name) {
  $log = Join-Path $Out "$name.log"
  if (Test-Path $log) { (Select-String -Path $log -Pattern 'Another version|already installed|1638|Return value 3|error status|Product: MicMask|FindRelatedProducts: Found|RemoveExistingProducts' | Select-Object -First 12 | ForEach-Object { '    ' + $_.Line.Trim() }) -join "`n" } else { '    （没有日志）' }
}
function InstalledIid() {
  $e = Entries | Select-Object -First 1
  $exe = if ($e) { Join-Path $e.InstallLocation 'MicMask.exe' } else { '' }
  if (-not $exe -or -not (Test-Path $exe)) { $exe = Join-Path $env:ProgramFiles 'MicMask\MicMask.exe' }
  $f = Join-Path $Out 'iid.txt'; Remove-Item $f -ErrorAction SilentlyContinue
  $p = Start-Process $exe -ArgumentList "--iid-out=$f" -PassThru
  $null = $p.Handle
  if (-not $p.WaitForExit(30000)) { $p.Kill(); return '（超时）' }
  if (Test-Path $f) { return (Get-Content $f -Raw).Trim() } else { return '（没写出）' }
}
function InstalledDisplayVersion() {
  $e = Entries | Select-Object -First 1
  if (-not $e) { return '' }
  $exe = Join-Path $e.InstallLocation 'MicMask.exe'
  if (-not (Test-Path $exe)) { $exe = Join-Path $env:ProgramFiles 'MicMask\MicMask.exe' }
  $f = Join-Path $Out 'ver.txt'; Remove-Item $f -ErrorAction SilentlyContinue
  $p = Start-Process $exe -ArgumentList "--version-out=$f" -PassThru
  $null = $p.Handle
  if (-not $p.WaitForExit(30000)) { $p.Kill(); return '（无 --version-out：旧版）' }
  if (Test-Path $f) { return (Get-Content $f -Raw).Trim() } else { return '（没写出版本）' }
}
$settings = Join-Path $env:APPDATA 'MicMask\desktop.properties'
function Verify($scenario, $code, $expectMsiVer) {
  $es = Entries
  $dv = InstalledDisplayVersion
  Say "[$scenario] 退出码 $code；条目：$(EntriesText)；程序显示版本 $dv"
  if ($code -ne 0 -and $code -ne 3010) { Fail "[$scenario] 安装退出码 $code" }
  if ($es.Count -ne 1) { Fail "[$scenario] 「应用和功能」里有 $($es.Count) 个 MicMask" }
  elseif ($es[0].DisplayVersion -ne $expectMsiVer) { Fail "[$scenario] DisplayVersion=$($es[0].DisplayVersion)，应为 $expectMsiVer" }
  if ($dv -ne $NewVersion) { Fail "[$scenario] 安装目录里的程序版本是 $dv，应为 $NewVersion" }
  if (-not (Select-String -Path $settings -Pattern "upgrade_marker_$scenario=1" -SimpleMatch -Quiet)) { Fail "[$scenario] 设置文件被清掉了" }
  CheckCds $scenario
  $iid = InstalledIid
  Say "[$scenario] 安装 ID：$iid"
  if ($iid -ne "UpgradeIid${scenario}0123456789") { Fail "[$scenario] 安装 ID 变了：$iid，应为 UpgradeIid${scenario}0123456789" }
}
# alpha.6 之后：AppCDS 存档由 MSI 自定义动作 MmGenCds 在安装时生成（包里带 MicMaskCds.exe 时才检查）
function CheckCds($scenario) {
  $dir = InstallLocation
  if (-not $dir -or -not (Test-Path (Join-Path $dir 'MicMaskCds.exe'))) { Say "[$scenario] 安装包不带 MicMaskCds.exe，跳过存档检查"; return }
  $jsa = Join-Path $dir 'app\micmask.jsa'
  if (Test-Path $jsa) { Say ("[$scenario] AppCDS 存档已在安装时生成：{0:N1} MB" -f ((Get-Item $jsa).Length / 1MB)) }
  else { Fail "[$scenario] 安装后没有 app\micmask.jsa（MmGenCds 没生成存档）" }
}
function Marker($scenario) { New-Item -ItemType Directory -Force (Split-Path $settings) | Out-Null; Add-Content $settings "upgrade_marker_$scenario=1"; Add-Content $settings "beacon_iid=UpgradeIid${scenario}0123456789" }

# ------------------------------------------------------------ 安装包版本
$a1 = Join-Path $OldDir 'alpha1.msi'; $a2 = Join-Path $OldDir 'alpha2.msi'; $a2exe = Join-Path $OldDir 'alpha2-setup.exe'
$pn = MsiProps $NewMsi; $p1 = MsiProps $a1; $p2 = MsiProps $a2
Say "alpha.1 MSI: ProductVersion=$($p1.ProductVersion) ProductCode=$($p1.ProductCode) UpgradeCode=$($p1.UpgradeCode)"
Say "alpha.2 MSI: ProductVersion=$($p2.ProductVersion) ProductCode=$($p2.ProductCode) UpgradeCode=$($p2.UpgradeCode)"
Say "新 MSI ($NewVersion): ProductVersion=$($pn.ProductVersion) ProductCode=$($pn.ProductCode) UpgradeCode=$($pn.UpgradeCode)"
if ($pn.UpgradeCode -ne $p1.UpgradeCode) { Fail 'UpgradeCode 与 alpha.1 不同' }
if ([version]$pn.ProductVersion -le [version]$p2.ProductVersion) { Fail "新 MSI 版本 $($pn.ProductVersion) 不大于 alpha.2 的 $($p2.ProductVersion)" }
if ($pn.ProductCode -eq $p2.ProductCode -or $pn.ProductCode -eq $p1.ProductCode) { Fail 'ProductCode 与旧版相同' }
$newV = $pn.ProductVersion

# ------------------------------------------------------------ A 复现（旧版本号方案）
UninstallAll
$c = Install $a1 'A1-install-alpha1'; Say "[A] 装 alpha.1 -> $c；$(EntriesText)"
$c = Install $a2 'A2-alpha2-over-alpha1-qn'; Say "[A] 静默装 alpha.2 -> 退出码 $c；$(EntriesText)`n$(LogErrors 'A2-alpha2-over-alpha1-qn')"
# 带界面双击 MSI（用户的做法）：截图看提示框
$log = Join-Path $Out 'A3-alpha2-msi-ui.log'
$p = Start-Process msiexec.exe -ArgumentList '/i', "`"$a2`"", '/l*v', "`"$log`"" -PassThru; $null = $p.Handle
$el = 0; foreach ($d in 2, 3, 5) { Start-Sleep -Seconds $d; $el += $d; $t = $el; Shot "A3-msi-ui-${t}s"; Say "[A] MSI 界面 ${t}s：进程$(if ($p.HasExited) { "已退出（$($p.ExitCode)）" } else { '在运行' })；窗口：$(Windows)" }
if (-not $p.HasExited) { $p.Kill() }
Say "[A] MSI 界面日志：`n$(LogErrors 'A3-alpha2-msi-ui')"
Get-Process msiexec -ErrorAction SilentlyContinue | Where-Object { $_.SessionId -ne 0 } | Stop-Process -Force -ErrorAction SilentlyContinue
# 双击 EXE 安装包
$p = Start-Process $a2exe -PassThru; $null = $p.Handle
$el = 0; foreach ($d in 2, 3, 5) { Start-Sleep -Seconds $d; $el += $d; $t = $el; Shot "A4-exe-ui-${t}s"; Say "[A] EXE 界面 ${t}s：进程$(if ($p.HasExited) { "已退出（$($p.ExitCode)）" } else { '在运行' })；窗口：$(Windows)" }
if (-not $p.HasExited) { $p.Kill() }
Get-Process msiexec -ErrorAction SilentlyContinue | Where-Object { $_.SessionId -ne 0 } | Stop-Process -Force -ErrorAction SilentlyContinue
Say "[A] 之后：$(EntriesText)"

# ------------------------------------------------------------ B alpha.1 → 新 MSI
UninstallAll
$c = Install $a1 'B1-install-alpha1'; Marker 'B'
$c = Install $NewMsi 'B2-new-over-alpha1'; Verify 'B' $c $newV
Say (LogErrors 'B2-new-over-alpha1')

# ------------------------------------------------------------ C alpha.2 → 新 MSI
UninstallAll
$c = Install $a2 'C1-install-alpha2'; Marker 'C'
$c = Install $NewMsi 'C2-new-over-alpha2'; Verify 'C' $c $newV

# ------------------------------------------------------------ D 应用内更新路径：新版程序 --apply-update（测试时加 /qn）→ 启动 msiexec 后自己退出
$logDir = Join-Path $env:LOCALAPPDATA 'MicMask\logs'
function ApplyUpdate($scenario) {
  $before = @(Get-ChildItem $logDir -Filter 'install-*.log' -ErrorAction SilentlyContinue | ForEach-Object FullName)
  $t0 = Get-Date
  $p = Start-Process $UpdaterExe -ArgumentList "--apply-update=$NewMsi", '--update-args=/qn' -PassThru; $null = $p.Handle
  if (-not $p.WaitForExit(30000)) { $p.Kill(); Fail "[$scenario] --apply-update 30 秒没退出" }
  Say "[$scenario] MicMask.exe --apply-update 退出码 $($p.ExitCode)，用时 $([int]((Get-Date) - $t0).TotalMilliseconds) ms（应在启动安装后立即退出）"
  if ($p.ExitCode -ne 0) { Fail "[$scenario] --apply-update 退出码 $($p.ExitCode)" }
  $ilog = $null; $done = $false
  for ($i = 0; $i -lt 150 -and -not $done; $i++) {
    Start-Sleep -Seconds 2
    $ilog = Get-ChildItem $logDir -Filter 'install-*.log' -ErrorAction SilentlyContinue | Where-Object { $before -notcontains $_.FullName } | Sort-Object LastWriteTime | Select-Object -Last 1
    if ($ilog) { $done = [bool](Select-String -Path $ilog.FullName -Pattern 'MainEngineThread is returning' -SimpleMatch -Quiet) }
  }
  if (-not $done) { Fail "[$scenario] 安装日志 300 秒内没有完成标记" } else { Copy-Item $ilog.FullName (Join-Path $Out "$scenario-apply-update.log") }
  if ($ilog) { Select-String -Path $ilog.FullName -Pattern 'Command Line:|PROPERTY CHANGE: Modifying INSTALLDIR' | Select-Object -First 3 | ForEach-Object { Say ('    ' + $_.Line.Trim()) } }
  Start-Sleep -Seconds 3
  Verify $scenario 0 $newV
  Get-ChildItem $logDir -Filter 'micmask-desktop-*.log' | Sort-Object LastWriteTime | Select-Object -Last 1 | ForEach-Object { Select-String -Path $_.FullName -Encoding utf8 -Pattern '\[更新\]|更新' | Select-Object -Last 6 | ForEach-Object { Say "    $($_.Line)" } }
}
UninstallAll
$c = Install $a2 'D1-install-alpha2'; Marker 'D'
ApplyUpdate 'D'
if (-not (SameDir (InstallLocation) (Join-Path $env:ProgramFiles 'MicMask'))) { Fail "[D] 装到了 $(InstallLocation)，应为默认目录" }

# ------------------------------------------------------------ F 自选目录（带空格）→ 应用内更新：应沿用
$custom = 'C:\MicMask Custom Dir'
UninstallAll
$c = Install $a2 'F1-install-alpha2-custom' $custom; Marker 'F'
Say "[F] alpha.2 装到：$(InstallLocation)（退出码 $c）"
if (-not (SameDir (InstallLocation) $custom)) { Fail "[F] alpha.2 没装到自选目录：$(InstallLocation)" }
ApplyUpdate 'F'
Say "[F] 更新后安装目录：$(InstallLocation)"
if (-not (SameDir (InstallLocation) $custom)) { Fail "[F] 应用内更新后装到了 $(InstallLocation)，应沿用 $custom" }

# ------------------------------------------------------------ G / I 自选目录 → 直接装新 MSI（不传 INSTALLDIR = 双击）：应沿用
function FixedKey() { (Get-ItemProperty 'HKLM:\SOFTWARE\Taocrypt\MicMask' -Name InstallDir -ErrorAction SilentlyContinue).InstallDir }
function OldKeys() { (Get-ChildItem 'HKLM:\SOFTWARE\Taocrypt\MicMask' -ErrorAction SilentlyContinue | ForEach-Object { $k = $_; "$($k.PSChildName): " + (($k.GetValueNames() | ForEach-Object { "$_=" + $k.GetValue($_) }) -join ',') }) -join ' | ' }
UninstallAll
$c = Install $a2 'G1-install-alpha2-custom' $custom
Say "[G] alpha.2 装到 $(InstallLocation)；注册表 $(OldKeys)"
$c = Install $NewMsi 'G2-new-msi-no-installdir'
Say "[G] 直接装新 MSI 退出码 $c；装到：$(InstallLocation)（自选目录 $custom）；固定键 InstallDir=$(FixedKey)"
if ($c -ne 0 -and $c -ne 3010) { Fail "[G] 新 MSI 退出码 $c" }
elseif (-not (SameDir (InstallLocation) $custom)) { Fail "[G] 双击新 MSI 装到了 $(InstallLocation)，应沿用 $custom" }
if (-not (FixedKey) -or -not (SameDir (FixedKey) $custom)) { Fail "[G] 新版没有把安装目录写进固定键：$(FixedKey)" }

if (Test-Path (Join-Path $OldDir 'alpha3.msi')) {
  $custom3 = 'D:\MicMask Alpha3 Dir'
  if (-not (Test-Path 'D:\')) { $custom3 = 'C:\MicMask Alpha3 Dir' }
  UninstallAll
  $c = Install (Join-Path $OldDir 'alpha3.msi') 'I1-install-alpha3-custom' $custom3
  Say "[I] alpha.3 装到 $(InstallLocation)（退出码 $c）"
  $c = Install $NewMsi 'I2-new-msi-no-installdir'
  Say "[I] 直接装新 MSI 退出码 $c；装到：$(InstallLocation)（自选目录 $custom3）；固定键 InstallDir=$(FixedKey)"
  if (-not (SameDir (InstallLocation) $custom3)) { Fail "[I] alpha.3 → 双击新 MSI 装到了 $(InstallLocation)，应沿用 $custom3" }
  # J：同一新版的 EXE 外壳再装一次（不传 INSTALLDIR）：目录不变
  $jlog = Join-Path $Out 'J-new-exe-again.log'
  $p = Start-Process $NewExe -ArgumentList '/qn', '/l*v', "`"$jlog`"" -PassThru; $null = $p.Handle
  if (-not $p.WaitForExit(300000)) { $p.Kill(); Fail '[J] EXE 300 秒没结束' }
  Say "[J] 同版本 EXE 再装 退出码 $($p.ExitCode)；目录 $(InstallLocation)；条目 $(EntriesText)"
  if (-not (SameDir (InstallLocation) $custom3)) { Fail "[J] 再装后目录变成 $(InstallLocation)" }
} else { Say '[I] 没有 alpha.3 安装包，跳过' }

# ------------------------------------------------------------ E alpha.1 → 新 EXE（/qn /l*v 经外壳转给 msiexec）
UninstallAll
$c = Install $a1 'E1-install-alpha1'; Marker 'E'
$elog = Join-Path $Out 'E2-new-exe-over-alpha1.log'
$p = Start-Process $NewExe -ArgumentList '/qn', '/l*v', "`"$elog`"" -PassThru; $null = $p.Handle
if (-not $p.WaitForExit(300000)) { $p.Kill(); Shot 'E2-timeout'; Fail "[E] EXE 安装 300 秒没结束（窗口：$(Windows)）" }
Say "[E] EXE 安装包 /qn 退出码 $($p.ExitCode)；日志$(if (Test-Path $elog) { '已生成（参数已转给 msiexec）' } else { '没生成' })"
Verify 'E' $p.ExitCode $newV

# ------------------------------------------------------------ H 卸载后重装：安装 ID（设备 ID）不变
UninstallAll
$c = Install $NewMsi 'H1-install-new'
CheckCds 'H'
$hDir = InstallLocation
$h1 = InstalledIid
# 12-09 第二批 D5：卸载询问脚本已装进 app\resources 且能被 PowerShell 解析（静默卸载 /qn 不会调用它，所以下面 H 照样要求设置保留）
if ($hDir) {
  $hPs = Join-Path $hDir 'app\resources\uninstall-ask.ps1'
  if (-not (Test-Path $hPs)) { Fail "[H] 没装上卸载询问脚本：$hPs" }
  else {
    $perr = $null; $null = [System.Management.Automation.Language.Parser]::ParseFile($hPs, [ref]$null, [ref]$perr)
    if ($perr -and $perr.Count -gt 0) { Fail "[H] 卸载询问脚本语法错误：$($perr[0].Message)" } else { Say "[H] 卸载询问脚本已安装、语法正确（只在有界面的卸载时调用）" }
  }
}
UninstallAll
if ($hDir) {
  $hJsa = Join-Path $hDir 'app\micmask.jsa'
  if (Test-Path $hJsa) { Fail "[H] 卸载后 AppCDS 存档还在：$hJsa" } else { Say "[H] 卸载后存档已删除（$(if (Test-Path $hDir) { '安装目录仍在：' + ((Get-ChildItem $hDir -Recurse -File | ForEach-Object Name) -join ',') } else { '安装目录已删除' })）" }
}
$left = Test-Path $settings
$c = Install $NewMsi 'H2-reinstall-new'
$h2 = InstalledIid
Say "[H] 首装安装 ID $h1；卸载后设置文件$(if ($left) { '仍在' } else { '被删' })；重装后 $h2"
if (-not $left) { Fail '[H] 卸载删掉了 %APPDATA%\MicMask\desktop.properties' }
if ($h1 -ne $h2 -or $h1 -notmatch '^[A-Za-z0-9_-]{16,64}$') { Fail "[H] 卸载重装后安装 ID 变了：$h1 → $h2" }

UninstallAll
$sum | Set-Content (Join-Path $Out 'summary.txt') -Encoding UTF8
Write-Host '===== 汇总'; $sum | ForEach-Object { Write-Host $_ }
if ($fails.Count -gt 0) { throw "升级测试失败 $($fails.Count) 项：$($fails -join '；')" }
Write-Host 'UPGRADE TEST OK'
