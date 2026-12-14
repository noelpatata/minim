# Minim helper: the only Python left in Minim. The Rust app starts it on demand and it exits when idle.
#   python minim_helper.py resolve        stdin: one videoId per line -> stdout: one JSON line per id
#   python minim_helper.py signin         Brave sign-in; stdout: {"say": ...} lines, then {"ok": true} / {"error": ...}
#   python minim_helper.py paste          stdin: copied request headers or a bare cookie -> browser.json
import os, sys, json, time, re, threading, queue, subprocess, gc

APP = "Minim"
HERE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(os.environ.get("LOCALAPPDATA", HERE), APP)
AUTH = os.path.join(DATA, "browser.json")
LOGIN_PROFILE = os.path.join(DATA, "login-profile")
NOWIN = 0x08000000
os.makedirs(DATA, exist_ok=True)


def out(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()


# ---------------------------------------------------------------- stream links (yt-dlp)
def resolve_loop():
    lines = queue.Queue()

    def reader():
        for line in sys.stdin:
            lines.put(line.strip())
        lines.put(None)

    threading.Thread(target=reader, daemon=True).start()
    # yt-dlp needs a JS runtime (Node). Portable builds carry one in ./node; use it if present.
    node_dir = os.path.join(HERE, "node")
    if os.path.isdir(node_dir):
        os.environ["PATH"] = node_dir + os.pathsep + os.environ.get("PATH", "")
    import yt_dlp
    opts = {"quiet": True, "no_warnings": True, "noplaylist": True, "skip_download": True,
            "format": "bestaudio[acodec=opus]/bestaudio/best", "js_runtimes": {"node": {}},
            "socket_timeout": 15, "cachedir": os.path.join(DATA, "ytdlp-cache")}
    cl = os.environ.get("MINIM_CLIENTS")
    if cl:
        opts["extractor_args"] = {"youtube": {"player_client": cl.split(",")}}
    ydl = yt_dlp.YoutubeDL(opts)
    out({"ready": True})
    while True:
        try:
            vid = lines.get(timeout=float(os.environ.get("MINIM_HELPER_IDLE", "150")))
        except queue.Empty:
            return                      # idle: free the RAM, Minim starts a new one when it needs it
        if vid is None:
            return
        if not vid:
            continue
        t = time.time()
        try:
            info = ydl.extract_info("https://music.youtube.com/watch?v=" + vid, download=False)
            url = info["url"]
            m = re.search(r"[?&]expire=(\d+)", url)
            out({"vid": vid, "url": url, "headers": info.get("http_headers") or {},
                 "secs": info.get("duration"), "fmt": info.get("format_id"),
                 "expire": int(m.group(1)) if m else int(time.time()) + 3600,
                 # YouTube refuses (403) a fresh stream link for a few seconds after issuing it
                 "avail": info.get("available_at") or 0, "took": round(time.time() - t, 1)})
        except Exception as e:
            out({"vid": vid, "error": str(e)[:400]})
        info = None
        gc.collect()


# ---------------------------------------------------------------- auth file
# Fallback only: Minim normally sends the exact user agent of the Brave that signed in.
DEFAULT_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"


def write_auth_from_cookie(cookie, authuser="0", ua=None):
    cookie = cookie.strip().strip(";")
    if "SAPISID" not in cookie:
        raise ValueError("That cookie has no SAPISID / __Secure-3PAPISID: not a signed-in YouTube cookie.")
    hdr = {
        "accept": "*/*", "accept-language": "en-US,en;q=0.9", "content-type": "application/json",
        "authorization": "SAPISIDHASH 0_0", "cookie": cookie, "origin": "https://music.youtube.com",
        "x-origin": "https://music.youtube.com", "x-goog-authuser": str(authuser),
        "user-agent": ua or DEFAULT_UA,
    }
    if "__Secure-3PAPISID" not in cookie:
        m = re.search(r"(?:^|;\s*)SAPISID=([^;]+)", cookie)
        if m:
            hdr["cookie"] = cookie + "; __Secure-3PAPISID=" + m.group(1)
    with open(AUTH, "w", encoding="utf-8") as f:
        json.dump(hdr, f, indent=1)


def write_auth_from_text(text):
    """Accepts raw request headers copied from DevTools, or a bare cookie string."""
    t = text.strip()
    if re.search(r"(?im)^\s*cookie\s*:", t) or "\ncookie\n" in t.lower():
        from ytmusicapi import setup_browser
        if not re.search(r"(?im)^x-goog-authuser", t):
            t += "\nx-goog-authuser: 0"
        setup_browser(AUTH, headers_raw=t)
        with open(AUTH, encoding="utf-8") as f:
            h = json.load(f)
        if "authorization" not in {k.lower() for k in h}:
            h["authorization"] = "SAPISIDHASH 0_0"
            with open(AUTH, "w", encoding="utf-8") as f:
                json.dump(h, f, indent=1)
    else:
        write_auth_from_cookie(t)


# ---------------------------------------------------------------- Brave sign-in (own profile, never his normal Brave)
def find_brave():
    for v in ("PROGRAMFILES", "PROGRAMFILES(X86)", "LOCALAPPDATA"):
        c = os.path.join(os.environ.get(v, ""), r"BraveSoftware\Brave-Browser\Application\brave.exe")
        if os.path.exists(c):
            return c
    return None


def close_login_brave():
    """Close any Brave still running on Minim's own login profile (never his normal Brave)."""
    try:
        pids = subprocess.run(["powershell", "-NoProfile", "-Command",
                               "Get-CimInstance Win32_Process -Filter \"Name='brave.exe'\" | "
                               "Where-Object { $_.CommandLine -like '*Minim\\login-profile*' } | "
                               "ForEach-Object { $_.ProcessId }"],
                              capture_output=True, text=True, creationflags=NOWIN, timeout=20).stdout.split()
        for pid in pids:
            subprocess.run(["taskkill", "/PID", pid, "/T"], capture_output=True, creationflags=NOWIN)
        if pids:
            time.sleep(2)
    except Exception:
        pass


def login_brave_running():
    """True while a Brave on Minim's login profile is open: it holds <profile>\\lockfile locked."""
    lf = os.path.join(LOGIN_PROFILE, "lockfile")
    if not os.path.exists(lf):
        return False
    try:
        with open(lf, "a"):
            return False
    except OSError:
        return True


def brave_login(brave):
    """Plain Brave window (Google refuses to sign in a browser with remote debugging on). He signs in and closes
    it; then the same profile opens headless on about:blank, the YouTube cookies are read and wiped from it."""
    os.makedirs(LOGIN_PROFILE, exist_ok=True)
    close_login_brave()
    subprocess.Popen([brave, f"--user-data-dir={LOGIN_PROFILE}", "--no-first-run", "--no-default-browser-check",
                      "--disable-features=EnableBoundSessionCredentials,DeviceBoundSessions",
                      "--new-window", "https://accounts.google.com/ServiceLogin?service=youtube&passive=true"
                      "&continue=https%3A%2F%2Fmusic.youtube.com%2F"])
    t0 = time.time()
    while not login_brave_running():
        if time.time() - t0 > 30:
            raise RuntimeError("Brave didn't start")
        time.sleep(0.3)
    out({"say": "Sign in to Google in the Brave window. When YouTube Music has loaded, close that Brave window."})
    while login_brave_running():
        if time.time() - t0 > 1800:
            close_login_brave()
            raise RuntimeError("Timed out waiting for the sign-in")
        time.sleep(1)
    time.sleep(1)
    out({"say": "Reading the session…"})
    return read_login_cookies(brave)


def read_login_cookies(brave):
    from websockets.sync.client import connect
    port_file = os.path.join(LOGIN_PROFILE, "DevToolsActivePort")
    try:
        os.remove(port_file)
    except OSError:
        pass
    subprocess.Popen([brave, f"--user-data-dir={LOGIN_PROFILE}", "--headless=new", "--remote-debugging-port=0",
                      "--no-first-run", "--no-default-browser-check",
                      "--disable-features=EnableBoundSessionCredentials,DeviceBoundSessions", "about:blank"],
                     creationflags=NOWIN)
    ok = False
    try:
        for _ in range(200):
            if os.path.exists(port_file):
                lines = open(port_file).read().split()
                if len(lines) >= 2:
                    break
            time.sleep(0.15)
        else:
            raise RuntimeError("Brave didn't start (DevTools port missing)")
        with connect(f"ws://127.0.0.1:{lines[0]}{lines[1]}", max_size=None, open_timeout=10) as ws:
            n = [0]

            def cmd(method, **params):
                n[0] += 1
                ws.send(json.dumps({"id": n[0], "method": method, "params": params}))
                while True:
                    msg = json.loads(ws.recv(timeout=15))
                    if msg.get("id") == n[0]:
                        return msg.get("result", {})
            yt = {c["name"]: c["value"] for c in cmd("Storage.getCookies").get("cookies", [])
                  if c.get("domain", "").endswith("youtube.com")}
            ua = (cmd("Browser.getVersion").get("userAgent") or "").replace("HeadlessChrome", "Chrome") or None
            ok = "__Secure-3PAPISID" in yt and ("LOGIN_INFO" in yt or "SID" in yt)
            if ok:
                cmd("Storage.clearCookies")     # the session lives only in Minim from now on
            try:
                ws.send(json.dumps({"id": 9999, "method": "Browser.close"}))
            except Exception:
                pass
    finally:
        for _ in range(30):
            if not login_brave_running():
                break
            time.sleep(0.2)
        else:
            close_login_brave()
    if not ok:
        raise RuntimeError("No YouTube sign-in found. Sign in, wait until YouTube Music has loaded, then close Brave.")
    return "; ".join(f"{k}={v}" for k, v in yt.items()), ua


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else ""
    if mode == "resolve":
        resolve_loop()
        return
    try:
        if mode == "signin":
            brave = find_brave()
            if not brave:
                raise RuntimeError("Brave is not installed")
            cookie, ua = brave_login(brave)
            write_auth_from_cookie(cookie, ua=ua)
        elif mode == "paste":
            write_auth_from_text(sys.stdin.read())
        else:
            raise RuntimeError("unknown mode " + mode)
        out({"ok": True})
    except Exception as e:
        out({"error": str(e)[:300]})


if __name__ == "__main__":
    main()
