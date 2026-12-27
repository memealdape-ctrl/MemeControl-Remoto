#!/usr/bin/env python3
# MemeControl Remoto - servidor ligero para Ubuntu (solo biblioteca estándar).
# Ver/controlar la pantalla desde Android por WiFi local. Sin nube, sin cuentas.
import argparse, ctypes, hashlib, hmac, json, os, re, secrets, shutil, socket, subprocess
import sys, tempfile, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

VERSION = "1.5"
PIN_HASH = None  # (salt_hex, hash_hex) pbkdf2; el PIN nunca se guarda en claro
DRY_INPUT = False
DEMO = False
SCREEN_W, SCREEN_H = 1920, 1080
SESSION = "x11"          # x11 | wayland
DESKTOP = ""
CAPTURE = ""             # ffmpeg-x11 | grim | gnome-screenshot | spectacle | scrot | demo
CONTROL = ""             # xdotool | ydotool | none
FAILURES = {}            # ip -> [count, until]
LOCK = threading.Lock()
STREAMS = 0              # sesiones viendo la pantalla ahora
INHIBITOR = None         # proceso systemd-inhibit mientras hay sesion
TEXT_FOCUS = {"known": False, "value": False, "source": "", "at": 0.0}  # AT-SPI

# ---------- utilidades ----------
def run(cmd, timeout=5, inp=None):
    try:
        return subprocess.run(cmd, input=inp, capture_output=True, timeout=timeout)
    except Exception:
        return None

def which(x):
    return shutil.which(x) is not None

def local_ips():
    ips = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80)); ips.append(s.getsockname()[0]); s.close()
    except Exception:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip not in ips and not ip.startswith("127."):
                ips.append(ip)
    except Exception:
        pass
    return ips or ["127.0.0.1"]

def detect_screen():
    global SCREEN_W, SCREEN_H
    if SESSION == "x11" and which("xrandr"):
        r = run(["xrandr", "--current"])
        if r:
            m = re.search(r"current\s+(\d+)\s+x\s+(\d+)", r.stdout.decode(errors="ignore"))
            if m:
                SCREEN_W, SCREEN_H = int(m.group(1)), int(m.group(2)); return
    if which("wlr-randr"):
        r = run(["wlr-randr"])
        if r:
            m = re.search(r"(\d+)x(\d+)\s+px.*?current", r.stdout.decode(errors="ignore"), re.S)
            if m:
                SCREEN_W, SCREEN_H = int(m.group(1)), int(m.group(2)); return
    # DRM modes (Wayland/GNOME): primer modo del conector conectado
    try:
        base = "/sys/class/drm"
        for name in sorted(os.listdir(base)):
            status = os.path.join(base, name, "status")
            modes = os.path.join(base, name, "modes")
            if os.path.exists(status) and open(status).read().strip() == "connected" and os.path.exists(modes):
                first = open(modes).readline().strip()
                m = re.match(r"(\d+)x(\d+)", first)
                if m:
                    SCREEN_W, SCREEN_H = int(m.group(1)), int(m.group(2)); return
    except Exception:
        pass

def detect():
    global SESSION, DESKTOP, CAPTURE, CONTROL
    DESKTOP = os.environ.get("XDG_CURRENT_DESKTOP", "").lower()
    if os.environ.get("WAYLAND_DISPLAY") or os.environ.get("XDG_SESSION_TYPE") == "wayland":
        SESSION = "wayland"
    else:
        SESSION = "x11"
    if DEMO:
        CAPTURE, CONTROL = "demo", "none"; return
    if SESSION == "x11":
        CAPTURE = "ffmpeg-x11" if which("ffmpeg") else ("scrot" if which("scrot") else "")
        CONTROL = "xdotool" if which("xdotool") else "none"
    else:
        order = []
        if "gnome" in DESKTOP or "ubuntu" in DESKTOP:
            order = ["gnome-screenshot", "grim", "spectacle"]
        elif "kde" in DESKTOP or "plasma" in DESKTOP:
            order = ["spectacle", "grim", "gnome-screenshot"]
        else:
            order = ["grim", "gnome-screenshot", "spectacle"]
        CAPTURE = next((c for c in order if which(c)), "")
        CONTROL = "ydotool" if which("ydotool") else "none"
    detect_screen()

