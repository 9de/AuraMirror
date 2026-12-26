#!/usr/bin/env python3
"""
AURA Mirror Bridge
==================
Makes an AirPlay receiver running inside an Android emulator reachable from an
iPhone (or iPad / Mac) on the same Wi-Fi as this PC.

Why this is needed
------------------
The Android emulator sits behind QEMU's virtual NAT (guest 10.0.2.x).  An iPhone
on the real LAN (e.g. 192.168.0.x) cannot see the receiver's mDNS advertisement
and cannot open the TCP/UDP ports the AirPlay 2 session runs on.

What this bridge does
---------------------
1. Announces the receiver on the real LAN with mDNS (Bonjour / DNS-SD):
     _airplay._tcp  ->  <name>            on <LAN-IP>:<rtsp-port>
     _raop._tcp     ->  AABBCCDDEEFF@<name> on <LAN-IP>:<rtsp-port>
2. Listens on <LAN-IP>:<rtsp-port> and relays RTSP to the emulator through
   `adb forward` (which only binds 127.0.0.1).
3. The AirPlay 2 SETUP reply (binary plist) contains freshly chosen ports for
   the event channel, the H.264 video data stream, and optionally the realtime
   audio UDP streams.  Those ports are unreachable inside the emulator NAT, so
   the bridge parses the SETUP reply, opens public relay ports on the LAN for
   each one, and rewrites the reply to point the iPhone at those relay ports.
4. When the mirroring session ends the temporary relays and adb forwards are
   removed automatically.

Requirements
------------
* Windows PC with Python 3.9+ and the Android SDK platform-tools (adb).
* An emulator running (default: emulator-5554) with AURA Mirror installed and
  booted.  The bridge launches the receiver for you.
* The iPhone on the same Wi-Fi / LAN as this PC (not guest Wi-Fi with client
  isolation).  VPN clients can interfere with multicast; if the iPhone cannot
  see the receiver, disconnect NordLynx/Tailscale and retry.
"""

from __future__ import annotations

import argparse
import asyncio
import os
import plistlib
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
PYLIBS = os.path.join(HERE, "pylibs")
if os.path.isdir(PYLIBS) and PYLIBS not in sys.path:
    sys.path.insert(0, PYLIBS)

try:
    from zeroconf import IPVersion, ServiceInfo, Zeroconf
except Exception as exc:  # pragma: no cover
    print("ERROR: the bundled 'zeroconf' library could not be loaded:", exc)
    print("Expected it in:", PYLIBS)
    sys.exit(1)

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

AIRPLAY_TYPE = "_airplay._tcp.local."
RAOP_TYPE = "_raop._tcp.local."
DEVICE_ID = "aa:bb:cc:dd:ee:ff"          # matches iMirror's fallback MAC on the emulator
AIRPLAY_FEATURES = "0x5A7FFFF7,0x1E"     # includes screen mirroring
AIRPLAY_MODEL = "AppleTV5,3"
AIRPLAY_SRCVERS = "220.68"
REMOTE_PORT = 7000                       # RTSP port inside the emulator

CANDIDATE_APPS = [
    # (package, component, friendly name)
    ("com.iq5.mirror", "com.iq5.mirror/dev.imirror.receiver.MainActivity", "AURA Mirror"),
    ("dev.imirror.receiver", "dev.imirror.receiver/.MainActivity", "iMirror"),
]


def log(msg: str) -> None:
    print(time.strftime("[%H:%M:%S] ") + msg, flush=True)


# ----------------------------------------------------------------------------
# Small helpers
# ----------------------------------------------------------------------------

def default_adb() -> str:
    env = os.environ.get("ADB")
    if env and os.path.isfile(env):
        return env
    found = shutil.which("adb")
    if found:
        return found
    local = os.environ.get("LOCALAPPDATA", "")
    cand = os.path.join(local, "Android", "Sdk", "platform-tools", "adb.exe")
    if os.path.isfile(cand):
        return cand
    return "adb"


