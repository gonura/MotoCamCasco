@echo off
title MotoSync Server (Puerto 8765)
cd /d "%~dp0"

set "BACKUP_DIR=%USERPROFILE%\Videos\MotoSync"
set "PORT=8765"

echo =====================================================
echo   MotoSync Server - Respaldo local Audios y Videos
echo   Carpeta: %BACKUP_DIR%
echo   Puerto:  %PORT%
echo =====================================================
echo.

python motosync_server.py --host 0.0.0.0 --port %PORT% --dir "%BACKUP_DIR%"
pause
