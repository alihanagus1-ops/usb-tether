"""Windows network, ADB, privilege, and sing-box process helpers."""

from __future__ import annotations

import ctypes
import os
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path
from typing import Callable, Optional

from config_generator import generate_singbox_config, write_singbox_config

def _base_dirs() -> list[Path]:
    """Return candidate base directories for bundled and adjacent resources."""
    dirs: list[Path] = []
    meipass = getattr(sys, "_MEIPASS", None)
    if meipass:
        dirs.append(Path(meipass))
    if getattr(sys, "frozen", False):
        dirs.append(Path(sys.executable).resolve().parent)
    dirs.append(Path(__file__).resolve().parent)
    return dirs


APP_DIR = Path(sys.executable).resolve().parent if getattr(sys, "frozen", False) else Path(__file__).resolve().parent


def _no_window_flags() -> int:
    if os.name == "nt":
        return subprocess.CREATE_NO_WINDOW
    return 0


def is_admin() -> bool:
    if os.name != "nt":
        return False
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except Exception:
        return False


def relaunch_as_admin(script_path: Optional[str] = None) -> bool:
    """Ask Windows UAC to relaunch the current app with admin privileges."""
    if os.name != "nt":
        return False
    if getattr(sys, "frozen", False):
        exe = sys.executable
        args = " ".join(f'"{arg}"' for arg in sys.argv[1:])
        cwd = str(Path(exe).resolve().parent)
    else:
        target_script = script_path or str(Path(sys.argv[0]).resolve())
        args = " ".join(f'"{arg}"' for arg in [target_script, *sys.argv[1:]])
        exe = sys.executable
        cwd = str(Path(target_script).parent)
    result = ctypes.windll.shell32.ShellExecuteW(
        None,
        "runas",
        exe,
        args,
        cwd,
        1,
    )
    return int(result) > 32


def find_adb() -> Optional[str]:
    in_path = shutil.which("adb")
    if in_path:
        return in_path

    candidates: list[Path] = []
    local_app_data = os.environ.get("LOCALAPPDATA")
    if local_app_data:
        candidates.append(Path(local_app_data) / "Android" / "Sdk" / "platform-tools" / "adb.exe")
    android_home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if android_home:
        candidates.append(Path(android_home) / "platform-tools" / "adb.exe")
    candidates.append(Path(r"C:\platform-tools\adb.exe"))
    for base in _base_dirs():
        candidates.append(base / "bin" / "adb.exe")
        candidates.append(base / "adb.exe")

    for path in candidates:
        if path.is_file():
            return str(path)
    return None


def find_singbox() -> Optional[str]:
    for base in _base_dirs():
        for rel in (Path("bin") / "sing-box.exe", Path("sing-box.exe")):
            candidate = base / rel
            if candidate.is_file():
                return str(candidate)
    in_path = shutil.which("sing-box")
    if in_path:
        return in_path
    return None


def get_singbox_version(singbox_path: str) -> str:
    try:
        proc = subprocess.run(
            [singbox_path, "version"],
            capture_output=True,
            text=True,
            timeout=5,
            creationflags=_no_window_flags(),
        )
        first_line = (proc.stdout or proc.stderr).strip().splitlines()
        return first_line[0] if first_line else "Bilinmiyor"
    except Exception as exc:
        return f"Hata ({exc})"


def parse_adb_devices(output: str) -> tuple[Optional[str], Optional[str]]:
    """Parse `adb devices` stdout.

    Returns (serial, error_message).
    """
    unauthorized: list[str] = []
    offline: list[str] = []
    for raw_line in output.splitlines():
        line = raw_line.strip()
        if not line or line.lower().startswith("list of devices") or line.startswith("*"):
            continue
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1].lower()
        if state == "device":
            return serial, None
        if state == "unauthorized":
            unauthorized.append(serial)
        elif state == "offline":
            offline.append(serial)

    if unauthorized:
        return None, (
            "Telefon bağlı ama USB hata ayıklama izni verilmemiş. "
            "Telefon ekranındaki pencereden 'İzin ver' seçeneğine dokunun."
        )
    if offline:
        return None, "Telefon çevrimdışı (offline) görünüyor. USB kablosunu çıkarıp tekrar takın."
    return None, "USB ile bağlı bir Android cihaz bulunamadı. Kabloyu ve USB Hata Ayıklama ayarını kontrol edin."


def check_adb_device(adb_path: str) -> tuple[Optional[str], Optional[str]]:
    proc = subprocess.run(
        [adb_path, "devices"],
        capture_output=True,
        text=True,
        timeout=15,
        creationflags=_no_window_flags(),
    )
    if proc.returncode != 0:
        err = (proc.stderr or proc.stdout).strip()
        return None, f"adb devices başarısız oldu: {err}"
    return parse_adb_devices(proc.stdout)


