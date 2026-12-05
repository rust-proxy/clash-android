"""Run the VPN/TPROXY traffic matrix on a disposable KernelSU emulator."""

import argparse
import ipaddress
import itertools
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import socket
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from contextlib import ExitStack, contextmanager

from clash_ui import ClashUi
from ksu_manager import authorize

ROOT = Path(__file__).resolve().parents[2]
CLASH = "rs.clash.android.dev"
TRAFFIC = "rs.clash.traffictest"
TEST = f"{TRAFFIC}.test/androidx.test.runner.AndroidJUnitRunner"
POOL = "fdfe:dcba:9876::1/64"
PROFILE = f"""mode: rule
log-level: info
dns:
  enable: true
  fake-ip-range6: '{POOL}'
  nameserver:
    - 10.0.2.3
rules:
  - MATCH,DIRECT
"""


def wait_for(action, description, timeout=30):
    deadline = time.monotonic() + timeout
    while True:
        value = action()
        if value:
            return value
        if time.monotonic() >= deadline:
            raise RuntimeError(f"Timed out waiting for {description}")
        time.sleep(0.4)


def output(args, **kwargs):
    proc = subprocess.run(args, capture_output=True, timeout=kwargs.pop("timeout", 30), **kwargs)
    if proc.returncode:
        raise RuntimeError(f"{args[0]} failed ({proc.returncode}): "
                           + (proc.stdout + proc.stderr).decode("utf-8", "replace")[-1500:])
    return proc.stdout.decode("utf-8", "replace").strip()


