@echo off
setlocal enabledelayedexpansion
chcp 65001 >nul
REM =====================================================================
REM  fix_manifest.bat - add android.permission.INTERNET to an APK's manifest,
REM  then rebuild + align + sign with the debug keystore.
REM
REM  Why: the Xposed module runs inside the target app's process and uses the
REM  TARGET app's permissions. If the target lacks INTERNET, uploading the
REM  backup zip fails with SecurityException. This script grants INTERNET by
REM  editing the target manifest BEFORE running LSPatch.
REM
REM  Usage:
REM    fix_manifest.bat <input.apk> [output.apk]
REM  Then run:  patch.bat <output.apk>
REM
REM  Requirements: C:\apktool.jar, Android SDK build-tools 37.0.0,
REM  debug keystore at %USERPROFILE%\.android\debug.keystore
REM =====================================================================

if "%~1"=="" ( echo [ERROR] Usage: fix_manifest.bat ^<input.apk^> [output.apk] & exit /b 1 )
set "INPUT=%~f1"
if not exist "%INPUT%" ( echo [ERROR] File not found: %INPUT% & exit /b 1 )

set "APKTOOL_JAR=C:\apktool.jar"
set "BT=d:\Android_SDK\build-tools\37.0.0"
set "KEYSTORE=%USERPROFILE%\.android\debug.keystore"
set "WORK=%TEMP%\lspatch_fix_work"

if "%~2"=="" ( set "OUT=%~dpn1-fixed.apk" ) else ( set "OUT=%~f2" )

if not exist "%APKTOOL_JAR%" ( echo [ERROR] apktool.jar not found at %APKTOOL_JAR% & exit /b 1 )
if not exist "%BT%\zipalign.exe" ( echo [ERROR] build-tools not found at %BT% & exit /b 1 )
if not exist "%KEYSTORE%" ( echo [ERROR] debug keystore not found at %KEYSTORE% & exit /b 1 )

echo [1/5] Decoding %INPUT% ...
if exist "%WORK%\decoded" rmdir /s /q "%WORK%\decoded"
mkdir "%WORK%\decoded" >nul 2>&1
java -jar "%APKTOOL_JAR%" d -f -o "%WORK%\decoded" "%INPUT%" 1>nul
if errorlevel 1 ( echo [ERROR] apktool decode failed & exit /b 1 )

echo [2/5] Adding INTERNET permission to manifest ...
findstr /C:"android.permission.INTERNET" "%WORK%\decoded\AndroidManifest.xml" >nul
if errorlevel 1 (
  powershell -NoProfile -ExecutionPolicy Bypass -Command "(Get-Content -Raw '%WORK%\decoded\AndroidManifest.xml') -replace '</manifest>', '    <uses-permission android:name=\"android.permission.INTERNET\" />`r`n</manifest>' | Set-Content -NoNewline -Encoding UTF8 '%WORK%\decoded\AndroidManifest.xml'"
  if errorlevel 1 ( echo [ERROR] failed to edit manifest & exit /b 1 )
  echo       permission added
) else (
  echo       permission already present, skipping
)

echo [3/5] Rebuilding APK ...
java -jar "%APKTOOL_JAR%" b "%WORK%\decoded" -o "%WORK%\unsigned.apk" 1>nul
if errorlevel 1 ( echo [ERROR] apktool rebuild failed & exit /b 1 )

echo [4/5] Aligning and signing with debug keystore ...
"%BT%\zipalign" -f 4 "%WORK%\unsigned.apk" "%WORK%\aligned.apk"
if errorlevel 1 ( echo [ERROR] zipalign failed & exit /b 1 )
call "%BT%\apksigner.bat" sign --ks "%KEYSTORE%" --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android --out "%OUT%" "%WORK%\aligned.apk"
if errorlevel 1 ( echo [ERROR] apksigner failed & exit /b 1 )

echo [5/5] Verifying INTERNET permission ...
copy /y "%OUT%" "%WORK%\verify_check.apk" >nul
"%BT%\aapt.exe" dump permissions "%WORK%\verify_check.apk" | findstr /C:"android.permission.INTERNET" >nul
if errorlevel 1 ( echo [ERROR] INTERNET permission missing after fix! & exit /b 1 )
echo       OK - INTERNET permission present.

rmdir /s /q "%WORK%" >nul 2>&1

echo.
echo ============================================================
echo  DONE! Fixed APK: %OUT%
echo  Next: run  patch.bat "%OUT%"
echo ============================================================
