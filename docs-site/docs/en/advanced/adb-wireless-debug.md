# Debugging Other Devices with adb Wireless

With adb installed in HuliCode's Linux container, connect via wireless debugging (Android 11+) to another Android phone, or to the phone running HuliCode itself — no computer needed.

## Use Cases

- **Debug another phone**: install apps, capture logs, screenshot, simulate input, transfer files.
- **Debug this phone**: run the same operations from HuliCode on the phone in use.
- Root-requiring operations do not apply: adb runs as `shell` (uid 2000).

## Environment Baseline

| Item | Value |
| --- | --- |
| System | Debian GNU/Linux 12 (bookworm) aarch64 (PRoot container) |
| adb | 34.0.5 (Debian backports; the repository default is too old, lacking the `pair` command) |
| Target device | Android 11+ (verified on Android 15 and 16) |
| Network | Debugging another phone needs both on the same LAN; debugging this phone uses `127.0.0.1`, LAN-independent |
| Permissions | shell (uid 2000), not root |

## 1. Install adb

The container repository's adb is too old, lacking wireless debugging's `pair` command; install from backports:

```bash
apt update
apt install -y -t bookworm-backports adb
adb version
# Should print Version 34.x
```

**Note**: adb installs into the container system directory; reinstalling the container requires reinstalling it, and pairing records are lost too.

## 2. Pairing (once only)

On the target phone first:

1. Settings → About phone → tap "Build number" 7 times to enable Developer options;
2. Developer options → enable "Wireless debugging";
3. Tap "Pair device with pairing code"; the screen shows the **IP address and port** and a **6-digit pairing code**.

Split-screen the "Wireless debugging" settings with HuliCode to watch while operating — once the pairing dialog is switched away or closed, port and code invalidate immediately. The pairing port can also be auto-discovered with the script at the end; only the 6-digit code must be read from screen.

Back in the HuliCode terminal, substitute the on-screen port and code:

```bash
adb pair 192.168.1.23:37123 123456
# Success prints Successfully paired to ...
```

**Note**: pairing port and code live briefly and invalidate the moment the dialog closes; reopen as needed. After successful pairing the device remembers this host; no re-pairing afterwards.

## 3. Connect

```bash
adb connect 192.168.1.23:40001
adb devices -l
```

`192.168.1.23:40001` is the "IP address and port" on the wireless debugging main page — note it differs from the pairing port.

The connection port changes each time wireless debugging reopens; re-check the phone screen or auto-discover with the end script.

## 4. Debugging This Phone

For the phone running HuliCode, use `127.0.0.1` (container and phone share networking, LAN-independent):

```bash
adb pair 127.0.0.1:37123 123456
adb connect 127.0.0.1:40001
adb devices
```

**Note**: the phone's LAN IP also connects, but the same device then appears twice (one `127.0.0.1`, one LAN IP); specify with `adb -s <serial>` or `adb disconnect` the extra.

The value: Android restricts ordinary apps from calling system commands directly (`screencap`, `pm`, `dumpsys`, etc. are denied), while executing as `shell` via adb is unrestricted.

## Common Operations

```bash
adb shell getprop ro.product.model      # Device model
adb shell pm list packages              # Installed apps
adb shell logcat -d                     # Dump current log
adb exec-out screencap -p > screen.png  # Screenshot
adb push local.txt /sdcard/             # Upload file
adb pull /sdcard/photo.jpg ./           # Download file
adb shell input keyevent KEYCODE_HOME   # Simulate key press
```

Install apps with `adb install app.apk`; some devices also need "Install via USB" allowed in Developer options.

These commands run as the `shell` user, able to read/write `/sdcard` but not restricted directories like `/data/data`.

## FAQ

**Error `protocol fault (couldn't read status message)`**

The most common cause is an expired pairing port (dialog closed or reopened); reopen the dialog and pair again with the new port and code. If the port is confirmed fresh and it still errors, retry the same command — some adb versions have this known issue and the second try often succeeds.

**Error `failed to connect to ...: Connection refused`**

Connection port expired, or the device is unpaired. Re-check the wireless debugging main page port; re-pair if needed.