def detect_lan_ip() -> str:
    """Best-effort detection of the PC's real LAN IPv4 address."""
    candidates = []
    # 1. Ask Windows (no admin required) for IPv4 addresses, skipping VPN/virtual NICs.
    try:
        ps = (
            "Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue | "
            "Where-Object { $_.IPAddress -notmatch '^127\\.' -and $_.IPAddress -notmatch '^169\\.254\\.' "
            "-and $_.InterfaceAlias -notmatch 'Loopback|Tailscale|NordLynx|ZeroTier|WireGuard|VPN|TAP|TUN|vEthernet|Bluetooth' } | "
            "ForEach-Object { \"$($_.InterfaceAlias)|$($_.IPAddress)\" }"
        )
        out = subprocess.run(
            ["powershell", "-NoProfile", "-Command", ps],
            capture_output=True, text=True, timeout=8,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        ).stdout
        for line in out.splitlines():
            line = line.strip()
            if "|" in line:
                iface, ip = line.split("|", 1)
                if re.match(r"^\d+\.\d+\.\d+\.\d+$", ip):
                    candidates.append((iface, ip))
    except Exception:
        pass

    def score(item):
        iface, ip = item
        s = 0
        if ip.startswith("192.168."):
            s += 30
        elif ip.startswith("10."):
            s += 20
        elif ip.startswith("172."):
            s += 10
        if re.search(r"wi-?fi|wlan|ethernet|以太网|无线", iface, re.I):
            s += 5
        return s

    candidates.sort(key=score, reverse=True)
    if candidates:
        return candidates[0][1]

    # 2. Fallback: which source IP would be used to reach the LAN gateway / internet?
    for target in ("192.168.0.1", "192.168.1.1", "8.8.8.8"):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect((target, 80))
            ip = s.getsockname()[0]
            s.close()
            if ip and not ip.startswith("127."):
                return ip
        except Exception:
            pass
    return socket.gethostbyname(socket.gethostname())


def free_loopback_port() -> int:
    """Return a TCP port currently free on 127.0.0.1."""
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 0)
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def load_or_create_uuid() -> str:
    path = os.path.join(HERE, "bridge_device_uuid.txt")
    try:
        if os.path.isfile(path):
            value = open(path, "r", encoding="ascii").read().strip()
            if value:
                return value
        value = str(uuid.uuid4())
        with open(path, "w", encoding="ascii") as fh:
            fh.write(value)
        return value
    except Exception:
        return str(uuid.uuid4())


# ----------------------------------------------------------------------------
# adb wrapper
# ----------------------------------------------------------------------------

class Adb:
    def __init__(self, adb: str, serial: str):
        self.adb = adb
        self.serial = serial
        self._no_window = getattr(subprocess, "CREATE_NO_WINDOW", 0)

    def run(self, *args: str, timeout: float = 15.0) -> subprocess.CompletedProcess:
        cmd = [self.adb, "-s", self.serial, *args]
        return subprocess.run(
            cmd, capture_output=True, text=True, timeout=timeout,
            creationflags=self._no_window,
        )

    def shell(self, command: str, timeout: float = 15.0) -> subprocess.CompletedProcess:
        return self.run("shell", command, timeout=timeout)

    def forward_add(self, host_port: int, guest_port: int) -> bool:
        r = self.run("forward", f"tcp:{host_port}", f"tcp:{guest_port}")
        if r.returncode != 0:
            return False
        # adb prints the port on success; a bind failure usually exits non-zero or prints an error.
        blob = (r.stdout + r.stderr).lower()
        return "error" not in blob and "cannot" not in blob

    def forward_remove(self, host_port: int) -> None:
        try:
            self.run("forward", "--remove", f"tcp:{host_port}", timeout=8)
        except Exception:
            pass

    def redir_add_udp(self, host_port: int, guest_port: int) -> bool:
        r = self.run("emu", "redir", "add", f"udp:{host_port}:{guest_port}")
        return r.returncode == 0 and "OK" in (r.stdout + r.stderr)

    def redir_del_udp(self, host_port: int) -> None:
        try:
            self.run("emu", "redir", "del", f"udp:{host_port}", timeout=8)
        except Exception:
            pass


# ----------------------------------------------------------------------------
# mDNS advertiser
# ----------------------------------------------------------------------------

