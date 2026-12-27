import ctypes
from ctypes import wintypes
import io
import json
import os
import subprocess
import sys
import tempfile
import textwrap
import threading
import tkinter as tk
from tkinter import filedialog, messagebox, ttk
import urllib.parse
import urllib.request

from PIL import Image, ImageDraw, ImageEnhance, ImageFilter, ImageFont, ImageGrab, ImageOps, ImageStat, ImageTk

# Make coordinates DPI-aware on Windows
try:
    ctypes.windll.shcore.SetProcessDpiAwareness(2)
except Exception:
    try:
        ctypes.windll.user32.SetProcessDPIAware()
    except Exception:
        pass


def resource_path(rel_path: str) -> str:
    """Resolve path both when running from source and from PyInstaller bundle."""
    base = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
    return os.path.join(base, rel_path)


OCR_SCRIPT = resource_path("ocr.ps1")
OCR_SERVER_SCRIPT = resource_path("ocr_server.ps1")

SOURCE_LANGS = {
    "Tự động": ("auto", "auto"),
    "Tiếng Anh": ("en", "en"),
    "Tiếng Nhật": ("ja", "ja"),
    "Tiếng Trung": ("zh-CN", "zh-Hans"),
    "Tiếng Hàn": ("ko", "ko"),
}

TARGET_LANGS = {
    "Tiếng Việt": "vi",
    "Tiếng Anh": "en",
}

# Modern dark palette
BG = "#0f172a"          # slate-900
SURFACE = "#1e293b"     # slate-800
SURFACE_ALT = "#0b1220" # deeper canvas/input bg
BORDER = "#334155"      # slate-700
TEXT = "#f1f5f9"        # slate-100
MUTED = "#94a3b8"       # slate-400
ACCENT = "#38bdf8"      # sky-400
ACCENT_HOVER = "#0ea5e9"
ACCENT_TEXT = "#082f49"
BTN_BG = "#334155"
BTN_HOVER = "#475569"
SUCCESS = "#34d399"     # emerald-400
DANGER = "#fb7185"      # rose-400

# Win32 constants for global hotkey (Alt + T)
MOD_ALT = 0x0001
MOD_NOREPEAT = 0x4000
VK_T = 0x54
WM_HOTKEY = 0x0312
HOTKEY_ID = 1

# Win32 clipboard constant
CF_DIB = 8
GMEM_MOVEABLE = 0x0002


def copy_image_to_clipboard(img: Image.Image) -> None:
    """Copy a PIL Image to the Windows clipboard as CF_DIB (no extra packages)."""
    output = io.BytesIO()
    img.convert("RGB").save(output, "BMP")
    dib_data = output.getvalue()[14:]  # Strip 14-byte BMP header
    output.close()

    kernel32 = ctypes.windll.kernel32
    user32 = ctypes.windll.user32

    kernel32.GlobalAlloc.argtypes = [wintypes.UINT, ctypes.c_size_t]
    kernel32.GlobalAlloc.restype = wintypes.HGLOBAL
    kernel32.GlobalLock.argtypes = [wintypes.HGLOBAL]
    kernel32.GlobalLock.restype = ctypes.c_void_p
    kernel32.GlobalUnlock.argtypes = [wintypes.HGLOBAL]
    user32.OpenClipboard.argtypes = [wintypes.HWND]
    user32.SetClipboardData.argtypes = [wintypes.UINT, wintypes.HANDLE]
    user32.SetClipboardData.restype = wintypes.HANDLE

    if not user32.OpenClipboard(None):
        raise RuntimeError("Không thể mở clipboard.")
    try:
        user32.EmptyClipboard()
        h_mem = kernel32.GlobalAlloc(GMEM_MOVEABLE, len(dib_data))
        if not h_mem:
            raise RuntimeError("Không đủ bộ nhớ để copy ảnh.")
        ptr = kernel32.GlobalLock(h_mem)
        if not ptr:
            raise RuntimeError("Không thể khóa bộ nhớ clipboard.")
        ctypes.memmove(ptr, dib_data, len(dib_data))
        kernel32.GlobalUnlock(h_mem)
        user32.SetClipboardData(CF_DIB, h_mem)
    finally:
        user32.CloseClipboard()


