package com.xnfu.mc_dev_bridge.security;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/** Paths below a trusted game directory. Resolution never creates files or directories. */
public final class SafeGamePaths {
    private static final Pattern DEVICE = Pattern.compile(
            "(?i)(?:CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[0-9¹²³]) *(?:\\..*)?");

    private SafeGamePaths() {}

    public static Path resolveSafeGameSubdir(Path gameDir, String relativePath) {
        return resolve(gameDir, relativePath, true);
    }

    public static Path resolveSafeChildFile(Path baseDir, String relativeFile) {
        return resolve(baseDir, relativeFile, false);
    }

    private static Path resolve(Path baseDir, String name, boolean directory) {
        if (name == null || name.isBlank() || name.indexOf(':') >= 0 || name.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Expected a relative path.");
        }
        Path base = baseDir.toAbsolutePath().normalize();
        Path relative = base.getFileSystem().getPath(name.replace('\\', '/'));
        if (relative.getRoot() != null) throw new IllegalArgumentException("Expected a relative path.");
        for (Path part : relative) {
            String s = part.toString();
            if (s.equals(".")) continue;
            if (s.isBlank() || s.endsWith(".") || s.endsWith(" ") || DEVICE.matcher(s).matches()) {
                throw new IllegalArgumentException("Invalid path component.");
            }
        }
        Path target = base.resolve(relative).normalize();
        if (!target.startsWith(base) || target.equals(base)) {
            throw new IllegalArgumentException("Path must be strictly inside the configured directory.");
        }
        try {
            checkPath(base, target, directory, false);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Cannot verify the requested path.", ex);
        }
        return target;
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    // Windows junctions and other reparse points can be directories and also report isOther().
    private static void checkPath(Path root, Path target, boolean directory, boolean createParents) throws IOException {
        Path current = root;
        var parts = root.relativize(target).iterator();
        while (true) {
            boolean isDirectory = directory || parts.hasNext();
            BasicFileAttributes attrs;
            try {
                attrs = attributes(current);
            } catch (NoSuchFileException absent) {
                if (!createParents || !isDirectory) return;
                if (current.equals(root)) throw absent;
                try {
                    Files.createDirectory(current);
                } catch (FileAlreadyExistsException raced) {
                    // Concurrent captures can share a directory. Verify what was created below.
                }
                attrs = attributes(current);
            }
            if (attrs.isSymbolicLink() || attrs.isOther()
                    || !(isDirectory ? attrs.isDirectory() : attrs.isRegularFile())) {
                throw new IllegalArgumentException("Expected ordinary directories and a regular file without links.");
            }
            if (!parts.hasNext()) return;
            current = current.resolve(parts.next());
        }
    }

    @FunctionalInterface
    public interface FileWriter {
        void write(OutputStream output) throws IOException;
    }

    /** Publish a complete PNG or NBT by renaming a fresh sibling, never by truncating an existing file. */
    public static void writeAtomically(Path gameDir, Path target, FileWriter writer, Runnable beforePublish)
            throws IOException {
        Path root = gameDir.toAbsolutePath().normalize();
        String name = target.getFileName().toString().toLowerCase(Locale.ROOT);
        if ((!name.endsWith(".png") && !name.endsWith(".nbt")) || !target.startsWith(root)
                || !target.equals(resolveSafeChildFile(root, root.relativize(target).toString()))) {
            throw new IllegalArgumentException("Expected a PNG or NBT file inside the game directory.");
        }
        checkPath(root, target, false, true);
        Path temp = target.resolveSibling(".bridge-" + UUID.randomUUID() + ".tmp");
        OutputStream file = Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS);
        boolean moved = false;
        try {
            try (var output = new BufferedOutputStream(file)) {
                writer.write(output);
            }
            beforePublish.run();
            checkPath(root, target, false, false);
            checkPath(root, temp, false, false);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            moved = true;
        } finally {
            if (!moved) {
                checkPath(root, temp, false, false);
                Files.deleteIfExists(temp);
            }
        }
    }
}
