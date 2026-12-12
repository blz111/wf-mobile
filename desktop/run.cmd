@echo off
setlocal
pushd "%~dp0.." || exit /b 1
if defined WF_DESKTOP_PYTHON (
    "%WF_DESKTOP_PYTHON%" -m desktop
) else if exist "%~dp0.venv\Scripts\python.exe" (
    "%~dp0.venv\Scripts\python.exe" -m desktop
) else (
    where py.exe >nul 2>&1
    if errorlevel 1 (
        python -m desktop
    ) else (
        py -3 -m desktop
    )
)
set "exit_code=%errorlevel%"
popd
exit /b %exit_code%
