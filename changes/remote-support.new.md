Pilot remote support from the device page over HTTPS. The user approves screen sharing on the phone.
Chat and files up to 5 MiB last for the live session. Gesture control requires local approval
and is available in debug builds and release pilots built with -PsupportControlPilot=true.
Binary transfers use compact encoding. The phone warns about invalid file sizes and unsaved files.
The phone waits for a network candidate before answering. The console checks for new video
frames on supported browsers before allowing input.
Control is revoked when a change of target window is detected. The console displays the selected
video route. Both Compose deployments accept optional TURN credentials. See the remote support
guide for staging a dedicated TLS relay and testing it on a mobile connection.
