#!/usr/bin/env python3
"""Live translator server for the Mac mini.

The Android helper app POSTs chat messages here; we translate them with a
local Ollama model, keeping a short per-chat history so tone, slang and
gendered forms carry across messages.

Stdlib only. Configure with server/config.json (see config.example.json).
"""

import json
import re
import threading
import time
import urllib.request
from collections import OrderedDict
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

CONFIG_PATH = Path(__file__).with_name("config.json")
DEFAULTS = {
    "host": "0.0.0.0",
    "port": 8787,
    "token": "",
    "model": "gemma4:12b",
    "ollama_url": "http://127.0.0.1:11434",
    "my_name": "",
    "my_gender": "",      # "male" / "female" / "" — used for Ukrainian verb endings in replies
    "their_gender": "",   # default for the other person, if known
}


def load_config():
    cfg = dict(DEFAULTS)
    if CONFIG_PATH.exists():
        cfg.update(json.loads(CONFIG_PATH.read_text()))
    return cfg


CFG = load_config()
CACHE_PATH = Path(__file__).with_name("cache.json")
HISTORY = {}                     # chat -> list of (speaker, ukrainian, english), chronological
CACHE = OrderedDict()            # "chat|direction|from_me|text" -> translation
CACHE_MAX = 5000
HIST_MAX = 24                    # when exceeded, drop to HIST_KEEP in one go so the prompt
HIST_KEEP = 12                   # prefix (and Ollama's KV cache) stays stable between trims


class PriorityLock:
    """One generation at a time (one model, one GPU). Replies you're waiting on (priority 0)
    jump ahead of a backlog of incoming translations (priority 1)."""

    def __init__(self):
        self.cv = threading.Condition()
        self.busy = False
        self.waiting = [0, 0]

    def acquire(self, prio):
        with self.cv:
            self.waiting[prio] += 1
            while self.busy or (prio == 1 and self.waiting[0]):
                self.cv.wait()
            self.waiting[prio] -= 1
            self.busy = True

    def release(self):
        with self.cv:
            self.busy = False
            self.cv.notify_all()


GPU = PriorityLock()


def log(*args):
    print(time.strftime("%H:%M:%S"), *args, flush=True)


def load_cache():
    try:
        CACHE.update(json.loads(CACHE_PATH.read_text()))
        log(f"loaded {len(CACHE)} cached translations")
    except FileNotFoundError:
        pass
    except Exception as e:
        log("cache load failed:", repr(e))


def save_cache():
    tmp = CACHE_PATH.with_suffix(".tmp")
    tmp.write_text(json.dumps(CACHE, ensure_ascii=False))
    tmp.replace(CACHE_PATH)


def ollama_chat(system, user):
    body = {
        "model": CFG["model"],
        "stream": False,
        "think": False,
        "keep_alive": -1,
        "options": {"temperature": 0.2, "num_ctx": 4096},
        "messages": [
            {"role": "system", "content": system},
            {"role": "user", "content": user},
        ],
    }
    req = urllib.request.Request(
        CFG["ollama_url"] + "/api/chat",
        data=json.dumps(body).encode(),
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=120) as resp:
        return json.load(resp)["message"]["content"]


def clean(text):
    text = text.strip()
    text = re.sub(r"^(translation|english|ukrainian)\s*:\s*", "", text, flags=re.I)
    if len(text) >= 2 and text[0] == text[-1] and text[0] in "\"'«":
        text = text[1:-1].strip()
    if text.startswith("«") and text.endswith("»"):
        text = text[1:-1].strip()
    return text


def system_prompt(chat):
    """Identical for both directions and every message in a chat, so Ollama reuses its KV cache."""
    me = CFG["my_name"] or "Me"
    them = chat
    who = f"{me} ({CFG['my_gender']})" if CFG["my_gender"] else me
    if CFG["their_gender"]:
        them = f"{chat} ({CFG['their_gender']})"
    gender = (
        f"{me} is {CFG['my_gender']}: in Ukrainian, use matching verb and adjective endings for him. "
        if CFG["my_gender"] else ""
    )
    return (
        f"You are the translator inside a private text-message chat between {who}, who writes "
        f"English, and {them}, who writes Ukrainian.\n"
        "- Ukrainian -> English: natural, casual English the way a native speaker texts. Keep tone, "
        "warmth, slang, jokes and emoji. Ukrainian verb endings reveal the speaker's gender; keep it "
        "consistent. If a message is already English, return it unchanged.\n"
        "- English -> Ukrainian: natural, warm, conversational Ukrainian as a native speaker texts "
        f"someone close, informal 'ти'. {gender}Keep exactly the emoji written; never add emoji or "
        "change meaning.\n"
        "Use the conversation for pronouns, gender and references. Output ONLY the translation."
    )


