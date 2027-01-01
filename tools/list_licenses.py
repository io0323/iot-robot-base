"""使っている部品のライセンスの一覧を、docs/third-party-licenses.md に書く。"""

from __future__ import annotations

import os
import re
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from importlib.metadata import distribution
from pathlib import Path
from urllib.parse import quote

import httpx
from check_vulnerabilities import python_packages

ROOT = Path(__file__).resolve().parent.parent
OUTPUT = ROOT / "docs/third-party-licenses.md"
# 部品のライセンスを答える、公開の API。POM が手元にないときに使う
DEPS_DEV = "https://api.deps.dev/v3/systems/maven/packages"
CACHE = (
    Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
)
POM = "{http://maven.apache.org/POM/4.0.0}"
# 左の言葉を含めば、右のライセンスとみなす。上から順に見る
NAMES = (
    (r"lgpl|lesser general|library general", "LGPL"),
    (r"classpath|cpe", "GPL-2.0 with Classpath Exception"),
    (r"(?<![a-z])a?gpl|general public", "GPL"),
    (r"llvm", "Apache-2.0 with LLVM Exception"),
    (r"apache|asl", "Apache-2.0"),
    (r"eclipse public|epl", "EPL"),
    (r"eclipse distribution|edl", "BSD"),
    (r"mozilla|mpl", "MPL-2.0"),
    (r"cddl", "CDDL"),
    (r"bouncy castle|(?<![a-z])mit", "MIT"),
    (r"bsd|jdom|go license", "BSD"),
    (r"isc", "ISC"),
    (r"python software|psf", "PSF-2.0"),
    (r"unicode|icu", "Unicode"),
    (r"public domain|cc0|unlicense", "パブリックドメイン相当"),
)
# MIT のアプリと一緒に配っても、アプリ全体の条件を変えないもの
PERMISSIVE = {
    "Apache-2.0",
    "Apache-2.0 with LLVM Exception",
    "MIT",
    "BSD",
    "ISC",
    "PSF-2.0",
    "Unicode",
    "パブリックドメイン相当",
}
# 部品の情報からは決まらないもの。配布元のリポジトリの LICENSE で確かめた（2026-12-31）
CONFIRMED = {
    "ch.qos.logback": "EPL、LGPL",
    "com.github.ajalt.colormath": "MIT",
    "com.sun.istack": "BSD",
    "com.sun.xml.fastinfoset": "Apache-2.0",
    "jakarta.activation": "BSD",
    "jakarta.xml.bind": "BSD",
    "junit": "EPL",
    "net.sf.jopt-simple": "MIT",
    "net.sf.kxml": "MIT",
    "org.bouncycastle": "MIT",
    "org.checkerframework": "MIT",
    "org.glassfish.jaxb": "BSD",
    "org.hamcrest": "BSD",
    "org.javassist": "MPL、LGPL、Apache-2.0",
    "org.jdom": "BSD",
    "org.jlleitschuh.gradle": "MIT",
    "org.jlleitschuh.gradle.ktlint": "MIT",
    "org.jvnet.staxex": "BSD",
}
CPP = (
    ("nlohmann/json", "3.12.0", "MIT", "motiond に入る"),
    ("toml++", "3.5.2", "MIT", "motiond に入る"),
    ("libgpiod", "2.2（Debian 13）", "LGPL-2.1-or-later", "実機用の motiond が、動的にリンクする"),
    ("VL53L1X の初期値（stm32duino/VL53L1X）", "2.0.1", "BSD-3-Clause", "motiond に入る。条件は下"),
    ("GoogleTest", "1.18.0", "BSD", "試験だけ"),
)
# setup.sh が、本体に OS のパッケージとして入れるもの。このリポジトリからは配らない
DEVICE = (
    ("Picamera2", "Raspberry Pi OS の版", "BSD-2-Clause", "カメラ"),
    ("OpenCV（python3-opencv）", "4.10（Debian 13）", "Apache-2.0", "マーカー、校正、JPEG"),
    ("python3-spidev", "3.6（Debian 13）", "MIT", "目の LED"),
    ("alsa-utils", "1.2.14（Debian 13）", "GPL-2.0", "音。`aplay` を別のプロセスで呼ぶ"),
    ("python3-segno", "1.6.6（Debian 13）", "BSD-3-Clause", "ペアリング用の QR コード"),
)
ST_NOTICE = """COPYRIGHT(c) 2018 STMicroelectronics

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:
  1. Redistributions of source code must retain the above copyright notice,
     this list of conditions and the following disclaimer.
  2. Redistributions in binary form must reproduce the above copyright notice,
     this list of conditions and the following disclaimer in the documentation
     and/or other materials provided with the distribution.
  3. Neither the name of STMicroelectronics nor the names of its contributors
     may be used to endorse or promote products derived from this software
     without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE."""


def classify(names: list[str]) -> str:
    found = []
    for name in names:
        kind = next(
            (k for pattern, k in NAMES if re.search(pattern, name.lower())), f"不明（{name}）"
        )
        found.append(kind)
    return "、".join(dict.fromkeys(found)) or "不明"


def pom(group: str, name: str, version: str) -> ET.Element | None:
    """Gradle が決めた配布元から取った POM。"""
    for cached in (CACHE / group / name / version).glob(f"*/{name}-{version}.pom"):
        return ET.parse(cached).getroot()  # noqa: S314
    return None