def stop_process(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


class Device:
    def __init__(self, adb, serial):
        self.command = [adb, "-s", serial]

    def adb(self, *args, **kwargs):
        return output(self.command + list(args), **kwargs)

    def shell(self, *args, **kwargs):
        return self.adb("shell", "-T", shlex.join(args), **kwargs)

    def root(self, *args):
        return self.shell("su", "0", *args)

    def install(self, apk, *options):
        for attempt in range(2):
            try:
                self.adb("install", "-r", *options, apk, timeout=120)
                return
            except RuntimeError as error:
                # adbd may restart during a streamed install on the first boot.
                if attempt or "INSTALL_" in str(error):
                    raise
                self.adb("wait-for-device", timeout=120)


@contextmanager
def emulator(sdk, directory):
    name = os.environ.get("CLASH_TEST_AVD", "ClashKsu35")
    ramdisk = Path(os.environ.get("CLASH_TEST_RAMDISK", Path.home() / ".android/ksu-clash-api35/ramdisk-ksu.img"))
    if not ramdisk.is_file():
        raise RuntimeError("Set CLASH_TEST_RAMDISK to the KernelSU ramdisk matching CLASH_TEST_AVD")
    binary = ".exe" if os.name == "nt" else ""
    adb = sdk / "platform-tools" / ("adb" + binary)
    output([adb, "start-server"])
    with socket.socket() as console, (directory / "emulator.log").open("w") as log:
        console.bind(("127.0.0.1", 0))
        console.listen(1)
        console.settimeout(1)
        report = f"tcp:{console.getsockname()[1]},max=60"
        dns_server = os.environ.get("CLASH_TEST_DNS_SERVER")
        dns_args = ["-dns-server", dns_server] if dns_server else []
        process = subprocess.Popen([sdk / "emulator" / ("emulator" + binary), "-avd", name,
                                    "-ramdisk", ramdisk.resolve(), "-read-only", "-no-snapshot",
                                    "-no-window", "-no-audio", "-no-boot-anim", "-report-console", report, *dns_args],
                                   stdin=subprocess.DEVNULL, stdout=log, stderr=log)
        device = None
        try:
            def connect():
                if process.poll() is not None:
                    raise RuntimeError(f"Emulator exited during startup; see {log.name}")
                try:
                    return console.accept()[0]
                except socket.timeout:
                    return None

            with wait_for(connect, "emulator console port", 90) as connection:
                connection.settimeout(10)
                with connection.makefile("rb") as stream:
                    port = int(stream.read(16).strip())
            device = Device(adb, f"emulator-{port}")
            def booted():
                if process.poll() is not None:
                    raise RuntimeError(f"Emulator exited during boot; see {log.name}")
                # adbd can disconnect and reconnect during the first boot of a new AVD.
                probe = subprocess.run([*device.command, "shell", "getprop", "sys.boot_completed"],
                                       capture_output=True, timeout=30)
                return probe.returncode == 0 and probe.stdout.strip() == b"1"

            wait_for(booted, "Android boot", 240)
            if device.adb("emu", "avd", "name").splitlines()[0] != name:
                raise RuntimeError("Unexpected AVD name")
            try:
                yield device
            except Exception:
                try:
                    (directory / "logcat.txt").write_text(
                        device.shell("logcat", "-d", "-t", "4000", "-s", "AndroidRuntime:E", "TestRunner:E", "ClashTproxy:E", "clash:E"),
                        encoding="utf-8",
                    )
                except (RuntimeError, subprocess.TimeoutExpired) as diagnostic:
                    print(f"Could not collect logcat: {diagnostic}", file=sys.stderr)
                raise
        finally:
            if device is not None:
                try:
                    device.adb("emu", "kill", timeout=10)
                    process.wait(10)
                except (RuntimeError, subprocess.TimeoutExpired):
                    pass
            stop_process(process)


@contextmanager
def echo_server(directory, family, address):
    path = directory / f"echo-{family}.log"
    with path.open("w") as log:
        process = subprocess.Popen([sys.executable, "-u", ROOT / "traffic-test/echo_server.py", "--bind", address],
                                   stdout=log, stderr=log)
        try:
            def ready():
                data = path.read_text(encoding="utf-8", errors="replace")
                if process.poll() is not None:
                    raise RuntimeError(f"Echo server exited: {data}")
                return "Listening on" in data

            wait_for(ready, f"{family} echo server")
            yield path
        finally:
            stop_process(process)


def prepare(device):
    abi = device.shell("getprop", "ro.product.cpu.abi")
    device.install(ROOT / "app/build/outputs/apk/debug/app-debug.apk", "--abi", abi)
    # Only the read-only AVD overlay is changed. Preserve the pre-authorized app UID.
    device.shell("pm", "clear", CLASH)
    device.shell("pm", "grant", CLASH, "android.permission.POST_NOTIFICATIONS")
    device.shell("cmd", "locale", "set-app-locales", CLASH, "--locales", "en-US")
    device.shell("input", "keyevent", "KEYCODE_WAKEUP")
    device.shell("wm", "dismiss-keyguard")
    device.shell("svc", "power", "stayon", "true")
    manager = os.environ.get("CLASH_TEST_KSU_MANAGER")
    if manager:
        authorize(device, manager, CLASH, abi)
    if device.shell("run-as", CLASH, "su", "-c", "id -u") != "0":
        raise RuntimeError(f"KernelSU must grant {CLASH} root in the test AVD")
    device.install(ROOT / "traffic-test/build/outputs/apk/debug/traffic-test-debug.apk")
    device.install(ROOT / "traffic-test/build/outputs/apk/androidTest/debug/traffic-test-debug-androidTest.apk")
    module = "/data/local/tmp/clash-test-module.zip"
    device.adb("push", ROOT / "build/kernelsu/clash-android-tproxy.zip", module)
    device.root("/data/adb/ksud", "module", "install", module)
    # KernelSU stages upgrades until reboot. Avoid silently testing an older launcher.
    active = "/data/adb/modules/clash_android_tproxy/bin"
    if device.root("sh", "-c", f"test -d {active} && echo active || echo staged") == "active":
        device.root("cmp", f"{active}/{abi}/clash-tproxy",
                    f"/data/adb/modules_update/clash_android_tproxy/bin/{abi}/clash-tproxy")
    private = device.shell("run-as", CLASH, "pwd")
    for path, contents in [("files/matrix.yaml", PROFILE), ("shared_prefs/file_prefs.xml",
                           f'<map><string name="profile_path">{private}/files/matrix.yaml</string></map>')]:
        device.shell("run-as", CLASH, "mkdir", "-p", path.split("/")[0])
        device.shell("run-as", CLASH, "sh", "-c", f"cat > {path}", input=contents.encode())
    device.shell("am", "start", "-W", "-n", f"{CLASH}/rs.clash.android.MainActivity")


def network(device):
    connectivity = device.shell("dumpsys", "connectivity")
    tun = next((line for line in connectivity.splitlines()
                if "NetworkAgentInfo" in line and re.search(r"InterfaceName: tun\d+ ", line)), "")
    state = {"tun": bool(tun), "tun4": "0.0.0.0/0" in tun,
             "tun6": bool(re.search(r"::/0 -> :: tun\d+", tun))}
    for family, tool in [("v4", "iptables"), ("v6", "ip6tables")]:
        rules = device.root(tool, "-w", "5", "-t", "mangle", "-S")
        state[family] = any(line.startswith("-A PREROUTING ") and line.endswith("-j CLASHRS_PRE")
                            for line in rules.splitlines())
    filters = device.root("ip6tables", "-w", "5", "-t", "filter", "-S")
    state["block6"] = any(line.startswith("-A OUTPUT ") and line.endswith("-j CLASHRS_BLOCK6")
                          for line in filters.splitlines())
    return state


def wait_network(device, mode, ipv6=False):
    vpn, tproxy = mode == "vpn", mode == "tproxy"
    wanted = dict(tun=vpn, tun4=vpn, tun6=vpn and ipv6, v4=tproxy, v6=tproxy and ipv6, block6=tproxy and not ipv6)
    last = None
    def ready():
        nonlocal last
        try:
            last = network(device)
        except (RuntimeError, subprocess.TimeoutExpired) as error:
            last = str(error)
            return None
        return last if last == wanted else None
    try:
        return wait_for(ready, f"{mode} network")
    except RuntimeError as error:
        raise RuntimeError(f"Expected {wanted}, observed {last}") from error


def probes(device):
    raw = device.shell("am", "instrument", "-w", "-r", "-e", "class", f"{TRAFFIC}.TrafficProbeTest#probe", TEST,
                       timeout=105)
    match = re.search(r"^INSTRUMENTATION_STATUS: probes=(.+)$", raw, re.M)
    codes = re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)\s*$", raw, re.M)
    if not match or not raw.endswith("INSTRUMENTATION_CODE: -1") or codes[-1:] != ["0"] or any(int(c) < 0 for c in codes):
        raise RuntimeError(f"Instrumentation failed: {raw[-2000:]}")
    return json.loads(match[1])