def adb_forward(adb_path: str, local_port: int = 1080, remote_port: int = 1080) -> None:
    proc = subprocess.run(
        [adb_path, "forward", f"tcp:{local_port}", f"tcp:{remote_port}"],
        capture_output=True,
        text=True,
        timeout=10,
        creationflags=_no_window_flags(),
    )
    if proc.returncode != 0:
        err = (proc.stderr or proc.stdout).strip()
        raise RuntimeError(f"adb forward başarısız oldu: {err}")


def adb_remove_forward(adb_path: str, local_port: int = 1080) -> bool:
    try:
        proc = subprocess.run(
            [adb_path, "forward", "--remove", f"tcp:{local_port}"],
            capture_output=True,
            text=True,
            timeout=5,
            creationflags=_no_window_flags(),
        )
        return proc.returncode == 0
    except Exception:
        return False


def verify_socks5_ready(host: str = "127.0.0.1", port: int = 1080, timeout: float = 2.5) -> tuple[bool, str]:
    """Perform a minimal SOCKS5 greeting to verify the Android server is running."""
    try:
        with socket.create_connection((host, port), timeout=timeout) as sock:
            sock.settimeout(timeout)
            sock.sendall(b"\x05\x01\x00")
            reply = sock.recv(2)
            if reply == b"\x05\x00":
                return True, "SOCKS5 sunucusu hazır."
            return False, (
                f"127.0.0.1:{port} yanıt verdi ama geçerli bir SOCKS5 cevabı dönmedi ({reply!r}). "
                "Telefondaki USB Tether uygulamasının açık olduğundan emin olun."
            )
    except OSError:
        return False, (
            f"Telefondaki SOCKS5 sunucusuna (127.0.0.1:{port}) ulaşılamıyor. "
            "Önce telefondaki USB Tether uygulamasında 'Başlat' düğmesine basın."
        )


def check_singbox_config(singbox_path: str, config_path: Path) -> tuple[bool, str]:
    proc = subprocess.run(
        [singbox_path, "check", "-c", str(config_path)],
        capture_output=True,
        text=True,
        timeout=10,
        creationflags=_no_window_flags(),
    )
    if proc.returncode == 0:
        return True, (proc.stderr or proc.stdout).strip()
    return False, (proc.stderr or proc.stdout).strip()


def flush_dns() -> None:
    if os.name != "nt":
        return
    try:
        subprocess.run(
            ["ipconfig", "/flushdns"],
            capture_output=True,
            text=True,
            timeout=10,
            creationflags=_no_window_flags(),
        )
    except Exception:
        pass


