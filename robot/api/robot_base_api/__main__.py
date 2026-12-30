import logging
import sys

import uvicorn
from robot_base_common import jsonlog

from . import server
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
        timeout_graceful_shutdown=2,
        **server.OPTIONS,
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