# ---------- despertar pantalla / mantener despierta ----------
def wake_screen(jiggle=True):
    """Enciende la pantalla si esta suspendida/apagada (DPMS) o con
    salvapantallas, para que se vea el bloqueo y se pueda teclear la
    contrasena de entrada desde el celular. NO desbloquea nada solo:
    la contrasena la escribe Jose desde la app."""
    if DEMO:
        print("[wake] despertar pantalla (demo)", flush=True); return
    if SESSION == "x11":
        if which("xset"):
            run(["xset", "dpms", "force", "on"], timeout=3)
            run(["xset", "s", "reset"], timeout=3)
        # Poke = simular actividad: despierta salvapantallas (MATE/GNOME/XScreenSaver)
        for cmd in (["mate-screensaver-command", "-p"],
                    ["gnome-screensaver-command", "-p"],
                    ["xscreensaver-command", "-deactivate"]):
            if which(cmd[0]):
                run(cmd, timeout=3)
        if jiggle and which("xdotool"):
            run(["xdotool", "mousemove_relative", "--", "1", "0"], timeout=3)
            run(["xdotool", "mousemove_relative", "--", "-1", "0"], timeout=3)
    else:
        # Wayland: movimiento minimo por uinput despierta la pantalla
        if jiggle and which("ydotool"):
            env = ydotool_env()
            for dx in ("1", "-1"):
                try:
                    subprocess.run(["ydotool", "mousemove", "-x", dx, "-y", "0"],
                                   capture_output=True, timeout=3, env=env)
                except Exception:
                    pass

def screen_locked():
    """True/False si la sesion esta bloqueada (para avisar en /info)."""
    for cmd in (["mate-screensaver-command", "-q"], ["gnome-screensaver-command", "-q"]):
        if which(cmd[0]):
            r = run(cmd, timeout=3)
            if r:
                out = r.stdout.decode(errors="ignore").lower()
                if "is active" in out or "está activo" in out or "esta activo" in out:
                    return True
                if "inactive" in out or "inactivo" in out:
                    return False
    sid = os.environ.get("XDG_SESSION_ID", "")
    if sid and which("loginctl"):
        r = run(["loginctl", "show-session", sid, "-p", "LockedHint", "--value"], timeout=3)
        if r:
            return r.stdout.decode(errors="ignore").strip() == "yes"
    return None