class MdnsAdvertiser:
    def __init__(self, name: str, lan_ip: str, rtsp_port: int):
        self.name = name
        self.lan_ip = lan_ip
        self.rtsp_port = rtsp_port
        self.zc = None
        self.infos = []
        self.advertised_name = name

    def start(self) -> None:
        mac_hex = DEVICE_ID.replace(":", "").upper()
        airplay_props = {
            "deviceid": DEVICE_ID,
            "features": AIRPLAY_FEATURES,
            "model": AIRPLAY_MODEL,
            "srcvers": AIRPLAY_SRCVERS,
            "vv": "2",
            "pi": load_or_create_uuid(),
            "flags": "0x4",
        }
        raop_props = {
            "cn": "0,1,2,3",
            "da": "true",
            "et": "0,3,5",
            "md": "0,1,2",
            "sv": "false",
            "tp": "UDP",
            "vn": "65537",
            "vs": AIRPLAY_SRCVERS,
            "am": AIRPLAY_MODEL,
        }
        # use_asyncio=False: run zeroconf's own threads.  (With zeroconf's asyncio mode, calling the
        # blocking register_service() on the bridge's event-loop thread deadlocks until timeout.)
        self.zc = Zeroconf(interfaces=[self.lan_ip], ip_version=IPVersion.V4Only, use_asyncio=False)
        addr = socket.inet_aton(self.lan_ip)
        airplay = ServiceInfo(
            AIRPLAY_TYPE,
            f"{self.name}.{AIRPLAY_TYPE}",
            port=self.rtsp_port,
            properties=airplay_props,
            server="aura-mirror.local.",
            addresses=[addr],
        )
        self.zc.register_service(airplay, allow_name_change=True)
        self.infos.append(airplay)
        # If another device already uses the requested name, zeroconf appends " (2)" etc.
        suffix = "." + AIRPLAY_TYPE
        actual_name = airplay.name[:-len(suffix)] if airplay.name.endswith(suffix) else self.name
        self.advertised_name = actual_name
        if actual_name != self.name:
            log(f"NOTE: '{self.name}' is already in use on this network - advertising as '{actual_name}' instead.")
        log(f"mDNS advertised: {actual_name}  ->  {self.lan_ip}:{self.rtsp_port}")

        raop = ServiceInfo(
            RAOP_TYPE,
            f"{mac_hex}@{actual_name}.{RAOP_TYPE}",
            port=self.rtsp_port,
            properties=raop_props,
            server="aura-mirror-raop.local.",
            addresses=[addr],
        )
        self.zc.register_service(raop, allow_name_change=True)
        self.infos.append(raop)
        log(f"mDNS advertised: {raop.name}  ->  {self.lan_ip}:{self.rtsp_port}")

    def stop(self) -> None:
        if not self.zc:
            return
        for info in self.infos:
            try:
                self.zc.unregister_service(info)
            except Exception:
                pass
        try:
            self.zc.close()
        except Exception:
            pass
        self.zc = None


# ----------------------------------------------------------------------------
# Per-RTSP-session relay + SETUP rewriter
# ----------------------------------------------------------------------------

