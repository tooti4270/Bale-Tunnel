#!/usr/bin/env python3
"""Install the Bale Tunnel Linux web service from this checkout."""

import argparse
import http.client
import ipaddress
import json
import os
from pathlib import Path
import platform
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
SERVICE = "bale-tunnel.service"
BINARY = Path("/usr/local/bin/bale-tunnel")
UNIT = Path("/etc/systemd/system") / SERVICE
ENV_FILE = Path("/etc/bale-tunnel/service.env")


class IncompleteRollback(RuntimeError):
    """Preserve the staging directory for manual recovery."""


def port_number(value):
    if not re.fullmatch(r"[0-9]{1,5}", value) or not 1 <= int(value) <= 65535:
        raise ValueError("Enter a port from 1 to 65535.")
    return int(value)


def ip_address(value):
    if "%" in value:
        raise ValueError("Enter an IP address without a scope suffix.")
    try:
        address = ipaddress.ip_address(value)
    except ValueError:
        raise ValueError("Enter a numeric IPv4 or IPv6 address.") from None
    if address.is_multicast:
        raise ValueError("Multicast addresses cannot be used here.")
    if isinstance(address, ipaddress.IPv6Address) and address.ipv4_mapped:
        return address.ipv4_mapped
    return address


def target_address(value):
    address = ip_address(value)
    if address.is_unspecified:
        raise ValueError("Use the Xray inbound's actual address, such as 127.0.0.1.")
    return address


def peer_id(value):
    if not re.fullmatch(r"[0-9]{1,10}", value) or not 1 <= int(value) <= 2_147_483_647:
        raise ValueError("Enter the numeric Bale ID for the Iran server account.")
    return str(int(value))


def choice(value, options):
    value = value.lower()
    if value not in options:
        raise ValueError("Enter one of " + ", ".join(options) + ".")
    return options[value]


def ask(label, validate, default=None):
    suffix = f" [{default}]" if default is not None else ""
    while True:
        value = input(f"{label}{suffix}: ").strip()
        try:
            return validate(value or default or "")
        except ValueError as error:
            print(error, file=sys.stderr)


def endpoint(address, port):
    return f"[{address}]:{port}" if address.version == 6 else f"{address}:{port}"


def collect_config():
    role = ask("Server role (iran/foreign)", lambda value: choice(value, {"iran": "client", "foreign": "server"}))
    panel_port = ask("Loopback web panel port", port_number, "3001")
    args = ["--port", str(panel_port)]
    if role == "client":
        profile = ask("Reconnect profile (fast/balanced/stable)",
                      lambda value: choice(value, {name: name for name in ("fast", "balanced", "stable")}), "balanced")
        address = ask("TCP ingress bind IP", ip_address, "127.0.0.1")
        while True:
            relay_port = ask("TCP ingress port for Xray clients", port_number, "24443")
            if relay_port != panel_port:
                break
            print("Choose a TCP ingress port different from the web panel port.", file=sys.stderr)
        address_port = endpoint(address, relay_port)
        args += ["--resume-peer", "--connection-profile", profile, "--xray-listen", address_port]
        field = "xrayListen"
        binds = [("127.0.0.1", panel_port), (str(address), relay_port)]
        target = None
    else:
        address = ask("Xray inbound IP on this server", target_address, "127.0.0.1")
        while True:
            relay_port = ask("Xray inbound port", port_number, "24443")
            if str(address) != "127.0.0.1" or relay_port != panel_port:
                break
            print("The Xray destination would point to the web panel. Choose different ports.", file=sys.stderr)
        identity = ask("Iran server Bale account ID", peer_id)
        address_port = endpoint(address, relay_port)
        args += ["--xray-target", address_port, "--xray-peer", identity]
        field = "xrayTarget"
        binds = [("127.0.0.1", panel_port)]
        target = (str(address), relay_port)
    return args + [role], panel_port, field, address_port, binds, target


def check_ports(binds):
    for host, port in binds:
        family = socket.AF_INET6 if ":" in host else socket.AF_INET
        try:
            with socket.socket(family, socket.SOCK_STREAM) as listener:
                listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                listener.bind((host, port))
        except OSError as error:
            raise OSError(f"Cannot bind {host}:{port}: {error.strerror}") from error


def systemctl(*args, prefix=(), check=True):
    return subprocess.run([*prefix, "systemctl", *args], check=check)


def check_binary(binary):
    if not binary.is_file() or not os.access(binary, os.X_OK):
        raise ValueError(f"Executable binary not found at {binary}")
    help_text = subprocess.check_output([binary, "--help"], text=True, timeout=10)
    if not all(flag in help_text for flag in ("--xray-listen", "--xray-target", "--xray-peer", "--resume-peer")):
        raise ValueError("This binary does not support the two-server Xray relay.")


def build_binary(directory):
    if not shutil.which("cargo"):
        raise ValueError("Install a current Rust toolchain or pass --binary with a compatible build.")
    subprocess.run(["cargo", "build", "--locked", "--release", "--no-default-features",
                    "--manifest-path", str(ROOT / "bale-tunnel-rust/Cargo.toml"),
                    "--target-dir", str(directory)], check=True)
    return directory / "release/bale-tunnel"


def check_running(panel_port, mode, field, address_port, attempts=30):
    error = "panel did not respond"
    for _ in range(attempts):
        connection = http.client.HTTPConnection("127.0.0.1", panel_port, timeout=1)
        try:
            connection.request("GET", "/state")
            reply = connection.getresponse()
            state = json.loads(reply.read(65536))
            if reply.status == 200 and state.get("mode") == mode and state.get(field) == address_port:
                return
            error = "panel responded with an unexpected role or configured address"
        except (OSError, ValueError, http.client.HTTPException, AttributeError) as failure:
            error = str(failure)
        finally:
            connection.close()
        time.sleep(0.5)
    raise RuntimeError(f"Service health check failed: {error}")


