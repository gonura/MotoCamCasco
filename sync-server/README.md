# MotoSync Server

Servidor ligero sin dependencias (Python 3) para recibir respaldos automáticos por Wi-Fi / Tailscale desde **Grabadora Casco** y **MotoCam Casco**.

## Uso en Windows

Ejecuta `iniciar-windows.bat` (guarda en `%USERPROFILE%\Videos\MotoSync\Audios` y `Videos`, escuchando en el puerto `8765`).

Si Windows Firewall bloquea conexiones entrantes en el puerto `8765`, ejecuta en PowerShell como Administrador:

```powershell
New-NetFirewallRule -DisplayName "MotoSync Server 8765" -Direction Inbound -Protocol TCP -LocalPort 8765 -Action Allow
```

## Uso en Linux (Ubuntu / Linux Mint)

```bash
chmod +x instalar-linux-service.sh
./instalar-linux-service.sh "$HOME/MotoSync" 8765
```

## Endpoints

- `GET /` — panel web con archivos sincronizados y descarga directa.
- `GET /api/ping` — estado del servidor y espacio libre en disco.
- `GET /api/files?type=audio|video` — lista de archivos ya respaldados (evita duplicados).
- `POST /api/upload` — subida en streaming (`X-File-Name`, `X-Media-Type`, `Content-Length`, opcional `X-Api-Key`).
