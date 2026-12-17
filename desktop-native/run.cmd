@echo off
setlocal
pushd "%~dp0"
if not exist "build\bin\VoidRelay.exe" (
    powershell.exe -NoProfile -ExecutionPolicy Bypass -File ".\build.ps1"
    if errorlevel 1 (
        echo Build failed. See desktop-native\README.md.
        pause
        popd
        exit /b 1
    )
)
start "" "build\bin\VoidRelay.exe" --connect
popd
