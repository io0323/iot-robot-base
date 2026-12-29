import logging
import sys

import uvicorn
from robot_base_common import jsonlog
from robot_base_common.constants import Protocol

from . import settings as config
from .app import create_app
from .clients import ClientStore, ClientStoreError

logger = logging.getLogger(__name__)


def main() -> int:
    jsonlog.configure("api")
    try:
        settings = config.load()
    except config.SettingsError as error:
        logger.critical("api.invalid_settings", extra={"detail": str(error)})
        return 1
    try:
        clients = ClientStore(settings.data_dir / "clients.db")
    except ClientStoreError as error:
        logger.critical("api.clients_unavailable", extra={"detail": str(error)})
        return 1
    uvicorn.run(
        create_app(settings, clients),
        host=settings.host,
        port=settings.port,
        log_config=None,
        access_log=False,
        # 上限ちょうどにすると、4413 ではなくライブラリの 1009 で閉じてしまう
        ws_max_size=Protocol.IPC_MAX_MESSAGE_BYTES,
        timeout_graceful_shutdown=2,
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
