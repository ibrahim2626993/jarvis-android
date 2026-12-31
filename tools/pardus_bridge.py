#!/usr/bin/env python3
"""J.A.R.V.I.S. V4 Pardus Wi-Fi Koprusu (Master-Lock HMAC, sifir ek kutuphane)."""
import argparse, base64, hashlib, hmac, json, os, re, shutil, socket, subprocess, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote

DISCOVERY_PORT = 8766
DEFAULT_PORT = int(os.environ.get("JARVIS_PORT", "8765"))
MAX_CMD = 1024 * 1024
MAX_FILE = 15 * 1024 * 1024
LOCK_PATH = os.path.expanduser("~/.jarvis_pardus_lock.json")
INVITE_FMT = "jarvis_master_invite_v4"
ALLOWED_KEYS = {"space", "Return", "Escape", "Right", "Left", "Up", "Down", "F5", "Prior", "Next"}

NONCE_LOCK = threading.Lock()
SEEN_NONCES = {}


def save_dir():
    for base in ("~/İndirilenler", "~/Downloads"):
        p = os.path.expanduser(base)
        if os.path.isdir(p):
            out = os.path.join(p, "Jarvis")
            os.makedirs(out, exist_ok=True)
            return out
    out = os.path.expanduser("~/JarvisDownloads")
    os.makedirs(out, exist_ok=True)
    return out


