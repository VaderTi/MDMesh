package com.mdmesh.devicepolicy

import android.content.SharedPreferences

/** Callers that gate an operation on durable storage need the result that KTX edit(commit = true) drops. */
inline fun SharedPreferences.commitChanges(changes: SharedPreferences.Editor.() -> Unit): Boolean {
    val editor = edit()
    editor.changes()
    return editor.commit()
}
