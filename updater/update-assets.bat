@echo off
setlocal EnableExtensions
chcp 65001 >nul
cd /d "%~dp0"
title MDT Updater - Server assets (textures and sounds)
echo ===== MDT Updater: server assets (add/update) =====
echo.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0update-assets.ps1" %*
set "EC=%ERRORLEVEL%"
echo.
echo Exit code: %EC%
if not defined MDT_UPDATER_NO_PAUSE if "%~1"=="" pause
exit /b %EC%