**Every new terminal needs reconnecting**

The adb service exits with the terminal session; new sessions need `adb connect` again. Run `adb start-server`, `adb connect` and follow-up commands in the same terminal.

**`adb mdns services` list is empty**

adb's built-in mDNS discovery cannot work in the container — its required port 5353 is taken by the phone system's mDNS service. Manual connection is unaffected; use the script below for auto-discovery.

## Appendix: Auto-discovering Ports

With wireless debugging on, the device broadcasts `_adb-tls-pairing._tcp` (pairing service, only while the pairing dialog is open) and `_adb-tls-connect._tcp` (connection service) on the LAN. Save the script below as `discover_adb.py`; running it lists both "IP:port" values:

```python
#!/usr/bin/env python3
"""Scan the LAN for adb wireless debugging endpoints"""
import socket
import struct
import time

SERVICES = {
    'Pairing port': '_adb-tls-pairing._tcp.local',
    'Connection port': '_adb-tls-connect._tcp.local',
}


def encode(name):
    out = b''
    for part in name.split('.'):
        out += bytes([len(part)]) + part.encode()
    return out + b'\x00'


def read_name(data, off):
    labels, jumped, start = [], False, off
    while True:
        length = data[off]
        if length == 0:
            off += 1
            break
        if length & 0xC0 == 0xC0:
            ptr = struct.unpack('!H', data[off:off + 2])[0] & 0x3FFF
            if not jumped:
                start = off + 2
            off, jumped = ptr, True
            continue
        labels.append(data[off + 1:off + 1 + length].decode())
        off += 1 + length
    return '.'.join(labels), (start if jumped else off)


def scan(service, seconds=6):
    # Class high bit requests unicast responses: the pairing service answers ordinary queries only via multicast,
    # unreceivable without binding 5353; the connection service replies unicast
    query = (struct.pack('!HHHHHH', 0, 0, 1, 0, 0, 0)
             + encode(service)
             + struct.pack('!HH', 12, 0x8001))
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP,
                    struct.pack('4s4s', socket.inet_aton('224.0.0.251'),
                                socket.inet_aton('0.0.0.0')))
    sock.bind(('', 0))
    sock.settimeout(0.3)
    endpoints = set()
    deadline = time.time() + seconds
    while time.time() < deadline:
        sock.sendto(query, ('224.0.0.251', 5353))
        try:
            data, addr = sock.recvfrom(9000)
        except socket.timeout:
            continue
        qd, an, ns, ar = struct.unpack('!HHHH', data[4:12])
        off = 12
        for _ in range(qd):
            _, off = read_name(data, off)
            off += 4
        for _ in range(an + ns + ar):
            name, off = read_name(data, off)
            rtype, _, _, rdlen = struct.unpack('!HHIH', data[off:off + 10])
            off += 10
            rdata = data[off:off + rdlen]
            off += rdlen
            if rtype == 33 and service.split('.')[0] in name:
                port = struct.unpack('!HHH', rdata[:6])[2]
                endpoints.add(f'{addr[0]}:{port}')
    sock.close()
    return endpoints


for label, service in SERVICES.items():
    for endpoint in sorted(scan(service)):
        print(f'{label}  {endpoint}')
```

Usage:

```bash
python3 discover_adb.py
# Pairing port  192.168.1.23:37123
# Connection port  192.168.1.23:40001
adb pair 192.168.1.23:37123 123456
adb connect 192.168.1.23:40001
```

**Note**: the pairing service broadcasts only while the "Pair device with pairing code" dialog is open, so run the script then; the 6-digit code always comes from the phone screen. Multiple results may appear (including stale pre-reboot ports); try `adb connect` on each.

## In-app wireless debugging self-connect security boundary

The in-app self-connect only talks to **this device's** adbd: mDNS announcements must come from a local interface address (announcements from other devices on the same Wi-Fi are ignored), the actual connection goes only via loopback `127.0.0.1`, and after connecting it verifies the shell identity, this package's install path, and this device's Android ID before running the allow-listed `pm grant`. The pairing code is used only briefly in memory; do not share screenshots of the pairing dialog.
