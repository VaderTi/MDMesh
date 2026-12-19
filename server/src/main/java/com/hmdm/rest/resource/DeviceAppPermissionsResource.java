/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdm.notification.AgentWakeHub;
import com.hmdm.rest.json.Response;
import com.hmdm.rest.resource.support.DevicePermissionPolicy;

import javax.inject.Inject;
import javax.inject.Singleton;
import javax.ws.rs.*;
import javax.ws.rs.core.MediaType;
import java.io.IOException;

@Singleton
@Path("/private/agent/v1/devices/{deviceId}/appPermissions")
@Produces(MediaType.APPLICATION_JSON)
public class DeviceAppPermissionsResource {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final DevicePermissionService service;
    private final AgentWakeHub wakeHub;

    @Inject
    public DeviceAppPermissionsResource(DevicePermissionService service, AgentWakeHub wakeHub) {
        this.service = service;
        this.wakeHub = wakeHub;
    }

    @GET
    public Response read(@PathParam("deviceId") String number) {
        return service.read(number);
    }

    @PUT
    @Consumes(MediaType.APPLICATION_JSON)
    public Response update(@PathParam("deviceId") String number, String request) {
        JsonNode body;
        try {
            body = request == null ? null : JSON.readTree(request);
        } catch (IOException e) {
            return Response.ERROR(DevicePermissionService.INVALID);
        }
        if (body == null || !body.isObject() || !body.path("version").isTextual()
                || !body.path("applicationId").isInt() || !body.path("packageName").isTextual()) {
            return Response.ERROR(DevicePermissionService.INVALID);
        }
        Response response = service.save(number, body);
        // The transaction must commit before an agent can observe the change.
        if (response.getData() instanceof DevicePermissionPolicy && ((DevicePermissionPolicy) response.getData()).changed) {
            wakeHub.wake(number, "commands");
        }
        return response;
    }
}
