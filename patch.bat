@echo off
setlocal enabledelayedexpansion

REM =====================================================================
REM  Photo Backup Xposed module - LSPatch rootless injection script
REM
REM  Usage:
REM    patch.bat                         patch target\target.apk
REM    patch.bat <main-apk>              patch the given APK
REM    patch.bat <main-apk> <split2>...  patch split apps (WeChat etc., pass all APKs)
REM    patch.bat -p <package-name>       pull APK(s) from connected phone via adb, then patch
REM
REM  Output: out\<original-name>-398-lspatched.apk
REM  Tip: use ASCII-only paths (e.g. target\target.apk) to avoid encoding issues
REM =====================================================================

REM ---- config ----
REM Signature bypass level: 0=off  1=pm  2=pm+openat (use 2 if target app checks its signature, e.g. WeChat)
set SIGBYPASS=2
REM Override versionCode to 1 to allow reinstall/overwrite (default 0)
set ALLOWDOWN=0
REM ----------------

cd /d "%~dp0"

set MODULE_APK=app\build\outputs\apk\debug\app-debug.apk
set LSPATCH_JAR=tools\lspatch.jar
set OUT_DIR=out

if not exist "%LSPATCH_JAR%" (
  echo [ERROR] tools\lspatch.jar not found.
  echo         Download jar-v0.6-398-release.jar from https://github.com/LSPosed/LSPatch/releases
  echo         and rename it to tools\lspatch.jar
  exit /b 1
)

echo [1/3] Building module APK...
set GRADLE_BAT=
if exist "C:\Users\LENOVO\.gradle\wrapper\dists\gradle-8.13-bin\5xuhj0ry160q40clulazy9h7d\gradle-8.13\bin\gradle.bat" (
  set "GRADLE_BAT=C:\Users\LENOVO\.gradle\wrapper\dists\gradle-8.13-bin\5xuhj0ry160q40clulazy9h7d\gradle-8.13\bin\gradle.bat"
) else (
  for /f "delims=" %%G in ('where gradle 2^>nul') do if not defined GRADLE_BAT set "GRADLE_BAT=%%G"
)
if not defined GRADLE_BAT (
  echo [ERROR] Gradle not found. Install Gradle 8.x and add it to PATH,
  echo         or change GRADLE_BAT at the top of this script.
  exit /b 1
)
call "%GRADLE_BAT%" :app:assembleDebug --no-daemon --console=plain
if errorlevel 1 ( echo [ERROR] Module build failed & exit /b 1 )
if not exist "%MODULE_APK%" ( echo [ERROR] Module APK not found: %MODULE_APK% & exit /b 1 )

if "%~1"=="-p" goto mode_pull
if "%~1"=="" goto mode_default
goto mode_files

:mode_pull
if "%~2"=="" ( echo [ERROR] Usage: patch.bat -p ^<package-name^> & exit /b 1 )
set "PKG=%~2"
echo [2/3] Pulling APK(s) of !PKG! from phone...
adb shell pm path !PKG! > "%TEMP%\lspatch_pmpath.txt" 2>nul
if errorlevel 1 ( echo [ERROR] adb unavailable or no device connected. Install adb and enable USB debugging. & exit /b 1 )
set "PULL_DIR=target\!PKG!"
if exist "!PULL_DIR!" rd /s /q "!PULL_DIR!"
mkdir "!PULL_DIR!"
set "APK_LIST="
for /f "usebackq delims=" %%L in ("%TEMP%\lspatch_pmpath.txt") do (
  set "LINE=%%L"
  set "LINE=!LINE:package:=!"
  if not "!LINE!"=="" (
    for %%F in ("!LINE!") do set "DEVICE_NAME=%%~nxf"
    adb pull "!LINE!" "!PULL_DIR!\!DEVICE_NAME!" >nul
    if errorlevel 1 ( echo [ERROR] Failed to pull !LINE! & exit /b 1 )
    set "APK_LIST=!APK_LIST! "!PULL_DIR!\!DEVICE_NAME!""
  )
)
if "!APK_LIST!"=="" ( echo [ERROR] App not found on phone (pm path returned nothing) & exit /b 1 )
goto do_patch

:mode_default
if not exist "target\target.apk" (
  echo [ERROR] No APK specified. Usage: patch.bat ^<APK-path^>   or   patch.bat -p ^<package-name^>
  exit /b 1
)
set "APK_LIST="target\target.apk""
goto do_patch

:mode_files
if not exist "%~1" ( echo [ERROR] File not found: %~1 & exit /b 1 )
set "APK_LIST="%~f1""
shift
:more_files
if "%~1"=="" goto do_patch
if not exist "%~1" ( echo [ERROR] File not found: %~1 & exit /b 1 )
set "APK_LIST=!APK_LIST! "%~f1""
shift
goto more_files

:do_patch
echo [3/3] Embedding module into target APK with LSPatch...
if not exist "%OUT_DIR%" mkdir "%OUT_DIR%"
set "OPTS=-f"
if "%SIGBYPASS%"=="1" set "OPTS=%OPTS% -l 1"
if "%SIGBYPASS%"=="2" set "OPTS=%OPTS% -l 2"
if "%ALLOWDOWN%"=="1" set "OPTS=%OPTS% -r"
if defined JAVA_HOME ( set "JAVA=%JAVA_HOME%\bin\java" ) else ( set "JAVA=java" )
"%JAVA%" -jar "%LSPATCH_JAR%" %APK_LIST% -m "%MODULE_APK%" -o "%OUT_DIR%" %OPTS%
if errorlevel 1 ( echo [ERROR] LSPatch failed & exit /b 1 )

echo.
echo ============================================================
echo  DONE! Patched APK is in the out\ folder
echo.
echo  Next steps (on your phone):
echo   1. Copy the APK from out\ to your phone
echo   2. Uninstall the original app first (signature differs, its data will be lost)
echo   3. Install the patched APK and open the target app
echo   4. Wait ~8 seconds; a Toast shows the photo backup result
echo ============================================================
