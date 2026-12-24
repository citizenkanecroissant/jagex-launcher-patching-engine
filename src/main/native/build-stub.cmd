@echo off
rem Builds target\native\container-launcher.exe. To ship it, copy it over the one in this folder.
rem Tries: cl.exe on PATH, then a VS install discovered via vswhere (vcvars64), then gcc.
setlocal
cd /d "%~dp0..\..\.."
set "SRC=src\main\native\container-launcher.c"
set "OUT=target\native\container-launcher.exe"
if not exist target\native mkdir target\native
if exist "%OUT%" del "%OUT%"

where cl >nul 2>nul
if not errorlevel 1 goto :msvc

rem Discover VS Build Tools / VS with the C++ toolset and load its environment.
set "VSWHERE=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe"
if not exist "%VSWHERE%" goto :mingw
for /f "usebackq delims=" %%i in (`"%VSWHERE%" -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do set "VSROOT=%%i"
if not defined VSROOT goto :mingw
if not exist "%VSROOT%\VC\Auxiliary\Build\vcvars64.bat" goto :mingw
call "%VSROOT%\VC\Auxiliary\Build\vcvars64.bat" >nul 2>&1
where cl >nul 2>nul
if errorlevel 1 goto :mingw

:msvc
echo [build-stub] MSVC: cl.exe
cl /nologo /W3 /Ox /D_CRT_SECURE_NO_WARNINGS /Fo:target\native\ /Fe:"%OUT%" "%SRC%" user32.lib shell32.lib
goto :done

:mingw
where gcc >nul 2>nul
if errorlevel 1 (
    echo [build-stub] No C compiler found (need cl.exe via VS Build Tools, or gcc.exe on PATH).
    exit /b 1
)
echo [build-stub] MinGW: gcc
gcc -O2 -municode -o "%OUT%" "%SRC%" -lshell32

:done
if exist "%OUT%" (
    echo [build-stub] OK: %cd%\%OUT%
) else (
    echo [build-stub] FAILED
    exit /b 1
)
