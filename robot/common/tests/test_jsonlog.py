import json
import logging

from robot_base_common.jsonlog import JsonFormatter


def render(**extra: object) -> dict[str, object]:
    record = logging.makeLogRecord({"msg": "ws.opened", "levelname": "INFO", **extra})
    text = JsonFormatter("api").format(record)
    assert "\n" not in text
    result: dict[str, object] = json.loads(text)
    return result


def test_has_the_common_fields() -> None:
    entry = render(request_id="r1")
    assert entry["process"] == "api"
    assert entry["level"] == "INFO"
    assert entry["event"] == "ws.opened"
    assert entry["request_id"] == "r1"
    assert str(entry["at"]).endswith("Z")


def test_masks_secrets_at_any_depth() -> None:
    entry = render(
        token="t0", dev_token="t1", detail={"Authorization": "Bearer t2", "a": [{"secret": "t3"}]}
    )
    assert entry["token"] == entry["dev_token"] == "***"
    assert entry["detail"] == {"Authorization": "***", "a": [{"secret": "***"}]}


def test_exception_stays_on_one_line() -> None:
    try:
        raise ValueError("a\nb")
    except ValueError as error:
        entry = render(exc_info=(ValueError, error, error.__traceback__))
    assert "ValueError" in str(entry["exception"])
