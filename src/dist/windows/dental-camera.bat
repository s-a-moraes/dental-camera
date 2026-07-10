@echo off
REM dental-camera.bat — launch the JavaFX GUI (Windows)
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

REM --- Check JavaFX availability ---
%JAVA_CMD% --list-modules 2>&1 | findstr javafx.controls >nul
if !ERRORLEVEL! neq 0 (
  echo WARNING: JavaFX not found in the current JDK.
  echo    The GUI requires a JDK that bundles JavaFX (e.g. BellSoft Liberica,
  echo    Azul ZuluFX, or Oracle JDK).
  echo.
  echo    Download Liberica JDK: https://bell-sw.com/libericajdk/
  echo.
)

%JAVA_CMD% -jar "%APP_JAR%" %*
pause
