import io
import discord_status
import json
import os
import secrets
import hashlib
import hmac
from pathlib import Path
from collections import deque
import socket
import subprocess
import sys
import threading
import time
import urllib.request
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

PC_VERSION = "1.6.0"
UPDATE_JSON_URL = "https://raw.githubusercontent.com/lyc-8900/MiniDesk/main/version.json"

try:
    import mss
    from PIL import Image
    import pyautogui
except ImportError as exc:
    print(f"缺少必要套件：{exc}")
    print("請先執行「一鍵安裝並啟動.bat」，或手動執行：")
    print("  pip install mss pillow pyautogui")
    sys.exit(1)

try:
    import pygetwindow as gw
except Exception:
    gw = None

if sys.platform == "win32":
    try:
        import ctypes
        ctypes.windll.user32.SetProcessDPIAware()
    except Exception:
        pass

pyautogui.FAILSAFE = False
pyautogui.PAUSE = 0

PORT = 8765


def get_local_ips():
    """Return list of (label, ip) pairs for LAN and Tailscale if available."""
    ips = []
    seen = set()
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if ip.startswith("127.") or ip in seen:
                continue
            seen.add(ip)
            if ip.startswith("100."):
                ips.append(("Tailscale（出門 4G/5G 專用）", ip))
            else:
                ips.append(("家裡 Wi-Fi / 區網", ip))
    except Exception:
        pass

    # Ask Tailscale directly, since hostname lookup may omit its adapter.
    try:
        exe = os.path.join(os.environ.get("ProgramFiles", r"C:\Program Files"), "Tailscale", "tailscale.exe")
        result = subprocess.run([exe, "ip", "-4"], capture_output=True, text=True,
                                timeout=3, check=True,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        for ip in result.stdout.splitlines():
            ip = ip.strip()
            if ip and ip not in seen:
                ips.append(("Tailscale（跨網路）", ip))
                seen.add(ip)
    except (OSError, subprocess.SubprocessError):
        pass

    # Fallback: probe default route IP
    if not any(not ip.startswith("100.") for _, ip in ips):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect(("8.8.8.8", 80))
            ip = s.getsockname()[0]
            s.close()
            if ip not in seen and not ip.startswith("127."):
                ips.append(("家裡 Wi-Fi / 區網", ip))
        except Exception:
            pass

    if not ips:
        ips.append(("本機", "127.0.0.1"))
    return ips


def copy_to_windows_clipboard(text: str):
    """Copy Unicode/Chinese text to Windows clipboard reliably."""
    if sys.platform == "win32":
        # Use PowerShell Set-Clipboard with UTF-8 stdin to handle Chinese cleanly
        subprocess.run(
            ["powershell", "-NoProfile", "-Command", "$input | Set-Clipboard"],
            input=text.encode("utf-8"),
            check=False,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    else:
        # Fallback for testing on Linux/macOS
        pass


def ensure_pycaw_async():
    if sys.platform != "win32":
        return
    try:
        import pycaw  # noqa: F401
        return
    except ImportError:
        pass

    def _install():
        try:
            subprocess.run(
                [sys.executable, "-m", "pip", "install", "--quiet", "pycaw", "comtypes"],
                check=False,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
        except Exception:
            pass

    threading.Thread(target=_install, daemon=True).start()


def get_volume_info():
    """Return (volume_0_100, is_muted) on Windows via pycaw, or (-1, False) if unavailable."""
    if sys.platform != "win32":
        return -1, False
    try:
        import comtypes
        from ctypes import cast, POINTER
        from comtypes import CLSCTX_ALL
        from pycaw.pycaw import AudioUtilities, IAudioEndpointVolume

        comtypes.CoInitialize()
        try:
            devices = AudioUtilities.GetSpeakers()
            interface = devices.Activate(IAudioEndpointVolume._iid_, CLSCTX_ALL, None)
            volume = cast(interface, POINTER(IAudioEndpointVolume))
            level = int(round(volume.GetMasterVolumeLevelScalar() * 100))
            muted = bool(volume.GetMute())
            return max(0, min(100, level)), muted
        finally:
            comtypes.CoUninitialize()
    except Exception:
        return -1, False


def set_volume_level(pct: int):
    if sys.platform != "win32":
        return
    try:
        import comtypes
        from ctypes import cast, POINTER
        from comtypes import CLSCTX_ALL
        from pycaw.pycaw import AudioUtilities, IAudioEndpointVolume

        pct = max(0, min(100, int(pct)))
        comtypes.CoInitialize()
        try:
            devices = AudioUtilities.GetSpeakers()
            interface = devices.Activate(IAudioEndpointVolume._iid_, CLSCTX_ALL, None)
            volume = cast(interface, POINTER(IAudioEndpointVolume))
            volume.SetMasterVolumeLevelScalar(pct / 100.0, None)
            if pct > 0 and volume.GetMute():
                volume.SetMute(0, None)
        finally:
            comtypes.CoUninitialize()
    except Exception:
        pass



_media_lock = threading.Lock()
_media_state = {"title": "", "updated": 0.0, "busy": False, "position": 0, "duration": 0, "playing": False, "spotify": False}

_MEDIA_QUERY = r"""
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType=WindowsRuntime]
$null = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties, Windows.Media.Control, ContentType=WindowsRuntime]
$asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and
    $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
})[0]
function AwaitResult($operation, $type) {
    $task = $asTask.MakeGenericMethod($type).Invoke($null, @($operation))
    $task.Wait()
    $task.Result
}
$manager = AwaitResult ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]::RequestAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager])
$session = $manager.GetSessions() | Where-Object { $_.SourceAppUserModelId -match 'Spotify' } | Select-Object -First 1
if ($null -ne $session) {
    $props = AwaitResult ($session.TryGetMediaPropertiesAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties])
    $timeline = $session.GetTimelineProperties()
    $playback = $session.GetPlaybackInfo()
    @{title=$props.Title; artist=$props.Artist; spotify=$true;
      position=[long]$timeline.Position.TotalMilliseconds;
      duration=[long]$timeline.EndTime.TotalMilliseconds;
      playing=($playback.PlaybackStatus.ToString() -eq 'Playing')} | ConvertTo-Json -Compress
}
"""

def get_now_playing() -> str:
    if sys.platform != "win32":
        return ""
    with _media_lock:
        now = time.monotonic()
        if not _media_state["busy"] and now - _media_state["updated"] > 4:
            _media_state["busy"] = True
            def refresh():
                title = ""
                info = {}
                try:
                    result = subprocess.run(
                        ["powershell", "-NoProfile", "-NonInteractive", "-Command", _MEDIA_QUERY],
                        capture_output=True, timeout=6,
                        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
                    if result.returncode == 0 and result.stdout.strip():
                        info = json.loads(result.stdout.decode("utf-8-sig"))
                        title = " - ".join(str(info.get(k) or "").strip()
                                           for k in ("artist", "title") if info.get(k))
                except (OSError, ValueError, subprocess.SubprocessError):
                    pass
                finally:
                    with _media_lock:
                        _media_state.update(title=title, updated=time.monotonic(), busy=False,
                                            position=int(info.get("position", 0)),
                                            duration=int(info.get("duration", 0)),
                                            playing=bool(info.get("playing", False)),
                                            spotify=bool(info.get("spotify", False)))
            threading.Thread(target=refresh, daemon=True).start()
        title = _media_state["title"]
    return title or get_window_title_playing()

def spotify_control(command, position_ms=0):
    if sys.platform != "win32":
        raise RuntimeError("Windows media controls unavailable")
    methods = {"play": "TryPlayAsync", "pause": "TryPauseAsync",
               "next": "TrySkipNextAsync", "previous": "TrySkipPreviousAsync"}
    if command not in methods and command != "seek":
        raise ValueError("Unknown Spotify command")
    prefix = _MEDIA_QUERY.split("$session =")[0]
    call = ("$session.TryChangePlaybackPositionAsync(" + str(max(0, min(86400000, int(position_ms))) * 10000) + "L)"
            if command == "seek" else "$session." + methods[command] + "()")
    script = prefix + """
$session = $manager.GetSessions() | Where-Object { $_.SourceAppUserModelId -match 'Spotify' } | Select-Object -First 1
if ($null -eq $session) { exit 2 }
""" + "$ok = AwaitResult (" + call + ") ([bool])\nif (-not $ok) { exit 3 }"
    result = subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-Command", script],
                            capture_output=True, timeout=8,
                            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    if result.returncode:
        raise RuntimeError("Spotify 未提供此控制或目前沒有工作階段")
    with _media_lock:
        _media_state["updated"] = 0.0

def send_media_key(key):
    if sys.platform != "win32":
        raise RuntimeError("Windows media controls unavailable")
    import ctypes
    codes = {"volumeup": 0xAF, "volumedown": 0xAE, "volumemute": 0xAD,
             "playpause": 0xB3, "nexttrack": 0xB0, "prevtrack": 0xB1}
    code = codes[key]
    ctypes.windll.user32.keybd_event(code, 0, 0, 0)
    ctypes.windll.user32.keybd_event(code, 0, 2, 0)

def get_window_title_playing() -> str:
    """Detect currently playing song from Spotify Web/PWA or YouTube window titles."""
    if gw is None:
        return ""
    try:
        titles = gw.getAllTitles()
    except Exception:
        return ""

    for raw in titles:
        t = (raw or "").strip()
        if not t:
            continue
        clean = t
        for suffix in (" - Google Chrome", " - Microsoft\u200b Edge", " - Microsoft Edge", " - Brave", " - Firefox"):
            if clean.endswith(suffix):
                clean = clean[:-len(suffix)].strip()

        lower = clean.lower()
        if lower in ("spotify", "spotify free", "spotify premium") or "web player" in lower:
            continue
        if "spotify" in lower and (" - " in clean or " · " in clean):
            return clean
        if " · " in clean and len(clean) < 120:
            return f"{clean} (Spotify)"

    for raw in titles:
        t = (raw or "").strip()
        if " - YouTube" in t:
            clean = t.split(" - YouTube")[0].strip()
            if clean and clean.lower() != "youtube":
                return f"{clean} (YouTube)"
    return ""


class HostState:
    def __init__(self):
        self.lock = threading.Lock()
        self.settings_path = Path.home() / ".minidesk" / "settings.json"
        self.pin = ""
        self.allow_control = True
        self.last_client = None
        self.last_seen = 0.0
        self.log_callback = None
        self.failures = {}
        try:
            pin = json.loads(self.settings_path.read_text(encoding="utf-8"))["pin"]
            if isinstance(pin, str) and len(pin) == 4 and pin.isascii() and pin.isdigit():
                self.pin = pin
        except (OSError, ValueError, KeyError, TypeError):
            pass
        if not self.pin:
            self.regenerate_pin()

    def set_custom_pin(self, pin):
        if not isinstance(pin, str) or len(pin) != 4 or not pin.isascii() or not pin.isdigit():
            return False
        with self.lock:
            self.settings_path.parent.mkdir(parents=True, exist_ok=True)
            temp = self.settings_path.with_suffix(".tmp")
            temp.write_text(json.dumps({"pin": pin}), encoding="utf-8")
            os.replace(temp, self.settings_path)
            self.pin = pin
            self.failures.clear()
        return True

    def regenerate_pin(self):
        self.set_custom_pin(f"{secrets.randbelow(9000) + 1000}")
        return self.pin

    def check_pin(self, address, candidate):
        with self.lock:
            now = time.monotonic()
            attempts = self.failures.get(address, deque())
            while attempts and now - attempts[0] >= 60:
                attempts.popleft()
            if len(attempts) >= 5:
                return False
            if hmac.compare_digest(str(candidate or "").encode("utf-8"), self.pin.encode("ascii")):
                self.failures.pop(address, None)
                return True
            attempts.append(now)
            self.failures[address] = attempts
            return False

    def log(self, msg: str):
        if self.log_callback:
            self.log_callback(msg)


STATE = HostState()
SCT_LOCAL = threading.local()


def capture_jpeg(quality: int = 60, max_width: int = 1280) -> bytes:
    if not hasattr(SCT_LOCAL, "sct"):
        SCT_LOCAL.sct = mss.mss()
    sct = SCT_LOCAL.sct
    monitor = sct.monitors[1] if len(sct.monitors) > 1 else sct.monitors[0]
    raw = sct.grab(monitor)
    img = Image.frombytes("RGB", raw.size, raw.bgra, "raw", "BGRX")
    if img.width > max_width:
        ratio = max_width / float(img.width)
        img = img.resize((max_width, int(img.height * ratio)), Image.BILINEAR)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=max(20, min(90, quality)), optimize=False)
    return buf.getvalue()


class MiniDeskHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        # Silence noisy default stdout logging
        pass

    def _send_json(self, status: int, payload: dict):
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def _check_pin(self, query_params, body_pin=None) -> bool:
        pin = self.headers.get("X-Pin") or (query_params.get("pin", [None])[0]) or body_pin
        return STATE.check_pin(self.client_address[0], str(pin or "").strip())

    def do_GET(self):
        parsed = urlparse(self.path)
        params = parse_qs(parsed.query)

        if parsed.path == "/":
            msg = "MiniDesk Windows 接收端運作中！請用手機 App 輸入畫面上顯示的 IP 與 PIN 碼連線。".encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(msg)))
            self.end_headers()
            self.wfile.write(msg)
            return

        if not self._check_pin(params):
            self._send_json(403, {"ok": False, "error": "PIN 碼不正確"})
            return

        STATE.last_client = self.client_address[0]
        STATE.last_seen = time.time()

        if parsed.path == "/ping":
            sw, sh = pyautogui.size()
            STATE.log(f"手機已連線 ({self.client_address[0]})")
            self._send_json(200, {
                "ok": True,
                "width": sw,
                "height": sh,
                "allow_control": STATE.allow_control,
            })
            return

        if parsed.path == "/status":
            vol, muted = get_volume_info()
            song = get_now_playing()
            self._send_json(200, {
                "ok": True,
                "volume": vol,
                "muted": muted,
                "now_playing": song,
                "discord_mic": discord_status.get_status(),
                "spotify": _media_state["spotify"],
                "playing": _media_state["playing"],
                "position_ms": _media_state["position"],
                "duration_ms": _media_state["duration"],
            })
            return

        if parsed.path == "/frame":
            try:
                q = int(params.get("q", ["60"])[0])
            except ValueError:
                q = 60
            try:
                try:
                    width = int(params.get("w", ["1280"])[0])
                except ValueError:
                    width = 1280
                jpg = capture_jpeg(quality=q, max_width=max(640, min(3840, width)))
                self.send_response(200)
                self.send_header("Content-Type", "image/jpeg")
                self.send_header("Content-Length", str(len(jpg)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(jpg)
            except Exception as e:
                self._send_json(500, {"ok": False, "error": str(e)})
            return

        self._send_json(404, {"ok": False, "error": "Not found"})

    def do_POST(self):
        parsed = urlparse(self.path)
        params = parse_qs(parsed.query)
        length = int(self.headers.get("Content-Length", "0") or "0")
        raw = self.rfile.read(length) if length > 0 else b"{}"
        try:
            data = json.loads(raw.decode("utf-8"))
        except Exception:
            self._send_json(400, {"ok": False, "error": "Invalid JSON"})
            return

        if not self._check_pin(params, data.get("pin")):
            self._send_json(403, {"ok": False, "error": "PIN 碼不正確"})
            return

        if parsed.path != "/input":
            self._send_json(404, {"ok": False, "error": "Not found"})
            return

        if not STATE.allow_control:
            self._send_json(200, {"ok": False, "blocked": True, "error": "電腦端已暫停手機操控"})
            return

        STATE.last_client = self.client_address[0]
        STATE.last_seen = time.time()

        action = data.get("type", "")
        sw, sh = pyautogui.size()

        try:
            if action == "move_rel":
                dx = float(data.get("dx", 0))
                dy = float(data.get("dy", 0))
                pyautogui.moveRel(dx, dy)
            elif action == "move_abs":
                nx = max(0.0, min(1.0, float(data.get("nx", 0.5))))
                ny = max(0.0, min(1.0, float(data.get("ny", 0.5))))
                pyautogui.moveTo(min(sw - 1, int(nx * sw)), min(sh - 1, int(ny * sh)))
            elif action == "mouse_down":
                nx = max(0.0, min(1.0, float(data.get("nx", 0.5))))
                ny = max(0.0, min(1.0, float(data.get("ny", 0.5))))
                pyautogui.mouseDown(int(nx * sw), int(ny * sh))
            elif action == "mouse_up":
                if "nx" in data and "ny" in data:
                    nx = max(0.0, min(1.0, float(data["nx"])))
                    ny = max(0.0, min(1.0, float(data["ny"])))
                    pyautogui.mouseUp(int(nx * sw), int(ny * sh))
                else:
                    pyautogui.mouseUp()
            elif action == "click":
                if "nx" in data and "ny" in data:
                    nx = max(0.0, min(1.0, float(data["nx"])))
                    ny = max(0.0, min(1.0, float(data["ny"])))
                    pyautogui.click(int(nx * sw), int(ny * sh))
                else:
                    pyautogui.click()
            elif action == "rclick":
                if "nx" in data and "ny" in data:
                    nx = max(0.0, min(1.0, float(data["nx"])))
                    ny = max(0.0, min(1.0, float(data["ny"])))
                    pyautogui.rightClick(int(nx * sw), int(ny * sh))
                else:
                    pyautogui.rightClick()
            elif action == "dblclick":
                if "nx" in data and "ny" in data:
                    nx = max(0.0, min(1.0, float(data["nx"])))
                    ny = max(0.0, min(1.0, float(data["ny"])))
                    pyautogui.doubleClick(int(nx * sw), int(ny * sh))
                else:
                    pyautogui.doubleClick()
            elif action == "scroll":
                dy = int(data.get("dy", 0))
                pyautogui.scroll(dy)
            elif action == "key":
                key_name = str(data.get("key", "")).lower()
                allowed = {"enter", "backspace", "escape", "tab", "up", "down", "left", "right", "space", "win"}
                if key_name in allowed:
                    pyautogui.press(key_name)
                    STATE.log(f"手機按下按鍵：{key_name}")
            elif action == "text":
                text = str(data.get("text", ""))
                if text:
                    if text.isascii():
                        pyautogui.write(text, interval=0.01)
                    else:
                        copy_to_windows_clipboard(text)
                        pyautogui.hotkey("ctrl", "v")
                    STATE.log("手機輸入文字")
            elif action == "spotify":
                spotify_control(str(data.get("command", "")), data.get("position_ms", 0))
            elif action == "media":
                mkey = str(data.get("key", "")).lower()
                allowed_media = {
                    "volumeup": "volumeup",
                    "volup": "volumeup",
                    "volumedown": "volumedown",
                    "voldown": "volumedown",
                    "volumemute": "volumemute",
                    "volmute": "volumemute",
                    "playpause": "playpause",
                    "nexttrack": "nexttrack",
                    "prevtrack": "prevtrack",
                }
                if mkey in allowed_media:
                    send_media_key(allowed_media[mkey])
                    STATE.log(f"Stream Deck 媒體鍵：{mkey}")
            elif action == "hotkey":
                combo = str(data.get("keys", "")).lower()
                if combo == "win+l" and sys.platform == "win32":
                    import ctypes
                    ctypes.windll.user32.LockWorkStation()
                    STATE.log("Stream Deck：鎖定電腦")
                else:
                    parts = [p.strip() for p in combo.split("+") if p.strip()]
                    allowed_parts = {
                        "ctrl", "alt", "shift", "win", "c", "v", "x", "z", "y",
                        "a", "s", "d", "w", "t", "n", "m", "tab", "esc", "enter", "f4", "f5", "printscreen"
                    }
                    if parts and all(p in allowed_parts for p in parts):
                        pyautogui.hotkey(*parts)
                        STATE.log(f"Stream Deck 快捷鍵：{combo}")
            elif action == "open_url":
                url = str(data.get("url", "")).strip()
                if url.startswith("http://") or url.startswith("https://"):
                    webbrowser.open(url)
                    STATE.log(f"Stream Deck 開啟網頁：{url}")
            elif action == "open_app":
                raw_app = str(data.get("app", "")).strip().strip('"')
                app = raw_app.lower()
                path = Path(raw_app)
                if sys.platform == "win32" and path.is_absolute() and (
                    path.is_dir() or (path.is_file() and path.suffix.lower() in {".exe", ".lnk"})
                ):
                    os.startfile(str(path))
                    STATE.log("Stream Deck 開啟自訂路徑")
                    self._send_json(200, {"ok": True})
                    return
                if sys.platform == "win32":
                    app_cmds = {
                        "calc": ["calc.exe"],
                        "notepad": ["notepad.exe"],
                        "explorer": ["explorer.exe"],
                        "chrome": ["cmd", "/c", "start", "", "chrome"],
                        "discord": ["cmd", "/c", "start", "", "discord:"],
                    }
                    if app == "spotify":
                        webbrowser.open("https://open.spotify.com")
                        STATE.log("Stream Deck 開啟 Spotify 網頁版")
                    elif app in app_cmds:
                        subprocess.Popen(app_cmds[app], creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
                        STATE.log(f"Stream Deck 開啟程式：{app}")
            elif action == "set_volume":
                level = int(data.get("level", 50))
                set_volume_level(level)
                STATE.log(f"調整電腦音量：{level}%")
            self._send_json(200, {"ok": True})
        except Exception as e:
            self._send_json(500, {"ok": False, "error": str(e)})


HTTP_SERVER = None


def start_server():
    global HTTP_SERVER
    HTTP_SERVER = ThreadingHTTPServer(("0.0.0.0", PORT), MiniDeskHandler)
    HTTP_SERVER.serve_forever()


def run_gui():
    try:
        import tkinter as tk
        from tkinter import ttk
    except Exception:
        # Console fallback
        print("=== MiniDesk Windows 電腦端 ===")
        for label, ip in get_local_ips():
            print(f"  {label}: {ip}:{PORT}")
        print(f"  安全 PIN 碼: {STATE.pin}")
        print("按 Ctrl+C 結束程式...")
        while True:
            time.sleep(1)

    root = tk.Tk()
    root.title("MiniDesk 電腦端 — 等待手機連線")
    root.geometry("430x400")
    root.resizable(False, False)

    frame = ttk.Frame(root, padding=18)
    frame.pack(fill="both", expand=True)

    ttk.Label(frame, text="MiniDesk 電腦接收端", font=("Microsoft JhengHei UI", 14, "bold")).pack(anchor="w")
    ttk.Label(frame, text="打開手機上的 MiniDesk App，輸入以下資訊即可連線：", font=("Microsoft JhengHei UI", 9)).pack(anchor="w", pady=(2, 12))

    # IP Box
    ip_box = ttk.LabelFrame(frame, text=" 電腦連線位址（擇一輸入） ", padding=10)
    ip_box.pack(fill="x", pady=(0, 10))
    for label, ip in get_local_ips():
        row = ttk.Frame(ip_box)
        row.pack(fill="x", pady=2)
        ttk.Label(row, text=f"{label}：", font=("Microsoft JhengHei UI", 9)).pack(side="left")
        ttk.Label(row, text=f"{ip}:{PORT}", font=("Consolas", 11, "bold")).pack(side="right")

    # PIN Box
    pin_box = ttk.LabelFrame(frame, text=" 4 位數安全 PIN 碼（已固定記住，重開不變） ", padding=10)
    pin_box.pack(fill="x", pady=(0, 10))
    pin_var = tk.StringVar(value=STATE.pin)
    pin_row = ttk.Frame(pin_box)
    pin_row.pack(fill="x")
    ttk.Label(pin_row, textvariable=pin_var, font=("Consolas", 20, "bold")).pack(side="left")

    def on_regen():
        pin_var.set(STATE.regenerate_pin())
        status_var.set("已更換並記住新 PIN 碼")

    def on_custom_pin():
        from tkinter import simpledialog, messagebox
        val = simpledialog.askstring("自訂 PIN 碼", "請輸入你想要的 4 位數數字：", parent=root)
        if val is None:
            return
        if STATE.set_custom_pin(val):
            pin_var.set(STATE.pin)
            status_var.set(f"已將固定 PIN 碼改為 {STATE.pin}")
        else:
            messagebox.showerror("格式錯誤", "請輸入剛好 4 位數字喔！")

    ttk.Button(pin_row, text="換隨機", command=on_regen).pack(side="right", padx=(6, 0))
    ttk.Button(pin_row, text="自訂 PIN", command=on_custom_pin).pack(side="right")

    # Control toggle
    allow_var = tk.BooleanVar(value=True)

    def on_toggle():
        STATE.allow_control = allow_var.get()
        status_var.set("允許手機操作" if STATE.allow_control else "已暫停手機操作（僅觀看）")

    ttk.Checkbutton(
        frame,
        text="允許手機控制這台電腦的滑鼠與鍵盤",
        variable=allow_var,
        command=on_toggle,
    ).pack(anchor="w", pady=(2, 8))

    status_var = tk.StringVar(value="等待手機連線中…（請保持此視窗開啟）")
    ttk.Label(frame, textvariable=status_var, font=("Microsoft JhengHei UI", 9), foreground="#2563eb").pack(anchor="w")

    bottom_row = ttk.Frame(frame)
    bottom_row.pack(fill="x", pady=(12, 0))
    ttk.Label(bottom_row, text=f"目前版本：v{PC_VERSION}", font=("Microsoft JhengHei UI", 8), foreground="#64748b").pack(side="left")

    def on_check_update():
        from tkinter import messagebox
        status_var.set("正在檢查 GitHub 最新版本…")

        def worker():
            try:
                bust = int(time.time())
                req = urllib.request.Request(f"{UPDATE_JSON_URL}?t={bust}", headers={"Cache-Control": "no-cache"})
                with urllib.request.urlopen(req, timeout=8) as resp:
                    info = json.loads(resp.read().decode("utf-8"))
                latest = str(info.get("pc_version", PC_VERSION)).strip()
                pc_url = str(info.get("pc_url", "")).strip()
                if latest != PC_VERSION:
                    expected_hash = str(info.get("pc_sha256", "")).lower()
                    if (pc_url != "https://raw.githubusercontent.com/lyc-8900/MiniDesk/main/windows/pc_host.py"
                            or len(expected_hash) != 64
                            or any(c not in "0123456789abcdef" for c in expected_hash)):
                        raise ValueError("更新資訊缺少有效的 SHA-256 或下載位址不符")
                if latest == PC_VERSION:
                    root.after(0, lambda: (
                        status_var.set(f"目前已經是最新版 (v{PC_VERSION})"),
                        messagebox.showinfo("檢查更新", f"目前已經是最新版 (v{PC_VERSION})！")
                    ))
                    return

                def do_update():
                    if not messagebox.askyesno("發現新版本", f"發現新版 v{latest}（目前 v{PC_VERSION}）！\n是否立即自動下載並更新？"):
                        status_var.set("已取消更新")
                        return
                    status_var.set(f"正在下載新版 v{latest}…")

                    def dl_worker():
                        try:
                            sep = "&" if "?" in pc_url else "?"
                            req2 = urllib.request.Request(f"{pc_url}{sep}t={int(time.time())}", headers={"Cache-Control": "no-cache"})
                            with urllib.request.urlopen(req2, timeout=15) as r2:
                                new_code = r2.read()
                            if hashlib.sha256(new_code).hexdigest() != expected_hash:
                                raise ValueError("更新檔案 SHA-256 驗證失敗")
                            compile(new_code, "pc_host.py", "exec")
                            target_path = os.path.abspath(__file__)
                            temp_path = target_path + ".new"
                            import shutil
                            shutil.copy2(target_path, target_path + ".bak")
                            with open(temp_path, "wb") as f:
                                f.write(new_code)
                            os.replace(temp_path, target_path)

                            def restart_app():
                                messagebox.showinfo("更新完成", f"已成功更新到 v{latest}！\n視窗將自動重啟。")
                                try:
                                    if HTTP_SERVER is not None:
                                        HTTP_SERVER.server_close()
                                except Exception:
                                    pass
                                try:
                                    root.destroy()
                                except Exception:
                                    pass
                                subprocess.Popen([sys.executable, target_path])
                                os._exit(0)

                            root.after(0, restart_app)
                        except Exception as ex:
                            root.after(0, lambda ex=ex: (
                                status_var.set("更新失敗"),
                                messagebox.showerror("更新失敗", f"下載新版時發生錯誤：\n{ex}")
                            ))

                    threading.Thread(target=dl_worker, daemon=True).start()

                root.after(0, do_update)
            except Exception as ex:
                root.after(0, lambda ex=ex: (
                    status_var.set("檢查更新失敗（請確認網路連線）"),
                    messagebox.showerror("檢查更新失敗", f"無法連線到 GitHub：\n{ex}")
                ))

        threading.Thread(target=worker, daemon=True).start()

    ttk.Button(bottom_row, text="🔄 檢查更新", command=on_check_update).pack(side="right")

    def update_log(msg: str):
        root.after(0, lambda: status_var.set(msg))

    STATE.log_callback = update_log
    root.geometry("430x435")
    root.mainloop()


if __name__ == "__main__":
    discord_status.start()
    ensure_pycaw_async()
    t = threading.Thread(target=start_server, daemon=True)
    t.start()
    run_gui()