class RelaySession:
    def __init__(self, bridge: "MirrorBridge"):
        self.bridge = bridge
        self.adb = bridge.adb
        self.tasks = []
        self.tcp_servers = []
        self.udp_transports = []
        self.tcp_forwards = []      # loopback host ports to remove with adb forward --remove
        self.udp_redirs = []        # loopback host ports to remove with emu redir del udp
        self.host_ports_in_use = set()
        self.closed = False

    # ---- allocation ---------------------------------------------------------

    async def allocate_tcp(self, guest_port: int, label: str) -> int | None:
        """Open a LAN TCP relay -> adb forward -> guest_port.  Returns the LAN port."""
        loop = asyncio.get_running_loop()
        for _ in range(20):
            host_port = free_loopback_port()
            if host_port in self.host_ports_in_use:
                continue
            if not self.adb.forward_add(host_port, guest_port):
                continue
            server = None
            try:
                server = await asyncio.start_server(
                    lambda r, w, hp=host_port: self._relay_tcp(r, w, hp),
                    host="0.0.0.0", port=0, reuse_address=False,
                )
            except Exception as exc:
                log(f"  !! could not open LAN relay for {label}: {exc}")
                self.adb.forward_remove(host_port)
                continue
            lan_port = server.sockets[0].getsockname()[1]
            if lan_port == host_port:
                # Extremely unlikely; retry with another host port.
                server.close()
                await server.wait_closed()
                self.adb.forward_remove(host_port)
                continue
            self.host_ports_in_use.add(host_port)
            self.tcp_forwards.append(host_port)
            self.tcp_servers.append(server)
            log(f"  + {label}: LAN 0.0.0.0:{lan_port}  ->  adb 127.0.0.1:{host_port}  ->  guest {guest_port} (TCP)")
            return lan_port
        log(f"  !! gave up allocating TCP relay for {label}")
        return None

    async def allocate_udp(self, guest_port: int, label: str) -> int | None:
        """Open a LAN UDP relay -> emulator redir udp -> guest_port.  Returns the LAN port."""
        loop = asyncio.get_running_loop()
        for _ in range(20):
            host_port = free_loopback_port()
            if host_port in self.host_ports_in_use:
                continue
            if not self.adb.redir_add_udp(host_port, guest_port):
                continue
            try:
                transport, _ = await loop.create_datagram_endpoint(
                    lambda hp=host_port, gp=guest_port: UdpRelay(hp, gp),
                    local_addr=("0.0.0.0", 0),
                )
            except Exception as exc:
                log(f"  !! could not open LAN UDP relay for {label}: {exc}")
                self.adb.redir_del_udp(host_port)
                continue
            lan_port = transport.get_extra_info("sockname")[1]
            if lan_port == host_port:
                transport.close()
                self.adb.redir_del_udp(host_port)
                continue
            self.host_ports_in_use.add(host_port)
            self.udp_redirs.append(host_port)
            self.udp_transports.append(transport)
            log(f"  + {label}: LAN 0.0.0.0:{lan_port}  ->  emu 127.0.0.1:{host_port}  ->  guest {guest_port} (UDP)")
            return lan_port
        log(f"  !! gave up allocating UDP relay for {label}")
        return None

    # ---- data pumps ---------------------------------------------------------

    async def _relay_tcp(self, client_reader: asyncio.StreamReader,
                         client_writer: asyncio.StreamWriter, host_port: int) -> None:
        peer = client_writer.get_extra_info("peername")
        try:
            backend_reader, backend_writer = await asyncio.wait_for(
                asyncio.open_connection("127.0.0.1", host_port), timeout=5)
        except Exception as exc:
            log(f"  relay 127.0.0.1:{host_port}: backend connect failed: {exc}")
            client_writer.close()
            return
        log(f"  relay 127.0.0.1:{host_port}: connection from {peer}")
        client_writer._mirror_peer = peer  # type: ignore[attr-defined]
        await asyncio.gather(
            self._pump(client_reader, backend_writer, "c->e"),
            self._pump(backend_reader, client_writer, "e->c"),
            return_exceptions=True,
        )
        for w in (client_writer, backend_writer):
            try:
                w.close()
            except Exception:
                pass

    @staticmethod
    async def _pump(src: asyncio.StreamReader, dst: asyncio.StreamWriter, tag: str) -> None:
        try:
            while True:
                data = await src.read(65536)
                if not data:
                    break
                dst.write(data)
                await dst.drain()
        except Exception:
            pass
        finally:
            try:
                if dst.can_write_eof():
                    dst.write_eof()
            except Exception:
                pass

    # ---- RTSP response rewriter --------------------------------------------

    async def rewrite_response(self, header: bytes, body: bytes) -> bytes | None:
        """Return a rewritten RTSP response, or None when nothing needed changing."""
        if not body or not re.search(rb"(?im)^content-type:\s*[^\r\n]*plist", header):
            return None
        try:
            obj = plistlib.loads(body)
        except Exception:
            return None
        if not isinstance(obj, dict):
            return None

        changed = False

        # SETUP message 1: event channel (TCP) + timing port (UDP, receiver-initiated so no relay).
        ev = obj.get("eventPort")
        if isinstance(ev, int) and ev > 0:
            lan = await self.allocate_tcp(ev, "event channel")
            if lan:
                obj["eventPort"] = lan
                changed = True
        tm = obj.get("timingPort")
        if isinstance(tm, int) and tm > 0:
            log(f"  i timingPort {tm} (UDP, receiver-initiated: no inbound relay needed)")

        # SETUP message 2: streams list.
        streams = obj.get("streams")
        if isinstance(streams, list):
            for stream in streams:
                if not isinstance(stream, dict):
                    continue
                stype = stream.get("type")
                if stype in (110, 103):
                    port = stream.get("dataPort")
                    if isinstance(port, int) and port > 0:
                        label = "video stream" if stype == 110 else "buffered audio"
                        lan = await self.allocate_tcp(port, label)
                        if lan:
                            stream["dataPort"] = lan
                            changed = True
                elif stype == 96:
                    port = stream.get("dataPort")
                    if isinstance(port, int) and port > 0:
                        lan = await self.allocate_udp(port, "mirror audio data")
                        if lan:
                            stream["dataPort"] = lan
                            changed = True
                    port = stream.get("controlPort")
                    if isinstance(port, int) and port > 0:
                        lan = await self.allocate_udp(port, "mirror audio control")
                        if lan:
                            stream["controlPort"] = lan
                            changed = True
                else:
                    log(f"  i SETUP stream type={stype} left untouched: {stream}")

        if not changed:
            return None

        new_body = plistlib.dumps(obj, fmt=plistlib.FMT_BINARY, sort_keys=False)
        if re.search(rb"(?im)^content-length:\s*\d+", header):
            new_header = re.sub(
                rb"(?im)^content-length:\s*\d+",
                b"Content-Length: " + str(len(new_body)).encode("ascii"),
                header,
            )
        else:
            # Should never happen for binary plist replies, but keep the reply valid.
            head, sep, rest = header.partition(b"\r\n\r\n")
            new_header = head + b"\r\nContent-Length: " + str(len(new_body)).encode("ascii") + sep
        return new_header + new_body

    # ---- cleanup ------------------------------------------------------------

    async def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        for server in self.tcp_servers:
            try:
                server.close()
            except Exception:
                pass
        for transport in self.udp_transports:
            try:
                transport.close()
            except Exception:
                pass
        for host_port in self.tcp_forwards:
            self.adb.forward_remove(host_port)
        for host_port in self.udp_redirs:
            self.adb.redir_del_udp(host_port)
        if self.tcp_servers or self.udp_redirs:
            log("  - session relays closed")


