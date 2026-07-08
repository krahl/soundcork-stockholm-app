package com.soundcork.stockholm.backend;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class NativeBridgeService implements AutoCloseable {
    static final String DEFAULT_CLIENT_ID = "default";
    private static final String UNSUPPORTED = "unsupported";
    private static final String MARGE_AUTH_TOKEN_KEY = "margeAuthToken";
    private static final String MARGE_ACCOUNT_ID_KEY = "margeAccountID";
    private static final String CLIENT_STATE_MIGRATION_FLAG_FILE = ".default-state-migrated";
    private static final String CLIENT_STATE_MIGRATION_WINDOW_FILE = ".default-state-migration-window.json";
    private static final String LEGACY_STATE_MIGRATION_ENABLED_KEY = "STOCKHOLM_LEGACY_STATE_MIGRATION_ENABLED";
    private static final String LEGACY_STATE_MIGRATION_GRACE_HOURS_KEY = "STOCKHOLM_LEGACY_STATE_MIGRATION_GRACE_HOURS";
    private static final Duration DEFAULT_LEGACY_STATE_MIGRATION_GRACE_PERIOD = Duration.ofHours(24);
    private static final Duration RUNTIME_CLIENT_TTL = Duration.ofHours(2);
    private static final Duration RUNTIME_CLIENT_CLEANUP_INTERVAL = Duration.ofMinutes(10);
    private static final Set<String> RUNTIME_STATE_KEYS = Set.of(
            "currentSelectedDevice",
            "deviceCache",
            "devicesCache",
            "devicesETAG",
            "devicesLastUpdateStatuses",
            "groupsCache",
            "groupsETAG",
            "presetsCache",
            "presetsETAG",
            "selectedDevice",
            "selectedDeviceIndex",
            "sourcesCache",
            "sourcesETAG");
    private static final Set<PosixFilePermission> OWNER_READ_WRITE = Set.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE);
    private static final Map<String, String> DEFAULT_CONSTANTS = Map.of(
            "kilo", "a7928d7b43dcd49f0af31e5aeed26458"
    );
    private static final Logger LOGGER = LoggerFactory.getLogger(NativeBridgeService.class);

    private final Path defaultStateFile;
    private final Path clientStateDirectory;
    private final Path clientStateMigrationFlagFile;
    private final Path clientStateMigrationWindowFile;
    private final SsdpDiscoveryService discoveryService;
    private final ConcurrentMap<String, ConcurrentMap<String, String>> states = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ConcurrentMap<String, String>> runtimeStates = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ArrayDeque<Map<String, Object>>> queues = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Instant> runtimeClientLastSeen = new ConcurrentHashMap<>();
    private final ConcurrentMap<Path, Object> stateWriteLocks = new ConcurrentHashMap<>();
    private final AtomicLong nextRuntimeCleanupEpochMillis = new AtomicLong();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Object clientStateMigrationLock = new Object();
    private final boolean legacyStateMigrationEnabled;
    private final Duration legacyStateMigrationGracePeriod;
    private final boolean legacyDefaultStateMigrationAvailable;
    private final boolean runtimeStateIsolationEnabled;

    NativeBridgeService(Path statePath) {
        this(statePath, System.getenv());
    }

    NativeBridgeService(Path statePath, Map<String, String> environment) {
        this.defaultStateFile = defaultStateFile(statePath);
        this.clientStateDirectory = defaultStateFile.getParent().resolve("clients");
        this.clientStateMigrationFlagFile = clientStateDirectory.resolve(CLIENT_STATE_MIGRATION_FLAG_FILE);
        this.clientStateMigrationWindowFile = clientStateDirectory.resolve(CLIENT_STATE_MIGRATION_WINDOW_FILE);
        this.legacyStateMigrationEnabled = legacyStateMigrationEnabled(environment);
        this.legacyStateMigrationGracePeriod = legacyStateMigrationGracePeriod(environment);
        this.runtimeStateIsolationEnabled = BackendApplication.ClientStateMode
                .fromEnvironment(environment)
                .isPerBrowser();
        this.discoveryService = new SsdpDiscoveryService();
        ConcurrentMap<String, String> defaultState = loadState(DEFAULT_CLIENT_ID);
        this.legacyDefaultStateMigrationAvailable = Files.exists(defaultStateFile) && hasMargeSession(defaultState);
        states.put(DEFAULT_CLIENT_ID, defaultState);
        seedDefaultConstants(DEFAULT_CLIENT_ID);
        seedMargeSessionFromEnvironment(environment);
        initializeLegacyStateMigrationWindow();
        LOGGER.debug("NativeBridgeService initialized with default state file {} and client state directory {}",
                defaultStateFile, clientStateDirectory);
    }

    void handleAppSend(String clientId, String payload) {
        handleAppSend(clientId, clientId, payload);
    }

    void handleAppSend(String stateClientId, String runtimeClientId, String payload) {
        String stateId = normalizeClientId(stateClientId);
        String queueId = normalizeClientId(runtimeClientId);
        ConcurrentMap<String, String> state = stateForClient(stateId);
        touchRuntimeClient(queueId);
        Object id = null;

        try {
            Map<String, Object> request = SimpleJson.asObject(SimpleJson.parse(payload));
            String method = stringValue(request.get("method"));
            id = request.get("id");
            Map<String, Object> params = request.get("params") instanceof Map<?, ?> map
                    ? SimpleJson.asObject(map)
                    : Map.of();
            LOGGER.debug("Handling method '{}' for state client '{}' and runtime client '{}'",
                    method, stateId, queueId);

            if (method == null || method.isBlank()) {
                LOGGER.debug("Rejecting empty method for client '{}'", queueId);
                enqueueCallbackError(queueId, id, "invalid_method");
                return;
            }

            switch (method) {
                case "locale", "htmlReady", "stopHrmsUpdates" -> {
                    LOGGER.debug("No backend action required for method '{}' on client '{}'", method, queueId);
                }
                case "log" -> {
                    if (params.containsKey("msg")) {
                        LOGGER.debug("[Stockholm:{}] {}", queueId, stringValue(params.get("msg")));
                    }
                }
                case "setData" -> {
                    String name = stringValue(params.get("name"));
                    String value = params.containsKey("value") ? stringifyScalar(params.get("value")) : "";
                    if (name != null && !name.isBlank()) {
                        if (isRuntimeStateKey(name)) {
                            runtimeStateForClient(queueId).put(name, value);
                            LOGGER.debug("Updated volatile state key '{}' for runtime client '{}'", name, queueId);
                        } else {
                            state.put(name, value);
                            LOGGER.debug("Updated persisted state key '{}' for state client '{}'", name, stateId);
                            persistState(stateId);
                        }
                    }
                }
                case "getData" -> enqueueCallbackResult(queueId, id,
                        nativeStateValue(stateId, queueId, stringValue(params.get("name"))), "");
                case "getLanStatus" -> enqueueCallbackResult(queueId, id, Boolean.TRUE, null);
                case "getTimeZone" -> enqueueCallbackResult(queueId, id, createTimeZoneInfo(), "");
                case "getLegalDocPath" -> enqueueCallbackResult(queueId, id, getLegalDocPath(params), null);
                case "getConstant" -> enqueueCallbackResult(queueId, id, getConstant(stateId, params), "");
                case "canPerformAutoAPSetup" -> enqueueCallbackResult(queueId, id, createAutoApSetupInfo(), "");
                case "getDeviceList" -> submitAsync(queueId, id, () -> {
                    String accountId = blankToNull(state.get("margeAccountID"));
                    LOGGER.debug("Starting renderer discovery for client '{}'", queueId);
                    List<Map<String, Object>> devices = discoveryService.discoverRenderers(
                            accountId,
                            partial -> enqueueMethod(queueId, "devices", partial));
                    LOGGER.debug("Renderer discovery finished with {} device(s) for client '{}'",
                            devices.size(), queueId);
                    if (devices.isEmpty()) {
                        enqueueMethod(queueId, "devices", devices);
                    }
                });
                case "getHrmsList" -> submitAsync(queueId, id, () -> {
                    LOGGER.debug("Starting media-server discovery for client '{}'", queueId);
                    List<Map<String, Object>> servers = discoveryService.discoverServers();
                    LOGGER.debug("Media-server discovery finished with {} server(s) for client '{}'",
                            servers.size(), queueId);
                    enqueueMethod(queueId, "servers", servers);
                });
                case "getNetStats", "getSSIDList", "setSSID", "updateSetting", "oauth", "downloadNewGui",
                        "installNewGui", "sendLogs", "socketCreate", "socketSend", "socketClose" ->
                        enqueueUnsupportedMethod(queueId, id, method);
                default -> enqueueUnsupportedMethod(queueId, id, method);
            }
        } catch (RuntimeException exception) {
            LOGGER.warn("Failed to handle appSend payload for client '{}'", queueId, exception);
            enqueueCallbackError(queueId, id, exception.getMessage() == null ? "bridge_error" : exception.getMessage());
        }
    }

    String runQueue(String clientId) {
        String queueId = normalizeClientId(clientId);
        touchRuntimeClient(queueId);
        ArrayDeque<Map<String, Object>> queue = queues.computeIfAbsent(queueId, ignored -> new ArrayDeque<>());
        List<Map<String, Object>> messages = new ArrayList<>();
        synchronized (queue) {
            while (!queue.isEmpty()) {
                messages.add(queue.removeFirst());
            }
        }
        if (!messages.isEmpty()) {
            LOGGER.debug("Drained {} queued message(s) for client '{}'", messages.size(), queueId);
        }
        LinkedHashMap<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("messages", messages.isEmpty() ? null : messages);
        return SimpleJson.stringify(wrapper);
    }

    String getStateValue(String name) {
        return getStateValue(DEFAULT_CLIENT_ID, name);
    }

    String getStateValue(String clientId, String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        return stateForClient(clientId).get(name);
    }

    String getNativeStateValue(String stateClientId, String runtimeClientId, String name) {
        return nativeStateValue(
                normalizeClientId(stateClientId),
                normalizeClientId(runtimeClientId),
                name);
    }

    void putStateValue(String name, String value) {
        putStateValue(DEFAULT_CLIENT_ID, name, value);
    }

    void putStateValue(String clientId, String name, String value) {
        if (name == null || name.isBlank()) {
            return;
        }
        putStateValues(clientId, Map.of(name, value == null ? "" : value));
    }

    void putStateValues(Map<String, String> updates) {
        putStateValues(DEFAULT_CLIENT_ID, updates);
    }

    void putStateValues(String clientId, Map<String, String> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        String normalizedClientId = normalizeClientId(clientId);
        ConcurrentMap<String, String> state = stateForClient(normalizedClientId);
        boolean changed = false;
        for (Map.Entry<String, String> entry : updates.entrySet()) {
            String name = entry.getKey();
            if (name == null || name.isBlank() || isRuntimeStateKey(name)) {
                continue;
            }
            String value = entry.getValue() == null ? "" : entry.getValue();
            String previous = state.put(name, value);
            if (!value.equals(previous)) {
                changed = true;
            }
        }
        if (changed) {
            persistState(normalizedClientId);
        }
    }

    private String nativeStateValue(String stateClientId, String runtimeClientId, String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        if (isRuntimeStateKey(name)) {
            return runtimeStateForClient(runtimeClientId).getOrDefault(name, "");
        }
        return stateForClient(stateClientId).getOrDefault(name, "");
    }

    private ConcurrentMap<String, String> runtimeStateForClient(String runtimeClientId) {
        String normalizedRuntimeClientId = normalizeClientId(runtimeClientId);
        touchRuntimeClient(normalizedRuntimeClientId);
        return runtimeStates.computeIfAbsent(normalizedRuntimeClientId, ignored -> new ConcurrentHashMap<>());
    }

    private boolean isRuntimeStateKey(String name) {
        return runtimeStateIsolationEnabled && name != null && RUNTIME_STATE_KEYS.contains(name);
    }

    private void enqueueMethod(String clientId, String method, Object params) {
        LinkedHashMap<String, Object> payload = new LinkedHashMap<>();
        payload.put("method", method);
        payload.put("params", params);
        payload.put("id", null);
        enqueue(clientId, payload);
    }

    private void enqueueCallbackResult(String clientId, Object id, Object result, Object error) {
        LinkedHashMap<String, Object> payload = new LinkedHashMap<>();
        payload.put("result", result);
        payload.put("error", error);
        payload.put("id", id);
        enqueue(clientId, payload);
    }

    private void enqueueCallbackError(String clientId, Object id, String error) {
        LinkedHashMap<String, Object> payload = new LinkedHashMap<>();
        payload.put("result", null);
        payload.put("error", error);
        payload.put("id", id);
        enqueue(clientId, payload);
    }

    private void enqueue(String clientId, Map<String, Object> payload) {
        String runtimeClientId = normalizeClientId(clientId);
        touchRuntimeClient(runtimeClientId);
        ArrayDeque<Map<String, Object>> queue = queues.computeIfAbsent(runtimeClientId, ignored -> new ArrayDeque<>());
        synchronized (queue) {
            queue.addLast(payload);
        }
    }

    private void touchRuntimeClient(String runtimeClientId) {
        String normalizedRuntimeClientId = normalizeClientId(runtimeClientId);
        Instant now = Instant.now();
        runtimeClientLastSeen.put(normalizedRuntimeClientId, now);
        long nowMillis = now.toEpochMilli();
        long nextCleanup = nextRuntimeCleanupEpochMillis.get();
        if (nowMillis < nextCleanup || !nextRuntimeCleanupEpochMillis.compareAndSet(
                nextCleanup, now.plus(RUNTIME_CLIENT_CLEANUP_INTERVAL).toEpochMilli())) {
            return;
        }
        cleanupRuntimeClients(now.minus(RUNTIME_CLIENT_TTL));
    }

    void cleanupRuntimeClients(Instant cutoff) {
        if (cutoff == null) {
            return;
        }
        for (Map.Entry<String, Instant> entry : runtimeClientLastSeen.entrySet()) {
            String runtimeClientId = entry.getKey();
            Instant lastSeen = entry.getValue();
            if (lastSeen == null || !lastSeen.isBefore(cutoff)
                    || !runtimeClientLastSeen.remove(runtimeClientId, lastSeen)) {
                continue;
            }
            runtimeStates.remove(runtimeClientId);
            queues.remove(runtimeClientId);
        }
    }

    private void submitAsync(String clientId, Object id, Runnable task) {
        executor.submit(() -> {
            try {
                task.run();
            } catch (RuntimeException exception) {
                LOGGER.warn("Asynchronous backend task failed for client '{}'", clientId, exception);
                enqueueCallbackError(clientId, id, exception.getMessage() == null ? "bridge_error" : exception.getMessage());
            }
        });
    }

    private void enqueueUnsupportedMethod(String clientId, Object id, String method) {
        LOGGER.debug("Method '{}' is unsupported for client '{}'", method, clientId);
        enqueueCallbackError(clientId, id, UNSUPPORTED);
    }

    private Map<String, Object> createTimeZoneInfo() {
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        result.put("timezoneInfo", ZoneId.systemDefault().getId());
        result.put("timeFormat", "TIME_FORMAT_24HOUR_ID");
        return result;
    }

    private Map<String, Object> createAutoApSetupInfo() {
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        result.put("permission", Boolean.FALSE);
        result.put("location", Boolean.FALSE);
        return result;
    }

    private Object getConstant(String clientId, Map<String, Object> params) {
        String name = stringValue(params.get("name"));
        if (name == null) {
            return "";
        }
        return stateForClient(clientId).getOrDefault("constant." + name, DEFAULT_CONSTANTS.getOrDefault(name, ""));
    }

    private void seedDefaultConstants(String clientId) {
        ConcurrentMap<String, String> state = stateForClient(clientId);
        boolean updated = false;
        for (Map.Entry<String, String> entry : DEFAULT_CONSTANTS.entrySet()) {
            String key = "constant." + entry.getKey();
            if (state.putIfAbsent(key, entry.getValue()) == null) {
                updated = true;
            }
        }
        if (updated) {
            persistState(clientId);
        }
    }

    private void seedMargeSessionFromEnvironment(Map<String, String> environment) {
        if (environment == null || environment.isEmpty()) {
            return;
        }
        LinkedHashMap<String, String> updates = new LinkedHashMap<>();
        String authToken = firstNonBlank(
                environment.get(MARGE_AUTH_TOKEN_KEY),
                environment.get("MARGE_AUTH_TOKEN"));
        String accountId = firstNonBlank(
                environment.get(MARGE_ACCOUNT_ID_KEY),
                environment.get("MARGE_ACCOUNT_ID"));
        if (authToken != null) {
            updates.put(MARGE_AUTH_TOKEN_KEY, authToken);
        }
        if (accountId != null) {
            updates.put(MARGE_ACCOUNT_ID_KEY, accountId);
        }
        if (!updates.isEmpty()) {
            LOGGER.info("Seeding Marge session value(s) from environment: {}", updates.keySet());
            putStateValues(updates);
        }
    }

    private String getLegalDocPath(Map<String, Object> params) {
        String type = stringValue(params.get("type"));
        String lang = stringValue(params.get("lang"));
        if ("lcns".equals(type)) {
            return "legal/platform_license.txt";
        }
        if (type == null || type.isBlank()) {
            return "legal/eula_en.txt";
        }
        String safeLang = (lang == null || lang.isBlank()) ? "en" : lang;
        return "legal/" + type + "_" + safeLang + ".txt";
    }

    private ConcurrentMap<String, String> loadState(String clientId) {
        ConcurrentMap<String, String> state = new ConcurrentHashMap<>();
        Path stateFile = stateFile(clientId);
        if (!Files.exists(stateFile) && !DEFAULT_CLIENT_ID.equals(clientId)) {
            Path rawStateFile = rawClientStateFile(clientId);
            if (Files.exists(rawStateFile)) {
                stateFile = rawStateFile;
            } else {
                ConcurrentMap<String, String> migrated = migrateDefaultStateToClientIfNeeded(clientId, stateFile);
                if (migrated != null) {
                    return migrated;
                }
            }
        }
        if (!Files.exists(stateFile)) {
            LOGGER.debug("No persisted native bridge state found at {}", stateFile);
            return state;
        }
        try {
            Object parsed = SimpleJson.parse(Files.readString(stateFile, StandardCharsets.UTF_8));
            Map<String, Object> object = SimpleJson.asObject(parsed);
            for (Map.Entry<String, Object> entry : object.entrySet()) {
                if (!isRuntimeStateKey(entry.getKey())) {
                    state.put(entry.getKey(), stringifyScalar(entry.getValue()));
                }
            }
            LOGGER.debug("Loaded {} persisted state entries from {}", state.size(), stateFile);
        } catch (IOException | RuntimeException exception) {
            LOGGER.warn("Failed to load persisted native bridge state from {}", stateFile, exception);
        }
        return state;
    }

    private ConcurrentMap<String, String> migrateDefaultStateToClientIfNeeded(String clientId, Path targetStateFile) {
        synchronized (clientStateMigrationLock) {
            if (!legacyStateMigrationEnabled || !legacyDefaultStateMigrationAvailable || Files.exists(targetStateFile)) {
                return null;
            }
            MigrationWindow migrationWindow = legacyStateMigrationWindow();
            if (migrationWindow == null || Instant.now().isAfter(migrationWindow.expiresAt())) {
                return null;
            }
            ConcurrentMap<String, String> defaultState = states.get(DEFAULT_CLIENT_ID);
            if (defaultState == null) {
                defaultState = loadState(DEFAULT_CLIENT_ID);
            }
            if (!hasMargeSession(defaultState)) {
                return null;
            }
            ConcurrentMap<String, String> migrated = new ConcurrentHashMap<>(persistentState(defaultState));
            try {
                writeStateFile(targetStateFile, migrated);
                if (!Files.exists(clientStateMigrationFlagFile)) {
                    Files.writeString(clientStateMigrationFlagFile,
                            "Migrated legacy native-state.json to one or more per-browser clients between "
                                    + migrationWindow.startedAt() + " and " + migrationWindow.expiresAt() + "\n",
                            StandardCharsets.UTF_8);
                }
                LOGGER.info("Migrated legacy default state from {} to {} for client '{}'",
                        defaultStateFile, targetStateFile, normalizeClientId(clientId));
            } catch (IOException exception) {
                LOGGER.warn("Failed to migrate legacy default state from {} to {}",
                        defaultStateFile, targetStateFile, exception);
            }
            return migrated;
        }
    }

    private void initializeLegacyStateMigrationWindow() {
        if (!legacyStateMigrationEnabled || !legacyDefaultStateMigrationAvailable) {
            return;
        }
        synchronized (clientStateMigrationLock) {
            if (legacyStateMigrationWindow() != null) {
                return;
            }
            Instant startedAt = legacyMigrationStartedAt();
            writeLegacyStateMigrationWindow(startedAt);
        }
    }

    private MigrationWindow legacyStateMigrationWindow() {
        if (!Files.exists(clientStateMigrationWindowFile)) {
            return null;
        }
        try {
            Map<String, Object> object = SimpleJson.asObject(
                    SimpleJson.parse(Files.readString(clientStateMigrationWindowFile, StandardCharsets.UTF_8)));
            Instant startedAt = Instant.parse(stringValue(object.get("startedAt")));
            Instant expiresAt = Instant.parse(stringValue(object.get("expiresAt")));
            return new MigrationWindow(startedAt, expiresAt);
        } catch (IOException | RuntimeException exception) {
            LOGGER.warn("Failed to read legacy state migration window from {}", clientStateMigrationWindowFile, exception);
            return null;
        }
    }

    private Instant legacyMigrationStartedAt() {
        if (Files.exists(clientStateMigrationFlagFile)) {
            try {
                return Files.getLastModifiedTime(clientStateMigrationFlagFile).toInstant();
            } catch (IOException exception) {
                LOGGER.warn("Failed to read legacy state migration marker time from {}", clientStateMigrationFlagFile, exception);
            }
        }
        return Instant.now();
    }

    private void writeLegacyStateMigrationWindow(Instant startedAt) {
        Instant expiresAt = startedAt.plus(legacyStateMigrationGracePeriod);
        LinkedHashMap<String, Object> window = new LinkedHashMap<>();
        window.put("version", 1);
        window.put("startedAt", startedAt.toString());
        window.put("expiresAt", expiresAt.toString());
        window.put("graceHours", legacyStateMigrationGracePeriod.toHours());
        window.put("source", "native-state.json");
        window.put("note", "During this grace period, new per-browser clients may copy the legacy shared native-state.json login. After expiresAt, new clients start empty.");
        try {
            Files.createDirectories(clientStateMigrationWindowFile.getParent());
            Files.writeString(clientStateMigrationWindowFile, SimpleJson.stringify(window), StandardCharsets.UTF_8);
            LOGGER.info("Legacy shared state migration window is open until {}", expiresAt);
        } catch (IOException exception) {
            LOGGER.warn("Failed to write legacy state migration window to {}", clientStateMigrationWindowFile, exception);
        }
    }

    private void persistState(String clientId) {
        String normalizedClientId = normalizeClientId(clientId);
        ConcurrentMap<String, String> state = stateForClient(normalizedClientId);
        Path stateFile = stateFile(normalizedClientId);
        try {
            writeStateFile(stateFile, state);
            LOGGER.debug("Persisted {} state entries to {}", state.size(), stateFile);
        } catch (IOException exception) {
            LOGGER.warn("Failed to persist native bridge state to {}", stateFile, exception);
        }
    }

    private ConcurrentMap<String, String> stateForClient(String clientId) {
        String normalizedClientId = normalizeClientId(clientId);
        return states.computeIfAbsent(normalizedClientId, key -> {
            ConcurrentMap<String, String> loaded = loadState(key);
            boolean updated = false;
            for (Map.Entry<String, String> entry : DEFAULT_CONSTANTS.entrySet()) {
                if (loaded.putIfAbsent("constant." + entry.getKey(), entry.getValue()) == null) {
                    updated = true;
                }
            }
            if (updated) {
                persistLoadedState(key, loaded);
            }
            return loaded;
        });
    }

    private void persistLoadedState(String clientId, ConcurrentMap<String, String> state) {
        Path stateFile = stateFile(clientId);
        try {
            writeStateFile(stateFile, state);
            LOGGER.debug("Persisted {} state entries to {}", state.size(), stateFile);
        } catch (IOException exception) {
            LOGGER.warn("Failed to persist native bridge state to {}", stateFile, exception);
        }
    }

    private Map<String, String> persistentState(Map<String, String> state) {
        LinkedHashMap<String, String> persistent = new LinkedHashMap<>();
        if (state == null) {
            return persistent;
        }
        for (Map.Entry<String, String> entry : state.entrySet()) {
            if (!isRuntimeStateKey(entry.getKey())) {
                persistent.put(entry.getKey(), entry.getValue());
            }
        }
        return persistent;
    }

    private void writeStateFile(Path stateFile, Map<String, String> state) throws IOException {
        Path normalizedStateFile = stateFile.toAbsolutePath().normalize();
        Object writeLock = stateWriteLocks.computeIfAbsent(normalizedStateFile, ignored -> new Object());
        synchronized (writeLock) {
            writeStateFileLocked(normalizedStateFile, state);
        }
    }

    private void writeStateFileLocked(Path stateFile, Map<String, String> state) throws IOException {
        Files.createDirectories(stateFile.getParent());
        Path temporary = Files.createTempFile(stateFile.getParent(), stateFile.getFileName() + ".", ".tmp");
        try {
            Files.writeString(
                    temporary,
                    SimpleJson.stringify(new LinkedHashMap<>(persistentState(state))),
                    StandardCharsets.UTF_8);
            setOwnerOnlyPermissions(temporary);
            try {
                Files.move(
                        temporary,
                        stateFile,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, stateFile, StandardCopyOption.REPLACE_EXISTING);
            }
            setOwnerOnlyPermissions(stateFile);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void setOwnerOnlyPermissions(Path file) {
        try {
            Files.setPosixFilePermissions(file, OWNER_READ_WRITE);
        } catch (IOException | UnsupportedOperationException exception) {
            LOGGER.debug("Could not set owner-only permissions on {}", file, exception);
        }
    }

    private Path stateFile(String clientId) {
        String normalizedClientId = normalizeClientId(clientId);
        if (DEFAULT_CLIENT_ID.equals(normalizedClientId)) {
            return defaultStateFile;
        }
        return clientStateDirectory.resolve(hashedClientId(normalizedClientId) + ".json");
    }

    private Path rawClientStateFile(String clientId) {
        String normalized = normalizeClientId(clientId).replaceAll("[^A-Za-z0-9._~-]", "_");
        return defaultStateFile.getParent().resolve(normalized + ".json");
    }

    private Path defaultStateFile(Path statePath) {
        Path normalized = statePath.normalize();
        String fileName = normalized.getFileName() == null ? "" : normalized.getFileName().toString();
        if (fileName.endsWith(".json")) {
            return normalized;
        }
        return normalized.resolve("native-state.json");
    }

    private String hashedClientId(String clientId) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(clientId.getBytes(StandardCharsets.UTF_8));
            return "client-" + HexFormat.of().formatHex(hash, 0, 16);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private String normalizeClientId(String clientId) {
        return clientId == null || clientId.isBlank() ? DEFAULT_CLIENT_ID : clientId;
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private String stringifyScalar(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String string) {
            return string;
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        return SimpleJson.stringify(value);
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    private boolean legacyStateMigrationEnabled(Map<String, String> environment) {
        if (environment == null) {
            return true;
        }
        String value = environment.get(LEGACY_STATE_MIGRATION_ENABLED_KEY);
        if (value == null || value.isBlank()) {
            return true;
        }
        String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
        return !"false".equals(normalized) && !"0".equals(normalized) && !"no".equals(normalized)
                && !"off".equals(normalized) && !"disabled".equals(normalized);
    }

    private Duration legacyStateMigrationGracePeriod(Map<String, String> environment) {
        if (environment == null) {
            return DEFAULT_LEGACY_STATE_MIGRATION_GRACE_PERIOD;
        }
        String value = environment.get(LEGACY_STATE_MIGRATION_GRACE_HOURS_KEY);
        if (value == null || value.isBlank()) {
            return DEFAULT_LEGACY_STATE_MIGRATION_GRACE_PERIOD;
        }
        try {
            long hours = Long.parseLong(value.trim());
            if (hours < 0) {
                LOGGER.warn("Ignoring negative {} value '{}'; using {} hours",
                        LEGACY_STATE_MIGRATION_GRACE_HOURS_KEY, value,
                        DEFAULT_LEGACY_STATE_MIGRATION_GRACE_PERIOD.toHours());
                return DEFAULT_LEGACY_STATE_MIGRATION_GRACE_PERIOD;
            }
            return Duration.ofHours(hours);
        } catch (NumberFormatException exception) {
            LOGGER.warn("Invalid {} value '{}'; using {} hours",
                    LEGACY_STATE_MIGRATION_GRACE_HOURS_KEY, value,
                    DEFAULT_LEGACY_STATE_MIGRATION_GRACE_PERIOD.toHours());
            return DEFAULT_LEGACY_STATE_MIGRATION_GRACE_PERIOD;
        }
    }

    private boolean hasMargeSession(Map<String, String> state) {
        if (state == null || state.isEmpty()) {
            return false;
        }
        return blankToNull(state.get(MARGE_AUTH_TOKEN_KEY)) != null
                && blankToNull(state.get(MARGE_ACCOUNT_ID_KEY)) != null;
    }

    private String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }

    @Override
    public void close() {
        LOGGER.debug("Shutting down NativeBridgeService executor");
        executor.shutdownNow();
        runtimeStates.clear();
        queues.clear();
        runtimeClientLastSeen.clear();
        stateWriteLocks.clear();
    }

    private record MigrationWindow(Instant startedAt, Instant expiresAt) {
    }
}
