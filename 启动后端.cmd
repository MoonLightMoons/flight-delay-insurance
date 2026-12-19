@echo off
setlocal
cd /d "%~dp0"
python scripts\backend\start.py --build
if errorlevel 1 pause