def keep_awake_start():
    """Mientras alguien ve la pantalla: inhibir suspension y re-despertar
    cada 20 s (por si el salvapantallas intenta entrar a media sesion)."""
    global STREAMS, INHIBITOR
    with LOCK:
        STREAMS += 1
        first = STREAMS == 1
    if not first:
        return
    wake_screen()
    if which("systemd-inhibit"):
        try:
            INHIBITOR = subprocess.Popen(
                ["systemd-inhibit", "--what=idle:sleep", "--who=MemeControl",
                 "--why=Sesion remota activa", "sleep", "infinity"],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        except Exception:
            INHIBITOR = None
    def loop():
        while True:
            time.sleep(20)
            with LOCK:
                if STREAMS <= 0:
                    return
            wake_screen(jiggle=False)
    threading.Thread(target=loop, daemon=True).start()

def keep_awake_stop():
    global STREAMS, INHIBITOR
    with LOCK:
        STREAMS = max(0, STREAMS - 1)
        last = STREAMS == 0
    if last and INHIBITOR:
        try: INHIBITOR.kill()
        except Exception: pass
        INHIBITOR = None

# ---------- captura ----------
def jpeg_quality_to_ffmpeg(q):   # q 20..90 -> q:v 31..2
    return max(2, min(31, int(33 - q * 0.34)))

class X11Stream:
    """ffmpeg x11grab continuo -> MJPEG por pipe. Muy bajo consumo."""
    def __init__(self, width, quality, fps):
        self.proc = None; self.buf = b""
        w = max(320, min(width, SCREEN_W))
        if w % 2: w -= 1
        cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error",
               "-f", "x11grab", "-framerate", str(fps),
               "-video_size", f"{SCREEN_W}x{SCREEN_H}",
               "-i", os.environ.get("DISPLAY", ":0"),
               "-vf", f"scale={w}:-2", "-q:v", str(jpeg_quality_to_ffmpeg(quality)),
               "-f", "mjpeg", "pipe:1"]
        self.proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    def frame(self):
        while True:
            start = self.buf.find(b"\xff\xd8")
            end = self.buf.find(b"\xff\xd9", start + 2) if start >= 0 else -1
            if start >= 0 and end > start:
                jpg = self.buf[start:end + 2]; self.buf = self.buf[end + 2:]; return jpg
            chunk = self.proc.stdout.read(65536)
            if not chunk:
                return None
            self.buf += chunk
            if len(self.buf) > 4_000_000:
                self.buf = self.buf[-1_000_000:]
    def close(self):
        try: self.proc.kill()
        except Exception: pass

class DemoStream:
    def __init__(self, width, quality, fps):
        w = max(320, min(width, 1280))
        cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-re",
               "-f", "lavfi", "-i", f"testsrc2=size={w}x{int(w*9/16)}:rate={fps}",
               "-q:v", str(jpeg_quality_to_ffmpeg(quality)), "-f", "mjpeg", "pipe:1"]
        self.proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        self.inner = X11Stream.__new__(X11Stream); self.inner.proc = self.proc; self.inner.buf = b""
    def frame(self): return self.inner.frame()
    def close(self):
        try: self.proc.kill()
        except Exception: pass

def scale_jpeg(data, width, quality):
    if not which("ffmpeg"):
        return data
    r = run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-i", "pipe:0",
             "-vf", f"scale='min({width},iw)':-2", "-q:v", str(jpeg_quality_to_ffmpeg(quality)),
             "-f", "mjpeg", "pipe:1"], timeout=8, inp=data)
    return r.stdout if r and r.stdout[:2] == b"\xff\xd8" else data

def capture_once(width, quality):
    """Captura de un fotograma (Wayland / respaldo). Devuelve JPEG o None."""
    if CAPTURE == "grim":
        scale = max(0.2, min(1.0, width / max(1, SCREEN_W)))
        r = run(["grim", "-t", "jpeg", "-q", str(quality), "-s", f"{scale:.3f}", "-"], timeout=8)
        return r.stdout if r and r.stdout[:2] == b"\xff\xd8" else None
    if CAPTURE in ("gnome-screenshot", "spectacle", "scrot"):
        fd, path = tempfile.mkstemp(suffix=".jpg"); os.close(fd)
        try:
            if CAPTURE == "gnome-screenshot":
                cmd = ["gnome-screenshot", "-f", path]
            elif CAPTURE == "spectacle":
                cmd = ["spectacle", "-b", "-n", "-o", path]
            else:
                cmd = ["scrot", "-q", str(quality), "-o", path]
            r = run(cmd, timeout=10)
            if r is None or not os.path.getsize(path):
                return None
            data = open(path, "rb").read()
            return scale_jpeg(data, width, quality)
        finally:
            try: os.unlink(path)
            except Exception: pass
    return None

