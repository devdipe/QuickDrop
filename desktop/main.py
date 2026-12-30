from __future__ import annotations

import sys

from quickdrop import APP_NAME, APP_VERSION


def entrypoint() -> None:
    if "--version" in sys.argv:
        print(f"{APP_NAME} Desktop v{APP_VERSION}")
        return
    from quickdrop.app import main

    main()


if __name__ == "__main__":
    entrypoint()
