#!/usr/bin/env python3
"""
Мост Telegram ↔ Minecraft через Server Control.

* весь чат/входы/выходы/смерти сервера уходят в Telegram;
* сообщения из Telegram отправляются в чат сервера;
* команды из Telegram (/cmd <команда>, /status, /players) выполняются на сервере.

Настройка:
    pip install --upgrade pip   # необязательно, зависимостей нет
    export SERVER_CONTROL_URL=http://127.0.0.1:8734
    export SERVER_CONTROL_TOKEN=...        # полный токен (нужен для команд)
    export TELEGRAM_BOT_TOKEN=123:AA...
    export TELEGRAM_CHAT_ID=-1001234567890   # ваш чат/группа
    python3 telegram_bridge.py

Внимание: бот работает, пока запущен этот процесс. На Linux без systemd
запускайте его в отдельном окне/терминале (tmux, screen).
"""

from __future__ import annotations

import json
import os
import sys
import threading
import time
import urllib.parse
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from server_control import ServerControl, ServerControlError  # noqa: E402

BOT_TOKEN = os.environ.get("TELEGRAM_BOT_TOKEN", "")
CHAT_ID = os.environ.get("TELEGRAM_CHAT_ID", "")
API_URL = os.environ.get("SERVER_CONTROL_URL", "http://127.0.0.1:8734")
API_TOKEN = os.environ.get("SERVER_CONTROL_TOKEN", "")

if not BOT_TOKEN or not CHAT_ID or not API_TOKEN:
    print("Нужны TELEGRAM_BOT_TOKEN, TELEGRAM_CHAT_ID и SERVER_CONTROL_TOKEN", file=sys.stderr)
    raise SystemExit(2)

mc = ServerControl(API_URL, API_TOKEN)
TG = f"https://api.telegram.org/bot{BOT_TOKEN}"
ALLOWED_CHATS = {str(CHAT_ID)}


def telegram(method: str, **params):
    url = f"{TG}/{method}?" + urllib.parse.urlencode(params)
    try:
        with urllib.request.urlopen(url, timeout=40) as response:
            return json.loads(response.read().decode("utf-8"))
    except Exception as error:  # noqa: BLE001
        print(f"telegram {method} failed: {error}", file=sys.stderr)
        return {}


def send(text: str):
    for chunk_start in range(0, len(text), 4000):
        telegram("sendMessage", chat_id=CHAT_ID, text=text[chunk_start:chunk_start + 4000],
                 disable_web_page_preview="true")


def server_to_telegram():
    """Живые события сервера → Telegram."""
    while True:
        try:
            for event in mc.stream(types=["chat", "join", "quit", "death"]):
                data = event.get("data") or {}
                kind = event.get("event")
                if kind == "chat":
                    send(f"💬 {data.get('player')}: {data.get('message')}")
                elif kind in ("join", "quit", "death"):
                    icon = {"join": "🟢", "quit": "🔴", "death": "💀"}.get(kind, "•")
                    send(f"{icon} {data.get('message')}")
        except Exception as error:  # noqa: BLE001
            print(f"stream: {error}; переподключение через 5с", file=sys.stderr)
            time.sleep(5)


def handle_message(text: str):
    text = text.strip()
    if not text:
        return
    if text.startswith("/cmd"):
        command = text[4:].strip()
        if not command:
            send("Использование: /cmd say привет")
            return
        result = mc.command(command)
        output = result.get("output") or []
        send("✅ " + ("\n".join(output) if output else "выполнено"))
    elif text == "/status":
        s = mc.status()
        send(
            f"TPS {s['tps']['1m']} · MSPT {s['mspt']} · "
            f"игроки {s['server']['online']}/{s['server']['maxPlayers']} · "
            f"RAM {s['memory']['usedMb']}/{s['memory']['maxMb']} МБ · {s['uptime']}"
        )
    elif text == "/players":
        players = mc.players()
        if not players:
            send("Никого нет онлайн")
        else:
            send("\n".join(f"{p['name']} — {p['ping']} мс, {p['world']}" for p in players))
    elif text.startswith("/"):
        send("Команды: /status, /players, /cmd <консольная команда>. Обычный текст уйдёт в чат.")
    else:
        mc.say(text)


def telegram_to_server():
    """Long polling Telegram → сервер."""
    offset = None
    while True:
        params = {"timeout": 30}
        if offset:
            params["offset"] = offset
        updates = telegram("getUpdates", **params).get("result", [])
        for update in updates:
            offset = update["update_id"] + 1
            message = update.get("message") or update.get("channel_post") or {}
            chat = message.get("chat") or {}
            chat_id = str(chat.get("id"))
            text = message.get("text")
            if not text:
                continue
            if chat_id not in ALLOWED_CHATS and str(message.get("from", {}).get("id")) not in ALLOWED_CHATS:
                telegram("sendMessage", chat_id=chat_id, text="Этот чат не подключён.")
                continue
            try:
                handle_message(text)
            except ServerControlError as error:
                send(f"Ошибка: {error}")
            except Exception as error:  # noqa: BLE001
                send(f"Ошибка: {error}")


if __name__ == "__main__":
    print(f"Telegram-мост запущен. API: {API_URL}", file=sys.stderr)
    send("🟢 Бот подключён к серверу Minecraft")
    threading.Thread(target=server_to_telegram, daemon=True).start()
    telegram_to_server()
