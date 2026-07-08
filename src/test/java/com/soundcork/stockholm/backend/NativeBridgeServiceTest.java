package com.soundcork.stockholm.backend;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class NativeBridgeServiceTest {
    @TempDir
    Path tempDir;

    @Test
    void envMargeSessionPopulatesEmptyNativeState() throws IOException {
        Path stateFile = tempDir.resolve("native-state.json");

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of(
                "margeAuthToken", "token-from-env",
                "margeAccountID", "1234567"))) {
            assertEquals("token-from-env", bridgeService.getStateValue("margeAuthToken"));
            assertEquals("1234567", bridgeService.getStateValue("margeAccountID"));
        }

        Map<String, Object> persisted = SimpleJson.asObject(SimpleJson.parse(Files.readString(stateFile, StandardCharsets.UTF_8)));
        assertEquals("token-from-env", persisted.get("margeAuthToken"));
        assertEquals("1234567", persisted.get("margeAccountID"));
    }

    @Test
    void envMargeSessionOverridesPersistedNativeState() throws IOException {
        Path stateFile = tempDir.resolve("native-state.json");
        Files.writeString(stateFile, """
                {"margeAuthToken":"old-token","margeAccountID":"7654321"}
                """, StandardCharsets.UTF_8);

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of(
                "MARGE_AUTH_TOKEN", "token-from-alias",
                "MARGE_ACCOUNT_ID", "2345678"))) {
            assertEquals("token-from-alias", bridgeService.getStateValue("margeAuthToken"));
            assertEquals("2345678", bridgeService.getStateValue("margeAccountID"));
        }
    }

    @Test
    void absentEnvPreservesPersistedNativeState() throws IOException {
        Path stateFile = tempDir.resolve("native-state.json");
        Files.writeString(stateFile, """
                {"margeAuthToken":"persisted-token","margeAccountID":"3456789"}
                """, StandardCharsets.UTF_8);

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            assertEquals("persisted-token", bridgeService.getStateValue("margeAuthToken"));
            assertEquals("3456789", bridgeService.getStateValue("margeAccountID"));
        }
    }

    @Test
    void getDataReturnsEnvSeededMargeValues() {
        Path stateFile = tempDir.resolve("native-state.json");

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of(
                "margeAuthToken", "token-for-get-data",
                "margeAccountID", "4567890"))) {
            bridgeService.handleAppSend(null, """
                    {"method":"getData","params":{"name":"margeAuthToken"},"id":7}
                    """);

            Map<String, Object> wrapper = SimpleJson.asObject(SimpleJson.parse(bridgeService.runQueue(null)));
            @SuppressWarnings("unchecked")
            List<Object> messages = (List<Object>) wrapper.get("messages");
            Map<String, Object> message = SimpleJson.asObject(messages.get(0));

            assertEquals("token-for-get-data", message.get("result"));
            assertEquals(Long.valueOf(7), message.get("id"));
        }
    }

    @Test
    void exactEnvNamesTakePrecedenceOverAliases() {
        Path stateFile = tempDir.resolve("native-state.json");

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of(
                "margeAuthToken", "exact-token",
                "MARGE_AUTH_TOKEN", "alias-token",
                "margeAccountID", "5678901",
                "MARGE_ACCOUNT_ID", "6789012"))) {
            assertEquals("exact-token", bridgeService.getStateValue("margeAuthToken"));
            assertEquals("5678901", bridgeService.getStateValue("margeAccountID"));
        }
    }

    @Test
    void setDataIsScopedByClient() {
        Path stateFile = tempDir.resolve("native-state.json");

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            bridgeService.handleAppSend("client-a", """
                    {"method":"setData","params":{"name":"margeAccountID","value":"account-a"},"id":1}
                    """);
            bridgeService.handleAppSend("client-b", """
                    {"method":"setData","params":{"name":"margeAccountID","value":"account-b"},"id":2}
                    """);

            assertEquals("account-a", bridgeService.getStateValue("client-a", "margeAccountID"));
            assertEquals("account-b", bridgeService.getStateValue("client-b", "margeAccountID"));
        }
    }

    @Test
    void clientStatePersistsSeparatelyFromDefaultState() {
        Path stateFile = tempDir.resolve("native-state.json");

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            bridgeService.putStateValue("margeAccountID", "default-account");
            bridgeService.putStateValue("client-a", "margeAccountID", "account-a");
        }

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            assertEquals("default-account", bridgeService.getStateValue("margeAccountID"));
            assertEquals("account-a", bridgeService.getStateValue("client-a", "margeAccountID"));
        }
    }

    @Test
    void windowsShareBrowserStateButUseIndependentQueues() {
        Path stateFile = tempDir.resolve("native-state.json");

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            bridgeService.handleAppSend("browser-a", "window-a", """
                    {"method":"setData","params":{"name":"margeAccountID","value":"account-a"},"id":1}
                    """);
            bridgeService.handleAppSend("browser-a", "window-b", """
                    {"method":"getData","params":{"name":"margeAccountID"},"id":2}
                    """);

            assertNull(queueMessages(bridgeService, "window-a"));
            List<Object> windowBMessages = queueMessages(bridgeService, "window-b");
            Map<String, Object> response = SimpleJson.asObject(windowBMessages.get(0));
            assertEquals("account-a", response.get("result"));
            assertEquals(Long.valueOf(2), response.get("id"));
        }
    }

    @Test
    void browsersKeepIndependentPersistentAccounts() {
        Path stateFile = tempDir.resolve("native-state.json");

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            bridgeService.handleAppSend("browser-a", "window-a", """
                    {"method":"setData","params":{"name":"margeAccountID","value":"account-a"},"id":1}
                    """);
            bridgeService.handleAppSend("browser-b", "window-b", """
                    {"method":"setData","params":{"name":"margeAccountID","value":"account-b"},"id":2}
                    """);
        }

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            assertEquals("account-a", bridgeService.getStateValue("browser-a", "margeAccountID"));
            assertEquals("account-b", bridgeService.getStateValue("browser-b", "margeAccountID"));
        }
    }

    @Test
    void volatileUiStateIsPerWindowAndDoesNotPersist() {
        Path stateFile = tempDir.resolve("native-state.json");

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            bridgeService.handleAppSend("browser-a", "window-a", """
                    {"method":"setData","params":{"name":"selectedDevice","value":"speaker-a"},"id":1}
                    """);

            assertEquals("speaker-a", bridgeService.getNativeStateValue("browser-a", "window-a", "selectedDevice"));
            assertEquals("", bridgeService.getNativeStateValue("browser-a", "window-b", "selectedDevice"));
            assertNull(bridgeService.getStateValue("browser-a", "selectedDevice"));
        }

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            assertEquals("", bridgeService.getNativeStateValue("browser-a", "window-a", "selectedDevice"));
        }
    }

    @Test
    void singleStateModePreservesLegacyUiStatePersistence() {
        Path stateFile = tempDir.resolve("native-state.json");
        Map<String, String> environment = Map.of("STOCKHOLM_CLIENT_STATE_MODE", "single");

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, environment)) {
            bridgeService.handleAppSend("default", "window-a", """
                    {"method":"setData","params":{"name":"selectedDevice","value":"speaker-a"},"id":1}
                    """);
        }

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, environment)) {
            assertEquals("speaker-a", bridgeService.getStateValue("selectedDevice"));
            assertEquals("speaker-a", bridgeService.getNativeStateValue("default", "window-b", "selectedDevice"));
        }
    }

    @Test
    void staleRuntimeClientsAreDiscarded() {
        Path stateFile = tempDir.resolve("native-state.json");

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            bridgeService.handleAppSend("browser-a", "window-a", """
                    {"method":"setData","params":{"name":"selectedDevice","value":"speaker-a"},"id":1}
                    """);
            bridgeService.cleanupRuntimeClients(Instant.now().plusSeconds(1));

            assertEquals("", bridgeService.getNativeStateValue("browser-a", "window-a", "selectedDevice"));
        }
    }

    @Test
    void defaultStateMigratesToMultipleNewClientsDuringGracePeriod() throws IOException {
        Path stateFile = tempDir.resolve("native-state.json");
        Files.writeString(stateFile, """
                {"margeAuthToken":"legacy-token","margeAccountID":"1234567"}
                """, StandardCharsets.UTF_8);

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            assertEquals("legacy-token", bridgeService.getStateValue("client-a", "margeAuthToken"));
            assertEquals("1234567", bridgeService.getStateValue("client-a", "margeAccountID"));
            assertEquals("legacy-token", bridgeService.getStateValue("client-b", "margeAuthToken"));
            assertEquals("1234567", bridgeService.getStateValue("client-b", "margeAccountID"));
        }

        assertTrue(Files.exists(tempDir.resolve("clients").resolve(".default-state-migrated")));
        assertTrue(Files.exists(tempDir.resolve("clients").resolve(".default-state-migration-window.json")));
    }

    @Test
    void legacyMigrationFiltersVolatileUiState() throws IOException {
        Path stateFile = tempDir.resolve("native-state.json");
        Files.writeString(stateFile, """
                {
                  "margeAuthToken":"legacy-token",
                  "margeAccountID":"1234567",
                  "selectedDevice":"stale-speaker",
                  "devicesCache":"<devices/>"
                }
                """, StandardCharsets.UTF_8);

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            assertEquals("1234567", bridgeService.getStateValue("browser-a", "margeAccountID"));
            assertNull(bridgeService.getStateValue("browser-a", "selectedDevice"));
            assertEquals("", bridgeService.getNativeStateValue("browser-a", "window-a", "selectedDevice"));
        }

        Path migratedState;
        try (var files = Files.list(tempDir.resolve("clients"))) {
            migratedState = files
                    .filter(path -> path.getFileName().toString().startsWith("client-"))
                    .findFirst()
                    .orElseThrow();
        }
        Map<String, Object> persisted = SimpleJson.asObject(
                SimpleJson.parse(Files.readString(migratedState, StandardCharsets.UTF_8)));
        assertTrue(!persisted.containsKey("selectedDevice"));
        assertTrue(!persisted.containsKey("devicesCache"));
    }

    @Test
    void persistedStateUsesOwnerOnlyPermissionsWhenSupported() throws IOException {
        Path stateFile = tempDir.resolve("native-state.json");

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            bridgeService.putStateValue("margeAccountID", "1234567");
        }

        try {
            assertEquals(
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(stateFile));
        } catch (UnsupportedOperationException ignored) {
        }
    }

    @Test
    void defaultStateDoesNotMigrateAfterGracePeriodExpires() throws IOException {
        Path stateFile = tempDir.resolve("native-state.json");
        Path clientsDirectory = tempDir.resolve("clients");
        Files.createDirectories(clientsDirectory);
        Files.writeString(stateFile, """
                {"margeAuthToken":"legacy-token","margeAccountID":"1234567"}
                """, StandardCharsets.UTF_8);
        Files.writeString(clientsDirectory.resolve(".default-state-migration-window.json"), """
                {"startedAt":"2024-01-01T00:00:00Z","expiresAt":"2024-01-02T00:00:00Z"}
                """, StandardCharsets.UTF_8);

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of())) {
            assertNull(bridgeService.getStateValue("client-a", "margeAuthToken"));
        }
    }

    @Test
    void defaultStateMigrationCanBeDisabledByEnvironment() throws IOException {
        Path stateFile = tempDir.resolve("native-state.json");
        Files.writeString(stateFile, """
                {"margeAuthToken":"legacy-token","margeAccountID":"1234567"}
                """, StandardCharsets.UTF_8);

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of(
                "STOCKHOLM_LEGACY_STATE_MIGRATION_ENABLED", "false"))) {
            assertNull(bridgeService.getStateValue("client-a", "margeAuthToken"));
        }

        assertTrue(!Files.exists(tempDir.resolve("clients").resolve(".default-state-migration-window.json")));
    }

    @Test
    void defaultStateMigrationRequiresExistingLoginInNativeState() {
        Path stateFile = tempDir.resolve("native-state.json");

        try (NativeBridgeService bridgeService = new NativeBridgeService(stateFile, Map.of(
                "MARGE_AUTH_TOKEN", "token-from-env",
                "MARGE_ACCOUNT_ID", "1234567"))) {
            assertNull(bridgeService.getStateValue("client-a", "margeAuthToken"));
        }

        assertTrue(!Files.exists(tempDir.resolve("clients").resolve(".default-state-migration-window.json")));
    }

    @SuppressWarnings("unchecked")
    private List<Object> queueMessages(NativeBridgeService bridgeService, String runtimeClientId) {
        Map<String, Object> wrapper = SimpleJson.asObject(SimpleJson.parse(bridgeService.runQueue(runtimeClientId)));
        return (List<Object>) wrapper.get("messages");
    }
}