def transcript(chat):
    me = CFG["my_name"] or "Me"
    lines = []
    for speaker, uk, en in HISTORY.get(chat, ()):
        lines.append(f"{me if speaker == 'me' else chat}: {uk}\n  = {en}")
    return "\n".join(lines) or "(none yet)"


def translate(chat, text, direction, from_me):
    me = CFG["my_name"] or "Me"
    if direction == "to_en":
        task = f"Translate this new message from {me if from_me else chat} into English:\n{text}"
    else:
        task = f"{me} wants to send this. Translate it into Ukrainian:\n{text}"
    # Stable prefix first (system + transcript), the one changing line last.
    user = f"Conversation so far:\n{transcript(chat)}\n\n{task}"
    return clean(ollama_chat(system_prompt(chat), user))


def remember(chat, speaker, uk, en):
    hist = HISTORY.setdefault(chat, [])
    if any(h[1] == uk for h in hist):
        return
    hist.append((speaker, uk, en))
    if len(hist) > HIST_MAX:
        del hist[:-HIST_KEEP]


def handle_translate(payload):
    chat = (payload.get("chat") or "Them").strip()[:80]
    text = (payload.get("text") or "").strip()
    direction = payload.get("direction", "to_en")
    from_me = bool(payload.get("from_me"))
    known = (payload.get("english") or "").strip()
    if not text:
        return {"translation": ""}
    if direction not in ("to_en", "to_uk"):
        raise ValueError("direction must be to_en or to_uk")

    key = f"{chat}|{direction}|{int(from_me)}|{text}"
    if direction == "to_en" and known:
        # The phone already knows the English (you typed it before → UK): just record it.
        remember(chat, "me" if from_me else "them", text, known)
        CACHE[key] = known
        return {"translation": known, "cached": True}
    if key in CACHE:
        CACHE.move_to_end(key)
        if direction == "to_en":
            remember(chat, "me" if from_me else "them", text, CACHE[key])
        return {"translation": CACHE[key], "cached": True}

    GPU.acquire(0 if direction == "to_uk" else 1)
    try:
        if key in CACHE:
            return {"translation": CACHE[key], "cached": True}
        t0 = time.time()
        out = translate(chat, text, direction, from_me)
        if direction == "to_en":
            remember(chat, "me" if from_me else "them", text, out)
        # to_uk is a draft — it joins the history when it shows up as a sent bubble.
        took = time.time() - t0
        CACHE[key] = out
        if len(CACHE) > CACHE_MAX:
            CACHE.popitem(last=False)
        save_cache()
    finally:
        GPU.release()

    log(f"{direction} [{chat}{' me' if from_me else ''}] {took:.1f}s  {text[:60]!r} -> {out[:60]!r}")
    return {"translation": out, "seconds": round(took, 2)}


class Handler(BaseHTTPRequestHandler):
    server_version = "translator/1"

    def _send(self, code, obj):
        data = json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _authed(self):
        return not CFG["token"] or self.headers.get("X-Token") == CFG["token"]

    def do_GET(self):
        if self.path == "/health":
            if not self._authed():
                return self._send(401, {"error": "bad token"})
            return self._send(200, {"ok": True, "model": CFG["model"]})
        self._send(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/translate":
            return self._send(404, {"error": "not found"})
        if not self._authed():
            return self._send(401, {"error": "bad token"})
        try:
            length = int(self.headers.get("Content-Length", 0))
            payload = json.loads(self.rfile.read(length) or b"{}")
            self._send(200, handle_translate(payload))
        except ValueError as e:
            self._send(400, {"error": str(e)})
        except Exception as e:  # Ollama down, timeout, etc.
            log("error:", repr(e))
            self._send(502, {"error": str(e)})

    def log_message(self, fmt, *args):
        pass


def warm_up():
    try:
        ollama_chat("Reply with OK.", "OK")
        log(f"model {CFG['model']} loaded")
    except Exception as e:
        log("warm-up failed (is Ollama running?):", repr(e))


if __name__ == "__main__":
    if not CFG["token"]:
        log("WARNING: no token set in config.json — anyone on the tailnet can use this")
    load_cache()
    threading.Thread(target=warm_up, daemon=True).start()
    srv = ThreadingHTTPServer((CFG["host"], CFG["port"]), Handler)
    log(f"listening on {CFG['host']}:{CFG['port']}")
    srv.serve_forever()