def counters(device, ipv6):
    counts = {}
    for family, tool in [("v4", "iptables"), ("v6", "ip6tables")]:
        if family == "v6" and not ipv6:
            listing = device.root(tool, "-w", "5", "-t", "filter", "-nvxL", "CLASHRS_BLOCK6")
            counts["v6-reject"] = sum(int(m[1]) for m in re.finditer(r"^\s*(\d+)\s+\d+\s+REJECT ", listing, re.M))
        else:
            listing = device.root(tool, "-w", "5", "-t", "mangle", "-nvxL", "CLASHRS_PRE")
            for protocol, number in [("tcp", "6"), ("udp", "17")]:
                pattern = rf"^\s*(\d+)\s+\d+\s+TPROXY\s+(?:{protocol}|{number})\s+.*:17893\b"
                counts[f"{family}-{protocol}"] = sum(int(m[1]) for m in re.finditer(pattern, listing, re.M))
    return counts


def verify(case, logs, offsets):
    ipv6, fake_ip = case["ipv6"], case["fakeIp"]
    probes = case["probes"]
    for family, log in logs.items():
        # Compare only this invocation's receipts; an unreachable socket alone cannot prove blocking.
        receipts = log.read_bytes()[offsets[family]:].decode("utf-8").splitlines()
        case.setdefault("receipts", {})[family] = receipts
        for protocol in ("tcp", "udp"):
            result = probes[family][protocol]
            if ipv6 or family == "v4":
                token = result.get("value")
                if not token or not any(line.startswith(protocol.upper() + " ") and line.endswith(" id=" + token)
                                        for line in receipts):
                    raise AssertionError(f"{family} {protocol}: missing verified echo: {result}")
            elif result.get("error") not in ("ConnectException", "SocketException", "NoRouteToHostException",
                                             "PortUnreachableException", "IOException", "timeout") or receipts:
                raise AssertionError(f"Unexpected IPv6 traffic: {result}, {receipts}")
    addresses = probes["dns"].get("value", [])
    if not any(ipaddress.ip_address(a).version == 4 for a in addresses):
        raise AssertionError(f"DNS returned no IPv4 answer: {probes['dns']}")
    tls = probes["fakeIpTls"]
    if ipv6 and fake_ip:
        value = tls.get("value", {})
        if (value.get("host") != "example.com" or not value.get("protocol", "").startswith("TLS")
                or ipaddress.ip_address(value["address"]) not in ipaddress.ip_network(POOL, strict=False)):
            raise AssertionError(f"Fake-IP/TLS failed: {tls}")
    elif fake_ip and tls.get("error") != "no_addresses":
        raise AssertionError(f"Fake-IP returned an unexpected AAAA result with IPv6 disabled: {tls}")
    elif tls.get("error") not in ("no_addresses", "prefix_mismatch"):
        raise AssertionError(f"Unexpected AAAA/TLS result: {tls}")
    if fake_ip and not any(ipaddress.ip_address(a) in ipaddress.ip_network("198.18.0.0/16") for a in addresses):
        raise AssertionError(f"Missing fake IPv4 address: {addresses}")


