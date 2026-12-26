@echo off
setlocal
cd /d "%~dp0"
title AURA Mirror Bridge

where python >nul 2>nul
if errorlevel 1 (
    echo.
    echo Python 3 was not found on PATH.
    echo Install Python 3 from https://www.python.org/downloads/ and run this file again.
    echo.
    pause
    exit /b 1
)

echo Starting AURA Mirror Bridge ...
echo (Keep this window open while you mirror from your iPhone. Press Ctrl+C to stop.)
echo.
python -u "%~dp0bridge\mirror_bridge.py" %*
echo.
echo Bridge stopped.
pause
