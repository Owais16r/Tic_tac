@echo off
cd /d "%~dp0"
if not exist out\tictactoe\Main.class call build.bat
java -cp out tictactoe.GeminiCheck
