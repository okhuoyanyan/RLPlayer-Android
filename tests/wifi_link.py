"""Find and verify the wireless ADB link for one Android phone."""

import argparse
from datetime import datetime
from ipaddress import IPv4Address, IPv4Network
import os
from pathlib import Path
import re
import subprocess
import sys
import time


TLS_SERVICE = "_adb-tls-connect._tcp"
PRIVATE_NETWORKS = tuple(IPv4Network(net) for net in (
    "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16",
))


def private_endpoint(value):
    if not re.fullmatch(r"[0-9.]+:[0-9]{1,5}", value):
        return None
    host, port_text = value.split(":")
    try:
        address = IPv4Address(host)
    except ValueError:
        return None
    port = int(port_text)
    if not 1 <= port <= 65535 or port == 5555:
        return None
    if any(address in network for network in PRIVATE_NETWORKS):
        return f"{address}:{port}"
    return None


def mdns_endpoints(output, serial):
    endpoints = {}
    prefix = f"adb-{serial}"
    for line in output.splitlines():
        parts = line.split()
        if len(parts)>=4 and re.fullmatch(r"\(\d+\)",parts[1]):
            parts[0] += " "+parts.pop(1)
        if len(parts) < 3 or parts[1].rstrip(".") != TLS_SERVICE:
            continue
        name = parts[0]
        if name != prefix and not name.startswith(prefix + "-"):
            continue
        endpoint = private_endpoint(parts[2])
        if endpoint:
            endpoints[f"{name}.{TLS_SERVICE}"] = endpoint
    return endpoints


def address_argument(value):
    endpoint = private_endpoint(value)
    if endpoint is None:
        raise argparse.ArgumentTypeError("expected a private IPv4 address and a valid port other than 5555")
    return endpoint


def connected_devices(output, services):
    devices = {}
    for line in output.splitlines():
        parts = line.split()
        if len(parts) < 2 or parts[1] != "device":
            continue
        transport = parts[0]
        endpoint = private_endpoint(transport) or services.get(transport.rstrip("."))
        if endpoint:
            devices[transport] = endpoint
    return devices


def adb_command(executable, deadline=None):
    def run(*args):
        timeout = 4 if deadline is None else min(4, deadline - time.monotonic())
        if timeout <= 0:
            return ""
        try:
            result = subprocess.run(
                [executable, *args], capture_output=True, text=True,
                encoding="utf-8", errors="replace", timeout=timeout, check=False,
            )
        except subprocess.TimeoutExpired:
            return ""
        return result.stdout.strip() if result.returncode == 0 else ""

    return run


def find_link(run, serial, preferred=None):
    services = mdns_endpoints(run("mdns", "services"), serial)
    devices = connected_devices(run("devices", "-l"), services)
    for transport, endpoint in sorted(devices.items(), key=lambda item: item[1] != preferred):
        if endpoint!=preferred and endpoint not in services.values():
            continue
        if run("-s", transport, "shell", "getprop", "ro.serialno") == serial:
            return transport, endpoint

    candidates = dict.fromkeys([preferred, *services.values()])
    for endpoint in candidates:
        if endpoint is None or endpoint in devices.values():
            continue
        run("connect", endpoint)
        if run("-s", endpoint, "shell", "getprop", "ro.serialno") == serial:
            return endpoint, endpoint
    return None


def wifi_frequency(run, transport):
    status = run("-s", transport, "shell", "cmd", "wifi", "status")
    match = re.search(r"\bfrequency\s*[:=]\s*([0-9]+)\s*MHz\b", status, re.IGNORECASE)
    return int(match[1]) if match else None


