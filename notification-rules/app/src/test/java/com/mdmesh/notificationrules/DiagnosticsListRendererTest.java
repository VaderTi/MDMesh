package com.mdmesh.notificationrules;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public final class DiagnosticsListRendererTest {
    @Test public void emptyListExplainsTheNextStep() {
        assertEquals(R.string.diagnostics_off, DiagnosticsListRenderer.statusMessage(false, false, false, 0));
        assertEquals(R.string.diagnostics_no_access, DiagnosticsListRenderer.statusMessage(true, false, false, 0));
        assertEquals(R.string.diagnostics_disconnected, DiagnosticsListRenderer.statusMessage(true, true, false, 0));
        assertEquals(R.string.diagnostics_waiting, DiagnosticsListRenderer.statusMessage(true, true, true, 0));
    }

    @Test public void oldSamplesDoNotHideConnectionProblems() {
        assertEquals(R.string.diagnostics_no_access, DiagnosticsListRenderer.statusMessage(true, false, true, 1));
        assertEquals(R.string.diagnostics_disconnected, DiagnosticsListRenderer.statusMessage(true, true, false, 1));
        assertEquals(0, DiagnosticsListRenderer.statusMessage(true, true, true, 1));
    }
}
