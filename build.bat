@echo off
rem Compile DiskImage Explorer pour Java 8 et prepare release\DiskImageExplorer (il faut un JDK 8 ou plus recent).
rem Builds DiskImage Explorer for Java 8 into release\DiskImageExplorer (a JDK 8 or later is needed).
cd /d "%~dp0"
if exist build rmdir /s /q build
mkdir build
javac --release 8 -version >nul 2>nul
if errorlevel 1 (set CIBLE=-source 8 -target 8) else (set CIBLE=--release 8)
javac -nowarn %CIBLE% -encoding UTF-8 -d build src\fr\diolum\diskimage\*.java
if errorlevel 1 exit /b 1
copy /y src\fr\diolum\diskimage\lang_*.txt build\fr\diolum\diskimage\ >nul
if exist release\DiskImageExplorer rmdir /s /q release\DiskImageExplorer
mkdir release\DiskImageExplorer
jar cfm release\DiskImageExplorer\DiskImageExplorer.jar manifest.txt -C build .
if errorlevel 1 exit /b 1
copy /y dist\* release\DiskImageExplorer\ >nul
copy /y LICENSE release\DiskImageExplorer\ >nul
echo release\DiskImageExplorer\DiskImageExplorer.jar