def load_font(size: int) -> ImageFont.FreeTypeFont:
    candidates = [
        r"C:\Windows\Fonts\segoeui.ttf",
        r"C:\Windows\Fonts\arial.ttf",
        r"C:\Windows\Fonts\tahoma.ttf",
    ]
    for path in candidates:
        if os.path.exists(path):
            try:
                return ImageFont.truetype(path, max(10, size))
            except Exception:
                pass
    return ImageFont.load_default()


def preprocess_for_ocr(img: Image.Image):
    """Return (processed_image, scale, pad) so OCR boxes map back to original image."""
    gray = img.convert("L")
    w, h = gray.size
    scale = 1
    if w < 1000 or h < 400:
        scale = 3 if (w < 400 or h < 120) else 2
        gray = gray.resize((w * scale, h * scale), Image.Resampling.LANCZOS)

    mean_brightness = ImageStat.Stat(gray).mean[0]
    if mean_brightness < 128:
        gray = ImageOps.invert(gray)

    gray = ImageOps.autocontrast(gray, cutoff=1)
    gray = ImageEnhance.Contrast(gray).enhance(1.35)
    gray = gray.filter(ImageFilter.UnsharpMask(radius=1.2, percent=120, threshold=3))

    pad = 24
    gray = ImageOps.expand(gray, border=pad, fill=255)
    return gray, scale, pad


class OcrWorker:
    """Persistent PowerShell OCR worker to avoid cold-start overhead on every capture."""

    def __init__(self):
        self._lock = threading.Lock()
        self._proc: subprocess.Popen | None = None

    def start(self):
        with self._lock:
            if self._proc is not None and self._proc.poll() is None:
                return
            cmd = [
                "powershell",
                "-NoProfile",
                "-ExecutionPolicy", "Bypass",
                "-File", OCR_SERVER_SCRIPT,
            ]
            creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            self._proc = subprocess.Popen(
                cmd,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                encoding="utf-8",
                errors="replace",
                bufsize=1,
                creationflags=creationflags,
            )
            ready = self._proc.stdout.readline().strip()
            if ready != "READY":
                self.stop_unlocked()
                raise RuntimeError("Không khởi động được OCR worker.")

    def recognize(self, image_path: str, ocr_lang: str) -> dict:
        with self._lock:
            if self._proc is None or self._proc.poll() is not None:
                self._lock.release()
                try:
                    self.start()
                finally:
                    self._lock.acquire()
            assert self._proc is not None and self._proc.stdin is not None and self._proc.stdout is not None
            self._proc.stdin.write(f"{image_path}|{ocr_lang}\n")
            self._proc.stdin.flush()
            raw = self._proc.stdout.readline().strip()
            if not raw:
                raise RuntimeError("OCR worker không trả về dữ liệu.")
            data = json.loads(raw)
            if data.get("error"):
                raise RuntimeError(data["error"])
            return data

    def stop_unlocked(self):
        if self._proc is not None:
            try:
                if self._proc.stdin:
                    self._proc.stdin.write("EXIT\n")
                    self._proc.stdin.flush()
            except Exception:
                pass
            try:
                self._proc.terminate()
            except Exception:
                pass
            self._proc = None

    def stop(self):
        proc = self._proc
        self._proc = None
        if proc is not None:
            try:
                proc.kill()
            except Exception:
                pass


_ocr_worker = OcrWorker()


def run_ocr(image_path: str, ocr_lang: str) -> dict:
    try:
        return _ocr_worker.recognize(image_path, ocr_lang)
    except Exception:
        cmd = [
            "powershell",
            "-NoProfile",
            "-ExecutionPolicy", "Bypass",
            "-File", OCR_SCRIPT,
            "-ImagePath", image_path,
            "-Lang", ocr_lang,
        ]
        creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        result = subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            creationflags=creationflags,
            timeout=30,
        )
        if result.returncode != 0:
            raise RuntimeError(result.stderr.strip() or "Lỗi khi chạy OCR.")
        raw = result.stdout.strip()
        if not raw:
            return {"text": "", "lines": []}
        return json.loads(raw)


