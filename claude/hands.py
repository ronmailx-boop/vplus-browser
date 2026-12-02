#!/usr/bin/env python3
"""Drive the Vplus Browser on Ron's phone from a Claude Code session.

The pairing token is injected by the session's network proxy for the relay host
(saved once with request_credential), so this script only sends a dummy bearer.

Usage:  python3 hands.py <command> [args]
  status                       relay + phone state
  goto URL                     open a page and wait for it to load
  read [--max N]               page url/title, numbered interactive elements, visible text
  find TEXT                    elements whose label contains TEXT
  shot [--out FILE]            screenshot (JPEG) -> prints the saved path (open it with Read)
  click N [--js] [--confirm "question for Ron"]
  tap X Y                      tap at screenshot coordinates (from the last shot)
  type N "text" [--append] [--enter]
  select N "option"
  upload FILE [N]              put a local file into the page's file input (N = input or upload button)
  key Enter|Tab|Escape|Backspace|Up|Down|Space
  scroll [down|up|top|bottom] [--index N]
  back | forward | reload | wait [MS]
  tabs                         list tabs (index, title, url; current marked)
  tab-new [URL] | tab-switch N | tab-close N
  mode desktop|mobile          switch the site version (user agent + viewport) and reload
  textsize PERCENT             text size for the current site, 100..200 (each site remembers its own)
  fit                          zoom the page out to the screen width (a page left zoomed in shows only part of it)
  hideads | showads            hide the ads on the current page (and new ones while it stays open) / show them again
  downloads                    files the browser downloaded (newest first)
  getdownload [N] [--out FILE] copy download N (default 0 = newest) here, up to 10 MB
  paneltext PERCENT            text size while the Claude panel is open, 100..150
  info                         phone-side state: session open, extension, page script connected
  recover                      reopen the browser engine and reload the last page (blank/black page)
  js "code"                    evaluate JS in the page (returns JSON)
  say "message"                show Ron a message on the phone
  ask "question"               yes/no dialog on the phone -> approved true/false
--panel (any page command): act on the Claude Code panel instead of the current tab.
Env: VPLUS_RELAY (default https://browser-relay.vplusstudio.app)
"""
import json
import os
import ssl
import sys
import time
import base64
import urllib.request
import urllib.error

RELAY = os.environ.get("VPLUS_RELAY", "https://browser-relay.vplusstudio.app").rstrip("/")
SHOT_DIR = os.environ.get("VPLUS_SHOT_DIR", "/tmp/vplus-hands")
STATE = os.path.join(SHOT_DIR, "last-shot.json")


def ctx():
    for f in (os.environ.get("SSL_CERT_FILE"), os.environ.get("REQUESTS_CA_BUNDLE"), "/root/.ccr/ca-bundle.crt"):
        if f and os.path.exists(f):
            return ssl.create_default_context(cafile=f)
    return ssl.create_default_context()


def call(path, body=None, timeout=180):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(RELAY + path, data=data, method="POST" if body is not None else "GET")
    req.add_header("Authorization", "Bearer proxy-injects-the-real-token")
    req.add_header("Content-Type", "application/json")
    req.add_header("User-Agent", "vplus-hands/1.0")
    try:
        with urllib.request.urlopen(req, timeout=timeout, context=ctx()) as r:
            return json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        try:
            return json.loads(e.read() or b"{}") | {"http": e.code}
        except Exception:
            return {"ok": False, "error": f"HTTP {e.code}", "http": e.code}
    except Exception as e:
        return {"ok": False, "error": f"relay unreachable: {e}"}


PANEL = False


def cmd(action, **kw):
    body = {"action": action, **{k: v for k, v in kw.items() if v is not None}}
    if PANEL:
        body["target"] = "panel"
    if "confirm" in body:
        body["timeout"] = 170
    # The phone may be reconnecting for a few seconds: retry while the relay says it is not connected.
    for _ in range(6):
        res = call("/cmd", body)
        if not (isinstance(res, dict) and res.get("http") == 409 and "not connected" in str(res.get("error"))):
            return res
        time.sleep(3)
    return res


def opt(args, name, default=None, flag=False):
    if name in args:
        i = args.index(name)
        if flag:
            args.pop(i)
            return True
        val = args[i + 1]
        del args[i:i + 2]
        return val
    return False if flag else default


def show(res):
    if not isinstance(res, dict):
        print(res)
        return 1
    if res.get("ok") is False or "error" in res and "result" not in res:
        print("ERROR:", res.get("error"), f"(HTTP {res['http']})" if res.get("http") else "")
        return 1
    r = res.get("result", res)
    if "elements" in r:
        print(f"URL: {r.get('url')}\nTITLE: {r.get('title')}\nSCROLL: {r.get('scroll')}")
        if r.get("fileInputs"):
            print(f"FILE INPUTS: {r['fileInputs']} (use: upload FILE [N])")
        print()
        print("ELEMENTS:\n" + (r.get("elements") or "(none)"))
        print("\nTEXT:\n" + (r.get("text") or ""))
    elif "matches" in r:
        print(r["matches"])
    else:
        print(json.dumps(r, ensure_ascii=False, indent=1))
    return 0


