package com.hmdm.rest.resource.support;

import com.hmdm.persistence.DeviceGoneException;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.UnsecureDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.Application;
import com.hmdm.persistence.domain.Configuration;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.DeviceAppOverride;
import com.hmdm.persistence.domain.DeviceAppPermission;
import com.hmdm.persistence.domain.DeviceLocationPolicy;
import com.hmdm.persistence.domain.DeviceSearchRequest.SyncFilter;
import com.hmdm.persistence.domain.DeviceSyncRow;
import com.hmdm.rest.json.agent.ConfigSyncSummary;
import com.hmdm.rest.json.agent.DesiredAppPermissions;
import com.hmdm.rest.json.agent.DesiredConfig;
import com.hmdm.util.AgentCapabilityTokens;
import com.hmdm.util.ConfigReconcileDecision;
import com.hmdm.util.DesiredConfigBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Desired-state reconciliation for the command-driven agent. Called from every check-in: if the device's
 * reported applied revision differs from its configuration's current revision, queue ONE {@code config.apply}.
 * The document is rebuilt from the current assignment, shared settings and device overrides each time.
 *
 * <p>It is also re-sent when the device runs a different agent version than the one the last completed
 * config.apply was queued for (a newer agent may support policy keys the old one reported {@code unsupported}),
 * and keeps being re-sent until one queued for the new version comes back done (a failed or expired attempt
 * keeps the normal backoff).</p>
 *
 * <p>A config.apply handed out before a check-in that carries no result for it is ended as abandoned, so it never
 * holds back the configuration: the agent runs commands inside its check-in and reports them on the next one, so it
 * restarted mid-apply or never got the response. At most one config.apply is open per device (a partial unique
 * index); a check-in that loses the race to queue it just leaves it to the one that won.</p>
 */
@Singleton
public class ConfigReconciler {
    private static final Logger logger = LoggerFactory.getLogger(ConfigReconciler.class);

    private final UnsecureDAO unsecureDAO;
    private final AgentCommandDAO commandDAO;
    private final ExtensionPoints extensionPoints;
    private final KioskBackgroundImageUrls backgroundImageUrls;

    /**
     * @param extensionPoints     the server plugins' policy keys, from the plugins on for each configuration's
     *                            customer (none without plugins)
     * @param backgroundImageUrls builds the kiosk background image URL from the current base URL as the document is
     *                            built; null sends the URL stored with the configuration
     */
    @Inject
    public ConfigReconciler(UnsecureDAO unsecureDAO, AgentCommandDAO commandDAO, ExtensionPoints extensionPoints,
                            KioskBackgroundImageUrls backgroundImageUrls) {
        this.unsecureDAO = unsecureDAO;
        this.commandDAO = commandDAO;
        this.extensionPoints = extensionPoints;
        this.backgroundImageUrls = backgroundImageUrls;
    }

    /** Sends the stored kiosk background image URL as is (tests that don't involve the image). */
    public ConfigReconciler(UnsecureDAO unsecureDAO, AgentCommandDAO commandDAO, ExtensionPoints extensionPoints) {
        this(unsecureDAO, commandDAO, extensionPoints, null);
    }

    /** The desired-state document for the device's configuration, or null when it has none. */
    public DesiredConfig currentDocument(Device device) {
        Snapshot s = unsecureDAO.inOneSnapshot(() -> {
            // The device may have moved since authentication. Read its assignment and both layers together.
            Device current = device == null || device.getId() == null ? device : unsecureDAO.getDeviceById(device.getId());
            return snapshot(current);
        });
        return s == null ? null : prepare(s).forDevice(s.overrides, s.location, s.wifiRadioOverride);
    }

    private Snapshot snapshot(Device current) {
        if (current == null || current.getConfigurationId() == null) return null;
        List<DeviceAppPermission> overrides = current.getId() == null ? Collections.emptyList()
                : unsecureDAO.getDeviceAppPermissions(current.getId());
        DeviceLocationPolicy location = unsecureDAO.getDeviceLocationPolicy(current.getId());
        Snapshot s = read(current.getConfigurationId(), overrides, location);
        if (s != null && current.getId() != null) {
            s.rules = appRules(current);
            s.wifiRadioOverride = current.getWifiRadioOverride();
        }
        return s;
    }

