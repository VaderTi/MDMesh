package com.hmdm.rest.resource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmdm.rest.json.agent.CommandHistoryView;
import com.hmdm.rest.resource.support.AndroidUsers;
import com.hmdm.rest.resource.support.UserAppOperations;
import com.hmdm.persistence.domain.DeviceAppOverride;
import com.google.inject.Guice;
import com.hmdm.extension.ConfigurationExtensionValidator;
import com.hmdm.extension.DesiredConfigContributor;
import com.hmdm.notification.AgentWakeHub;
import com.hmdm.persistence.AgentCommandDAO;
import com.hmdm.persistence.AgentEnrollmentTokenDAO;
import com.hmdm.persistence.DeviceDAO;
import com.hmdm.persistence.domain.AgentEnrollmentToken;
import com.hmdm.persistence.RolloutDAO;
import com.hmdm.persistence.UnsecureDAO;
import com.hmdm.persistence.domain.AgentCommand;
import com.hmdm.persistence.domain.Application;
import com.hmdm.persistence.domain.AgentRollout;
import com.hmdm.persistence.domain.Configuration;
import com.hmdm.persistence.domain.Device;
import com.hmdm.persistence.domain.DeviceAppPermission;
import com.hmdm.persistence.domain.DeviceSearchRequest;
import com.hmdm.persistence.domain.DeviceSearchRequest.SyncFilter;
import com.hmdm.persistence.domain.DeviceSyncRow;
import com.hmdm.persistence.domain.DeviceState;
import com.hmdm.persistence.domain.RolloutDeviceRow;
import com.hmdm.persistence.domain.User;
import com.hmdm.persistence.mapper.CommonMapper;
import com.hmdm.persistence.mapper.DeviceMapper;
import com.hmdm.rest.json.AgentBulkCommandRequest;
import com.hmdm.rest.json.Response;
import com.hmdm.rest.json.agent.ConfigSyncSummary;
import com.hmdm.rest.resource.support.ConfigAppInstaller;
import com.hmdm.rest.resource.support.ConfigReconciler;
import com.hmdm.rest.resource.support.InstallHashes;
import com.hmdm.rest.resource.support.RolloutRequeuer;
import com.hmdm.security.Actor;
import com.hmdm.security.SecurityContext;
import com.hmdm.testsupport.Fakes;
import com.hmdm.testsupport.Fakes.FakeMapper;
import com.hmdm.util.DesiredConfigBuilder;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * A user limited to some device groups can neither command nor read the agent data of a device outside them.
 */
public class AgentDeviceAccessTest {

    private static final int CUSTOMER = 1;
    private static final String VISIBLE = "IN-MY-GROUP";
    private static final String HIDDEN = "NOT-MY-GROUP";
    private static final int VISIBLE_ID = 1, HIDDEN_ID = 2;

    private final Map<String, Device> devices = new HashMap<>();
    private final List<String> sideEffects = new ArrayList<>();
    private final Map<String, com.hmdm.persistence.domain.DeviceLocationPolicy> locationOverrides = new HashMap<>();
    private final List<String> locationSaves = new ArrayList<>();
    private boolean allDevices;
    private boolean active;
    private boolean activeCanary;
    private String rolloutDeviceVersion = "1";
    private String rolloutDeviceCaps = "{\"appManagement\":[\"silentInstall\"]}";
    /** Non-null: another request moved the rollout to this stage right after the resource first read it. */
    private String racedStage;
    private int activeReads;
    private boolean socketOpen;
    private FakeMapper<DeviceMapper> deviceMapper;
    private AgentAdminResource resource;
    private DeviceState androidState;
    private String ownerApps;
    private String workApps;
    private String workPermissions;
    private boolean appBusy;
    private RolloutResource rollouts;
    private Map<Class<?>, Object> deps;
    private int configurationReads;
    /** The configurations' kiosk mode, and the configuration a plugin's contributor fails on (null: none). */
    private boolean kioskMode = true;
    private Integer brokenConfiguration;
    private String insertFailsFor;
    private boolean installQueuedMeanwhile;
    private final Set<String> wiped = new HashSet<>();
    private String appliedRevision;
    private final Map<String, String> appliedByDevice = new HashMap<>();
    private final List<DeviceAppPermission> overrides = new ArrayList<>();
    private final List<List<Integer>> overrideReads = new ArrayList<>();
    private final List<Application> apps = new ArrayList<>();
    private final List<DeviceAppOverride> appRules = new ArrayList<>();
    private final List<String> appAudits = new ArrayList<>();
    /** What Sync apps' installer answers, or throws when set. */
    private ConfigAppInstaller.Queued installerResult = new ConfigAppInstaller.Queued(1, 0);
    private RuntimeException installerFails;
    /** The configuration's app permission rules, the capabilities the device reported, and what it applied. */
    private List<com.hmdm.rest.json.agent.DesiredAppPermissions> statusRules;
    private String deviceCapabilities;
    private String stateApplied;
    /** The connection mode the device last reported; the device has no state row when {@link #noState}. */
    private String statePowerMode;
    private boolean noState;
    private final List<String> enrolledQuery = new ArrayList<>();

    private static Device device(int id, String number) {
        Device d = new Device();
        d.setId(id);
        d.setNumber(number);
        d.setCustomerId(CUSTOMER);
        d.setConfigurationId(5);
        return d;
    }

    private Configuration configuration(int id) {
        Configuration c = new Configuration();
        c.setId(id);
        c.setCustomerId(CUSTOMER);
        // Kiosk exit PINs saved before the 6-to-12-digit rule: the devices' own, and another configuration's.
        c.setPassword(id == OWN_CONFIG ? "4931" : "7777");
        c.setKioskMode(kioskMode);
        return c;
    }

