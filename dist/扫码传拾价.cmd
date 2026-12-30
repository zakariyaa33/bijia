@echo off
chcp 65001 >nul
"%ProgramFiles%\nodejs\node.exe" "%~dp0tools\send-apk.cjs"
if errorlevel 1 pause
