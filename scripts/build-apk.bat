@echo off
rem Build gate for chess-dike: unit tests + release APKs (both flavors).
rem Equivalent of updateApk.sh (Git Bash). Keep this file ASCII-only:
rem cmd uses codepage 936 which garbles UTF-8 comments (same lesson as
rem cabinet repo's package-portable.bat). Chinese docs: updateApk.sh / AGENTS.md (local).

rem Usage:  scripts\build-apk.bat          full gate: tests + both release APKs
rem         scripts\build-apk.bat debug    quick: debug APK only (skips tests)

setlocal
cd /d "%~dp0.."

rem Legacy dev-box paths: apply only when they actually exist, otherwise keep the
rem caller's JAVA_HOME / the default %USERPROFILE%\.gradle. Pointing
rem GRADLE_USER_HOME at a non-existent dir silently re-downloads the whole toolchain.
if not defined JAVA_HOME if exist "D:\Android\jdk-17.0.20.1+1" set "JAVA_HOME=D:\Android\jdk-17.0.20.1+1"
if not defined GRADLE_USER_HOME if exist "D:\Android\gradle-home" set "GRADLE_USER_HOME=D:\Android\gradle-home"

call :checkAssets || goto :fail

if /i "%~1"=="debug" goto :debug

echo [1/3] unit tests ...
call gradlew.bat :app:testArmv8-dotprodDebugUnitTest || goto :fail
echo [2/3] assemble release APKs ...
call gradlew.bat assembleArmv8Release assembleArmv8-dotprodRelease || goto :fail
echo [3/3] copy APKs to repo-root apk\ delivery dir ...
if not exist apk mkdir apk
del /q apk\XQDK_*.apk >nul 2>&1
copy /y app\build\outputs\apk\armv8\release\*.apk apk\ >nul || goto :fail
copy /y app\build\outputs\apk\armv8-dotprod\release\*.apk apk\ >nul || goto :fail
dir /b apk\XQDK_*.apk
echo BUILD OK
exit /b 0

:debug
echo [1/1] assemble debug APK (armv8-dotprod) ...
call gradlew.bat assembleArmv8-dotprodDebug || goto :fail
dir /b app\build\outputs\apk\armv8-dotprod\debug\*.apk
echo BUILD OK
exit /b 0

rem Copyrighted assets live outside git (see assets\models\README.md). Without them
rem the APK builds fine but silently uses the slow YOLO engine and has no book.
:checkAssets
if exist "app\src\main\assets\models\4_v6-0301.onnx" if exist "app\src\main\assets\models\nano_v3-0319.onnx" if exist "app\src\main\assets\databases\*.obk.zip" exit /b 0
echo.
echo WARNING: ONNX models and/or the opening book are missing from app\src\main\assets.
echo          The APK will fall back to the YOLO engine and ship without a book.
echo          Fetch them (repo prerelease "assets"), then put them in place:
echo            gh release download assets -R Silva6c/chess-dike --pattern "4_v6-0301.onnx" --pattern "nano_v3-0319.onnx" --dir app\src\main\assets\models --clobber
echo            gh release download assets -R Silva6c/chess-dike --pattern "XQDK-obk.zip" --dir app\src\main\assets\databases --clobber
echo          (rename XQDK-obk.zip to the .obk.zip name BHDatabase.java expects)
echo          Continuing in 5s - press Ctrl+C to abort ...
ping -n 6 127.0.0.1 >nul 2>&1
exit /b 0

:fail
echo BUILD FAILED
exit /b 1
