/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource;

import com.google.inject.Guice;
import com.google.inject.Injector;
import com.hmdm.notification.AgentWakeHub;
import com.hmdm.persistence.domain.User;
import com.hmdm.persistence.domain.UserRole;
import com.hmdm.persistence.domain.WireGuardAssignment;
import com.hmdm.persistence.domain.WireGuardProfile;
import com.hmdm.rest.json.Response;
import com.hmdm.rest.resource.support.WireGuardService;
import com.hmdm.rest.resource.support.WireGuardTransport;
import com.hmdm.security.SecurityContext;
import com.hmdm.testsupport.Fakes;
import org.glassfish.hk2.api.ServiceLocator;
import org.glassfish.hk2.utilities.binding.AbstractBinder;
import org.glassfish.jersey.internal.MapPropertiesDelegate;
import org.glassfish.jersey.server.ApplicationHandler;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.ContainerResponse;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.Test;
import org.jvnet.hk2.guice.bridge.api.GuiceBridge;
import org.jvnet.hk2.guice.bridge.api.GuiceIntoHK2Bridge;

import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public class WireGuardResourceInjectionTest {
    @Test
    public void jerseyInjectsTheServiceForListsAndProfileSettings() throws Exception {
        List<Integer> tunnelCustomers = new ArrayList<>();
        List<Integer> profileCustomers = new ArrayList<>();
        List<Integer> settingsCustomers = new ArrayList<>();
        WireGuardService service = new WireGuardService(null, null, null, null, null) {
            @Override
            public List<WireGuardAssignment> assignments(int customer, String device) {
                tunnelCustomers.add(customer);
                return List.of();
            }

            @Override
            public List<WireGuardProfile> profiles(int customer) {
                profileCustomers.add(customer);
                return List.of();
            }

            @Override
            public Map<String, Object> profileSettings(int customer, String id) {
                assertEquals("office", id);
                settingsCustomers.add(customer);
                return Map.of("interfaceFields", Map.of("MTU", "1420"));
            }
        };
        AgentWakeHub previous = AgentWakeHub.INSTANCE;
        try {
            Injector injector = Guice.createInjector(
                    binder -> {
                        binder.bind(WireGuardService.class).toInstance(service);
                        binder.bind(WireGuardTransport.class).toInstance(new WireGuardTransport("", false));
                        binder.bind(AgentWakeHub.class).toInstance(new AgentWakeHub(null));
                    });
            ApplicationHandler app = new ApplicationHandler(new ResourceConfig(WireGuardResource.class)
                    .register(new AbstractBinder() {
                        @Override
                        protected void configure() {
                            bind(Fakes.servletContext(Map.of("base.url", "https://mdm.example.test"))).to(ServletContext.class);
                            bind(new Fakes.FakeMapper<>(HttpServletRequest.class).answer("isSecure", args -> true).mapper)
                                    .to(HttpServletRequest.class);
                        }
                    }));
            ServiceLocator locator = app.getServiceLocator();
            GuiceBridge.getGuiceBridge().initializeGuiceBridge(locator);
            locator.getService(GuiceIntoHK2Bridge.class).bridgeGuiceInjector(injector);

            User admin = new User();
            admin.setId(1);
            admin.setCustomerId(7);
            UserRole role = new UserRole();
            role.setSuperAdmin(true);
            admin.setUserRole(role);
            SecurityContext.init(admin);
            assertList(app, "tunnels");
            assertList(app, "profiles");
            ContainerResponse settings = get(app, "profiles/office/settings");
            assertEquals(200, settings.getStatus());
            assertEquals("no-store", settings.getHeaders().getFirst("Cache-Control"));
            assertEquals(Map.of("interfaceFields", Map.of("MTU", "1420")), ((Response) settings.getEntity()).getData());
            assertEquals(List.of(7), tunnelCustomers);
            assertEquals(List.of(7), profileCustomers);
            assertEquals(List.of(7), settingsCustomers);
        } finally {
            SecurityContext.release();
            AgentWakeHub.INSTANCE = previous;
        }
    }

    private static void assertList(ApplicationHandler app, String list) throws Exception {
        ContainerResponse response = get(app, list);
        assertEquals(200, response.getStatus());
        Response result = (Response) response.getEntity();
        assertEquals(Response.ResponseStatus.OK, result.getStatus());
        assertEquals(List.of(), result.getData());
    }

    private static ContainerResponse get(ApplicationHandler app, String path) throws Exception {
        return app.apply(new ContainerRequest(URI.create("https://h/rest/"),
                URI.create("https://h/rest/private/wireguard/" + path), "GET", null, new MapPropertiesDelegate())).get();
    }
}