    /** Read after any concurrent edit commits and hold the registration lock through the pending command update. */
    public AgentCommand withDeliveryPolicy(Device device, Function<DesiredConfig, AgentCommand> claim) {
        return withAppPolicy(device, (current, policy, apps) -> claim.apply(policy));
    }

    @FunctionalInterface
    public interface AppPolicyAction<T> {
        T apply(Device current, DesiredConfig policy, List<Application> apps);
    }

    /** A package operation needs the configuration's exact Install pins as well as the policy document. */
    public <T> T withAppPolicy(Device device, AppPolicyAction<T> action) {
        return unsecureDAO.withLockedPolicy(device.getNumber(), current -> {
            if (current == null || !current.getId().equals(device.getId())) {
                throw new DeviceGoneException(device.getNumber(), null);
            }
            if (current.getConfigurationId() == null) return action.apply(current, null, Collections.emptyList());
            Snapshot s = snapshot(current);
            return s == null ? null : action.apply(current, prepare(s).forDevice(s.overrides, s.location, s.wifiRadioOverride),
                    DesiredConfigBuilder.overrideApps(s.cfg, s.apps, s.rules));
        });
    }

    public List<DeviceAppOverride> appRules(Device device) {
        return unsecureDAO.getAppOverrides(new Integer[]{device.getId()});
    }

    private DesiredConfigBuilder prepare(Snapshot s) {
        return DesiredConfigBuilder.prepare(s.cfg, s.apps, extensionPoints.contributors(s.cfg.getCustomerId()), s.rules);
    }

    /** Both the dashboard and the filtered list use the same snapshot and per-device revision rules. */
    public List<ConfigSyncSummary> syncSummary(Integer customerId, Set<String> accessible) {
        return syncSummary(customerId, accessible, (bucket, id) -> {});
    }

    public Integer[] devicesBySync(Integer customerId, Set<String> accessible, SyncFilter filter) {
        List<Integer> ids = new ArrayList<>();
        syncSummary(customerId, accessible, (bucket, id) -> {
            if (bucket == filter) ids.add(id);
        });
        return ids.toArray(new Integer[0]);
    }

