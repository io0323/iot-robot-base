"""公開の前の検査（脆弱性、公開用のアプリ、版、リンク）が、違反を見つけること。"""

import re
from collections.abc import Callable
from datetime import date
from pathlib import Path
from typing import Any

import check_android_app
import check_links
import check_versions
import check_vulnerabilities as vulnerabilities
import httpx
import pytest
from check_vulnerabilities import CheckError, Database, Package, Waiver

TODAY = date(2026, 12, 31)
JSON = Package("Maven", "org.example:json", "1.0")
SHA = "0123456789012345678901234567890123456789"


def record(identifier: str = "GHSA-1", **changes: Any) -> dict[str, Any]:
    return {
        "id": identifier,
        "summary": "壊れた入力で落ちる",
        "database_specific": {"severity": "HIGH"},
        "affected": [
            {
                "package": {"ecosystem": "Maven", "name": "org.example:json"},
                "ranges": [
                    {"type": "ECOSYSTEM", "events": [{"introduced": "0"}, {"fixed": "1.1"}]}
                ],
            }
        ],
        **changes,
    }


def database(answer: Callable[[httpx.Request], httpx.Response] | None = None) -> Database:
    missing = httpx.MockTransport(answer or (lambda _: httpx.Response(404)))
    return Database(httpx.Client(transport=missing))


def failures(*records: dict[str, Any], waivers: list[Waiver] | None = None) -> list[str]:
    found = vulnerabilities.findings(JSON, list(records), database())
    return vulnerabilities.judge(found, waivers or [], TODAY).failures


def test_only_severe_and_fixed_ones_fail() -> None:
    assert len(failures(record())) == 1
    assert len(failures(record(database_specific={"severity": "CRITICAL"}))) == 1
    assert failures(record(database_specific={"severity": "MODERATE"})) == []
    unfixed = record()
    unfixed["affected"][0]["ranges"][0]["events"].pop()
    assert failures(unfixed) == []
    assert failures(record(withdrawn="2026-01-01T00:00:00Z")) == []


def test_the_score_is_calculated_when_there_is_no_label() -> None:
    severe = [{"type": "CVSS_V3", "score": "CVSS:3.1/AV:N/AC:L/PR:N/UI:N/S:U/C:H/I:H/A:H"}]
    light = [{"type": "CVSS_V3", "score": "CVSS:3.1/AV:L/AC:H/PR:H/UI:R/S:U/C:L/I:N/A:N"}]
    assert len(failures(record(database_specific={}, severity=severe))) == 1
    assert failures(record(database_specific={}, severity=light)) == []


def test_aliases_are_counted_once_and_the_highest_score_wins() -> None:
    other = record("PYSEC-1", aliases=["GHSA-1"], database_specific={})
    found = vulnerabilities.findings(JSON, [other, record()], database())
    assert [(item.ids, item.level) for item in found] == [({"GHSA-1", "PYSEC-1"}, "高")]


def test_a_missing_score_is_looked_up_under_the_other_names() -> None:
    known = {"id": "CVE-1", "database_specific": {"severity": "CRITICAL"}}
    source = database(
        lambda request: (
            httpx.Response(200, json=known)
            if request.url.path.endswith("CVE-1")
            else httpx.Response(404)
        )
    )
    unknown = record(aliases=["CVE-1"], database_specific={})
    assert [f.level for f in vulnerabilities.findings(JSON, [unknown], source)] == ["重大"]


def test_exceptions_need_the_same_package_and_expire() -> None:
    def waiver(package: str, until: date) -> list[Waiver]:
        return [Waiver("GHSA-1", package, "使っていない機能", until)]

    assert failures(record(), waivers=waiver("org.example:json", TODAY)) == []
    assert len(failures(record(), waivers=waiver("org.example:xml", TODAY))) == 1
    assert len(failures(record(), waivers=waiver("org.example:json", date(2026, 12, 30)))) == 1


def test_exceptions_need_a_reason_and_a_date(tmp_path: Path) -> None:
    path = tmp_path / "exceptions.toml"
    entry = '[[exception]]\nid = "GHSA-1"\npackage = "a:b"\n'
    path.write_text(entry + 'reason = " "\nreview_by = 2027-01-01\n')
    with pytest.raises(CheckError):
        vulnerabilities.load_waivers(path)
    path.write_text(entry + 'reason = "理由"\nreview_by = "2027-01-01"\n')
    with pytest.raises(CheckError):
        vulnerabilities.load_waivers(path)
    assert vulnerabilities.load_waivers(vulnerabilities.EXCEPTIONS) == []


def test_versions_of_actions_are_compared_here() -> None:
    """OSV は、この種類の版を比べず、付けると必ず0件を返す。"""

    def answer(request: httpx.Request) -> httpx.Response:
        assert b"version" not in request.content
        affected = {
            "package": {"ecosystem": "GitHub Actions", "name": "a/b"},
            "ranges": [{"events": [{"introduced": "2"}, {"fixed": "3.0.1"}]}],
        }
        found = {"vulns": [record(affected=[affected])]}
        batch = request.url.path.endswith("querybatch")
        return httpx.Response(200, json={"results": [found]} if batch else found)

    for version, expected in (("1.9.0", 0), ("2.0.0", 1), ("3.0.0", 1), ("3.0.1", 0)):
        package = Package("GitHub Actions", "a/b", version)
        source = database(answer)
        [records] = source.affected([package]).values()
        assert len(vulnerabilities.findings(package, records, source)) == expected, version


