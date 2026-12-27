@echo off
rem Lance DiskImage Explorer (il faut Java 8 ou plus recent)
rem Starts DiskImage Explorer (Java 8 or later is required)
cd /d "%~dp0"
where javaw >nul 2>nul
if errorlevel 1 (
  echo Java est introuvable : il faut Java 8 ou plus recent. Pour l installer, taper :
  echo Java was not found: Java 8 or later is required. To install it, type:
  echo.
  echo   winget install -e --id BellSoft.LibericaJRE.8
  echo.
  echo Puis relancer. / Then start again.
  pause
  exit /b 1
)
start "" javaw -jar DiskImageExplorer.jar %*
