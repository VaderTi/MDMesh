/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */

package com.hmdm.rest.resource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.rest.resource.support.AndroidUsers;
import com.hmdm.rest.resource.support.AndroidUserApps;
import com.hmdm.rest.resource.support.UserAppOperations;
import com.hmdm.rest.resource.support.UserAppPolicies;
import com.hmdm.persistence.domain.DeviceAppOverride;
import com.hmdm.persistence.domain.Application;
import com.hmdm.rest.resource.support.UserPermissionChanges;
import com.hmdm.util.UserPermissionReport;
import com.hmdm.util.CommandPayloads;
import com.hmdm.persistence.ApplicationDAO;

import com.hmdm.persistence.DeviceGoneException;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.AgentEnrollmentTokenDAO;
import com.hmdm.persistence.DeviceDAO;
import com.hmdm.persistence.DeviceLocationPolicyDAO;
import com.hmdm.persistence.SqlErrors;
import com.hmdm.persistence.UnsecureDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.AgentEnrollmentToken;
import com.hmdm.persistence.domain.Configuration;
import com.hmdm.persistence.domain.DeviceLocationPolicy;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.DeviceAppPermission;
import com.hmdm.rest.json.agent.EnrolledDeviceView;
import com.hmdm.persistence.domain.DeviceState;
import com.hmdm.persistence.domain.DeviceSyncRow;
import com.hmdm.notification.AgentWakeHub;
import com.hmdm.rest.json.AgentBulkCommandRequest;
import com.hmdm.rest.json.Response;
import com.hmdm.rest.json.agent.CommandHistoryView;
import com.hmdm.rest.json.agent.ConfigStatusView;
import com.hmdm.rest.json.agent.ConfigSyncSummary;
import com.hmdm.rest.resource.support.AdminCommandPolicy;
import com.hmdm.rest.resource.support.InstallHashes;
import com.hmdm.rest.resource.support.KioskCommandImages;
import com.hmdm.rest.json.agent.DesiredConfig;
import com.hmdm.rest.resource.support.ConfigReconciler;
import com.hmdm.rest.resource.support.PermissionReports;
import com.hmdm.rest.resource.support.ConfigReconciler.ConfiguredKioskUnavailable;
import com.hmdm.security.Actor;
import com.hmdm.security.SecurityContext;
import com.hmdm.util.AgentCapabilityTokens;
import com.hmdm.util.DesiredConfigBuilder;
import com.hmdm.util.EnrollmentTokenLimits;
import com.hmdm.util.InstallIntegrity;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.inject.Inject;
import javax.inject.Singleton;
import javax.ws.rs.Consumes;
import javax.ws.rs.GET;
import javax.ws.rs.POST;
import javax.ws.rs.PUT;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.Produces;
import javax.ws.rs.QueryParam;
import javax.ws.rs.core.MediaType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * <p>Authenticated admin resource for the from-scratch Android agent v1 protocol: mints enrollment
 * tokens and queues opaque commands. As with {@link AgentResource}, command {@code type}/{@code
 * payload} are not interpreted by the server, with one exception: an {@code app.install} is given the
 * APK's SHA-256 before it is queued (see {@link InstallIntegrity}), and replaces the device's open install of the same
 * app.</p>
 */
@Singleton
@Path("/private/agent/v1")
@Api(tags = {"Agent v1 admin"})
public class AgentAdminResource {

    private static final Logger logger = LoggerFactory.getLogger(AgentAdminResource.class);
    /** The foreign key from an enrollment token to its configuration. */
    private static final Set<String> TOKEN_CONFIGURATION_KEY =
            Collections.singleton("agentenrollmenttoken_configurationid_fkey");

    static final String INSTALL_QUEUED_MEANWHILE =
            "Cannot install: another install of this app was queued for the device at the same moment. Try again.";

    private AgentEnrollmentTokenDAO tokenDAO;
    private AgentCommandDAO commandDAO;
    private UnsecureDAO unsecureDAO;
    private DeviceDAO deviceDAO;
    private AgentWakeHub wakeHub;
    private com.hmdm.rest.resource.support.ConfigAppInstaller configAppInstaller;
    private ConfigReconciler configReconciler;
    private InstallHashes installHashes;
    private KioskCommandImages kioskImages;
    @Inject private DeviceLocationPolicyDAO locationPolicyDAO;
    @Inject private ApplicationDAO applicationDAO;
    @Inject private com.hmdm.rest.resource.support.AgentDiagnosticsStore diagnosticsStore;

    /**
     * <p>A constructor required by Swagger.</p>
     */
    public AgentAdminResource() {
    }

    @Inject
    public AgentAdminResource(AgentEnrollmentTokenDAO tokenDAO,
                              AgentCommandDAO commandDAO,
                              UnsecureDAO unsecureDAO,
                              DeviceDAO deviceDAO,
                              AgentWakeHub wakeHub,
                              com.hmdm.rest.resource.support.ConfigAppInstaller configAppInstaller,
                              ConfigReconciler configReconciler,
                              InstallHashes installHashes,
                              KioskCommandImages kioskImages) {
        this.tokenDAO = tokenDAO;
        this.commandDAO = commandDAO;
        this.unsecureDAO = unsecureDAO;
        this.deviceDAO = deviceDAO;
        this.wakeHub = wakeHub;
        this.configAppInstaller = configAppInstaller;
        this.configReconciler = configReconciler;
        this.installHashes = installHashes;
        this.kioskImages = kioskImages;
    }

    /**
     * <p>Every mutation here acts on devices (commands incl. wipe/passcode reset, wake-ups, enrollment
     * tokens), so it needs {@code edit_devices}, exactly like {@link DeviceResource}. Reads stay open to
     * any user of the customer. Every device-level route, read or write, is limited to the devices the user
     * may access ({@link DeviceDAO#isAccessibleToUser}: same customer and, for a user limited to some device
     * groups, one of those groups).</p>
     */
    private static boolean canEditDevices(String action) {
        if (SecurityContext.get().hasPermission("edit_devices")) {
            return true;
        }
        logger.warn("Permission denied: {} requires edit_devices (user {})", action,
                SecurityContext.get().getCurrentUser().map(u -> u.getLogin()).orElse("?"));
        return false;
    }

    /**
     * Why this user may not queue anything for {@code device}, or null when they may: outside their devices, or refused
     * by {@link AdminCommandPolicy#refusalFor} (marked wiped). Every route here that queues for a device asks; bulk skips
     * such a device.
     */
    private Response queueRefusal(Device device) {
        if (!deviceDAO.isAccessibleToUser(device)) {
            return Response.PERMISSION_DENIED();
        }
        String refusal = AdminCommandPolicy.refusalFor(device);
        return refusal == null ? null : Response.ERROR(refusal);
    }

    // =================================================================================================================
    @POST
    @Path("/devices/{deviceId}/diagnostics/approve")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response approveDiagnostics(@PathParam("deviceId") String deviceId, JsonNode body) {
        SecurityContext context = SecurityContext.get();
        if (context == null || !context.hasPermission("agent_diagnostics"))
            return Response.ERROR("error.agent.diagnostics.forbidden");
        if (com.hmdm.security.Actor.current().getAs() != null) return Response.ERROR("error.agent.diagnostics.forbidden");
        Device device = unsecureDAO.getDeviceByNumber(deviceId);
        if (device == null || !deviceDAO.isAccessibleToUser(device)) return Response.ERROR("error.agent.diagnostics.forbidden");
        String code = body == null ? null : body.path("code").asText(null);
        if (code == null || !code.matches("[0-9]{8}")) return Response.ERROR("error.agent.diagnostics.unavailable");
        Integer userId = context.getCurrentUser().map(com.hmdm.persistence.domain.User::getId).orElse(null);
        String currentBinding = commandDAO.getDeviceSecretHash(deviceId);
        if (userId == null || !diagnosticsStore.approve(deviceId, code, userId, currentBinding, System.currentTimeMillis()))
            return Response.ERROR("error.agent.diagnostics.unavailable");
        logger.info("Agent diagnostics approved: device {}, operator {}", deviceId, userId);
        return Response.OK();
    }

    @ApiOperation(value = "Mint enrollment token", notes = "Creates an enrollment token for the current customer. "
            + "An optional configurationId binds the enrolled devices to that configuration. An optional maxUses (1 to "
            + "1000, default 1: single use) lets one token enroll that many devices, and an optional validHours (1 to "
            + "720, default 24) sets how long it is valid. The server records who minted it (not returned). Without a "
            + "configurationId, refused with error.enrollment.no.default when there is no configuration for new devices.")
    @POST
    @Path("/token")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response mintToken(AgentEnrollmentToken body) {
        if (!canEditDevices("mint enrollment token")) {
            return Response.PERMISSION_DENIED();
        }
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) {
            return Response.PERMISSION_DENIED();
        }

