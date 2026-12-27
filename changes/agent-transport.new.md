Set a full telemetry interval per configuration or device. Updated agents can exchange commands, settings
and results over WebSocket between reports. Configuration notifications and participating APK downloads
are paced for large fleets. Reconnecting devices are notified of unconfirmed commands.
Repeated configuration saves give priority to devices still waiting for a notification.
The main database pool reuses up to 30 connections after a burst of reconnects.
Interrupted APK downloads with a known SHA-256 can retry after a network outage or server restart.
An install blocked by a missing capability no longer triggers repeated full reports over HTTPS.
Older agents keep their previous check-in behaviour.