def test_every_page_is_read() -> None:
    def answer(request: httpx.Request) -> httpx.Response:
        if request.url.path.endswith("querybatch"):
            return httpx.Response(200, json={"results": [{"vulns": [{"id": "GHSA-1"}]}]})
        if b"page_token" in request.content:
            return httpx.Response(200, json={"vulns": [record("GHSA-2")]})
        return httpx.Response(200, json={"vulns": [record()], "next_page_token": "x"})

    assert len(database(answer).affected([JSON])[JSON]) == 2


@pytest.mark.parametrize("used", ["actions/checkout@v7", f"actions/checkout@{SHA}"])
def test_actions_must_be_pinned_with_a_version(used: str) -> None:
    with pytest.raises(CheckError):
        list(vulnerabilities.workflow_packages(f"- uses: {used}\n"))


def test_versions_are_read_from_each_kind_of_file() -> None:
    assert list(vulnerabilities.workflow_packages(f"- uses: a/b/c@{SHA} # v1.2.3\n")) == [
        Package("GitHub Actions", "a/b/c", "1.2.3")
    ]
    cmake = "FetchContent_Declare(x\n  URL https://github.com/o/r/archive/refs/tags/v1.2.tar.gz\n"
    assert list(vulnerabilities.cpp_packages(cmake)) == [
        Package("GIT", "https://github.com/o/r", "v1.2")
    ]
    with pytest.raises(CheckError):
        list(vulnerabilities.cpp_packages(cmake.replace("github.com", "example.com")))
    with pytest.raises(CheckError):
        list(vulnerabilities.cpp_packages("FetchContent_Declare(x GIT_REPOSITORY y)"))


GOOD_CODE = """
      name          : 'module'
|0000: const/4 v2, #int {} // #0
|0001: invoke-direct {{v0, v2}}, Lcom/io/iot/robot/base/domain/pairing/HomeAddress;.<init>:(Z)V
"""
BADGING = "".join(f"uses-permission: name='{name}'\n" for name in check_android_app.PERMISSIONS)


def android(release: bool, paste: bool, debuggable: bool, code: str, extra: str = "") -> list[str]:
    return check_android_app.problems(
        "app",
        release=release,
        badging=BADGING + extra + ("application-debuggable\n" if debuggable else ""),
        dex=check_android_app.PASTE_LABEL.encode() if paste else b"",
        code=code,
    )


def test_android_release_has_no_development_features() -> None:
    allowed, denied = GOOD_CODE.format(1), GOOD_CODE.format(0)
    assert android(False, True, True, allowed) == []
    assert android(True, False, False, denied) == []
    assert len(android(True, True, False, denied)) == 1
    assert len(android(True, False, True, denied)) == 1
    assert len(android(True, False, False, allowed)) == 1
    # 調べる所が見つからないのを、問題なしとみなさない
    assert len(android(True, False, False, "")) == 1
    assert len(android(False, False, True, allowed)) == 1
    assert len(android(True, False, False, denied, "uses-permission: name='x.READ_SMS'\n")) == 1


@pytest.mark.parametrize("name", check_versions.PLACES)
def test_one_different_version_is_found(
    name: str, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    assert check_versions.main() == 0
    for place, (path, _) in check_versions.PLACES.items():
        text = (check_versions.ROOT / path).read_text(encoding="utf-8")
        if place == name:
            text = text.replace("0.9.0", "0.9.1", 1)
        (tmp_path / path).parent.mkdir(parents=True, exist_ok=True)
        (tmp_path / path).write_text(text, encoding="utf-8")
    found = check_versions.versions(tmp_path)
    monkeypatch.setattr(check_versions, "versions", lambda: found)
    assert check_versions.main() == 1


def test_broken_links_are_found(tmp_path: Path) -> None:
    (tmp_path / "b.md").write_text("## 見出し 1\n", encoding="utf-8")
    document = tmp_path / "a.md"
    document.write_text(
        "[良い](b.md#見出し-1) [外](https://example.com) `[例](x.md)`\n"
        "[悪い](c.md) [悪い](b.md#ない) ![悪い](d.png) [外へ](../e.md)\n",
        encoding="utf-8",
    )
    assert len(check_links.broken([document], tmp_path)) == 4


def test_the_verification_table_has_every_requirement() -> None:
    docs = check_versions.ROOT / "docs"
    design = [
        (docs / "design" / name).read_text(encoding="utf-8")
        for name in ("10-requirements.md", "35-data-ops-test.md")
    ]
    quality = design[0].split("## 非機能要件")[1].split("\n## ")[0]
    ids = set(re.findall(r"^\| ([RASFEH]-\d+) \|", "\n".join(design), re.MULTILINE))
    names = set(re.findall(r"^\| ([^|]+) \|", quality, re.MULTILINE)) - {"項目", "---"}
    assert (len(ids), len(names)) == (55, 10)
    # 合格だけを集めると、確かめていないことが見えなくなる
    result = (docs / "verification.md").read_text(encoding="utf-8")
    assert (ids | names) - set(re.findall(r"^\| ([^|]+) \|", result, re.MULTILINE)) == set()
    assert "@" not in result
