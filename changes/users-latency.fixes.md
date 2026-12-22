Users shows WebSocket availability and separate delivery and result times. It refreshes more often while
a command is active. Protocol 1.26 adds optional early results and wake receipts with bounded retries.
Update the server and agent to use both. Older versions continue to exchange results on check-in.
