package com.lan4jn.file.utils;

import com.sun.security.auth.module.NTSystem;
import com.sun.security.auth.module.UnixSystem;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** Same-directory atomic publication for files containing local credentials. */
public final class PrivateFileSupport {
    private static final Set<PosixFilePermission> PRIVATE = PosixFilePermissions.fromString("rw-------");
    private static final Set<PosixFilePermission> PRIVATE_READ_ONLY = PosixFilePermissions.fromString("r--------");

    private PrivateFileSupport() {
    }

    public static Path prepareTarget(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        if (absolute.getFileName() == null || absolute.getParent() == null) {
            throw new IOException("凭据路径必须指向文件");
        }
        Path directory = Files.createDirectories(absolute.getParent()).toRealPath();
        if (isPosix(directory)) {
            var permissions = Files.getPosixFilePermissions(directory);
            if (permissions.contains(PosixFilePermission.GROUP_WRITE) || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                throw new IOException("凭据文件目录不能允许其他用户写入");
            }
        }
        return directory.resolve(absolute.getFileName());
    }

    /** Keep the empty anchor across restarts so every process locks the same file identity. */
    public static FileChannel openLockAnchor(Path target) throws IOException {
        Path lockPath = target.resolveSibling(target.getFileName() + ".lock");
        var options = Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        return isPosix(target.getParent()) ? FileChannel.open(lockPath, options, PosixFilePermissions.asFileAttribute(PRIVATE))
                : FileChannel.open(lockPath, options);
    }

    public static void writeAtomically(Path target, byte[] secret) throws IOException {
        Path directory = target.getParent();
        boolean posix = isPosix(directory);
        Path staged = posix ? Files.createTempFile(directory, ".private-", ".tmp", PosixFilePermissions.asFileAttribute(PRIVATE))
                : Files.createTempFile(directory, ".private-", ".tmp");
        try {
            List<AclEntry> acl = posix ? List.of() : restrictWindowsAcl(staged);
            // The staged file has no secret until permissions are secured. Readers never see a partial file.
            checkWrittenPermissions(staged, posix, acl);
            Files.write(staged, secret, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS);
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try {
                checkWrittenPermissions(target, posix, acl);
            } catch (IOException e) {
                Files.deleteIfExists(target);
                throw e;
            }
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    public static void requirePrivateFile(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("凭据路径不是普通文件");
        }
        boolean restricted;
        if (isPosix(path)) {
            var attributes = Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
                    .readAttributes();
            var user = path.getFileSystem().getUserPrincipalLookupService()
                    .lookupPrincipalByName(new UnixSystem().getUsername());
            restricted = attributes.owner().equals(user)
                    && (attributes.permissions().equals(PRIVATE) || attributes.permissions().equals(PRIVATE_READ_ONLY));
        } else {
            restricted = aclView(path).getAcl().equals(windowsOwnerAcl(path));
        }
        if (!restricted) {
            throw new IOException("凭据文件必须限制为当前用户专属访问");
        }
    }

    public static byte[] read(Path path, int limit) throws IOException {
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            return input.readNBytes(limit);
        }
    }

    private static boolean isPosix(Path path) {
        return Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS) != null;
    }

    private static void checkWrittenPermissions(Path file, boolean posix, List<AclEntry> acl) throws IOException {
        if (!(posix ? Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS).equals(PRIVATE)
                : aclView(file).getAcl().equals(acl))) {
            throw new IOException("凭据文件未保留当前用户专属权限");
        }
    }

    private static List<AclEntry> restrictWindowsAcl(Path path) throws IOException {
        List<AclEntry> ownerOnly = windowsOwnerAcl(path);
        aclView(path).setAcl(ownerOnly);
        return ownerOnly;
    }

    private static List<AclEntry> windowsOwnerAcl(Path path) throws IOException {
        NTSystem identity = new NTSystem();
        String account = identity.getDomain() + "\\" + identity.getName();
        var currentUser = path.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(account);
        return List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(currentUser)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build());
    }

    private static AclFileAttributeView aclView(Path path) throws IOException {
        var view = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) {
            throw new IOException("文件系统不支持受限的凭据文件权限");
        }
        return view;
    }
}
