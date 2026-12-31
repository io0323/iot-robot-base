"""iOS の画面からの通しの試験を動かす。`make ios-e2e` から使う。

不合格のときは部屋と本体の記録を残し、開発機の遅れが原因と記録で確かめられたときだけやり直す（OQ-27）。
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import sys
import threading
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

from fault_tests import MAX_RETRIES, host_delays, retry_note
from sim_client import (
    Failure,
    check_secrets,
    compose,
    compose_logs,
    compose_output,
    read_pairing_secret,
    read_token,
)

ROOT = Path(__file__).resolve().parent.parent
BUILD = ROOT / "app/iosApp/build"
# 5つの試験は、合わせて5分ほどで終わる
RUN_LIMIT_S = 900
HIDDEN = "<秘密の値>"
TARGET = "iosAppUITests/RobotAppTests"
# 画面に出す行。操作の細かい記録はファイルにだけ残す
SHOWN = re.compile(r"error:|Test Case .*(passed|failed)|^CASE |\*\* TEST")
# robot-api が作るトークンは43文字（32バイトの base64url）
TOKEN = re.compile(r"[A-Za-z0-9_-]{43,}")
HASHES = (
    "import sqlite3; "
    "db = sqlite3.connect('file:/var/lib/robot-base/clients.db?mode=ro', uri=True); "
    "print(*[row[0].hex() for row in db.execute('SELECT token_sha256 FROM clients')])"
)


@dataclass(frozen=True)
class Case:
    name: str
    started: datetime
    ended: datetime
    failed: bool
    fault_shown: bool


def cases(output: str) -> list[Case]:
    """試験が書いた、始まりと終わりの時刻。"""
    return [
        Case(
            name,
            datetime.fromisoformat(start),
            datetime.fromisoformat(end),
            result == "不合格",
            bool(fault),
        )
        for name, start, end, result, fault in re.findall(
            r"^CASE (\w+) (\S+) (\S+) (合格|不合格)( SENSOR_FAULT)?$", output, re.MULTILINE
        )
    ]


def confirmed_delays(case: Case, robot: list[str], room: list[str]) -> list[str]:
    """SENSOR_FAULT で不合格になり、どれも開発機の遅れと確かめられたときだけ、理由を返す。"""
    if not case.fault_shown:
        return []
    during = []
    for line in robot:
        text = line.partition("| ")[2]
        if '"safety.changed"' not in text:
            continue
        if case.started <= datetime.fromisoformat(json.loads(text)["at"]) <= case.ended:
            during.append(line)
    return host_delays(during, room)


def app_tokens(text: str, hashes: set[str]) -> int:
    """アプリに渡したトークンが、文の中に出てくる数。本体はハッシュしか持たないので、照合して数える。"""
    return sum(hashlib.sha256(word.encode()).hexdigest() in hashes for word in TOKEN.findall(text))


def save(name: str, text: str, secrets: list[str], hashes: set[str]) -> None:
    """秘密の値がないと確かめてから、自分だけが読めるファイルに残す。"""
    check_secrets({name: text}, secrets)
    if app_tokens(text, hashes):
        raise Failure(f"a token appears in {name}")
    path = BUILD / name
    path.unlink(missing_ok=True)
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT, 0o600), "w", encoding="utf-8") as file:
        file.write(text)
    print(f"記録: {path.relative_to(ROOT)}", flush=True)


def run_tests(command: list[str], only: list[str], secret: str) -> tuple[bool, str]:
    uri = f"robot-base://pair?id=robot-base-01&host=127.0.0.1&port=8080&s={secret}"
    selected = [f"-only-testing:{TARGET}/{name}" for name in only]
    process = subprocess.Popen(  # noqa: S603
        [*command, "test-without-building", *selected],
        cwd=ROOT,
        env={**os.environ, "TEST_RUNNER_ROBOT_BASE_PAIRING": uri},
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        errors="replace",
    )
    # xcodebuild は、試験を始められないまま待ち続けることがある
    limit = threading.Timer(RUN_LIMIT_S, process.kill)
    limit.start()
    lines = []
    for raw in process.stdout or ():
        line = raw.replace(secret, HIDDEN)
        lines.append(line)
        if SHOWN.search(line):
            print(line, end="", flush=True)
    code = process.wait()
    if not limit.is_alive():
        print(f"xcodebuild が {RUN_LIMIT_S} 秒で終わらないので、止めた", flush=True)
    limit.cancel()
    return code == 0, "".join(lines)


def main() -> int:
    command = sys.argv[1:]
    secret, dev_token = read_pairing_secret(), read_token()
    secrets = [secret, dev_token, hashlib.sha256(dev_token.encode()).hexdigest()]
    only = [name for name in os.environ.get("CASES", "").split() if name]
    retries: list[str] = []
    ok = False
    try:
        for attempt in range(1, MAX_RETRIES + 2):
            ok, output = run_tests(command, only, secret)
            hashes = set(compose_output("exec", "-T", "robot", "python", "-c", HASHES).split())
            suffix = "" if attempt == 1 else f"-{attempt}"
            save(f"ios-e2e{suffix}.log", output, secrets, hashes)
            if ok:
                break
            logs = compose_logs()
            save(f"ios-e2e{suffix}-simulator.log", logs, [*secrets, *hashes], hashes)
            failed = [case for case in cases(output) if case.failed]
            robot = [line for line in logs.splitlines() if line.startswith("robot")]
            room = [line for line in logs.splitlines() if line.startswith("sim")]
            reasons = {case.name: confirmed_delays(case, robot, room) for case in failed}
            for name, delays in reasons.items():
                print(
                    f"{name}：{'、'.join(delays) or '開発機の遅れとは確かめられない'}", flush=True
                )
            if not failed or not all(reasons.values()) or attempt > MAX_RETRIES:
                break
            retries += [f"{name}（{'、'.join(delays)}）" for name, delays in reasons.items()]
            only = list(reasons)
            print(f"RETRY {' '.join(only)}", flush=True)
        print(retry_note(retries))
    except Failure as error:
        print(f"不合格：{error}", file=sys.stderr)
        ok = False
    finally:
        compose("down", "--volumes")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
