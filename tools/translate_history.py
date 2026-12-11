#!/usr/bin/env python3
"""One-command batch translation of Fluxer's cached (history) messages.

Why: Fluxer stores chat history in a local SQLite DB and renders it from
cache (gateway READY mode=cache), so history messages never pass through the
LSPosed network hook. This tool translates them at the data layer by writing
Fluxer's own translation display format into message content:

    <translated text>\n〔原文〕<original text>

The app renders that format natively (译文 + 原文), exactly like its built-in
translation feature. No re-hooking needed.

Requirements:
  - PC: python3 (stdlib only)
  - Device: adb root (`adb shell su`), device serial auto-detected if single
  - Network: api.mymemory.translated.net reachable from the PC

Usage:
  python tools/translate_history.py recent 300   # translate last 300 rows' English
  python tools/translate_history.py all           # translate all English rows (slow)
  python tools/translate_history.py --local-only  # just translate local fluxer.sqlite

The script force-stops Fluxer before touching the DB (WAL safety), then
restarts it after pushing the translated DB back.
"""
import os
import shutil
import sqlite3
import subprocess
import sys
import time
import urllib.parse
import urllib.request
import json

TARGET = 'zh-CN'
MARK = '\n〔原文〕'
PKG = 'com.fluxer'
DB_REMOTE = '/data/data/com.fluxer/app_flutter/fluxer.sqlite'
HERE = os.path.dirname(os.path.abspath(__file__))
DB_LOCAL = os.path.join(HERE, 'fluxer.sqlite')
ADB = shutil.which('adb') or 'adb'


def adb(*args, root=False, capture=False):
    cmd = [ADB]
    inner = ' '.join(args)
    if root:
        inner = f"su -c '{inner}'"
        cmd += ['shell', inner]
    else:
        cmd += list(args)
    if capture:
        return subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              text=True).stdout.strip()
    return subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode


def pick_device():
    out = adb('devices', capture=True)
    serials = []
    for line in out.splitlines():
        if line.endswith('\tdevice'):
            serials.append(line.split('\t')[0])
    if not serials:
        print('no adb device'); sys.exit(1)
    if len(serials) > 1:
        # Prefer a OnePlus/PKX (the tested device), else first.
        for s in serials:
            model = adb('-s', s, 'shell', 'getprop ro.product.model', capture=True)
            if 'PKX' in model or 'OnePlus' in model or '一加' in model:
                return s
    return serials[0]


def is_english(text):
    if not text or len(text) < 4 or MARK in text:
        return False
    letters = sum(ch.isalpha() for ch in text)
    non_ascii = sum(ord(ch) > 127 for ch in text)
    return letters >= 3 and non_ascii <= len(text) * 0.15


# Primary engine: Bilibili's free, no-key, OpenAI-compatible translation API.
# Works on CN networks with no daily quota. MyMemory is kept as a fallback.
IX_URL = 'https://index-translate.bilibili.com/v1/chat/completions'
IX_MODEL = 'Index-Translate-35B-A3B'
_last_request = [0.0]
MIN_INTERVAL = 0.7  # seconds between requests, be polite to the free service

LANG_NAMES = {
    'zh-CN': 'Simplified Chinese', 'zh-TW': 'Traditional Chinese',
    'en': 'English', 'ja': 'Japanese', 'ko': 'Korean', 'es': 'Spanish',
    'fr': 'French', 'de': 'German', 'ru': 'Russian',
}


def _throttle():
    wait = MIN_INTERVAL - (time.time() - _last_request[0])
    if wait > 0:
        time.sleep(wait)
    _last_request[0] = time.time()


