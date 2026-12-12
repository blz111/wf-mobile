@echo off
setlocal
cd /d "%~dp0.."
if defined WF_DESKTOP_PYTHON (
    "%WF_DESKTOP_PYTHON%" -m desktop
) else if exist "%~dp0.venv\Scripts\python.exe" (
    "%~dp0.venv\Scripts\python.exe" -m desktop
) else if exist "E:\phone-keymapper\.venv\Scripts\python.exe" (
    "E:\phone-keymapper\.venv\Scripts\python.exe" -m desktop
) else (
    python -m desktop
)
