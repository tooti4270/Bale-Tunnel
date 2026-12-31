# Maintaining Bale Tunnel

## Product scope

Bale Tunnel provides a managed ingress and egress pair. Operators run the
ingress where users connect and the egress where an Xray inbound or another
destination is available. The traffic between the two nodes uses a Bale call.
The web UI manages the accounts, peer selection, call admission, and diagnostics.
The Android application is a separate client surface that shares the tunnel core.

For the Xray path, credentials and protocol bytes pass from the client to the
foreign inbound. The local relay accepts TCP. A disconnected ingress closes the
socket. SOCKS5, HTTP CONNECT, and TUN are other local entry points to the same
media transport. Keep the 3x-ui admin interface separate from the Xray inbound.

## Code map

| Area | Source |
|---|---|
| Installer and deployment | [scripts/install-server.py](../scripts/install-server.py), [systemd unit](../deploy/bale-tunnel.service), [deployment guide](xray-deployment.md) |
| Headless CLI and daemon | [main.rs](../bale-tunnel-rust/bale-tunnel/src/main.rs), [daemon.rs](../bale-tunnel-rust/bale-tunnel/src/daemon.rs) |
| Web panel | [HTTP routes](../bale-tunnel-rust/bale-tunnel/src/ui.rs), [HTML](../bale-tunnel-rust/bale-tunnel/assets/index.html) |
| Signaling and peer admission | [Bale signaling](../bale-signaling-rust/bale-signaling/src), [tunnel manager](../lktunnel-rust/lktunnel/src/manager.rs) |
| Data path and Xray forwarding | [transport core](../lktunnel-rust/lktunnel/src/lib.rs), [stream forwarding](../lktunnel-rust/lktunnel/src/socks5_quic.rs) |
| Android | [application](../bale-tunnel-android/androidApp), [Rust JNI](../bale-tunnel-android/rust) |

The foreign daemon installs the Xray destination on a session only after matching
the admitted Bale peer to the configured ID. The ordinary proxy destination
filter remains in place. The panel binds to loopback. Keep tokens out of logs,
installer prompts, systemd environment overrides, Git, and screenshots.

## Verification

Run commands from the repository root:

```sh
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s scripts/tests -v
cargo build --manifest-path bale-tunnel-rust/Cargo.toml --release --no-default-features --locked
BALE_TUNNEL_TEST_BINARY="$PWD/bale-tunnel-rust/target/release/bale-tunnel" \
  PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s scripts/tests -v
cargo test --manifest-path lktunnel-rust/Cargo.toml --locked -p lktunnel --test socks5_quic_e2e
```

The installer tests cover input validation, occupied ports, fresh installation,
and recovery from a failed health check. In those tests, file operations run in
a temporary directory and systemd calls are simulated. The native smoke test
starts the actual executable in both roles, checks the web state, and verifies
that an ingress without a Bale session closes the connection.

After changes to the deployment path, validate on a disposable Linux host with
systemd. Run the installer in both roles, confirm service startup and persistence
across a restart, establish a real Bale call, then run **Test Xray path** and send
a request from a real Xray client. Also exercise the offline case by ending the
Bale call. The loopback transport test covers bytes and authorization behavior
without contacting the live Bale service.
