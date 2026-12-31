#!/usr/bin/env bash
set -e
echo "=== J.A.R.V.I.S. V4.2 Pardus/Linux Kurulum ==="

TARGET_USER="${SUDO_USER:-$USER}"
TARGET_HOME="$(getent passwd "$TARGET_USER" 2>/dev/null | cut -d: -f6)"
[ -n "$TARGET_HOME" ] || TARGET_HOME="$(eval echo "~$TARGET_USER")"

if command -v apt-get >/dev/null 2>&1; then
  sudo apt-get update -qq || true
  sudo apt-get install -y openssh-server xdotool scrot avahi-daemon python3 qrencode || true
fi

sudo systemctl enable --now ssh >/dev/null 2>&1 || sudo service ssh start >/dev/null 2>&1 || true
sudo systemctl enable --now avahi-daemon >/dev/null 2>&1 || true

LAN_IP="$(hostname -I 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i !~ /^127\./) {print $i; exit}}')"
[ -n "$LAN_IP" ] || LAN_IP="127.0.0.1"
HOST_SHORT="$(hostname -s 2>/dev/null || hostname)"
CALLBACK="__JARVIS_CALLBACK__"

export J_USER="$TARGET_USER" J_HOME="$TARGET_HOME" J_IP="$LAN_IP" J_HOST="${HOST_SHORT}.local" J_NAME="$HOST_SHORT" J_CB="$CALLBACK"

python3 - <<'PY'
import hmac, json, os, secrets, subprocess, time, urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer

user = os.environ["J_USER"]
home = os.environ["J_HOME"]
ip = os.environ["J_IP"]
host = os.environ["J_HOST"]
name = os.environ["J_NAME"]
cb = os.environ["J_CB"]
tok = secrets.token_hex(10)
done = {"ok": False}

payload = json.dumps({
    "v": 1, "type": "jarvis_pair", "os": "linux",
    "name": name, "host": host, "ip": ip,
    "port": 22, "pair_port": 8788, "user": user, "token": tok
}, separators=(",", ":"))

print("\n=== ESLESTIRME KAREKODU (120 sn gecerli) ===")
try:
    subprocess.run(["qrencode", "-t", "ANSIUTF8", payload], check=False)
except Exception:
    pass
print("KOD:", payload, "\n")

if cb.startswith("http"):
    try:
        req = urllib.request.Request(cb, data=payload.encode("utf-8"), headers={"Content-Type": "application/json"}, method="POST")
        urllib.request.urlopen(req, timeout=4).close()
        print("Telefona eslestirme teklifi gonderildi; Vivo Y36 ekranindan onaylayabilirsiniz.")
    except Exception:
        print("Otomatik bildirim ulasmadi; karekodu veya kodu kullanin.")

class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_POST(self):
        if self.path != "/pair":
            self.send_response(404); self.end_headers(); return
        ln = int(self.headers.get("Content-Length", "0"))
        try:
            data = json.loads(self.rfile.read(ln).decode("utf-8"))
        except Exception:
            self.send_response(400); self.end_headers(); return
        if not hmac.compare_digest(str(data.get("token", "")), tok):
            self.send_response(403); self.end_headers(); return
        pk = str(data.get("pubkey", "")).strip()
        if "\n" in pk or "\r" in pk or len(pk) > 2048 or not pk.startswith(("ssh-ed25519 ", "ssh-rsa ", "ecdsa-sha2-nistp256 ")):
            self.send_response(400); self.end_headers(); return
        ssh_dir = os.path.join(home, ".ssh")
        ak = os.path.join(ssh_dir, "authorized_keys")
        os.makedirs(ssh_dir, mode=0o700, exist_ok=True)
        existing = open(ak, "r", encoding="utf-8").read() if os.path.exists(ak) else ""
        if pk not in existing:
            with open(ak, "a", encoding="utf-8") as f:
                if existing and not existing.endswith("\n"): f.write("\n")
                f.write(pk + "\n")
        os.chmod(ssh_dir, 0o700); os.chmod(ak, 0o600)
        try:
            subprocess.run(["chown", "-R", f"{user}:{user}", ssh_dir], check=False)
        except Exception:
            pass
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(b'{"ok":true}')
        done["ok"] = True

srv = HTTPServer(("0.0.0.0", 8788), H)
srv.timeout = 2
end = time.time() + 120
while not done["ok"] and time.time() < end:
    srv.handle_request()
srv.server_close()
print("ESLESME TAMAMLANDI! Kalici SSH baglantisi hazir." if done["ok"] else "Sure doldu. Tekrar calistirabilirsiniz.")
PY