def measure(device, case, logs):
    offsets = {family: log.stat().st_size for family, log in logs.items()}
    if case["mode"] == "tproxy":
        before = counters(device, case["ipv6"])
    case["probes"] = probes(device)
    if case["mode"] == "tproxy":
        after = counters(device, case["ipv6"])
        case["packetDelta"] = {key: after[key] - value for key, value in before.items()}
        if min(case["packetDelta"].values()) <= 0:
            raise AssertionError(f"Missing TPROXY rule hits: {case['packetDelta']}")
    verify(case, logs, offsets)


def baseline(device, logs, report, name):
    case = report[name] = dict(mode="off", ipv6=True, fakeIp=False)
    case["network"] = wait_network(device, "off")
    # A fresh AVD can reach sys.boot_completed before Android routes app traffic.
    # Wait only for the initial unproxied probe. Every matrix case and the final
    # restoration check must pass on their first measurement.
    deadline = time.monotonic() + 120
    while True:
        try:
            measure(device, case, logs)
            return
        except AssertionError as error:
            if name == "before" and "initialNetwork" not in case:
                snapshot = {
                    "failure": str(error), "probes":case["probes"],
                    "wifi":device.shell("cmd","wifi","status")[:500],
                    "default":[line for line in device.shell("dumpsys","connectivity").splitlines() if "Active default network:" in line],
                    "v4":device.shell("ip","-4","route","show","table","all").splitlines()[:20],
                    "v6":device.shell("ip","-6","route","show","table","all").splitlines()[:18],
                    "policy":device.shell("cmd","netpolicy","get","restrict-background"),
                }
                case["initialNetwork"]=snapshot
                print(json.dumps(snapshot), flush=True)
            if name != "before" or time.monotonic() >= deadline:
                raise
            results = case["probes"]
            transient = {"ConnectException", "NoRouteToHostException", "SocketException",
                         "PortUnreachableException", "DnsException", "timeout"}
            checks = [results[family][protocol] for family in ("v4", "v6") for protocol in ("tcp", "udp")]
            checks.append(results["dns"])
            if not any(check.get("error") in transient for check in checks):
                raise
            print("Waiting for the initial unproxied network", flush=True)
            time.sleep(2)


