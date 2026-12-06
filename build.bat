@echo off
rem Compiles the server. Needs a JDK 17 or newer on PATH (check: javac -version).
cd /d "%~dp0"
if exist out rmdir /s /q out
mkdir out
if not exist dist mkdir dist
javac --release 17 -encoding UTF-8 -d out src\main\java\tictactoe\*.java
if errorlevel 1 (
  echo.
  echo BUILD FAILED - is a JDK 17+ installed and on PATH?  ^(run: javac -version^)
  exit /b 1
)
jar cfe dist\tictactoe.jar tictactoe.Main -C out .
echo Build OK
