package com.lan4jn.file.storage.fs;

import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageRequestException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Validates raw names before resolution and checks each existing component without following links. */
public final class RawFsPaths {
    private static final Pattern DOS_DEVICE = Pattern.compile(
            "(?:CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|COM[0-9¹²³]|LPT[0-9¹²³])(?:\\..*)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DOS_SHORT_ALIAS = Pattern.compile("[^.]+~[0-9]+(?:\\..*)?");
    private static final Pattern ID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private final Path root;

    RawFsPaths(Path root) {
        this.root = root;
    }

    public static boolean validZone(String name) {
        return validComponent(name) && !name.startsWith(".") && !name.contains("..");
    }

    public static boolean validFileKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        for (String part : key.split("/", -1)) {
            if (!validComponent(part)) {
                return false;
            }
        }
        return true;
    }

    static boolean validComponent(String name) {
        if (name == null || name.isBlank() || name.endsWith(".") || name.endsWith(" ")
                || DOS_DEVICE.matcher(name).matches() || DOS_SHORT_ALIAS.matcher(name).matches()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isISOControl(c) || "/\\:<>\"|?*".indexOf(c) >= 0) {
                return false;
            }
        }
        // Win32 can recognize device names even with a space immediately before their extension.
        int dot = name.indexOf('.');
        return dot < 0 || !DOS_DEVICE.matcher(name.substring(0, dot).stripTrailing()).matches();
    }

    static boolean validId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    static void requireId(String id) {
        if (!validId(id)) {
            throw new StorageException("无效的原始目录存储 ID");
        }
    }

    Path zone(String name) {
        if (!validZone(name)) {
            throw new StorageException("无效的存储区名称");
        }
        return resolve(root, name);
    }

    Path key(Path zone, String key) {
        if (key == null || key.isEmpty()) {
            throw new StorageRequestException("无效的对象路径");
        }
        String name = key.endsWith("/") ? key.substring(0, key.length() - 1) : key;
        Path result = zone;
        for (String part : name.split("/", -1)) {
            if (!validComponent(part)) {
                throw new StorageRequestException("无效的对象路径");
            }
            result = resolve(result, part);
        }
        return result;
    }

    private static Path resolve(Path parent, String name) {
        try {
            return parent.resolve(name);
        } catch (InvalidPathException e) {
            throw new StorageRequestException("无效的原始目录路径", e);
        }
    }

    BasicFileAttributes attributes(Path path) throws IOException {
        requireInside(path);
        BasicFileAttributes result = inspect(root, false);
        if (result == null || !result.isDirectory()) {
            throw new StorageException("原始目录存储根目录不可用");
        }
        for (Path current = root; !current.equals(path); ) {
            if (result == null) {
                return null;
            }
            if (!result.isDirectory()) {
                throw new StorageRequestException("对象的父路径不是目录: " + current);
            }
            current = current.resolve(path.getName(current.getNameCount()));
            result = inspect(current, true);
        }
        return result;
    }

    void ensureDirectories(Path path) throws IOException {
        requireInside(path);
        for (Path current = root; ; current = current.resolve(path.getName(current.getNameCount()))) {
            ensureDirectory(current, !current.equals(root));
            if (current.equals(path)) {
                return;
            }
        }
    }

    void initializeRoot(boolean readOnly) throws IOException {
        Path current = root.getRoot();
        for (Path name : root) {
            current = current.resolve(name);
            if (readOnly) {
                BasicFileAttributes attributes = inspect(current, false);
                if (attributes == null || !attributes.isDirectory()) {
                    throw new StorageException("原始存储根目录不存在或不是目录: " + current);
                }
            } else {
                ensureDirectory(current, false);
            }
        }
    }

    private static void ensureDirectory(Path path, boolean canonicalName) throws IOException {
        BasicFileAttributes attributes = inspect(path, canonicalName);
        if (attributes == null) {
            Files.createDirectory(path);
            attributes = inspect(path, canonicalName);
        }
        if (attributes == null || !attributes.isDirectory()) {
            throw new StorageException("存储路径不是目录: " + path);
        }
    }

    private void requireInside(Path path) {
        if (!path.startsWith(root) || !path.equals(path.normalize())) {
            throw new StorageException("路径超出原始存储根目录");
        }
    }

    // On Windows, a directory junction may be exposed as neither a symbolic link nor isOther().
    // A real path mismatch detects junctions and other aliases on top of the NOFOLLOW check.
    private static BasicFileAttributes inspect(Path path, boolean canonicalName) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException e) {
            return null;
        }
        if (attributes.isSymbolicLink() || attributes.isOther()) {
            throw new UnsafePathException(path);
        }
        try {
            Path real = path.toRealPath();
            if (!path.equals(real) || (canonicalName && !path.getFileName().toString().equals(real.getFileName().toString()))) {
                throw new UnsafePathException(path);
            }
        } catch (NoSuchFileException e) {
            // The lexical entry exists (e.g. a dangling junction) but its real target does not.
            throw new UnsafePathException(path);
        }
        return attributes;
    }

    List<Path> children(Path directory) throws IOException {
        BasicFileAttributes attributes = attributes(directory);
        if (attributes == null) {
            return List.of();
        }
        if (!attributes.isDirectory()) {
            throw new StorageException("存储路径不是目录: " + directory);
        }
        try (var entries = Files.newDirectoryStream(directory)) {
            List<Path> children = new ArrayList<>();
            for (Path entry : entries) {
                children.add(entry);
            }
            return children;
        }
    }

    static final class UnsafePathException extends StorageRequestException {
        UnsafePathException(Path path) {
            super("拒绝访问链接或文件系统别名: " + path);
        }
    }
}
