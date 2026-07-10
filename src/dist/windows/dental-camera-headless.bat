@echo off
REM dental-camera-headless.bat — launch the MJPEG HTTP server (Windows)
setlocal enabledelayedexpansion

set APP_JAR=%~dp0lib\dental-camera.jar

REM --- Locate a suitable java ---
if not "%JAVA_HOME%"=="" (
  set JAVA_CMD="%JAVA_HOME%\bin\java.exe"
) else (
  where java.exe >nul 2>nul
  if !ERRORLEVEL! equ 0 (
    set JAVA_CMD=java.exe
  ) else (
    echo ERROR: Java 17+ not found. Install a JDK and set JAVA_HOME.
    pause
    exit /b 1
  )
)

REM --- Check version ---
for /f "tokens=3" %%i in ('%JAVA_CMD% -version 2^>^&1 ^| findstr /i "version"') do (
  set JAVA_VER=%%i
)
set JAVA_VER=%JAVA_VER:"=%
for /f "delims=. " %%i in ("%JAVA_VER%") do set JAVA_MAJOR=%%i
if %JAVA_MAJOR% lss 17 (
  echo ERROR: Java 17+ required, found version %JAVA_VER%
  pause
  exit /b 1
)

%JAVA_CMD% -jar "%APP_JAR%" --http %*
pause
