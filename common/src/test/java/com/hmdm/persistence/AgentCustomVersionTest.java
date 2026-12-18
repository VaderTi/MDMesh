/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */
package com.hmdm.persistence;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class AgentCustomVersionTest {
    @Test
    public void matchesThePowerShellBuilder() {
        assertEquals("60420", AgentCommandDAO.customVersionCode("0.6.4-custom.20"));
        assertEquals("60421", AgentCommandDAO.customVersionCode("0.6.4-custom.21"));
        assertEquals("1020301", AgentCommandDAO.customVersionCode("1.2.3-custom.1"));
        assertEquals("2099999999", AgentCommandDAO.customVersionCode("2099.99.99-custom.99"));
    }

    @Test
    public void neverGuessesForOtherFormatsOrOverflow() {
        for (String name : new String[]{null, "", "0.6.4", "0.6.4-rc.1", "0.6.4-custom.0",
                "0.6.4-custom.01", "0.6.4-custom.100", "0.6.4-custom.20+test", "00.6.4-custom.20",
                "0.100.4-custom.20", "0.6.100-custom.20", "2100.0.0-custom.1", "99999.0.0-custom.1"}) {
            assertNull(name, AgentCommandDAO.customVersionCode(name));
        }
    }
}