class TunnelController:
    """Manages the full lifecycle: adb forward -> sing-box TUN -> clean restore."""

    def __init__(
        self,
        log_cb: Callable[[str], None],
        state_cb: Callable[[str, Optional[str]], None],
    ) -> None:
        self._log = log_cb
        self._state = state_cb
        self._lock = threading.Lock()
        self._process: Optional[subprocess.Popen[str]] = None
        self._adb_path: Optional[str] = None
        self._active_port: Optional[int] = None
        self._config_path: Optional[Path] = None
        self._stopping = False
        self._reader_thread: Optional[threading.Thread] = None

    @property
    def is_running(self) -> bool:
        proc = self._process
        return proc is not None and proc.poll() is None

    def connect(
        self,
        port: int = 1080,
        dns_server: str = "1.1.1.1",
        dns_fallback: str = "8.8.8.8",
        udp_enabled: bool = True,
        verbose_log: bool = False,
    ) -> bool:
        with self._lock:
            if self.is_running:
                return True
            self._stopping = False

        self._state("connecting", None)

        adb_path = find_adb()
        if not adb_path:
            msg = "adb.exe bulunamadı. platform-tools kurulu olduğundan emin olun."
            self._log(f"[HATA] {msg}")
            self._state("error", msg)
            return False

        singbox_path = find_singbox()
        if not singbox_path:
            msg = (
                "sing-box.exe bulunamadı. windows-app\\bin\\sing-box.exe konumuna "
                "yerleştirin."
            )
            self._log(f"[HATA] {msg}")
            self._state("error", msg)
            return False

        self._adb_path = adb_path
        self._active_port = port

        try:
            self._log("USB cihazı kontrol ediliyor…")
            serial, err = check_adb_device(adb_path)
            if err:
                self._log(f"[HATA] {err}")
                self._state("error", err)
                return False
            self._log(f"Cihaz bulundu: {serial}")

            self._log(f"Port yönlendiriliyor: adb forward tcp:{port} tcp:{port}")
            adb_forward(adb_path, local_port=port, remote_port=port)

            self._log("Telefondaki SOCKS5 sunucusu doğrulanıyor…")
            ok, verify_msg = verify_socks5_ready("127.0.0.1", port)
            if not ok:
                adb_remove_forward(adb_path, port)
                self._log(f"[HATA] {verify_msg}")
                self._state("error", verify_msg)
                return False
            self._log("SOCKS5 sunucusu yanıt verdi.")

            config = generate_singbox_config(
                socks_host="127.0.0.1",
                socks_port=port,
                dns_server=dns_server,
                dns_fallback=dns_fallback,
                udp_over_tcp=udp_enabled,
                log_level="info" if verbose_log else "warn",
            )
            temp_dir = Path(tempfile.gettempdir()) / "usb-tether"
            config_path = write_singbox_config(temp_dir / "singbox_config.json", config)
            self._config_path = config_path

            self._log("sing-box yapılandırması doğrulanıyor…")
            cfg_ok, cfg_msg = check_singbox_config(singbox_path, config_path)
            if not cfg_ok:
                self._cleanup_after_failure()
                err_msg = f"sing-box ayar hatası: {cfg_msg}"
                self._log(f"[HATA] {err_msg}")
                self._state("error", err_msg)
                return False
            if cfg_msg:
                self._log(f"[sing-box uyarısı] {cfg_msg}")

            mode = "TCP + UDP-over-TCP v2" if udp_enabled else "yalnızca TCP"
            self._log(f"sing-box TUN arayüzü başlatılıyor ({mode}, DNS TCP üzerinden)…")
            creationflags = _no_window_flags()
            if os.name == "nt":
                # Needed so we can send CTRL_BREAK_EVENT for graceful Wintun/route cleanup.
                creationflags |= subprocess.CREATE_NEW_PROCESS_GROUP

            proc = subprocess.Popen(
                [singbox_path, "run", "-c", str(config_path)],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding="utf-8",
                errors="replace",
                bufsize=1,
                creationflags=creationflags,
            )
            with self._lock:
                self._process = proc

            self._reader_thread = threading.Thread(
                target=self._read_output,
                args=(proc,),
                daemon=True,
            )
            self._reader_thread.start()

            # Wait briefly to catch immediate startup failures (e.g., missing admin or Wintun error).
            time.sleep(1.2)
            if proc.poll() is not None:
                self._cleanup_after_failure()
                msg = (
                    f"sing-box beklenmedik şekilde kapandı (kod: {proc.returncode}). "
                    "Ayrıntılar için aşağıdaki günlüğe bakın."
                )
                self._log(f"[HATA] {msg}")
                self._state("error", msg)
                return False

            flush_dns()
            mode = "TCP + UDP trafiği" if udp_enabled else "TCP trafiği"
            self._log(f"Bağlantı kuruldu! Tüm {mode} ve DNS USB üzerinden yönlendiriliyor.")
            self._state("connected", None)
            return True

        except Exception as exc:
            self._cleanup_after_failure()
            msg = str(exc)
            self._log(f"[HATA] {msg}")
            self._state("error", msg)
            return False

    def disconnect(self) -> None:
        with self._lock:
            if self._stopping:
                return
            self._stopping = True
            proc = self._process
            adb_path = self._adb_path
            port = self._active_port
            config_path = self._config_path

        if proc is not None or port is not None:
            self._state("disconnecting", None)
            self._log("Bağlantı kesiliyor ve ağ ayarları geri yükleniyor…")

        # 1) Stop sing-box gracefully so it deletes Wintun adapter, routes, and DNS rules.
        if proc is not None and proc.poll() is None:
            try:
                if os.name == "nt":
                    proc.send_signal(signal.CTRL_BREAK_EVENT)
                else:
                    proc.terminate()
                proc.wait(timeout=4.0)
                self._log("sing-box düzgün şekilde kapatıldı.")
            except Exception:
                try:
                    proc.terminate()
                    proc.wait(timeout=2.5)
                except Exception:
                    try:
                        proc.kill()
                        proc.wait(timeout=2.0)
                    except Exception:
                        pass
                self._log("sing-box zorla kapatıldı.")

        # 2) Remove adb port forwarding.
        if adb_path and port:
            removed = adb_remove_forward(adb_path, port)
            if removed:
                self._log(f"adb forward kaldırıldı (tcp:{port}).")

        # 3) Clean up temporary config file.
        if config_path and config_path.exists():
            try:
                config_path.unlink()
            except OSError:
                pass

        # 4) Flush Windows DNS cache so normal networking resumes immediately.
        flush_dns()

        with self._lock:
            self._process = None
            self._active_port = None
            self._config_path = None
            self._stopping = False

        self._log("Ağ ayarları eski haline döndürüldü.")
        self._state("disconnected", None)

    def _cleanup_after_failure(self) -> None:
        adb_path = self._adb_path
        port = self._active_port
        config_path = self._config_path

        with self._lock:
            self._process = None
            self._active_port = None
            self._config_path = None

        if adb_path and port:
            adb_remove_forward(adb_path, port)
        if config_path and config_path.exists():
            try:
                config_path.unlink()
            except OSError:
                pass
        flush_dns()

    def _read_output(self, proc: subprocess.Popen[str]) -> None:
        try:
            assert proc.stdout is not None
            for line in proc.stdout:
                cleaned = line.rstrip()
                if cleaned:
                    self._log(f"[sing-box] {cleaned}")
        except Exception:
            pass
        finally:
            unexpected = False
            with self._lock:
                if self._process is proc and not self._stopping:
                    unexpected = True
            if unexpected:
                self._log("[UYARI] sing-box süreci beklenmedik şekilde sonlandı; ağ temizleniyor…")
                self.disconnect()
