# MotoCam Casco

Aplicación Android de grabación de video para motocicleta con captura de audio por intercomunicador Bluetooth (HFP / SCO) y supresión neuronal de ruido en tiempo real mediante **RNNoise**.

## Características principales

- **Audio desde intercomunicador Bluetooth (HFP / SCO)**:
  - Apertura automática y forzada del canal SCO compatible con Android 10–15 y dispositivos Xiaomi / HyperOS (`setCommunicationDevice` + respaldo `startBluetoothSco`).
  - Liberación limpia del canal SCO al detener la grabación para restaurar automáticamente el audio A2DP (música / navegación).
  - Monitor de micrófono en vivo con vúmetro en dB y dispositivo enrutado activo.
- **Limpieza de voz en tiempo real (C / NDK)**:
  - Supresión neuronal **RNNoise** a 48 kHz mono (elimina motor, viento y ruido de tráfico conservando la voz).
  - Filtro pasa-altos Butterworth a 85 Hz para cortar vibraciones graves del escape.
  - Control de ganancia (-6 dB a +18 dB) con limitador suave anti-saturación.
  - Posibilidad de activar/desactivar RNNoise y ajustar ganancia en vivo durante la grabación.
- **Motor de cámara Camera2 + OpenGL ES + MediaCodec**:
  - Detección automática de lentes físicos y lógicos (Ultra Gran Angular `0.6x`, Principal `1x`, Teleobjetivo `2x`, Frontal).
  - Zoom continuo mediante gesto de pellizco sobre la vista previa.
  - Modo **Dual PiP** (cámara trasera + frontal simultáneas) en dispositivos cuyo hardware soporte cámaras concurrentes (`getConcurrentCameraIds`).
  - Configuración completa: resolución (720p / 1080p / 4K), FPS (30 / 60), bitrate (4–24 Mbps), códec (H.264 / H.265), orientación y estabilización EIS/OIS.
- **Grabación en segundo plano y con pantalla apagada**:
  - Servicio en primer plano (`camera|microphone`) + `PARTIAL_WAKE_LOCK` + notificación persistente con cronómetro y botón directo para detener.
- **Galería integrada y respaldo automático (Wi-Fi / Tailscale)**:
  - Acceso rápido a los videos guardados en `Movies/MotoCamCasco` para reproducir, compartir o eliminar.
  - Sincronización automática por Wi-Fi en segundo plano y botón manual **Sincronizar** hacia tu PC Windows o servidor Linux usando `sync-server/motosync_server.py`.

## Compilación

El proyecto incluye flujo de compilación automática en GitHub Actions (`.github/workflows/build-apk.yml`) que genera el APK listo para instalar en cada actualización de la rama principal.

Para compilar localmente con Android SDK + NDK + CMake 3.22.1:

```bash
gradle assembleRelease
```

## Licencias de terceros

- [RNNoise](https://github.com/xiph/rnnoise) (BSD-3-Clause), incluido en `app/src/main/cpp/rnnoise/`.
