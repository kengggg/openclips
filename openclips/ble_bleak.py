"""Portable transport on top of ``bleak`` (macOS / Windows).

Validated against a camera on Windows 11. Untested on macOS. On Linux
prefer :class:`openclips.ble_btgatt.BtgattTransport`; BlueZ's D-Bus path
wedges the camera's BLE sidecar.
"""

from __future__ import annotations

import asyncio
import queue
import sys
import threading

from .constants import INDICATE_UUID, WRITE_UUID
from .transport import Transport


class BleakTransport(Transport):
    """Synchronous wrapper running a bleak client on a background loop.

    Connect failures, including bleak's own ``BleakError``, are raised as
    :class:`ConnectionError` so :class:`~openclips.connection.ConnectionManager`
    retries them like any other failed connect.
    """

    def __init__(self, address: str, connect_timeout: float = 20.0):
        try:
            from bleak import BleakClient
            from bleak.exc import BleakError
        except ImportError as e:  # pragma: no cover
            raise ImportError("pip install 'openclips[ble]' to use BleakTransport") from e
        self._q: queue.Queue[bytes] = queue.Queue()
        self._loop = asyncio.new_event_loop()
        self._thread = threading.Thread(target=self._run_loop, daemon=True)
        self._thread.start()
        kwargs = {}
        if sys.platform == "win32":
            # Windows caches the GATT table. After a factory reset the cached copy is stale and
            # the indicate characteristic is "not found"; always read the table from the camera.
            kwargs["winrt"] = {"use_cached_services": False}
        self._client = BleakClient(address, **kwargs)

        async def _go():
            await self._client.connect()
            await self._client.start_notify(str(INDICATE_UUID), self._on_notify)

        try:
            asyncio.run_coroutine_threadsafe(_go(), self._loop).result(timeout=connect_timeout)
        except BleakError as e:
            # A sleepy camera sometimes connects before its service table is ready.
            self.close()
            raise ConnectionError(str(e)) from e
        except Exception:
            self.close()
            raise

    def _run_loop(self) -> None:
        asyncio.set_event_loop(self._loop)
        self._loop.run_forever()

    def _on_notify(self, _handle, data: bytearray) -> None:
        self._q.put(bytes(data))

    def write(self, frame: bytes) -> None:
        """Single Write Request. bleak errors surface as :class:`ConnectionError` (an ``OSError``),
        which :class:`~openclips.camera.Camera` turns into ``ConnectionLost``."""
        from bleak.exc import BleakError

        async def _w():
            await self._client.write_gatt_char(str(WRITE_UUID), frame, response=True)

        try:
            asyncio.run_coroutine_threadsafe(_w(), self._loop).result(timeout=10)
        except BleakError as e:
            raise ConnectionError(str(e)) from e

    def read_indication(self, timeout: float = 1.0) -> bytes | None:
        try:
            return self._q.get(timeout=timeout)
        except queue.Empty:
            return None

    def close(self) -> None:
        async def _c():
            try:
                await self._client.disconnect()
            except Exception:
                pass

        try:
            asyncio.run_coroutine_threadsafe(_c(), self._loop).result(timeout=5)
        except Exception:
            pass
        self._loop.call_soon_threadsafe(self._loop.stop)
