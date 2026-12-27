The Android agent rolls back WireGuard activation if the management server address changes between
connection attempts, even if the original address returns immediately.
If a tunnel recovers before its policy or state is saved, the agent retries the write without restarting the tunnel.
