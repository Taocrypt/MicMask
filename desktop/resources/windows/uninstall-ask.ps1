# MicMask 卸载时询问是否同时删除设置和日志（12-09 第二批 D5，未真机）
# 由 MSI 在「有界面的卸载」时以执行卸载的用户身份调用（Impersonate=yes，RemoveFiles 之前）；静默卸载（/qn）和升级不调用。
# 12-17：一键下载的 adb 在 %LOCALAPPDATA%\MicMask\platform-tools，选「是」时随该目录一起删；删之前只结束从这里启动的 adb.exe（不动别的 adb，不跑 kill-server）。
# 默认按钮是「否」，60 秒没选也按「否」：赞助绑定的安装 ID、已保存设备都在设置里，误删就没了。
$ErrorActionPreference = 'SilentlyContinue'
$zh = ((Get-UICulture).Name -like 'zh*') -or ((Get-Culture).Name -like 'zh*')
if ($zh) {
  $t = 'MicMask 卸载'
  $m = "要同时删除 MicMask 的设置和日志吗？`n`n设置：$env:APPDATA\MicMask（含已保存的设备、赞助绑定用的安装 ID）`n日志与一键下载的 adb：$env:LOCALAPPDATA\MicMask`n`n选「否」保留（以后重装可继续用）。"
} else {
  $t = 'Uninstall MicMask'
  $m = "Also delete MicMask settings and logs?`n`nSettings: $env:APPDATA\MicMask (saved devices, install ID used for sponsorship)`nLogs and downloaded adb: $env:LOCALAPPDATA\MicMask`n`nChoose No to keep them for a later reinstall."
}
$sh = New-Object -ComObject WScript.Shell
# 4 = 是/否，32 = 问号，256 = 默认第二个按钮（否），4096 = 置顶
$r = $sh.Popup($m, 60, $t, 4 + 32 + 256 + 4096)
if ($r -eq 6) {
  $adb = Join-Path $env:LOCALAPPDATA 'MicMask\platform-tools\adb.exe'
  if (Test-Path -LiteralPath $adb) {
    Get-Process -Name adb | Where-Object { $_.Path -and ($_.Path -ieq $adb) } | Stop-Process -Force
    Start-Sleep -Milliseconds 500
  }
  foreach ($d in @((Join-Path $env:APPDATA 'MicMask'), (Join-Path $env:LOCALAPPDATA 'MicMask'))) {
    if ($d -and (Split-Path $d -Leaf) -eq 'MicMask' -and (Test-Path -LiteralPath $d)) { Remove-Item -LiteralPath $d -Recurse -Force }
  }
}
exit 0
