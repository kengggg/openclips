"""Windows helper: join the camera's SoftAP with ``netsh wlan`` and restore afterwards.

Nothing here is required by the library. It mirrors :mod:`openclips.wifi_nmcli`
for Windows: a temporary WPA2 profile is added for the camera's SSID, the
adapter connects to it, and :meth:`NetshWifi.leave` deletes the profile and
reconnects to whatever network was active before.
"""

from __future__ import annotations

import logging
import os
import re
import subprocess
import tempfile
import time
import urllib.error
import urllib.request
from xml.sax.saxutils import escape

from .wifi import WifiCredentials

logger = logging.getLogger(__name__)


def _netsh(*args: str, timeout: float = 20) -> str:
    r = subprocess.run(["netsh", "wlan", *args], capture_output=True, text=True, timeout=timeout)
    return r.stdout + r.stderr


def parse_interfaces(text: str) -> list[dict[str, str]]:
    """Parse ``netsh wlan show interfaces`` into one dict per adapter."""
    out: list[dict[str, str]] = []
    cur: dict[str, str] = {}
    for line in text.splitlines():
        m = re.match(r"^\s{4}(\S[^:]*?)\s*:\s(.*)$", line)
        if not m:
            continue
        key, val = m.group(1).strip(), m.group(2).strip()
        if key == "Name" and cur:
            out.append(cur)
            cur = {}
        cur[key] = val
    if cur:
        out.append(cur)
    return out


def profile_xml(ssid: str, passphrase: str) -> str:
    """WLAN profile for a WPA2-PSK (AES) network, as ``netsh wlan add profile`` expects."""
    s = escape(ssid)
    return f"""<?xml version="1.0"?>
<WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1">
  <name>{s}</name>
  <SSIDConfig><SSID><name>{s}</name></SSID></SSIDConfig>
  <connectionType>ESS</connectionType>
  <connectionMode>manual</connectionMode>
  <MSM><security>
    <authEncryption><authentication>WPA2PSK</authentication><encryption>AES</encryption><useOneX>false</useOneX></authEncryption>
    <sharedKey><keyType>passPhrase</keyType><protected>false</protected><keyMaterial>{escape(passphrase)}</keyMaterial></sharedKey>
  </security></MSM>
</WLANProfile>"""


def _reachable(url: str) -> bool:
    """True once the host has an address on the camera network (any HTTP answer counts)."""
    try:
        urllib.request.urlopen(url, timeout=2)
    except urllib.error.HTTPError:
        return True
    except OSError:
        return False
    return True


class NetshWifi:
    """:class:`~openclips.wifi.WifiJoiner` on top of ``netsh wlan`` (Windows).

    Remembers the profile that was connected before joining and reconnects
    to it in :meth:`leave`, unless ``restore=False``.
    """

    def __init__(self, iface: str | None = None, scan_timeout: float = 30.0, restore: bool = True):
        self.iface = iface
        self.scan_timeout = scan_timeout
        self.restore = restore
        self.previous: str | None = None
        self.ssid: str | None = None

    def _adapter(self) -> dict[str, str] | None:
        ifs = parse_interfaces(_netsh("show", "interfaces"))
        if self.iface:
            ifs = [i for i in ifs if i.get("Name") == self.iface]
        return ifs[0] if ifs else None

    def join(self, creds: WifiCredentials) -> bool:
        a = self._adapter()
        if not a:
            logger.error("no Wi-Fi adapter found via netsh")
            return False
        self.iface = a["Name"]
        if a.get("State") == "connected":
            self.previous = a.get("Profile")
        self.ssid = creds.ssid

        # The profile file holds the passphrase; it is removed as soon as netsh has read it.
        fd, path = tempfile.mkstemp(suffix=".xml")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                f.write(profile_xml(creds.ssid, creds.passphrase))
            logger.debug(_netsh("add", "profile", f"filename={path}", f"interface={self.iface}", "user=current"))
        finally:
            os.remove(path)

        end = time.time() + self.scan_timeout
        while time.time() < end:
            _netsh("connect", f"name={creds.ssid}", f"ssid={creds.ssid}", f"interface={self.iface}")
            for _ in range(8):
                time.sleep(1)
                a = self._adapter() or {}
                if a.get("State") == "connected" and a.get("SSID") == creds.ssid and _reachable(creds.url):
                    return True
            logger.info("waiting for %s ...", creds.ssid)
        logger.error("could not join %s", creds.ssid)
        self.leave()
        return False

    def leave(self) -> None:
        if self.ssid:
            _netsh("delete", "profile", f"name={self.ssid}")
            self.ssid = None
        if self.restore and self.previous:
            _netsh("connect", f"name={self.previous}", f"interface={self.iface}")
