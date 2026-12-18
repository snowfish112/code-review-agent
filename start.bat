@echo off
title Code Review Agent - One-Click Launch
setlocal

REM ============================================================
REM  Code Review Agent - one-click launcher (Windows)
REM  Double click: check env -> start Ollama -> pull model -> run app -> open browser
REM  Change model : edit MODEL below, or run `start.bat deepseek-coder-v2`
REM  Check only   : run `start.bat --check`
REM  NOTE: keep this file ASCII-only. Windows cmd.exe reads .bat using the
REM        system code page; non-ASCII bytes break parsing on some machines.
REM ============================================================

set "MODEL=qwen2.5-coder:7b"
set "PORT=8080"
set "OLLAMA_URL=http://127.0.0.1:11434"

REM Scan ALL args: --check anywhere = check-only; first other arg = model name
set "CHECKONLY=0"
:parse_args
if "%~1"=="" goto :args_done
if /I "%~1"=="--check" (
  set "CHECKONLY=1"
) else if "%MODEL%"=="qwen2.5-coder:7b" (
  set "MODEL=%~1"
)
shift
goto :parse_args
:args_done

echo.
echo ============================================================
echo   Code Review Agent - One-Click Launch
echo   Model : %MODEL%
echo   URL   : http://localhost:%PORT%
echo ============================================================
echo.

REM ---------- 1. JDK ----------
REM Prefer JAVA_HOME's java: PATH may point to an old JRE while Maven uses JAVA_HOME.
set "JAVA_BIN=java"
if defined JAVA_HOME (
  if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_BIN=%JAVA_HOME%\bin\java.exe"
)
"%JAVA_BIN%" -version > "%TEMP%\cra_javaver.txt" 2>&1
if errorlevel 1 (
  echo [X] java not found. Install JDK 17+: https://adoptium.net
  goto :fail
)
for /f "tokens=3" %%v in ('findstr /i "version" "%TEMP%\cra_javaver.txt"') do set "JAVAVER=%%v"
set "JAVAVER=%JAVAVER:"=%"
for /f "tokens=1 delims=." %%m in ("%JAVAVER%") do set "JAVAMAJOR=%%m"
if %JAVAMAJOR% LSS 17 (
  echo [X] JDK too old: %JAVAVER%. Need 17+: https://adoptium.net
  goto :fail
)
echo [OK] JDK %JAVAVER%

REM ---------- 2. Maven ----------
where mvn >nul 2>&1
if errorlevel 1 (
  echo [X] Maven not found. Install 3.8+: https://maven.apache.org
  goto :fail
)
echo [OK] Maven

REM ---------- 3. Ollama ----------
where ollama >nul 2>&1
if errorlevel 1 (
  echo [X] Ollama not found. Install: https://ollama.com/download
  goto :fail
)
echo [OK] Ollama

REM ---------- 4. Ollama service ----------
set /a TRY=0
:check_ollama
curl -s -o NUL -w "%%{http_code}" %OLLAMA_URL%/api/tags > "%TEMP%\cra_code.txt" 2>nul
set /p OLLAMA_CODE=<%TEMP%\cra_code.txt
if "%OLLAMA_CODE%"=="200" goto :ollama_up
if %TRY% GEQ 1 goto :ollama_start
set /a TRY+=1
goto :check_ollama

:ollama_start
echo [!] Ollama service not running, starting it...
start "OllamaServe" ollama serve
set /a TRY=0
:wait_ollama
ping -n 2 127.0.0.1 >nul
curl -s -o NUL -w "%%{http_code}" %OLLAMA_URL%/api/tags > "%TEMP%\cra_code.txt" 2>nul
set /p OLLAMA_CODE=<%TEMP%\cra_code.txt
if "%OLLAMA_CODE%"=="200" goto :ollama_up
set /a TRY+=1
if %TRY% GEQ 30 (
  echo [X] Ollama start timeout. Run ollama serve manually and retry.
  goto :fail
)
goto :wait_ollama

:ollama_up
echo [OK] Ollama service ready

REM ---------- 5. Model ----------
ollama list | findstr /I /C:"%MODEL%" >nul 2>&1
if not errorlevel 1 goto :model_ok
if "%CHECKONLY%"=="1" (
  echo [!] Model %MODEL% is NOT installed locally. It will be pulled on first launch.
  goto :check_summary
)
echo [!] Model %MODEL% not found locally, pulling it (about 4.7GB, please wait)...
ollama pull %MODEL%
if errorlevel 1 (
  echo [X] Model pull failed. Check your network and retry.
  goto :fail
)
:model_ok
echo [OK] Model %MODEL% ready

REM ---------- 6. Check-only mode ----------
:check_summary
if "%CHECKONLY%"=="1" (
  echo.
  echo ============================================================
  echo   Environment check passed. All dependencies are ready.
  echo   Run without --check to start the service.
  echo ============================================================
  goto :ok
)

REM ---------- 7. Port check ----------
curl -s -o NUL -w "%%{http_code}" http://127.0.0.1:%PORT%/api/review/progress > "%TEMP%\cra_code.txt" 2>nul
set /p APPCODE=<%TEMP%\cra_code.txt
if "%APPCODE%"=="200" (
  echo [!] Port %PORT% already in use. An old instance may still be running.
)

REM ---------- 8. Start app (override model via command-line arg) ----------
echo.
echo [!] Building and starting service (first run takes 1-2 min)...
start "CodeReviewAgent" cmd /k mvn spring-boot:run -Dspring-boot.run.arguments="--server.port=%PORT% --spring.ai.ollama.chat.model=%MODEL%"

REM ---------- 9. Wait for readiness, then open browser ----------
set /a TRY=0
:wait_app
ping -n 3 127.0.0.1 >nul
curl -s -o NUL -w "%%{http_code}" http://127.0.0.1:%PORT%/api/review/progress > "%TEMP%\cra_code.txt" 2>nul
set /p APPCODE=<%TEMP%\cra_code.txt
if "%APPCODE%"=="200" goto :app_up
set /a TRY+=1
if %TRY% GEQ 90 (
  echo [X] Service start timeout. Check the CodeReviewAgent window for errors.
  goto :fail
)
goto :wait_app

:app_up
echo [OK] Service ready, opening browser...
start "" http://localhost:%PORT%/
echo.
echo ============================================================
echo   Started successfully!
echo   - Open : http://localhost:%PORT% in your browser
echo   - Stop : close the window titled CodeReviewAgent
echo   - Model: run `start.bat deepseek-coder-v2` to switch model
echo   - Check: run `start.bat --check`
echo ============================================================
goto :ok

:fail
echo.
echo [X] Launch failed. Fix the issue above and retry.
echo.
pause
exit /b 1

:ok
echo.
pause
exit /b 0
