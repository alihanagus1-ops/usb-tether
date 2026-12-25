"""USB Tether — Windows GUI (Phase 2: sing-box TUN + DNS over TCP)."""

from __future__ import annotations

import atexit
import datetime
from pathlib import Path
import queue
import signal
import sys
import threading
import tkinter as tk
from tkinter import messagebox, scrolledtext, ttk
from typing import Optional

from network_manager import (
    TunnelController,
    _base_dirs,
    find_adb,
    find_singbox,
    flush_dns,
    get_singbox_version,
    is_admin,
    relaunch_as_admin,
)


class UsbTetherApp:
    def __init__(self, root: tk.Tk) -> None:
        self.root = root
        self.root.title("USB Tether")
        self.root.geometry("580x675")
        self.root.minsize(520, 620)
        self._apply_window_icon()

        self._ui_queue: queue.Queue[tuple[str, object]] = queue.Queue()
        self._state = "disconnected"
        self._is_admin = is_admin()
        self._worker: Optional[threading.Thread] = None

        self.controller = TunnelController(
            log_cb=lambda msg: self._ui_queue.put(("log", msg)),
            state_cb=lambda st, err: self._ui_queue.put(("state", (st, err))),
        )

        self._build_ui()
        self._refresh_tool_info()
        self._setup_cleanup_hooks()
        self._poll_ui_queue()

    def _apply_window_icon(self) -> None:
        for base in _base_dirs():
            icon_path = base / "usb_tether.ico"
            if icon_path.is_file():
                try:
                    self.root.iconbitmap(str(icon_path))
                except Exception:
                    pass
                return

    def _build_ui(self) -> None:
        style = ttk.Style(self.root)
        try:
            style.theme_use("vista")
        except tk.TclError:
            pass

        outer = ttk.Frame(self.root, padding=16)
        outer.pack(fill=tk.BOTH, expand=True)

        # Header
        header = ttk.Frame(outer)
        header.pack(fill=tk.X, pady=(0, 10))
        ttk.Label(
            header,
            text="USB Tether — Windows İstemcisi",
            font=("Segoe UI", 14, "bold"),
        ).pack(side=tk.LEFT)

        admin_text = "Yönetici: Evet" if self._is_admin else "Yönetici: Hayır"
        admin_color = "#1E8E3E" if self._is_admin else "#B06000"
        self.admin_label = tk.Label(
            header,
            text=admin_text,
            fg=admin_color,
            font=("Segoe UI", 9, "bold"),
        )
        self.admin_label.pack(side=tk.RIGHT)

        # Status card
        status_frame = ttk.LabelFrame(outer, text="Bağlantı Durumu", padding=14)
        status_frame.pack(fill=tk.X, pady=(0, 10))

        self.status_label = tk.Label(
            status_frame,
            text="● Bağlı Değil",
            font=("Segoe UI", 13, "bold"),
            fg="#5F6368",
            anchor="w",
        )
        self.status_label.pack(fill=tk.X)

        self.status_detail = ttk.Label(
            status_frame,
            text="Önce telefondaki USB Tether uygulamasında 'Başlat' düğmesine basın.",
            wraplength=510,
        )
        self.status_detail.pack(fill=tk.X, pady=(4, 10))

        btn_row = ttk.Frame(status_frame)
        btn_row.pack(fill=tk.X)

        self.connect_btn = tk.Button(
            btn_row,
            text="Bağlan",
            font=("Segoe UI", 11, "bold"),
            bg="#1E8E3E",
            fg="white",
            activebackground="#177333",
            activeforeground="white",
            relief=tk.FLAT,
            height=2,
            cursor="hand2",
            command=self._on_toggle_connect,
        )
        self.connect_btn.pack(side=tk.LEFT, fill=tk.X, expand=True)

        if not self._is_admin:
            self.elevate_btn = ttk.Button(
                btn_row,
                text="Yönetici Olarak Aç",
                command=self._on_request_admin,
            )
            self.elevate_btn.pack(side=tk.LEFT, padx=(8, 0))

        # Settings card
        settings_frame = ttk.LabelFrame(outer, text="Ayarlar", padding=10)
        settings_frame.pack(fill=tk.X, pady=(0, 10))

        self.port_var = tk.StringVar(value="1080")
        self.dns_var = tk.StringVar(value="1.1.1.1")
        self.dns_fallback_var = tk.StringVar(value="8.8.8.8")
        self.udp_var = tk.BooleanVar(value=True)
        self.verbose_log_var = tk.BooleanVar(value=False)

        ttk.Label(settings_frame, text="Port:").grid(row=0, column=0, sticky="w", padx=(0, 4))
        self.port_entry = ttk.Entry(settings_frame, textvariable=self.port_var, width=8)
        self.port_entry.grid(row=0, column=1, sticky="w", padx=(0, 16))

        ttk.Label(settings_frame, text="DNS (TCP):").grid(row=0, column=2, sticky="w", padx=(0, 4))
        self.dns_entry = ttk.Entry(settings_frame, textvariable=self.dns_var, width=14)
        self.dns_entry.grid(row=0, column=3, sticky="w", padx=(0, 16))

        ttk.Label(settings_frame, text="Yedek DNS:").grid(row=0, column=4, sticky="w", padx=(0, 4))
        self.dns_fallback_entry = ttk.Entry(settings_frame, textvariable=self.dns_fallback_var, width=14)
        self.dns_fallback_entry.grid(row=0, column=5, sticky="w")

        self.udp_check = ttk.Checkbutton(
            settings_frame,
            text="UDP Desteği (TCP içinden — UoT v2)",
            variable=self.udp_var,
        )
        self.udp_check.grid(row=1, column=0, columnspan=4, sticky="w", pady=(8, 0))

        self.verbose_log_check = ttk.Checkbutton(
            settings_frame,
            text="Ayrıntılı günlük",
            variable=self.verbose_log_var,
        )
        self.verbose_log_check.grid(row=1, column=4, columnspan=2, sticky="e", pady=(8, 0))

        # Tool detection info
        tools_frame = ttk.LabelFrame(outer, text="Araç Durumu", padding=10)
        tools_frame.pack(fill=tk.X, pady=(0, 10))

        self.adb_info = ttk.Label(tools_frame, text="adb: kontrol ediliyor…", wraplength=510)
        self.adb_info.pack(fill=tk.X)
        self.singbox_info = ttk.Label(tools_frame, text="sing-box: kontrol ediliyor…", wraplength=510)
        self.singbox_info.pack(fill=tk.X, pady=(2, 0))

        note_lbl = ttk.Label(
            tools_frame,
            text="Not (Aşama 3): UDP desteği TCP içinden tünellenir (UoT v2). Telefondaki güncel APK yüklü olmalıdır.",
            foreground="#5F6368",
            wraplength=510,
        )
        note_lbl.pack(fill=tk.X, pady=(4, 0))

        # Log viewer
        log_frame = ttk.LabelFrame(outer, text="Günlük (Log)", padding=8)
        log_frame.pack(fill=tk.BOTH, expand=True)

        self.log_box = scrolledtext.ScrolledText(
            log_frame,
            height=6,
            wrap=tk.WORD,
            font=("Consolas", 9),
            state=tk.DISABLED,
        )
        self.log_box.pack(fill=tk.BOTH, expand=True)

        footer = ttk.Frame(outer)
        footer.pack(fill=tk.X, pady=(8, 0))
        ttk.Button(footer, text="DNS Önbelleğini Temizle", command=self._on_flush_dns).pack(side=tk.LEFT)
        ttk.Button(footer, text="Günlüğü Temizle", command=self._clear_log).pack(side=tk.RIGHT)

    def _refresh_tool_info(self) -> None:
        adb_path = find_adb()
        if adb_path:
            p = Path(adb_path)
            self.adb_info.config(text=f"adb: ✓ ...\\{p.parent.name}\\{p.name}")
        else:
            self.adb_info.config(text="adb: ✗ Bulunamadı (Android platform-tools gerekli)")

        sb_path = find_singbox()
        if sb_path:
            ver = get_singbox_version(sb_path)
            p = Path(sb_path)
            self.singbox_info.config(text=f"sing-box: ✓ {ver} (...\\{p.parent.name}\\{p.name})")
        else:
            self.singbox_info.config(text="sing-box: ✗ Bulunamadı (windows-app\\bin\\sing-box.exe)")

    def _setup_cleanup_hooks(self) -> None:
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)
        atexit.register(self._atexit_cleanup)
        for sig in (signal.SIGINT, signal.SIGTERM):
            try:
                signal.signal(sig, self._on_signal)
            except (ValueError, OSError):
                pass

    def _atexit_cleanup(self) -> None:
        if self.controller.is_running:
            self.controller.disconnect()

    def _on_signal(self, _signum: int, _frame: object) -> None:
        self.controller.disconnect()
        try:
            self.root.after(0, self.root.destroy)
        except Exception:
            sys.exit(0)

    def _on_request_admin(self) -> None:
        if relaunch_as_admin():
            self.root.destroy()
        else:
            messagebox.showwarning(
                "Yönetici İzni",
                "Yönetici izni alınamadı veya iptal edildi.",
            )

    def _on_toggle_connect(self) -> None:
        if self._state in ("connected", "connecting"):
            self._start_disconnect()
            return

        if not self._is_admin:
            answer = messagebox.askyesno(
                "Yönetici İzni Gerekli",
                "TUN sanal ağ arayüzü oluşturmak için Windows yönetici izni gerekiyor.\n\n"
                "Program şimdi yönetici olarak yeniden başlatılsın mı?",
            )
            if answer:
                self._on_request_admin()
            return

        try:
            port = int(self.port_var.get().strip())
            if not (1 <= port <= 65535):
                raise ValueError
        except ValueError:
            messagebox.showerror("Geçersiz Port", "Lütfen 1 ile 65535 arasında geçerli bir port girin.")
            return

        dns_server = self.dns_var.get().strip() or "1.1.1.1"
        dns_fallback = self.dns_fallback_var.get().strip()
        udp_enabled = bool(self.udp_var.get())
        verbose_log = bool(self.verbose_log_var.get())

        self._set_settings_enabled(False)
        self._worker = threading.Thread(
            target=self.controller.connect,
            args=(port, dns_server, dns_fallback, udp_enabled, verbose_log),
            daemon=True,
        )
        self._worker.start()

    def _start_disconnect(self) -> None:
        self.connect_btn.config(state=tk.DISABLED, text="Kesiliyor…")
        self._worker = threading.Thread(target=self.controller.disconnect, daemon=True)
        self._worker.start()

    def _on_flush_dns(self) -> None:
        flush_dns()
        self._append_log("Windows DNS önbelleği temizlendi (ipconfig /flushdns).")

    def _on_close(self) -> None:
        if self.controller.is_running or self._state in ("connected", "connecting"):
            self.status_label.config(text="● Kapatılıyor…", fg="#B06000")
            self.status_detail.config(text="Ağ ayarları eski haline döndürülüyor, lütfen bekleyin…")
            self.root.update_idletasks()
            self.controller.disconnect()
        self.root.destroy()

    def _set_settings_enabled(self, enabled: bool) -> None:
        state = tk.NORMAL if enabled else tk.DISABLED
        self.port_entry.config(state=state)
        self.dns_entry.config(state=state)
        self.dns_fallback_entry.config(state=state)
        self.udp_check.config(state=state)
        self.verbose_log_check.config(state=state)

    def _append_log(self, message: str) -> None:
        self._append_logs([message])

    def _append_logs(self, messages: list[str]) -> None:
        if not messages:
            return
        now = datetime.datetime.now().strftime("%H:%M:%S")
        chunk = "".join(f"[{now}] {m}\n" for m in messages)
        self.log_box.config(state=tk.NORMAL)
        self.log_box.insert(tk.END, chunk)
        self.log_box.see(tk.END)
        self.log_box.config(state=tk.DISABLED)

    def _clear_log(self) -> None:
        self.log_box.config(state=tk.NORMAL)
        self.log_box.delete("1.0", tk.END)
        self.log_box.config(state=tk.DISABLED)

    def _apply_state(self, state: str, error: Optional[str]) -> None:
        self._state = state
        if state == "disconnected":
            self.status_label.config(text="● Bağlı Değil", fg="#5F6368")
            self.status_detail.config(text="Bağlanmak için telefondaki USB Tether uygulamasında 'Başlat'a basın.")
            self.connect_btn.config(state=tk.NORMAL, text="Bağlan", bg="#1E8E3E", activebackground="#177333")
            self._set_settings_enabled(True)
        elif state == "connecting":
            self.status_label.config(text="● Bağlanıyor…", fg="#B06000")
            self.status_detail.config(text="adb forward ve sing-box TUN hazırlanıyor…")
            self.connect_btn.config(state=tk.DISABLED, text="Bağlanıyor…", bg="#B06000")
            self._set_settings_enabled(False)
        elif state == "connected":
            self.status_label.config(text="● Bağlı (USB Üzerinden Aktif)", fg="#1E8E3E")
            self.status_detail.config(
                text="Bilgisayarın TCP/UDP trafiği ve DNS sorguları telefonun internetinden geçiyor."
            )
            self.connect_btn.config(state=tk.NORMAL, text="Kes", bg="#D93025", activebackground="#B3261E")
            self._set_settings_enabled(False)
        elif state == "disconnecting":
            self.status_label.config(text="● Kesiliyor…", fg="#B06000")
            self.status_detail.config(text="TUN kapatılıyor ve ağ ayarları eski haline döndürülüyor…")
            self.connect_btn.config(state=tk.DISABLED, text="Kesiliyor…", bg="#B06000")
        elif state == "error":
            self.status_label.config(text="● Hata", fg="#D93025")
            self.status_detail.config(text=error or "Bilinmeyen bir hata oluştu.")
            self.connect_btn.config(state=tk.NORMAL, text="Bağlan", bg="#1E8E3E", activebackground="#177333")
            self._set_settings_enabled(True)

    def _poll_ui_queue(self) -> None:
        pending_logs: list[str] = []
        last_state: Optional[tuple[str, Optional[str]]] = None
        try:
            while True:
                kind, payload = self._ui_queue.get_nowait()
                if kind == "log":
                    pending_logs.append(str(payload))
                elif kind == "state":
                    st, err = payload  # type: ignore[misc]
                    last_state = (str(st), err)
        except queue.Empty:
            pass
        if pending_logs:
            self._append_logs(pending_logs)
        if last_state is not None:
            self._apply_state(last_state[0], last_state[1])
        self.root.after(100, self._poll_ui_queue)


def main() -> None:
    root = tk.Tk()
    UsbTetherApp(root)
    root.mainloop()


if __name__ == "__main__":
    main()
