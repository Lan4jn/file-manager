package com.lan4jn.file.agent;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Lists directories visible to the Agent process; never opens or reads regular files. */
public final class HostFilesystemBrowser {
    private static final List<String> MOUNT_ROOTS = List.of("/mnt", "/media", "/data", "/srv", "/run/media");
    private static final Comparator<Entry> BY_NAME = Comparator.comparing(Entry::name, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(Entry::name);

    public Listing browse(String path) {
        List<Entry> rootEntries = roots();
        List<String> rootPaths = rootEntries.stream().map(Entry::path).toList();
        if (path == null || path.isBlank()) {
            return new Listing(null, null, rootPaths, rootEntries);
        }
        try {
            Path current = Path.of(path).toRealPath();
            if (!Files.isDirectory(current)) {
                throw new IllegalArgumentException("指定路径不是目录");
            }
            List<Entry> entries = new ArrayList<>();
            try (var children = Files.newDirectoryStream(current)) {
                for (Path child : children) {
                    Entry entry = entry(child, false);
                    if (entry != null) {
                        entries.add(entry);
                    }
                }
            }
            Path parent = current.getParent();
            return new Listing(current.toString(), parent == null ? null : parent.toString(), rootPaths,
                    entries.stream().sorted(BY_NAME).toList());
        } catch (IOException | SecurityException | DirectoryIteratorException e) {
            throw new IllegalArgumentException("目录不存在或 Agent 无权浏览此目录");
        }
    }

    private List<Entry> roots() {
        Map<String, Entry> entries = new LinkedHashMap<>();
        File[] roots = File.listRoots();
        if (roots != null) {
            for (File root : roots) {
                addRoot(entries, root.toPath(), true);
            }
        }
        if (File.separatorChar == '/') {
            MOUNT_ROOTS.forEach(path -> addRoot(entries, Path.of(path), false));
        }
        return entries.values().stream().sorted(BY_NAME).toList();
    }

    private void addRoot(Map<String, Entry> entries, Path path, boolean declaredRoot) {
        Entry entry = entry(path, declaredRoot);
        if (entry != null) {
            entries.putIfAbsent(entry.path(), entry);
        }
    }

    private Entry entry(Path path, boolean declaredRoot) {
        try {
            if (!declaredRoot && !Files.isDirectory(path)) {
                return null;
            }
            Path fileName = path.getFileName();
            String name = fileName == null ? path.toString() : fileName.toString();
            return new Entry(name, path.toString(), Files.isReadable(path), Files.isWritable(path),
                    !declaredRoot && Files.isHidden(path));
        } catch (IOException | SecurityException e) {
            return null;
        }
    }

    public record Listing(String currentPath, String parentPath, List<String> roots, List<Entry> entries) {
    }

    public record Entry(String name, String path, boolean readable, boolean writable, boolean hidden) {
    }
}