def check_settings(device, mode, ipv6, fake_ip):
    settings = ET.fromstring(device.shell("run-as", CLASH, "cat", "shared_prefs/settings.xml"))
    flags = {node.get("name"): node.get("value") == "true" for node in settings.findall("boolean")}
    observed = (flags.get("kernel_su_tproxy", False), flags.get("ipv6", True), flags.get("fake_ip", False))
    if observed != (mode == "tproxy", ipv6, fake_ip):
        raise AssertionError(f"Unexpected TPROXY, IPv6 and Fake-IP settings: {observed}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prebuilt", action="store_true", help="use test packages already built for this checkout")
    args = parser.parse_args()
    sdk_path = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    properties = ROOT / "local.properties"
    if not sdk_path and properties.is_file():
        match = re.search(r"^sdk\.dir\s*=\s*(.+)$", properties.read_text(encoding="utf-8"), re.M)
        if match:
            sdk_path = re.sub(r"\\([:\\ ])", r"\1", match[1].strip())
    if not sdk_path and shutil.which("adb"):
        sdk_path = Path(shutil.which("adb")).resolve().parents[1]
    if not sdk_path or not (Path(sdk_path) / "emulator").is_dir():
        raise SystemExit("Set ANDROID_HOME to the Android SDK containing emulator and platform-tools")
    sdk = Path(sdk_path)
    directory = ROOT / "build/emulator-tests" / f"{time.strftime('%Y%m%d-%H%M%S')}-{os.getpid()}"
    directory.mkdir(parents=True)
    report = {"avd": os.environ.get("CLASH_TEST_AVD", "ClashKsu35"), "cases": []}
    target = directory / "results.json"

    def save():
        target.write_text(json.dumps(report, indent=2), encoding="utf-8")

    print(f"Emulator test report: {target}", flush=True)
    env = dict(os.environ, ANDROID_HOME=str(sdk))
    env.pop("KEYSTORE_FILE", None)
    env.pop("ANDROID_SPLIT_ABI_ENABLE", None)
    try:
        if not args.prebuilt:
            if not (ROOT / "core/src/main/java/uniffi/clash_android_ffi/clash_android_ffi.kt").is_file():
                subprocess.run(["just", "generate-bindings", "--locked"], cwd=ROOT, env=env, check=True)
            subprocess.run([ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew"), ":app:assembleDebug",
                            ":app:packageKernelSuModule", ":traffic-test:assembleDebug", ":traffic-test:assembleDebugAndroidTest"],
                           cwd=ROOT, env=env, check=True)
        with ExitStack() as stack:
            logs = {family: stack.enter_context(echo_server(directory, family, address))
                    for family, address in [("v4", "127.0.0.1"), ("v6", "::1")]}
            device = stack.enter_context(emulator(sdk, directory))
            prepare(device)
            report["androidApi"] = device.shell("getprop", "ro.build.version.sdk")
            report["abi"] = device.shell("getprop", "ro.product.cpu.abi")
            ui = ClashUi(device.shell, CLASH)
            baseline(device, logs, report, "before")
            for mode, ipv6, fake_ip in itertools.product(("vpn", "tproxy"), (False, True), (False, True)):
                case = dict(mode=mode, ipv6=ipv6, fakeIp=fake_ip)
                report["cases"].append(case)
                print(f"{mode} ipv6={ipv6} fakeIp={fake_ip}", flush=True)
                ui.configure(mode, ipv6, fake_ip)
                case["network"] = wait_network(device, mode, ipv6)
                try:
                    check_settings(device, mode, ipv6, fake_ip)
                    measure(device, case, logs)
                    case["passed"] = True
                except AssertionError as error:
                    case.update(passed=False, error=str(error))
                    print(f"FAIL: {error}", flush=True)
                ui.stop()
                wait_network(device, "off")
                save()
            baseline(device, logs, report, "after")
            failed = sum(not case["passed"] for case in report["cases"])
            if failed:
                raise AssertionError(f"{failed}/8 combinations failed; see {target}")
            report["passed"] = True
    except Exception as error:
        report.update(passed=False, error=str(error))
        raise
    finally:
        save()
    print(f"Passed 8/8 combinations: {target}")


if __name__ == "__main__":
    main()
