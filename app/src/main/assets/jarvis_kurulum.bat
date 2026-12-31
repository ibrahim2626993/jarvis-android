@echo off
chcp 65001 >nul
set "PS1=%~dp0jarvis_kurulum.ps1"
if not exist "%PS1%" (
  set "PS1=%TEMP%\jarvis_kurulum.ps1"
  powershell -NoProfile -ExecutionPolicy Bypass -Command "Invoke-WebRequest -UseBasicParsing -Uri '__JARVIS_PS1_URL__' -OutFile '%TEMP%\jarvis_kurulum.ps1'"
)
powershell -NoProfile -ExecutionPolicy Bypass -Command "Start-Process powershell -Verb RunAs -ArgumentList '-NoProfile','-ExecutionPolicy','Bypass','-File','%PS1%'"
