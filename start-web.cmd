@echo off
rem One-click wrapper for start-web.ps1 (avoids PowerShell execution-policy issues).
setlocal
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0start-web.ps1" %*
set "SHENJI_EXIT=%ERRORLEVEL%"
if not "%SHENJI_EXIT%"=="0" echo Shenji Web failed to start. See the messages above.
exit /b %SHENJI_EXIT%