    private List<ConfigSyncSummary> syncSummary(Integer customerId, Set<String> accessible,
                                                BiConsumer<SyncFilter, Integer> include) {
        Map<Integer, DesiredConfigBuilder> baseByConfig = new HashMap<>();
        Map<Integer, ConfigSyncSummary> out = new LinkedHashMap<>();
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
                baseByConfig.put(cfgId, summaryBase(cfgId));
            }
            DesiredConfigBuilder base = rules.containsKey(row.getDeviceId())
                    ? summaryBase(cfgId, rules.get(row.getDeviceId())) : baseByConfig.get(cfgId);
            DesiredConfig doc = base == null ? null : base.forDevice(
                    overrides.getOrDefault(row.getDeviceId(), Collections.emptyList()), locations.get(row.getDeviceId()),
                    row.getWifiRadioOverride());
            Set<String> tokens = AgentCapabilityTokens.flatten(row.getCapabilitiesJson());
            // Per device: an agent without app permission support is compared with what it can apply.
            String current = statusRevision(doc, tokens);
            boolean supported = AgentCapabilityTokens.isAllowed(DesiredConfigBuilder.CAPABILITY, tokens);
            if (!supported) {
                s.setUnsupported(s.getUnsupported() + 1);
                include.accept(SyncFilter.UNSUPPORTED, row.getDeviceId());
            } else if (row.getAppliedConfigRevision() == null) {
                s.setNeverSeen(s.getNeverSeen() + 1);
                include.accept(SyncFilter.NEVER_SEEN, row.getDeviceId());
            } else if (row.getAppliedConfigRevision().equals(current)) {
                s.setInSync(s.getInSync() + 1);
                include.accept(SyncFilter.IN_SYNC, row.getDeviceId());
                if (row.isLastApplyDeferred()) {
                    s.setDeferred(s.getDeferred() + 1);
                    include.accept(SyncFilter.DEFERRED, row.getDeviceId());
                }
            } else {
                s.setOutOfSync(s.getOutOfSync() + 1);
                include.accept(SyncFilter.OUT_OF_SYNC, row.getDeviceId());
            }
        }
        return new ArrayList<>(out.values());
    }

    /** Once per configuration, within the summary's snapshot. Overrides are loaded in bulk by the caller. */
    public DesiredConfigBuilder summaryBase(Integer configurationId) {
        return summaryBase(configurationId, Collections.emptyList());
    }

    public DesiredConfigBuilder summaryBase(Integer configurationId, List<DeviceAppOverride> rules) {
        try {
            Snapshot s = read(configurationId, Collections.emptyList(), null);
            if (s != null) s.rules = rules;
            return s == null ? null : prepare(s);
        } catch (IllegalStateException e) {
            logBuildFailed(configurationId, e);
            return null;
        }
    }

    private static final class Snapshot {
        final Configuration cfg;
        List<DeviceAppOverride> rules = Collections.emptyList();
        final List<Application> apps;
        final List<DeviceAppPermission> overrides;

        final DeviceLocationPolicy location;
        String wifiRadioOverride;

        Snapshot(Configuration cfg, List<Application> apps, List<DeviceAppPermission> overrides, DeviceLocationPolicy location) {
            this.location = location;
            this.cfg = cfg;
            this.apps = apps;
            this.overrides = overrides;
        }
    }

    /** Always called in one snapshot so concurrent saves are visible to all reads or none. */
    private Snapshot read(Integer configurationId, List<DeviceAppPermission> overrides, DeviceLocationPolicy location) {
        if (configurationId == null) return null;
        Configuration cfg = unsecureDAO.getConfigurationById(configurationId);
        if (cfg == null) return null;
        // Built now, not when the image was picked: a later base.url change (HTTP -> HTTPS, a new domain) reaches the
        // devices as a new revision instead of a URL the agent refuses.
        if (backgroundImageUrls != null) cfg.setBackgroundImageUrl(backgroundImageUrls.current(cfg));
        // Empty explicitly releases previous rules. A missing section leaves the agent's rules alone.
        cfg.setManagedAppPermissions(unsecureDAO.getManagedAppPermissions(cfg.getId()));
        return new Snapshot(cfg, unsecureDAO.getPlainConfigurationAppsOptimized(cfg.getId()), overrides, location);
    }

    /**
     * Return to configured kiosk: the kiosk config.apply sends, built alone (plugins don't touch it). Refused only
     * when there is none to give; any other error (the database) is thrown as it is.
     */
    public String configuredKiosk(Device device) throws ConfiguredKioskUnavailable {
        Snapshot s = device == null ? null
                : unsecureDAO.inOneSnapshot(() -> read(device.getConfigurationId(), Collections.emptyList(), null));
        if (s == null) throw new ConfiguredKioskUnavailable(NO_CONFIGURATION);
        if (!s.cfg.isKioskMode()) throw new ConfiguredKioskUnavailable(NO_CONFIGURED_KIOSK);
        return DesiredConfigBuilder.toPayloadJson(DesiredConfigBuilder.kiosk(s.cfg, s.apps));
    }

    public static final String NO_CONFIGURATION =
            "The device has no configuration, so there is no configured kiosk to return to.";
    public static final String NO_CONFIGURED_KIOSK =
            "The device's configuration doesn't use kiosk mode, so there is no configured kiosk to return to.";

    /** Why a configured kiosk or PIN can't be sent: the error the console shows, a message key or a sentence. */
    public static final class ConfiguredKioskUnavailable extends Exception {
        public ConfiguredKioskUnavailable(String error) { super(error); }
    }

    /**
     * The document as this device receives it. Optional sections are removed when the agent does not advertise their
     * capability, and the revision is rebuilt to match what it receives.
     */
    DesiredConfig currentDocument(Device device, Set<String> deviceTokens) {
        return forAgent(currentDocument(device), deviceTokens);
    }

    /** {@code doc} as an agent with {@code deviceTokens} receives it ({@link #currentDocument(Device, Set)}). */
    private static DesiredConfig forAgent(DesiredConfig doc, Set<String> deviceTokens) {
        if (doc != null && ((doc.getAppPermissions() != null && !managesAppPermissions(deviceTokens))
                || (doc.getAppAccess() != null && !managesAppAccess(deviceTokens))
                || stripTelemetryInterval(doc, deviceTokens)
                || (doc.getAppUninstallPackages() != null && !managesAppUninstall(deviceTokens)))) {
            return DesiredConfigBuilder.withoutSections(doc, !managesAppPermissions(deviceTokens),
                    !managesAppAccess(deviceTokens), !managesAppUninstall(deviceTokens), stripTelemetryInterval(doc, deviceTokens));
        }
        return doc;
    }

    private static boolean stripTelemetryInterval(DesiredConfig doc, Set<String> tokens) {
        return doc.getConnectivity() != null && doc.getConnectivity().getTelemetryIntervalMinutes() != null
                && !AgentCapabilityTokens.isAllowed(DesiredConfigBuilder.TELEMETRY_INTERVAL_CAPABILITY, tokens);
    }

    private static boolean managesAppUninstall(Set<String> tokens) {
        return AgentCapabilityTokens.isAllowed(DesiredConfigBuilder.APP_UNINSTALL_CAPABILITY, tokens);
    }

    public static boolean appUninstallUnsupported(DesiredConfig doc, Set<String> tokens, String appliedRevision) {
        return doc != null && appliedRevision != null && doc.getAppUninstallPackages() != null
                && !doc.getAppUninstallPackages().isEmpty() && !managesAppUninstall(tokens)
                && appliedRevision.equals(revisionForAgent(doc, tokens));
    }

    /** An agent without package suspension cannot apply this section. */
    public static boolean appAccessUnsupported(DesiredConfig doc, Set<String> deviceTokens,
                                               String appliedRevision) {
        if (doc == null || appliedRevision == null || !hasAppAccessItCantApply(doc, deviceTokens)) return false;
        return appliedRevision.equals(revisionForAgent(doc, deviceTokens));
    }

    private static boolean hasAppAccessItCantApply(DesiredConfig doc, Set<String> deviceTokens) {
        return doc.getAppAccess() != null && doc.getAppAccess().isEnabled() && !managesAppAccess(deviceTokens);
    }

    private static boolean managesAppAccess(Set<String> deviceTokens) {
        return AgentCapabilityTokens.isAllowed(DesiredConfigBuilder.APP_ACCESS_CAPABILITY, deviceTokens);
    }

    /**
     * Whether the device applied all of {@code doc} but its app permission rules, which its agent can't apply: the
     * document has rules, the agent lacks {@code app.runtimePermissions}, and {@code appliedRevision} is the revision
     * of the document it gets without them. Such a device stays out of sync ({@link #statusRevision}), and nothing the
     * server sends changes that: only an agent that can apply the rules does.
     *
     * @param doc the configuration's document ({@link #statusDocument}), left as it was; null gives false
     */
    public static boolean appPermissionsUnsupported(DesiredConfig doc, Set<String> deviceTokens,
                                                    String appliedRevision) {
        if (doc == null || appliedRevision == null || !hasRulesItCantApply(doc, deviceTokens)) return false;
        return appliedRevision.equals(revisionForAgent(doc, deviceTokens));
    }

    private static boolean hasRulesItCantApply(DesiredConfig doc, Set<String> deviceTokens) {
        return doc.getAppPermissions() != null && !doc.getAppPermissions().isEmpty()
                && !managesAppPermissions(deviceTokens);
    }

    private static boolean managesAppPermissions(Set<String> deviceTokens) {
        return AgentCapabilityTokens.isAllowed(DesiredConfigBuilder.APP_PERMISSIONS_CAPABILITY, deviceTokens);
    }

    /**
     * The revision the console compares with the one the device applied, for its sync status. An agent that can apply
     * app permission rules must have applied the whole document. One that can't is in sync with the document it gets
     * when the configuration has no rules (nothing is missing), and never when it has some: its device doesn't enforce
     * them, so it must not show as in sync.
     *
     * @param doc the configuration's document ({@link #statusDocument}), left as it was; null gives null
     */
    public static String statusRevision(DesiredConfig doc, Set<String> deviceTokens) {
        if (doc == null) return null;
        List<DesiredAppPermissions> rules = doc.getAppPermissions();
        boolean stripPermissions = rules != null && rules.isEmpty() && !managesAppPermissions(deviceTokens);
        // A disabled section is still stripped for agents without this capability, so the status revision must
        // describe the same document they were actually sent. Only an enabled section is an unsupported policy.
        boolean stripAccess = doc.getAppAccess() != null && !managesAppAccess(deviceTokens);
        boolean stripUninstall = doc.getAppUninstallPackages() != null && doc.getAppUninstallPackages().isEmpty()
                && !managesAppUninstall(deviceTokens);
        boolean stripInterval = stripTelemetryInterval(doc, deviceTokens);
        if (!stripPermissions && !stripAccess && !stripUninstall && !stripInterval) return doc.getRevision();
        return DesiredConfigBuilder.withoutSections(doc, stripPermissions, stripAccess, stripUninstall, stripInterval).getRevision();
    }

    /** Revision of the document after removing only sections this agent cannot apply. */
    private static String revisionForAgent(DesiredConfig doc, Set<String> deviceTokens) {
        return forAgent(doc, deviceTokens).getRevision();
    }

    /** Check even an in-sync device: an offline A → B → A can leave B pending after the admin undoes the edit. */
    public AgentCommand claimConfig(AgentCommand pending, DesiredConfig full, Set<String> tokens, String appliedRevision,
                                    boolean agentChanged, long now) {
        if (!AgentCapabilityTokens.isAllowed(DesiredConfigBuilder.CAPABILITY, tokens)) return null;
        DesiredConfig current = forAgent(full, tokens);
        if (current.getRevision().equals(appliedRevision) && !agentChanged) {
            commandDAO.supersedeConfig(pending, now);
            return null;
        }
        return commandDAO.claimCheckedForDelivery(pending, now, DesiredConfigBuilder.toPayloadJson(current));
    }

    /**
     * The configuration's full document, for the console's sync status; null when the device has no configuration, or
     * when a server plugin's contributor fails on it (logged as reconcile does), so one broken plugin doesn't take down
     * the status of every configuration.
     */
    public DesiredConfig statusDocument(Device device) {
        try {
            return currentDocument(device);
        } catch (IllegalStateException e) {
            logBuildFailed(device.getConfigurationId(), e);
            return null;
        }
    }

    /** Why the device's configuration can't be built: WARN at most once a minute per configuration, DEBUG otherwise. */
    private void logBuildFailed(Integer cfgId, IllegalStateException e) {
        if (shouldWarn(cfgId == null ? Integer.valueOf(-1) : cfgId, System.currentTimeMillis())) {
            logger.warn("no current revision for configuration {}", cfgId, e);
        } else {
            logger.debug("no current revision for configuration {}", cfgId, e);
        }
    }

    /** The full document's revision ({@link #statusDocument}): what an agent that applies every section reports. */
    public String currentRevision(Device device) {
        DesiredConfig doc = statusDocument(device);
        return doc == null ? null : doc.getRevision();
    }

    /** {@link #statusRevision} of the device's configuration ({@link #statusDocument}). */
    public String currentRevision(Device device, Set<String> deviceTokens) {
        return statusRevision(statusDocument(device), deviceTokens);
    }

    /**
     * @param agentVersion       the version the device reports in this check-in (null when unknown)
     * @param configAgentVersion the version that last completed config.apply (null = no baseline yet)
     * @param defersPermissions  whether this agent can save rules for absent apps (protocol 1.21)
     * @param receivedAt         when this check-in reached the server, before its results were recorded: a
     *                           config.apply delivered earlier and still open is not running on the device
     * @return true when a config.apply was enqueued
     * @throws com.hmdm.persistence.DeviceGoneException the device was deleted meanwhile; nothing else is thrown
     */
    public boolean reconcile(Device device, Set<String> deviceTokens, String appliedRevision,
                             String agentVersion, String configAgentVersion, boolean defersPermissions,
                             long now, long receivedAt) {
        try {
            // Cost short-circuit only: an old agent without the capability pays nothing (no config/app
            // query at all). ConfigReconcileDecision.decide still re-checks this same gate below.
            if (!AgentCapabilityTokens.isAllowed(DesiredConfigBuilder.CAPABILITY, deviceTokens)) return false;
            DesiredConfig doc = currentDocument(device, deviceTokens);
            if (doc == null) return false;
            String number = device.getNumber();
            if (configAgentVersion == null && agentVersion != null) {
                // First sighting: record a baseline only, so a server upgrade does not re-send to the whole fleet.
                commandDAO.updateConfigAgentVersion(number, agentVersion);
            }
            boolean agentChanged = ConfigReconcileDecision.agentChanged(agentVersion, configAgentVersion);
            // Steady state: skip the command-queue lookups (decide() would return NONE anyway).
            if (doc.getRevision().equals(appliedRevision) && !agentChanged) return false;
            // Checked only on drift (or an agent change): an in-sync device has nothing waiting on it.
            if (commandDAO.abandonDelivered(number, DesiredConfigBuilder.COMMAND_TYPE, receivedAt, now,
                    ConfigReconcileDecision.ABANDONED_DETAIL) > 0) {
                logger.info("config.apply for {} ended: the agent checked in again without its result", number);
            }
            refreshQueued(number, doc);
            boolean open = commandDAO.hasOpenOfType(number, DesiredConfigBuilder.COMMAND_TYPE);
            List<AgentCommand> recent = open ? Collections.<AgentCommand>emptyList()
                    : commandDAO.listLatestOfType(number, DesiredConfigBuilder.COMMAND_TYPE, 2);
            AgentCommand latest = recent.isEmpty() ? null : recent.get(0);
            AgentCommand previous = recent.size() < 2 ? null : recent.get(1);
            PermissionReports.Retry retry = PermissionReports.retry(commandDAO, latest, doc.getRevision(),
                    appliedRevision, agentVersion, now);
            if (retry == PermissionReports.Retry.RECOVERED) {
                commandDAO.updateConfigAgentVersion(number, agentVersion);
                return false;
            }
            // A protocol upgrade can keep the same version name. Let it retry with the usual backoff.
            if (retry == PermissionReports.Retry.WAIT_FOR_INSTALL && !defersPermissions) return false;
            // A confirmed install or a different agent releases the legacy pause without the normal hour's delay.
            if (retry != PermissionReports.Retry.RETRY_NOW &&
                    ConfigReconcileDecision.decide(deviceTokens, doc.getRevision(), appliedRevision, open, latest, previous,
                    now, agentChanged) != ConfigReconcileDecision.Action.ENQUEUE) {
                return false;
            }
            if (!enqueue(number, doc, agentVersion, now)) return false;
            logger.info("config.apply queued for {} (revision {} -> {}, agent {})", number, appliedRevision,
                    doc.getRevision(), agentChanged ? configAgentVersion + " -> " + agentVersion : agentVersion);
            return true;
        } catch (DeviceGoneException e) {
            throw e; // the device was deleted meanwhile: its caller answers as for an unknown device
        } catch (Exception e) {
            // A broken configuration fails on EVERY check-in of every device on it: WARN at most once
            // per minute per configuration id, DEBUG otherwise.
            Integer cfgId = device == null ? null : device.getConfigurationId();
            String number = device == null ? "?" : device.getNumber();
            if (shouldWarn(cfgId == null ? Integer.valueOf(-1) : cfgId, System.currentTimeMillis())) {
                logger.warn("config reconcile skipped for {} (configuration {})", number, cfgId, e);
            } else {
                logger.debug("config reconcile skipped for {} (configuration {})", number, cfgId, e);
            }
            return false;
        }
    }

    /** What {@link #retryNow} did. */
    public enum Retry {
        /** A config.apply is queued: the device gets it at its next check-in (the caller wakes it). */
        QUEUED,
        /** One is already on its way to the device; nothing new was queued. */
        ALREADY_QUEUED,
        /** The device already applied the current configuration. */
        IN_SYNC,
        /**
         * The device applied all of the configuration but its app permission rules, which its agent can't apply
         * ({@link #appPermissionsUnsupported}): sending it again changes nothing.
         */
        APP_PERMISSIONS_UNSUPPORTED,
        /** The device applied all but its application-use allowlist, which its agent cannot enforce. */
        APP_ACCESS_UNSUPPORTED,
        APP_UNINSTALL_UNSUPPORTED,
        /** The device's agent can't apply configurations. */
        UNSUPPORTED,
        /** The device has no configuration. */
        NO_CONFIGURATION,
        /** The configuration can't be built (a server plugin fails on it, say): logged, nothing queued. */
        BUILD_FAILED
    }

    /**
     * The console's Retry apply: queue the configuration now, without the hour's backoff that follows a failed attempt
     * ({@link ConfigReconcileDecision#decideRetry}), so the device gets it as soon as it is woken. Uses what the device
     * last reported (its capabilities and applied revision). A config.apply already delivered is left alone: the device
     * may be applying it now. One still queued is brought up to the current configuration.
     */
    public Retry retryNow(Device device, long now) {
        String number = device.getNumber();
        Set<String> tokens = AgentCapabilityTokens.flatten(commandDAO.getDeviceCapabilities(number));
        if (!AgentCapabilityTokens.isAllowed(DesiredConfigBuilder.CAPABILITY, tokens)) return Retry.UNSUPPORTED;
        DesiredConfig full;
        try {
            full = currentDocument(device);
        } catch (IllegalStateException e) {
            logBuildFailed(device.getConfigurationId(), e);
            return Retry.BUILD_FAILED;
        }
        if (full == null) return Retry.NO_CONFIGURATION;
        com.hmdm.persistence.domain.DeviceState state = commandDAO.getState(number);
        String applied = state == null ? null : state.getAppliedConfigRevision();
        boolean rulesUnsupported = appPermissionsUnsupported(full, tokens, applied);
        boolean appAccessNotSupported = appAccessUnsupported(full, tokens, applied);
        boolean appUninstallNotSupported = appUninstallUnsupported(full, tokens, applied);
        DesiredConfig doc = forAgent(full, tokens);
        String agentVersion = state == null ? null : state.getAgentVersion();
        boolean agentChanged = state != null
                && ConfigReconcileDecision.agentChanged(agentVersion, state.getConfigAgentVersion());
        refreshQueued(number, doc);
        boolean open = commandDAO.hasOpenOfType(number, DesiredConfigBuilder.COMMAND_TYPE);
        if (ConfigReconcileDecision.decideRetry(tokens, doc.getRevision(), applied, open, agentChanged)
                != ConfigReconcileDecision.Action.ENQUEUE) {
            return open ? Retry.ALREADY_QUEUED : rulesUnsupported ? Retry.APP_PERMISSIONS_UNSUPPORTED
                    : appAccessNotSupported ? Retry.APP_ACCESS_UNSUPPORTED
                    : appUninstallNotSupported ? Retry.APP_UNINSTALL_UNSUPPORTED : Retry.IN_SYNC;
        }
        if (!enqueue(number, doc, agentVersion, now)) return Retry.ALREADY_QUEUED;
        logger.info("config.apply queued for {} by Retry apply (revision {} -> {})", number, applied, doc.getRevision());
        return Retry.QUEUED;
    }

    /**
     * A config.apply still queued for another revision gets {@code doc} instead: the device is sent the configuration
     * as it is when the command is delivered, not as it was when it was queued.
     */
    private void refreshQueued(String number, DesiredConfig doc) {
        String payload = DesiredConfigBuilder.toPayloadJson(doc);
        if (commandDAO.refreshPending(number, DesiredConfigBuilder.COMMAND_TYPE, payload)) {
            logger.info("queued config.apply for {} brought up to revision {}", number, doc.getRevision());
        }
    }

    /** Queue {@code doc} for the device; false when a concurrent check-in or retry queued one first. */
    private boolean enqueue(String number, DesiredConfig doc, String agentVersion, long now) {
        AgentCommand cmd = new AgentCommand();
        cmd.setDeviceNumber(number);
        cmd.setType(DesiredConfigBuilder.COMMAND_TYPE);
        cmd.setPayload(DesiredConfigBuilder.toPayloadJson(doc));
        cmd.setRequiresCapability(DesiredConfigBuilder.CAPABILITY);
        cmd.setAgentVersion(agentVersion);
        cmd.setStatus("pending");
        cmd.setCreatedAt(now);
        try {
            commandDAO.insert(cmd);
            return true;
        } catch (RuntimeException e) {
            if (!isUniqueViolation(e)) throw e;
            logger.debug("config.apply for {} already queued by a concurrent check-in", number);
            return false;
        }
    }

    /** The insert hit the one-open-config.apply-per-device index (PostgreSQL unique_violation). */
    static boolean isUniqueViolation(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException && "23505".equals(((SQLException) t).getSQLState())) return true;
        }
        return false;
    }

    static final long WARN_INTERVAL_MS = 60_000L;
    private final ConcurrentHashMap<Integer, Long> lastWarnAt = new ConcurrentHashMap<Integer, Long>();

    /** True when no WARN was logged for this configuration in the last {@link #WARN_INTERVAL_MS}. */
    boolean shouldWarn(Integer configurationId, long now) {
        Long prev = lastWarnAt.get(configurationId);
        if (prev != null && now - prev < WARN_INTERVAL_MS) return false;
        if (prev == null) return lastWarnAt.putIfAbsent(configurationId, now) == null;
        return lastWarnAt.replace(configurationId, prev, now);
    }
}
