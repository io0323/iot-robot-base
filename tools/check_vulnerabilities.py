"""依存部品の既知の脆弱性を、OSV のデータベースで調べる（OQ-37）。

外へ送るのは、部品の名前と版だけにする。
"""

from __future__ import annotations

import argparse
import re
import sys
import tomllib
from collections.abc import Iterable, Iterator
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from datetime import UTC, date, datetime
from pathlib import Path
from typing import Any

import httpx
from cvss import CVSS2, CVSS3, CVSS4

ROOT = Path(__file__).resolve().parent.parent
OSV = "https://api.osv.dev/v1"
EXCEPTIONS = ROOT / "tools/vulnerability-exceptions.toml"
# 1回の問い合わせに入れられる数の上限（OSV の決まり）
BATCH = 1000
HIGH = 7.0
LABELS = {"CRITICAL": 9.0, "HIGH": 7.0, "MODERATE": 4.0, "MEDIUM": 4.0, "LOW": 0.1}
ACTIONS = "GitHub Actions"

type Json = dict[str, Any]


class CheckError(Exception):
    """調べられなかった。0件とは区別して、失敗にする。"""


@dataclass(frozen=True, order=True)
class Package:
    ecosystem: str
    name: str
    version: str

    def __str__(self) -> str:
        return f"{self.ecosystem} {self.name} {self.version}"


@dataclass
class Finding:
    package: Package
    ids: set[str]
    score: float | None
    fixed: list[str]
    summary: str

    @property
    def level(self) -> str:
        if self.score is None:
            return "不明"
        if self.score >= 9.0:
            return "重大"
        return "高" if self.score >= HIGH else "中" if self.score >= 4.0 else "低"

    @property
    def blocking(self) -> bool:
        return self.score is not None and self.score >= HIGH and bool(self.fixed)

    def __str__(self) -> str:
        fixed = f"直した版 {'、'.join(self.fixed)}" if self.fixed else "直した版なし"
        ids = "、".join(sorted(self.ids))
        return f"[{self.level}] {self.package}：{ids}（{fixed}）{self.summary}"


@dataclass(frozen=True)
class Waiver:
    id: str
    package: str
    reason: str
    review_by: date


@dataclass
class Verdict:
    failures: list[str] = field(default_factory=list)
    notes: list[str] = field(default_factory=list)


# ---- 部品の一覧


def python_packages(lock: str) -> Iterator[Package]:
    for name, version in re.findall(r"^([A-Za-z0-9_.-]+)==([^\s;]+)", lock, re.MULTILINE):
        yield Package("PyPI", name, version)


def maven_packages(listing: str) -> Iterator[Package]:
    for line in listing.splitlines():
        group, name, version = line.split(" ", 1)[1].split(":")
        yield Package("Maven", f"{group}:{name}", version)


def gradle_package(properties: str) -> Package:
    if not (found := re.search(r"gradle-([\d.]+)-(?:bin|all)\.zip", properties)):
        raise CheckError("Gradle の版を読めない")
    return Package("Maven", "org.gradle:gradle-core", found[1])


def cpp_packages(cmake: str) -> Iterator[Package]:
    urls = re.findall(r"^\s*URL\s+(\S+)", cmake, re.MULTILINE)
    if len(urls) != len(re.findall(r"FetchContent_Declare\(", cmake)):
        raise CheckError("FetchContent の取得元を読めない")
    for url in urls:
        found = re.match(
            r"(https://github\.com/[^/]+/[^/]+)/"
            r"(?:releases/download/([^/]+)/|archive/refs/tags/(.+)\.tar\.gz$)",
            url,
        )
        if not found:
            raise CheckError(f"版を読めない取得元：{url}")
        yield Package("GIT", found[1], found[2] or found[3])


def workflow_packages(workflow: str) -> Iterator[Package]:
    for used in re.findall(r"uses:\s*(\S+(?:[ \t]+#[ \t]*\S+)?)", workflow):
        # 動くタグでは、いつ何が動いたかが決まらない。コミットで固定し、版を横に書く
        if not (found := re.fullmatch(r"([^@\s]+)@[0-9a-f]{40}[ \t]+#[ \t]*v([\d.]+)", used)):
            raise CheckError(f"コミットと版で固定していない：{used}")
        yield Package(ACTIONS, found[1], found[2])


def gitleaks_package(makefile: str) -> Package:
    if not (found := re.search(r"gitleaks/gitleaks:v([\d.]+)@sha256:", makefile)):
        raise CheckError("gitleaks の版を読めない")
    return Package("Go", "github.com/zricethezav/gitleaks/v8", found[1])


