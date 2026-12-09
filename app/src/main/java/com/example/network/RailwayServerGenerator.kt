package com.example.network

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * Generates deployable Railway Cloud Python Runner files (`railway_server.py`,
 * `requirements.txt`, `Dockerfile`) so Admin or zero-config user tokens can host
 * remote Python + `.A9X` V7 / `PYLOCK01` / `ARLOCK01` execution directly on Railway.
 */
object RailwayServerGenerator {

  const val FILE_SERVER_PY = "railway_server.py"
  const val FILE_REQUIREMENTS = "requirements.txt"
  const val FILE_DOCKERFILE = "Dockerfile"
  const val SERVER_REV = 4

  private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

  internal fun encodeBase64NoWrap(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val out = StringBuilder(((bytes.size + 2) / 3) * 4)
    var i = 0
    while (i < bytes.size) {
      val b0 = bytes[i].toInt() and 0xFF
      val hasB1 = i + 1 < bytes.size
      val hasB2 = i + 2 < bytes.size
      val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
      val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0
      val triple = (b0 shl 16) or (b1 shl 8) or b2
      out.append(B64_ALPHABET[(triple ushr 18) and 0x3F])
      out.append(B64_ALPHABET[(triple ushr 12) and 0x3F])
      out.append(if (hasB1) B64_ALPHABET[(triple ushr 6) and 0x3F] else '=')
      out.append(if (hasB2) B64_ALPHABET[triple and 0x3F] else '=')
      i += 3
    }
    return out.toString()
  }

  fun generateCompressedBootstrapB64(): String {
    val raw = generateServerPy().toByteArray(Charsets.UTF_8)
    val baos = ByteArrayOutputStream()
    GZIPOutputStream(baos).use { gz ->
      gz.write(raw)
    }
    return encodeBase64NoWrap(baos.toByteArray())
  }

  fun generateRequirementsTxt(): String = """
flask>=3.0.0
gunicorn>=21.2.0
pycryptodome>=3.20.0
requests>=2.31.0
PySocks>=1.7.1
websocket-client>=1.7.0
colorama>=0.4.6
rich>=13.7.0
beautifulsoup4>=4.12.3
httpx>=0.27.0
aiohttp>=3.9.5
telethon>=1.36.0
pyrogram>=2.0.106
cryptography>=42.0.0
""".trimIndent() + "\n"

  fun generateDockerfile(): String = """
FROM python:3.11-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1

WORKDIR /srv/runner

RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates gcc libffi-dev libssl-dev \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY railway_server.py .

EXPOSE 8080
CMD ["gunicorn", "-b", "0.0.0.0:8080", "--workers", "1", "--threads", "16", "--timeout", "0", "railway_server:app"]
""".trimIndent() + "\n"

