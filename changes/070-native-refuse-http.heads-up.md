The native installer rejects new `http://` base URLs unless you set `MDMESH_ALLOW_HTTP=1` for a test installation.
Phones on Android 9 or later cannot enroll over HTTP. Enrolled devices keep the address they received at enrollment.
Updates keep existing HTTP addresses. Changing the case of a letter in the path counts as a new address.
