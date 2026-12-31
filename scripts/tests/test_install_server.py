import importlib.util
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).resolve().parents[1] / "install-server.py"
SPEC = importlib.util.spec_from_file_location("installer", SCRIPT)
INSTALLER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(INSTALLER)


class PromptTests(unittest.TestCase):
    def dry_run(self, answers):
        return subprocess.run([sys.executable, SCRIPT, "--dry-run"], input=answers,
                              text=True, capture_output=True, timeout=5)

    def test_iran_role_reprompts_on_collision_and_invalid_bind(self):
        result = self.dry_run("iran\n\nfast\nnot-an-ip\n::\n3001\n4443\n")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("--resume-peer --connection-profile fast --xray-listen [::]:4443 client", result.stdout)
        self.assertIn("different from the web panel", result.stderr)
        self.assertIn("numeric IPv4 or IPv6", result.stderr)

    def test_foreign_role_reprompts_on_self_loop_and_rejects_shell_input(self):
        result = self.dry_run("foreign\n3001\n0.0.0.0\n\n3001\n24443\n$(whoami)\n001234\n")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("--xray-target 127.0.0.1:24443 --xray-peer 1234 server", result.stdout)
        self.assertIn("would point to the web panel", result.stderr)
        self.assertIn("numeric Bale ID", result.stderr)
        self.assertNotIn("$(whoami)", result.stdout)

    def test_missing_input_exits_with_no_install(self):
        result = self.dry_run("iran\n")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Installation interrupted", result.stderr)

    def test_explicit_cancellation(self):
        result = subprocess.run([sys.executable, SCRIPT], input="iran\n\n\n\n\nno\n",
                                text=True, capture_output=True, timeout=5)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Installation cancelled", result.stdout)

    def test_occupied_port_is_reported(self):
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            with self.assertRaisesRegex(OSError, "Cannot bind"):
                INSTALLER.check_ports([listener.getsockname()])

    def test_bad_ports_are_rejected(self):
        for value in ("0", "65536", "-2", "1.5", "NaN"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                INSTALLER.port_number(value)


class InstallTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.staging = self.root / "staging"
        self.staging.mkdir()
        self.binary = self.root / "new-binary"
        self.binary.write_text("new binary")
        self.destinations = [self.root / "usr" / "bale-tunnel",
                             self.root / "system" / "bale-tunnel.service",
                             self.root / "config" / "service.env"]
        for path in self.destinations:
            path.parent.mkdir()
        self.commands = []
        self.previously_active = False
        self.config = (["--port", "3001", "--xray-target", "127.0.0.1:24443",
                        "--xray-peer", "123", "server"],
                       3001, "xrayTarget", "127.0.0.1:24443", [], None)
        self.addCleanup(patch.stopall)
        patch.multiple(INSTALLER, BINARY=self.destinations[0], UNIT=self.destinations[1],
                       ENV_FILE=self.destinations[2]).start()
        patch.object(INSTALLER, "systemctl", side_effect=self.fake_systemctl).start()

    def fake_systemctl(self, *args, **kwargs):
        self.commands.append(args[0])
        if args[0] in ("is-active", "is-enabled") and not kwargs.get("check", True):
            return subprocess.CompletedProcess(args, 0 if self.previously_active else 1)
        return subprocess.CompletedProcess(args, 0)

    def test_fresh_install_starts_then_enables_after_health_check(self):
        with patch.object(INSTALLER, "check_running") as health:
            INSTALLER.install_service(self.binary, self.staging, self.config, ())
        health.assert_called_once_with(3001, "server", "xrayTarget", "127.0.0.1:24443")
        expected = 'BALE_TUNNEL_ARGS="--port 3001 --xray-target 127.0.0.1:24443 --xray-peer 123 server"\n'
        self.assertEqual(self.destinations[2].read_text(), expected)
        self.assertEqual(self.destinations[2].stat().st_mode & 0o777, 0o600)
        self.assertEqual(self.destinations[0].read_text(), "new binary")
        self.assertEqual(self.commands[-3:], ["start", "is-active", "enable"])

    def test_failed_upgrade_restores_previous_files_and_running_service(self):
        self.previously_active = True
        for path in self.destinations:
            path.write_text(f"old {path.name}")
            path.chmod(0o640)
        with patch.object(INSTALLER, "check_running", side_effect=RuntimeError("test health failure")):
            with self.assertRaisesRegex(RuntimeError, "test health failure"):
                INSTALLER.install_service(self.binary, self.staging, self.config, ())
        for path in self.destinations:
            self.assertEqual(path.read_text(), f"old {path.name}")
            self.assertEqual(path.stat().st_mode & 0o777, 0o640)
        self.assertEqual(self.commands[-3:], ["stop", "daemon-reload", "start"])
        self.assertNotIn("disable", self.commands)

    def test_failed_fresh_install_leaves_no_service_files(self):
        with patch.object(INSTALLER, "check_running", side_effect=RuntimeError("unhealthy")):
            with self.assertRaisesRegex(RuntimeError, "unhealthy"):
                INSTALLER.install_service(self.binary, self.staging, self.config, ())
        self.assertTrue(all(not path.exists() for path in self.destinations))
        self.assertNotIn("enable", self.commands)


@unittest.skipUnless(os.environ.get("BALE_TUNNEL_TEST_BINARY"), "set BALE_TUNNEL_TEST_BINARY for native smoke tests")
class NativeSmokeTests(unittest.TestCase):
    def free_port(self):
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            return sock.getsockname()[1]

    def test_installer_arguments_start_real_headless_binary_in_both_roles(self):
        binary = Path(os.environ["BALE_TUNNEL_TEST_BINARY"]).resolve()
        INSTALLER.check_binary(binary)
        for role in ("iran", "foreign"):
            with self.subTest(role=role), tempfile.TemporaryDirectory() as state:
                panel = self.free_port()
                relay = self.free_port()
                answers = [role, str(panel)]
                answers += ["balanced", "127.0.0.1", str(relay)] if role == "iran" else [
                    "127.0.0.1", str(relay), "123"]
                with patch("builtins.input", side_effect=answers):
                    config = INSTALLER.collect_config()
                args, port, field, address, _, _ = config
                proc = subprocess.Popen([binary, "--headless", "--config-dir", state, *args],
                                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                try:
                    INSTALLER.check_running(port, args[-1], field, address, attempts=8)
                    self.assertIsNone(proc.poll())
                    if role == "iran":
                        with socket.create_connection(("127.0.0.1", relay), timeout=2) as conn:
                            self.assertEqual(conn.recv(1), b"")
                finally:
                    proc.terminate()
                    proc.wait(timeout=10)


if __name__ == "__main__":
    unittest.main()