def self_test():
    import unittest
    from unittest.mock import Mock

    class LinkTests(unittest.TestCase):
        def test_mdns_filters_nonmatching_and_ineligible_services(self):
            services = """adb-EXAMPLE-x _adb-tls-pairing._tcp 192.168.20.2:37000
adb-EXAMPLE-x _adb-tls-connect._tcp 192.168.20.2:5555
adb-EXAMPLE-x _adb-tls-connect._tcp 203.0.113.3:37000
adb-OTHER-x _adb-tls-connect._tcp 192.168.20.3:37000
adb-EXAMPLE-x _adb-tls-connect._tcp 192.168.20.2:37001"""
            self.assertEqual(mdns_endpoints(services, "EXAMPLE"), {
                "adb-EXAMPLE-x._adb-tls-connect._tcp": "192.168.20.2:37001",
            })

        def test_verifies_new_endpoint_without_using_usb_or_wrong_phone(self):
            wrong = "192.168.20.9:36000"
            endpoint = "192.168.20.2:37001"
            replies = {
                ("mdns", "services"): f"adb-EXAMPLE-x {TLS_SERVICE} {endpoint}",
                ("devices", "-l"): f"EXAMPLE device usb:5-1\n{wrong} device",
                ("-s", wrong, "shell", "getprop", "ro.serialno"): "OTHER",
                ("-s", endpoint, "shell", "getprop", "ro.serialno"): "EXAMPLE",
            }
            run = Mock(side_effect=lambda *args: replies.get(args, ""))
            self.assertEqual(find_link(run, "EXAMPLE"), (endpoint, endpoint))
            run.assert_any_call("connect", endpoint)
            run.assert_any_call("-s", endpoint, "shell", "getprop", "ro.serialno")
            self.assertEqual(run.call_count, 4)
            renamed=mdns_endpoints(f"adb-EXAMPLE-x (2) {TLS_SERVICE} {endpoint}","EXAMPLE")
            self.assertIn(endpoint,renamed.values())

        def test_existing_mdns_transport_and_frequency(self):
            transport = f"adb-EXAMPLE-x.{TLS_SERVICE}"
            endpoint = "192.168.20.2:37001"
            run = Mock(side_effect=[
                f"adb-EXAMPLE-x {TLS_SERVICE} {endpoint}", f"{transport} device",
                "EXAMPLE", "SSID: sample, Frequency: 5180MHz",
            ])
            self.assertEqual(find_link(run, "EXAMPLE"), (transport, endpoint))
            self.assertEqual(wifi_frequency(run, transport), 5180)

    suite = unittest.defaultTestLoader.loadTestsFromTestCase(LinkTests)
    return 0 if unittest.TextTestRunner().run(suite).wasSuccessful() else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="Exact value of the phone's ro.serialno")
    parser.add_argument("--adb", help="Path to adb, defaults to platform-tools in ANDROID_HOME")
    parser.add_argument("--address", type=address_argument, help="Previous wireless debugging IP:port")
    parser.add_argument("--watch-seconds", type=int, default=0, metavar="0-7200")
    parser.add_argument("--self-test", action="store_true", help="Run mock checks without ADB")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    if not args.serial or not re.fullmatch(r"[A-Za-z0-9_-]+", args.serial):
        parser.error("--serial must be the phone's exact ro.serialno")
    if not 0 <= args.watch_seconds <= 7200:
        parser.error("--watch-seconds must be between 0 and 7200")
    executable = args.adb
    if not executable and os.environ.get("ANDROID_HOME"):
        executable = Path(os.environ["ANDROID_HOME"]) / "platform-tools" / (
            "adb.exe" if os.name == "nt" else "adb"
        )
    if not executable or not Path(executable).is_file():
        parser.error("Provide an existing adb path via --adb or set ANDROID_HOME")
    executable = str(Path(executable).resolve())

    try:
        if not args.watch_seconds:
            link = find_link(adb_command(executable), args.serial, args.address)
            if link is None:
                print("No verified wireless ADB link found.", file=sys.stderr)
                return 1
            print(link[1])
            return 0

        next_check = time.monotonic()
        deadline = next_check + args.watch_seconds
        run = adb_command(executable, deadline)
        preferred = args.address
        link = None
        while time.monotonic() < deadline:
            link = find_link(run, args.serial, preferred)
            timestamp = datetime.now().astimezone().isoformat(timespec="seconds")
            if link:
                transport, preferred = link
                frequency = wifi_frequency(run, transport)
                frequency_label = f"{frequency} MHz" if frequency is not None else "frequency unavailable"
                print(f"{timestamp} {preferred} {frequency_label}", flush=True)
            else:
                print(f"{timestamp} No verified wireless ADB link", file=sys.stderr, flush=True)
            next_check += 5
            now = time.monotonic()
            if next_check <= now:
                next_check += 5 * (1 + int((now - next_check) // 5))
            time.sleep(max(0, min(next_check, deadline) - now))
        return 0 if link else 1
    except OSError:
        print("Could not run the supplied adb executable.", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130


if __name__ == "__main__":
    sys.exit(main())
