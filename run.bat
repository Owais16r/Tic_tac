@echo off
cd /d "%~dp0"
if not exist out\tictactoe\Main.class call build.bat
if errorlevel 1 exit /b 1
java -cp out tictactoe.Main
