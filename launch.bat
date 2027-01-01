@echo off
setlocal

pushd "%~dp0"
if errorlevel 1 (
    echo ERROR: Could not switch to the Agentica directory.
    pause
    exit /b 1
)

:: ── Configuration ──────────────────────────────────────────────
:: LM Studio base URL (running locally on Windows)
if not defined LLM_BASE_URL set "LLM_BASE_URL=http://localhost:1234"

:: Model name as shown in LM Studio
if not defined LLM_MODEL set "LLM_MODEL=google/gemma-4-12b-qat"

:: Path to the fat-jar (adjust version if needed)
set "JAR=%CD%\backend\target\agentica-backend-1.0-SNAPSHOT.jar"

:: Prefer the bundled custom JRE, then JAVA_HOME, else use system Java.
set "JAVA_BIN=java"
if exist "%CD%\backend\target\customjre\bin\java.exe" set "JAVA_BIN=%CD%\backend\target\customjre\bin\java.exe"
if "%JAVA_BIN%"=="java" if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_BIN=%JAVA_HOME%\bin\java.exe"

:: Path to the UI folder
set "AGENTICA_UI_ROOT=%CD%\ui"

:: Drop JVM-control variables so inherited environment cannot inject agents,
:: libraries, or classpath entries into the production launcher.
set "JAVA_TOOL_OPTIONS="
set "_JAVA_OPTIONS="
set "JDK_JAVA_OPTIONS="
set "CLASSPATH="
set "LD_PRELOAD="
set "LD_LIBRARY_PATH="
set "DYLD_LIBRARY_PATH="
set "DYLD_INSERT_LIBRARIES="
set "DYLD_FRAMEWORK_PATH="
set "DYLD_FALLBACK_LIBRARY_PATH="
:: ────────────────────────────────────────────────────────────────

if not exist "%JAR%" (
    echo ERROR: Fat-jar not found at %JAR%
    echo Build it first with:  cd backend ^&^& mvn package -DskipTests
    pause
    popd
    exit /b 1
)

if "%JAVA_BIN%"=="java" (
    where java >nul 2>nul
    if errorlevel 1 (
        echo ERROR: Java 25 was not found on PATH. Install JDK 25 or use the bundled JRE.
        pause
        popd
        exit /b 1
    )
)

echo Starting Agentica desktop...
"%JAVA_BIN%" -XX:+DisableAttachMechanism -cp "%JAR%" agentica.DesktopLauncher
set "EXIT_CODE=%ERRORLEVEL%"
popd
if not "%EXIT_CODE%"=="0" pause
exit /b %EXIT_CODE%
