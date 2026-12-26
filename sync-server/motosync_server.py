#!/usr/bin/env python3
"""
MotoSync Server - Servidor ligero de respaldo local para Grabadora Casco y MotoCam Casco.
Sin dependencias externas (solo biblioteca estandar de Python 3).
Compatible con Windows, Linux (Ubuntu/Mint/Debian) y macOS sobre Wi-Fi local o Tailscale.
"""

import argparse
import html
import json
import os
import re
import shutil
import socket
import sys
import urllib.parse
from datetime import datetime
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

CHUNK_SIZE = 65536
SAFE_NAME_RE = re.compile(r"[^A-Za-z0-9._\- ()]+")


def sanitize_filename(raw_name: str) -> str:
    base = os.path.basename(raw_name.strip())
    cleaned = SAFE_NAME_RE.sub("_", base).strip(". ")
    if not cleaned:
        cleaned = f"archivo_{datetime.now().strftime('%Y%m%d_%H%M%S')}"
    return cleaned


def media_subdir(root: Path, media_type: str) -> Path:
    folder = "Audios" if media_type == "audio" else "Videos"
    target = root / folder
    target.mkdir(parents=True, exist_ok=True)
    return target


def format_size(size_bytes: int) -> str:
    if size_bytes >= 1024 * 1024 * 1024:
        return f"{size_bytes / (1024 ** 3):.2f} GB"
    if size_bytes >= 1024 * 1024:
        return f"{size_bytes / (1024 ** 2):.1f} MB"
    return f"{max(1, size_bytes // 1024)} KB"


class MotoSyncServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, server_address, storage_dir: Path, api_key: str):
        self.storage_dir = storage_dir
        self.api_key = api_key
        media_subdir(storage_dir, "audio")
        media_subdir(storage_dir, "video")
        super().__init__(server_address, MotoSyncHandler)


class MotoSyncHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        ts = datetime.now().strftime("%H:%M:%S")
        line = f"[{ts}] {self.client_address[0]} - {fmt % args}\n"
        if sys.stdout is not None:
            try:
                sys.stdout.write(line)
                sys.stdout.flush()
            except Exception:
                pass

    def _check_auth(self) -> bool:
        expected = self.server.api_key
        if not expected:
            return True
        provided = self.headers.get("X-Api-Key", "")
        if provided == expected:
            return True
        self._send_json(HTTPStatus.UNAUTHORIZED, {"ok": False, "error": "API key invalida"})
        return False

    def _send_json(self, status: int, payload: dict):
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        query = urllib.parse.parse_qs(parsed.query)

        if path == "/api/ping":
            if not self._check_auth():
                return
            usage = shutil.disk_usage(self.server.storage_dir)
            self._send_json(
                HTTPStatus.OK,
                {
                    "ok": True,
                    "service": "MotoSync",
                    "version": "1.0",
                    "host": socket.gethostname(),
                    "free_bytes": usage.free,
                    "storage_dir": str(self.server.storage_dir),
                },
            )
            return

        if path == "/api/files":
            if not self._check_auth():
                return
            media_type = query.get("type", ["audio"])[0].lower()
            folder = media_subdir(self.server.storage_dir, media_type)
            files = {}
            for entry in folder.iterdir():
                if entry.is_file() and not entry.name.endswith(".part"):
                    try:
                        files[entry.name] = entry.stat().st_size
                    except OSError:
                        pass
            self._send_json(HTTPStatus.OK, {"ok": True, "type": media_type, "files": files})
            return

        if path.startswith("/download/"):
            parts = path.split("/", 3)
            if len(parts) == 4:
                mtype = "audio" if parts[2] == "audio" else "video"
                fname = sanitize_filename(urllib.parse.unquote(parts[3]))
                fpath = media_subdir(self.server.storage_dir, mtype) / fname
                if fpath.is_file():
                    self._stream_file(fpath)
                    return
            self.send_error(HTTPStatus.NOT_FOUND, "Archivo no encontrado")
            return

        if path == "/":
            self._render_dashboard()
            return

        self.send_error(HTTPStatus.NOT_FOUND, "Ruta no encontrada")

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path != "/api/upload":
            self.send_error(HTTPStatus.NOT_FOUND, "Ruta no encontrada")
            return

        if not self._check_auth():
            return

        raw_name = urllib.parse.unquote(self.headers.get("X-File-Name", ""))
        media_type = self.headers.get("X-Media-Type", "audio").strip().lower()
        content_len_hdr = self.headers.get("Content-Length")

        if not raw_name:
            self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "Falta X-File-Name"})
            return

        if not content_len_hdr or not content_len_hdr.isdigit():
            self._send_json(HTTPStatus.LENGTH_REQUIRED, {"ok": False, "error": "Falta Content-Length"})
            return

        expected_len = int(content_len_hdr)
        if expected_len <= 0:
            self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "Archivo vacio"})
            return

        safe_name = sanitize_filename(raw_name)
        folder = media_subdir(self.server.storage_dir, media_type)
        final_path = folder / safe_name
        part_path = folder / f".{safe_name}.part"

        received = 0
        try:
            with open(part_path, "wb") as out:
                remaining = expected_len
                while remaining > 0:
                    chunk = self.rfile.read(min(CHUNK_SIZE, remaining))
                    if not chunk:
                        break
                    out.write(chunk)
                    received += len(chunk)
                    remaining -= len(chunk)

            if received != expected_len:
                if part_path.exists():
                    part_path.unlink(missing_ok=True)
                self._send_json(
                    HTTPStatus.BAD_REQUEST,
                    {"ok": False, "error": f"Transferencia incompleta ({received}/{expected_len})"},
                )
                return

            os.replace(part_path, final_path)
            self._send_json(
                HTTPStatus.OK,
                {
                    "ok": True,
                    "file": safe_name,
                    "type": media_type,
                    "bytes": received,
                },
            )
        except Exception as exc:
            if part_path.exists():
                part_path.unlink(missing_ok=True)
            self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"ok": False, "error": str(exc)})

    def _stream_file(self, fpath: Path):
        size = fpath.stat().st_size
        self.send_response(HTTPStatus.OK)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Disposition", f'attachment; filename="{fpath.name}"')
        self.send_header("Content-Length", str(size))
        self.send_header("Connection", "close")
        self.end_headers()
        with open(fpath, "rb") as fh:
            while True:
                buf = fh.read(CHUNK_SIZE)
                if not buf:
                    break
                self.wfile.write(buf)

    def _render_dashboard(self):
        usage = shutil.disk_usage(self.server.storage_dir)
        audios = sorted(
            [p for p in media_subdir(self.server.storage_dir, "audio").iterdir() if p.is_file() and not p.name.endswith(".part")],
            key=lambda p: p.stat().st_mtime,
            reverse=True,
        )
        videos = sorted(
            [p for p in media_subdir(self.server.storage_dir, "video").iterdir() if p.is_file() and not p.name.endswith(".part")],
            key=lambda p: p.stat().st_mtime,
            reverse=True,
        )

        def render_rows(items, mtype):
            if not items:
                return "<p class='muted'>Sin archivos sincronizados aun.</p>"
            rows = []
            for p in items[:50]:
                st = p.stat()
                dt = datetime.fromtimestamp(st.st_mtime).strftime("%Y-%m-%d %H:%M")
                href = f"/download/{mtype}/{urllib.parse.quote(p.name)}"
                rows.append(
                    f"<li><a href='{href}'>{html.escape(p.name)}</a>"
                    f"<span>{format_size(st.st_size)} · {dt}</span></li>"
                )
            return "<ul>" + "".join(rows) + "</ul>"

        page = f"""<!doctype html>
<html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>MotoSync · {html.escape(socket.gethostname())}</title>
<style>
body{{margin:0;padding:24px;font-family:system-ui,-apple-system,sans-serif;background:#0b0e14;color:#f8fafc}}
.wrap{{max-width:860px;margin:0 auto}}
.card{{background:#141a26;border:1px solid #253046;border-radius:16px;padding:18px;margin-bottom:16px}}
h1{{margin:0 0 6px;font-size:22px;color:#00c2ff}}
h2{{margin:0 0 12px;font-size:15px;color:#10b981;text-transform:uppercase;letter-spacing:.04em}}
.muted{{color:#94a3b8;font-size:13px}}
ul{{list-style:none;padding:0;margin:0}}
li{{display:flex;justify-content:space-between;gap:12px;padding:8px 0;border-bottom:1px solid #1e293b;font-size:14px}}
li:last-child{{border-bottom:none}}
a{{color:#f8fafc;text-decoration:none;word-break:break-all}}
a:hover{{color:#00c2ff}}
span{{color:#94a3b8;white-space:nowrap;font-size:12px}}
</style></head><body><div class="wrap">
<div class="card">
<h1>MotoSync · {html.escape(socket.gethostname())}</h1>
<div class="muted">Carpeta: {html.escape(str(self.server.storage_dir))} · Espacio libre: {format_size(usage.free)}</div>
</div>
<div class="card"><h2>Videos ({len(videos)})</h2>{render_rows(videos, 'video')}</div>
<div class="card"><h2>Audios ({len(audios)})</h2>{render_rows(audios, 'audio')}</div>
</div></body></html>"""
        body = page.encode("utf-8")
        self.send_response(HTTPStatus.OK)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)


def main():
    parser = argparse.ArgumentParser(description="Servidor local MotoSync para respaldos por Wi-Fi / Tailscale")
    parser.add_argument("--host", default="0.0.0.0", help="IP de escucha (default: 0.0.0.0)")
    parser.add_argument("--port", type=int, default=8765, help="Puerto HTTP (default: 8765)")
    parser.add_argument(
        "--dir",
        default=str(Path.home() / "MotoSync"),
        help="Carpeta destino donde se crearan Audios/ y Videos/",
    )
    parser.add_argument("--key", default=os.environ.get("MOTOSYNC_API_KEY", ""), help="Clave API opcional")
    args = parser.parse_args()

    storage = Path(args.dir).expanduser().resolve()
    storage.mkdir(parents=True, exist_ok=True)

    if sys.stdout is None or sys.stderr is None:
        log_path = storage / "motosync.log"
        log_fh = open(log_path, "a", encoding="utf-8", buffering=1)
        if sys.stdout is None:
            sys.stdout = log_fh
        if sys.stderr is None:
            sys.stderr = log_fh

    server = MotoSyncServer((args.host, args.port), storage, args.key)
    print(f"MotoSync activo en http://{args.host}:{args.port}")
    print(f"Carpeta de respaldos: {storage}")
    if args.key:
        print("Autenticacion por X-Api-Key habilitada.")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nDeteniendo MotoSync...")
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
