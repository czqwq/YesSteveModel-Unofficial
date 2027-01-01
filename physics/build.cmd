@echo off
setlocal
set "VC_ARCH=amd64"
set "VC_TOOLS=Microsoft.VisualStudio.Component.VC.Tools.x86.x64"
if /i "%~1"=="aarch64" (
    set "VC_ARCH=arm64"
    set "VC_TOOLS=Microsoft.VisualStudio.Component.VC.Tools.ARM64"
)
for /f "usebackq tokens=*" %%v in (`"%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe" -latest -products * -requires %VC_TOOLS% -property installationPath`) do set "VSROOT=%%v"
if not defined VSROOT exit /b 1
call "%VSROOT%\VC\Auxiliary\Build\vcvarsall.bat" %VC_ARCH% || exit /b 1
cmake -S physics -B build/physics -G Ninja -DCMAKE_BUILD_TYPE=Release || exit /b 1
cmake --build build/physics --target ysmu_physics --parallel 6