def main(argv):
    if not argv or argv[0] in ("-h", "--help", "help"):
        print(__doc__)
        return 0
    global PANEL
    PANEL = opt(argv, "--panel", flag=True)
    c, args = argv[0], argv[1:]
    confirm = opt(args, "--confirm")

    if c == "status":
        return show(call("/status"))
    if c == "goto":
        url = args[0]
        if "://" not in url:
            url = "https://" + url
        return show(cmd("goto", url=url))
    if c == "read":
        return show(cmd("read", maxText=int(opt(args, "--max", 6000))))
    if c == "find":
        return show(cmd("find", query=" ".join(args)))
    if c == "shot":
        out = opt(args, "--out")
        res = cmd("shot", maxWidth=int(opt(args, "--width", 720)))
        r = res.get("result") if isinstance(res, dict) else None
        if not r or "image" not in r:
            return show(res)
        os.makedirs(SHOT_DIR, exist_ok=True)
        out = out or os.path.join(SHOT_DIR, f"shot-{int(time.time())}.jpg")
        with open(out, "wb") as f:
            f.write(base64.b64decode(r["image"]))
        with open(STATE, "w") as f:
            json.dump({"scale": r.get("scale", 1)}, f)
        print(f"saved {out} ({r['width']}x{r['height']})  url={r.get('url')}  title={r.get('title')}")
        return 0
    if c == "click":
        js = opt(args, "--js", flag=True)
        return show(cmd("click", index=int(args[0]), js=js or None, confirm=confirm or None))
    if c == "tap":
        scale = 1
        if os.path.exists(STATE):
            scale = json.load(open(STATE)).get("scale", 1)
        return show(cmd("tap", x=float(args[0]), y=float(args[1]), scale=scale, confirm=confirm or None))
    if c == "type":
        append = opt(args, "--append", flag=True)
        enter = opt(args, "--enter", flag=True)
        return show(cmd("type", index=int(args[0]), text=args[1], append=append, enter=enter, confirm=confirm or None))
    if c == "upload":
        import mimetypes
        path = args[0]
        size = os.path.getsize(path)
        if size > 10 * 1024 * 1024:
            print("ERROR: file is larger than 10 MB")
            return 1
        with open(path, "rb") as f:
            data = base64.b64encode(f.read()).decode()
        mime = mimetypes.guess_type(path)[0] or "application/octet-stream"
        return show(cmd("upload", name=os.path.basename(path), mime=mime, data=data,
                        index=int(args[1]) if len(args) > 1 else None, confirm=confirm or None))
    if c == "select":
        return show(cmd("select", index=int(args[0]), option=args[1], confirm=confirm or None))
    if c == "key":
        return show(cmd("key", key=args[0] if args else "Enter", confirm=confirm or None))
    if c == "scroll":
        idx = opt(args, "--index")
        return show(cmd("scroll", dir=args[0] if args else "down", index=int(idx) if idx else None))
    if c == "tabs":
        return show(cmd("tabs"))
    if c == "tab-new":
        return show(cmd("tab_new", url=args[0] if args else None))
    if c in ("tab-switch", "tab-close"):
        return show(cmd(c.replace("-", "_"), index=int(args[0]), confirm=confirm or None))
    if c == "mode":
        return show(cmd("mode", mode=args[0]))
    if c == "fit":
        return show(cmd("fit"))
    if c in ("zoom", "textsize"):
        return show(cmd("textsize", percent=int(args[0])))
    if c in ("hideads", "showads"):
        return show(cmd(c))
    if c == "downloads":
        return show(cmd("downloads"))
    if c == "getdownload":
        out = opt(args, "--out")
        res = cmd("getdownload", index=int(args[0]) if args else 0)
        r = res.get("result") if isinstance(res, dict) else None
        if not r or "data" not in r:
            return show(res)
        os.makedirs(SHOT_DIR, exist_ok=True)
        out = out or os.path.join(SHOT_DIR, os.path.basename(r["name"]))
        with open(out, "wb") as f:
            f.write(base64.b64decode(r["data"]))
        print(f"saved {out} ({r['mime']})")
        return 0
    if c == "paneltext":
        return show(cmd("paneltext", percent=int(args[0])))
    if c == "info":
        return show(cmd("status"))
    if c in ("back", "forward", "reload", "recover"):
        return show(cmd(c))
    if c == "wait":
        return show(cmd("wait", ms=int(args[0]) if args else 1500))
    if c == "js":
        return show(cmd("js", code=args[0], confirm=confirm or None))
    if c == "say":
        return show(cmd("say", text=" ".join(args)))
    if c == "ask":
        return show(call("/cmd", {"action": "ask", "text": " ".join(args), "timeout": 170}))
    print("unknown command; run with --help")
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
