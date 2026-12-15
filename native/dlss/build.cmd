@echo off
rem Builds rtcraft_dlss.dll. Usage: build.cmd <DLSS SDK dir> <Vulkan-Headers dir> <output dir>
rem The DLSS SDK may not be redistributed in source form, so it is kept outside the repository.
setlocal
set DLSS=%~1
set VKH=%~2
set OUT=%~3
if "%DLSS%"=="" set DLSS=%~dp0..\..\..\mc-rt-mod-deps\DLSS
if "%VKH%"=="" set VKH=%~dp0..\..\..\mc-rt-mod-deps\Vulkan-Headers
if "%OUT%"=="" set OUT=%~dp0..\..\build\native
pushd "%ProgramFiles(x86)%\Microsoft Visual Studio\Installer"
for /f "tokens=*" %%i in ('.\vswhere.exe -latest -products * -property installationPath') do set "VS=%%i"
popd
if not defined VS (echo Visual Studio with C++ tools not found & exit /b 1)
call "%VS%\VC\Auxiliary\Build\vcvars64.bat" >nul || exit /b 1
if not exist "%OUT%" mkdir "%OUT%"
cl /nologo /std:c++17 /O2 /EHsc /MT /LD /Brepro /DNOMINMAX /DVK_NO_PROTOTYPES ^
	/I"%VKH%\include" /I"%DLSS%\include" "%~dp0rtcraft_dlss.cpp" ^
	/Fo"%OUT%\\" /Fe"%OUT%\rtcraft_dlss.dll" ^
	/link "%DLSS%\lib\Windows_x86_64\x64\nvsdk_ngx_s.lib" advapi32.lib user32.lib shell32.lib ole32.lib /Brepro || exit /b 1
copy /y "%DLSS%\lib\Windows_x86_64\rel\nvngx_dlss.dll" "%OUT%\" >nul || exit /b 1
echo Built %OUT%\rtcraft_dlss.dll
