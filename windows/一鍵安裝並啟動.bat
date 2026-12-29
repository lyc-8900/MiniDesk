@echo off
chcp 65001 >nul
title MiniDesk 電腦端 — 一鍵安裝並啟動

echo ==========================================
echo   MiniDesk Windows 電腦接收端
echo ==========================================
echo.

where python >nul 2>&1
if %errorlevel% neq 0 (
    echo [!] 找不到 Python！
    echo 請先到官網下載並安裝 Python 3：
    echo   https://www.python.org/downloads/
    echo.
    echo 安裝時請記得勾選最下方的「Add Python to PATH」！
    echo.
    pause
    exit /b 1
)

echo [1/2] 檢查並安裝必要小套件 (mss, pillow, pyautogui)...
python -c "import mss, PIL, pyautogui" >nul 2>&1
if %errorlevel% neq 0 (
    python -m pip install --quiet mss pillow pyautogui
    if %errorlevel% neq 0 (
        echo [!] 安裝套件失敗，請確認電腦有連上網路後再試一次。
        pause
        exit /b 1
    )
)

echo [2/2] 正在啟動 MiniDesk 電腦端視窗...
python "%~dp0pc_host.py"
pause
