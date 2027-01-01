"""ペアリング用の QR コードを、端末に表示する。画像のファイルは作らない。"""

import argparse
import socket
import tomllib
from pathlib import Path
from urllib.parse import urlencode

import segno
from robot_base_common.constants import Protocol

CONFIG = Path(__file__).resolve().parent.parent / "robot/deploy/robot.toml"


def pairing_uri(robot_id: str, host: str, secret: str) -> str:
    query = urlencode({"id": robot_id, "host": host, "port": Protocol.PORT, "s": secret})
    return f"robot-base://pair?{query}"


def lan_address() -> str:
    """この機械の LAN のアドレス。UDP の connect は、相手に何も送らない。"""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
        probe.connect(("192.0.2.1", 9))
        return str(probe.getsockname()[0])


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--secret-file", type=Path, required=True)
    parser.add_argument("--host")
    parser.add_argument("--config", type=Path, default=CONFIG)
    options = parser.parse_args()
    robot_id = tomllib.loads(options.config.read_text(encoding="utf-8"))["robot"]["id"]
    host = options.host or lan_address()
    secret = options.secret_file.read_text(encoding="utf-8").strip()
    # 秘密の値そのものは、文字では出さない
    print(f"id: {robot_id}\nhost: {host}\nport: {Protocol.PORT}")
    segno.make(pairing_uri(robot_id, host, secret), error="m").terminal(compact=True)


if __name__ == "__main__":
    main()