def published_license(module: str) -> str:
    name, _, version = module.rpartition(":")
    url = f"{DEPS_DEV}/{quote(name, safe='')}/versions/{quote(version, safe='')}"
    response = httpx.get(url, timeout=60)
    if response.status_code == httpx.codes.NOT_FOUND:
        return "不明（情報がない）"
    response.raise_for_status()
    return classify(response.json().get("licenses", []))


def maven_license(module: str) -> str:
    group, name, version = module.split(":")
    while (project := pom(group, name, version)) is not None:
        names = [
            " ".join(filter(None, (entry.findtext(f"{POM}name"), entry.findtext(f"{POM}url"))))
            for entry in project.iter(f"{POM}license")
        ]
        if names:
            return classify(names)
        # 書いていなければ、親の POM のものになる
        if (parent := project.find(f"{POM}parent")) is None:
            break
        group, name, version = (
            (parent.findtext(f"{POM}{key}") or "").strip()
            for key in ("groupId", "artifactId", "version")
        )
    found = published_license(module)
    return CONFIRMED.get(module.split(":")[0], found) if "不明" in found else found


def python_license(name: str) -> str:
    metadata = distribution(name).metadata
    if expression := metadata.get("License-Expression"):
        return classify(re.split(r"\s+(?:AND|OR)\s+", expression.replace(" WITH ", " ")))
    kinds = [c for c in metadata.get_all("Classifier") or [] if c.startswith("License ::")]
    named = [kind for kind in kinds if not kind.endswith("OSI Approved")]
    return classify(named or [(metadata.get("License") or "").partition("\n")[0]])


def table(rows: list[tuple[str, ...]]) -> list[str]:
    [head, *body] = rows
    return [
        f"| {' | '.join(head)} |",
        f"| {' | '.join('---' for _ in head)} |",
        *(f"| {' | '.join(row)} |" for row in body),
        "",
    ]


def main() -> int:
    listed: dict[str, set[str]] = defaultdict(set)
    for line in Path(sys.argv[1]).read_text(encoding="utf-8").splitlines():
        kind, module = line.split(" ")
        listed[kind].add(module)
    tools = listed["build"] - listed["app"]
    modules = sorted(listed["app"] | tools)
    with ThreadPoolExecutor(12) as pool:
        maven = dict(zip(modules, pool.map(maven_license, modules), strict=True))

    def grouped(selected: set[str]) -> list[tuple[str, ...]]:
        groups: dict[tuple[str, str], set[str]] = defaultdict(set)
        for module in selected:
            group, _, version = module.split(":")
            groups[group, maven[module]].add(version)
        return [
            (group, "、".join(sorted(versions)), kind)
            for (group, kind), versions in sorted(groups.items())
        ]

    lock = {
        name: {p.name: p.version for p in python_packages((ROOT / name).read_text("utf-8"))}
        for name in ("requirements.lock", "requirements-dev.lock")
    }
    runtime = lock["requirements.lock"]
    python = {
        name: python_license(name)
        for name in lock["requirements-dev.lock"]
        if name != "colorama"  # Windows でだけ入る
    }
    lines = [
        "# 使っている部品のライセンス",
        "",
        "`make licenses` が、部品に付いている情報から作ります。手で直しません。"
        "このリポジトリのライセンスは MIT です（[LICENSE](../LICENSE)）。",
        "",
        "## 配るアプリに入るもの（Android と iOS）",
        "",
        *table([("グループ", "版", "ライセンス"), *grouped(listed["app"])]),
        "## 本体（Python）が実行時に使うもの",
        "",
        *table(
            [("部品", "版", "ライセンス"), *((n, v, python[n]) for n, v in sorted(runtime.items()))]
        ),
        "## C++",
        "",
        *table([("部品", "版", "ライセンス", "使う所"), *CPP]),
        "### VL53L1X の初期値の条件",
        "",
        "```text",
        ST_NOTICE,
        "```",
        "",
        "## 本体の OS のパッケージから使うもの",
        "",
        *table([("部品", "版", "ライセンス", "使う所"), *DEVICE]),
        "## 開発と試験だけで使うもの（Python）",
        "",
        *table(
            [
                ("部品", "版", "ライセンス"),
                *(
                    (n, v, python[n])
                    for n, v in sorted(lock["requirements-dev.lock"].items())
                    if n not in runtime and n in python
                ),
            ]
        ),
        "## 開発と試験だけで使うもの（Gradle）",
        "",
        *table([("グループ", "版", "ライセンス"), *grouped(tools)]),
        "## シミュレーターのイメージ",
        "",
        "Debian 13 のパッケージ（Python、OpenCV とその依存など）を含みます。"
        "GPL と LGPL のものもありますが、イメージは各自が手元で作り、"
        "このリポジトリからは配りません。"
        "配るときは、イメージの中の `/usr/share/doc/*/copyright` に従う必要があります。",
        "",
    ]
    OUTPUT.write_text("\n".join(lines), encoding="utf-8")
    shipped = {m: maven[m] for m in listed["app"]} | {name: python[name] for name in runtime}
    problems = {n: k for n, k in shipped.items() if not set(k.split("、")) <= PERMISSIVE}
    unknown = {n: k for n, k in (maven | python).items() if "不明" in k}
    for name, kind in sorted((problems | unknown).items()):
        print(f"人が確かめる：{name} {kind}", file=sys.stderr)
    return 1 if problems or unknown else 0


if __name__ == "__main__":
    sys.exit(main())
