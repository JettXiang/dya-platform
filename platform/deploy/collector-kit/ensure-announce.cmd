@echo off
rem 每次点「抖音采集」快捷方式时检查 IP 上报进程，没在跑就拉起来。
rem 优先用本目录的 node.exe + announce-only.js，没有就退回 C:\dya-kit。
setlocal
set "KIT=%~dp0"
if not exist "%KIT%announce-only.js" set "KIT=C:\dya-kit\"
if not exist "%KIT%node.exe" goto :eof
if not exist "%KIT%announce-only.js" goto :eof
powershell -NoProfile -ExecutionPolicy Bypass -Command "if (-not (Get-CimInstance Win32_Process -Filter \"name='node.exe'\" | Where-Object { $_.CommandLine -like '*announce-only.js*' })) { Start-Process -WindowStyle Hidden -FilePath '%KIT%node.exe' -ArgumentList '%KIT%announce-only.js' }"