    @Before
    public void setUp() throws Exception {
        devices.put(VISIBLE, device(VISIBLE_ID, VISIBLE));
        devices.put(HIDDEN, device(HIDDEN_ID, HIDDEN));
        appliedRevision = DesiredConfigBuilder.build(configuration(OWN_CONFIG), apps, Collections.emptyList()).getRevision();

        // What the group-aware SQL answers for the logged-in user.
        deviceMapper = new FakeMapper<>(DeviceMapper.class)
                .answer("isDeviceAccessibleToUser", a -> allDevices || ((Integer) a[0]) == VISIBLE_ID)
                .answer("isCustomerConfiguration", a -> ((Integer) a[0]) == OWN_CONFIG || ((Integer) a[0]) == OTHER_OWN_CONFIG)
                .answer("getDeviceNumbersAccessibleToUser",
                        a -> allDevices ? Fakes.list(VISIBLE, HIDDEN) : Fakes.list(VISIBLE));
        DeviceDAO deviceDAO = new DeviceDAO(deviceMapper.mapper, null, Guice.createInjector(), null, 3);

        UnsecureDAO unsecureDAO = new UnsecureDAO(null, null, null, new FakeMapper<>(CommonMapper.class).mapper, null,
                null, null, null, null, null, null, null, null, null, "files", 2, "launcher") {
            @Override public Device getDeviceByNumber(String number) { return devices.get(number); }
            @Override public List<DeviceAppOverride> getAppOverrides(Integer[] ids) {
                return appRules.stream().filter(r -> Arrays.asList(ids).contains(r.getDeviceId()))
                        .collect(java.util.stream.Collectors.toList());
            }
            @Override public void saveAppOverride(DeviceAppOverride row) {
                appRules.removeIf(r -> r.getDeviceId().equals(row.getDeviceId()) && r.getSerialNumber() == row.getSerialNumber()
                        && r.getPackageName().equals(row.getPackageName()));
                if (!"inherit".equals(row.getMode())) appRules.add(row);
            }
            @Override public void auditAppOverride(String number, String detail) { appAudits.add(detail); }
            @Override public <T> T withLockedPolicy(String number, java.util.function.Function<Device, T> action) {
                return action.apply(devices.get(number));
            }
            @Override public Device getDeviceById(Integer id) {
                return devices.values().stream().filter(d -> d.getId().equals(id)).findFirst().orElse(null);
            }
            @Override public Configuration getConfigurationById(Integer id) {
                configurationReads++;
                if (id == null || (id != OWN_CONFIG && id != OTHER_OWN_CONFIG)) return null;
                return configuration(id);
            }
            @Override public List<com.hmdm.persistence.domain.ManagedAppPermission> getManagedAppPermissions(Integer id) {
                return Collections.emptyList();
            }
            @Override public List<Application> getPlainConfigurationAppsOptimized(Integer id) { return new ArrayList<>(apps); }
            @Override public List<com.hmdm.persistence.domain.DeviceLocationPolicy> getDeviceLocationPolicies(Integer[] ids) {
                return Collections.emptyList();
            }
            @Override public List<DeviceAppPermission> getDeviceAppPermissionsForDevices(Integer[] ids) {
                List<Integer> requested = Arrays.asList(ids);
                overrideReads.add(requested);
                List<DeviceAppPermission> out = new ArrayList<>();
                for (DeviceAppPermission rule : overrides) if (requested.contains(rule.getDeviceId())) out.add(rule);
                return out;
            }
        };
        AgentCommandDAO commandDAO = new AgentCommandDAO(null, null, null, null) {
            @Override public void insert(AgentCommand c) {
                if (c.getDeviceNumber().equals(insertFailsFor)) throw new org.apache.ibatis.exceptions.PersistenceException("connection lost");
                c.recordActor(Actor.current());             // as the real insert does
                inserted.add(c);
                sideEffects.add("insert " + c.getDeviceNumber());
            }
            @Override public boolean insertNewestInstall(AgentCommand c) {
                if (installQueuedMeanwhile) return false;
                insert(c);
                return true;
            }
            @Override public DeviceState getState(String n) {
                if (androidState != null) return androidState;
                if (noState) return null;
                DeviceState state = new DeviceState();
                state.setAppliedConfigRevision(stateApplied);
                state.setPowerMode(statePowerMode);
                return state;
            }
            @Override public String userAppCounts(int deviceId) {
                return "{\"0\":{\"appCount\":0,\"appsCollectedAt\":234}}";
            }
            @Override public String userApps(int deviceId, int serial) {
                if (serial == 12) return workApps;
                if (ownerApps != null && serial == 0) return ownerApps;
                return serial == 0 ? "{\"serialNumber\":0,\"collectedAt\":234,\"apps\":[]}" : null;
            }
            @Override public boolean insertAppChange(AgentCommand cmd) {
                if (!appBusy) insert(cmd);
                return !appBusy;
            }
            @Override public String userPermissions(int id, int serial, String pkg) {
                return serial == 12 && "org.example.notes".equals(pkg) ? workPermissions : null;
            }
            @Override public boolean renameAndroidUser(String number, int serial, String alias, long since) {
                sideEffects.add("rename " + number + "/" + serial + " " + alias);
                return true;
            }
            @Override public List listEvents(String n, long s, int l) { return new ArrayList<>(); }
            @Override public List<AgentCommand> listHistory(String n, long s, int l) { return history; }
            @Override public List listLocations(String n, long s, int l) { return new ArrayList<>(); }
            @Override public String getDeviceCapabilities(String n) { return deviceCapabilities; }
            @Override public AgentCommand findLatestOfType(String n, String t) { return null; }
            @Override public List<Device> listEnrolledSince(int customerId, int userId, boolean superAdmin, long since,
                                                            int limit) {
                enrolledQuery.add(customerId + ":" + userId + ":" + since + ":" + limit);
                List<Device> rows = new ArrayList<>();
                for (Device d : devices.values()) {
                    if (!allDevices && d.getId() != VISIBLE_ID) continue; // what the query's access filter does
                    Device copy = device(d.getId(), d.getNumber());
                    copy.setEnrollTime(since + 1);
                    copy.setLastUpdate(since + 1);
                    rows.add(copy);
                }
                return rows;
            }
            @Override public List<DeviceSyncRow> listDevicesForSync(int customerId) {
                List<DeviceSyncRow> rows = new ArrayList<>();
                for (String n : Arrays.asList(VISIBLE, HIDDEN)) {
                    DeviceSyncRow r = new DeviceSyncRow();
                    r.setDeviceId(devices.get(n).getId());
                    r.setDeviceNumber(n);
                    r.setConfigurationId(5);
                    r.setCapabilitiesJson(deviceCapabilities == null ? "{\"device\":[\"configApply\"]}" : deviceCapabilities);
                    r.setAppliedConfigRevision(appliedByDevice.getOrDefault(n, appliedRevision));
                    r.setLastApplyDeferred(true);
                    r.setWiped(wiped.contains(n));
                    rows.add(r);
                }
                return rows;
            }
        };
        AgentWakeHub wakeHub = new AgentWakeHub(commandDAO) {
            @Override public void wake(String n, String kind) { sideEffects.add("wake " + n); }
            @Override public boolean isOnline(String n) { return socketOpen; }
        };
        ConfigAppInstaller installer = new ConfigAppInstaller(unsecureDAO, commandDAO, wakeHub, null) {
            @Override public Queued enqueueConfigApps(Device d) {
                sideEffects.add("syncApps " + d.getNumber());
                if (installerFails != null) throw installerFails;
                return installerResult;
            }
        };
        DesiredConfigContributor plugin = new DesiredConfigContributor() {
            @Override public String pluginId() { return "fixture-broken"; }
            @Override public Map<String, Boolean> policies(Configuration c, List<Application> apps) {
                if (c.getId().equals(brokenConfiguration)) throw new RuntimeException("plugin bug");
                return null;
            }
        };
        ConfigReconciler reconciler = new ConfigReconciler(unsecureDAO, commandDAO, Fakes.extensionPoints(
                Collections.<ConfigurationExtensionValidator>emptySet(), Collections.singleton(plugin))) {
            @Override public com.hmdm.rest.json.agent.DesiredConfig statusDocument(Device d) {
                com.hmdm.rest.json.agent.DesiredConfig doc = new com.hmdm.rest.json.agent.DesiredConfig();
                doc.setConfigurationId(d.getConfigurationId());
                doc.setRevision("rev");
                doc.setAppPermissions(statusRules);
                return doc;
            }
        };

        RolloutDAO rolloutDAO = new RolloutDAO(null) {
            @Override public AgentRollout findActiveByCustomer(int c) {
                if (!active) return null;
                AgentRollout r = findById(77);
                String stage = activeCanary ? "canary" : "fleet";
                if (racedStage != null && activeReads++ > 0) stage = racedStage;
                if (!"canary".equals(stage) && !"fleet".equals(stage)) return null;
                r.setStage(stage);
                return r;
            }
            @Override public void insertRollout(AgentRollout r) { r.setId(77); sideEffects.add("rollout created"); }
            @Override public void insertCanary(int id, String n) { sideEffects.add("canary " + n); }
            @Override public AgentRollout findById(int id) {
                AgentRollout r = new AgentRollout();
                r.setId(id);
                r.setCustomerId(CUSTOMER);
                r.setStage("canary");
                r.setTargetVersion("2");
                r.setPackageName("com.example.agent");
                return r;
            }
            @Override public boolean moveStage(int id, String from, String to) {
                if (racedStage != null && !racedStage.equals(from)) return false;
                sideEffects.add("stage " + to);
                return true;
            }
            @Override public boolean cancelActive(int id) {
                if ("done".equals(racedStage) || "cancelled".equals(racedStage)) return false;
                sideEffects.add("stage cancelled");
                return true;
            }
            @Override public List<String> listCanaryNumbers(int id) {
                return activeCanary ? Arrays.asList(VISIBLE, HIDDEN) : new ArrayList<String>();
            }
            @Override public List<RolloutDeviceRow> listCustomerDevices(int c) {
                List<RolloutDeviceRow> rows = new ArrayList<>();
                for (String n : Arrays.asList(VISIBLE, HIDDEN)) {
                    RolloutDeviceRow r = new RolloutDeviceRow();
                    r.setDeviceNumber(n);
                    r.setAgentVersion(rolloutDeviceVersion);
                    r.setCapabilitiesJson(rolloutDeviceCaps);
                    rows.add(r);
                }
                return rows;
            }
            @Override public Set<String> listPendingInstallNumbers(int c, String p) { return new HashSet<>(); }
        };
        RolloutRequeuer requeuer = new RolloutRequeuer(rolloutDAO) {
            @Override public boolean enqueue(AgentRollout r, String n, long now) { sideEffects.add("rollout " + n); return true; }
            @Override public void completeInstalls(AgentRollout r, String n, String reported, long now) {
                sideEffects.add("installs done " + n + " " + reported);
            }
        };

        deps = new HashMap<>();
        deps.put(DeviceDAO.class, deviceDAO);
        deps.put(AgentEnrollmentTokenDAO.class, new AgentEnrollmentTokenDAO(null) {
            @Override public void insert(AgentEnrollmentToken t) { sideEffects.add("token " + t.getConfigurationId()); }
            // So a code that names no configuration can be made
            @Override public boolean insertForNewDevices(AgentEnrollmentToken t) { insert(t); return true; }
        });
        deps.put(UnsecureDAO.class, unsecureDAO);
        deps.put(AgentCommandDAO.class, commandDAO);
        deps.put(AgentWakeHub.class, wakeHub);
        deps.put(ConfigAppInstaller.class, installer);
        deps.put(ConfigReconciler.class, reconciler);
        deps.put(RolloutDAO.class, rolloutDAO);
        deps.put(RolloutRequeuer.class, requeuer);
        deps.put(InstallHashes.class, new InstallHashes(null, unsecureDAO));
        deps.put(String.class, "https://mdm.example.com");
        resource = construct(AgentAdminResource.class, deps);
        java.lang.reflect.Field lp = AgentAdminResource.class.getDeclaredField("locationPolicyDAO");
        lp.setAccessible(true);
        lp.set(resource, new com.hmdm.persistence.DeviceLocationPolicyDAO(null) {
            @Override public com.hmdm.persistence.domain.DeviceLocationPolicy get(String number) { return locationOverrides.get(number); }
            @Override public void save(String number, String services, String reporting, Integer intervalMinutes,
                                       Integer telemetryIntervalMinutes, String actor) {
                locationSaves.add(number + ":" + services + ":" + reporting + ":" + actor);
                com.hmdm.persistence.domain.DeviceLocationPolicy p = new com.hmdm.persistence.domain.DeviceLocationPolicy();
                p.setServices(services); p.setReporting(reporting); p.setIntervalMinutes(intervalMinutes);
                p.setTelemetryIntervalMinutes(telemetryIntervalMinutes); locationOverrides.put(number, p);
            }
        });
        rollouts = construct(RolloutResource.class, deps);

        login(false);
    }