# ---------- control ----------
YDOTOOL_KEYS = {  # códigos evdev
    "Escape": 1, "Tab": 15, "Return": 28, "Enter": 28, "BackSpace": 14,
    "space": 57, "Up": 103, "Down": 108, "Left": 105, "Right": 106,
    "Home": 102, "End": 107, "Prior": 104, "Next": 109, "Delete": 111,
    "Super_L": 125, "ctrl": 29, "alt": 56, "shift": 42,
    "c": 46, "v": 47, "x": 45, "a": 30, "z": 44, "s": 31, "f": 33,
}
def ydotool_env():
    env = dict(os.environ)
    for sock in (os.environ.get("YDOTOOL_SOCKET", ""), "/tmp/.ydotool_socket",
                 os.path.expanduser("~/.ydotool_socket")):
        if sock and os.path.exists(sock):
            env["YDOTOOL_SOCKET"] = sock; break
    return env

def do_input(ev):
    t = ev.get("type", "")
    x = int(max(0, min(1000, ev.get("x", 0))) / 1000 * (SCREEN_W - 1))
    y = int(max(0, min(1000, ev.get("y", 0))) / 1000 * (SCREEN_H - 1))
    btn = int(ev.get("button", 1))
    if DRY_INPUT or CONTROL == "none":
        print(f"[input] {t} x={x} y={y} btn={btn} key={ev.get('key','')} text={ev.get('text','')!r}", flush=True)
        return CONTROL != "none" or DRY_INPUT
    cmds = []
    if CONTROL == "xdotool":
        if t == "move": cmds = [["xdotool", "mousemove", str(x), str(y)]]
        elif t == "down": cmds = [["xdotool", "mousemove", str(x), str(y)], ["xdotool", "mousedown", str(btn)]]
        elif t == "up": cmds = [["xdotool", "mousemove", str(x), str(y)], ["xdotool", "mouseup", str(btn)]]
        elif t == "click": cmds = [["xdotool", "mousemove", str(x), str(y)], ["xdotool", "click", str(btn)]]
        elif t == "scroll": cmds = [["xdotool", "click", "4" if ev.get("dir", 1) > 0 else "5"]]
        elif t == "key": cmds = [["xdotool", "key", "--clearmodifiers", str(ev.get("key", ""))]]
        elif t == "text":
            cmds = []
            for part in str(ev.get("text", "")).replace("\t", "\n").split("\n"):
                if part: cmds.append(["xdotool", "type", "--clearmodifiers", "--delay", "12", part])
                cmds.append(["xdotool", "key", "--clearmodifiers", "Return"])
            if cmds: cmds.pop()
    elif CONTROL == "ydotool":
        code = {1: 0, 2: 2, 3: 1}.get(btn, 0)   # izquierdo, central, derecho
        if t == "move": cmds = [["ydotool", "mousemove", "--absolute", "-x", str(x), "-y", str(y)]]
        elif t == "down": cmds = [["ydotool", "mousemove", "--absolute", "-x", str(x), "-y", str(y)],
                                  ["ydotool", "click", hex(0x40 | code)]]
        elif t == "up": cmds = [["ydotool", "mousemove", "--absolute", "-x", str(x), "-y", str(y)],
                                ["ydotool", "click", hex(0x80 | code)]]
        elif t == "click": cmds = [["ydotool", "mousemove", "--absolute", "-x", str(x), "-y", str(y)],
                                   ["ydotool", "click", hex(0xC0 | code)]]
        elif t == "scroll":
            cmds = [["ydotool", "mousemove", "--wheel", "-x", "0", "-y", str(3 if ev.get("dir", 1) > 0 else -3)]]
        elif t == "key":
            parts = str(ev.get("key", "")).split("+")
            codes = [YDOTOOL_KEYS.get(p) for p in parts]
            if all(c is not None for c in codes):
                seq = [f"{c}:1" for c in codes] + [f"{c}:0" for c in reversed(codes)]
                cmds = [["ydotool", "key"] + seq]
        elif t == "text": cmds = [["ydotool", "type", "--key-delay", "0", str(ev.get("text", ""))]]
    ok = bool(cmds)
    for c in cmds:
        try:
            r = subprocess.run(c, capture_output=True, timeout=4,
                               env=ydotool_env() if CONTROL == "ydotool" else None)
            ok = ok and r.returncode == 0
        except Exception:
            ok = False
    return ok