        // Optional config binding: the enrolled device lands in this configuration instead of the
        // customer's settings default. Validate ownership — a token must not be able to place a
        // device into another customer's configuration.
        Integer configurationId = body == null ? null : body.getConfigurationId();
        if (configurationId != null) {
            Configuration cfg = unsecureDAO.getConfigurationById(configurationId);
            if (cfg == null || cfg.getCustomerId() != customerId.get()) {
                return Response.ERROR("error.configuration.not.found");
            }
            // A user limited to some configurations may bind only one of those.
            if (!deviceDAO.isConfigurationUsableByUser(configurationId)) {
                logger.warn("Enrollment token refused: configuration {} is not usable by user {}", configurationId,
                        SecurityContext.get().getCurrentUser().map(u -> u.getLogin()).orElse("?"));
                return Response.ERROR("error.configuration.not.found");
            }
        }

        // How many devices, and for how long: one, for a day, unless the request says otherwise.
        Integer maxUses = body == null ? null : body.getMaxUses();
        Integer validHours = body == null ? null : body.getValidHours();
        String limitsProblem = EnrollmentTokenLimits.problem(maxUses, validHours);
        if (limitsProblem != null) {
            return Response.ERROR(limitsProblem);
        }

        long now = System.currentTimeMillis();
        AgentEnrollmentToken token = new AgentEnrollmentToken();
        token.setToken(UUID.randomUUID().toString());
        token.setCustomerId(customerId.get());
        token.setConfigurationId(configurationId);
        token.setUsed(false);
        token.setMaxUses(EnrollmentTokenLimits.uses(maxUses));
        token.setUseCount(0);
        token.setCreatedAt(now);
        token.setExpiresAt(now + EnrollmentTokenLimits.validMillis(validHours));
        try {
            if (configurationId != null) {
                tokenDAO.insert(token);
            } else if (!tokenDAO.insertForNewDevices(token)) {
                // It would enroll nothing: the device would land in the configuration for new devices, and there is none.
                return Response.ERROR("error.enrollment.no.default");
            }
        } catch (RuntimeException e) {
            if (SqlErrors.violates(e, SqlErrors.FOREIGN_KEY_VIOLATION, TOKEN_CONFIGURATION_KEY)) {
                return Response.ERROR("error.configuration.not.found");   // deleted since the check above
            }
            throw e;
        }

