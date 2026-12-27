package com.mdmesh.devicepolicy

/** Only for optional side effects whose failure must not change the enclosing operation's outcome. */
inline fun bestEffort(action: () -> Unit): Unit = runCatching(action).getOrDefault(Unit)