def run_first(cmds, inp=None):
    for cmd in cmds:
        if shutil.which(cmd[0]):
            subprocess.run(cmd, input=inp, check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            return True
    return False


def load_lock():
    if not os.path.isfile(LOCK_PATH):
        return None
    with open(LOCK_PATH, "r", encoding="utf-8") as f:
        d = json.load(f)
    if not d.get("master_id") or not d.get("secret"):
        return None
    return d


def pair_from_raw(raw_json):
    o = json.loads(raw_json.strip())
    if o.get("format") != INVITE_FMT:
        raise ValueError("Gecersiz davet formati.")
    mid = str(o.get("masterId", "")).strip()
    mname = str(o.get("masterName", "Ana Cihaz")).strip()
    sec = str(o.get("secret", "")).strip()
    exp = int(o.get("expiresAt", 0))
    if not mid or len(sec) < 16:
        raise ValueError("Davet bilgileri eksik.")
    if exp > 0 and time.time() > exp:
        raise ValueError("Davet suresi dolmus.")
    old = None
    try:
        old = load_lock()
    except Exception:
        pass
    dev_id = (old or {}).get("device_id") or ("pardus-" + os.urandom(6).hex())
    dev_name = socket.gethostname() or "Pardus"
    data = {
        "device_id": dev_id,
        "device_name": dev_name,
        "master_id": mid,
        "master_name": mname,
        "secret": sec,
    }
    with open(LOCK_PATH, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    os.chmod(LOCK_PATH, 0o600)
    return data


def verify_signed(lock, headers, body):
    mid = (headers.get("X-Jarvis-Master") or "").strip()
    ts_s = (headers.get("X-Jarvis-Ts") or "").strip()
    nonce = (headers.get("X-Jarvis-Nonce") or "").strip()
    sig = (headers.get("X-Jarvis-Sig") or "").strip().lower()
    if not hmac.compare_digest(mid, lock["master_id"]):
        return False, "Yetkisiz cihaz"
    try:
        ts = int(ts_s)
    except ValueError:
        return False, "Gecersiz zaman damgasi"
    now = int(time.time())
    if abs(now - ts) > 120:
        return False, "Istek zaman asimi"
    if len(nonce) < 8:
        return False, "Gecersiz nonce"
    bh = hashlib.sha256(body).hexdigest()
    msg = f"{ts}\n{nonce}\n{bh}".encode("utf-8")
    exp = hmac.new(lock["secret"].encode("utf-8"), msg, hashlib.sha256).hexdigest()
    if not hmac.compare_digest(sig, exp):
        return False, "Imza dogrulanamadi"
    with NONCE_LOCK:
        cutoff = now - 180
        for k in [k for k, v in SEEN_NONCES.items() if v < cutoff]:
            del SEEN_NONCES[k]
        if nonce in SEEN_NONCES:
            return False, "Tekrarlanan istek"
        SEEN_NONCES[nonce] = now
    return True, "OK"


def system_status():
    host = socket.gethostname()
    cores = os.cpu_count() or 1
    try:
        load1 = os.getloadavg()[0]
    except OSError:
        load1 = 0.0
    ram = "?"
    try:
        info = {}
        with open("/proc/meminfo", "r", encoding="utf-8") as f:
            for line in f:
                p = line.split()
                if len(p) >= 2:
                    info[p[0].rstrip(":")] = int(p[1])
        tot = info.get("MemTotal", 0)
        avail = info.get("MemAvailable", 0)
        if tot > 0:
            ram = f"{(tot - avail) / 1048576:.1f}/{tot / 1048576:.1f} GB"
    except Exception:
        pass
    du = shutil.disk_usage("/")
    disk = f"{du.free / 1073741824:.1f}/{du.total / 1073741824:.1f} GB bos"
    up = "?"
    try:
        with open("/proc/uptime", "r", encoding="utf-8") as f:
            sec = int(float(f.read().split()[0]))
        up = f"{sec // 3600}s {(sec % 3600) // 60}dk"
    except Exception:
        pass
    return f"{host} | Yuk: {load1:.2f} ({cores} cek) | RAM: {ram} | Disk: {disk} | Acik: {up}"


def take_screenshot(want_b64=False):
    out = os.path.join(save_dir(), f"ekran_{int(time.time())}.png")
    tools = [
        ["scrot", out],
        ["gnome-screenshot", "-f", out],
        ["xfce4-screenshooter", "-f", "-s", out],
        ["import", "-window", "root", out],
    ]
    for cmd in tools:
        if shutil.which(cmd[0]):
            subprocess.run(cmd, check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            if os.path.isfile(out) and os.path.getsize(out) > 0:
                res = {"reply": f"Ekran goruntusu kaydedildi: {os.path.basename(out)}"}
                if want_b64 and os.path.getsize(out) <= 1_500_000:
                    with open(out, "rb") as f:
                        res["image_b64"] = base64.b64encode(f.read()).decode("ascii")
                return res
    return {"reply": "Ekran goruntusu araci (scrot/gnome-screenshot/xfce4-screenshooter) yok."}


def handle_action(data, allow_shell):
    act = str(data.get("action", "")).strip().lower()
    txt = str(data.get("text", ""))
    if act == "status":
        return {"reply": system_status()}
    if act == "vol_up":
        ok = run_first([["wpctl", "set-volume", "@DEFAULT_AUDIO_SINK@", "5%+"], ["pactl", "set-sink-volume", "@DEFAULT_SINK@", "+10%"], ["amixer", "sset", "Master", "10%+"]])
        return {"reply": "PC sesi artirildi." if ok else "Ses araci bulunamadi."}
    if act == "vol_down":
        ok = run_first([["wpctl", "set-volume", "@DEFAULT_AUDIO_SINK@", "5%-"], ["pactl", "set-sink-volume", "@DEFAULT_SINK@", "-10%"], ["amixer", "sset", "Master", "10%-"]])
        return {"reply": "PC sesi azaltildi." if ok else "Ses araci bulunamadi."}
    if act == "mute":
        ok = run_first([["wpctl", "set-mute", "@DEFAULT_AUDIO_SINK@", "toggle"], ["pactl", "set-sink-mute", "@DEFAULT_SINK@", "toggle"], ["amixer", "sset", "Master", "toggle"]])
        return {"reply": "PC ses durumu degistirildi." if ok else "Ses araci bulunamadi."}
    if act == "play_pause":
        return {"reply": "Oynat/duraklat gonderildi." if run_first([["playerctl", "play-pause"]]) else "playerctl yok."}
    if act == "next":
        return {"reply": "Sonraki parcaya gecildi." if run_first([["playerctl", "next"]]) else "playerctl yok."}
    if act == "prev":
        return {"reply": "Onceki parcaya donuldu." if run_first([["playerctl", "previous"]]) else "playerctl yok."}
    if act == "slide_next":
        return {"reply": "Sonraki slayt." if run_first([["xdotool", "key", "Right"]]) else "xdotool yok."}
    if act == "slide_prev":
        return {"reply": "Onceki slayt." if run_first([["xdotool", "key", "Left"]]) else "xdotool yok."}
    if act == "key":
        k = txt.strip()
        if k not in ALLOWED_KEYS:
            return {"reply": "Izin verilmeyen tus."}
        return {"reply": f"Tus gonderildi: {k}" if run_first([["xdotool", "key", k]]) else "xdotool yok."}
    if act == "mouse_move":
        try:
            dx = max(-2000, min(2000, int(data.get("dx", 0))))
            dy = max(-2000, min(2000, int(data.get("dy", 0))))
        except (TypeError, ValueError):
            return {"reply": "Gecersiz koordinat."}
        return {"reply": "Imlec tasindi." if run_first([["xdotool", "mousemove_relative", "--", str(dx), str(dy)]]) else "xdotool yok."}
    if act == "mouse_click":
        btn = str(data.get("button", "1"))
        if btn not in ("1", "2", "3"):
            btn = "1"
        return {"reply": "Tiklandi." if run_first([["xdotool", "click", btn]]) else "xdotool yok."}
    if act == "screenshot":
        return take_screenshot(want_b64=(txt.strip().lower() == "b64"))
    if act == "lock":
        return {"reply": "Ekran kilitlendi." if run_first([["loginctl", "lock-session"], ["xdg-screensaver", "lock"]]) else "Kilitleme basarisiz."}
    if act in ("poweroff", "shutdown"):
        ok = run_first([["systemctl", "poweroff"]])
        return {"reply": "Bilgisayar kapatiliyor." if ok else "Kapatma komutu calismadi."}
    if act == "reboot":
        ok = run_first([["systemctl", "reboot"]])
        return {"reply": "Bilgisayar yeniden baslatiliyor." if ok else "Yeniden baslatma calismadi."}
    if act == "notify":
        return {"reply": "Bildirim yollandi." if run_first([["notify-send", "J.A.R.V.I.S.", txt or "Bildirim"]]) else "notify-send yok."}
    if act == "clipboard":
        raw = txt.encode("utf-8")
        ok = run_first([["xclip", "-selection", "clipboard"], ["xsel", "-b", "-i"], ["wl-copy"]], inp=raw)
        return {"reply": "PC panosuna kopyalandi." if ok else "xclip/xsel/wl-copy yok."}
    if act == "open_url":
        if not (txt.startswith("http://") or txt.startswith("https://")):
            return {"reply": "Sadece http/https linki acilir."}
        return {"reply": "Link acildi." if run_first([["xdg-open", txt]]) else "xdg-open yok."}
    if act == "shell":
        if not allow_shell:
            return {"reply": "Terminal komutu kapali. Kopruyu --allow-shell ile baslatin."}
        try:
            r = subprocess.run(txt, shell=True, capture_output=True, text=True, timeout=15)
            out = (r.stdout + r.stderr).strip()[:600]
            return {"reply": out or f"Cikis kodu: {r.returncode}"}
        except Exception as e:
            return {"reply": f"Komut hatasi: {e}"}
    return {"reply": f"Bilinmeyen komut: {act}"}


def udp_loop(lock, port):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("0.0.0.0", DISCOVERY_PORT))
    while True:
        try:
            data, addr = sock.recvfrom(2048)
            o = json.loads(data.decode("utf-8"))
            if o.get("op") != "probe":
                continue
            if not hmac.compare_digest(str(o.get("masterId", "")), lock["master_id"]):
                continue
            now = int(time.time())
            if abs(now - int(o.get("ts", 0))) > 120:
                continue
            nonce = str(o.get("nonce", "")).strip()
            if len(nonce) < 4:
                continue
            did, dname = lock["device_id"], lock["device_name"]
            sig_msg = f"{did}|pardus|{port}|{now}|{nonce}".encode("utf-8")
            sig = hmac.new(lock["secret"].encode("utf-8"), sig_msg, hashlib.sha256).hexdigest()
            reply = json.dumps({
                "op": "here", "id": did, "name": dname, "type": "pardus",
                "port": port, "ts": now, "nonce": nonce, "sig": sig
            }).encode("utf-8")
            sock.sendto(reply, addr)
        except Exception:
            continue


class BridgeServer(ThreadingHTTPServer):
    allow_reuse_address = True


class Handler(BaseHTTPRequestHandler):
    lock = None
    allow_shell = False

    def _send(self, code, obj):
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_POST(self):
        path = self.path.split("?", 1)[0]
        if path not in ("/cmd", "/file"):
            self._send(404, {"reply": "Bulunamadi"}); return
        if "chunked" in (self.headers.get("Transfer-Encoding") or "").lower():
            self._send(400, {"reply": "Desteklenmeyen istek"}); return
        limit = MAX_FILE if path == "/file" else MAX_CMD
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            self._send(400, {"reply": "Gecersiz boyut"}); return
        if length < 0 or length > limit:
            self._send(413, {"reply": "Boyut siniri asildi"}); return
        body = self.rfile.read(length) if length > 0 else b""
        ok, why = verify_signed(self.lock, self.headers, body)
        if not ok:
            self._send(401, {"reply": why}); return
        if path == "/file":
            raw_name = unquote(self.headers.get("X-Jarvis-Filename", "dosya.bin"))
            base = os.path.basename(raw_name.replace("\\", "/"))
            safe = re.sub(r"[^a-zA-Z0-9._\-ğüşöçıİĞÜŞÖÇ ]", "_", base).strip().lstrip(".")[:96] or "jarvis_dosya.bin"
            dst = os.path.join(save_dir(), safe)
            if os.path.exists(dst):
                stem, ext = os.path.splitext(safe)
                dst = os.path.join(save_dir(), f"{stem}_{int(time.time())}{ext}")
            with open(dst, "wb") as f:
                f.write(body)
            self._send(200, {"reply": f"Dosya kaydedildi: {os.path.basename(dst)} ({len(body) // 1024} KB)"}); return
        try:
            data = json.loads(body.decode("utf-8") or "{}")
        except Exception:
            self._send(400, {"reply": "JSON hatasi"}); return
        self._send(200, handle_action(data, self.allow_shell))

    def log_message(self, fmt, *args):
        pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=DEFAULT_PORT)
    ap.add_argument("--pair", action="store_true", help="Ana cihaz davet JSON metnini yapistir")
    ap.add_argument("--pair-file", help="Ana cihaz davet JSON dosyasi")
    ap.add_argument("--reset-lock", action="store_true", help="Master kilidini sil")
    ap.add_argument("--allow-shell", action="store_true", help="Imzali shell komutlarina izin ver")
    args = ap.parse_args()

    if args.reset_lock:
        if os.path.isfile(LOCK_PATH):
            os.remove(LOCK_PATH)
        print("Master kilidi silindi.")
        return
    if args.pair_file:
        with open(args.pair_file, "r", encoding="utf-8") as f:
            lock = pair_from_raw(f.read())
        print(f"Eslesme tamam: {lock['master_name']} ({lock['device_id']})")
        return
    if args.pair:
        raw = input("Ana cihazdan alinan davet JSON metnini yapistirin:\n")
        lock = pair_from_raw(raw)
        print(f"Eslesme tamam: {lock['master_name']} ({lock['device_id']})")
        return

    lock = load_lock()
    if not lock:
        print("Once ana cihazla eslestirin: python3 pardus_bridge.py --pair")
        return
    Handler.lock = lock
    Handler.allow_shell = args.allow_shell
    threading.Thread(target=udp_loop, args=(lock, args.port), daemon=True).start()
    print(f"J.A.R.V.I.S. V4 Pardus Koprusu: http://0.0.0.0:{args.port} (UDP {DISCOVERY_PORT})")
    print(f"Kilitli Ana Cihaz: {lock['master_name']} | shell={'ACIK' if args.allow_shell else 'kapali'}")
    try:
        BridgeServer(("0.0.0.0", args.port), Handler).serve_forever()
    except KeyboardInterrupt:
        print("\nDurduruldu.")


if __name__ == "__main__":
    main()
