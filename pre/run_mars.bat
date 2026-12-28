@echo off
chcp 65001 >nul
rem ============================================================
rem  Run MIPS assembly with Mars CLI (machine-path independent)
rem  Usage (from any directory):
rem      run_mars.bat mips.txt
rem      run_mars.bat mips.txt < input.txt
rem      run_mars.bat code.asm --start-at-main
rem  No argument: runs mips.txt in the current directory.
rem  The jar is located via %~dp0 (this script's folder),
rem  so the whole folder works on any PC with Java >= 17.
rem ============================================================
set "MARS_JAR=%~dp0tools\mars\mars-2026-BUAA.jar"
if "%~1"=="" (
    java -jar "%MARS_JAR%" --no-copyright mips.txt
) else (
    java -jar "%MARS_JAR%" --no-copyright %*
)
echo.
pause