def translate_text(text: str, src: str, dest: str) -> str:
    if not text.strip():
        return ""
    params = urllib.parse.urlencode({
        "client": "gtx",
        "sl": src,
        "tl": dest,
        "dt": "t",
        "q": text,
    })
    url = f"https://translate.googleapis.com/translate_a/single?{params}"
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    with urllib.request.urlopen(req, timeout=15) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    return "".join(part[0] for part in data[0] if part and part[0])


def sample_bg_color(img: Image.Image, box: tuple[int, int, int, int]) -> tuple[int, int, int]:
    """Estimate background color from the thin border just outside the text box."""
    w, h = img.size
    x1, y1, x2, y2 = box
    rgb = img.convert("RGB")
    samples = []

    def add(px, py):
        if 0 <= px < w and 0 <= py < h:
            samples.append(rgb.getpixel((px, py)))

    step_x = max(1, (x2 - x1) // 12)
    step_y = max(1, (y2 - y1) // 6)
    for x in range(x1, x2 + 1, step_x):
        add(x, max(0, y1 - 2))
        add(x, min(h - 1, y2 + 2))
    for y in range(y1, y2 + 1, step_y):
        add(max(0, x1 - 2), y)
        add(min(w - 1, x2 + 2), y)

    if not samples:
        return (255, 255, 255)
    rs = sorted(c[0] for c in samples)
    gs = sorted(c[1] for c in samples)
    bs = sorted(c[2] for c in samples)
    mid = len(samples) // 2
    return (rs[mid], gs[mid], bs[mid])


def render_translated_image(orig: Image.Image, lines: list[dict], translations: list[str],
                            scale: int, pad: int) -> Image.Image:
    """Paint translated text directly over the original text regions (Google Lens style)."""
    out = orig.convert("RGB").copy()
    draw = ImageDraw.Draw(out)
    img_w, img_h = out.size

    for line, tr_text in zip(lines, translations):
        tr_text = (tr_text or "").strip()
        if not tr_text:
            continue

        x1 = int(round((line["x"] - pad) / scale))
        y1 = int(round((line["y"] - pad) / scale))
        x2 = int(round((line["x"] + line["w"] - pad) / scale))
        y2 = int(round((line["y"] + line["h"] - pad) / scale))

        mx, my = 3, 2
        x1 = max(0, x1 - mx)
        y1 = max(0, y1 - my)
        x2 = min(img_w, x2 + mx)
        y2 = min(img_h, y2 + my)
        bw, bh = x2 - x1, y2 - y1
        if bw < 6 or bh < 6:
            continue

        bg_rgb = sample_bg_color(orig, (x1, y1, x2, y2))
        lum = 0.299 * bg_rgb[0] + 0.587 * bg_rgb[1] + 0.114 * bg_rgb[2]
        fg_rgb = (15, 23, 42) if lum > 140 else (248, 250, 252)

        radius = max(2, min(6, bh // 4))
        draw.rounded_rectangle([x1, y1, x2, y2], radius=radius, fill=bg_rgb)

        font_size = max(10, int(bh * 0.78))
        chosen_font = load_font(font_size)
        chosen_lines = [tr_text]

        for size in range(font_size, 9, -1):
            font = load_font(size)
            bbox = draw.textbbox((0, 0), tr_text, font=font)
            tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
            if tw <= bw - 4 and th <= bh:
                chosen_font = font
                chosen_lines = [tr_text]
                break
            avg_char = max(4, tw / max(1, len(tr_text)))
            wrap_width = max(6, int((bw - 4) / avg_char))
            wrapped = textwrap.wrap(tr_text, width=wrap_width)
            if wrapped:
                line_h = int(size * 1.15)
                if len(wrapped) * line_h <= bh + 6:
                    chosen_font = font
                    chosen_lines = wrapped
                    break

        total_h = len(chosen_lines) * int(chosen_font.size * 1.12)
        cur_y = y1 + max(0, (bh - total_h) // 2)
        for wl in chosen_lines:
            draw.text((x1 + 2, cur_y), wl, fill=fg_rgb, font=chosen_font)
            cur_y += int(chosen_font.size * 1.12)

    return out


def make_button(parent, text, command, bg=BTN_BG, hover_bg=BTN_HOVER, fg=TEXT,
                font=("Segoe UI", 9, "bold"), padx=12, pady=6):
    btn = tk.Button(
        parent,
        text=text,
        command=command,
        bg=bg,
        fg=fg,
        activebackground=hover_bg,
        activeforeground=fg,
        relief=tk.FLAT,
        bd=0,
        cursor="hand2",
        font=font,
        padx=padx,
        pady=pady,
    )
    btn.bind("<Enter>", lambda _e: btn.config(bg=hover_bg) if str(btn["state"]) == "normal" else None)
    btn.bind("<Leave>", lambda _e: btn.config(bg=bg) if str(btn["state"]) == "normal" else None)
    return btn


class ScreenTranslatorApp:
    def __init__(self, root: tk.Tk):
        self.root = root
        self.root.title("Dịch Màn Hình (Lens Style)")
        self.root.geometry("760x600")
        self.root.minsize(560, 440)
        self.root.configure(bg=BG)

        self.always_on_top = tk.BooleanVar(value=True)
        self.overlay_mode = tk.BooleanVar(value=True)
        self.root.attributes("-topmost", True)

        self.orig_img: Image.Image | None = None
        self.translated_img: Image.Image | None = None
        self.last_bbox: tuple[int, int, int, int] | None = None
        self.showing_translated = True
        self.tk_img_ref = None
        self.last_translated_text = ""
        self._result_overlay: tk.Toplevel | None = None
        self._hotkey_stop = threading.Event()

        self._setup_ttk_style()
        self._build_ui()

        # In-app shortcuts
        self.root.bind("<Control-v>", lambda _e: self.paste_from_clipboard())
        self.root.bind("<Control-V>", lambda _e: self.paste_from_clipboard())
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)

        # Global hotkey (Alt + T) & pre-warm persistent OCR worker
        threading.Thread(target=self._hotkey_listener, daemon=True).start()
        threading.Thread(target=lambda: _ocr_worker.start(), daemon=True).start()

    def _hotkey_listener(self):
        user32 = ctypes.windll.user32
        ok = user32.RegisterHotKey(None, HOTKEY_ID, MOD_ALT | MOD_NOREPEAT, VK_T)
        if not ok:
            self.root.after(0, lambda: self._set_status("Không đăng ký được phím tắt Alt+T (có thể đang bị ứng dụng khác dùng).", MUTED))
            return
        msg = wintypes.MSG()
        try:
            while not self._hotkey_stop.is_set():
                # Non-blocking PeekMessage so we can exit cleanly
                if user32.PeekMessageW(ctypes.byref(msg), None, 0, 0, 1):
                    if msg.message == WM_HOTKEY and msg.wParam == HOTKEY_ID:
                        self.root.after(0, self.start_selection)
                else:
                    self._hotkey_stop.wait(0.05)
        finally:
            user32.UnregisterHotKey(None, HOTKEY_ID)

    def _on_close(self):
        self._hotkey_stop.set()
        self._dismiss_result_overlay()
        _ocr_worker.stop()
        try:
            self.root.quit()
            self.root.destroy()
        except Exception:
            pass
        os._exit(0)

    def _setup_ttk_style(self):
        style = ttk.Style()
        style.theme_use("clam")
        style.configure(
            "Dark.TCombobox",
            fieldbackground=SURFACE_ALT,
            background=SURFACE,
            foreground=TEXT,
            bordercolor=BORDER,
            lightcolor=BORDER,
            darkcolor=BORDER,
            arrowcolor=ACCENT,
            padding=4,
        )
        style.map(
            "Dark.TCombobox",
            fieldbackground=[("readonly", SURFACE_ALT)],
            foreground=[("readonly", TEXT)],
            selectbackground=[("readonly", SURFACE_ALT)],
            selectforeground=[("readonly", TEXT)],
        )

    def _build_ui(self):
        # Header
        header = tk.Frame(self.root, bg=BG, padx=16, pady=12)
        header.pack(fill=tk.X)

        title_wrap = tk.Frame(header, bg=BG)
        title_wrap.pack(side=tk.LEFT)
        tk.Label(
            title_wrap, text="Dịch Màn Hình", bg=BG, fg=TEXT,
            font=("Segoe UI Semibold", 13)
        ).pack(anchor=tk.W)
        tk.Label(
            title_wrap, text="Alt + T để khoanh vùng nhanh • Ctrl + V để dán ảnh",
            bg=BG, fg=MUTED, font=("Segoe UI", 8)
        ).pack(anchor=tk.W)

        toggles = tk.Frame(header, bg=BG)
        toggles.pack(side=tk.RIGHT)

        tk.Checkbutton(
            toggles,
            text="Overlay tại chỗ",
            variable=self.overlay_mode,
            bg=BG, fg=MUTED, activebackground=BG, activeforeground=TEXT,
            selectcolor=SURFACE, font=("Segoe UI", 9), bd=0, highlightthickness=0, cursor="hand2",
        ).pack(side=tk.LEFT, padx=(0, 12))

        tk.Checkbutton(
            toggles,
            text="Luôn nổi",
            variable=self.always_on_top,
            command=lambda: self.root.attributes("-topmost", self.always_on_top.get()),
            bg=BG, fg=MUTED, activebackground=BG, activeforeground=TEXT,
            selectcolor=SURFACE, font=("Segoe UI", 9), bd=0, highlightthickness=0, cursor="hand2",
        ).pack(side=tk.LEFT)

        # Controls card
        ctrl = tk.Frame(self.root, bg=SURFACE, padx=12, pady=10,
                        highlightbackground=BORDER, highlightthickness=1)
        ctrl.pack(fill=tk.X, padx=16, pady=(0, 12))

        tk.Label(ctrl, text="Từ", bg=SURFACE, fg=MUTED, font=("Segoe UI", 9)).pack(side=tk.LEFT)
        self.src_var = tk.StringVar(value="Tự động")
        ttk.Combobox(
            ctrl, textvariable=self.src_var, values=list(SOURCE_LANGS.keys()),
            state="readonly", width=11, style="Dark.TCombobox", font=("Segoe UI", 9)
        ).pack(side=tk.LEFT, padx=(6, 8))

        tk.Label(ctrl, text="→", bg=SURFACE, fg=ACCENT, font=("Segoe UI", 11, "bold")).pack(side=tk.LEFT)

        self.dest_var = tk.StringVar(value="Tiếng Việt")
        ttk.Combobox(
            ctrl, textvariable=self.dest_var, values=list(TARGET_LANGS.keys()),
            state="readonly", width=11, style="Dark.TCombobox", font=("Segoe UI", 9)
        ).pack(side=tk.LEFT, padx=(8, 12))

        self.capture_btn = make_button(
            ctrl,
            text="Chọn vùng (Alt+T)",
            command=self.start_selection,
            bg=ACCENT, hover_bg=ACCENT_HOVER, fg=ACCENT_TEXT,
            font=("Segoe UI", 9, "bold"), padx=14, pady=6,
        )
        self.capture_btn.pack(side=tk.RIGHT)

        make_button(
            ctrl, text="Dán ảnh", command=self.paste_from_clipboard,
            font=("Segoe UI", 9, "bold"), padx=10, pady=6,
        ).pack(side=tk.RIGHT, padx=(0, 6))

        make_button(
            ctrl, text="Mở ảnh", command=self.open_image_file,
            font=("Segoe UI", 9, "bold"), padx=10, pady=6,
        ).pack(side=tk.RIGHT, padx=(0, 6))

        # Image preview card
        img_card = tk.Frame(self.root, bg=SURFACE, padx=12, pady=10,
                            highlightbackground=BORDER, highlightthickness=1)
        img_card.pack(fill=tk.BOTH, expand=True, padx=16, pady=(0, 10))

        img_head = tk.Frame(img_card, bg=SURFACE)
        img_head.pack(fill=tk.X, pady=(0, 8))

        tk.Label(
            img_head, text="ẢNH ĐÃ DỊCH", bg=SURFACE, fg=ACCENT,
            font=("Segoe UI", 8, "bold")
        ).pack(side=tk.LEFT)

        make_button(
            img_head, text="Lưu ảnh", command=self.save_image,
            font=("Segoe UI", 8, "bold"), padx=10, pady=3
        ).pack(side=tk.RIGHT, padx=(6, 0))

        make_button(
            img_head, text="Copy ảnh", command=self.copy_image,
            font=("Segoe UI", 8, "bold"), padx=10, pady=3
        ).pack(side=tk.RIGHT, padx=(6, 0))

        make_button(
            img_head, text="Copy chữ", command=self.copy_translation,
            font=("Segoe UI", 8, "bold"), padx=10, pady=3
        ).pack(side=tk.RIGHT, padx=(6, 0))

        self.toggle_btn = make_button(
            img_head, text="Xem ảnh gốc", command=self.toggle_image,
            font=("Segoe UI", 8, "bold"), padx=10, pady=3
        )
        self.toggle_btn.pack(side=tk.RIGHT)

        self.canvas = tk.Canvas(
            img_card, bg=SURFACE_ALT, highlightthickness=0, bd=0
        )
        self.canvas.pack(fill=tk.BOTH, expand=True)
        self.canvas.bind("<Configure>", lambda _e: self._render_preview())

        self.placeholder_id = self.canvas.create_text(
            360, 200,
            text="Nhấn Alt + T (hoặc 'Chọn vùng') để khoanh vùng trên màn hình.\nBạn cũng có thể nhấn 'Mở ảnh' hoặc Ctrl + V để dịch ảnh có sẵn!",
            fill=MUTED,
            font=("Segoe UI", 10),
            justify=tk.CENTER,
        )

        # Status bar
        status_bar = tk.Frame(self.root, bg=SURFACE_ALT, padx=16, pady=6)
        status_bar.pack(fill=tk.X, side=tk.BOTTOM)

        self.status_dot = tk.Label(status_bar, text="●", bg=SURFACE_ALT, fg=SUCCESS, font=("Segoe UI", 9))
        self.status_dot.pack(side=tk.LEFT, padx=(0, 6))
        self.status_var = tk.StringVar(value="Sẵn sàng — nhấn Alt + T để dịch nhanh bất cứ lúc nào.")
        tk.Label(
            status_bar, textvariable=self.status_var, bg=SURFACE_ALT, fg=MUTED,
            font=("Segoe UI", 8), anchor=tk.W
        ).pack(side=tk.LEFT, fill=tk.X)

    def _set_status(self, message: str, color: str = SUCCESS):
        self.status_var.set(message)
        self.status_dot.config(fg=color)

    def _render_preview(self):
        cw = self.canvas.winfo_width()
        ch = self.canvas.winfo_height()
        if cw < 10 or ch < 10:
            return

        img = self.translated_img if self.showing_translated else self.orig_img
        if img is None:
            self.canvas.coords(self.placeholder_id, cw // 2, ch // 2)
            return

        self.canvas.delete("all")
        iw, ih = img.size
        ratio = min((cw - 16) / iw, (ch - 16) / ih, 2.0)
        nw, nh = max(1, int(iw * ratio)), max(1, int(ih * ratio))
        resized = img.resize((nw, nh), Image.Resampling.LANCZOS)
        self.tk_img_ref = ImageTk.PhotoImage(resized)
        self.canvas.create_image(cw // 2, ch // 2, image=self.tk_img_ref, anchor=tk.CENTER)

    def toggle_image(self):
        if self.orig_img is None or self.translated_img is None:
            return
        self.showing_translated = not self.showing_translated
        self.toggle_btn.config(text="Xem ảnh gốc" if self.showing_translated else "Xem bản dịch")
        self._render_preview()

    def copy_translation(self):
        if self.last_translated_text:
            self.root.clipboard_clear()
            self.root.clipboard_append(self.last_translated_text)
            self._set_status("Đã copy toàn bộ bản dịch vào clipboard.", SUCCESS)

    def copy_image(self):
        if self.translated_img is None:
            return
        try:
            copy_image_to_clipboard(self.translated_img)
            self._set_status("Đã copy ảnh đã dịch vào clipboard — có thể Ctrl+V thẳng vào Zalo/Discord!", SUCCESS)
        except Exception as exc:
            self._set_status(f"Lỗi copy ảnh: {exc}", DANGER)

    def save_image(self):
        if self.translated_img is None:
            return
        path = filedialog.asksaveasfilename(
            defaultextension=".png",
            filetypes=[("PNG image", "*.png"), ("JPEG image", "*.jpg")],
            title="Lưu ảnh đã dịch",
        )
        if path:
            self.translated_img.save(path)
            self._set_status(f"Đã lưu ảnh tại: {path}", SUCCESS)

    def open_image_file(self):
        path = filedialog.askopenfilename(
            title="Chọn ảnh cần dịch",
            filetypes=[("Ảnh", "*.png *.jpg *.jpeg *.webp *.bmp"), ("Tất cả", "*.*")],
        )
        if not path:
            return
        try:
            img = Image.open(path).convert("RGB")
        except Exception as exc:
            messagebox.showerror("Không mở được ảnh", str(exc))
            return
        self.last_bbox = None
        self._process_image(img)

    def paste_from_clipboard(self):
        try:
            data = ImageGrab.grabclipboard()
        except Exception as exc:
            self._set_status(f"Lỗi đọc clipboard: {exc}", DANGER)
            return
        img = None
        if isinstance(data, Image.Image):
            img = data.convert("RGB")
        elif isinstance(data, list) and data:
            try:
                img = Image.open(data[0]).convert("RGB")
            except Exception:
                pass
        if img is None:
            self._set_status("Clipboard không có ảnh để dán.", MUTED)
            return
        self.last_bbox = None
        self._process_image(img)

    def _dismiss_result_overlay(self):
        if self._result_overlay is not None:
            try:
                self._result_overlay.destroy()
            except Exception:
                pass
            self._result_overlay = None

    def _show_result_overlay(self, rendered: Image.Image, bbox: tuple[int, int, int, int]):
        self._dismiss_result_overlay()
        x1, y1, x2, y2 = bbox
        w, h = x2 - x1, y2 - y1

        win = tk.Toplevel(self.root)
        win.overrideredirect(True)
        win.attributes("-topmost", True)
        win.geometry(f"{w}x{h}+{x1}+{y1}")
        win.configure(bg=ACCENT)

        photo = ImageTk.PhotoImage(rendered.resize((w, h), Image.Resampling.LANCZOS))
        lbl = tk.Label(win, image=photo, bd=1, relief=tk.SOLID, bg=ACCENT, cursor="hand2")
        lbl.image = photo
        lbl.pack(fill=tk.BOTH, expand=True)

        # Click or Esc to close overlay
        lbl.bind("<Button-1>", lambda _e: self._dismiss_result_overlay())
        win.bind("<Escape>", lambda _e: self._dismiss_result_overlay())
        win.focus_force()
        self._result_overlay = win

    def start_selection(self):
        self._dismiss_result_overlay()
        if self.overlay_mode.get():
            self.root.iconify()
        else:
            self.root.withdraw()
        self.root.after(150, self._open_overlay)

    def _open_overlay(self):
        overlay = tk.Toplevel(self.root)
        overlay.attributes("-fullscreen", True)
        overlay.attributes("-alpha", 0.3)
        overlay.attributes("-topmost", True)
        overlay.configure(bg="black", cursor="cross")

        canvas = tk.Canvas(overlay, bg="black", highlightthickness=0)
        canvas.pack(fill=tk.BOTH, expand=True)

        state = {"x0": 0, "y0": 0, "rect": None}

        def on_press(event):
            state["x0"] = event.x_root
            state["y0"] = event.y_root
            if state["rect"]:
                canvas.delete(state["rect"])
            state["rect"] = canvas.create_rectangle(
                event.x, event.y, event.x, event.y, outline=ACCENT, width=2
            )

        def on_drag(event):
            if state["rect"]:
                sx = state["x0"] - overlay.winfo_rootx()
                sy = state["y0"] - overlay.winfo_rooty()
                canvas.coords(state["rect"], sx, sy, event.x, event.y)

        def on_release(event):
            x1 = min(state["x0"], event.x_root)
            y1 = min(state["y0"], event.y_root)
            x2 = max(state["x0"], event.x_root)
            y2 = max(state["y0"], event.y_root)
            overlay.destroy()
            if x2 - x1 < 10 or y2 - y1 < 10:
                self.root.deiconify()
                self._set_status("Vùng chọn quá nhỏ, đã hủy.", MUTED)
                return
            self.root.after(100, lambda: self._capture_and_translate((x1, y1, x2, y2)))

        def on_escape(_event):
            overlay.destroy()
            self.root.deiconify()
            self._set_status("Đã hủy chọn vùng.", MUTED)

        canvas.bind("<ButtonPress-1>", on_press)
        canvas.bind("<B1-Motion>", on_drag)
        canvas.bind("<ButtonRelease-1>", on_release)
        overlay.bind("<Escape>", on_escape)
        overlay.focus_force()

    def _capture_and_translate(self, bbox):
        try:
            img = ImageGrab.grab(bbox=bbox, all_screens=True)
        except Exception as e:
            self.root.deiconify()
            messagebox.showerror("Lỗi chụp màn hình", str(e))
            return
        self.last_bbox = bbox
        self._process_image(img)

    def _process_image(self, img: Image.Image):
        show_main = (not self.overlay_mode.get()) or (self.last_bbox is None)
        if show_main:
            self.root.deiconify()
        self.orig_img = img
        self.translated_img = None
        self.showing_translated = False
        if show_main:
            self._render_preview()
        self._set_status("Đang nhận diện từng dòng chữ (OCR)...", ACCENT)
        self.capture_btn.config(state=tk.DISABLED)

        src_code, ocr_lang = SOURCE_LANGS[self.src_var.get()]
        dest_code = TARGET_LANGS[self.dest_var.get()]

        def worker():
            tmp_path = None
            try:
                processed, scale, pad = preprocess_for_ocr(img)
                with tempfile.NamedTemporaryFile(suffix=".png", delete=False) as f:
                    tmp_path = f.name
                processed.save(tmp_path)

                ocr_data = run_ocr(tmp_path, ocr_lang)
                lines = ocr_data.get("lines") or []
                if isinstance(lines, dict):
                    lines = [lines]
                if not lines:
                    self.root.after(
                        0,
                        lambda: self._finish_empty("Không nhận diện được chữ trong vùng đã chọn."),
                    )
                    return

                joined = "\n".join(line["text"] for line in lines)
                self.root.after(0, lambda: self._set_status(f"Đang dịch {len(lines)} dòng chữ...", ACCENT))
                translated_joined = translate_text(joined, src_code, dest_code)
                translated_lines = translated_joined.split("\n")

                if len(translated_lines) != len(lines):
                    translated_lines = [translate_text(line["text"], src_code, dest_code) for line in lines]

                rendered = render_translated_image(img, lines, translated_lines, scale, pad)
                self.root.after(
                    0,
                    lambda: self._finish(
                        rendered,
                        "\n".join(translated_lines),
                        f"Đã dịch {len(lines)} dòng trực tiếp lên ảnh!",
                    ),
                )
            except Exception as exc:
                self.root.after(0, lambda: self._finish_error(str(exc)))
            finally:
                if tmp_path and os.path.exists(tmp_path):
                    try:
                        os.remove(tmp_path)
                    except OSError:
                        pass

        threading.Thread(target=worker, daemon=True).start()

    def _finish_empty(self, msg: str):
        self.translated_img = self.orig_img
        self.showing_translated = False
        self.last_translated_text = ""
        if self.overlay_mode.get() and self.last_bbox is not None:
            self.root.deiconify()
        self._render_preview()
        self._set_status(msg, MUTED)
        self.capture_btn.config(state=tk.NORMAL)

    def _finish(self, rendered_img: Image.Image, full_text: str, msg: str):
        self.translated_img = rendered_img
        self.last_translated_text = full_text
        self.showing_translated = True
        self.toggle_btn.config(text="Xem ảnh gốc")
        self._render_preview()
        self._set_status(msg, SUCCESS)
        self.capture_btn.config(state=tk.NORMAL)
        if self.overlay_mode.get() and self.last_bbox is not None:
            self._show_result_overlay(rendered_img, self.last_bbox)

    def _finish_error(self, err: str):
        if self.overlay_mode.get() and self.last_bbox is not None:
            self.root.deiconify()
        self._set_status(f"Lỗi: {err}", DANGER)
        self.capture_btn.config(state=tk.NORMAL)


if __name__ == "__main__":
    root = tk.Tk()
    app = ScreenTranslatorApp(root)
    root.mainloop()
