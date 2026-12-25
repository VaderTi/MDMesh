/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.notification.AgentWakeHub;
import com.hmdm.rest.json.Response;
import com.hmdm.rest.resource.support.WireGuardProblem;
import com.hmdm.rest.resource.support.WireGuardService;
import com.hmdm.rest.resource.support.WireGuardTransport;
import com.hmdm.security.Actor;
import com.hmdm.security.SecurityContext;

import javax.inject.Inject;
import javax.servlet.ServletContext;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.Consumes;
import javax.ws.rs.DELETE;
import javax.ws.rs.GET;
import javax.ws.rs.POST;
import javax.ws.rs.PUT;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.QueryParam;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

@Path("/private/wireguard")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@com.hmdm.rest.filter.AgentBodyLimit
public class WireGuardResource {
    private final WireGuardService wireGuard;
    private final WireGuardTransport transport;
    private final AgentWakeHub wake;
    @Context private HttpServletRequest request;
    @Context private ServletContext servletContext;

    @Inject
    public WireGuardResource(WireGuardService wireGuard, WireGuardTransport transport, AgentWakeHub wake) {
        this.wireGuard = wireGuard;
        this.transport = transport;
        this.wake = wake;
    }

    @GET
    @Path("/profiles")
    public Response profiles() {
        return run(true, false, customer -> Response.OK(wireGuard.profiles(customer)));
    }

    @GET
    @Path("/profiles/{id}")
    public Response profile(@PathParam("id") String id) {
        return run(true, false, customer -> Response.OK(wireGuard.profile(customer, id)));
    }

    @GET
    @Path("/profiles/{id}/settings")
    public javax.ws.rs.core.Response profileSettings(@PathParam("id") String id) {
        Response result = run(true, false, customer -> transport.secure(request, servletContext)
                ? Response.OK(wireGuard.profileSettings(customer, id))
                : Response.ERROR("error.wireguard.httpsRequired"));
        return javax.ws.rs.core.Response.ok(result).header("Cache-Control", "no-store").build();
    }

    @POST
    @Path("/profiles")
    public Response create(JsonNode body) {
        return run(true, true, customer -> Response.OK(wireGuard.save(customer, null, body)));
    }

    @PUT
    @Path("/profiles/{id}")
    public Response update(@PathParam("id") String id, JsonNode body) {
        return run(true, true, customer -> Response.OK(wireGuard.save(customer, id, body)));
    }

    @DELETE
    @Path("/profiles/{id}")
    public Response delete(@PathParam("id") String id) {
        return run(true, true, customer -> {
            wireGuard.delete(customer, id);
            return Response.OK();
        });
    }

    @POST
    @Path("/profiles/{id}/export")
    public javax.ws.rs.core.Response export(@PathParam("id") String id) {
        Response result = run(true, true, customer -> {
            if (!SecurityContext.get().hasPermission("settings") || Actor.current().getAs() != null) {
                return Response.PERMISSION_DENIED();
            }
            return Response.OK(Map.of("configContent", wireGuard.reveal(customer, id)));
        });
        return javax.ws.rs.core.Response.ok(result).header("Cache-Control", "no-store").build();
    }

    @GET
    @Path("/tunnels")
    public Response tunnels(@QueryParam("device") String device) {
        return run(false, false, customer -> Response.OK(wireGuard.assignments(customer, device)));
    }

    @GET
    @Path("/groups/{group}/devices")
    public Response group(@PathParam("group") int group) {
        return run(false, true, customer -> Response.OK(wireGuard.group(customer, group)));
    }

    @POST
    @Path("/groups/{group}/apply")
    public Response groupApply(@PathParam("group") int group, JsonNode body) {
        return run(true, true, customer -> {
            List<String> numbers = wireGuard.group(customer, group);
            JsonNode profiles = body == null ? null : body.path("profiles");
            if (profiles == null || !profiles.isObject() || profiles.size() != numbers.size()) {
                return Response.ERROR("error.wireguard.groupProfilesRequired");
            }
            List<String> ids = numbers.stream().map(number -> profiles.path(number).asText("")).toList();
            wireGuard.checkGroupProfiles(customer, ids);
            List<Map<String, Object>> results = new ArrayList<>();
            for (int i = 0; i < numbers.size(); i++) {
                String number = numbers.get(i);
                ObjectNode apply = JsonNodeFactory.instance.objectNode().put("profileId", ids.get(i));
                if (body.has("autoStart")) apply.set("autoStart", body.get("autoStart"));
                if (body.has("rollbackTimeoutSec")) apply.set("rollbackTimeoutSec", body.get("rollbackTimeoutSec"));
                try {
                    results.add(Map.of("deviceNumber", number, "commandId", enqueue(customer, number, null, "apply", apply)));
                } catch (WireGuardProblem e) {
                    results.add(Map.of("deviceNumber", number, "error", e.getMessage()));
                }
            }
            return Response.OK(results);
        });
    }

    @POST
    @Path("/devices/{device}/apply")
    public Response apply(@PathParam("device") String device, JsonNode body) {
        return action(device, null, "apply", body);
    }

    @POST
    @Path("/devices/{device}/status")
    public Response status(@PathParam("device") String device) {
        return action(device, null, "status", null);
    }

    @POST
    @Path("/devices/{device}/tunnels/{id}/{action}")
    public Response operate(@PathParam("device") String device, @PathParam("id") String id,
                            @PathParam("action") String action, JsonNode body) {
        return action(device, id, action, body);
    }

    private Response action(String number, String tunnel, String action, JsonNode body) {
        return run("apply".equals(action), true,
                customer -> Response.OK(Map.of("commandId", enqueue(customer, number, tunnel, action, body))));
    }

    private int enqueue(int customer, String number, String tunnel, String action, JsonNode body) {
        int command = wireGuard.dispatch(customer, number, tunnel, action, body);
        wake.wake(number, "commands");
        return command;
    }

    private Response run(boolean profile, boolean write, IntFunction<Response> action) {
        SecurityContext context = SecurityContext.get();
        Integer customer = context.getCurrentCustomerId().orElse(null);
        if (customer == null || (write || profile) && !context.hasPermission("edit_devices")
                || profile && !context.getCurrentUser().map(user -> user.isSuperAdmin() || user.isAllDevicesAvailable()).orElse(false)) {
            return Response.PERMISSION_DENIED();
        }
        if (write && !transport.secure(request, servletContext)) return Response.ERROR("error.wireguard.httpsRequired");
        try {
            return action.apply(customer);
        } catch (WireGuardProblem e) {
            return Response.ERROR(e.getMessage());
        }
    }
}
