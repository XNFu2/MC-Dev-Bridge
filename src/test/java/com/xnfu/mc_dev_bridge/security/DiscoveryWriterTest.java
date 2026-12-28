package com.xnfu.mc_dev_bridge.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class DiscoveryWriterTest {
    @TempDir
    Path tempDir;
    private Path gameDir;
    private DiscoveryWriter writer;

    @BeforeEach
    void setUp() {
        gameDir = tempDir.resolve("game");
        writer = new DiscoveryWriter(gameDir, tempDir.resolve("home"));
    }

    @Test
    void publishesPrivateInstanceAndMetadataOnlyIndexAcrossRotation() throws IOException {
        publish("first-test-value", true);
        assertPrivate(writer.getInstanceFile());
        assertPrivate(writer.getGlobalFile());
        publish("second-test-value", true);
        assertPrivate(writer.getInstanceFile());
        assertPrivate(writer.getGlobalFile());
        JsonObject instance = read(writer.getInstanceFile());
        assertEquals("second-test-value", instance.get("token").getAsString());
        JsonObject index = read(writer.getGlobalFile());
        assertFalse(index.has("token"));
        assertFalse(index.toString().contains("second-test-value"));
        assertEquals(ProcessHandle.current().pid(), index.get("pid").getAsLong());
        assertEquals(gameDir, Path.of(index.get("gameDir").getAsString()));
        assertEquals(writer.getInstanceFile(), Path.of(index.get("discoveryPath").getAsString()));
        assertEquals(instance.get("port"), index.get("port"));
        publish("third-test-value", false);
        assertFalse(Files.exists(writer.getGlobalFile()));
        writer.cleanup();
        assertFalse(Files.exists(writer.getInstanceFile()));
    }

    @Test
    void disabledIndexLeavesExistingRecordsAlone() throws IOException {
        Path index = writer.getGlobalFile();
        Files.createDirectories(index.getParent());
        Files.writeString(index, "existing record");
        publish("test-value", false);
        writer.cleanup();
        assertEquals("existing record", Files.readString(index));
    }

    @Test
    void cleanupPreservesReplacedFilesAndOtherIndexEntries() throws IOException {
        Path index = writer.getGlobalFile();
        Files.createDirectories(index.getParent());
        Path other = Files.writeString(index.resolveSibling("999999999.json"), "other record");
        publish("test-value", true);
        Files.writeString(writer.getInstanceFile(), "new record");
        Files.writeString(index, "new index");
        writer.cleanup();
        assertEquals("new record", Files.readString(writer.getInstanceFile()));
        assertEquals("new index", Files.readString(index));
        assertEquals("other record", Files.readString(other));
    }

    @Test
    void instanceFailureIsReportedAndTemporaryFileRemoved() throws IOException {
        Path target = Files.createDirectories(writer.getInstanceFile());
        assertThrows(IllegalStateException.class, () -> publish("test-value", true));
        writer.cleanup();
        assertTrue(Files.isDirectory(target));
        assertFalse(Files.exists(writer.getGlobalFile()));
        try (var entries = Files.list(target.getParent())) {
            assertEquals(1, entries.count());
        }
    }

    @Test
    void optionalIndexFailureDoesNotPreventLocalDiscovery() throws IOException {
        Files.createDirectories(writer.getGlobalFile());
        publish("test-value", true);
        assertTrue(Files.isRegularFile(writer.getInstanceFile()));
        writer.cleanup();
        assertTrue(Files.isDirectory(writer.getGlobalFile()));
    }

    private void publish(String value, boolean global) {
        writer.write("0.2.0", "1.21.1", "21.1.268", "CLIENT", gameDir, 25580, value, false, false, global);
    }

    private static JsonObject read(Path path) throws IOException {
        return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
    }

    private static void assertPrivate(Path path) throws IOException {
        if (Files.getFileStore(path).supportsFileAttributeView(PosixFileAttributeView.class)) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(path));
        } else {
            var entries = Files.getFileAttributeView(path, AclFileAttributeView.class).getAcl();
            assertEquals(1, entries.size());
            var account = ProcessHandle.current().info().user().orElseThrow();
            var caller = path.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(account);
            assertEquals(caller, Files.getOwner(path));
            assertEquals(caller, entries.getFirst().principal());
            assertEquals(AclEntryType.ALLOW, entries.getFirst().type());
        }
    }
}
