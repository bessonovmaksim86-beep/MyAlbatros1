@echo off
setlocal
cd /d "%~dp0"

REM 1C agent launcher.
REM This file is intentionally ASCII-only with CRLF line endings:
REM cmd.exe misparses UTF-8 Cyrillic text and LF-only line breaks.
REM Russian messages come from the Java agent, not from this script.

REM The shipped jar is built with --release 17, so any Java 17+ runs it.
REM An older runtime stops with UnsupportedClassVersionError, so versions are
REM checked here instead of taking the first java found.
set "REQUIRED=17"
set "JAVA_EXE="
set "SEEN="

REM 1. Java in PATH, when it is new enough.
where java >nul 2>nul
if not errorlevel 1 call :check java

REM 2. Java installed but not in PATH: check standard folders. Every matching
REM one overwrites the choice, and folders sort by version, so the newest wins.
if not defined JAVA_EXE for /d %%D in (
    "C:\Program Files\Java\jdk*"
    "C:\Program Files\Java\jre*"
    "C:\Program Files\Eclipse Adoptium\jdk*"
    "C:\Program Files\Eclipse Adoptium\jre*"
    "C:\Program Files\Microsoft\jdk*"
    "C:\Program Files\Amazon Corretto\jdk*"
    "C:\Program Files\BellSoft\LibericaJDK*"
) do if exist "%%~D\bin\java.exe" call :check "%%~D\bin\java.exe"

if defined JAVA_EXE goto javachosen
if defined SEEN goto oldjava
goto nojava

:javachosen

REM The agent is shipped as one jar file. Separate .class files are still
REM accepted: they need both OneCAgent.class and OneCAgent$Config.class.
if exist "onec-agent.jar" goto runjar
if exist "OneCAgent.class" goto runclasses

echo.
echo ERROR: onec-agent.jar not found in this folder:
echo   %~dp0
echo Copy onec-agent.jar here next to this file.
echo.
pause
exit /b 1

:runjar
REM UTF-8 console: the agent prints Russian text, cp866 would garble it.
chcp 65001 >nul

echo ========================================
echo  1C agent
echo  Address: 127.0.0.1:7790
echo  Close this window to stop the agent.
echo ========================================
echo  Java: %JAVA_EXE%
echo  File: onec-agent.jar
echo.

"%JAVA_EXE%" -Dfile.encoding=UTF-8 -jar "%~dp0onec-agent.jar"
goto stopped

:runclasses
chcp 65001 >nul

if not exist "OneCAgent$Config.class" goto noconfig

echo ========================================
echo  1C agent
echo  Address: 127.0.0.1:7790
echo  Close this window to stop the agent.
echo ========================================
echo  Java: %JAVA_EXE%
echo  File: OneCAgent.class
echo.

"%JAVA_EXE%" -Dfile.encoding=UTF-8 -cp "%~dp0." OneCAgent
goto stopped

:stopped
echo.
echo Agent stopped. Press any key to close.
pause >nul
exit /b 0

:noconfig
echo.
echo ERROR: OneCAgent$Config.class is missing.
echo Copy onec-agent.jar instead of separate class files:
echo it is one file and cannot be copied partially.
echo.
pause
exit /b 1

:nojava
echo.
echo ERROR: Java not found.
echo Install Java 17 or newer, then run this file again.
echo Download: https://adoptium.net/temurin/releases/?version=17
echo.
echo If Java is already installed, add its bin folder to PATH
echo or write the full path to java.exe in this file.
echo.
pause
exit /b 1

:oldjava
echo.
echo ERROR: Java 17 or newer is required, but the newest Java found is older:
echo   %SEEN%
echo The agent jar is built for Java 17. An older runtime stops with
echo UnsupportedClassVersionError before the agent starts.
echo Install Java 17 or newer: https://adoptium.net/temurin/releases/?version=17
echo.
pause
exit /b 1

:check
REM %~1 = java launcher to test. Keeps it in JAVA_EXE when its version fits.
set "SEEN=%~1"
set "VER="
for /f "usebackq tokens=3" %%V in (`"%~1" -version 2^>^&1`) do if not defined VER set "VER=%%~V"
if not defined VER exit /b 1
REM Java 8 and older report "1.8.0_202": the real number is the second part.
set "MAJOR=%VER%"
for /f "delims=. tokens=1,2" %%A in ("%VER%") do if "%%A"=="1" set "MAJOR=%%B"
REM A non-numeric value means the version line was not understood: skip it.
set /a "MAJOR_NUM=MAJOR" >nul 2>nul || exit /b 1
if %MAJOR_NUM% LSS %REQUIRED% exit /b 1
set "JAVA_EXE=%~1"
exit /b 0
