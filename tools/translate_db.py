#!/usr/bin/env python3
"""Batch-translate Fluxer's local message cache (fluxer.sqlite).

Writes results in Fluxer's own translation display format:
    <translated text>\n〔原文〕<original text>
into the message `content` field, so the app renders it natively with no hook.

Usage:
    python translate_db.py ids <id1> <id2> ...     # specific message ids
    python translate_db.py recent <N>              # last N English messages
    python translate_db.py all                     # all English messages
"""
import sqlite3
import sys
import time
import urllib.parse
import urllib.request
import json

DB = 'fluxer.sqlite'
TARGET = 'zh-CN'
MARK = '\n〔原文〕'


def is_english(text):
    if not text or len(text) < 4:
        return False
    letters = sum(ch.isalpha() for ch in text)
    if letters < 3:
        return False
    non_ascii = sum(ord(ch) > 127 for ch in text)
    if non_ascii > len(text) * 0.15:
        return False
    return True


def translate(text):
    q = urllib.parse.quote(text[:500])
    url = f'https://api.mymemory.translated.net/get?q={q}&langpair=en|{TARGET}'
    for attempt in range(2):
        try:
            req = urllib.request.Request(url, headers={'User-Agent': 'Mozilla/5.0'})
            raw = urllib.request.urlopen(req, timeout=15).read().decode('utf-8')
            d = json.loads(raw)
            out = d.get('responseData', {}).get('translatedText', '')
            if out and out.upper() != 'MYMEMORY WARNING':
                return out
        except Exception:
            time.sleep(1)
    return None


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else 'recent'
    conn = sqlite3.connect(DB)
    cur = conn.cursor()

    if mode == 'ids':
        ids = sys.argv[2:]
        rows = []
        for mid in ids:
            r = cur.execute('select id, content from messages where id=?', (mid,)).fetchone()
            if r:
                rows.append(r)
    elif mode == 'recent':
        n = int(sys.argv[2]) if len(sys.argv) > 2 else 10
        rows = cur.execute(
            "select id, content from messages where content!='' "
            "order by timestamp desc limit ?", (n,)).fetchall()
    elif mode == 'all':
        rows = cur.execute("select id, content from messages where content!=''").fetchall()
    else:
        print('unknown mode', mode)
        return

    done = 0
    skip = 0
    fail = 0
    for mid, content in rows:
        if not is_english(content):
            skip += 1
            continue
        if MARK in content:
            skip += 1  # already translated
            continue
        zh = translate(content)
        if not zh:
            fail += 1
            print('FAIL', mid, repr(content[:60]))
            continue
        new_content = zh + MARK + content
        cur.execute('update messages set content=? where id=?', (new_content, mid))
        done += 1
        print('OK', mid, repr(content[:45]), '->', repr(zh[:45]))
        if done % 10 == 0:
            conn.commit()
        time.sleep(0.35)  # be nice to MyMemory rate limit
    conn.commit()
    conn.close()
    print(f'DONE translated={done} skipped={skip} failed={fail}')


if __name__ == '__main__':
    main()
