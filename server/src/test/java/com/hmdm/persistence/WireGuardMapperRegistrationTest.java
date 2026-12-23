/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.persistence;

import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Stage;
import com.hmdm.guice.module.PersistenceModule;
import com.hmdm.persistence.mapper.WireGuardMapper;
import com.hmdm.testsupport.Fakes;
import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.assertNotNull;

public class WireGuardMapperRegistrationTest {
    @Test
    public void productionInjectorLoadsWireGuardMapperWithoutConnectingToTheDatabase() {
        Injector injector = Guice.createInjector(Stage.PRODUCTION, new PersistenceModule(Fakes.servletContext(Map.of(
                "JDBC.driver", "org.postgresql.Driver",
                "JDBC.url", "jdbc:postgresql://127.0.0.1:1/mdmesh",
                "JDBC.username", "mdmesh",
                "JDBC.password", ""
        ))));

        assertNotNull(injector.getInstance(WireGuardMapper.class));
    }
}