        logger.info("Agent enrollment token {} minted for customer {} (configuration {}, {} device(s))",
                token.getId(), customerId.get(), configurationId, token.getMaxUses());
        return Response.OK(token);
    }

    // =================================================================================================================
    @ApiOperation(value = "Stop all enrollment codes", notes = "Stops every enrollment token of the current customer "
            + "that has not expired, including codes for a batch already printed or shared, so none enrolls another "
            + "device. Devices already enrolled are not affected. Returns {\"revoked\": n}, the tokens stopped.")
    @POST
    @Path("/token/revoke-all")
    @Produces(MediaType.APPLICATION_JSON)
    public Response revokeAllTokens() {
        if (!canEditDevices("stop enrollment codes")) {
            return Response.PERMISSION_DENIED();
        }
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) {
            return Response.PERMISSION_DENIED();
        }
        int revoked = tokenDAO.revokeAll(customerId.get());
        logger.info("Agent enrollment tokens stopped for customer {} by user {}: {}", customerId.get(),
                SecurityContext.get().getCurrentUser().map(u -> u.getLogin()).orElse("?"), revoked);
        Map<String, Object> result = new HashMap<>();
        result.put("revoked", revoked);
        return Response.OK(result);
    }

    // =================================================================================================================
    @ApiOperation(value = "Sync configuration apps", notes = "Queues app.install commands for every one of the device's "
            + "configuration apps marked action=install. Apps added to its configuration, and a move to another "
            + "configuration, install at the next check-in without this; use it to send apps again, e.g. after one "
            + "was removed on the device or gave up after failing. Answers {queued, failed}: failed counts the apps "
            + "that got no install command now (recorded as failed with the reason, or logged on the server).")
    @POST
    @Path("/devices/{deviceId}/syncApps")
    @Produces(MediaType.APPLICATION_JSON)
    public Response syncConfigApps(@PathParam("deviceId") String deviceId) {
        if (!canEditDevices("sync configuration apps")) {
            return Response.PERMISSION_DENIED();
        }
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) {
            return Response.PERMISSION_DENIED();
        }
        Device device = unsecureDAO.getDeviceByNumber(deviceId);
        if (device == null) {
            return Response.ERROR("error.agent.device.unknown");
        }
        Response refused = queueRefusal(device);
        if (refused != null) {
            return refused;
        }
        com.hmdm.rest.resource.support.ConfigAppInstaller.Queued result;
        try {
            result = configAppInstaller.enqueueConfigApps(device);
        } catch (DeviceGoneException e) {
            return deviceGone(deviceId, "sync configuration apps");
        } catch (RuntimeException e) {
            logger.error("Sync apps for device {}: the configuration's apps could not be read", deviceId, e);
            return Response.INTERNAL_ERROR();
        }
        logger.info("Sync apps for device {}: {} app.install queued, {} not", deviceId, result.getQueued(),
                result.getFailed());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("queued", result.getQueued());
        body.put("failed", result.getFailed());
        return Response.OK(body);
    }

    // =================================================================================================================
    @ApiOperation(value = "Queue agent command", notes = "Queues an opaque command for a device. A device marked wiped is "
            + "refused (error.agent.command.wiped). The answer names missingCapability when the device's agent doesn't "
            + "report the command's requiresCapability yet: the command waits for it, and expires if it never comes. "
            + "An app.install replaces the device's open (pending or delivered) install of the same app, which ends as "
            + "expired.")
    @POST
    @Path("/devices/{deviceId}/commands")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response queueCommand(@PathParam("deviceId") String deviceId, AgentCommand body) {
        if (!canEditDevices("queue agent command")) {
            return Response.PERMISSION_DENIED();
        }
        if (body == null || body.getType() == null || body.getType().trim().isEmpty()) {
            return Response.ERROR("error.agent.command.invalid");
        }
        final String type = body.getType().trim();
        if (AdminCommandPolicy.isServerOwned(type)) {
            return Response.ERROR(AdminCommandPolicy.SERVER_OWNED);
        }

        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) {
            return Response.PERMISSION_DENIED();
        }

        Device device = unsecureDAO.getDeviceByNumber(deviceId);
        if (device == null) {
            return Response.ERROR("error.agent.device.unknown");
        }
        Response refused = queueRefusal(device);
        if (refused != null) {
            return refused;
        }
        boolean reports = reportsCapability(device, body.getRequiresCapability());

        final String payload;
        try {
            payload = payloadToQueue(type, body.getPayload(), body.getRequiresCapability(), customerId.get());
        } catch (CommandRejectedException e) {
            return e.response;
        }

        final boolean configured = com.hmdm.util.KioskExitPin.wantsConfiguredKiosk(type, payload);
        final String devicePayload;
        try {
            devicePayload = forDevice(type, payload, device, new HashMap<>());
        } catch (ConfiguredKioskUnavailable e) {
            return Response.ERROR(e.getMessage());
        }

        AgentCommand command;
        try {
            command = enqueue(device, type, devicePayload, body.getRequiresCapability(), configured, false);
        } catch (DeviceGoneException e) {
            return deviceGone(deviceId, "queue command");
        }
        if (command == null) {
            if ("device.locationMode".equals(type)) return Response.ERROR("error.locationPolicy.usePolicyEndpoint");
            if ("app.uninstall".equals(type) || "apps.permissions".equals(type)) return Response.ERROR(AndroidUsers.BUSY);
            logger.info("Agent command {} for device {} not queued: another install of the app (a check-in, a rollout or "
                    + "another console install) was queued at the same moment", type, deviceId);
            return Response.ERROR(INSTALL_QUEUED_MEANWHILE);
        }
        logger.info("Agent command {} queued for device {}", command.getId(), deviceId);
        // Payload-free view (same shape as the history): never echo a payload back to the console.
        CommandHistoryView view = CommandHistoryView.from(command, Actor.loginsVisible());
        if (!reports) {
            view.setMissingCapability(body.getRequiresCapability());
        }
        return Response.OK(view);
    }

    /** Whether the device's agent last reported {@code requiresCapability}: the check-in delivers only then. */
    private boolean reportsCapability(Device device, String requiresCapability) {
        return requiresCapability == null || requiresCapability.isEmpty()
                || AgentCapabilityTokens.isAllowed(requiresCapability,
                        AgentCapabilityTokens.flatten(commandDAO.getDeviceCapabilities(device.getNumber())));
    }

    /** A command that cannot be queued, with the response that says why. */
    private static final class CommandRejectedException extends Exception {
        final Response response;

        CommandRejectedException(Response response) {
            super(response.getMessage());
            this.response = response;
        }
    }

    /**
     * The payload to queue: an {@code app.install} gets its APK's SHA-256 (see {@link InstallIntegrity}), and a
     * {@code kiosk.enter} its managed background image's current URL (see {@link KioskCommandImages}), after its exit PIN
     * is checked ({@link com.hmdm.util.KioskExitPin#enterCommandProblem}). Single and bulk commands both come through
     * here.
     */
    private String payloadToQueue(String type, String payload, String capability, int customerId) throws CommandRejectedException {
        if (!UserPermissionChanges.validRelease(type, payload, false)) {
            throw new CommandRejectedException(Response.ERROR("error.agent.command.invalid"));
        }
        if (UserAppOperations.misdirected(type, payload, capability)
                || com.hmdm.rest.resource.support.WireGuardService.command(type)) {
            throw new CommandRejectedException(Response.ERROR(AdminCommandPolicy.SERVER_OWNED));
        }
        // A kiosk PIN sent by the client follows the configurations' rule. The configured kiosk's PIN is never sent:
        // the payload asks for it, and forDevice fills it in from each device's own configuration.
        String pinProblem = com.hmdm.util.KioskExitPin.enterCommandProblem(type, payload);
        if (pinProblem != null) {
            logger.warn("Agent command {} rejected: exit PIN format", type);
            throw new CommandRejectedException(Response.ERROR(pinProblem));
        }
        if (kioskImages != null) payload = kioskImages.forCommand(type, payload, customerId);
        try {
            return InstallIntegrity.forCommand(type, payload, installHashes.forCustomer(customerId));
        } catch (InstallIntegrity.LookupFailedException e) {
            logger.error("Agent command {}: APK hash lookup failed", type, e);
            throw new CommandRejectedException(
                    Response.ERROR("Cannot install: the APK's SHA-256 could not be looked up; try again"));
        } catch (IllegalArgumentException e) {
            logger.warn("Agent command {} rejected: {}", type, e.getMessage());
            throw new CommandRejectedException(Response.ERROR("Cannot install: " + e.getMessage()));
        }
    }

    /**
     * The payload as {@code device} gets it: a {@code kiosk.enter} that asks for the configured kiosk gets the kiosk its
     * configuration defines (Return to configured kiosk), memoised in {@code configuredKiosks} by configuration id,
     * refusals included. One that asks only for the configured PIN gets its own configuration's PIN.
     */
    private String forDevice(String type, String payload, Device device, Map<Integer, Object> configuredKiosks)
            throws ConfiguredKioskUnavailable {
        if (com.hmdm.util.KioskExitPin.wantsConfiguredKiosk(type, payload)) {
            Integer cfgId = device.getConfigurationId();
            if (!configuredKiosks.containsKey(cfgId)) {
                try { configuredKiosks.put(cfgId, configReconciler.configuredKiosk(device)); }
                catch (ConfiguredKioskUnavailable e) { configuredKiosks.put(cfgId, e); }
            }
            Object kiosk = configuredKiosks.get(cfgId);
            if (kiosk instanceof ConfiguredKioskUnavailable) throw (ConfiguredKioskUnavailable) kiosk;
            return (String) kiosk;
        }
        if (!com.hmdm.util.KioskExitPin.wantsConfiguredPin(type, payload)) return payload;
        Configuration cfg = device.getConfigurationId() == null ? null
                : unsecureDAO.getConfigurationById(device.getConfigurationId());
        if (cfg == null) throw new ConfiguredKioskUnavailable("error.agent.command.noConfiguration");
        return com.hmdm.util.KioskExitPin.withConfiguredPin(payload, cfg.getPassword());
    }

    /** The answer when the device was deleted while the request ran: the one an unknown device gets. */
    private static Response deviceGone(String deviceId, String action) {
        logger.warn("Agent admin {}: device {} was deleted meanwhile", action, deviceId);
        return Response.ERROR("error.agent.device.unknown");
    }

    /** Queue {@code payload} for {@code device}, already checked by {@link #queueRefusal}, and wake it to pull it. An
     *  app.install replaces the device's open install of the same app ({@link AgentCommandDAO#insertNewestInstall}).
     *  @return null when a check-in, a rollout or another console install queued an install of that app at the
     *  same moment
     *  @throws DeviceGoneException the device was deleted meanwhile */
    private AgentCommand enqueue(Device device, String type, String payload, String requiresCapability,
                                 boolean configured, boolean androidUserApproved) {
        if ("device.locationMode".equals(type)) {
            DeviceLocationPolicy policy = locationPolicyDAO.get(device.getNumber());
            if (policy != null && !"inherit".equals(policy.getReporting())) return null;
        }
        AgentCommand command = new AgentCommand();
        command.setAndroidUserApproved(androidUserApproved);
        command.setDeviceNumber(device.getNumber());
        command.setType(type);
        command.setPayload(payload);
        command.setConfigured(configured);
        command.setRequiresCapability(requiresCapability);
        command.setStatus("pending");
        command.setCreatedAt(System.currentTimeMillis());
        if (CommandPayloads.userAppCommand(type) || "app.uninstall".equals(type) || "apps.permissions".equals(type)) {
            if (!commandDAO.insertAppChange(command)) return null;
        } else if (!InstallIntegrity.INSTALL_TYPE.equals(type)) {
            commandDAO.insert(command);
        } else if (!commandDAO.insertNewestInstall(command)) {
            return null;
        }
        // Best effort: without a live connection it gets the command at its next check-in.
        // A user app change holds the policy lock through the insert. Wake only after that transaction commits.
        if (!CommandPayloads.userAppCommand(type)) {
            wakeHub.wake(device.getNumber(), AndroidUsers.command(type) ? "users" : "commands");
        }
        return command;
    }

    // =================================================================================================================
    @ApiOperation(value = "Queue agent command for many devices",
            notes = "Fans one opaque command out to a list of device ids. Destructive types are rejected; "
                    + "devices the user can't reach or marked wiped are skipped. withoutCapability lists the queued "
                    + "devices whose agent doesn't report the command's requiresCapability yet.")
    @POST
    @Path("/bulk/commands")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response queueCommandBulk(AgentBulkCommandRequest req) {
        if (!canEditDevices("queue bulk agent command")) {
            return Response.PERMISSION_DENIED();
        }
        if (req == null || req.getCommand() == null
                || req.getCommand().getType() == null || req.getCommand().getType().trim().isEmpty()) {
            return Response.ERROR("error.agent.command.invalid");
        }
        if (req.getDeviceIds() == null || req.getDeviceIds().isEmpty()) {
            return Response.ERROR("error.agent.command.invalid");
        }
        final String type = req.getCommand().getType().trim();
        if (AdminCommandPolicy.isBulkForbidden(type)
                || !UserPermissionChanges.validRelease(type, req.getCommand().getPayload(), true)) {
            return Response.ERROR(AdminCommandPolicy.BULK_FORBIDDEN);
        }
        if (AdminCommandPolicy.isServerOwned(type)) {
            return Response.ERROR(AdminCommandPolicy.SERVER_OWNED);
        }

        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) {
            return Response.PERMISSION_DENIED();
        }

        // Hashed once for the whole fan-out: every device verifies the same bytes.
        final String payload;
        try {
            payload = payloadToQueue(type, req.getCommand().getPayload(), req.getCommand().getRequiresCapability(), customerId.get());
        } catch (CommandRejectedException e) {
            return e.response;
        }

        int queued = 0;
        List<Integer> skipped = new ArrayList<>();
        List<Integer> withoutCapability = new ArrayList<>();
        Map<Integer, Object> configuredKiosks = new HashMap<>();
        boolean configured = com.hmdm.util.KioskExitPin.wantsConfiguredKiosk(type, payload);
        // Each device on its own: one that fails is skipped, so the answer always counts what was queued.
        for (Integer id : req.getDeviceIds()) {
            if (id == null) { continue; }
            try {
                Device device = unsecureDAO.getDeviceById(id);
                if (device == null || queueRefusal(device) != null) {
                    skipped.add(id);
                    continue;
                }
                boolean reports = reportsCapability(device, req.getCommand().getRequiresCapability());
                if (enqueue(device, type, forDevice(type, payload, device, configuredKiosks),
                        req.getCommand().getRequiresCapability(), configured, false) == null) {
                    logger.info("Bulk command {}: device {} skipped, another install of the app (a check-in, a rollout "
                            + "or another console install) was queued at the same moment", type, id);
                    skipped.add(id);
                    continue;
                }
                queued++;
                if (!reports) withoutCapability.add(id);
            } catch (ConfiguredKioskUnavailable e) {
                skipped.add(id); // asks for its configuration's kiosk or PIN, and that has none to give
            } catch (DeviceGoneException e) {
                logger.warn("Bulk command {}: device {} was deleted meanwhile, skipped", type, id);
                skipped.add(id);
            } catch (RuntimeException e) {
                logger.warn("Bulk command {}: device {} not queued, skipped: {}", type, id, e.toString());
                skipped.add(id);
            }
        }

        logger.info("Bulk command {} queued for {} device(s), {} skipped", type, queued, skipped.size());
        java.util.Map<String, Object> result = new java.util.HashMap<>();
        result.put("queued", queued);
        result.put("skipped", skipped);
        result.put("withoutCapability", withoutCapability);
        return Response.OK(result);
    }

    // =================================================================================================================
    @ApiOperation(value = "Device state", notes = "Latest agent-reported device-state snapshot.")
    @GET
    @Path("/devices/{deviceId}/state")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getState(@PathParam("deviceId") String deviceId) {
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) {
            return Response.PERMISSION_DENIED();
        }
        Device device = unsecureDAO.getDeviceByNumber(deviceId);
        if (device == null) {
            return Response.ERROR("error.agent.device.unknown");
        }
        if (!deviceDAO.isAccessibleToUser(device)) {
            return Response.PERMISSION_DENIED();
        }
        return Response.OK(commandDAO.getState(deviceId));
    }

    /** The most devices one "enrolled since" answer lists (the Enroll page shows the newest). */
    static final int MAX_ENROLLED_SINCE = 50;

    // =================================================================================================================
    @ApiOperation(value = "Devices enrolled since", notes = "The devices of the customer the user may access that "
            + "enrolled at or after `since` (server time, ms), newest first, at most `limit` (1 to 50, default 25), with "
            + "the server's time: {serverTime, devices}. The Enroll page polls it while a code is shown.")
    @GET
    @Path("/devices/enrolled")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listEnrolledSince(@QueryParam("since") Long since, @QueryParam("limit") Integer limit) {
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) return Response.PERMISSION_DENIED();
        Optional<com.hmdm.persistence.domain.User> user = SecurityContext.get().getCurrentUser();
        if (!user.isPresent()) return Response.PERMISSION_DENIED();
        long now = System.currentTimeMillis();
        long from = since == null ? now : since;
        int max = limit == null ? 25 : Math.max(1, Math.min(limit, MAX_ENROLLED_SINCE));
        // Access is filtered in the query, before its LIMIT, so a user limited to some groups still gets theirs.
        List<EnrolledDeviceView> out = new ArrayList<>();
        for (Device d : commandDAO.listEnrolledSince(customerId.get(), user.get().getId(), user.get().isSuperAdmin(),
                from, max)) {
            out.add(new EnrolledDeviceView(d));
        }
        // The server's clock with the list: the page compares it with these server times, never the browser's clock.
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serverTime", now);
        body.put("devices", out);
        return Response.OK(body);
    }

    // =================================================================================================================
    @ApiOperation(value = "Device configuration status", notes = "Desired-state revision vs the revision the agent "
            + "last applied. appPermissionsUnsupported: the device applied all of it but the app permission rules, "
            + "which its agent can't apply. appAccessUnsupported: its agent can't enforce the app-use allowlist.")
    @GET
    @Path("/devices/{deviceId}/configStatus")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getConfigStatus(@PathParam("deviceId") String deviceId) {
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) return Response.PERMISSION_DENIED();
        Device device = unsecureDAO.getDeviceByNumber(deviceId);
        if (device == null) return Response.ERROR("error.agent.device.unknown");
        if (!deviceDAO.isAccessibleToUser(device)) return Response.PERMISSION_DENIED();

        ConfigStatusView v = new ConfigStatusView();
        Set<String> tokens = AgentCapabilityTokens.flatten(commandDAO.getDeviceCapabilities(deviceId));
        DesiredConfig doc = configReconciler.statusDocument(device);
        v.setConfigurationId(doc == null ? device.getConfigurationId() : doc.getConfigurationId());
        v.setCurrentRevision(ConfigReconciler.statusRevision(doc, tokens));
        v.setKioskBackgroundImageFrom(doc);
        DeviceState state = commandDAO.getState(deviceId);
        if (state != null) { v.setAppliedRevision(state.getAppliedConfigRevision()); v.setAppliedAt(state.getAppliedConfigAt()); }
        boolean supported = AgentCapabilityTokens.isAllowed(DesiredConfigBuilder.CAPABILITY, tokens);
        v.setSupported(supported);
        v.setInSync(v.getCurrentRevision() != null && v.getCurrentRevision().equals(v.getAppliedRevision()));
        v.setAppPermissionsUnsupported(supported
                && ConfigReconciler.appPermissionsUnsupported(doc, tokens, v.getAppliedRevision()));
        v.setAppAccessUnsupported(supported
                && ConfigReconciler.appAccessUnsupported(doc, tokens, v.getAppliedRevision()));
        v.setAppUninstallUnsupported(supported
                && ConfigReconciler.appUninstallUnsupported(doc, tokens, v.getAppliedRevision()));
        AgentCommand latest = commandDAO.findLatestOfType(deviceId, DesiredConfigBuilder.COMMAND_TYPE);
        if (supported && state != null) {
            if (v.isInSync()) {
                // A failed attempt superseded by a local apply belongs in history only.
                if (PermissionReports.recovered(latest, v.getCurrentRevision(), state.getAgentVersion())) latest = null;
            } else if (PermissionReports.retry(commandDAO, latest, v.getCurrentRevision(), v.getAppliedRevision(),
                    state.getAgentVersion(), System.currentTimeMillis()) == PermissionReports.Retry.WAIT_FOR_INSTALL) {
                v.setAwaitingAppInstall(true);
            }
        }
        v.setLastCommand(ConfigStatusView.LastCommand.from(latest));
        return Response.OK(v);
    }

    // =================================================================================================================
    @ApiOperation(value = "Configuration sync summary", notes = "Per configuration: how many devices applied its current revision.")
    @GET
    @Path("/configurations/syncSummary")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getSyncSummary() {
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) return Response.PERMISSION_DENIED();
        return unsecureDAO.inOneSnapshot(() -> syncSummary(customerId.get()));
    }

    private Response syncSummary(Integer customerId) {
        Map<Integer, DesiredConfigBuilder> baseByConfig = new HashMap<>();
        Map<Integer, ConfigSyncSummary> out = new LinkedHashMap<>();
        Set<String> accessible = deviceDAO.getDeviceNumbersAccessibleToUser();
        List<DeviceSyncRow> rows = commandDAO.listDevicesForSync(customerId).stream()
                .filter(row -> accessible.contains(row.getDeviceNumber())).collect(Collectors.toList());
        Integer[] ids = rows.stream().filter(row -> !row.isWiped()).map(DeviceSyncRow::getDeviceId).toArray(Integer[]::new);
        Map<Integer, List<DeviceAppPermission>> overrides = ids.length == 0 ? Collections.emptyMap()
                : unsecureDAO.getDeviceAppPermissionsForDevices(ids).stream()
                        .collect(Collectors.groupingBy(DeviceAppPermission::getDeviceId));
        Map<Integer, List<DeviceAppOverride>> rules = unsecureDAO.getAppOverrides(ids).stream()
                .filter(r -> r.getSerialNumber() == 0).collect(Collectors.groupingBy(DeviceAppOverride::getDeviceId));
        Map<Integer, DeviceLocationPolicy> locations = unsecureDAO.getDeviceLocationPolicies(ids)
                .stream().collect(Collectors.toMap(p -> p.getDeviceId(), p -> p));
        for (DeviceSyncRow row : rows) {
            Integer cfgId = row.getConfigurationId();
            ConfigSyncSummary s = out.computeIfAbsent(cfgId, id -> { ConfigSyncSummary x = new ConfigSyncSummary(); x.setConfigurationId(id); return x; });
            if (row.isWiped()) {
                s.setWiped(s.getWiped() + 1);
                continue;
            }
            s.setTotal(s.getTotal() + 1);
            // containsKey/put, not computeIfAbsent: a configuration whose plugin fails has a null document, which
            // computeIfAbsent wouldn't keep, so the document would be rebuilt (and fail again) for every device on it.
            if (!baseByConfig.containsKey(cfgId)) {
                baseByConfig.put(cfgId, configReconciler.summaryBase(cfgId));
            }
            DesiredConfigBuilder base = rules.containsKey(row.getDeviceId())
                    ? configReconciler.summaryBase(cfgId, rules.get(row.getDeviceId())) : baseByConfig.get(cfgId);
            DesiredConfig doc = base == null ? null : base.forDevice(
                    overrides.getOrDefault(row.getDeviceId(), Collections.emptyList()), locations.get(row.getDeviceId()),
                    row.getWifiRadioOverride());
            Set<String> tokens = AgentCapabilityTokens.flatten(row.getCapabilitiesJson());
            // Per device: an agent without app permission support is compared with what it can apply.
            String current = ConfigReconciler.statusRevision(doc, tokens);
            boolean supported = AgentCapabilityTokens.isAllowed(DesiredConfigBuilder.CAPABILITY, tokens);
            if (!supported) {
                s.setUnsupported(s.getUnsupported() + 1);
            } else if (row.getAppliedConfigRevision() == null) {
                s.setNeverSeen(s.getNeverSeen() + 1);
            } else if (row.getAppliedConfigRevision().equals(current)) {
                s.setInSync(s.getInSync() + 1);
                if (row.isLastApplyDeferred()) s.setDeferred(s.getDeferred() + 1);
            } else {
                s.setOutOfSync(s.getOutOfSync() + 1);
            }
        }
        return Response.OK(new ArrayList<>(out.values()));
    }

    // =================================================================================================================
    @GET
    @Path("/devices/{deviceId}/android-users")
    @Produces(MediaType.APPLICATION_JSON)
    public Response androidUsers(@PathParam("deviceId") String number) {
        return withAndroidDevice(number, device -> androidUsers(device, null, null));
    }

    @GET
    @Path("/devices/{deviceId}/android-users/{serial:[0-9]+}/apps")
    @Produces(MediaType.APPLICATION_JSON)
    public Response androidUserApps(@PathParam("deviceId") String number, @PathParam("serial") int serial) {
        return withAndroidDevice(number, device -> {
            ObjectNode report = AndroidUserApps.detail(commandDAO.userApps(device.getId(), serial));
            return report == null ? Response.ERROR(AndroidUsers.UNAVAILABLE) : Response.OK(report);
        });
    }

    @GET
    @Path("/devices/{deviceId}/android-users/{serial:[0-9]+}/apps/permissions/inventory")
    @Produces(MediaType.APPLICATION_JSON)
    public Response androidUserPermissionInventory(@PathParam("deviceId") String number, @PathParam("serial") int serial) {
        return withAndroidDevice(number, device -> {
            if (!UserAppPolicies.present(userRoster(device, true), serial)) return Response.ERROR(AndroidUsers.UNAVAILABLE);
            return Response.OK(commandDAO.permissionInventory(device.getId(), serial));
        });
    }

    @POST
    @Path("/devices/{deviceId}/android-users/{serial:[0-9]+}/apps/permissions/inventory/scan")
    @Produces(MediaType.APPLICATION_JSON)
    public Response scanAndroidUserPermissionInventory(@PathParam("deviceId") String number, @PathParam("serial") int serial) {
        if (!canEditDevices("scan Android user permissions")) return Response.PERMISSION_DENIED();
        return withAndroidDevice(number, device -> {
            ObjectNode payload = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("serialNumber", serial);
            if (AdminCommandPolicy.refusalFor(device) != null) return Response.ERROR(AdminCommandPolicy.WIPED);
            if (!reportsCapability(device, com.hmdm.util.UserPermissionInventory.CAPABILITY)
                    || !UserAppOperations.available(userRoster(device, true), serial,
                    CommandPayloads.USER_PERMISSION_INVENTORY, payload)) return Response.ERROR(AndroidUsers.UNAVAILABLE);
            try {
                Response response = configReconciler.withAppPolicy(device, (current, policy, apps) -> {
                    if (AdminCommandPolicy.refusalFor(current) != null) return Response.ERROR(AdminCommandPolicy.WIPED);
                    if (!UserAppOperations.available(userRoster(current, true), serial,
                            CommandPayloads.USER_PERMISSION_INVENTORY, payload)) return Response.ERROR(AndroidUsers.UNAVAILABLE);
                    AgentCommand queued = enqueue(current, CommandPayloads.USER_PERMISSION_INVENTORY, payload.toString(),
                            com.hmdm.util.UserPermissionInventory.CAPABILITY, false, true);
                    return queued == null ? Response.ERROR(AndroidUsers.BUSY)
                            : Response.OK(CommandHistoryView.from(queued, Actor.loginsVisible()));
                });
                if (response == null) return Response.ERROR(AndroidUsers.UNAVAILABLE);
                if (response.getStatus() == Response.ResponseStatus.OK) wakeHub.wake(number, "users");
                return response;
            } catch (RuntimeException e) {
                if (AgentCommandDAO.androidUserCommandBusy(e)) return Response.ERROR(AndroidUsers.BUSY);
                throw e;
            }
        });
    }
    @GET
    @Path("/devices/{deviceId}/android-users/{serial:[0-9]+}/apps/{pkg}/permissions")
    @Produces(MediaType.APPLICATION_JSON)
    public Response androidUserPermissions(@PathParam("deviceId") String number, @PathParam("serial") int serial,
                                           @PathParam("pkg") String pkg) {
        return withAndroidDevice(number, device ->
                Response.OK(AndroidUserApps.detail(commandDAO.userPermissions(device.getId(), serial, pkg))));
    }

    @POST
    @Path("/devices/{deviceId}/android-users/{serial:[0-9]+}/apps/{pkg}/permissions/{action:scan|set}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response changeAndroidUserPermissions(@PathParam("deviceId") String number, @PathParam("serial") int serial,
                                                 @PathParam("pkg") String pkg, @PathParam("action") String action,
                                                 JsonNode body) {
        if (!canEditDevices("manage Android user app permissions")) return Response.PERMISSION_DENIED();
        String type = "users.apps.permissions." + action;
        if (serial < 0 || !CommandPayloads.userPermissionCommand(type) || body == null || !body.isObject()
                || body.size() != ("set".equals(action) ? 7 : 4)
                || AndroidUsers.serial(body.get("confirmSerialNumber")) != serial) return Response.ERROR(AndroidUsers.INVALID);
        ObjectNode change = ((ObjectNode) body).deepCopy().put("packageName", pkg);
        return withAndroidDevice(number, device -> queueUserApp(device, serial, type, change));
    }

    @POST
    @Path("/devices/{deviceId}/android-users/{serial:[0-9]+}/apps/{action:installExisting|install|uninstall}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response changeAndroidUserApp(@PathParam("deviceId") String number, @PathParam("serial") int serial,
                                         @PathParam("action") String action, JsonNode body) {
        if (!canEditDevices("manage Android user applications")) return Response.PERMISSION_DENIED();
        String type = "users.apps." + action;
        if (CommandPayloads.USER_INSTALL.equals(type) && !SecurityContext.get().hasPermission("applications")) {
            return Response.PERMISSION_DENIED();
        }
        if (serial < 0 || !CommandPayloads.userAppCommand(type) || CommandPayloads.userPermissionCommand(type)
                || body == null || !body.isObject()
                || AndroidUsers.serial(body.get("confirmSerialNumber")) != serial) return Response.ERROR(AndroidUsers.INVALID);
        return withAndroidDevice(number, device -> queueUserApp(device, serial, type, body));
    }

    @GET
    @Path("/devices/{deviceId}/android-users/{serial:[0-9]+}/app-policy")
    @Produces(MediaType.APPLICATION_JSON)
    public Response androidAppPolicy(@PathParam("deviceId") String number, @PathParam("serial") int serial) {
        return withAndroidDevice(number, device -> {
            if (!UserAppPolicies.present(userRoster(device, true), serial)) return Response.ERROR(AndroidUsers.UNAVAILABLE);
            return policyView(device, serial);
        });
    }

    private Response policyView(Device device, int serial) {
        Configuration cfg = unsecureDAO.getConfigurationById(device.getConfigurationId());
        if (cfg == null) return Response.ERROR(AndroidUsers.UNAVAILABLE);
        return Response.OK(UserAppPolicies.view(cfg, unsecureDAO.getPlainConfigurationAppsOptimized(cfg.getId()),
                configReconciler.appRules(device), serial));
    }

    @PUT
    @Path("/devices/{deviceId}/android-users/{serial:[0-9]+}/app-policy")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response updateAndroidAppPolicy(@PathParam("deviceId") String number, @PathParam("serial") int serial,
                                            JsonNode body) {
        if (!canEditDevices("edit user app policy") || !SecurityContext.get().hasPermission("applications")) {
            return Response.PERMISSION_DENIED();
        }
        if (!UserAppPolicies.valid(body, serial)) return Response.ERROR(AndroidUsers.INVALID);
        return withAndroidDevice(number, device -> {
            DeviceAppOverride rule = UserAppPolicies.rule(device, serial, body);
            if ("install".equals(rule.getMode())) {
                try {
                    ObjectNode trusted = UserAppOperations.fromLibrary(device, serial, body, applicationDAO, configAppInstaller);
                    if (trusted == null) return Response.ERROR(UserAppOperations.VERSION);
                    rule.setPayload(trusted.toString());
                } catch (IllegalArgumentException | InstallIntegrity.LookupFailedException e) {
                    return Response.ERROR(UserAppOperations.VERSION);
                }
            }
            Response result = unsecureDAO.withLockedPolicy(number, current -> {
                if (current == null || !device.getId().equals(current.getId())) return Response.PERMISSION_DENIED();
                if (AdminCommandPolicy.refusalFor(current) != null) return Response.ERROR(AdminCommandPolicy.WIPED);
                if (!UserAppOperations.available(userRoster(current, true), serial, CommandPayloads.USER_INSTALL, body)) {
                    return Response.ERROR(AndroidUsers.UNAVAILABLE);
                }
                Configuration cfg = unsecureDAO.getConfigurationById(current.getConfigurationId());
                if (cfg == null) return Response.ERROR(AndroidUsers.UNAVAILABLE);
                List<DeviceAppOverride> rules = configReconciler.appRules(current);
                boolean reset = "inherit".equals(rule.getMode());
                if (reset && rules.stream().noneMatch(r -> r.getSerialNumber() == serial
                        && rule.getPackageName().equals(r.getPackageName()))) return policyView(current, serial);
                List<Application> assigned = unsecureDAO.getPlainConfigurationAppsOptimized(cfg.getId());
                String error = UserAppPolicies.validate(rule, cfg, assigned, rules, body);
                if (error != null) return Response.ERROR(error);
                Application install = null;
                if ("install".equals(rule.getMode())) {
                    install = unsecureDAO.overrideApplication(rule);
                    if (install == null) return Response.ERROR(UserAppOperations.VERSION);
                }
                unsecureDAO.saveAppOverride(rule);
                // A previous successful install in history can predate a subsequent profile-driven removal.
                // Honor an explicit install even when the version set has not changed.
                if (serial == 0) {
                    if (reset && assigned.stream().anyMatch(a -> a != null && rule.getPackageName().equals(a.getPkg())
                            && a.getAction() == DesiredConfigBuilder.ACTION_INSTALL)) {
                        install = configAppInstaller.installableApps(device).stream()
                                .filter(a -> rule.getPackageName().equals(a.getPkg())).findFirst().orElse(null);
                    }
                    if (install != null) {
                        AgentCommand command = configAppInstaller.installCommand(device, install, System.currentTimeMillis());
                        if ("pending".equals(command.getStatus())) commandDAO.replaceOpenInstall(command);
                        else commandDAO.insert(command);
                    }
                }
                Actor actor = Actor.current();
                unsecureDAO.auditAppOverride(number, "serial=" + serial + ", package=" + rule.getPackageName()
                        + ", mode=" + rule.getMode() + ", version=" + rule.getVersionCode()
                        + ", actor=" + actor.getOrigin() + "/" + actor.getUserId());
                return policyView(current, serial);
            });
            if (result.getStatus() == Response.ResponseStatus.OK) {
                if (serial == 0) configReconciler.retryNow(device, System.currentTimeMillis());
                wakeHub.wake(number, serial == 0 ? "commands" : "users");
            }
            return result;
        });
    }

    private Response queueUserApp(Device device, int serial, String type, JsonNode body) {
        String number = device.getNumber();
        if (AdminCommandPolicy.refusalFor(device) != null) return Response.ERROR(AdminCommandPolicy.WIPED);
        if (!UserAppOperations.available(userRoster(device, true), serial, type, body)
                || !reportsCapability(device, UserAppOperations.capability(type))) return Response.ERROR(AndroidUsers.UNAVAILABLE);
        try {
            ObjectNode payload;
            if (CommandPayloads.USER_INSTALL.equals(type)) {
                try {
                    payload = UserAppOperations.fromLibrary(device, serial, body, applicationDAO, configAppInstaller);
                } catch (IllegalArgumentException | InstallIntegrity.LookupFailedException e) {
                    return Response.ERROR(UserAppOperations.VERSION);
                }
                if (payload == null) return Response.ERROR(UserAppOperations.VERSION);
            } else {
                payload = UserAppOperations.fromInventory(type, serial, body, id -> commandDAO.userApps(device.getId(), id));
                if (payload == null) return Response.ERROR(UserAppOperations.CHANGED);
            }
            Response response = configReconciler.withAppPolicy(device, (current, policy, apps) -> {
                if (AdminCommandPolicy.refusalFor(current) != null) return Response.ERROR(AdminCommandPolicy.WIPED);
                if (CommandPayloads.USER_PERMISSION_SET.equals(type)) {
                    String saved = commandDAO.userPermissions(current.getId(), serial, payload.get("packageName").textValue());
                    String error = UserPermissionChanges.validate(payload, body, saved, System.currentTimeMillis(), true);
                    if (error != null) return Response.ERROR(error);
                }
                String conflict = UserAppOperations.refusal(type, payload, policy, apps, configReconciler.appRules(current));
                if (conflict != null) return Response.ERROR(conflict);
                AgentCommand queued = enqueue(device, type, payload.toString(), UserAppOperations.capability(type), false, true);
                return queued == null ? Response.ERROR(AndroidUsers.BUSY)
                        : Response.OK(CommandHistoryView.from(queued, Actor.loginsVisible()));
            });
            if (response == null) return Response.ERROR(AndroidUsers.UNAVAILABLE);
            if (response.getStatus() == Response.ResponseStatus.OK) wakeHub.wake(number, "users");
            return response;
        } catch (com.hmdm.security.SecurityException e) {
            return Response.PERMISSION_DENIED();
        } catch (DeviceGoneException e) {
            return deviceGone(number, "manage Android user applications");
        } catch (RuntimeException e) {
            if (AgentCommandDAO.androidUserCommandBusy(e)) return Response.ERROR(AndroidUsers.BUSY);
            throw e;
        }
    }

    private ObjectNode userRoster(Device device, boolean available) {
        Set<String> tokens = AgentCapabilityTokens.flatten(commandDAO.getDeviceCapabilities(device.getNumber()));
        boolean supported = available && tokens.contains(AndroidUsers.CAPABILITY);
        ObjectNode view = AndroidUsers.view(commandDAO.getState(device.getNumber()), supported, System.currentTimeMillis());
        boolean editable = view.path("canManage").booleanValue() && SecurityContext.get().hasPermission("edit_devices");
        view.put("supportsPermissionInventory", tokens.contains(com.hmdm.util.UserPermissionInventory.CAPABILITY));
        for (JsonNode user : view.path("users")) {
            if (editable && UserAppOperations.available(view, AndroidUsers.serial(user.get("serialNumber")),
                    CommandPayloads.USER_PERMISSION_INVENTORY, user)
                    && tokens.contains(com.hmdm.util.UserPermissionInventory.CAPABILITY)) {
                ((ObjectNode) user).put("canScanPermissionInventory", true);
            }
            if (editable && user.path("canManageApps").booleanValue() && tokens.contains(UserPermissionReport.CAPABILITY)) {
                ((ObjectNode) user).put("canManageAppPermissions", true);
            }
            if (!editable || !tokens.contains(UserAppOperations.CAPABILITY)) ((ObjectNode) user).remove("canManageApps");
        }
        return view;
    }

    @POST
    @Path("/devices/{deviceId}/android-users/{action:create|remove|rename}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response changeAndroidUser(@PathParam("deviceId") String number, @PathParam("action") String action,
                                      JsonNode body) {
        if (!canEditDevices("manage Android users")) return Response.PERMISSION_DENIED();
        return withAndroidDevice(number, device -> androidUsers(device, action, body));
    }

    private Response withAndroidDevice(String number, Function<Device, Response> request) {
        if (!SecurityContext.get().getCurrentCustomerId().isPresent()) return Response.PERMISSION_DENIED();
        Device device = unsecureDAO.getDeviceByNumber(number);
        if (device == null) return Response.ERROR("error.agent.device.unknown");
        if (!deviceDAO.isAccessibleToUser(device)) return Response.PERMISSION_DENIED();
        return request.apply(device);
    }

    private Response androidUsers(Device device, String action, JsonNode body) {
        String number = device.getNumber();
        String refused = AdminCommandPolicy.refusalFor(device);
        if (action != null && refused != null) return Response.ERROR(refused);
        long now = System.currentTimeMillis();
        ObjectNode view = userRoster(device, refused == null);
        if (action == null) {
            view.put("wakeConnected", wakeHub.isOnline(number));
            if (view.path("users").size() > 0) AndroidUserApps.addCounts(view, commandDAO.userAppCounts(device.getId()));
            return Response.OK(view);
        }
        if (!view.path("canManage").booleanValue()) return Response.ERROR(AndroidUsers.UNAVAILABLE);
        if (body == null || !body.isObject()) return Response.ERROR(AndroidUsers.INVALID);
        if ("rename".equals(action)) {
            int serial = AndroidUsers.serial(body.get("serialNumber"));
            String alias = AndroidUsers.name(body.get("alias"), true);
            if (serial < 0 || alias == null) return Response.ERROR(AndroidUsers.INVALID);
            return commandDAO.renameAndroidUser(number, serial, alias, now - AndroidUsers.MAX_AGE)
                    ? Response.OK() : Response.ERROR(AndroidUsers.UNAVAILABLE);
        }
        String type = "users." + action;
        ObjectNode payload = AndroidUsers.payload(type, body, view);
        if (payload == null) {
            return Response.ERROR(AndroidUsers.REMOVE.equals(type) ? AndroidUsers.UNSAFE : AndroidUsers.INVALID);
        }
        try {
            AgentCommand queued = enqueue(device, type, payload.toString(), AndroidUsers.CAPABILITY, false, true);
            return Response.OK(CommandHistoryView.from(queued, Actor.loginsVisible()));
        } catch (DeviceGoneException e) {
            return deviceGone(number, "manage Android users");
        } catch (RuntimeException e) {
            if (AgentCommandDAO.androidUserCommandBusy(e)) return Response.ERROR(AndroidUsers.BUSY);
            throw e;
        }
    }

    @ApiOperation(value = "Device telemetry", notes = "Latest full census snapshot (JSON) reported by the agent.")
    @GET
    @Path("/devices/{deviceId}/telemetry")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getTelemetry(@PathParam("deviceId") String deviceId) {
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) {
            return Response.PERMISSION_DENIED();
        }
        Device device = unsecureDAO.getDeviceByNumber(deviceId);
        if (device == null) {
            return Response.ERROR("error.agent.device.unknown");
        }
        if (!deviceDAO.isAccessibleToUser(device)) {
            return Response.PERMISSION_DENIED();
        }
        com.hmdm.persistence.domain.DeviceState s = commandDAO.getState(deviceId);
        String json = s == null ? null : s.getTelemetry();
        try {
            if (json == null) return Response.OK(null);
            JsonNode telemetry = new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
            commandDAO.addWifiObservation(device.getWipedAt() == null ? device.getId() : null,
                    telemetry, s.getLocationServicesEnabled(), System.currentTimeMillis());
            return Response.OK(telemetry);
        } catch (Exception e) {
            return Response.OK(null);
        }
    }

    // =================================================================================================================
    @ApiOperation(value = "Device events", notes = "Agent lifecycle event timeline, newest first.")
    @GET
    @Path("/devices/{deviceId}/events")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listEvents(@PathParam("deviceId") String deviceId,
                               @QueryParam("since") Long since,
                               @QueryParam("limit") Integer limit) {
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) {
            return Response.PERMISSION_DENIED();
        }
        Device device = unsecureDAO.getDeviceByNumber(deviceId);
        if (device == null) {
            return Response.ERROR("error.agent.device.unknown");
        }
        if (!deviceDAO.isAccessibleToUser(device)) {
            return Response.PERMISSION_DENIED();
        }
        long sinceMillis = since == null ? 0L : since;
        int cap = limit == null ? 200 : Math.min(limit, 500);
        return Response.OK(commandDAO.listEvents(deviceId, sinceMillis, cap));
    }

    // =================================================================================================================
    @ApiOperation(value = "Command history", notes = "Command lifecycle history for a device, newest first. "
            + "Payloads are never returned (they can embed secrets); app commands carry the package as 'subject'. "
            + "'origin' says who created a command (user, support or server; absent before 0.7.0). Users with the "
            + "settings permission also get 'createdByLogin' (who signed in; not for support) and 'createdAs' (the "
            + "account they signed in as); without it, support reads as user.")
    @GET
    @Path("/devices/{deviceId}/commands")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listCommands(@PathParam("deviceId") String deviceId,
                                 @QueryParam("since") Long since) {
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) {
            return Response.PERMISSION_DENIED();
        }
        Device device = unsecureDAO.getDeviceByNumber(deviceId);
        if (device == null) {
            return Response.ERROR("error.agent.device.unknown");
        }
        if (!deviceDAO.isAccessibleToUser(device)) {
            return Response.PERMISSION_DENIED();
        }
        long sinceMillis = since == null ? 0L : since;
        return Response.OK(CommandHistoryView.fromAll(commandDAO.listHistory(deviceId, sinceMillis, 200),
                Actor.loginsVisible()));
    }

    // =================================================================================================================
    @ApiOperation(value = "Location history", notes = "Recent location breadcrumb trail for a device, newest first.")
    @GET
    @Path("/devices/{deviceId}/locations")
    @Produces(MediaType.APPLICATION_JSON)
    public Response listLocations(@PathParam("deviceId") String deviceId,
                                  @QueryParam("since") Long since) {
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) {
            return Response.PERMISSION_DENIED();
        }
        Device device = unsecureDAO.getDeviceByNumber(deviceId);
        if (device == null) {
            return Response.ERROR("error.agent.device.unknown");
        }
        if (!deviceDAO.isAccessibleToUser(device)) {
            return Response.PERMISSION_DENIED();
        }
        long sinceMillis = since == null ? 0L : since;
        return Response.OK(commandDAO.listLocations(deviceId, sinceMillis, 500));
    }

    @GET
    @Path("/devices/{deviceId}/location-policy")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getLocationPolicy(@PathParam("deviceId") String deviceId) {
        Device device = accessibleDevice(deviceId);
        if (device == null) return Response.ERROR("error.agent.device.unknown");
        DeviceLocationPolicy override = locationPolicyDAO.get(deviceId);
        Configuration cfg = unsecureDAO.getConfigurationById(device.getConfigurationId());
        return Response.OK(locationPolicyView(cfg, override, deviceId));
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = false)
    public static class LocationPolicyRequest {
        public String services;
        public String reporting;
        public Boolean confirmTracking;
        private Integer intervalMinutes;
        private boolean intervalProvided;

        @com.fasterxml.jackson.annotation.JsonSetter("intervalMinutes")
        public void setIntervalMinutes(Integer value) {
            intervalMinutes = value;
            intervalProvided = true;
        }
    }

    @PUT
    @Path("/devices/{deviceId}/location-policy")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response putLocationPolicy(@PathParam("deviceId") String deviceId, LocationPolicyRequest request) {
        if (!canEditDevices("update location policy")) return Response.PERMISSION_DENIED();
        Device device = accessibleDevice(deviceId);
        if (device == null) return Response.ERROR("error.agent.device.unknown");
        if (request == null || !java.util.Arrays.asList("inherit", "on", "off", "user").contains(request.services)
                || !java.util.Arrays.asList("inherit", "off", "passive", "active").contains(request.reporting)) {
            return Response.ERROR("error.locationPolicy.invalid");
        }
        if (!DesiredConfigBuilder.validLocationInterval(request.intervalMinutes)) {
            return Response.ERROR("error.locationPolicy.intervalInvalid");
        }
        Response saved = unsecureDAO.withLockedPolicy(deviceId, current -> {
            if (current == null || !current.getId().equals(device.getId())
                    || !java.util.Objects.equals(current.getCustomerId(), device.getCustomerId())) return Response.PERMISSION_DENIED();
            if (AdminCommandPolicy.refusalFor(current) != null) return Response.ERROR(AdminCommandPolicy.WIPED);
            Configuration cfg = unsecureDAO.getConfigurationById(current.getConfigurationId());
            if (cfg == null) return Response.ERROR("error.notfound.object");
            DeviceLocationPolicy previous = locationPolicyDAO.get(deviceId);
            if (("active".equals(request.reporting) || "passive".equals(request.reporting))
                    && (previous == null || !request.reporting.equals(previous.getReporting()))
                    && DesiredConfigBuilder.isDoNotTrack(cfg) && !Boolean.TRUE.equals(request.confirmTracking)) {
                return Response.ERROR("error.locationPolicy.confirmTracking");
            }
            Actor actor = Actor.current();
            Integer interval = request.intervalProvided || previous == null ? request.intervalMinutes : previous.getIntervalMinutes();
            locationPolicyDAO.save(deviceId, request.services, request.reporting, interval, actor.getOrigin() + "/" + actor.getUserId());
            return Response.OK(locationPolicyView(cfg, locationPolicyDAO.get(deviceId), deviceId));
        });
        if (saved.getStatus() == Response.ResponseStatus.OK) {
            configReconciler.retryNow(device, System.currentTimeMillis());
            wakeHub.wake(deviceId, "commands");
        }
        return saved;
    }

    @GET
    @Path("/devices/{deviceId}/wifi-radio-policy")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getWifiRadioPolicy(@PathParam("deviceId") String deviceId) {
        return unsecureDAO.inOneSnapshot(() -> {
            Device device = accessibleDevice(deviceId);
            if (device == null) return Response.ERROR("error.agent.device.unknown");
            Configuration cfg = unsecureDAO.getConfigurationById(device.getConfigurationId());
            return Response.OK(wifiRadioPolicyView(cfg, device.getWifiRadioOverride()));
        });
    }

    public static class WifiRadioPolicyRequest {
        public String mode;
    }

    @PUT
    @Path("/devices/{deviceId}/wifi-radio-policy")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response putWifiRadioPolicy(@PathParam("deviceId") String deviceId, WifiRadioPolicyRequest request) {
        if (!canEditDevices("update Wi-Fi radio policy")) return Response.PERMISSION_DENIED();
        Device device = accessibleDevice(deviceId);
        if (device == null) return Response.ERROR("error.agent.device.unknown");
        if (request == null || !java.util.Arrays.asList("inherit", "notManaged", "on", "off", "keepOn").contains(request.mode)) {
            return Response.ERROR("error.wifiRadioPolicy.invalid");
        }
        String override = "inherit".equals(request.mode) ? null : request.mode;
        Response saved = unsecureDAO.withLockedPolicy(deviceId, current -> {
            if (current == null || !current.getId().equals(device.getId())
                    || current.getCustomerId() != device.getCustomerId()) return Response.PERMISSION_DENIED();
            if (AdminCommandPolicy.refusalFor(current) != null) return Response.ERROR(AdminCommandPolicy.WIPED);
            Configuration cfg = unsecureDAO.getConfigurationById(current.getConfigurationId());
            if (cfg == null) return Response.ERROR("error.notfound.object");
            unsecureDAO.updateWifiRadioOverride(current.getId(), override);
            return Response.OK(wifiRadioPolicyView(cfg, override));
        });
        if (saved.getStatus() == Response.ResponseStatus.OK) {
            try {
                configReconciler.retryNow(device, System.currentTimeMillis());
                wakeHub.wake(deviceId, "commands");
            } catch (DeviceGoneException e) {
                return deviceGone(deviceId, "update Wi-Fi radio policy");
            }
        }
        return saved;
    }

    private static Map<String, String> wifiRadioPolicyView(Configuration cfg, String override) {
        String profile = DesiredConfigBuilder.profileWifiRadioMode(cfg);
        Map<String, String> m = new LinkedHashMap<>();
        m.put("mode", override == null ? "inherit" : override);
        m.put("profileMode", profile);
        m.put("effectiveMode", override == null ? profile : override);
        return m;
    }

    private Device accessibleDevice(String number) {
        if (!SecurityContext.get().getCurrentCustomerId().isPresent()) return null;
        Device d = unsecureDAO.getDeviceByNumber(number);
        return d != null && deviceDAO.isAccessibleToUser(d) ? d : null;
    }

    private Map<String, Object> locationPolicyView(Configuration cfg,
            DeviceLocationPolicy p, String number) {
        Map<String, Object> m = new LinkedHashMap<>();
        String s = p == null ? "inherit" : p.getServices(), r = p == null ? "inherit" : p.getReporting();
        m.put("services", s); m.put("reporting", r);
        m.put("profileServices", DesiredConfigBuilder.profileServices(cfg));
        m.put("profileReporting", DesiredConfigBuilder.profileReporting(cfg));
        m.put("effectiveServices", DesiredConfigBuilder.effectiveServices(cfg, p));
        m.put("effectiveReporting", DesiredConfigBuilder.effectiveReporting(cfg, p));
        Integer interval = p == null ? null : p.getIntervalMinutes();
        int profileInterval = cfg == null || cfg.getLocationIntervalMinutes() == null ? 0 : cfg.getLocationIntervalMinutes();
        m.put("intervalMinutes", interval);
        m.put("profileIntervalMinutes", profileInterval);
        m.put("effectiveIntervalMinutes", interval == null ? profileInterval : interval);
        m.put("intervalSupported", AgentCapabilityTokens.flatten(commandDAO.getDeviceCapabilities(number))
                .contains("device.locationInterval"));
        DeviceState state = commandDAO.getState(number);
        if (state != null) {
            if (state.getLocationServicesEnabled() != null) m.put("actualServices", state.getLocationServicesEnabled());
            if (state.getLocationReportingMode() != null) m.put("actualReporting", state.getLocationReportingMode());
        }
        return m;
    }

    // =================================================================================================================
    @ApiOperation(value = "Retry configuration apply", notes = "Queues the device's configuration (config.apply) now, "
            + "without the hour the server otherwise waits after a failed attempt, and wakes the device. Answers "
            + "{result, connected, powerMode}: result is queued, alreadyQueued (one is on its way: the device is woken for it), "
            + "inSync, appPermissionsUnsupported (the device applied all but the app permission rules, which its "
            + "agent can't apply), appAccessUnsupported (the agent can't enforce the app-use allowlist), unsupported "
            + "(the agent can't apply configurations), noConfiguration or "
            + "buildFailed (the configuration can't be built: see the server log); connected is false when the device has no live "
            + "connection, so it gets the configuration at its next check-in; powerMode is the connection mode the "
            + "device last reported (adaptive holds the connection only while the screen is on or it charges).")
    @POST
    @Path("/devices/{deviceId}/retryConfig")
    @Produces(MediaType.APPLICATION_JSON)
    public Response retryConfig(@PathParam("deviceId") String deviceId) {
        if (!canEditDevices("retry configuration apply")) {
            return Response.PERMISSION_DENIED();
        }
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) {
            return Response.PERMISSION_DENIED();
        }
        Device device = unsecureDAO.getDeviceByNumber(deviceId);
        if (device == null) {
            return Response.ERROR("error.agent.device.unknown");
        }
        Response refused = queueRefusal(device);
        if (refused != null) {
            return refused;
        }
        ConfigReconciler.Retry result;
        try {
            result = configReconciler.retryNow(device, System.currentTimeMillis());
        } catch (DeviceGoneException e) {
            return deviceGone(deviceId, "retry configuration apply");
        }
        Map<String, Object> reach = reach(deviceId);
        if (result == ConfigReconciler.Retry.QUEUED || result == ConfigReconciler.Retry.ALREADY_QUEUED) {
            wakeHub.wake(deviceId, "commands");
        }
        logger.info("Retry apply for device {} by user {}: {}", deviceId,
                SecurityContext.get().getCurrentUser().map(u -> u.getLogin()).orElse("?"), result);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("result", retryResultName(result));
        body.putAll(reach);
        return Response.OK(body);
    }

    /**
     * The API's name for a retry result: queued, alreadyQueued, inSync, appPermissionsUnsupported,
     * appAccessUnsupported, unsupported,
     * noConfiguration, buildFailed.
     */
    static String retryResultName(ConfigReconciler.Retry result) {
        switch (result) {
            case QUEUED: return "queued";
            case ALREADY_QUEUED: return "alreadyQueued";
            case IN_SYNC: return "inSync";
            case APP_PERMISSIONS_UNSUPPORTED: return "appPermissionsUnsupported";
            case APP_ACCESS_UNSUPPORTED: return "appAccessUnsupported";
            case APP_UNINSTALL_UNSUPPORTED: return "appUninstallUnsupported";
            case UNSUPPORTED: return "unsupported";
            case BUILD_FAILED: return "buildFailed";
            default: return "noConfiguration";
        }
    }

    // =================================================================================================================
    @ApiOperation(value = "Force sync", notes = "Wake the device now so it pulls pending commands + reports state. " +
            "Answers {connected, powerMode}: connected is false when the device has no live connection, so the wake " +
            "can't reach it and it syncs at its next check-in; powerMode is the connection mode it last reported " +
            "(adaptive holds the connection only while the screen is on or it charges), left out when unknown.")
    @POST
    @Path("/devices/{deviceId}/sync")
    @Produces(MediaType.APPLICATION_JSON)
    public Response forceSync(@PathParam("deviceId") String deviceId) {
        if (!canEditDevices("force sync")) {
            return Response.PERMISSION_DENIED();
        }
        Optional<Integer> customerId = SecurityContext.get().getCurrentCustomerId();
        if (!customerId.isPresent()) {
            return Response.PERMISSION_DENIED();
        }
        Device device = unsecureDAO.getDeviceByNumber(deviceId);
        if (device == null) {
            return Response.ERROR("error.agent.device.unknown");
        }
        if (!deviceDAO.isAccessibleToUser(device)) {
            return Response.PERMISSION_DENIED();
        }
        // The wake is dropped without a live socket: say so, so the console doesn't report a sync that can't happen.
        Map<String, Object> reach = reach(deviceId);
        wakeHub.wake(deviceId, "commands");
        return Response.OK(reach);
    }

    /**
     * Whether a wake reaches the device now ({@code connected}: it holds the wake socket), and the connection mode it
     * last reported ({@code powerMode}, left out when unknown): with {@code adaptive} (Battery-saver) the agent holds
     * the socket only while its screen is on or it is charging, so the console can say why a wake went nowhere.
     */
    private Map<String, Object> reach(String deviceNumber) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("connected", wakeHub.isOnline(deviceNumber));
        DeviceState state = commandDAO.getState(deviceNumber);
        if (state != null && state.getPowerMode() != null) {
            body.put("powerMode", state.getPowerMode());
        }
        return body;
    }
}