def debian_packages(listing: str) -> Iterator[Package]:
    for line in listing.splitlines():
        name, version = line.split()
        yield Package("Debian:13", name, version)


def inventory(root: Path, kotlin: Path, images: list[Path]) -> list[Package]:
    def read(path: str | Path) -> str:
        return (root / path).read_text(encoding="utf-8")

    groups: dict[str, list[Package]] = {
        "Python": [
            package
            for lock in ("requirements.lock", "requirements-dev.lock")
            for package in python_packages(read(lock))
        ],
        "Kotlin": [
            *maven_packages(read(kotlin)),
            gradle_package(read("app/gradle/wrapper/gradle-wrapper.properties")),
        ],
        "C++": list(cpp_packages(read("robot/motiond/CMakeLists.txt"))),
        "CI": [
            gitleaks_package(read("Makefile")),
            *(
                package
                for path in sorted((root / ".github/workflows").glob("*.yml"))
                for package in workflow_packages(read(path))
            ),
        ],
        "イメージ": [package for path in images for package in debian_packages(read(path))],
    }
    for name, packages in groups.items():
        # 書き方が変わって1件も読めないのを、問題なしとみなさない
        if not packages:
            raise CheckError(f"{name} の部品を1つも読めない")
        print(f"{name}：{len(set(packages))} 件")
    return sorted({package for packages in groups.values() for package in packages})


# ---- 問い合わせ


class Database:
    def __init__(self, client: httpx.Client) -> None:
        self._client = client

    def _send(self, method: str, path: str, body: Json | None = None) -> Json:
        response = self._client.request(method, f"{OSV}/{path}", json=body)
        response.raise_for_status()
        result: Json = response.json()
        return result

    @staticmethod
    def _query(package: Package) -> Json:
        query: Json = {"package": {"ecosystem": package.ecosystem, "name": package.name}}
        # OSV は、この種類の版を比べられず、付けると必ず0件を返す。全部を受け取り、手元で比べる
        if package.ecosystem != ACTIONS:
            query["version"] = package.version
        return query

    def _records(self, package: Package) -> list[Json]:
        query = self._query(package)
        records: list[Json] = []
        while True:
            page = self._send("POST", "query", query)
            records += page.get("vulns", [])
            if not (token := page.get("next_page_token")):
                return records
            query["page_token"] = token

    def affected(self, packages: list[Package]) -> dict[Package, list[Json]]:
        """既知の脆弱性がある部品だけを、記録の中身と一緒に返す。"""
        hits: list[Package] = []
        for start in range(0, len(packages), BATCH):
            part = packages[start : start + BATCH]
            answer = self._send("POST", "querybatch", {"queries": [self._query(p) for p in part]})
            results = answer["results"]
            if len(results) != len(part):
                raise CheckError("OSV の答えの数が、問い合わせと合わない")
            hits += [p for p, found in zip(part, results, strict=True) if found]
        with ThreadPoolExecutor(8) as pool:
            return dict(zip(hits, pool.map(self._records, hits), strict=True))

    def record(self, identifier: str) -> Json | None:
        response = self._client.get(f"{OSV}/vulns/{identifier}")
        if response.status_code == httpx.codes.NOT_FOUND:
            return None
        response.raise_for_status()
        result: Json = response.json()
        return result


# ---- 判定


def score(record: Json) -> float | None:
    """記録にある評価のうち、いちばん高いもの。評価がなければ None。"""
    scores = [
        LABELS[label]
        for source in (record, *record.get("affected", []))
        for key in ("database_specific", "ecosystem_specific")
        if (label := str((source.get(key) or {}).get("severity", "")).upper()) in LABELS
    ]
    kinds = {"CVSS_V2": CVSS2, "CVSS_V3": CVSS3, "CVSS_V4": CVSS4}
    for source in (record, *record.get("affected", [])):
        for entry in source.get("severity") or []:
            if kind := kinds.get(entry["type"]):
                scores.append(float(kind(entry["score"]).scores()[0]))
    return max(scores, default=None)


def _numbers(version: str) -> tuple[int, ...]:
    return tuple(int(part) for part in re.findall(r"\d+", version))


def _same_package(package: Package, entry: Json) -> bool:
    if package.ecosystem == "GIT":
        return any(
            str(item.get("repo", "")).removesuffix(".git").lower() == package.name.lower()
            for item in entry.get("ranges", [])
        )
    named = entry.get("package") or {}
    return bool(
        named.get("ecosystem") == package.ecosystem
        and str(named.get("name")).lower() == package.name.lower()
    )


