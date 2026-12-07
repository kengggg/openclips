"""NetshWifi, with ``netsh`` replaced by a fake that remembers what it was asked."""

import xml.etree.ElementTree as ET

import pytest

from openclips import cli, wifi_netsh
from openclips.wifi import WifiCredentials

SHOW_CONNECTED = """
There is 1 interface on the system:

    Name                   : Wi-Fi
    Description            : Intel(R) Wi-Fi 6 AX201 160MHz
    State                  : connected
    SSID                   : HomeNet
    Profile                : HomeNet

    Hosted network status  : Not available
"""

SHOW_CAMERA = SHOW_CONNECTED.replace("HomeNet", "Clips6013")


class FakeNetsh:
    def __init__(self, joins_after=1):
        self.calls: list[tuple[str, ...]] = []
        self.connects = 0
        self.joins_after = joins_after
        self.profile_xml = None

    def __call__(self, *args, timeout=20):
        self.calls.append(args)
        if args[0] == "add":
            path = args[2].split("=", 1)[1]
            with open(path, encoding="utf-8") as f:
                self.profile_xml = f.read()
        if args[0] == "connect" and "ssid=Clips6013" in args:
            self.connects += 1
        if args[:2] == ("show", "interfaces"):
            return SHOW_CAMERA if self.connects >= self.joins_after else SHOW_CONNECTED
        return ""


@pytest.fixture
def fake(monkeypatch):
    f = FakeNetsh()
    monkeypatch.setattr(wifi_netsh, "_netsh", f)
    monkeypatch.setattr(wifi_netsh, "_reachable", lambda url: True)
    monkeypatch.setattr(wifi_netsh.time, "sleep", lambda s: None)
    return f


def test_parse_interfaces():
    ifs = wifi_netsh.parse_interfaces(SHOW_CONNECTED)
    assert len(ifs) == 1
    assert ifs[0]["Name"] == "Wi-Fi" and ifs[0]["State"] == "connected" and ifs[0]["Profile"] == "HomeNet"


def test_profile_xml_escapes_and_parses():
    xml = wifi_netsh.profile_xml("Clips<&>", 'p"ss&<word>')
    root = ET.fromstring(xml)
    ns = {"w": "http://www.microsoft.com/networking/WLAN/profile/v1"}
    assert root.find("w:name", ns).text == "Clips<&>"
    assert root.find(".//w:keyMaterial", ns).text == 'p"ss&<word>'
    assert root.find(".//w:authentication", ns).text == "WPA2PSK"


def test_join_then_leave_restores_previous(fake):
    w = wifi_netsh.NetshWifi()
    assert w.join(WifiCredentials("Clips6013", "abcdEFGH12345678"))
    assert "<keyMaterial>abcdEFGH12345678</keyMaterial>" in fake.profile_xml
    assert w.previous == "HomeNet" and w.iface == "Wi-Fi"
    w.leave()
    assert ("delete", "profile", "name=Clips6013") in fake.calls
    assert ("connect", "name=HomeNet", "interface=Wi-Fi") == fake.calls[-1]


def test_profile_file_is_removed(fake, tmp_path, monkeypatch):
    monkeypatch.setattr(wifi_netsh.tempfile, "tempdir", str(tmp_path))
    wifi_netsh.NetshWifi().join(WifiCredentials("Clips6013", "abcdEFGH12345678"))
    assert list(tmp_path.iterdir()) == []


def test_join_gives_up_and_cleans_up(monkeypatch):
    f = FakeNetsh(joins_after=10**6)
    monkeypatch.setattr(wifi_netsh, "_netsh", f)
    monkeypatch.setattr(wifi_netsh, "_reachable", lambda url: True)
    monkeypatch.setattr(wifi_netsh.time, "sleep", lambda s: None)
    clock = iter(range(0, 10_000, 5))
    monkeypatch.setattr(wifi_netsh.time, "time", lambda: next(clock))
    w = wifi_netsh.NetshWifi(scan_timeout=30, restore=False)
    assert not w.join(WifiCredentials("Clips6013", "abcdEFGH12345678"))
    assert ("delete", "profile", "name=Clips6013") in f.calls
    assert not any(c[0] == "connect" and "name=HomeNet" in c for c in f.calls)  # restore=False


@pytest.mark.parametrize(
    "platform,transport,joiner",
    [("linux", "btgatt", "NmcliWifi"), ("win32", "bleak", "NetshWifi"), ("darwin", "bleak", None)],
)
def test_platform_defaults(monkeypatch, platform, transport, joiner):
    monkeypatch.setattr(cli.sys, "platform", platform)
    assert cli.default_transport_name() == transport
    if joiner:
        assert type(cli.default_wifi_joiner(None, True)).__name__ == joiner
    else:
        with pytest.raises(SystemExit):
            cli.default_wifi_joiner(None, True)
