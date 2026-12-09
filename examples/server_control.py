#!/usr/bin/env python3
"""
Server Control — Python-клиент и CLI для плагина Server Control (Minecraft/Paper).
Только стандартная библиотека: ничего ставить не нужно.

Использование как библиотеки:

    from server_control import ServerControl
    mc = ServerControl("http://192.168.1.50:8734", token="...")
    print(mc.status()["tps"])
    print(mc.command("list")["output"])
    for event in mc.stream(types=["chat", "join", "quit"]):
        print(event["event"], event["data"])

Как CLI:

    export SERVER_CONTROL_URL=http://192.168.1.50:8734
    export SERVER_CONTROL_TOKEN=...
    python3 server_control.py status
    python3 server_control.py players
    python3 server_control.py cmd "say привет"
    python3 server_control.py chat 30
    python3 server_control.py watch chat,join,quit
    python3 server_control.py kick Steve "АФК"
    python3 server_control.py ban Steve "Читерство"
    python3 server_control.py whitelist add Steve
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request

DEFAULT_TIMEOUT = 20


class ServerControlError(RuntimeError):
    """Ответ API с кодом ошибки."""

    def __init__(self, status: int, message: str):
        super().__init__(f"HTTP {status}: {message}")
        self.status = status
        self.message = message


class ServerControl:
    def __init__(self, base_url: str, token: str, timeout: int = DEFAULT_TIMEOUT):
        base_url = base_url.rstrip("/")
        if base_url.endswith("/api/v1"):
            base_url = base_url[: -len("/api/v1")]
        self.base_url = base_url
        self.token = token
        self.timeout = timeout

    # ------------------------------------------------------------ transport

    def _request(self, method: str, path: str, params: dict | None = None,
                 body: dict | None = None, raw: bool = False):
        url = self.base_url + "/api/v1" + path
        if params:
            clean = {k: v for k, v in params.items() if v is not None}
            if clean:
                url += "?" + urllib.parse.urlencode(clean)
        data = None
        headers = {
            "Authorization": "Bearer " + self.token,
            "Accept": "application/json",
            "User-Agent": "ServerControl-Python/1.0",
        }
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
        request = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                payload = response.read().decode("utf-8")
        except urllib.error.HTTPError as error:
            payload = error.read().decode("utf-8", "replace")
            try:
                message = json.loads(payload).get("error", payload)
            except Exception:
                message = payload or error.reason
            raise ServerControlError(error.code, str(message)) from None
        except urllib.error.URLError as error:
            raise ServerControlError(0, f"cannot reach {url}: {error.reason}") from None
        if raw:
            return payload
        return json.loads(payload) if payload else {}

    # ------------------------------------------------------------- read api

    def health(self) -> dict:
        return self._request("GET", "/health")

    def status(self) -> dict:
        return self._request("GET", "/status")

    def metrics(self, minutes: int = 60) -> dict:
        return self._request("GET", "/metrics", {"minutes": minutes})

    def players(self) -> list:
        return self._request("GET", "/players")

    def player(self, name: str) -> dict:
        return self._request("GET", "/players/" + urllib.parse.quote(name))

    def chat(self, limit: int = 100, since: int | None = None) -> dict:
        return self._request("GET", "/chat", {"limit": limit, "since": since})

    def logs(self, limit: int = 200, since: int | None = None,
             level: str | None = None, query: str | None = None) -> dict:
        return self._request("GET", "/logs",
                             {"limit": limit, "since": since, "level": level, "q": query})

    def events(self, limit: int = 100, since: int | None = None,
               types: list[str] | None = None) -> dict:
        return self._request("GET", "/events/history", {
            "limit": limit,
            "since": since,
            "types": ",".join(types) if types else None,
        })

    def worlds(self) -> list:
        return self._request("GET", "/worlds")

    def plugins(self) -> list:
        return self._request("GET", "/plugins")

    def whitelist(self) -> list:
        return self._request("GET", "/whitelist").get("items", [])

    def audit(self, limit: int = 100) -> list:
        return self._request("GET", "/audit", {"limit": limit}).get("items", [])

    # ------------------------------------------------------------ write api

    def command(self, command: str) -> dict:
        """Выполнить консольную команду, вернуть {success, command, output}."""
        return self._request("POST", "/command", body={"command": command})

    def broadcast(self, message: str) -> dict:
        return self._request("POST", "/server/broadcast", body={"message": message})

    def say(self, message: str) -> dict:
        """Сообщение в чат от имени сервера."""
        return self._request("POST", "/chat", body={"message": message})

    def message_player(self, name: str, message: str) -> dict:
        return self._request("POST", f"/players/{urllib.parse.quote(name)}/message",
                             body={"message": message})

    def kick(self, name: str, reason: str = "Kicked by operator") -> dict:
        return self._request("POST", f"/players/{urllib.parse.quote(name)}/kick",
                             body={"reason": reason})

    def ban(self, name: str, reason: str = "Banned by operator") -> dict:
        return self._request("POST", f"/players/{urllib.parse.quote(name)}/ban",
                             body={"reason": reason})

    def unban(self, name: str) -> dict:
        return self._request("POST", f"/players/{urllib.parse.quote(name)}/unban", body={})

    def op(self, name: str, value: bool = True) -> dict:
        return self._request("POST", f"/players/{urllib.parse.quote(name)}/op",
                             body={"value": value})

    def gamemode(self, name: str, mode: str) -> dict:
        return self._request("POST", f"/players/{urllib.parse.quote(name)}/gamemode",
                             body={"mode": mode})

    def give(self, name: str, item: str, amount: int = 1) -> dict:
        return self._request("POST", f"/players/{urllib.parse.quote(name)}/give",
                             body={"item": item, "amount": amount})

    def heal(self, name: str) -> dict:
        return self._request("POST", f"/players/{urllib.parse.quote(name)}/heal", body={})

    def feed(self, name: str) -> dict:
        return self._request("POST", f"/players/{urllib.parse.quote(name)}/feed", body={})

    def clear(self, name: str) -> dict:
        return self._request("POST", f"/players/{urllib.parse.quote(name)}/clear", body={})

    def teleport(self, name: str, world: str, x: float, y: float, z: float) -> dict:
        return self._request("POST", f"/players/{urllib.parse.quote(name)}/teleport",
                             body={"world": world, "x": x, "y": y, "z": z})

    def set_time(self, world: str, value: str) -> dict:
        return self._request("POST", f"/worlds/{urllib.parse.quote(world)}/time",
                             body={"value": value})

    def set_weather(self, world: str, weather: str, seconds: int = 600) -> dict:
        return self._request("POST", f"/worlds/{urllib.parse.quote(world)}/weather",
                             body={"weather": weather, "seconds": seconds})

    def set_difficulty(self, world: str, difficulty: str) -> dict:
        return self._request("POST", f"/worlds/{urllib.parse.quote(world)}/difficulty",
                             body={"difficulty": difficulty})

    def whitelist_add(self, name: str) -> dict:
        return self._request("POST", "/whitelist", body={"name": name})

    def whitelist_remove(self, name: str) -> dict:
        return self._request("DELETE", f"/whitelist/{urllib.parse.quote(name)}")

    def whitelist_enabled(self, enabled: bool) -> dict:
        return self._request("POST", "/server/whitelist", body={"enabled": enabled})

    def save(self) -> dict:
        return self._request("POST", "/server/save", body={})

    def stop(self, reason: str = "Server is shutting down") -> dict:
        return self._request("POST", "/server/stop", body={"reason": reason})

    # ------------------------------------------------------------ SSE stream

    def stream(self, types=None, timeout: int | None = None):
        """Генератор живых событий: {"event": "chat", "data": {...}}.

        Пример:
            for event in mc.stream(types=["chat", "join"]):
                print(event["event"], event["data"])
        """
        params = {"token": self.token}
        if types:
            params["types"] = ",".join(types)
        url = self.base_url + "/api/v1/events?" + urllib.parse.urlencode(params)
        request = urllib.request.Request(url, headers={"Accept": "text/event-stream"})
        with urllib.request.urlopen(request, timeout=timeout) as response:
            event_name = None
            data_lines = []
            for raw in response:
                line = raw.decode("utf-8", "replace").rstrip("\r\n")
                if line.startswith(":"):
                    continue
                if line.startswith("event:"):
                    event_name = line[6:].strip()
                elif line.startswith("data:"):
                    data_lines.append(line[5:].strip())
                elif line == "":
                    if data_lines:
                        payload = "\n".join(data_lines)
                        try:
                            parsed = json.loads(payload)
                        except json.JSONDecodeError:
                            parsed = payload
                        yield {"event": event_name or "message", "data": parsed}
                    event_name, data_lines = None, []


# ------------------------------------------------------------------ CLI


def _client() -> ServerControl:
    url = os.environ.get("SERVER_CONTROL_URL") or os.environ.get("MC_API_URL")
    token = os.environ.get("SERVER_CONTROL_TOKEN") or os.environ.get("MC_API_TOKEN")
    if not url or not token:
        print("Задайте SERVER_CONTROL_URL и SERVER_CONTROL_TOKEN в окружении.", file=sys.stderr)
        sys.exit(2)
    return ServerControl(url, token)


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Server Control CLI")
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("status", help="статус сервера")
    sub.add_parser("players", help="игроки онлайн")
    sub.add_parser("plugins", help="плагины")
    sub.add_parser("worlds", help="миры")
    sub.add_parser("whitelist", help="вайтлист")

    cmd = sub.add_parser("cmd", help="выполнить команду как консоль")
    cmd.add_argument("command", nargs="+")

    chat = sub.add_parser("chat", help="последние сообщения чата")
    chat.add_argument("count", nargs="?", type=int, default=30)

    logs = sub.add_parser("logs", help="консольные логи")
    logs.add_argument("count", nargs="?", type=int, default=100)
    logs.add_argument("--level", default=None)

    watch = sub.add_parser("watch", help="живой поток событий")
    watch.add_argument("types", nargs="?", default="chat,join,quit,death,command")

    for name, help_text, extra in (
        ("kick", "кикнуть игрока", "reason"),
        ("ban", "забанить", "reason"),
        ("message", "личное сообщение", "text"),
    ):
        p = sub.add_parser(name, help=help_text)
        p.add_argument("player")
        p.add_argument(extra, nargs="?", default=None)

    unban = sub.add_parser("unban", help="разбанить")
    unban.add_argument("player")

    op = sub.add_parser("op", help="выдать/снять OP")
    op.add_argument("player")
    op.add_argument("value", nargs="?", default="on", choices=["on", "off"])

    give = sub.add_parser("give", help="выдать предмет")
    give.add_argument("player")
    give.add_argument("item")
    give.add_argument("amount", nargs="?", type=int, default=1)

    gm = sub.add_parser("gamemode", help="сменить режим")
    gm.add_argument("player")
    gm.add_argument("mode")

    say = sub.add_parser("say", help="написать в чат от имени сервера")
    say.add_argument("text", nargs="+")

    wl = sub.add_parser("whitelist-add", help="добавить в вайтлист")
    wl.add_argument("player")

    args = parser.parse_args(argv)
    mc = _client()

    try:
        if args.command == "status":
            s = mc.status()
            print(f"Сервер:   {s['server']['version']}")
            print(f"Игроки:   {s['server']['online']}/{s['server']['maxPlayers']}")
            print(f"TPS:      {s['tps']['1m']} (5м {s['tps']['5m']}, 15м {s['tps']['15m']})")
            print(f"MSPT:     {s['mspt']} мс")
            print(f"RAM:      {s['memory']['usedMb']} / {s['memory']['maxMb']} МБ")
            print(f"Аптайм:   {s['uptime']}")
            print(f"Чат:      {len(mc.chat(1)['items'])} последних в буфере")

        elif args.command == "players":
            for p in mc.players():
                print(f"{p['name']:<16} {p['ping']:>4} мс  {p['health']:.0f} hp  "
                      f"{p['world']} {p['x']:.0f} {p['y']:.0f} {p['z']:.0f}  {p['gameMode']}")

        elif args.command == "plugins":
            for p in mc.plugins():
                print(f"{p['name']:<24} {p.get('version', ''):<12} {'on' if p['enabled'] else 'off'}")

        elif args.command == "worlds":
            for w in mc.worlds():
                print(f"{w['name']:<12} {w['environment']:<12} игроков {w['players']:>2}  "
                      f"сущностей {w['entities']:>6}  чанков {w['loadedChunks']:>5}  {w['difficulty']}")

        elif args.command == "whitelist":
            print("\n".join(mc.whitelist()) or "(пусто)")

        elif args.command == "cmd":
            result = mc.command(" ".join(args.command))
            print("\n".join(result.get("output") or []) or "(нет вывода, success=%s)" % result.get("success"))

        elif args.command == "chat":
            for item in mc.chat(args.count)["items"]:
                print(f"[{item['time'][11:19]}] {item['player']}: {item['message']}")

        elif args.command == "logs":
            for line in mc.logs(args.count, level=args.level)["items"]:
                print(f"[{line['time'][11:19]}] {line['level']:<5} {line['message']}")

        elif args.command == "watch":
            types = [t.strip() for t in args.types.split(",") if t.strip()]
            print(f"Слушаю: {', '.join(types)} (Ctrl+C для выхода)", file=sys.stderr)
            for event in mc.stream(types=types):
                print(f"{event['event']}: {json.dumps(event['data'], ensure_ascii=False)}")

        elif args.command == "kick":
            print(mc.kick(args.player, args.reason or "Kicked by operator"))
        elif args.command == "ban":
            print(mc.ban(args.player, args.reason or "Banned by operator"))
        elif args.command == "unban":
            print(mc.unban(args.player))
        elif args.command == "message":
            print(mc.message_player(args.player, args.text or "Привет!"))
        elif args.command == "op":
            print(mc.op(args.player, args.value == "on"))
        elif args.command == "give":
            print(mc.give(args.player, args.item, args.amount))
        elif args.command == "gamemode":
            print(mc.gamemode(args.player, args.mode))
        elif args.command == "say":
            print(mc.say(" ".join(args.text)))
        elif args.command == "whitelist-add":
            print(mc.whitelist_add(args.player))
        else:
            parser.print_help()
            return 2
    except ServerControlError as error:
        print(f"Ошибка: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 0
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