def fixes(package: Package, record: Json) -> list[str]:
    """この部品の、直した版。Debian では、Debian が直した版だけを見る。"""
    return sorted(
        {
            event["fixed"]
            for entry in record.get("affected", [])
            if _same_package(package, entry)
            for item in entry.get("ranges", [])
            for event in item["events"]
            if "fixed" in event
        }
    )


def _covers(version: str, events: Iterable[Json]) -> bool:
    inside = False
    for event in events:
        ((kind, value),) = event.items()
        if kind == "introduced" and _numbers(version) >= _numbers(value):
            inside = True
        elif (kind == "fixed" and _numbers(version) >= _numbers(value)) or (
            kind == "last_affected" and _numbers(version) > _numbers(value)
        ):
            inside = False
    return inside


def applies(package: Package, record: Json) -> bool:
    if record.get("withdrawn"):
        return False
    if package.ecosystem != ACTIONS:
        return True
    return any(
        package.version in entry.get("versions", [])
        or any(_covers(package.version, item["events"]) for item in entry.get("ranges", []))
        for entry in record.get("affected", [])
        if _same_package(package, entry)
    )


def findings(package: Package, records: list[Json], database: Database) -> list[Finding]:
    """同じ脆弱性の別名の記録を、1つにまとめる。"""
    merged: list[Finding] = []
    for record in records:
        if not applies(package, record):
            continue
        ids = {record["id"], *record.get("aliases", []), *record.get("upstream", [])}
        summary = str(record.get("summary") or record.get("details", ""))[:80].replace("\n", " ")
        found = Finding(package, ids, score(record), fixes(package, record), summary)
        for same in [other for other in merged if other.ids & ids]:
            merged.remove(same)
            found.ids |= same.ids
            found.fixed = sorted({*found.fixed, *same.fixed})
            found.score = max((s for s in (found.score, same.score) if s is not None), default=None)
        merged.append(found)
    for found in merged:
        if found.score is None:
            # 評価は、別の番号の記録にだけあることがある
            others = [database.record(name) for name in sorted(found.ids)]
            known = [s for other in others if other and (s := score(other)) is not None]
            found.score = max(known, default=None)
    return merged


def load_waivers(path: Path) -> list[Waiver]:
    entries = tomllib.loads(path.read_text(encoding="utf-8")).get("exception", [])
    waivers = [Waiver(**entry) for entry in entries]
    for waiver in waivers:
        if not waiver.reason.strip() or type(waiver.review_by) is not date:
            raise CheckError(f"例外に、理由か見直す日がない：{waiver.id}")
    return waivers


def judge(found: list[Finding], waivers: list[Waiver], today: date) -> Verdict:
    verdict = Verdict()
    used = set()
    for finding in sorted(found, key=lambda item: (-(item.score or 0), item.package)):
        waiver = next(
            (w for w in waivers if w.id in finding.ids and w.package == finding.package.name), None
        )
        if waiver:
            used.add(waiver)
        if finding.blocking and not waiver:
            verdict.failures.append(str(finding))
        else:
            verdict.notes.append(f"{finding}{f'【例外：{waiver.reason}】' if waiver else ''}")
    for waiver in waivers:
        if waiver.review_by < today:
            verdict.failures.append(
                f"例外を見直す日を過ぎた：{waiver.id} {waiver.package}（{waiver.review_by}）"
            )
        if waiver not in used:
            verdict.notes.append(f"もう要らない例外：{waiver.id} {waiver.package}")
    return verdict


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--kotlin", type=Path, required=True)
    parser.add_argument("--image", type=Path, action="append", required=True)
    arguments = parser.parse_args()
    try:
        packages = inventory(
            ROOT, arguments.kotlin.resolve(), [p.resolve() for p in arguments.image]
        )
        transport = httpx.HTTPTransport(retries=3)
        with httpx.Client(transport=transport, timeout=60) as client:
            database = Database(client)
            found = [
                finding
                for package, records in database.affected(packages).items()
                for finding in findings(package, records, database)
            ]
        verdict = judge(found, load_waivers(EXCEPTIONS), datetime.now(UTC).date())
    except (CheckError, httpx.HTTPError, OSError) as error:
        print(f"調べられなかった：{type(error).__name__}: {error}", file=sys.stderr)
        return 1
    print(f"調べた部品 {len(packages)} 件、見つかった脆弱性 {len(found)} 件")
    for note in verdict.notes:
        print(f"  {note}")
    for failure in verdict.failures:
        print(f"不合格：{failure}", file=sys.stderr)
    return 1 if verdict.failures else 0


if __name__ == "__main__":
    sys.exit(main())