def _via_index(text):
    _throttle()
    target = LANG_NAMES.get(TARGET, TARGET)
    system = ('You are a translation engine. Translate the user message into '
              + target + '. Output ONLY the translation, no explanation, no quotes, '
              'no notes. Preserve line breaks and formatting.')
    payload = {
        'model': IX_MODEL,
        'messages': [
            {'role': 'system', 'content': system},
            {'role': 'user', 'content': text[:1000]},
        ],
        'temperature': 0,
        'enable_thinking': False,
    }
    data = json.dumps(payload).encode('utf-8')
    req = urllib.request.Request(
        IX_URL, data=data,
        headers={'Content-Type': 'application/json',
                 'Authorization': 'Bearer index',
                 'User-Agent': 'Mozilla/5.0'})
    d = json.loads(urllib.request.urlopen(req, timeout=30).read().decode())
    out = d['choices'][0]['message']['content'].strip()
    if out.startswith('"') and out.endswith('"'):
        out = out[1:-1].strip()
    return out or None


def translate(text):
    # Primary: free AI translation (no quota, CN-reachable).
    try:
        out = _via_index(text)
        if out:
            return out
    except Exception:
        pass
    # Fallback: MyMemory (may be quota-limited).
    q = urllib.parse.quote(text[:500])
    url = f'https://api.mymemory.translated.net/get?q={q}&langpair=en|{TARGET}'
    for _ in range(2):
        try:
            req = urllib.request.Request(url, headers={'User-Agent': 'Mozilla/5.0'})
            d = json.loads(urllib.request.urlopen(req, timeout=15).read().decode())
            out = d.get('responseData', {}).get('translatedText', '')
            if 'MYMEMORY WARNING' in out.upper() or d.get('quotaFinished'):
                return None
            if out:
                return out
        except urllib.error.HTTPError:
            return None
        except Exception:
            time.sleep(1)
    return None


def translate_db(mode, count):
    conn = sqlite3.connect(DB_LOCAL)
    cur = conn.cursor()
    if mode == 'all':
        rows = cur.execute("select id, content from messages where content!=''").fetchall()
    else:
        rows = cur.execute("select id, content from messages where content!='' "
                           "order by timestamp desc limit ?", (count,)).fetchall()
    done = skip = fail = 0
    for mid, content in rows:
        if not is_english(content):
            skip += 1
            continue
        zh = translate(content)
        if not zh:
            fail += 1
            continue
        cur.execute('update messages set content=? where id=?',
                    (zh + MARK + content, mid))
        done += 1
        if done % 10 == 0:
            conn.commit()
        time.sleep(0.35)
    conn.commit()
    conn.close()
    print(f'translated={done} skipped={skip} failed={fail}')
    return done


def main():
    args = sys.argv[1:]
    local_only = '--local-only' in args
    args = [a for a in args if a != '--local-only']
    mode = args[0] if args else 'recent'
    count = int(args[1]) if len(args) > 1 else 300

    serial = None
    if not local_only:
        serial = pick_device()
        D = ['-s', serial]
        print(f'device={serial}')
        adb(*D, 'shell', f'am force-stop {PKG}')
        time.sleep(1)
        adb(*D, 'shell', f"su -c 'cp {DB_REMOTE} /sdcard/_f.db; "
                         f"cp {DB_REMOTE}-wal /sdcard/_f.db-wal 2>/dev/null; "
                         f"cp {DB_REMOTE}-shm /sdcard/_f.db-shm 2>/dev/null'")
        # adb pull needs plain paths
        subprocess.run([ADB, '-s', serial, 'pull', '/sdcard/_f.db', DB_LOCAL],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for ext in ('-wal', '-shm'):
            subprocess.run([ADB, '-s', serial, 'pull', f'/sdcard/_f.db{ext}', DB_LOCAL + ext],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    n = translate_db(mode, count)

    if not local_only and n > 0:
        D = ['-s', serial]
        adb(*D, 'shell', f"su -c 'rm -f {DB_REMOTE}-wal {DB_REMOTE}-shm'")
        subprocess.run([ADB, '-s', serial, 'push', DB_LOCAL, '/sdcard/_f_new.db'],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        adb(*D, 'shell', f"su -c 'cp /sdcard/_f_new.db {DB_REMOTE}; "
                         f"chown u0_a515:u0_a515 {DB_REMOTE}; chmod 600 {DB_REMOTE}'")
        adb(*D, 'shell', f'monkey -p {PKG} -c android.intent.category.LAUNCHER 1')
        print(f'pushed {n} translations back to device and restarted {PKG}')


if __name__ == '__main__':
    main()