class UdpRelay(asyncio.DatagramProtocol):
    """LAN UDP relay: public port -> emulator redir port (and back)."""

    def __init__(self, host_port: int, guest_port: int):
        self.target = ("127.0.0.1", host_port)
        self.target_addr = self.target
        self.guest_port = guest_port
        self.transport = None
        self.last_peer = None
        self.packets_in = 0
        self.packets_out = 0

    def connection_made(self, transport):
        self.transport = transport

    def datagram_received(self, data, addr):
        # Replies coming back from the receiver via the emulator redir arrive from
        # 127.0.0.1:<host_port>; everything else is from the iPhone.
        if addr == self.target_addr:
            if self.last_peer:
                self.transport.sendto(data, self.last_peer)
                self.packets_out += 1
            return
        self.last_peer = addr
        self.transport.sendto(data, self.target_addr)
        self.packets_in += 1
        if self.packets_in == 1:
            log(f"  relay udp {self.guest_port}: first packet from {addr} ({len(data)} bytes)")


# ----------------------------------------------------------------------------
# Main bridge
# ----------------------------------------------------------------------------

class MirrorBridge:
    def __init__(self, args):
        self.args = args
        self.adb = Adb(args.adb, args.serial)
        self.lan_ip = args.lan_ip
        self.name = args.name
        self.adb_rtsp_host_port = None
        self.rtsp_server = None
        self.mdns = None
        self.sessions = set()
        self.public_rtsp_port = args.rtsp_port
        self._stop = asyncio.Event()

    # ---- preflight & app launch --------------------------------------------

    def pick_app(self):
        packages = ""
        try:
            packages = self.adb.shell("pm list packages").stdout
        except Exception:
            pass
        installed = [a for a in CANDIDATE_APPS if f"package:{a[0]}" in packages]
        for pkg, comp, label in installed:
            if not self.args.component or self.args.component == comp:
                return pkg, comp, label
        if self.args.component:
            return None, self.args.component, "AirPlay receiver"
        return None

    def rtsp_probe(self, port: int, timeout: float = 2.0) -> bool:
        try:
            s = socket.create_connection(("127.0.0.1", port), timeout=timeout)
            s.settimeout(timeout)
            s.sendall(b"OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: AirPlay/1.0\r\n\r\n")
            data = s.recv(1024)
            s.close()
            return data.startswith(b"RTSP/1.0 200")
        except Exception:
            return False

    def ensure_app(self):
        pkg, comp, label = self.pick_app()
        if comp is None:
            log("ERROR: no AirPlay receiver app found on the emulator.")
            log("       Install _iq5_mirror\\AuraMirror.apk first, or use --component <pkg>/<activity>.")
            raise SystemExit(2)
        log(f"Emulator app: {label} ({comp})")

        if pkg == "com.iq5.mirror":
            # Bridge mode: kill any previous instance, then launch with --ez bridge_mode true
            # so the app skips its own NsdManager mDNS.  Otherwise the emulator's unreachable
            # 10.0.2.x records leak onto the LAN and collide with this bridge's records.
            self.adb.shell(f"am force-stop {pkg}")
            time.sleep(1.0)
            r = self.adb.shell(f"am start -n {comp} --ez bridge_mode true")
        else:
            # Upstream iMirror has no bridge-mode switch; just bring it to the front.
            r = self.adb.shell(f"am start -n {comp}")
        blob = (r.stdout + r.stderr).strip().replace("\n", " ")
        log(f"Launch receiver: {blob[:160]}")
        # Poll until the RTSP server is up (max ~10 s).
        if self.adb_rtsp_host_port is None:
            self.adb_rtsp_host_port = free_loopback_port()
            if not self.adb.forward_add(self.adb_rtsp_host_port, REMOTE_PORT):
                log("ERROR: could not adb-forward the RTSP port.")
                raise SystemExit(2)
        deadline = time.time() + 10
        while time.time() < deadline:
            if self.rtsp_probe(self.adb_rtsp_host_port):
                log(f"Receiver RTSP server is answering (via adb forward 127.0.0.1:{self.adb_rtsp_host_port} -> emulator:{REMOTE_PORT}).")
                return
            time.sleep(0.6)
        log("ERROR: the receiver did not start answering RTSP within 10 s.")
        log("       Open AURA Mirror on the emulator manually, make sure it says 'Advertising', then retry.")
        raise SystemExit(2)

    # ---- base RTSP proxy ----------------------------------------------------

    async def handle_rtsp_client(self, client_reader: asyncio.StreamReader,
                                 client_writer: asyncio.StreamWriter):
        peer = client_writer.get_extra_info("peername")
        log(f"RTSP: connection from {peer[0]}:{peer[1]}")
        session = RelaySession(self)
        self.sessions.add(session)
        backend_writer = None
        try:
            try:
                backend_reader, backend_writer = await asyncio.wait_for(
                    asyncio.open_connection("127.0.0.1", self.adb_rtsp_host_port), timeout=5)
            except Exception as exc:
                log(f"RTSP: backend connect failed: {exc}")
                return

            c2s = asyncio.create_task(self._client_to_backend(client_reader, backend_writer))
            s2c = asyncio.create_task(self._backend_to_client(backend_reader, client_writer, session))
            done, pending = await asyncio.wait({c2s, s2c}, return_when=asyncio.FIRST_COMPLETED)
            for t in pending:
                t.cancel()
            await asyncio.gather(*pending, return_exceptions=True)
            log("RTSP: connection closed")
        finally:
            try:
                client_writer.close()
            except Exception:
                pass
            if backend_writer is not None:
                try:
                    backend_writer.close()
                except Exception:
                    pass
            await session.close()
            self.sessions.discard(session)

    @staticmethod
    async def _client_to_backend(reader: asyncio.StreamReader, writer: asyncio.StreamWriter):
        try:
            while True:
                data = await reader.read(65536)
                if not data:
                    break
                low = data[:200]
                if low.startswith((b"OPTIONS", b"GET", b"POST", b"SETUP", b"RECORD", b"TEARDOWN",
                                   b"SET_PARAMETER", b"GET_PARAMETER", b"ANNOUNCE", b"FLUSH", b"PAUSE")):
                    first = low.split(b"\r\n", 1)[0].decode("latin-1", "replace")
                    log(f"  iPhone -> receiver: {first}")
                writer.write(data)
                await writer.drain()
        except Exception:
            pass
        finally:
            try:
                if writer.can_write_eof():
                    writer.write_eof()
            except Exception:
                pass

    async def _backend_to_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter,
                                 session: RelaySession):
        buf = bytearray()
        try:
            while True:
                data = await reader.read(65536)
                if not data:
                    break
                buf.extend(data)
                await self._process_backend_buffer(buf, writer, session)
            # Flush any trailing partial bytes.
            if buf:
                writer.write(bytes(buf))
                await writer.drain()
        except Exception:
            pass
        finally:
            try:
                if writer.can_write_eof():
                    writer.write_eof()
            except Exception:
                pass

    async def _process_backend_buffer(self, buf: bytearray, writer: asyncio.StreamWriter,
                                      session: RelaySession):
        while buf:
            if bytes(buf[:5]) in (b"RTSP/", b"HTTP/"):
                hdr_end = buf.find(b"\r\n\r\n")
                if hdr_end < 0:
                    return                      # wait for full header
                header = bytes(buf[:hdr_end + 4])
                m = re.search(rb"(?im)^content-length:\s*(\d+)\s*$", header)
                clen = int(m.group(1)) if m else 0
                total = hdr_end + 4 + clen
                if len(buf) < total:
                    return                      # wait for full body
                body = bytes(buf[hdr_end + 4:total])
                del buf[:total]
                first_line = header.split(b"\r\n", 1)[0].decode("latin-1", "replace")
                out = header + body
                if clen > 0 and b"plist" in header.lower():
                    rewritten = await session.rewrite_response(header, body)
                    if rewritten is not None:
                        out = rewritten
                        log(f"  receiver -> iPhone: {first_line} (SETUP ports relayed)")
                    else:
                        log(f"  receiver -> iPhone: {first_line} ({clen}B plist, unchanged)")
                writer.write(out)
                await writer.drain()
            else:
                # Interleaved data or anything unexpected: forward up to the next RTSP response.
                pos = buf.find(b"RTSP/")
                if pos < 0:
                    keep = 4
                    if len(buf) > keep:
                        writer.write(bytes(buf[:-keep]))
                        await writer.drain()
                        del buf[:-keep]
                    return
                if pos > 0:
                    writer.write(bytes(buf[:pos]))
                    await writer.drain()
                    del buf[:pos]

    # ---- public RTSP listener ----------------------------------------------

    async def start_rtsp_server(self) -> int:
        last_exc = None
        for port in range(self.args.rtsp_port, self.args.rtsp_port + 20):
            try:
                self.rtsp_server = await asyncio.start_server(
                    self.handle_rtsp_client, host="0.0.0.0", port=port, reuse_address=False)
                return port
            except OSError as exc:
                last_exc = exc
                log(f"Port {port} is busy on the PC, trying {port + 1} ...")
        raise RuntimeError(f"no free RTSP port: {last_exc}")

    # ---- lifecycle ----------------------------------------------------------

    async def run(self):
        log("=" * 74)
        log("  AURA Mirror Bridge  -  AirPlay receiver in the emulator, visible on your Wi-Fi")
        log("=" * 74)
        log(f"adb: {self.args.adb}   serial: {self.args.serial}")
        log(f"PC LAN IP: {self.lan_ip}")

        # 1. adb base forward + launch receiver.
        self.ensure_app()

        # 2. LAN RTSP listener.
        self.public_rtsp_port = await self.start_rtsp_server()
        log(f"RTSP relay listening on 0.0.0.0:{self.public_rtsp_port} -> emulator:{REMOTE_PORT}")

        # 3. mDNS advertisement.
        self.mdns = MdnsAdvertiser(self.name, self.lan_ip, self.public_rtsp_port)
        try:
            self.mdns.start()
        except Exception as exc:
            log(f"ERROR: mDNS registration failed: {exc}")
            log("       Another mDNS service may be holding port 5353. Close other AirPlay receiver")
            log("       software (3uAirPlayer, LocalSend, iTunes, etc.) and retry.")
            raise SystemExit(3)

        shown_name = self.mdns.advertised_name if self.mdns else self.name
        log("")
        log("READY.  On the iPhone:")
        log("  1. Connect to the same Wi-Fi as this PC.")
        log("  2. Open Control Center -> Screen Mirroring.")
        log(f"  3. Pick \"{shown_name}\".  The emulator window should show the iPhone screen.")
        log("Keep this window open while mirroring. Press Ctrl+C to stop.")
        log("")
        try:
            await self._stop.wait()
        except asyncio.CancelledError:
            pass

    def request_stop(self):
        self._stop.set()

    async def shutdown(self):
        log("Shutting down bridge ...")
        for session in list(self.sessions):
            try:
                await session.close()
            except Exception:
                pass
        if self.mdns:
            self.mdns.stop()
            log("mDNS advertisement withdrawn")
        if self.rtsp_server:
            self.rtsp_server.close()
        if self.adb_rtsp_host_port is not None:
            self.adb.forward_remove(self.adb_rtsp_host_port)
            self.adb_rtsp_host_port = None