# ---------- deteccion de campo de texto (teclado automatico) ----------
def classify_cursor(width, height, pixels, xhot=0, yhot=0):
    """True si la forma del cursor es I-beam (texto). Analiza el canal alfa:
    alto y angosto, con serifs arriba/abajo y tallo central, o barra vertical
    muy angosta. Flecha/mano/redimensionar no cumplen eso."""
    rows = []
    minx, miny, maxx, maxy = width, height, -1, -1
    for y in range(height):
        xs = [x for x in range(width)
              if ((pixels[y * width + x] >> 24) & 0xFF) > 24]
        rows.append(xs)
        if xs:
            minx = min(minx, xs[0]); maxx = max(maxx, xs[-1])
            miny = min(miny, y); maxy = y
    if maxx < 0:
        return {"text": False, "bbox": [0, 0]}
    bw, bh = maxx - minx + 1, maxy - miny + 1
    info = {"text": False, "bbox": [bw, bh]}
    if bh < 14 or bw > max(10, 0.62 * bh):
        return info
    # El punto caliente del I-beam va cerca del centro.
    if not (minx - 2 <= xhot <= maxx + 2 and miny - 2 <= yhot <= maxy + 2):
        return info
    def row_w(y):
        xs = rows[y]
        return (xs[-1] - xs[0] + 1) if xs else 0
    top = row_w(miny)   # serif: la primera fila ya es ancha (no punta de flecha)
    bot = row_w(maxy)
    mid = row_w((miny + maxy) // 2)
    narrow_bar = bw <= 6
    serifs = top >= 0.6 * bw and bot >= 0.6 * bw and 0 < mid <= max(4, 0.45 * bw)
    info["text"] = bool(narrow_bar or serifs)
    return info

def x11_cursor_text():
    """Lee el cursor actual con XFixes (ctypes, sin dependencias)."""
    try:
        x11 = ctypes.CDLL("libX11.so.6"); fixes = ctypes.CDLL("libXfixes.so.3")
        class Img(ctypes.Structure):
            _fields_ = [("x", ctypes.c_short), ("y", ctypes.c_short),
                        ("width", ctypes.c_ushort), ("height", ctypes.c_ushort),
                        ("xhot", ctypes.c_ushort), ("yhot", ctypes.c_ushort),
                        ("cursor_serial", ctypes.c_ulong),
                        ("pixels", ctypes.POINTER(ctypes.c_ulong))]
        x11.XOpenDisplay.restype = ctypes.c_void_p
        x11.XOpenDisplay.argtypes = [ctypes.c_char_p]
        fixes.XFixesGetCursorImage.restype = ctypes.POINTER(Img)
        fixes.XFixesGetCursorImage.argtypes = [ctypes.c_void_p]
        dpy = x11.XOpenDisplay(None)
        if not dpy:
            return None
        try:
            img = fixes.XFixesGetCursorImage(dpy)
            if not img:
                return None
            im = img.contents
            n = im.width * im.height
            if n <= 0 or n > 256 * 256 or not im.pixels:
                return None
            pixels = [im.pixels[i] & 0xFFFFFFFF for i in range(n)]
            out = classify_cursor(im.width, im.height, pixels, im.xhot, im.yhot)
            out["source"] = "cursor-x11"
            x11.XFree(ctypes.cast(img, ctypes.c_void_p))
            return out
        finally:
            x11.XCloseDisplay(ctypes.c_void_p(dpy))
    except Exception:
        return None

def atspi_thread():
    """Opcional: escucha foco editable por AT-SPI (python3-gi + gir1.2-atspi).
    Si no esta, no pasa nada: queda la deteccion por cursor en X11."""
    try:
        import gi
        gi.require_version("Atspi", "2.0")
        from gi.repository import Atspi
        def on_focus(event):
            try:
                src = event.source
                role = (src.get_role_name() or "").lower()
                states = src.get_state_set()
                editable = states.contains(Atspi.StateType.EDITABLE)
                focused = states.contains(Atspi.StateType.FOCUSED)
                is_text = editable or role in ("text", "entry", "password text",
                                               "terminal", "combo box")
                with LOCK:
                    if event.detail1 and focused:
                        TEXT_FOCUS.update(known=True, value=bool(is_text),
                                          source="atspi", at=time.time())
                    elif not event.detail1 and TEXT_FOCUS["value"]:
                        TEXT_FOCUS.update(value=False, at=time.time())
            except Exception:
                pass
        Atspi.init()
        listener = Atspi.EventListener.new(on_focus)
        listener.register("object:state-changed:focused")
        Atspi.event_main()
    except Exception:
        pass

def text_focus_state():
    """Tras un toque: ¿quedo seleccionado un campo de texto?
    AT-SPI manda si sabe; si no, forma del cursor en X11; si no se sabe,
    known=False y la app NO abre nada (fallback: boton Teclado)."""
    with LOCK:
        tf = dict(TEXT_FOCUS)
    if tf["known"] and time.time() - tf["at"] < 30:
        return {"known": True, "text_focus": bool(tf["value"]), "source": "atspi"}
    if DEMO:
        if os.environ.get("MEMECONTROL_DEMO_TEXTFOCUS") == "1":
            return {"known": True, "text_focus": True, "source": "demo"}
        return {"known": False, "text_focus": False, "source": "demo"}
    if SESSION == "x11":
        best = None
        for i in range(3):          # dar tiempo a que el cursor cambie
            if i: time.sleep(0.12)
            cur = x11_cursor_text()
            if cur is None:
                break
            best = cur
            if cur["text"]:
                break
        if best is not None:
            return {"known": True, "text_focus": bool(best["text"]),
                    "source": "cursor-x11", "cursor_bbox": best["bbox"]}
    return {"known": False, "text_focus": False, "source": SESSION}


# ---------- PIN propio: hash local, nunca en claro ni en GitHub ----------
def _pin_dir():
    d = os.path.expanduser("~/.config/memecontrol")
    os.makedirs(d, exist_ok=True)
    return d

def _hash_pin(pin, salt):
    return hashlib.pbkdf2_hmac("sha256", str(pin).encode(), salt, 120000).hex()

def save_pin(pin):
    """Guarda el PIN como hash con sal en ~/.config/memecontrol/pin.hash (600)."""
    global PIN_HASH
    salt = secrets.token_bytes(16)
    PIN_HASH = (salt.hex(), _hash_pin(pin, salt))
    path = os.path.join(_pin_dir(), "pin.hash")
    with open(path, "w") as f:
        f.write(PIN_HASH[0] + "$" + PIN_HASH[1] + "\n")
    os.chmod(path, 0o600)
    # borrar cualquier PIN en claro de versiones anteriores
    try: os.remove(os.path.join(_pin_dir(), "pin"))
    except Exception: pass

def load_pin_hash():
    global PIN_HASH
    try:
        raw = open(os.path.join(_pin_dir(), "pin.hash")).read().strip()
        salt, h = raw.split("$", 1)
        PIN_HASH = (salt, h)
        return True
    except Exception:
        PIN_HASH = None
        return False

def pin_is_set():
    return PIN_HASH is not None

def verify_pin(supplied):
    if not PIN_HASH or not supplied:
        return False
    salt = bytes.fromhex(PIN_HASH[0])
    return hmac.compare_digest(_hash_pin(str(supplied), salt), PIN_HASH[1])

def valid_new_pin(pin):
    pin = str(pin or "").strip()
    return pin if (pin.isdigit() and 4 <= len(pin) <= 12) else ""

# ---------- HTTP ----------
def pin_ok(handler, supplied):
    ip = handler.client_address[0]
    now = time.time()
    with LOCK:
        count, until = FAILURES.get(ip, (0, 0))
        if now < until:
            return False
    if verify_pin(supplied):
        with LOCK: FAILURES.pop(ip, None)
        return True
    with LOCK:
        count, _ = FAILURES.get(ip, (0, 0)); count += 1
        FAILURES[ip] = (count, now + 60 if count >= 8 else 0)
    return False

class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def send_json(self, code, obj):
        data = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers(); self.wfile.write(data)
    def do_GET(self):
        u = urlparse(self.path); q = parse_qs(u.query)
        if u.path == "/pin-status":
            return self.send_json(200, {"app": "MemeControl", "version": VERSION,
                                        "pin_set": pin_is_set()})
        if u.path == "/info":
            if not pin_ok(self, q.get("pin", [""])[0]):
                return self.send_json(401, {"error": "PIN incorrecto"})
            wake_screen()   # PIN valido: encender pantalla aunque este suspendida
            return self.send_json(200, {"app": "MemeControl", "version": VERSION,
                "session": SESSION, "desktop": DESKTOP, "capture": CAPTURE,
                "control": CONTROL, "width": SCREEN_W, "height": SCREEN_H,
                "locked": screen_locked(),
                "host": socket.gethostname()})
        if u.path == "/stream":
            if not pin_ok(self, q.get("pin", [""])[0]):
                return self.send_json(401, {"error": "PIN incorrecto"})
            width = max(320, min(1920, int(q.get("w", ["960"])[0] or 960)))
            quality = max(20, min(90, int(q.get("q", ["55"])[0] or 55)))
            fps = max(1, min(20, int(q.get("fps", ["10"])[0] or 10)))
            if SESSION == "wayland" and CAPTURE != "demo":
                fps = min(fps, 6)   # captura por foto en Wayland: cuidar CPU/RAM
            keep_awake_start()   # despierta y no deja que se duerma en sesion
            self.send_response(200)
            self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            stream = None
            try:
                if CAPTURE == "demo":
                    stream = DemoStream(width, quality, fps)
                elif CAPTURE == "ffmpeg-x11":
                    stream = X11Stream(width, quality, fps)
                interval = 1.0 / fps
                while True:
                    t0 = time.time()
                    jpg = stream.frame() if stream else capture_once(width, quality)
                    if not jpg:
                        break
                    head = (f"--frame\r\nContent-Type: image/jpeg\r\n"
                            f"Content-Length: {len(jpg)}\r\n\r\n").encode()
                    self.wfile.write(head + jpg + b"\r\n"); self.wfile.flush()
                    if not stream:   # adaptativo: si capturar tardó, no acumular
                        wait = interval - (time.time() - t0)
                        if wait > 0: time.sleep(wait)
            except (BrokenPipeError, ConnectionResetError):
                pass
            finally:
                if stream: stream.close()
                keep_awake_stop()
            return
        self.send_json(404, {"error": "no encontrado"})
    def do_POST(self):
        u = urlparse(self.path)
        if u.path not in ("/input", "/set-pin", "/change-pin"):
            return self.send_json(404, {"error": "no encontrado"})
        try:
            length = min(65536, int(self.headers.get("Content-Length", 0)))
            ev = json.loads(self.rfile.read(length) or b"{}")
        except Exception:
            return self.send_json(400, {"error": "JSON inválido"})
        if u.path == "/set-pin":
            # Primer uso: todavia no hay PIN, se crea desde el telefono.
            if pin_is_set():
                return self.send_json(409, {"error": "Ya hay PIN; usa Cambiar PIN con el actual"})
            new = valid_new_pin(ev.get("new_pin", ev.get("pin", "")))
            if not new:
                return self.send_json(400, {"error": "El PIN debe ser de 4 a 12 digitos"})
            save_pin(new)
            return self.send_json(200, {"ok": True, "pin_set": True})
        if u.path == "/change-pin":
            if not pin_ok(self, ev.get("pin", "")):
                return self.send_json(401, {"error": "PIN actual incorrecto"})
            new = valid_new_pin(ev.get("new_pin", ""))
            if not new:
                return self.send_json(400, {"error": "El PIN nuevo debe ser de 4 a 12 digitos"})
            save_pin(new)
            return self.send_json(200, {"ok": True, "pin_set": True})
        if not pin_ok(self, ev.get("pin", "")):
            return self.send_json(401, {"error": "PIN incorrecto"})
        if ev.get("type") == "textfocus":
            time.sleep(0.25)   # que el click asiente y cambie cursor/foco
            out = text_focus_state(); out["ok"] = True
            return self.send_json(200, out)
        self.send_json(200, {"ok": do_input(ev)})

def discovery(port):
    """Responde en UDP 8766 para que la app encuentre la laptop sola."""
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("", 8766))
    except Exception:
        return
    while True:
        try:
            data, addr = s.recvfrom(256)
            if data.strip() == b"MEMECONTROL_DISCOVER":
                msg = json.dumps({"app": "MemeControl", "host": socket.gethostname(),
                                  "port": port}).encode()
                s.sendto(msg, addr)
        except Exception:
            time.sleep(1)