  fun generateServerPy(): String = """
# -*- coding: utf-8 -*-
# ARIYAN GLORY PRO — Railway Cloud Execution Server
# Hosts remote Python execution, pip setup, and in-memory .A9X V7 / ARLOCK01 / PYLOCK01 unsealing.
import base64
import hashlib
import hmac as _hmac
import io
import json
import os
import queue
import re
import select
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zipfile
import zlib
from pathlib import Path

from Crypto.Cipher import AES
from flask import Flask, jsonify, request

app = Flask(__name__)

_SETUP_LOCK = threading.Lock()
_SETUP_STATE = {
    "ready": False,
    "phase": "IDLE",
    "progress": 0.0,
    "message": "Awaiting cloud environment initialization",
    "installedPackages": [],
    "error": "",
}

_SESSIONS_LOCK = threading.Lock()
_SESSIONS = {}


def _bearer_token():
    auth = request.headers.get("Authorization", "").strip()
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    return ""


def _require_auth():
    tok = _bearer_token()
    if not tok or len(tok) < 16:
        return None
    expected_shared = os.environ.get("RAILWAY_RUNNER_SHARED_SECRET", "").strip()
    if expected_shared and not _hmac.compare_digest(tok, expected_shared):
        return None
    return tok


def _whitening_stream(key_bytes: bytes, length: int) -> bytes:
    if length <= 0:
        return b""
    blocks = []
    counter = 0
    while len(blocks) * 32 < length:
        blocks.append(_hmac.new(key_bytes, counter.to_bytes(8, "big"), hashlib.sha256).digest())
        counter += 1
    return b"".join(blocks)[:length]


def _unmask_shield_key(shield_b64: str, app_key: bytes) -> str:
    if not shield_b64 or not app_key or len(app_key) != 32:
        return ""
    try:
        raw = base64.b64decode(shield_b64)
        st = _hmac.new(app_key, b"A9X_RW_SHIELD_PASS", hashlib.sha256).digest()
        out = bytes(raw[i] ^ st[i % len(st)] for i in range(len(raw)))
        return out.decode("utf-8", errors="ignore")
    except Exception:
        return ""


_STEALTH_VARS_RE = re.compile(
    r"_([0-9a-f]{4})_S1\s*=\s*['\"][0-9a-fA-F]{32}['\"][\s\S]*?"
    r"_\1_S2\s*=\s*['\"][0-9a-fA-F]{32}['\"][\s\S]*?"
    r"_\1_IV\s*=\s*['\"][0-9a-fA-F]{24}['\"][\s\S]*?"
    r"_\1_HT\s*=\s*['\"][0-9a-fA-F]{24}['\"][\s\S]*?"
    r"_\1_IT\s*=\s*\d+[\s\S]*?"
    r"_\1_BIN\s*=\s*['\"][A-Za-z0-9+/=]+['\"]"
)
_STEALTH_WAIT_RE = re.compile(r"_sl\.select\(\s*\[_sy\.stdin\]\s*,\s*\[\s*\]\s*,\s*\[\s*\]\s*,\s*3\.0\s*\)")


def _is_stealth_py_stub(text: str) -> bool:
    return bool(text and _STEALTH_VARS_RE.search(text) and _STEALTH_WAIT_RE.search(text))


def _is_a9x_v7(raw: bytes, mk: bytes) -> bool:
    if not raw or len(raw) < 53 or not mk or len(mk) != 32:
        return False
    tag = raw[:8]
    salt = raw[8:24]
    exp = _hmac.new(mk, b"A9X_HDR_V7|" + salt, hashlib.sha256).digest()[:8]
    return _hmac.compare_digest(tag, exp)


def _unlock_a9x_v7(raw: bytes, mk: bytes, now_ms: int = 0):
    if not _is_a9x_v7(raw, mk):
        return ("NOT_A9X", raw, "")
    try:
        masked_tag = raw[:8]
        salt = raw[8:24]
        iv = raw[24:36]
        whitened = raw[36:]

        aes_key = _hmac.new(mk, b"A9X_AES_V7|" + salt, hashlib.sha256).digest()
        wh_key = _hmac.new(mk, b"A9X_WH_V7|" + iv + masked_tag, hashlib.sha256).digest()
        w_stream = _whitening_stream(wh_key, len(whitened))

        gcm_out = bytearray(len(whitened))
        for i, b in enumerate(whitened):
            tweak = (i * 53 + iv[i % 12] * 7 + salt[i % 16]) & 0xFF
            rot = (b - tweak) & 0xFF
            x = ((rot >> 3) | ((rot << 5) & 0xFF)) & 0xFF
            gcm_out[i] = x ^ w_stream[i]

        ct = bytes(gcm_out[:-16])
        tag = bytes(gcm_out[-16:])
        aad = salt + masked_tag + b"A9X_V7"
        cipher = AES.new(aes_key, AES.MODE_GCM, nonce=iv)
        cipher.update(aad)
        envelope = zlib.decompress(cipher.decrypt_and_verify(ct, tag))
        first_u16 = struct.unpack(">H", envelope[:2])[0]
        if first_u16 == 0xE719:
            _created_ms, expires_ms, _days, name_len = struct.unpack(">qqIH", envelope[2:24])
            eff_now = int(now_ms) if now_ms and int(now_ms) > 0 else int(time.time() * 1000)
            if expires_ms > 0 and eff_now >= expires_ms:
                return ("EXPIRED", None, "")
            orig_name = envelope[24 : 24 + name_len].decode("utf-8", errors="replace")
            plain = envelope[24 + name_len :]
            return ("OK", plain, orig_name)
        name_len = first_u16
        orig_name = envelope[2 : 2 + name_len].decode("utf-8", errors="replace")
        plain = envelope[2 + name_len :]
        return ("OK", plain, orig_name)
    except Exception:
        return ("AUTH_ERROR", None, "")


def _unlock_pylock_script(raw: bytes, secret: str, alt_secret: str = ""):
    text = raw.decode("utf-8", errors="ignore")
    if "PYLOCK01" not in text:
        return None
    m_salt = re.search(r"SALT\s*=\s*bytes\.fromhex\(\s*[\"']([0-9a-fA-F]+)[\"']\s*\)", text)
    m_enc = re.search(r"ENCRYPTED\s*=\s*base64\.b64decode\(\s*(?:\"\"\"|'''|\"|')([A-Za-z0-9+/=\s]+)(?:\"\"\"|'''|\"|')\s*\)", text)
    if not m_salt or not m_enc:
        return None
    m_iter = re.search(r"ITERATIONS\s*=\s*(\d+)", text)
    salt = bytes.fromhex(m_salt.group(1))
    enc = base64.b64decode(re.sub(r"\s+", "", m_enc.group(1)))
    iters = int(m_iter.group(1)) if m_iter else 200000
    for pwd in [p for p in (secret, alt_secret) if p]:
        key = hashlib.pbkdf2_hmac("sha256", pwd.encode("utf-8"), salt, iters, dklen=32)
        ks = _whitening_stream(key, len(enc))
        dec = bytes(a ^ b for a, b in zip(enc, ks))
        if dec.startswith(b"PYLOCK01"):
            return zlib.decompress(dec[8:])
    raise ValueError("AUTH_ERROR")


def _unlock_arlock(raw: bytes, secret: str, alt_secret: str = ""):
    if not raw.startswith(b"ARLOCK01"):
        return None
    salt = raw[8:24]
    iters = struct.unpack(">I", raw[24:28])[0]
    iv = raw[28:40]
    name_len = struct.unpack(">H", raw[40:42])[0]
    orig_name = raw[42 : 42 + name_len].decode("utf-8", errors="replace")
    rest = raw[42 + name_len :]
    ct, tag = rest[:-16], rest[-16:]
    for pwd in [p for p in (secret, alt_secret) if p]:
        try:
            key = hashlib.pbkdf2_hmac("sha256", pwd.encode("utf-8"), salt, iters, dklen=32)
            cipher = AES.new(key, AES.MODE_GCM, nonce=iv)
            cipher.update(f"ARLOCK01|{iters}|{orig_name}".encode("utf-8"))
            plain = zlib.decompress(cipher.decrypt_and_verify(ct, tag))
            return (orig_name, plain)
        except Exception:
            continue
    return None


def _extract_zip_into(workdir: Path, zip_bytes: bytes, secret: str, shield_pwd: str, app_key: bytes, now_ms: int, depth: int = 0):
    with zipfile.ZipFile(io.BytesIO(zip_bytes)) as zf:
        pwd_candidates = [p.encode("utf-8") for p in (secret, shield_pwd) if p] + [None]
        for info in zf.infolist():
            if info.is_dir():
                continue
            rel = info.filename.replace("\\", "/").lstrip("/")
            if not rel or rel.startswith("__MACOSX/") or ".." in rel.split("/"):
                continue
            data = None
            for cand in pwd_candidates:
                try:
                    data = zf.read(info, pwd=cand)
                    break
                except Exception:
                    continue
            if data is None:
                return "AUTH_ERROR"
            out_path = workdir / rel
            out_path.parent.mkdir(parents=True, exist_ok=True)
            if _is_a9x_v7(data, app_key):
                st, dec, oname = _unlock_a9x_v7(data, app_key, now_ms)
                if st != "OK":
                    return st
                data = dec
                if oname:
                    out_path = out_path.parent / os.path.basename(oname)
            elif rel.lower().endswith(".py") and b"PYLOCK01" in data:
                data = _unlock_pylock_script(data, secret, shield_pwd) or data
            if data.startswith(b"PK\x03\x04") and depth < 2 and out_path.name.lower().endswith(".zip"):
                st_sub = _extract_zip_into(out_path.parent, data, secret, shield_pwd, app_key, now_ms, depth + 1)
                if st_sub != "OK":
                    return st_sub
                continue
            out_path.write_bytes(data)
    return "OK"


def _unpack_into_workspace(workdir: Path, payload: bytes, secret: str, shield_pwd: str, app_key: bytes, now_ms: int, orig_filename: str):
    cur = payload
    cur_name = orig_filename or "main.py"
    if _is_a9x_v7(cur, app_key):
        st, dec, oname = _unlock_a9x_v7(cur, app_key, now_ms)
        if st != "OK" or dec is None:
            return st
        cur = dec
        if oname:
            cur_name = oname
    elif cur.startswith(b"ARLOCK01"):
        res = _unlock_arlock(cur, secret, shield_pwd)
        if res is None:
            return "AUTH_ERROR"
        cur_name, cur = res

    if cur.startswith(b"PK\x03\x04"):
        return _extract_zip_into(workdir, cur, secret, shield_pwd, app_key, now_ms, 0)
    else:
        if _is_a9x_v7(cur, app_key):
            st, dec, oname = _unlock_a9x_v7(cur, app_key, now_ms)
            if st != "OK":
                return st
            cur = dec
            if oname:
                cur_name = oname
        if b"PYLOCK01" in cur:
            cur = _unlock_pylock_script(cur, secret, shield_pwd) or cur
        target = workdir / os.path.basename(cur_name or "main.py")
        target.write_bytes(cur)
    return "OK"


@app.get("/health")
def health():
    return jsonify({"ok": True, "service": "ariyan-glory-railway-runner", "ready": _SETUP_STATE["ready"], "rev": $SERVER_REV})


@app.post("/setup")
def setup_modules():
    if not _require_auth():
        return jsonify({"ok": False, "error": "Unauthorized"}), 401
    body = request.get_json(silent=True) or {}
    pkgs = body.get("packages") or []
    with _SETUP_LOCK:
        if _SETUP_STATE["ready"]:
            return jsonify({"ok": True, **_SETUP_STATE})
        if _SETUP_STATE["phase"] == "INSTALLING":
            return jsonify({"ok": True, **_SETUP_STATE})
        _SETUP_STATE.update({
            "ready": False,
            "phase": "INSTALLING",
            "progress": 0.15,
            "message": "Installing required Python modules...",
            "error": "",
        })

    def _worker(pkg_list):
        installed = []
        total = max(len(pkg_list), 1)
        for idx, pkg in enumerate(pkg_list):
            clean_pkg = str(pkg).strip()
            if not clean_pkg:
                continue
            try:
                subprocess.run(
                    [sys.executable, "-m", "pip", "install", "--no-cache-dir", "--quiet", "--disable-pip-version-check", clean_pkg],
                    check=True,
                    capture_output=True,
                    text=True,
                    timeout=180,
                )
                installed.append(clean_pkg)
            except Exception:
                pass
            with _SETUP_LOCK:
                _SETUP_STATE["progress"] = min(0.95, 0.15 + 0.80 * ((idx + 1) / total))
                _SETUP_STATE["message"] = f"Prepared {clean_pkg} ({idx + 1}/{total})"
                _SETUP_STATE["installedPackages"] = list(installed)
        with _SETUP_LOCK:
            _SETUP_STATE["ready"] = True
            _SETUP_STATE["phase"] = "READY"
            _SETUP_STATE["progress"] = 1.0
            _SETUP_STATE["message"] = "Runtime ready."

    threading.Thread(target=_worker, args=(pkgs,), daemon=True).start()
    return jsonify({"ok": True, **_SETUP_STATE})


@app.get("/setup/status")
def setup_status():
    if not _require_auth():
        return jsonify({"ok": False, "error": "Unauthorized"}), 401
    with _SETUP_LOCK:
        return jsonify({"ok": True, **_SETUP_STATE})


@app.post("/session/start")
def session_start():
    if not _require_auth():
        return jsonify({"ok": False, "status": "AUTH_ERROR", "message": "Unauthorized"}), 401
    body = request.get_json(silent=True) or {}
    sid = str(body.get("sessionId") or f"s_{int(time.time()*1000)}")
    payload_b64 = body.get("payloadB64", "")
    app_key_b64 = body.get("appKeyB64", "")
    shield_key_b64 = str(body.get("shieldKeyB64", ""))
    secret = str(body.get("secret", ""))
    now_ms = int(body.get("nowEpochMs", 0) or 0)
    orig_name = str(body.get("payloadFileName", "bundle.a9x"))
    acct_lines = body.get("accountLines") or []

    try:
        payload = base64.b64decode(payload_b64)
        app_key = base64.b64decode(app_key_b64) if app_key_b64 else b""
    except Exception:
        return jsonify({"ok": False, "status": "ERROR", "message": "Invalid base64 payload"}), 400

    shield_pwd = _unmask_shield_key(shield_key_b64, app_key)
    workdir = Path(tempfile.mkdtemp(prefix=f"ariyan_{sid}_"))
    try:
        st = _unpack_into_workspace(workdir, payload, secret, shield_pwd, app_key, now_ms, orig_name)
    except Exception:
        st = "AUTH_ERROR"

    if st != "OK":
        shutil.rmtree(workdir, ignore_errors=True)
        return jsonify({"ok": False, "status": st, "message": "Session Failed" if st == "EXPIRED" else f"Container status: {st}"}), 200

    candidates = [workdir / "main.py", workdir / "main3.py", workdir / "app.py"]
    py_files = sorted(workdir.rglob("*.py"))
    entry = next((p for p in candidates if p.exists()), py_files[0] if py_files else None)
    if entry is None:
        shutil.rmtree(workdir, ignore_errors=True)
        return jsonify({"ok": False, "status": "ERROR", "message": "No Python entry point found."}), 200

    if acct_lines:
        acct_txt = "\n".join(str(x) for x in acct_lines) + "\n"
        (workdir / "accounts.txt").write_text(acct_txt, encoding="utf-8")
        if entry.parent != workdir:
            (entry.parent / "accounts.txt").write_text(acct_txt, encoding="utf-8")

    sess = {
        "id": sid,
        "workdir": workdir,
        "lines": [],
        "running": True,
        "exitCode": None,
        "proc": None,
        "waitingInput": False,
        "waitingPrompt": "",
        "stdinQ": queue.Queue(),
        "lock": threading.Lock(),
    }

    entry_txt = ""
    try:
        entry_txt = entry.read_text(encoding="utf-8", errors="ignore")
    except Exception:
        entry_txt = ""
    eff_pwd = shield_pwd or secret
    env = {**os.environ, "PYTHONUNBUFFERED": "1", "TERM": "xterm-256color"}

    proc = subprocess.Popen(
        [sys.executable, "-u", str(entry)],
        cwd=str(entry.parent),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        bufsize=0,
        env=env,
    )
    if eff_pwd and _is_stealth_py_stub(entry_txt) and proc.stdin:
        try:
            proc.stdin.write((eff_pwd + "\n").encode("utf-8"))
            proc.stdin.flush()
        except Exception:
            pass
    sess["proc"] = proc

    def _read_stdout():
        fd = proc.stdout.fileno()
        buf = bytearray()
        last_rx = time.monotonic()

        def _push_line(txt: str):
            with sess["lock"]:
                sess["lines"].append(txt)
                low = txt.lower().strip()
                if (
                    txt.rstrip().endswith((":", "?", ">", "]"))
                    or "enter" in low
                    or "choose" in low
                    or "select" in low
                    or "input" in low
                    or "type " in low
                ):
                    sess["waitingInput"] = True
                    sess["waitingPrompt"] = txt

        try:
            while True:
                rlist, _, _ = select.select([fd], [], [], 0.12)
                if rlist:
                    try:
                        chunk = os.read(fd, 4096)
                    except OSError:
                        chunk = b""
                    if not chunk:
                        break
                    buf.extend(chunk)
                    last_rx = time.monotonic()
                    while True:
                        nl_idx = buf.find(b"\n")
                        if nl_idx == -1:
                            break
                        raw_part = bytes(buf[:nl_idx])
                        del buf[: nl_idx + 1]
                        if b"\r" in raw_part:
                            raw_part = raw_part.split(b"\r")[-1]
                        _push_line(raw_part.decode("utf-8", errors="replace"))
                else:
                    if buf and (time.monotonic() - last_rx) >= 0.12:
                        partial = bytes(buf)
                        buf.clear()
                        if b"\r" in partial:
                            partial = partial.split(b"\r")[-1]
                        txt = partial.decode("utf-8", errors="replace")
                        if txt:
                            _push_line(txt)
                            with sess["lock"]:
                                sess["waitingInput"] = True
                                sess["waitingPrompt"] = txt
            if buf:
                partial = bytes(buf)
                buf.clear()
                if b"\r" in partial:
                    partial = partial.split(b"\r")[-1]
                txt = partial.decode("utf-8", errors="replace")
                if txt:
                    _push_line(txt)
        finally:
            try:
                proc.stdout.close()
            except Exception:
                pass
            code = proc.wait()
            shutil.rmtree(workdir, ignore_errors=True)
            with sess["lock"]:
                sess["running"] = False
                sess["exitCode"] = code
                sess["waitingInput"] = False

    with _SESSIONS_LOCK:
        _SESSIONS[sid] = sess
    threading.Thread(target=_read_stdout, daemon=True).start()
    return jsonify({"ok": True, "sessionId": sid})


@app.get("/session/logs")
def session_logs():
    if not _require_auth():
        return jsonify({"ok": False}), 401
    sid = request.args.get("sessionId", "")
    after = max(0, int(request.args.get("after", 0) or 0))
    with _SESSIONS_LOCK:
        sess = _SESSIONS.get(sid)
    if not sess:
        return jsonify({"ok": False, "running": False, "exitCode": -1, "nextOffset": after, "lines": []})
    with sess["lock"]:
        new_lines = sess["lines"][after:]
        return jsonify({
            "ok": True,
            "running": sess["running"],
            "exitCode": sess["exitCode"],
            "nextOffset": after + len(new_lines),
            "lines": new_lines,
            "waitingInput": sess["waitingInput"],
            "waitingPrompt": sess["waitingPrompt"],
        })


@app.post("/session/stdin")
def session_stdin():
    if not _require_auth():
        return jsonify({"ok": False}), 401
    body = request.get_json(silent=True) or {}
    sid = str(body.get("sessionId", ""))
    cmd = str(body.get("input", ""))
    with _SESSIONS_LOCK:
        sess = _SESSIONS.get(sid)
    if not sess or not sess["running"] or not sess["proc"] or not sess["proc"].stdin:
        return jsonify({"ok": False})
    try:
        sess["proc"].stdin.write((cmd + "\n").encode("utf-8"))
        sess["proc"].stdin.flush()
        with sess["lock"]:
            sess["waitingInput"] = False
            sess["waitingPrompt"] = ""
        return jsonify({"ok": True})
    except Exception:
        return jsonify({"ok": False})


@app.post("/session/stop")
def session_stop():
    if not _require_auth():
        return jsonify({"ok": False}), 401
    body = request.get_json(silent=True) or {}
    sid = str(body.get("sessionId", ""))
    with _SESSIONS_LOCK:
        sess = _SESSIONS.pop(sid, None)
    if sess:
        proc = sess.get("proc")
        if proc:
            try:
                proc.terminate()
                proc.wait(timeout=1.5)
            except Exception:
                try:
                    proc.kill()
                    proc.wait(timeout=1.0)
                except Exception:
                    pass
        with sess["lock"]:
            sess["running"] = False
            sess["waitingInput"] = False
        wd = sess.get("workdir")
        if wd:
            shutil.rmtree(wd, ignore_errors=True)
    return jsonify({"ok": True})


@app.post("/session/delete-accounts")
def session_delete_accounts():
    if not _require_auth():
        return jsonify({"ok": False}), 401
    body = request.get_json(silent=True) or {}
    sid = str(body.get("sessionId", ""))
    with _SESSIONS_LOCK:
        sess = _SESSIONS.get(sid)
    if sess and sess.get("workdir"):
        acct = Path(sess["workdir"]) / "accounts.txt"
        if acct.exists():
            acct.unlink()
    return jsonify({"ok": True})


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8080"))
    app.run(host="0.0.0.0", port=port, threaded=True)
""".trimIndent() + "\n"
}
