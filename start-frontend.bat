@echo off
chcp 65001 >nul
setlocal

set "FRONTEND_DIR=%~dp0frontend-layer"

if not exist "%FRONTEND_DIR%\package.json" (
    echo [ERROR] Frontend directory not found: %FRONTEND_DIR%
    pause
    exit /b 1
)

netstat -ano | findstr ":3001 " | findstr "LISTENING" >nul 2>&1
if %errorlevel%==0 (
    echo [OK] SRELeaf frontend is already running at http://localhost:3001
    echo [TIP] Please make sure the backend is started in IDEA ^(port 8080^).
    pause
    exit /b 0
)

cd /d "%FRONTEND_DIR%"

if not exist "node_modules" (
    echo [INFO] node_modules not found, running npm install...
    call npm install
    if errorlevel 1 (
        echo [ERROR] npm install failed.
        pause
        exit /b 1
    )
)

echo ==================================================
echo   SRELeaf Frontend ^(http://localhost:3001^)
echo   Backend: start manually in IDEA ^(port 8080^)
echo   Press Ctrl+C or close this window to stop.
echo ==================================================
echo.

call npm start
if errorlevel 1 (
    echo.
    echo [ERROR] Frontend exited with error code %errorlevel%.
    pause
)
