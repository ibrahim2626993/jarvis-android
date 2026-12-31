#!/usr/bin/env python3
"""J.A.R.V.I.S. V3 Pardus Linux Wi-Fi koprusu (sifir ek kutuphane)."""
import hmac, json, os, shutil, socket, subprocess
from http.server import BaseHTTPRequestHandler, HTTPServer

HOST = "0.0.0.0"
PORT = int(os.environ.get("JARVIS_PORT", "8765"))
TOKEN = os.environ.get("JARVIS_TOKEN", "jarvis123")

def run_first(cmds, inp=None):
    for cmd in cmds:
        if shutil.which(cmd[0]):
            subprocess.run(cmd, input=inp, check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            return True
    return False

def handle_action(action, text):
    if action == "vol_up":
        ok = run_first([["pactl", "set-sink-volume", "@DEFAULT_SINK@", "+10%"], ["amixer", "sset", "Master", "10%+"]])
        return "PC sesi artırıldı." if ok else "Ses aracı bulunamadı."
    if action == "vol_down":
        ok = run_first([["pactl", "set-sink-volume", "@DEFAULT_SINK@", "-10%"], ["amixer", "sset", "Master", "10%-"]])
        return "PC sesi azaltıldı." if ok else "Ses aracı bulunamadı."
    if action == "mute":
        ok = run_first([["pactl", "set-sink-mute", "@DEFAULT_SINK@", "toggle"], ["amixer", "sset", "Master", "toggle"]])
        return "PC ses durumu değiştirildi." if ok else "Ses aracı bulunamadı."
    if action == "play_pause":
        return "Medya oynat/duraklat gönderildi." if run_first([["playerctl", "play-pause"]]) else "playerctl kurulu değil."
    if action == "next":
        return "Sonraki parçaya geçildi." if run_first([["playerctl", "next"]]) else "playerctl kurulu değil."
    if action == "prev":
        return "Önceki parçaya dönüldü." if run_first([["playerctl", "previous"]]) else "playerctl kurulu değil."
    if action == "lock":
        ok = run_first([["loginctl", "lock-session"], ["xdg-screensaver", "lock"]])
        return "Bilgisayar ekranı kilitlendi." if ok else "Kilitleme komutu çalışmadı."
    if action == "notify":
        ok = run_first([["notify-send", "J.A.R.V.I.S.", text or "Bildirim"]])
        return "PC ekranına bildirim yollandı." if ok else "notify-send bulunamadı."
    if action == "clipboard":
        data = (text or "").encode("utf-8")
        ok = run_first([["xclip", "-selection", "clipboard"], ["xsel", "-b", "-i"]], inp=data)
        return "Metin PC panosuna kopyalandı." if ok else "xclip/xsel kurulu değil."
    if action == "open_url":
        if not (text.startswith("http://") or text.startswith("https://")):
            return "Sadece http/https linkleri açılır."
        return "Link PC tarayıcısında açıldı." if run_first([["xdg-open", text]]) else "xdg-open bulunamadı."
    if action == "status":
        return f"Pardus çevrimiçi: {socket.gethostname()}"
    return f"Bilinmeyen komut: {action}"

class Handler(BaseHTTPRequestHandler):
    def _send(self, code, obj):
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_POST(self):
        if self.path != "/cmd":
            self._send(404, {"reply": "Bulunamadi"}); return
        got = self.headers.get("X-Jarvis-Token", "")
        if not hmac.compare_digest(got, TOKEN):
            self._send(401, {"reply": "Yetkisiz"}); return
        length = int(self.headers.get("Content-Length", "0"))
        data = json.loads(self.rfile.read(length).decode("utf-8") or "{}")
        reply = handle_action(data.get("action", ""), data.get("text", ""))
        self._send(200, {"reply": reply})

    def log_message(self, fmt, *args):
        pass

if __name__ == "__main__":
    print(f"J.A.R.V.I.S. Pardus koprusu acildi: http://0.0.0.0:{PORT}  (token={TOKEN})")
    HTTPServer((HOST, PORT), Handler).serve_forever()