def parse_args(argv=None):
    p = argparse.ArgumentParser(description="Expose the emulator AirPlay receiver to an iPhone on the LAN.")
    p.add_argument("--name", default=os.environ.get("MIRROR_NAME", "AURA Mirror"),
                   help="AirPlay receiver name shown on the iPhone (default: AURA Mirror)")
    p.add_argument("--lan-ip", default=os.environ.get("MIRROR_LAN_IP", ""),
                   help="PC LAN IPv4 address to advertise (default: auto-detect)")
    p.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL", "emulator-5554"),
                   help="adb serial of the emulator (default: emulator-5554)")
    p.add_argument("--adb", default=default_adb(), help="path to adb.exe")
    p.add_argument("--rtsp-port", type=int, default=7000,
                   help="public LAN RTSP port (default: 7000; first free port in 7000-7019 is used)")
    p.add_argument("--component", default="",
                   help="override the receiver component, e.g. com.iq5.mirror/dev.imirror.receiver.MainActivity")
    return p.parse_args(argv)


async def amain(args):
    # Verify device.
    adb = Adb(args.adb, args.serial)
    try:
        state = adb.run("get-state", timeout=8).stdout.strip()
    except Exception as exc:
        print(f"ERROR: cannot run adb ({args.adb}): {exc}")
        return 2
    if state != "device":
        print(f"ERROR: emulator '{args.serial}' is not online (adb state: '{state or 'none'}').")
        print("Start the emulator, then run this script again.")
        return 2

    if not args.lan_ip:
        args.lan_ip = detect_lan_ip()
    # Basic sanity check of the chosen IP (must be a local IPv4 address).
    if not re.match(r"^\d+\.\d+\.\d+\.\d+$", args.lan_ip) or args.lan_ip.startswith("127."):
        print(f"ERROR: invalid LAN IP '{args.lan_ip}'. Pass --lan-ip explicitly.")
        return 2

    bridge = MirrorBridge(args)
    loop = asyncio.get_running_loop()

    # Ctrl+C handling (Windows consoles deliver SIGINT to the event loop).
    try:
        import signal
        for sig in (signal.SIGINT, signal.SIGTERM):
            try:
                loop.add_signal_handler(sig, bridge.request_stop)
            except (NotImplementedError, RuntimeError, ValueError):
                pass
    except Exception:
        pass

    try:
        await bridge.run()
    finally:
        await bridge.shutdown()
    return 0


def main():
    args = parse_args()
    try:
        rc = asyncio.run(amain(args))
    except KeyboardInterrupt:
        rc = 0
    except SystemExit as exc:
        rc = exc.code if isinstance(exc.code, int) else 1
    except Exception as exc:
        print(f"ERROR: {exc}")
        rc = 1
    sys.exit(rc)


if __name__ == "__main__":
    main()