def install_service(binary, staging, config, prefix):
    args, panel_port, field, address_port, binds, _ = config
    environment = staging / "service.env"
    environment.write_text(f'BALE_TUNNEL_ARGS="{" ".join(args)}"\n', encoding="utf-8")
    files = [(binary, BINARY, "0755"), (ROOT / "deploy" / SERVICE, UNIT, "0644"),
             (environment, ENV_FILE, "0600")]
    active = systemctl("is-active", "--quiet", SERVICE, check=False).returncode == 0
    enabled = systemctl("is-enabled", "--quiet", SERVICE, check=False).returncode == 0
    backups = {}
    modified = []
    stopped = False
    start_attempted = False

    def elevated(*command, check=True):
        return subprocess.run([*prefix, *command], check=check)

    for index, (_, destination, _) in enumerate(files):
        if elevated("test", "-e", destination, check=False).returncode == 0:
            backup = staging / f"backup-{index}"
            elevated("cp", "-p", "--", destination, backup)
            backups[destination] = backup

    try:
        if active:
            systemctl("stop", SERVICE, prefix=prefix)
            stopped = True
        check_ports(binds)
        elevated("install", "-d", "-m", "0750", ENV_FILE.parent)
        for source, destination, mode in files:
            modified.append(destination)
            elevated("install", "-m", mode, "--", source, destination)
        systemctl("daemon-reload", prefix=prefix)
        start_attempted = True
        systemctl("start", SERVICE, prefix=prefix)
        check_running(panel_port, args[-1], field, address_port)
        systemctl("is-active", "--quiet", SERVICE)
        if not enabled:
            systemctl("enable", SERVICE, prefix=prefix)
    except BaseException as original_error:
        print("Installation failed. Restoring previous service files and state.", file=sys.stderr)
        if start_attempted:
            systemctl("stop", SERVICE, prefix=prefix, check=False)
            if not enabled:
                systemctl("disable", SERVICE, prefix=prefix, check=False)
        restore_failed = False
        for destination in reversed(modified):
            if destination in backups:
                result = elevated("cp", "-p", "--", backups[destination], destination, check=False)
            else:
                result = elevated("unlink", destination, check=False)
                # A failed install may never have created the destination.
                if result.returncode and elevated("test", "!", "-e", destination, check=False).returncode == 0:
                    continue
            restore_failed |= result.returncode != 0
        if modified:
            restore_failed |= systemctl("daemon-reload", prefix=prefix, check=False).returncode != 0
        if stopped:
            restore_failed |= systemctl("start", SERVICE, prefix=prefix, check=False).returncode != 0
        if restore_failed:
            raise IncompleteRollback(f"Rollback was incomplete. Backups retained at {staging}. Check systemctl status {SERVICE}.") from original_error
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--binary", type=Path, help="Use an existing native Bale Tunnel executable")
    parser.add_argument("--dry-run", action="store_true", help="Validate inputs and show the plan without installing")
    options = parser.parse_args()
    if platform.system() != "Linux":
        raise ValueError("This installer supports Linux servers with systemd.")
    print("Bale Tunnel server installer")
    config = collect_config()
    args, panel_port, field, address_port, binds, target = config
    print(f"\nRole: {args[-1]}\nPanel: http://127.0.0.1:{panel_port}\n{field}: {address_port}")
    print(f'Service arguments: {" ".join(args)}')
    if options.binary:
        check_binary(options.binary.resolve())
    if options.dry_run:
        print("Dry run complete. No system files changed.")
        return
    if not ask("Apply this installation (yes/no)", lambda value: choice(value, {"yes": True, "no": False}), "no"):
        print("Installation cancelled.")
        return
    if not shutil.which("systemctl"):
        raise ValueError("systemctl is required.")
    systemctl("show", "--property=Version", "--value")
    if target:
        try:
            with socket.create_connection(target, timeout=2):
                pass
        except OSError:
            print("The Xray inbound did not accept a local TCP connection.")
            if not ask("Continue and configure Xray later (yes/no)",
                       lambda value: choice(value, {"yes": True, "no": False}), "no"):
                print("Installation cancelled.")
                return
    if systemctl("is-active", "--quiet", SERVICE, check=False).returncode != 0:
        check_ports(binds)
    prefix = () if os.geteuid() == 0 else ("sudo",)
    if prefix and not shutil.which("sudo"):
        raise ValueError("sudo is required to install and start the system service.")
    staging = Path(tempfile.mkdtemp(prefix="bale-tunnel-install-"))
    keep_staging = False
    try:
        binary = options.binary.resolve() if options.binary else build_binary(staging / "build")
        check_binary(binary)
        if prefix:
            subprocess.run(["sudo", "-v"], check=True)
        install_service(binary, staging, config, prefix)
    except IncompleteRollback:
        keep_staging = True
        raise
    finally:
        if not keep_staging:
            shutil.rmtree(staging)
    print(f"Service installed and active. Panel: http://127.0.0.1:{panel_port}")
    print("Sign in to Bale, configure the peer, and run Test Xray path from the Iran panel.")


if __name__ == "__main__":
    try:
        main()
    except (EOFError, KeyboardInterrupt):
        print("\nInstallation interrupted.", file=sys.stderr)
        sys.exit(1)
    except (ValueError, RuntimeError, OSError, subprocess.SubprocessError) as error:
        print(f"Error: {error}", file=sys.stderr)
        sys.exit(1)