    /** Builds the resource through its injection constructor, whatever collaborators it declares. */
    private static <T> T construct(Class<T> type, Map<Class<?>, Object> deps) throws Exception {
        Constructor<?> best = null;
        for (Constructor<?> c : type.getConstructors()) {
            if (best == null || c.getParameterCount() > best.getParameterCount()) best = c;
        }
        Object[] args = new Object[best.getParameterCount()];
        Class<?>[] types = best.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            args[i] = deps.get(types[i]);
        }
        return type.cast(best.newInstance(args));
    }

    private static final int OWN_CONFIG = 5, OTHER_OWN_CONFIG = 6;

    private void login(User u) {
        SecurityContext.release();
        SecurityContext.init(u);
    }

    private void login(boolean allDevicesAvailable) {
        allDevices = allDevicesAvailable;
        User u = Fakes.user(9, CUSTOMER, "edit_devices", "devices");
        u.setAllDevicesAvailable(allDevicesAvailable);
        SecurityContext.release();
        SecurityContext.init(u);
    }

    private Response mint(Integer configurationId) {
        AgentEnrollmentToken body = new AgentEnrollmentToken();
        body.setConfigurationId(configurationId);
        return resource.mintToken(body);
    }

    @Test
    public void aTokenCannotBindAConfigurationOutsideTheUsersList() {
        login(Fakes.limitedToConfigurations(Fakes.user(9, CUSTOMER, "edit_devices", "devices"), OWN_CONFIG));
        assertNotEquals(Response.ResponseStatus.OK, mint(OTHER_OWN_CONFIG).getStatus());
        assertEquals(Collections.emptyList(), sideEffects);

        assertEquals(Response.ResponseStatus.OK, mint(OWN_CONFIG).getStatus());
        assertEquals(Response.ResponseStatus.OK, mint(null).getStatus());
    }

    @Test
    public void theMintResponseSaysNothingOfWhoMintedIt() {
        Response r = mint(null);
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        AgentEnrollmentToken minted = (AgentEnrollmentToken) r.getData();
        minted.recordActor(Actor.current());     // as AgentEnrollmentTokenDAO.insert does
        JsonNode json = new ObjectMapper().valueToTree(minted);
        for (String key : Arrays.asList("origin", "createdBy", "createdByLogin", "createdAs")) {
            assertFalse(key, json.has(key));
        }
        assertTrue(json.has("token"));
    }

    @Test
    public void onlySettingsHoldersSeeWhoSentACommandByLogin() {
        AgentCommand fromSupport = new AgentCommand();
        fromSupport.setType("device.lock");
        fromSupport.recordActor(new Actor(Actor.SUPPORT, 1, "root", "alice"));
        history.add(fromSupport);
        AgentCommand cmd = new AgentCommand();
        cmd.setType("device.lock");

        assertEquals("user,-,-", who(resource.queueCommand(VISIBLE, cmd).getData()));
        assertEquals("support reads as a user", "user,-,-", who(firstHistoryRow()));

        login(Fakes.user(9, CUSTOMER, "edit_devices", "devices", "settings"));
        assertEquals("user,user9,-", who(resource.queueCommand(VISIBLE, cmd).getData()));
        assertEquals("support,-,alice", who(firstHistoryRow()));
    }

    private Object firstHistoryRow() {
        return ((List<?>) resource.listCommands(VISIBLE, null).getData()).get(0);
    }

    /** origin, createdByLogin and createdAs as the console receives them, "-" for absent. */
    private static String who(Object view) {
        JsonNode json = new ObjectMapper().valueToTree(view);
        StringBuilder out = new StringBuilder();
        for (String key : Arrays.asList("origin", "createdByLogin", "createdAs")) {
            out.append(out.length() == 0 ? "" : ",").append(json.has(key) ? json.get(key).asText() : "-");
        }
        return out.toString();
    }

    @Test
    public void aUserWithAllConfigurationsMayBindAnyOfTheCustomers() {
        assertEquals(Response.ResponseStatus.OK, mint(OTHER_OWN_CONFIG).getStatus());
        assertNotEquals(Response.ResponseStatus.OK, mint(99).getStatus());
    }

    @After
    public void tearDown() {
        SecurityContext.release();
    }

    @Test public void remoteSupportRejectsOutOfScopeReadOnlyAndWipedDevices() {
        String forbidden = "error.agent.support.forbidden";
        assertEquals(forbidden, resource.support(HIDDEN_ID, null, null).getMessage());
        assertEquals(forbidden, resource.support(9999, null, null).getMessage());
        devices.get(VISIBLE).setWipedAt(1L);
        assertEquals("error.agent.command.wiped", resource.support(VISIBLE_ID, null, null).getMessage());
        login(Fakes.user(9, CUSTOMER, "devices"));
        assertEquals(forbidden, resource.support(VISIBLE_ID, null, null).getMessage());
        login(Fakes.user(9, CUSTOMER + 1, "edit_devices"));
        assertEquals(forbidden, resource.support(VISIBLE_ID, null, null).getMessage());
    }

    private Map<String, Supplier<Response>> perDeviceRoutes(String number) {
        deviceCapabilities = "{\"device\":[\"androidUsers\"]}";
        androidState = new DeviceState();
        androidState.setAndroidUsers("{\"users\":[{\"serialNumber\":0,\"type\":\"owner\"}]}");
        androidState.setAndroidUsersAt(System.currentTimeMillis());
        androidState.setAndroidUsersComplete(true);
        Map<String, Supplier<Response>> routes = new HashMap<>();
        AgentCommand cmd = new AgentCommand();
        cmd.setType("device.lock");
        routes.put("syncApps", () -> resource.syncConfigApps(number));
        routes.put("queueCommand", () -> resource.queueCommand(number, cmd));
        routes.put("state", () -> resource.getState(number));
        routes.put("configStatus", () -> resource.getConfigStatus(number));
        routes.put("telemetry", () -> resource.getTelemetry(number));
        routes.put("androidUsers", () -> resource.androidUsers(number));
        routes.put("androidUserApps", () -> resource.androidUserApps(number, 0));
        routes.put("androidAppPolicy", () -> resource.androidAppPolicy(number, 0));
        routes.put("androidUserChange", () -> resource.changeAndroidUser(number, "rename",
                new ObjectMapper().createObjectNode().put("serialNumber", 0).put("alias", "Owner desk")));
        routes.put("events", () -> resource.listEvents(number, null, null));
        routes.put("commands", () -> resource.listCommands(number, null));
        routes.put("locations", () -> resource.listLocations(number, null));
        routes.put("forceSync", () -> resource.forceSync(number));
        routes.put("retryConfig", () -> resource.retryConfig(number));
        return routes;
    }

    @Test
    public void locationIntervalCanInheritAndIsPreservedForOlderConsoleRequests() {
        AgentAdminResource.LocationPolicyRequest req = new AgentAdminResource.LocationPolicyRequest();
        req.services = "inherit";
        req.reporting = "inherit";
        req.setIntervalMinutes(30);
        req.setTelemetryIntervalMinutes(0);
        assertEquals("error.telemetryPolicy.intervalInvalid", resource.putLocationPolicy(VISIBLE, req).getMessage());
        req.setTelemetryIntervalMinutes(1441);
        assertEquals("error.telemetryPolicy.intervalInvalid", resource.putLocationPolicy(VISIBLE, req).getMessage());
        req.setTelemetryIntervalMinutes(1440);
        assertEquals(Response.ResponseStatus.OK, resource.putLocationPolicy(VISIBLE, req).getStatus());
        assertEquals(Integer.valueOf(30), locationOverrides.get(VISIBLE).getIntervalMinutes());

        AgentAdminResource.LocationPolicyRequest legacy = new AgentAdminResource.LocationPolicyRequest();
        legacy.services = "on";
        legacy.reporting = "inherit";
        assertEquals(Response.ResponseStatus.OK, resource.putLocationPolicy(VISIBLE, legacy).getStatus());
        assertEquals(Integer.valueOf(30), locationOverrides.get(VISIBLE).getIntervalMinutes());
        assertEquals(Integer.valueOf(1440), locationOverrides.get(VISIBLE).getTelemetryIntervalMinutes());
        legacy.setIntervalMinutes(null);
        legacy.setTelemetryIntervalMinutes(null);
        assertEquals(Response.ResponseStatus.OK, resource.putLocationPolicy(VISIBLE, legacy).getStatus());
        assertNull(locationOverrides.get(VISIBLE).getIntervalMinutes());
        assertNull(locationOverrides.get(VISIBLE).getTelemetryIntervalMinutes());
    }

    @Test
    public void locationPolicyRequiresConfirmationAndCanBeChangedOnlyForAccessibleDevices() {
        AgentAdminResource.LocationPolicyRequest req = new AgentAdminResource.LocationPolicyRequest();
        req.services = "inherit"; req.reporting = "active";
        assertNotEquals(Response.ResponseStatus.OK, resource.putLocationPolicy(HIDDEN, req).getStatus());
        assertTrue(locationSaves.isEmpty());
        assertNotEquals(Response.ResponseStatus.OK, resource.putLocationPolicy(VISIBLE, req).getStatus());
        assertTrue(locationSaves.isEmpty());
        req.confirmTracking = true;
        assertEquals(Response.ResponseStatus.OK, resource.putLocationPolicy(VISIBLE, req).getStatus());
        assertEquals(1, locationSaves.size());
        assertTrue(locationSaves.get(0).contains(":inherit:active:"));
        assertTrue(sideEffects.contains("wake " + VISIBLE));

        AgentCommand legacy = new AgentCommand();
        legacy.setType("device.locationMode");
        assertNotEquals(Response.ResponseStatus.OK, resource.queueCommand(VISIBLE, legacy).getStatus());
        assertEquals("legacy location command did not enqueue", 0, inserted.size());
    }

    @Test
    public void forceSyncSaysWhetherTheWakeCanReachTheDevice() {
        for (boolean open : new boolean[]{true, false}) {
            socketOpen = open;
            Response r = resource.forceSync(VISIBLE);
            assertEquals(Response.ResponseStatus.OK, r.getStatus());
            assertEquals(Collections.singletonMap("connected", open), r.getData());
        }
        assertEquals("the wake goes out either way", Arrays.asList("wake " + VISIBLE, "wake " + VISIBLE), sideEffects);
    }

    @Test
    public void forceSyncAndRetryConfigSayTheConnectionModeTheDeviceLastReported() {
        // Battery-saver holds the socket only while the screen is on or it charges: the console says so (#373).
        socketOpen = false;
        statePowerMode = "adaptive";
        Map<String, Object> expected = new java.util.LinkedHashMap<>();
        expected.put("connected", false);
        expected.put("powerMode", "adaptive");
        assertEquals(expected, resource.forceSync(VISIBLE).getData());

        Map<String, Object> retried = new java.util.LinkedHashMap<>();
        retried.put("result", "unsupported");
        retried.putAll(expected);
        assertEquals(retried, resource.retryConfig(VISIBLE).getData());

        // No state row yet (a device that never reported): no mode, as before.
        noState = true;
        assertEquals(Collections.singletonMap("connected", false), resource.forceSync(VISIBLE).getData());
    }

    @Test
    public void savedUserAppsAreReadableWithoutEditPermissionAndDistinctFromMissingReports() {
        login(Fakes.user(9, CUSTOMER, "devices"));
        perDeviceRoutes(VISIBLE);
        androidState.setAndroidUsersComplete(false);
        androidState.setAndroidUsersAt(1L);
        androidState.setAndroidUsers("{\"users\":[{\"serialNumber\":0},{\"serialNumber\":12}]}");
        JsonNode view = (JsonNode) resource.androidUsers(VISIBLE).getData();
        JsonNode owner = view.path("users").get(0);
        assertEquals(0, owner.get("appCount").intValue());
        assertEquals(234, owner.get("appsCollectedAt").longValue());
        assertFalse(owner.has("apps"));
        assertFalse(view.path("users").get(1).has("appCount"));
        JsonNode detail = (JsonNode) resource.androidUserApps(VISIBLE, 0).getData();
        assertTrue(detail.get("apps").isArray());
        assertEquals(0, detail.get("apps").size());
        assertEquals(234, detail.get("collectedAt").longValue());
        assertEquals(AndroidUsers.UNAVAILABLE, resource.androidUserApps(VISIBLE, 12).getMessage());
        assertEquals("error.agent.device.unknown", resource.androidUserApps("NO-SUCH-DEVICE", 0).getMessage());
        assertTrue(sideEffects.isEmpty());
    }

    @Test
    public void legacyInstallAndUninstallDoNotAcceptUserTargets() {
        for (String type : Arrays.asList("app.install", "app.uninstall", "apps.permissions")) {
            AgentCommand cmd = new AgentCommand();
            cmd.setType(type);
            for (String field : Arrays.asList("serialNumber", "sourceSerialNumber", "confirmSerialNumber")) {
                cmd.setPayload("{\"" + field + "\":12}");
                assertEquals("error.agent.command.serverOwned", resource.queueCommand(VISIBLE, cmd).getMessage());
                if (!"app.uninstall".equals(type)) {
                    assertEquals("error.agent.command.serverOwned", bulk(cmd, VISIBLE_ID).getMessage());
                }
            }
            cmd.setPayload("{}");
            cmd.setRequiresCapability(UserAppOperations.CAPABILITY);
            assertEquals("error.agent.command.serverOwned", resource.queueCommand(VISIBLE, cmd).getMessage());
        }
        assertTrue(sideEffects.isEmpty());
    }

    @Test
    public void permissionsAreScopedToOneInstallationAndRequireFreshConfirmation() throws Exception {
        ObjectMapper json = new ObjectMapper();
        JsonNode vector = json.readTree(new java.io.File("../proto/vectors/user-app-permissions.json"));
        String pkg = vector.path("scan").get("packageName").textValue();
        ObjectNode body = (ObjectNode) vector.path("scan").deepCopy();
        body.remove("serialNumber");
        body.remove("packageName");
        ObjectNode inventory = json.createObjectNode().put("serialNumber", 12);
        inventory.putArray("apps").add(body.deepCopy().put("pkg", pkg));
        workApps = inventory.toString();
        body.put("confirmSerialNumber", 12);
        ObjectNode roster = (ObjectNode) json.readTree(new java.io.File("../proto/vectors/android-users.json"));
        ((ObjectNode) roster.path("androidUsers").path("users").get(1)).put("canManageApps", true)
                .put("sessionState", "background");
        androidState = new DeviceState();
        androidState.setAndroidUsers(AndroidUsers.snapshot(roster).toString());
        androidState.setAndroidUsersComplete(true);
        androidState.setAndroidUsersAt(System.currentTimeMillis());
        deviceCapabilities = "{\"device\":[\"androidUsers\",\"androidUserApps\"]}";
        assertEquals(AndroidUsers.UNAVAILABLE, resource.changeAndroidUserPermissions(VISIBLE, 12, pkg, "scan", body).getMessage());
        deviceCapabilities = "{\"device\":[\"androidUsers\",\"androidUserAppPermissions\"]}";
        assertFalse(((JsonNode) resource.androidUsers(VISIBLE).getData()).path("users").get(1).has("canManageApps"));
        assertTrue(((JsonNode) resource.androidUsers(VISIBLE).getData()).path("users").get(1).path("canManageAppPermissions").booleanValue());
        assertEquals("error.permission.denied", resource.androidUserPermissions(HIDDEN, 12, pkg).getMessage());
        assertEquals("error.permission.denied", resource.changeAndroidUserPermissions(HIDDEN, 12, pkg, "scan", body).getMessage());
        assertEquals(AndroidUsers.INVALID, resource.changeAndroidUserPermissions(VISIBLE, 0, pkg, "scan", body).getMessage());
        assertEquals(UserAppOperations.CHANGED, resource.changeAndroidUserPermissions(VISIBLE, 12, pkg, "scan",
                body.deepCopy().put("firstInstallTime", 123)).getMessage());
        assertNull(resource.androidUserPermissions(VISIBLE, 12, pkg).getData());
        assertEquals(Response.ResponseStatus.OK, resource.changeAndroidUserPermissions(VISIBLE, 12, pkg, "scan", body).getStatus());
        assertEquals(vector.get("scan"), json.readTree(inserted.get(0).getPayload()));
        assertEquals("device.androidUserAppPermissions", inserted.get(0).getRequiresCapability());
        body.put("scanCommandId", 42).set("revision", vector.path("set").get("revision"));
        body.set("changes", vector.path("set").get("changes"));
        assertEquals("error.agent.androidUsers.permissionsStale", resource.changeAndroidUserPermissions(VISIBLE, 12, pkg, "set", body).getMessage());
        ObjectNode snapshot = ((ObjectNode) vector.get("report")).deepCopy().put("reportedAt", System.currentTimeMillis()).put("commandId", 42);
        snapshot.set("revision", body.get("revision"));
        workPermissions = snapshot.toString();
        assertEquals(Response.ResponseStatus.OK, resource.changeAndroidUserPermissions(VISIBLE, 12, pkg, "set", body).getStatus());
        assertEquals(vector.get("set"), json.readTree(inserted.get(1).getPayload()));
        login(Fakes.user(9, CUSTOMER, "devices"));
        assertEquals(snapshot, resource.androidUserPermissions(VISIBLE, 12, pkg).getData());
        assertNull(resource.androidUserPermissions(VISIBLE, 0, pkg).getData());
        assertEquals("error.permission.denied", resource.changeAndroidUserPermissions(VISIBLE, 12, pkg, "set", body).getMessage());
    }

    @Test
    public void userPolicyIsScopedConfirmedAndAudited() throws Exception {
        ObjectMapper json = new ObjectMapper();
        ObjectNode vector = (ObjectNode) json.readTree(new java.io.File("../proto/vectors/android-users.json"));
        ((ObjectNode) vector.path("androidUsers").path("users").get(0)).put("canManageApps", true);
        androidState = new DeviceState();
        androidState.setAndroidUsers(AndroidUsers.snapshot(vector).toString());
        androidState.setAndroidUsersComplete(true);
        androidState.setAndroidUsersAt(System.currentTimeMillis());
        deviceCapabilities = "{\"device\":[\"androidUsers\",\"androidUserApps\"]}";
        Application app = new Application();
        app.setPkg("org.example.reader");
        app.setAction(DesiredConfigBuilder.ACTION_UNINSTALL);
        apps.add(app);
        ObjectNode body = json.createObjectNode().put("packageName", app.getPkg()).put("mode", "unmanaged")
                .put("confirmSerialNumber", 0);
        assertEquals("error.permission.denied", resource.updateAndroidAppPolicy(VISIBLE, 0, body).getMessage());
        login(Fakes.user(9, CUSTOMER, "devices", "edit_devices", "applications"));
        assertEquals("error.permission.denied", resource.updateAndroidAppPolicy(HIDDEN, 0, body).getMessage());
        assertEquals(AndroidUsers.INVALID, resource.updateAndroidAppPolicy(VISIBLE, 12, body).getMessage());
        assertEquals("error.agent.androidUsers.appSystem", resource.updateAndroidAppPolicy(VISIBLE, 0,
                body.deepCopy().put("packageName", "com.mdmesh.agent")).getMessage());
        assertTrue(appRules.isEmpty());
        Response saved = resource.updateAndroidAppPolicy(VISIBLE, 0, body);
        assertEquals(saved.getMessage(), Response.ResponseStatus.OK, saved.getStatus());
        JsonNode rule = ((JsonNode) saved.getData()).path("rules").get(0);
        assertEquals("unmanaged", rule.path("mode").asText());
        assertEquals("uninstall", rule.path("profileMode").asText());
        assertEquals(1, appAudits.size());
        body.put("mode", "inherit");
        assertEquals("error.agent.androidUsers.appConfirmRemoval", resource.updateAndroidAppPolicy(VISIBLE, 0, body).getMessage());
        assertEquals(1, appRules.size());
        assertEquals(Response.ResponseStatus.OK, resource.updateAndroidAppPolicy(VISIBLE, 0, body.put("confirmRemoval", true)).getStatus());
        assertTrue(appRules.isEmpty());
        assertEquals(2, appAudits.size());
    }

    @Test
    public void userAppChangesNeedAVisibleManagedTargetAndBindTheReviewedInstall() throws Exception {
        ObjectMapper json = new ObjectMapper();
        JsonNode commands = json.readTree(new java.io.File("../proto/vectors/user-app-commands.json")).get("commands");
        ObjectNode vector = (ObjectNode) json.readTree(new java.io.File("../proto/vectors/android-users.json"));
        for (JsonNode row : vector.path("androidUsers").path("users")) ((ObjectNode) row).put("canManageApps", true);
        ((ObjectNode) vector.path("androidUsers").path("users").get(1)).put("sessionState", "background");
        androidState = new DeviceState();
        androidState.setAndroidUsers(AndroidUsers.snapshot(vector).toString());
        androidState.setAndroidUsersComplete(true);
        androidState.setAndroidUsersAt(System.currentTimeMillis());
        JsonNode uninstall = commands.get(1).get("payload");
        ObjectNode report = json.createObjectNode().put("serialNumber", 0);
        report.putArray("apps").addObject().put("pkg", uninstall.get("packageName").asText())
                .put("versionCode", 42).put("signerSha256", uninstall.get("signerSha256").asText())
                .put("firstInstallTime", uninstall.get("firstInstallTime").longValue());
        ownerApps = report.toString();
        ObjectNode request = json.createObjectNode().put("confirmSerialNumber", 0).put("packageName", "org.example.notes")
                .put("versionCode", 42).put("firstInstallTime", uninstall.get("firstInstallTime").longValue())
                .put("signerSha256", uninstall.get("signerSha256").asText()).put("url", "https://example.invalid/ignore");
        deviceCapabilities = "{\"device\":[\"androidUsers\"]}";
        assertEquals(AndroidUsers.UNAVAILABLE, resource.changeAndroidUserApp(VISIBLE, 0, "uninstall", request).getMessage());
        deviceCapabilities = "{\"device\":[\"androidUsers\",\"androidUserApps\"]}";
        assertTrue(((JsonNode) resource.androidUsers(VISIBLE).getData()).path("users").get(0).path("canManageApps").booleanValue());
        assertEquals("error.permission.denied", resource.changeAndroidUserApp(HIDDEN, 0, "uninstall", request).getMessage());
        assertEquals("error.permission.denied", resource.changeAndroidUserApp(VISIBLE, 0, "install", request).getMessage());
        assertEquals(AndroidUsers.INVALID, resource.changeAndroidUserApp(VISIBLE, 12, "uninstall", request).getMessage());
        assertEquals(UserAppOperations.CHANGED, resource.changeAndroidUserApp(VISIBLE, 0, "uninstall",
                request.deepCopy().put("firstInstallTime", 123)).getMessage());
        assertEquals(UserAppOperations.CHANGED, resource.changeAndroidUserApp(VISIBLE, 0, "uninstall",
                request.deepCopy().put("signerSha256", "changed")).getMessage());
        login(Fakes.user(9, CUSTOMER, "devices"));
        assertEquals("error.permission.denied", resource.changeAndroidUserApp(VISIBLE, 0, "uninstall", request).getMessage());
        login(false);
        appBusy = true;
        assertEquals(AndroidUsers.BUSY, resource.changeAndroidUserApp(VISIBLE, 0, "uninstall", request).getMessage());
        appBusy = false;
        assertTrue(sideEffects.isEmpty());
        CommandHistoryView history = (CommandHistoryView) resource.changeAndroidUserApp(VISIBLE, 0, "uninstall", request).getData();
        assertEquals(Integer.valueOf(0), history.getSerialNumber());
        assertEquals("org.example.notes", history.getSubject());
        assertEquals(uninstall, json.readTree(inserted.get(0).getPayload()));
        assertTrue(inserted.get(0).isAndroidUserApproved());
        assertEquals(UserAppOperations.CAPABILITY, inserted.get(0).getRequiresCapability());
        request.put("confirmSerialNumber", 12).put("sourceSerialNumber", 0);
        assertEquals(Response.ResponseStatus.OK, resource.changeAndroidUserApp(VISIBLE, 12, "installExisting", request).getStatus());
        assertEquals(commands.get(0).get("payload"), json.readTree(inserted.get(1).getPayload()));
        androidState.setAndroidUsersComplete(false);
        assertEquals(AndroidUsers.UNAVAILABLE, resource.changeAndroidUserApp(VISIBLE, 12, "installExisting", request).getMessage());
    }

    @Test
    public void androidUsersUseDedicatedSingleDeviceRoutesOnly() throws Exception {
        ObjectMapper json = new ObjectMapper();
        JsonNode vector = json.readTree(new java.io.File("../proto/vectors/android-users.json"));
        for (String type : Arrays.asList(" users.CREATE ", "USERS.remove", "users.remove", " users.apps.installExisting ",
                "USERS.APPS.UNINSTALL", "users.apps.install", "users.apps.permissions.scan", "Users.Apps.Permissions.Set")) {
            AgentCommand cmd = new AgentCommand();
            cmd.setType(type);
            assertEquals("error.agent.command.serverOwned", resource.queueCommand(VISIBLE, cmd).getMessage());
            assertEquals("error.agent.command.serverOwned", bulk(cmd, VISIBLE_ID).getMessage());
        }
        JsonNode remove = vector.get("remove");
        assertEquals(AndroidUsers.UNAVAILABLE, resource.changeAndroidUser(VISIBLE, "remove", remove).getMessage());
        deviceCapabilities = "{\"device\":[\"androidUsers\"]}";
        androidState = new DeviceState();
        androidState.setAndroidUsers(AndroidUsers.snapshot(vector).toString());
        androidState.setAndroidUsersComplete(true);
        androidState.setAndroidUsersAt(1L);
        assertEquals(AndroidUsers.UNAVAILABLE, resource.changeAndroidUser(VISIBLE, "remove", remove).getMessage());
        androidState.setAndroidUsersAt(System.currentTimeMillis());
        androidState.setAndroidUserAliases("{\"12\":\"Desk\"}");
        JsonNode report = (JsonNode) resource.androidUsers(VISIBLE).getData();
        assertEquals("Desk", report.path("users").get(1).path("alias").asText());
        for (int serial : new int[]{0, -1, 13}) {
            JsonNode bad = json.createObjectNode().put("serialNumber", serial).put("confirmSerialNumber", serial);
            assertEquals(AndroidUsers.UNSAFE, resource.changeAndroidUser(VISIBLE, "remove", bad).getMessage());
        }
        JsonNode alias = json.createObjectNode().put("serialNumber", 12).put("alias", " Desk ");
        login(Fakes.user(9, CUSTOMER, "devices"));
        for (String op : Arrays.asList("remove", "rename", "create")) {
            assertEquals("error.permission.denied", resource.changeAndroidUser(VISIBLE, op, alias).getMessage());
        }
        assertTrue(sideEffects.isEmpty());
        login(false);
        assertEquals(Response.ResponseStatus.OK, resource.changeAndroidUser(VISIBLE, "rename", alias).getStatus());
        assertEquals("rename " + VISIBLE + "/12 Desk", sideEffects.get(0));
        for (String op : Arrays.asList("create", "remove")) {
            Response response = resource.changeAndroidUser(VISIBLE, op, vector.get(op));
            assertEquals(Response.ResponseStatus.OK, response.getStatus());
            AgentCommand queued = inserted.get(inserted.size() - 1);
            assertEquals("users." + op, queued.getType());
            assertEquals(AndroidUsers.CAPABILITY, queued.getRequiresCapability());
            assertTrue(queued.isAndroidUserApproved());
            assertEquals(vector.get(op), json.readTree(queued.getPayload()));
        }
        devices.get(VISIBLE).setWipedAt(1L);
        assertEquals("error.agent.command.wiped", resource.changeAndroidUser(VISIBLE, "remove", remove).getMessage());
    }

    private final List<AgentCommand> inserted = new ArrayList<>();
    private final List<AgentCommand> history = new ArrayList<>();

    private static AgentCommand kioskEnter(String payload) {
        AgentCommand cmd = new AgentCommand();
        cmd.setType("kiosk.enter");
        cmd.setPayload(payload);
        return cmd;
    }

    private Response bulk(AgentCommand cmd, Integer... ids) {
        AgentBulkCommandRequest req = new AgentBulkCommandRequest();
        req.setDeviceIds(Fakes.list(ids));
        req.setCommand(cmd);
        return resource.queueCommandBulk(req);
    }

    @Test
    public void aKioskEnterWithAPinOutsideTheRuleIsRefusedBeforeAnythingIsQueued() {
        // Every short PIN is refused alike, a configuration's included: the answer says nothing about stored PINs.
        for (String pin : new String[]{"1234", "4931", "7777", "letmeout"}) {
            AgentCommand cmd = kioskEnter("{\"mode\":\"launcher\",\"password\":\"" + pin + "\"}");
            Response one = resource.queueCommand(VISIBLE, cmd);
            assertEquals(pin, Response.ResponseStatus.ERROR, one.getStatus());
            assertEquals(com.hmdm.util.KioskExitPin.FORMAT_MESSAGE, one.getMessage());
            assertEquals(com.hmdm.util.KioskExitPin.FORMAT_MESSAGE, bulk(cmd, VISIBLE_ID).getMessage());
        }
        assertEquals("nothing queued or woken", Collections.emptyList(), sideEffects);

        for (String pin : new String[]{"\"482139\"", "\"\"", "null"}) {
            AgentCommand cmd = kioskEnter("{\"mode\":\"launcher\",\"password\":" + pin + "}");
            assertEquals(pin, Response.ResponseStatus.OK, resource.queueCommand(VISIBLE, cmd).getStatus());
        }
    }

    private static AgentCommand gated(String type) {
        AgentCommand cmd = new AgentCommand();
        cmd.setType(type);
        cmd.setRequiresCapability(type);
        return cmd;
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aCommandTheDevicesAgentDoesNotReportYetIsQueuedAndTheAnswerSaysSo() {
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        deviceCapabilities = "{\"device\":[\"lock\"]}";

        Response one = resource.queueCommand(VISIBLE, gated("device.ring"));
        assertEquals(Response.ResponseStatus.OK, one.getStatus());
        assertEquals("device.ring", json.valueToTree(one.getData()).path("missingCapability").asText(null));
        assertTrue(json.valueToTree(resource.queueCommand(VISIBLE, gated("device.lock")).getData())
                .path("missingCapability").isMissingNode());
        login(true);
        Response many = bulk(gated("device.ring"), VISIBLE_ID, HIDDEN_ID);
        assertEquals(Collections.emptyList(), skipped(many));
        assertEquals(Arrays.asList(VISIBLE_ID, HIDDEN_ID),
                ((Map<String, Object>) many.getData()).get("withoutCapability"));
        assertEquals(Collections.emptyList(),
                ((Map<String, Object>) bulk(gated("device.lock"), VISIBLE_ID).getData()).get("withoutCapability"));
        assertEquals("all of them queued", 5, inserted.size());
    }

    @Test
    public void returnToConfiguredKioskGetsEachDevicesOwnConfigurationPinFromTheServer() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        // The console sends no PIN; a PIN a client puts in anyway is replaced, never checked or passed on.
        AgentCommand cmd = kioskEnter("{\"mode\":\"launcher\",\"configuredPin\":true,\"password\":\"7777\"}");
        assertEquals(Response.ResponseStatus.OK, resource.queueCommand(VISIBLE, cmd).getStatus());
        login(true);
        assertEquals(Response.ResponseStatus.OK, bulk(cmd, VISIBLE_ID, HIDDEN_ID).getStatus());
        assertEquals(3, inserted.size());
        for (AgentCommand queued : inserted) {
            com.fasterxml.jackson.databind.JsonNode p = json.readTree(queued.getPayload());
            assertEquals("the legacy PIN of the device's own configuration", "4931", p.get("password").asText());
            assertNull("the request key doesn't reach the agent", p.get("configuredPin"));
            assertEquals("launcher", p.get("mode").asText());
        }
    }

    /** The kiosk {@code number}'s configuration defines, as config.apply carries it. */
    private String configuredKioskOf(String number) {
        ConfigReconciler reconciler = (ConfigReconciler) deps.get(ConfigReconciler.class);
        return com.hmdm.util.DesiredConfigBuilder.toPayloadJson(reconciler.currentDocument(devices.get(number)).getKiosk());
    }

    @SuppressWarnings("unchecked")
    private static List<Integer> skipped(Response bulk) {
        assertEquals(Response.ResponseStatus.OK, bulk.getStatus());
        return (List<Integer>) ((Map<String, Object>) bulk.getData()).get("skipped");
    }

    @Test
    public void returnToConfiguredKioskQueuesTheKioskTheDevicesConfigurationDefines() {
        // Every other key is ignored: the configured PIN, and a PIN or mode a client puts in anyway.
        AgentCommand cmd = kioskEnter("{\"configured\":true,\"configuredPin\":true,\"mode\":\"x\",\"password\":\"12\"}");
        assertEquals(Response.ResponseStatus.OK, resource.queueCommand(VISIBLE, cmd).getStatus());
        login(true);
        devices.get(HIDDEN).setConfigurationId(OTHER_OWN_CONFIG);
        assertEquals(Collections.emptyList(), skipped(bulk(cmd, VISIBLE_ID, HIDDEN_ID)));

        assertEquals(3, inserted.size());
        for (AgentCommand queued : inserted) {
            assertTrue(queued.isConfigured());
            assertEquals(configuredKioskOf(queued.getDeviceNumber()), queued.getPayload());
        }
        assertTrue(inserted.get(0).getPayload().contains("\"password\":\"4931\""));
        assertTrue(inserted.get(2).getPayload().contains("\"password\":\"7777\""));
    }

    @Test
    public void aBulkReturnToConfiguredKioskBuildsEachConfigurationOnce() {
        login(true);
        AgentCommand cmd = kioskEnter("{\"configured\":true}");
        assertEquals(Collections.emptyList(), skipped(bulk(cmd, VISIBLE_ID, HIDDEN_ID)));
        assertEquals("both devices are on one configuration", 1, configurationReads);

        configurationReads = 0;
        kioskMode = false;
        assertEquals("a refusal is kept too", Fakes.list(VISIBLE_ID, HIDDEN_ID), skipped(bulk(cmd, VISIBLE_ID, HIDDEN_ID)));
        assertEquals(1, configurationReads);
    }

    @Test
    public void returnToConfiguredKioskIsRefusedWhenTheConfigurationHasNoKioskToGive() {
        AgentCommand cmd = kioskEnter("{\"configured\":true}");
        kioskMode = false;
        assertEquals(ConfigReconciler.NO_CONFIGURED_KIOSK, resource.queueCommand(VISIBLE, cmd).getMessage());
        kioskMode = true;
        devices.get(VISIBLE).setConfigurationId(99); // its configuration row is gone
        assertEquals(ConfigReconciler.NO_CONFIGURATION, resource.queueCommand(VISIBLE, cmd).getMessage());
        devices.get(VISIBLE).setConfigurationId(null); // as delivery refuses it (AgentCheckInConfigResyncTest)
        assertEquals(ConfigReconciler.NO_CONFIGURATION, resource.queueCommand(VISIBLE, cmd).getMessage());
        assertEquals(Collections.emptyList(), inserted);

        // In bulk only the devices on that configuration are skipped.
        login(true);
        devices.get(HIDDEN).setConfigurationId(OTHER_OWN_CONFIG);
        assertEquals(Fakes.list(VISIBLE_ID), skipped(bulk(cmd, VISIBLE_ID, HIDDEN_ID)));
        devices.get(VISIBLE).setConfigurationId(OWN_CONFIG);
        kioskMode = false;
        assertEquals(Fakes.list(VISIBLE_ID, HIDDEN_ID), skipped(bulk(cmd, VISIBLE_ID, HIDDEN_ID)));
        assertEquals(Collections.singletonList(HIDDEN), inserted.stream().map(AgentCommand::getDeviceNumber)
                .collect(java.util.stream.Collectors.toList()));
    }

    @Test
    public void returnToConfiguredKioskIsQueuedWhenAPluginCannotBuildTheConfiguration() {
        String kiosk = configuredKioskOf(VISIBLE);
        brokenConfiguration = OWN_CONFIG; // its contributor throws: the kiosk doesn't depend on plugins
        assertEquals(Response.ResponseStatus.OK, resource.queueCommand(VISIBLE, kioskEnter("{\"configured\":true}")).getStatus());
        assertEquals(kiosk, inserted.get(0).getPayload());
    }

    @Test
    public void aSingleCommandIsQueuedUnderItsTrimmedType() {
        AgentCommand cmd = kioskEnter("{\"configured\":true}");
        cmd.setType(" kiosk.enter ");
        assertEquals(Response.ResponseStatus.OK, resource.queueCommand(VISIBLE, cmd).getStatus());
        assertEquals("as bulk stores it, so the delivery advances the kiosk generation", "kiosk.enter",
                inserted.get(0).getType());
        assertTrue(inserted.get(0).isConfigured());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aBulkCommandThatFailsForOneDeviceSkipsItAndQueuesTheRest() {
        login(true);
        insertFailsFor = VISIBLE;
        Response r = bulk(kioskEnter("{\"configured\":true}"), VISIBLE_ID, HIDDEN_ID);
        assertEquals(Fakes.list(VISIBLE_ID), skipped(r));
        assertEquals(1, ((Map<String, Object>) r.getData()).get("queued"));
        assertEquals(Collections.singletonList(HIDDEN), inserted.stream().map(AgentCommand::getDeviceNumber)
                .collect(java.util.stream.Collectors.toList()));
    }

    @Test
    public void theConfiguredFlagIsNeitherReadFromNorWrittenToJson() throws Exception {
        ObjectMapper m = new ObjectMapper();
        AgentCommand body = m.readValue("{\"type\":\"kiosk.enter\",\"configured\":true,\"androidUserApproved\":true}", AgentCommand.class);
        assertFalse(body.isAndroidUserApproved());
        body.setAndroidUserApproved(true);
        assertFalse(m.writeValueAsString(body).contains("androidUserApproved"));
        assertFalse(body.isConfigured());
        body.setConfigured(true);
        assertFalse(m.writeValueAsString(body).contains("configured"));
    }

    @Test
    public void returnToConfiguredKioskOnADeviceWithoutAConfigurationIsRefusedOrSkipped() {
        devices.get(VISIBLE).setConfigurationId(null);
        AgentCommand cmd = kioskEnter("{\"mode\":\"launcher\",\"configuredPin\":true}");
        assertEquals("error.agent.command.noConfiguration", resource.queueCommand(VISIBLE, cmd).getMessage());
        login(true);
        Response r = bulk(cmd, VISIBLE_ID, HIDDEN_ID);
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) r.getData();
        assertEquals(1, result.get("queued"));
        assertEquals(Fakes.list(VISIBLE_ID), result.get("skipped"));
    }

    @Test
    public void retryConfigOnAnAgentWithoutConfigurationsQueuesAndWakesNothing() {
        socketOpen = true;
        Response r = resource.retryConfig(VISIBLE);
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        Map<String, Object> expected = new java.util.LinkedHashMap<>();
        expected.put("result", "unsupported");
        expected.put("connected", true);
        assertEquals(expected, r.getData());
        assertEquals(Collections.emptyList(), sideEffects);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void configApplyIsServerOwnedAndRejectedBeforeAnythingIsQueued() {
        // The server queues config.apply from the device's configuration, at most one open per device. An admin one
        // would hit that limit halfway through a bulk fan-out, so it is refused up front, whatever its case.
        for (String type : new String[]{"config.apply", " Config.Apply "}) {
            AgentCommand cmd = new AgentCommand();
            cmd.setType(type);
            Response one = resource.queueCommand(VISIBLE, cmd);
            assertEquals(Response.ResponseStatus.ERROR, one.getStatus());
            assertEquals("error.agent.command.serverOwned", one.getMessage());

            AgentBulkCommandRequest req = new AgentBulkCommandRequest();
            req.setDeviceIds(Fakes.list(VISIBLE_ID, HIDDEN_ID));
            req.setCommand(cmd);
            Response bulk = resource.queueCommandBulk(req);
            assertEquals(Response.ResponseStatus.ERROR, bulk.getStatus());
            assertEquals("error.agent.command.serverOwned", bulk.getMessage());
        }
        login(true);
        AgentCommand cmd = new AgentCommand();
        cmd.setType("config.apply");
        assertEquals("error.agent.command.serverOwned", resource.queueCommand(HIDDEN, cmd).getMessage());
        assertEquals("nothing queued or woken", Collections.emptyList(), sideEffects);
    }

    @Test
    public void everyPerDeviceRouteRejectsADeviceOutsideTheUsersGroups() {
        perDeviceRoutes(HIDDEN).forEach((name, call) ->
                assertNotEquals(name + " must be rejected", Response.ResponseStatus.OK, call.get().getStatus()));
        assertEquals("no command, wake or sync may reach the hidden device", Collections.emptyList(), sideEffects);
    }

    @Test
    public void everyPerDeviceRouteServesADeviceInTheUsersGroups() {
        perDeviceRoutes(VISIBLE).forEach((name, call) ->
                assertEquals(name, Response.ResponseStatus.OK, call.get().getStatus()));
    }

    @Test
    public void aUserWithAllDevicesReachesEveryDeviceOfTheCustomer() {
        login(true);
        perDeviceRoutes(HIDDEN).forEach((name, call) ->
                assertEquals(name, Response.ResponseStatus.OK, call.get().getStatus()));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void bulkCommandsSkipDevicesOutsideTheUsersGroups() {
        AgentBulkCommandRequest req = new AgentBulkCommandRequest();
        req.setDeviceIds(Fakes.list(VISIBLE_ID, HIDDEN_ID));
        AgentCommand cmd = new AgentCommand();
        cmd.setType("device.lock");
        req.setCommand(cmd);

        Response r = resource.queueCommandBulk(req);

        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        Map<String, Object> data = (Map<String, Object>) r.getData();
        assertEquals(1, data.get("queued"));
        assertEquals(Collections.singletonList(HIDDEN_ID), data.get("skipped"));
        assertTrue(sideEffects.toString(), sideEffects.stream().noneMatch(s -> s.endsWith(HIDDEN)));
    }

    @Test
    public void everyRouteThatQueuesForADeviceRefusesAWipedOne() {
        // The console greys these out for a wiped device, but a page opened before the wipe, or the API, still asks.
        devices.get(VISIBLE).setWipedAt(1000L);
        socketOpen = true;
        Map<String, Supplier<Response>> routes = perDeviceRoutes(VISIBLE);
        for (String name : new String[]{"queueCommand", "syncApps", "retryConfig", "androidUserChange"}) {
            Response r = routes.get(name).get();
            assertEquals(name, Response.ResponseStatus.ERROR, r.getStatus());
            assertEquals(name, "error.agent.command.wiped", r.getMessage());
        }
        assertEquals("nothing queued or woken", Collections.emptyList(), sideEffects);
        assertEquals("its history and state still read", Response.ResponseStatus.OK, routes.get("commands").get().getStatus());
    }

    @Test
    public void everyRouteThatQueuesForADeviceAnswersAnUnknownOneAlike() {
        Map<String, Supplier<Response>> routes = perDeviceRoutes("NO-SUCH-DEVICE");
        for (String name : new String[]{"queueCommand", "syncApps", "retryConfig", "forceSync"}) {
            assertEquals(name, "error.agent.device.unknown", routes.get(name).get().getMessage());
        }
        assertEquals(Collections.emptyList(), sideEffects);
    }

    @Test
    public void aWipedDeviceTheUserCannotSeeIsRefusedForAccessNotAsWiped() {
        devices.get(HIDDEN).setWipedAt(1000L);
        AgentCommand cmd = new AgentCommand();
        cmd.setType("device.lock");
        Response r = resource.queueCommand(HIDDEN, cmd);
        assertEquals("not a way to learn a hidden device was wiped", "error.permission.denied", r.getMessage());
    }

    @Test
    public void aDeviceNoLongerMarkedWipedTakesCommandsAgain() {
        // The mark is lifted when the wipe reports failed or the device checks in after it (AgentResource).
        devices.get(VISIBLE).setWipedAt(1000L);
        devices.get(VISIBLE).setWipedAt(null);
        AgentCommand cmd = new AgentCommand();
        cmd.setType("device.lock");
        assertEquals(Response.ResponseStatus.OK, resource.queueCommand(VISIBLE, cmd).getStatus());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void bulkCommandsSkipWipedDevices() {
        login(true);
        devices.get(HIDDEN).setWipedAt(1000L);
        AgentCommand cmd = new AgentCommand();
        cmd.setType("device.lock");

        Response r = bulk(cmd, VISIBLE_ID, HIDDEN_ID);

        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        Map<String, Object> data = (Map<String, Object>) r.getData();
        assertEquals(1, data.get("queued"));
        assertEquals(Collections.singletonList(HIDDEN_ID), data.get("skipped"));
        assertEquals(Arrays.asList("insert " + VISIBLE, "wake " + VISIBLE), sideEffects);
    }

    @Test
    public void destructiveCommandsAreNeverQueuedInBulk() {
        login(true);
        for (String type : new String[]{"device.wipe", "device.passcodeReset", "app.uninstall", " App.Uninstall ",
                "app.setHidden"}) {
            AgentCommand cmd = new AgentCommand();
            cmd.setType(type);
            cmd.setPayload("{\"packageName\":\"com.example.pos\"}");
            Response r = bulk(cmd, VISIBLE_ID, HIDDEN_ID);
            assertEquals(type, Response.ResponseStatus.ERROR, r.getStatus());
            assertEquals(type, "error.agent.command.bulkForbidden", r.getMessage());
        }
        assertEquals("nothing queued or woken", Collections.emptyList(), sideEffects);

        // One device at a time, from its page, they still go through.
        AgentCommand uninstall = new AgentCommand();
        uninstall.setType("app.uninstall");
        uninstall.setPayload("{\"packageName\":\"com.example.pos\"}");
        assertEquals(Response.ResponseStatus.OK, resource.queueCommand(VISIBLE, uninstall).getStatus());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void anInstallLostToOneQueuedAtTheSameMomentSaysSo() {
        login(true);
        installQueuedMeanwhile = true;   // a check-in or a rollout queued an install of the app in between
        AgentCommand install = new AgentCommand();
        install.setType("app.install");
        install.setPayload("{\"packageName\":\"com.example.pos\",\"url\":\"https://cdn.example/pos.apk\","
                + "\"sha256\":\"" + String.join("", Collections.nCopies(64, "a")) + "\"}");

        Response one = resource.queueCommand(VISIBLE, install);
        assertEquals(Response.ResponseStatus.ERROR, one.getStatus());
        assertEquals(AgentAdminResource.INSTALL_QUEUED_MEANWHILE, one.getMessage());

        Response many = bulk(install, VISIBLE_ID, HIDDEN_ID);
        assertEquals(Response.ResponseStatus.OK, many.getStatus());
        Map<String, Object> body = (Map<String, Object>) many.getData();
        assertEquals(0, body.get("queued"));
        assertEquals(Fakes.list(VISIBLE_ID, HIDDEN_ID), body.get("skipped"));
        assertEquals("nothing queued or woken", Collections.emptyList(), sideEffects);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void theConsolesBulkActionsStillGoOut() {
        login(true);
        for (String type : new String[]{"device.lock", "device.reboot", "device.ring", "device.ringStop",
                "device.alert", "device.lockscreenMessage", "device.powerMode", "device.locationMode", "kiosk.enter",
                "kiosk.exit", "kiosk.clearPinLockout", "apps.scan"}) {
            AgentCommand cmd = new AgentCommand();
            cmd.setType(type);
            Response r = bulk(cmd, VISIBLE_ID, HIDDEN_ID);
            assertEquals(type, Response.ResponseStatus.OK, r.getStatus());
            assertEquals(type, 2, ((Map<String, Object>) r.getData()).get("queued"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void devicesEnrolledSinceListOnlyTheUsersDevicesWithABoundedQuery() {
        Response r = resource.listEnrolledSince(1000L, 500);

        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        Map<String, Object> body = (Map<String, Object>) r.getData();
        assertTrue("with the server's time", body.get("serverTime") instanceof Long);
        List<com.hmdm.rest.json.agent.EnrolledDeviceView> rows =
                (List<com.hmdm.rest.json.agent.EnrolledDeviceView>) body.get("devices");
        assertEquals(1, rows.size());
        assertEquals(VISIBLE, rows.get(0).getNumber());
        assertEquals(Long.valueOf(1001L), rows.get(0).getEnrollTime());
        assertEquals("the customer's, for this user, since then, at most 50", "1:9:1000:50", enrolledQuery.get(0));
    }

    @Test
    public void devicesEnrolledSinceIsAnIndexedQuery() {
        String sql = Fakes.sqlOf(com.hmdm.persistence.mapper.AgentDeviceMapper.class, "listEnrolledSince")
                .replaceAll("\\s+", " ").toLowerCase();
        String where = Fakes.whereOf(sql);
        assertTrue(where, where.contains("devices.customerid = #{customerid}"));
        assertTrue(where, where.contains("devices.enrolltime >= #{since}"));
        assertTrue("access filtered before the limit: " + where, where.contains("users.alldevicesavailable = true"));
        assertTrue(sql, sql.contains("order by devices.enrolltime desc limit #{limit}"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void syncSummaryCountsOnlyTheUsersDevices() {
        Response r = resource.getSyncSummary();
        List<ConfigSyncSummary> rows = (List<ConfigSyncSummary>) r.getData();
        assertEquals(1, rows.size());
        assertEquals(1, rows.get(0).getTotal());
        assertEquals(Collections.singletonList(Collections.singletonList(VISIBLE_ID)), overrideReads);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void syncSummaryComparesEachDeviceToItsOwnDocumentAndLoadsOverridesTogether() throws Exception {
        login(true);
        Application app = new Application();
        app.setId(3);
        app.setPkg("org.example.camera");
        app.setAction(DesiredConfigBuilder.ACTION_INSTALL);
        apps.add(app);
        DeviceAppPermission deny = new DeviceAppPermission();
        deny.setDeviceId(VISIBLE_ID);
        deny.setApplicationId(app.getId());
        deny.setPackageName(app.getPkg());
        deny.setPermission("android.permission.CAMERA");
        deny.setState("deny");
        overrides.add(deny);
        deviceCapabilities = "{\"device\":[\"configApply\"],\"appManagement\":[\"runtimePermissions\"]}";
        ConfigReconciler reconciler = (ConfigReconciler) deps.get(ConfigReconciler.class);
        for (String number : Arrays.asList(VISIBLE, HIDDEN)) {
            appliedByDevice.put(number, reconciler.currentDocument(devices.get(number)).getRevision());
        }
        assertNotEquals(appliedByDevice.get(VISIBLE), appliedByDevice.get(HIDDEN));
        configurationReads = 0;
        overrideReads.clear();

        ConfigSyncSummary summary = ((List<ConfigSyncSummary>) resource.getSyncSummary().getData()).get(0);
        assertEquals(2, summary.getTotal());
        assertEquals(2, summary.getInSync());
        assertEquals(2, summary.getDeferred());
        assertEquals(1, configurationReads);
        assertEquals(Collections.singletonList(Arrays.asList(VISIBLE_ID, HIDDEN_ID)), overrideReads);

        // Only the device with a real permission requirement must remain out of sync on an older agent.
        deviceCapabilities = "{\"device\":[\"configApply\"]}";
        appliedByDevice.clear();
        appliedRevision = DesiredConfigBuilder.build(configuration(OWN_CONFIG), apps, Collections.emptyList()).getRevision();
        summary = ((List<ConfigSyncSummary>) resource.getSyncSummary().getData()).get(0);
        assertEquals(1, summary.getInSync());
        assertEquals(1, summary.getOutOfSync());
    }

    @Test
    public void syncFilterUsesOnlyVisibleNonWipedDevicesAndTheSameRevisionRules() throws Exception {
        ConfigReconciler reconciler = (ConfigReconciler) deps.get(ConfigReconciler.class);
        Set<String> accessible = ((DeviceDAO) deps.get(DeviceDAO.class)).getDeviceNumbersAccessibleToUser();
        Integer[] visible = { VISIBLE_ID };
        assertArrayEquals(visible, reconciler.devicesBySync(CUSTOMER, accessible, SyncFilter.IN_SYNC));
        assertArrayEquals(visible, reconciler.devicesBySync(CUSTOMER, accessible, SyncFilter.DEFERRED));
        appliedRevision = "old";
        assertArrayEquals(visible, reconciler.devicesBySync(CUSTOMER, accessible, SyncFilter.OUT_OF_SYNC));
        assertEquals(0, reconciler.devicesBySync(CUSTOMER, accessible, SyncFilter.IN_SYNC).length);
        appliedRevision = null;
        assertArrayEquals(visible, reconciler.devicesBySync(CUSTOMER, accessible, SyncFilter.NEVER_SEEN));
        deviceCapabilities = "{}";
        assertArrayEquals(visible, reconciler.devicesBySync(CUSTOMER, accessible, SyncFilter.UNSUPPORTED));
        wiped.add(VISIBLE);
        for (SyncFilter filter : SyncFilter.values()) {
            assertEquals(0, reconciler.devicesBySync(CUSTOMER, accessible, filter).length);
        }
        DeviceSearchRequest request = new ObjectMapper().readValue(
                "{\"sync\":\"OUT_OF_SYNC\",\"syncDeviceIds\":[2]}", DeviceSearchRequest.class);
        assertEquals(SyncFilter.OUT_OF_SYNC, request.getSync());
        assertNull(request.getSyncDeviceIds());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void syncSummaryCountsInSyncDevicesWithDeferredSettings() {
        ConfigSyncSummary s = ((List<ConfigSyncSummary>) resource.getSyncSummary().getData()).get(0);
        assertEquals(1, s.getInSync());
        assertEquals("in sync, but the latest config.apply deferred something", 1, s.getDeferred());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void syncSummaryKeepsAWipedDeviceOutOfTheCountsThatAddUpToTotal() {
        login(true);
        wiped.add(HIDDEN);
        appliedRevision = "old";
        ConfigSyncSummary s = ((List<ConfigSyncSummary>) resource.getSyncSummary().getData()).get(0);
        assertEquals("the live device only", 1, s.getTotal());
        assertEquals(1, s.getOutOfSync());
        assertEquals(1, s.getInSync() + s.getOutOfSync() + s.getUnsupported() + s.getNeverSeen());
        assertEquals(1, s.getWiped());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void syncSummaryStillListsAConfigurationWithOnlyWipedDevices() {
        wiped.add(VISIBLE);
        List<ConfigSyncSummary> rows = (List<ConfigSyncSummary>) resource.getSyncSummary().getData();
        assertEquals("its delete would be refused, so the console has to hear about it", 1, rows.size());
        ConfigSyncSummary s = rows.get(0);
        assertEquals(5, s.getConfigurationId());
        assertEquals(1, s.getWiped());
        assertEquals(0, s.getTotal());
        assertEquals(0, s.getInSync() + s.getOutOfSync() + s.getUnsupported() + s.getNeverSeen());
        assertEquals("nothing to compare a wiped device with", 0, configurationReads);
        assertTrue(overrideReads.isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void syncSummaryDoesNotCountAWipedDeviceTheUserCannotSee() {
        wiped.add(HIDDEN);
        ConfigSyncSummary s = ((List<ConfigSyncSummary>) resource.getSyncSummary().getData()).get(0);
        assertEquals(0, s.getWiped());
        assertEquals(1, s.getTotal());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void syncSummaryCountsADeviceNormallyOnceItIsNoLongerWiped() {
        wiped.add(VISIBLE);
        resource.getSyncSummary();
        wiped.clear();
        appliedRevision = "old";
        ConfigSyncSummary s = ((List<ConfigSyncSummary>) resource.getSyncSummary().getData()).get(0);
        assertEquals(0, s.getWiped());
        assertEquals(1, s.getTotal());
        assertEquals("true until it re-applies", 1, s.getOutOfSync());
    }

    /**
     * A configuration whose plugin contributor fails has no current revision (null). The summary still works it out
     * once per configuration per poll, not once per device: the failure, and its stack trace, aren't repeated for
     * every device on it.
     */
    @Test
    public void syncSummaryWorksOutAFailingConfigurationsRevisionOncePerPoll() throws Exception {
        final int[] runs = {0};
        DesiredConfigContributor broken = new DesiredConfigContributor() {
            @Override public String pluginId() { return "broken"; }
            @Override public Map<String, Boolean> policies(Configuration c, List<Application> apps) {
                runs[0]++;
                throw new IllegalArgumentException("broken plugin");
            }
        };
        deps.put(ConfigReconciler.class, new ConfigReconciler((UnsecureDAO) deps.get(UnsecureDAO.class),
                (AgentCommandDAO) deps.get(AgentCommandDAO.class),
                Fakes.extensionPoints(Collections.<ConfigurationExtensionValidator>emptySet(), Collections.singleton(broken))));
        resource = construct(AgentAdminResource.class, deps);
        login(true);
        configurationReads = 0;

        @SuppressWarnings("unchecked")
        List<ConfigSyncSummary> rows = (List<ConfigSyncSummary>) resource.getSyncSummary().getData();
        assertEquals(2, rows.get(0).getTotal());
        assertEquals("both devices are out of sync", 2, rows.get(0).getOutOfSync());
        assertEquals(1, runs[0]);
        assertEquals(1, configurationReads);
    }

    @Test
    public void creatingARolloutNeedsAccessToAllDevices() {
        RolloutResource.CreateRolloutRequest body = new RolloutResource.CreateRolloutRequest();
        body.setTargetVersion("2");
        body.setPackageName("com.example.agent");
        body.setApkVersionCode(2);
        body.setApkSha256(new String(new char[64]).replace('\0', 'a'));
        body.setCanaryDeviceNumbers(Fakes.list(VISIBLE));

        // A group-limited user would hold the customer's single active rollout
        assertNotEquals(Response.ResponseStatus.OK, rollouts.create(body).getStatus());
        assertEquals(Collections.emptyList(), sideEffects);

        login(true);
        assertEquals(Response.ResponseStatus.OK, rollouts.create(body).getStatus());
        assertTrue(sideEffects.toString(), sideEffects.contains("canary " + VISIBLE));
    }

    @Test
    public void aRolloutWithNoAccessibleCanaryIsNotCreated() {
        RolloutResource.CreateRolloutRequest body = new RolloutResource.CreateRolloutRequest();
        body.setTargetVersion("2");
        body.setPackageName("com.example.agent");
        body.setApkVersionCode(2);
        body.setApkSha256(new String(new char[64]).replace('\0', 'a'));
        body.setCanaryDeviceNumbers(Fakes.list("NOT-A-DEVICE"));

        login(true);
        assertNotEquals(Response.ResponseStatus.OK, rollouts.create(body).getStatus());
        assertEquals(Collections.emptyList(), sideEffects);
    }

    @Test
    public void cancellingTheFleetRolloutNeedsAccessToAllDevices() {
        assertNotEquals(Response.ResponseStatus.OK, rollouts.cancel(77).getStatus());
        assertEquals(Collections.emptyList(), sideEffects);

        login(true);
        assertEquals(Response.ResponseStatus.OK, rollouts.cancel(77).getStatus());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void activeRolloutProgressCountsOnlyTheUsersDevices() {
        active = true;   // a fleet-stage rollout over both devices
        Map<String, Object> progress = (Map<String, Object>) ((Map<String, Object>) rollouts.active().getData()).get("progress");
        assertEquals(1, ((com.hmdm.util.RolloutProgress.Counts) progress.get("fleet")).getTotal());

        login(true);
        progress = (Map<String, Object>) ((Map<String, Object>) rollouts.active().getData()).get("progress");
        assertEquals(2, ((com.hmdm.util.RolloutProgress.Counts) progress.get("fleet")).getTotal());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void rolloutTargetSummaryReportsWhetherEveryEligibleDeviceIsCurrent() {
        login(true);
        Map<String, Object> pending = (Map<String, Object>) rollouts.summary("2").getData();
        assertFalse((Boolean) pending.get("complete"));
        assertEquals(2, ((com.hmdm.util.RolloutProgress.Counts) pending.get("progress")).getOutstanding());

        rolloutDeviceVersion = "2";
        Map<String, Object> current = (Map<String, Object>) rollouts.summary("2").getData();
        assertTrue((Boolean) current.get("complete"));
        assertEquals(2, ((com.hmdm.util.RolloutProgress.Counts) current.get("progress")).getUpdated());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void settledCanaryCoveringTheWholeFleetCompletesDuringStatusRefresh() {
        login(true);
        active = true;
        activeCanary = true;
        rolloutDeviceVersion = "2";

        Map<String, Object> view = (Map<String, Object>) rollouts.active().getData();

        assertEquals("done", view.get("stage"));
        assertTrue(sideEffects.toString(), sideEffects.contains("stage done"));
    }

    @Test
    public void aCanaryThatCompletesEndsItsDevicesInstalls() {
        // The last device's check-in saved its version, and this refresh moved the rollout to done before that
        // check-in looked for the active rollout: its install is ended here, with the version each device reports.
        login(true);
        active = true;
        activeCanary = true;
        rolloutDeviceVersion = "2.1";

        rollouts.active();

        assertEquals(Arrays.asList("stage done", "installs done " + VISIBLE + " 2.1", "installs done " + HIDDEN + " 2.1"),
                sideEffects);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aWholeFleetCanaryOfDevicesThatCannotUpdateThemselvesStaysBlocked() {
        login(true);
        active = true;
        activeCanary = true;
        rolloutDeviceCaps = "{}";

        Map<String, Object> view = (Map<String, Object>) rollouts.active().getData();

        assertEquals("canary", view.get("stage"));
        assertFalse(sideEffects.toString(), sideEffects.contains("stage done"));
        assertFalse((Boolean) ((Map<String, Object>) rollouts.summary("2").getData()).get("complete"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void completingTheCanaryNeverOverwritesACancelThatGotThereFirst() {
        login(true);
        active = true;
        activeCanary = true;
        rolloutDeviceVersion = "2";
        racedStage = "cancelled";

        assertNull(rollouts.active().getData());
        assertFalse(sideEffects.toString(), sideEffects.contains("stage done"));
        assertFalse(sideEffects.toString(), sideEffects.stream().anyMatch(e -> e.startsWith("installs done")));
    }

    @Test
    public void promoteCannotReopenARolloutThatFinishedMeanwhile() {
        login(true);
        racedStage = "done";

        assertEquals("error.rollout.stage", rollouts.promote(77).getMessage());
        assertEquals(Collections.emptyList(), sideEffects);
    }

    @Test
    public void cancelLeavesAFinishedRolloutDone() {
        login(true);
        racedStage = "done";

        assertEquals(Response.ResponseStatus.OK, rollouts.cancel(77).getStatus());
        assertEquals(Collections.emptyList(), sideEffects);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void theViewSaysHowManyDevicesAPromoteWouldReach() {
        login(true);
        active = true;
        activeCanary = true; // both devices are canaries
        Map<String, Object> progress = (Map<String, Object>) ((Map<String, Object>) rollouts.active().getData()).get("progress");
        assertEquals(0, progress.get("others"));

        activeCanary = false;
        progress = (Map<String, Object>) ((Map<String, Object>) rollouts.active().getData()).get("progress");
        assertEquals(2, progress.get("others"));
    }

    @Test
    public void promotingToTheWholeFleetNeedsAccessToAllDevices() {
        assertNotEquals(Response.ResponseStatus.OK, rollouts.promote(77).getStatus());
        assertEquals(Collections.emptyList(), sideEffects);

        login(true);
        assertEquals(Response.ResponseStatus.OK, rollouts.promote(77).getStatus());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void syncAppsAnswersHowManyAppsWereQueuedAndHowManyWereNot() {
        login(true);
        installerResult = new ConfigAppInstaller.Queued(2, 1);
        Response r = resource.syncConfigApps(VISIBLE);
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        Map<String, Object> body = (Map<String, Object>) r.getData();
        assertEquals(2, body.get("queued"));
        assertEquals(1, body.get("failed"));
    }

    @Test
    public void syncAppsThatCantReadTheConfigurationsAppsAnswersAServerError() {
        login(true);
        installerFails = new org.apache.ibatis.exceptions.PersistenceException("connection lost");
        Response r = resource.syncConfigApps(VISIBLE);
        assertEquals(Response.ResponseStatus.ERROR, r.getStatus());
        assertEquals("error.internal.server", r.getMessage());
    }

    /**
     * A device whose agent applied all of its configuration but the app permission rules, which it can't apply: the
     * status says so.
     */
    @Test
    public void configStatusSaysTheAgentAppliedAllButTheAppPermissionRulesItCantApply() {
        login(true);
        com.hmdm.rest.json.agent.DesiredAppPermissions rule = new com.hmdm.rest.json.agent.DesiredAppPermissions();
        rule.setPackageName("org.example.camera");
        rule.setPermissions(Collections.singletonMap("android.permission.CAMERA", "deny"));
        statusRules = Collections.singletonList(rule);
        deviceCapabilities = "{\"device\":[\"configApply\"]}";  // no app.runtimePermissions
        com.hmdm.rest.json.agent.DesiredConfig withoutRules = new com.hmdm.rest.json.agent.DesiredConfig();
        withoutRules.setConfigurationId(devices.get(VISIBLE).getConfigurationId());
        stateApplied = com.hmdm.util.DesiredConfigBuilder.revision(withoutRules);

        com.hmdm.rest.json.agent.ConfigStatusView status = configStatus();
        assertTrue(status.isSupported());
        assertFalse(status.isInSync());
        assertTrue(status.isAppPermissionsUnsupported());

        stateApplied = "older";
        assertFalse("out of sync for another reason", configStatus().isAppPermissionsUnsupported());
        stateApplied = com.hmdm.util.DesiredConfigBuilder.revision(withoutRules);
        deviceCapabilities = "{\"device\":[\"configApply\"],\"appManagement\":[\"runtimePermissions\"]}";
        assertFalse("an agent that can apply them", configStatus().isAppPermissionsUnsupported());
    }

    @Test
    public void retryApplySaysTheAgentCantApplyTheAppPermissionRulesByName() {
        assertEquals("appPermissionsUnsupported",
                AgentAdminResource.retryResultName(com.hmdm.rest.resource.support.ConfigReconciler.Retry.APP_PERMISSIONS_UNSUPPORTED));
    }

    private com.hmdm.rest.json.agent.ConfigStatusView configStatus() {
        Response r = resource.getConfigStatus(VISIBLE);
        assertEquals(Response.ResponseStatus.OK, r.getStatus());
        return (com.hmdm.rest.json.agent.ConfigStatusView) r.getData();
    }
}
