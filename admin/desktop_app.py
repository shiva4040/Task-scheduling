"""Task Scheduling v2.1 — Native Windows Desktop Admin Monitor GUI.

Full native Windows desktop application built with Tkinter + Pillow:
  - Sidebar navigation: Live Monitor | Step Trace | Device & Model | Settings
  - Live Phone Screenshot Canvas with (x, y) tap circles & swipe arrows
  - Real-time step-by-step AI reasoning, latency, and coordinate table
  - Model mode switcher & pairing token configuration
"""

import base64
import io
import json
import threading
import tkinter as tk
from tkinter import ttk, messagebox
import urllib.request
from pathlib import Path
from PIL import Image, ImageTk


class AdminDesktopApp:
    def __init__(self, root: tk.Tk):
        self.root = root
        self.root.title("Task Scheduling v2.1 — Admin Control Center")
        self.root.geometry("1220x780")
        self.root.minsize(980, 640)
        self.root.configure(bg="#0f1117")

        self.server_url = tk.StringVar(value="http://127.0.0.1:8000")
        self.api_token = tk.StringVar(value=self._load_local_token())
        self.status_text = tk.StringVar(value="Connecting to server...")
        self.model_mode_var = tk.StringVar(value="local_hybrid")
        self.device_summary_var = tk.StringVar(value="No device registered yet.")

        self._photo_ref = None
        self._latest_state = {}
        self._active_tab = "monitor"

        self._setup_styles()
        self._build_menu()
        self._build_layout()
        self._poll_loop()

    def _load_local_token(self) -> str:
        candidates = [
            Path(__file__).resolve().parent.parent / "server" / ".server_token",
            Path.cwd() / "server" / ".server_token",
        ]
        for p in candidates:
            if p.exists():
                return p.read_text(encoding="utf-8").strip()
        return ""

    def _setup_styles(self):
        style = ttk.Style()
        style.theme_use("clam")
        style.configure("TFrame", background="#0f1117")
        style.configure("Sidebar.TFrame", background="#151822")
        style.configure("Card.TFrame", background="#171b26")
        style.configure("TLabel", background="#0f1117", foreground="#e5e7eb", font=("Segoe UI", 10))
        style.configure("Card.TLabel", background="#171b26", foreground="#e5e7eb", font=("Segoe UI", 10))
        style.configure("Title.TLabel", background="#0f1117", foreground="#ffffff", font=("Segoe UI", 14, "bold"))
        style.configure("Sub.TLabel", background="#171b26", foreground="#9ca3af", font=("Segoe UI", 9))
        style.configure("Nav.TButton", background="#151822", foreground="#d1d5db", padding=(14, 10), anchor="w", font=("Segoe UI", 10, "bold"))
        style.map("Nav.TButton", background=[("active", "#232838")])
        style.configure("Accent.TButton", background="#2563eb", foreground="#ffffff", padding=(12, 7), font=("Segoe UI", 9, "bold"))
        style.configure("Treeview", background="#12151e", foreground="#e5e7eb", fieldbackground="#12151e", rowheight=28, font=("Segoe UI", 9))
        style.configure("Treeview.Heading", background="#1e2330", foreground="#9ca3af", font=("Segoe UI", 9, "bold"))

    def _build_menu(self):
        menubar = tk.Menu(self.root)
        file_menu = tk.Menu(menubar, tearoff=0)
        file_menu.add_command(label="Refresh Now", command=self._fetch_once)
        file_menu.add_separator()
        file_menu.add_command(label="Exit", command=self.root.quit)
        menubar.add_cascade(label="File", menu=file_menu)

        view_menu = tk.Menu(menubar, tearoff=0)
        view_menu.add_command(label="Live Monitor", command=lambda: self._switch_tab("monitor"))
        view_menu.add_command(label="Step Trace", command=lambda: self._switch_tab("trace"))
        view_menu.add_command(label="Device & Model", command=lambda: self._switch_tab("device"))
        view_menu.add_command(label="Settings", command=lambda: self._switch_tab("settings"))
        menubar.add_cascade(label="View", menu=view_menu)
        self.root.config(menu=menubar)

    def _build_layout(self):
        # Top Status Bar
        topbar = ttk.Frame(self.root, padding=(16, 10))
        topbar.pack(fill="x")
        ttk.Label(topbar, text="Task Scheduling v2.1 — Admin Control Center", style="Title.TLabel").pack(side="left")
        ttk.Label(topbar, textvariable=self.status_text, foreground="#10b981", font=("Segoe UI", 10, "bold")).pack(side="right")

        main = ttk.Frame(self.root)
        main.pack(fill="both", expand=True)

        # Left Sidebar
        sidebar = ttk.Frame(main, style="Sidebar.TFrame", width=210, padding=10)
        sidebar.pack(side="left", fill="y")
        sidebar.pack_propagate(False)

        ttk.Button(sidebar, text="  Live Monitor", style="Nav.TButton", command=lambda: self._switch_tab("monitor")).pack(fill="x", pady=4)
        ttk.Button(sidebar, text="  Step-by-Step Trace", style="Nav.TButton", command=lambda: self._switch_tab("trace")).pack(fill="x", pady=4)
        ttk.Button(sidebar, text="  Device & AI Model", style="Nav.TButton", command=lambda: self._switch_tab("device")).pack(fill="x", pady=4)
        ttk.Button(sidebar, text="  Server Settings", style="Nav.TButton", command=lambda: self._switch_tab("settings")).pack(fill="x", pady=4)

        # Content Area
        self.content = ttk.Frame(main, padding=16)
        self.content.pack(side="right", fill="both", expand=True)

        self.tabs = {
            "monitor": self._build_monitor_tab(),
            "trace": self._build_trace_tab(),
            "device": self._build_device_tab(),
            "settings": self._build_settings_tab(),
        }
        self._switch_tab("monitor")

    def _build_monitor_tab(self) -> ttk.Frame:
        frame = ttk.Frame(self.content)

        # Left: Screenshot Canvas
        left = ttk.Frame(frame, style="Card.TFrame", padding=12, width=370)
        left.pack(side="left", fill="y", padx=(0, 14))
        left.pack_propagate(False)
        ttk.Label(left, text="LIVE PHONE SCREEN & COORDINATES", style="Sub.TLabel").pack(anchor="w", pady=(0, 8))
        self.canvas = tk.Canvas(left, width=340, height=600, bg="#080a0f", highlightthickness=1, highlightbackground="#252a38")
        self.canvas.pack(fill="both", expand=True)
        ttk.Label(left, textvariable=self.device_summary_var, style="Sub.TLabel", wraplength=330).pack(anchor="w", pady=(8, 0))

        # Right: Live Event Feed
        right = ttk.Frame(frame, style="Card.TFrame", padding=12)
        right.pack(side="right", fill="both", expand=True)
        ttk.Label(right, text="REAL-TIME AI DECISION FEED", style="Sub.TLabel").pack(anchor="w", pady=(0, 8))

        cols = ("time", "action", "coords", "model", "reason")
        self.monitor_tree = ttk.Treeview(right, columns=cols, show="headings")
        for col, title, w in [
            ("time", "Time", 75),
            ("action", "Step / Action", 180),
            ("coords", "Coordinates", 130),
            ("model", "Model & ms", 150),
            ("reason", "AI Reasoning", 280),
        ]:
            self.monitor_tree.heading(col, text=title)
            self.monitor_tree.column(col, width=w, anchor="w")
        self.monitor_tree.pack(fill="both", expand=True)
        return frame

    def _build_trace_tab(self) -> ttk.Frame:
        frame = ttk.Frame(self.content, style="Card.TFrame", padding=14)
        ttk.Label(frame, text="DETAILED EXECUTION TRACE LOG", style="Sub.TLabel").pack(anchor="w", pady=(0, 10))
        self.trace_text = tk.Text(frame, bg="#0b0d13", fg="#d1d5db", font=("Consolas", 10), relief="flat", padx=12, pady=12)
        self.trace_text.pack(fill="both", expand=True)
        return frame

    def _build_device_tab(self) -> ttk.Frame:
        frame = ttk.Frame(self.content, style="Card.TFrame", padding=18)
        ttk.Label(frame, text="CONNECTED DEVICE & AI MODEL CONTROL", style="Sub.TLabel").pack(anchor="w", pady=(0, 12))
        ttk.Label(frame, textvariable=self.device_summary_var, style="Card.TLabel", font=("Segoe UI", 11)).pack(anchor="w", pady=(0, 16))

        row = ttk.Frame(frame, style="Card.TFrame")
        row.pack(fill="x", pady=8)
        ttk.Label(row, text="Active AI Mode:", style="Card.TLabel").pack(side="left", padx=(0, 10))
        mode_combo = ttk.Combobox(
            row,
            textvariable=self.model_mode_var,
            values=["local_hybrid", "local_vlm", "online_gemini", "online_openai"],
            state="readonly",
            width=22,
        )
        mode_combo.pack(side="left", padx=(0, 10))
        ttk.Button(row, text="Apply Mode", style="Accent.TButton", command=self._apply_model_mode).pack(side="left")
        return frame

    def _build_settings_tab(self) -> ttk.Frame:
        frame = ttk.Frame(self.content, style="Card.TFrame", padding=18)
        ttk.Label(frame, text="SERVER CONNECTION SETTINGS", style="Sub.TLabel").pack(anchor="w", pady=(0, 14))

        ttk.Label(frame, text="Laptop Server URL:", style="Card.TLabel").pack(anchor="w")
        ttk.Entry(frame, textvariable=self.server_url, width=48).pack(anchor="w", pady=(4, 12))

        ttk.Label(frame, text="Pairing Token (X-TS-Token):", style="Card.TLabel").pack(anchor="w")
        ttk.Entry(frame, textvariable=self.api_token, width=48).pack(anchor="w", pady=(4, 14))

        ttk.Button(frame, text="Test Connection", style="Accent.TButton", command=self._fetch_once).pack(anchor="w")
        return frame

    def _switch_tab(self, name: str):
        self._active_tab = name
        for k, f in self.tabs.items():
            f.pack_forget()
        self.tabs[name].pack(fill="both", expand=True)

    def _apply_model_mode(self):
        def worker():
            try:
                url = f"{self.server_url.get().rstrip('/')}/v2/config/mode"
                data = f"mode={self.model_mode_var.get()}".encode("utf-8")
                req = urllib.request.Request(url, data=data, method="POST")
                req.add_header("X-TS-Token", self.api_token.get().strip())
                with urllib.request.urlopen(req, timeout=4) as resp:
                    if resp.status == 200:
                        self.root.after(0, lambda: messagebox.showinfo("Success", f"Model mode switched to {self.model_mode_var.get()}"))
            except Exception as e:
                self.root.after(0, lambda: messagebox.showerror("Error", str(e)))
        threading.Thread(target=worker, daemon=True).start()

    def _fetch_once(self):
        def worker():
            try:
                url = f"{self.server_url.get().rstrip('/')}/v2/admin/state"
                with urllib.request.urlopen(url, timeout=2.5) as resp:
                    data = json.loads(resp.read().decode("utf-8"))
                self.root.after(0, lambda: self._render_state(data))
            except Exception:
                self.root.after(0, lambda: self.status_text.set("Server Disconnected (start python main.py)"))
        threading.Thread(target=worker, daemon=True).start()

    def _render_state(self, data: dict):
        self._latest_state = data
        mode = data.get("model_mode", "local_hybrid")
        self.status_text.set(f"LIVE • {mode}")

        dev = data.get("device_profile")
        if dev:
            self.device_summary_var.set(
                f"{dev.get('manufacturer')} {dev.get('model')} ({dev.get('ui_skin')}) | "
                f"Android {dev.get('android_version')} | {dev.get('screen_width')}x{dev.get('screen_height')} | "
                f"UI Nodes: {data.get('latest_ui_nodes_count', 0)}"
            )
        else:
            self.device_summary_var.set("Server online — waiting for phone to connect.")

        events = data.get("events", [])
        self._render_screenshot(data.get("latest_screenshot_base64"), events[0] if events else None, dev)

        for row in self.monitor_tree.get_children():
            self.monitor_tree.delete(row)
        for ev in events:
            coords = f"({ev.get('x', 0)},{ev.get('y', 0)})"
            if ev.get("end_x") is not None and ev.get("end_y") is not None:
                coords += f" -> ({ev.get('end_x')},{ev.get('end_y')})"
            self.monitor_tree.insert(
                "",
                "end",
                values=(
                    ev.get("timestamp", ""),
                    f"{ev.get('action_type') or ev.get('event_type')}: {ev.get('label') or ev.get('goal')}",
                    coords,
                    f"{ev.get('engine_used') or '-'} ({ev.get('latency_ms', 0)}ms)",
                    ev.get("explanation", ""),
                ),
            )

        self.trace_text.delete("1.0", "end")
        self.trace_text.insert("1.0", json.dumps(events, indent=2))

    def _render_screenshot(self, b64: str, latest_ev: dict, dev: dict):
        self.canvas.delete("all")
        if not b64:
            self.canvas.create_text(170, 290, text="No screenshot captured yet", fill="#6b7280", font=("Segoe UI", 10))
            return
        try:
            raw = base64.b64decode(b64)
            img = Image.open(io.BytesIO(raw))
            cw = max(self.canvas.winfo_width(), 320)
            ch = max(self.canvas.winfo_height(), 560)
            ratio = min(cw / img.width, ch / img.height)
            nw, nh = max(1, int(img.width * ratio)), max(1, int(img.height * ratio))
            resized = img.resize((nw, nh), Image.Resampling.LANCZOS)
            self._photo_ref = ImageTk.PhotoImage(resized)
            self.canvas.create_image(cw // 2, ch // 2, image=self._photo_ref)

            if latest_ev and latest_ev.get("event_type") == "plan_step" and dev:
                ox = (cw - nw) // 2
                oy = (ch - nh) // 2
                sx = nw / max(dev.get("screen_width", nw), 1)
                sy = nh / max(dev.get("screen_height", nh), 1)
                x = ox + latest_ev.get("x", 0) * sx
                y = oy + latest_ev.get("y", 0) * sy
                self.canvas.create_oval(x - 14, y - 14, x + 14, y + 14, outline="#10b981", width=3)
                if latest_ev.get("end_x") is not None and latest_ev.get("end_y") is not None:
                    ex = ox + latest_ev.get("end_x") * sx
                    ey = oy + latest_ev.get("end_y") * sy
                    self.canvas.create_line(x, y, ex, ey, fill="#3b82f6", width=3, arrow="last")
        except Exception:
            pass

    def _poll_loop(self):
        self._fetch_once()
        self.root.after(1500, self._poll_loop)


def main():
    root = tk.Tk()
    AdminDesktopApp(root)
    root.mainloop()


if __name__ == "__main__":
    main()
