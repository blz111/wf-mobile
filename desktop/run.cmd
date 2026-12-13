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
if not "%exit_code%"=="0" (
    echo.
    echo Windows client exited with code %exit_code%.
    echo For Python and dependency setup, see desktop\README.md.
    pause
)
exit /b %exit_code%