def main():
    global DRY_INPUT, DEMO
    ap = argparse.ArgumentParser(description="MemeControl Remoto para Ubuntu")
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--pin", default=os.environ.get("MEMECONTROL_PIN", ""),
                    help="PIN propio (o variable MEMECONTROL_PIN, o ~/.config/memecontrol/pin)")
    ap.add_argument("--demo", action="store_true", help="pantalla de prueba (sin capturar la real)")
    ap.add_argument("--dry-input", action="store_true", help="solo registra el control, no lo ejecuta")
    args = ap.parse_args()
    DEMO = args.demo; DRY_INPUT = args.dry_input
    # PIN: --pin/env o archivo en claro de version anterior -> se guarda
    # como hash y se borra el claro. Si no hay nada, modo primer uso:
    # el PIN se crea desde el telefono al conectar (sin tocar terminal).
    plain = (args.pin or "").strip()
    if not plain:
        try:
            plain = open(os.path.expanduser("~/.config/memecontrol/pin")).read().strip()
        except Exception:
            plain = ""
    if plain:
        save_pin(plain)
    else:
        load_pin_hash()
    detect()
    print("=" * 52)
    print("  MemeControl Remoto", VERSION)
    for ip in local_ips():
        print(f"  En la app escribe:  {ip}   puerto {args.port}")
    if pin_is_set():
        print("  PIN: el tuyo (guardado como hash, no se muestra)")
    else:
        print("  PRIMER USO: abre la app en tu telefono, escribe el PIN que")
        print("  quieras (4 a 12 digitos) y toca Conectar: queda creado.")
    print(f"  Sesión: {SESSION} ({DESKTOP or 'escritorio'})  Pantalla: {SCREEN_W}x{SCREEN_H}")
    print(f"  Captura: {CAPTURE or 'NINGUNA - instala ffmpeg/grim/gnome-screenshot'}")
    print(f"  Control: {CONTROL}" + ("" if CONTROL != "none" else "  (instala xdotool en X11 o ydotool en Wayland)"))
    print("  Solo red local. No abras este puerto a internet.")
    print("  Servicio automatico: systemctl --user status memecontrol")
    print("=" * 52, flush=True)
    threading.Thread(target=discovery, args=(args.port,), daemon=True).start()
    if not DEMO:
        threading.Thread(target=atspi_thread, daemon=True).start()
    ThreadingHTTPServer(("0.0.0.0", args.port), Handler).serve_forever()

if __name__ == "__main__":
    main()
