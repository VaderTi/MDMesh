WireGuard profiles have separate server address and UDP port fields and can generate a device key pair in the console.
Copy the device public key from the saved profile to configure the peer on the WireGuard server.
The console can insert or replace only the device private key when saving an imported WireGuard template.
Copy a RouterOS peer command with the device public key and tunnel addresses from the saved profile.
Save a profile and queue it for a device from the same editor.
