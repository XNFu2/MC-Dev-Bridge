package com.xnfu.mc_dev_bridge.security;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;

/** Called under the owning DiscoveryWriter's lock. Never modifies permissions on existing files. */
final class PrivateDiscoveryFile {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Set<PosixFilePermission> OWNER_RW = PosixFilePermissions.fromString("rw-------");
    private final Path root;
    private final Path path;
    private Publication published;

    private record Publication(UserPrincipal owner, byte[] bytes) {}

    PrivateDiscoveryFile(Path root, String relativePath) {
        this.root = root.toAbsolutePath().normalize();
        this.path = this.root.resolve(relativePath);
    }

    Path path() {
        return path;
    }

    void publish(String json) throws IOException {
        checkDirectories(true);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        Path temporary = path.resolveSibling("." + path.getFileName() + "." + UUID.randomUUID() + ".tmp");
        FileAttribute<?> permissions = privatePermissions(path.getParent());
        boolean created = false;
        try {
            // Verify the effective permissions before writing any bytes, using the original open handle.
            UserPrincipal owner;
            try (var channel = Files.newByteChannel(temporary, Set.of(StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS), permissions)) {
                created = true;
                owner = verifyPermissions(temporary, permissions);
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
            }
            checkTarget(owner);
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            created = false;
            published = new Publication(owner, bytes);
        } finally {
            if (created) {
                Files.deleteIfExists(temporary);
            }
        }
    }

    void cleanup() {
        if (published == null) {
            return;
        }
        try {
            checkDirectories(false);
            if (isOwnedFile(published.owner()) && matchesPublished()) {
                Files.deleteIfExists(path);
            }
            published = null;
        } catch (NoSuchFileException ignored) {
            published = null;
        } catch (IOException | RuntimeException ex) {
            LOGGER.warn("Failed to clean up discovery file {}: {}", path, ex.getMessage());
        }
    }

    private void checkTarget(UserPrincipal owner) throws IOException {
        try {
            // A previous launch can leave a record behind. Once published, replace only our own record.
            if (!isOwnedFile(owner) || (published != null && !matchesPublished())) {
                throw new IOException("Discovery target is not an owned regular file or has been replaced");
            }
        } catch (NoSuchFileException ignored) {
            // Initial publication or a removed record.
        }
    }

    private boolean isOwnedFile(UserPrincipal owner) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isRegularFile()
                && Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).equals(owner);
    }

    // Windows providers can return null fileKey(). Bound the read and compare our complete publication.
    private boolean matchesPublished() throws IOException {
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] expected = published.bytes();
            return Arrays.equals(expected, input.readNBytes(expected.length + 1));
        }
    }

    private void checkDirectories(boolean create) throws IOException {
        Path directory = root;
        if (create) {
            Files.createDirectories(root);
        }
        for (Path name : root.relativize(path.getParent())) {
            directory = directory.resolve(name);
            if (create) {
                try {
                    Files.createDirectory(directory);
                } catch (FileAlreadyExistsException ignored) {
                    // Check existing components without following links.
                }
            }
            var attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory() || attributes.isOther()) {
                throw new IOException("Expected a plain discovery directory: " + directory);
            }
        }
    }

    private static FileAttribute<?> privatePermissions(Path directory) throws IOException {
        var store = Files.getFileStore(directory);
        if (store.supportsFileAttributeView(PosixFileAttributeView.class)) {
            return PosixFilePermissions.asFileAttribute(OWNER_RW);
        }
        if (!store.supportsFileAttributeView(AclFileAttributeView.class)) {
            throw new IOException("Filesystem cannot enforce private discovery permissions");
        }
        String account = ProcessHandle.current().info().user()
                .orElseThrow(() -> new IOException("Cannot identify the current OS user"));
        var principal = directory.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(account);
        var allowUser = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(principal)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
        return new FileAttribute<List<AclEntry>>() {
            @Override
            public String name() {
                return "acl:acl";
            }

            @Override
            public List<AclEntry> value() {
                return List.of(allowUser);
            }
        };
    }

    private static UserPrincipal verifyPermissions(Path file, FileAttribute<?> requested) throws IOException {
        UserPrincipal owner = Files.getOwner(file, LinkOption.NOFOLLOW_LINKS);
        if (requested.name().equals("acl:acl")) {
            var view = Files.getFileAttributeView(file, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            var acl = view.getAcl();
            if (acl.equals(requested.value()) && owner.equals(acl.getFirst().principal())) {
                return owner;
            }
        } else if (Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS).equals(OWNER_RW)) {
            return owner;
        }
        throw new IOException("Private discovery permissions could not be verified");
    }
}
