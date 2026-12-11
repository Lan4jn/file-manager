package com.lan4jn.file.service;

import com.google.common.io.ByteStreams;
import com.lan4jn.file.dto.TransferArchiveTaskRequest;
import com.lan4jn.file.entity.TransferArchiveTask;
import com.lan4jn.file.model.FileInfo;
import com.lan4jn.file.repository.TransferArchiveTaskRepository;
import com.lan4jn.file.utils.HttpRangeUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class TransferArchiveTaskService {

    private static final Logger log = LoggerFactory.getLogger(TransferArchiveTaskService.class);
    private static final String TASK_TYPE_BATCH = "BATCH";
    private static final String TASK_TYPE_FOLDER = "FOLDER";
    private static final String TASK_TYPE_SHARE = "SHARE";
    private static final String SCENE_FILE = "FILE";
    private static final String SCENE_SHARE = "SHARE";
    private static final String SHARE_TASK_OWNER = "__share__";
    private static final String STATUS_PENDING = "PENDING";
    private static final String STATUS_RUNNING = "RUNNING";
    private static final String STATUS_COMPLETED = "COMPLETED";
    private static final String STATUS_FAILED = "FAILED";
    private static final List<String> ACTIVE_ARCHIVE_STATUSES = List.of(STATUS_PENDING, STATUS_RUNNING, STATUS_COMPLETED);
    private static final String STAGE_QUEUED = "QUEUED";
    private static final String STAGE_ARCHIVING = "ARCHIVING";
    private static final String STAGE_READY = "READY";
    private static final String STAGE_FAILED = "FAILED";

    private final TransferArchiveTaskRepository repository;
    private final FileService fileService;
    private final ConfigService configService;
    private final ShareService shareService;
    private final Path archiveBaseDir;
    private final Object archiveFilesLock = new Object();
    private final Set<Path> archivesInProgress = new HashSet<>();
    private final ConcurrentMap<Long, ShareArchivePlan> shareArchivePlans = new ConcurrentHashMap<>();
    private final AtomicBoolean archiveRunnerActive = new AtomicBoolean(false);

    public TransferArchiveTaskService(TransferArchiveTaskRepository repository,
                                      FileService fileService,
                                      ConfigService configService,
                                      ShareService shareService,
                                      @Value("${transfer.archive.base-dir:data/transfer-archives}") String archiveBaseDir) {
        this.repository = repository;
        this.fileService = fileService;
        this.configService = configService;
        this.shareService = shareService;
        this.archiveBaseDir = Path.of(requireText(archiveBaseDir, "archiveBaseDir")).toAbsolutePath().normalize();
        if (this.archiveBaseDir.getParent() == null) {
            throw new IllegalArgumentException("归档目录不能是文件系统根目录");
        }
    }

    @Transactional
    public Long createTask(String username, TransferArchiveTaskRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请求不能为空");
        }
        String scene = normalizeUpper(request.getScene(), SCENE_FILE);
        if (SCENE_SHARE.equals(scene)) {
            return createShareArchiveTask(request.getShareCode(), request.getPassword());
        }

        String taskType = normalizeUpper(request.getTaskType(), "");
        if (TASK_TYPE_BATCH.equals(taskType)) {
            return createBatchArchiveTask(username, request.getBucket(), requireTextList(request.getObjectNames(), "objectNames"));
        }
        if (TASK_TYPE_FOLDER.equals(taskType)) {
            return createFolderArchiveTask(username, request.getBucket(), requireText(request.getObjectName(), "objectName"));
        }
        throw new IllegalArgumentException("不支持的归档任务类型");
    }

    @Transactional
    public Long createBatchArchiveTask(String username, String bucket, List<String> objectNames) {
        List<String> normalizedObjectNames = requireTextList(objectNames, "objectNames");
        String resolvedBucket = resolveBucket(bucket);
        List<FileInfo> files = fileService.resolveBatchArchiveEntries(normalizedObjectNames, resolvedBucket);
        if (files.isEmpty()) {
            throw new IllegalArgumentException("未找到可归档的文件");
        }
        TransferArchiveTask task = new TransferArchiveTask();
        long now = System.currentTimeMillis();
        task.setTaskType(TASK_TYPE_BATCH);
        task.setScene(SCENE_FILE);
        task.setStatus(STATUS_PENDING);
        task.setStage(STAGE_QUEUED);
        task.setOwnerUsername(requireText(username, "username"));
        task.setBucketName(resolvedBucket);
        task.setSourceDescriptor(String.join("\n", normalizedObjectNames));
        task.setFileCountTotal(files.size());
        task.setFileCountProcessed(0);
        task.setBytesWritten(0L);
        task.setArchiveFileName("batch-download-" + files.size() + ".zip");
        task.setCreateTime(now);
        return repository.save(task).getId();
    }

    @Transactional
    public Long createFolderArchiveTask(String username, String bucket, String objectName) {
        String normalizedObjectName = requireText(objectName, "objectName");
        String resolvedBucket = resolveBucket(bucket);
        List<FileInfo> files = fileService.resolveFolderArchiveEntries(normalizedObjectName, resolvedBucket);
        if (files.isEmpty()) {
            throw new IllegalArgumentException("目录下没有可归档的文件");
        }
        TransferArchiveTask task = new TransferArchiveTask();
        long now = System.currentTimeMillis();
        task.setTaskType(TASK_TYPE_FOLDER);
        task.setScene(SCENE_FILE);
        task.setStatus(STATUS_PENDING);
        task.setStage(STAGE_QUEUED);
        task.setOwnerUsername(requireText(username, "username"));
        task.setBucketName(resolvedBucket);
        task.setSourceDescriptor(normalizedObjectName);
        task.setFileCountTotal(files.size());
        task.setFileCountProcessed(0);
        task.setBytesWritten(0L);
        task.setArchiveFileName(buildFolderArchiveName(normalizedObjectName));
        task.setCreateTime(now);
        return repository.save(task).getId();
    }

    @Transactional
    public Long createShareArchiveTask(String shareCode, String password) {
        ShareArchivePlan plan = requireShareService().prepareShareArchive(
                requireText(shareCode, "shareCode"),
                nullableText(password)
        );
        TransferArchiveTask task = new TransferArchiveTask();
        long now = System.currentTimeMillis();
        task.setTaskType(TASK_TYPE_SHARE);
        task.setScene(SCENE_SHARE);
        task.setStatus(STATUS_PENDING);
        task.setStage(STAGE_QUEUED);
        task.setOwnerUsername(SHARE_TASK_OWNER);
        task.setBucketName(plan.getShareLink().getBucket());
        task.setSourceDescriptor(buildShareSourceDescriptor(plan.getShareLink().getObjectName(), nullableText(password)));
        task.setShareCode(plan.getShareLink().getShareCode());
        task.setFileCountTotal(plan.getEntries().size());
        task.setFileCountProcessed(0);
        task.setBytesWritten(0L);
        task.setArchiveFileName(requireShareService().getShareArchiveName(
                plan.getShareLink().getShareCode(),
                nullableText(password)
        ));
        task.setCreateTime(now);
        TransferArchiveTask saved = repository.save(task);
        shareArchivePlans.put(saved.getId(), plan);
        return saved.getId();
    }

    @Transactional(readOnly = true)
    public TransferArchiveTask getTask(Long taskId, String username) {
        if (taskId == null) {
            throw new IllegalArgumentException("taskId不能为空");
        }
        return repository.findByIdAndOwnerUsername(taskId, requireText(username, "username"))
                .orElseThrow(() -> new IllegalArgumentException("归档任务不存在"));
    }

    @Transactional(readOnly = true)
    public TransferArchiveTask getShareTask(Long taskId, String shareCode, String password) {
        String resolvedShareCode = requireText(shareCode, "shareCode");
        requireShareService().peekShareInfo(resolvedShareCode, nullableText(password));
        TransferArchiveTask task = repository.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("归档任务不存在"));
        if (!SCENE_SHARE.equals(normalizeUpper(task.getScene(), SCENE_FILE))
                || !resolvedShareCode.equals(task.getShareCode())) {
            throw new IllegalArgumentException("归档任务不存在");
        }
        return task;
    }

    public synchronized void runPendingTasks() {
        while (true) {
            List<TransferArchiveTask> pendingTasks = repository.findByStatusOrderByCreateTimeAsc(STATUS_PENDING);
            if (pendingTasks.isEmpty()) {
                return;
            }
            int maxConcurrent = configService.getArchiveTaskMaxConcurrent();
            int limit = Math.min(pendingTasks.size(), Math.max(1, maxConcurrent));
            for (int i = 0; i < limit; i++) {
                runSingleTask(pendingTasks.get(i));
            }
        }
    }

    public void triggerPendingTasksAsync() {
        if (!archiveRunnerActive.compareAndSet(false, true)) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                runPendingTasks();
            } finally {
                archiveRunnerActive.set(false);
                if (!repository.findByStatusOrderByCreateTimeAsc(STATUS_PENDING).isEmpty()) {
                    triggerPendingTasksAsync();
                }
            }
        });
    }

    @Scheduled(fixedDelayString = "${transfer.archive.cleanup-interval-ms:600000}")
    public void cleanupExpiredArchives() {
        // Register writers before opening their ZIP; keep them registered until the completed location is saved.
        synchronized (archiveFilesLock) {
            long now = System.currentTimeMillis();
            try {
                boolean directoryExists = ensureArchiveDirectory(false);
                Set<Path> protectedPaths = new HashSet<>(archivesInProgress);
                for (String location : repository.findUnexpiredArchiveLocations(ACTIVE_ARCHIVE_STATUSES, now)) {
                    Path path = parseArchiveLocation(location);
                    if (path != null) {
                        protectedPaths.add(path.normalize());
                    }
                }
                for (TransferArchiveTask task : repository.findByArchiveLocationIsNotNullAndExpireTimeLessThanEqual(now)) {
                    Path path = safeArchivePath(task.getArchiveLocation());
                    if (path == null) {
                        log.warn("跳过不安全的过期归档路径 taskId={}", task.getId());
                    } else if (!protectedPaths.contains(path) && tryDeleteArchive(path, null)) {
                        repository.clearExpiredArchiveLocation(task.getId(), task.getArchiveLocation(), now);
                    }
                }
                if (directoryExists) {
                    long orphanCutoff = now - configService.getArchiveTaskRetentionMinutes() * 60_000L;
                    try (DirectoryStream<Path> archives = Files.newDirectoryStream(archiveBaseDir)) {
                        for (Path path : archives) {
                            if (isDirectArchivePath(path) && !protectedPaths.contains(path)) {
                                tryDeleteArchive(path, orphanCutoff);
                            }
                        }
                    }
                }
            } catch (IOException | DirectoryIteratorException ex) {
                log.warn("清理归档目录失败 dir={}", archiveBaseDir, ex);
            }
        }
    }

    public ArchiveDownload openArchiveDownload(Long taskId, String username, String shareCode, String password) {
        return openArchiveDownload(taskId, username, shareCode, password, null);
    }

    public ArchiveDownload openArchiveDownload(Long taskId, String username, String shareCode, String password, String rangeHeader) {
        // Resolve access without keeping a database transaction open while waiting for cleanup.
        TransferArchiveTask task = shareCode == null || shareCode.trim().isEmpty()
                ? getTask(taskId, requireText(username, "username"))
                : getShareTask(taskId, shareCode, password);
        synchronized (archiveFilesLock) {
            ensureDownloadable(task);
            Path path = safeArchivePath(task.getArchiveLocation());
            try {
                if (path == null || !ensureArchiveDirectory(false)
                        || !isRegularArchive(Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS))) {
                    throw new IllegalArgumentException("归档文件不存在");
                }
                return openArchiveFile(task.getArchiveFileName(), path, rangeHeader);
            } catch (NoSuchFileException | NotDirectoryException ex) {
                throw new IllegalArgumentException("归档文件不存在", ex);
            } catch (IOException ex) {
                throw new RuntimeException("打开归档文件失败: " + ex.getMessage(), ex);
            }
        }
    }

    private ArchiveDownload openArchiveFile(String fileName, Path path, String rangeHeader) throws IOException {
        SeekableByteChannel channel = Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        try {
            long totalSize = channel.size();
            HttpRangeUtils.ByteRange range;
            try {
                range = HttpRangeUtils.parseSingleRange(rangeHeader, totalSize);
            } catch (IllegalArgumentException ex) {
                throw new UnsatisfiableArchiveRangeException(totalSize, ex);
            }
            if (range == null) {
                return new ArchiveDownload(fileName, totalSize, Channels.newInputStream(channel));
            }
            channel.position(range.getStart());
            return new ArchiveDownload(fileName, range.getLength(),
                    ByteStreams.limit(Channels.newInputStream(channel), range.getLength()), range);
        } catch (IOException | RuntimeException ex) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                ex.addSuppressed(closeFailure);
            }
            throw ex;
        }
    }

    private void runSingleTask(TransferArchiveTask task) {
        task.setStatus(STATUS_RUNNING);
        task.setStage(STAGE_ARCHIVING);
        repository.save(task);

        Path archivePath = null;
        boolean archiveCreated = false;
        try {
            archivePath = prepareArchivePath(task);
            synchronized (archiveFilesLock) {
                archivesInProgress.add(archivePath);
            }
            ensureArchiveDirectory(true);
            try (OutputStream outputStream = Files.newOutputStream(archivePath, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                archiveCreated = true;
                int processedCount = writeArchive(task, outputStream);
                task.setFileCountProcessed(processedCount);
            }

            long now = System.currentTimeMillis();
            task.setStatus(STATUS_COMPLETED);
            task.setStage(STAGE_READY);
            task.setArchiveLocation(archivePath.toString());
            task.setBytesWritten(Files.size(archivePath));
            task.setFinishTime(now);
            task.setExpireTime(now + configService.getArchiveTaskRetentionMinutes() * 60_000L);
            task.setErrorMessage(null);
            repository.save(task);
        } catch (Exception ex) {
            if (archiveCreated) {
                tryDeleteArchive(archivePath, null);
            }
            task.setStatus(STATUS_FAILED);
            task.setStage(STAGE_FAILED);
            task.setArchiveLocation(null);
            task.setFinishTime(System.currentTimeMillis());
            task.setErrorMessage(ex.getMessage());
            repository.save(task);
            log.error("归档任务执行失败 taskId={}", task.getId(), ex);
        } finally {
            if (archivePath != null) {
                synchronized (archiveFilesLock) {
                    archivesInProgress.remove(archivePath);
                }
            }
            if (SCENE_SHARE.equals(normalizeUpper(task.getScene(), SCENE_FILE))) {
                shareArchivePlans.remove(task.getId());
            }
        }
    }

    private int writeArchive(TransferArchiveTask task, OutputStream outputStream) throws Exception {
        if (SCENE_SHARE.equals(normalizeUpper(task.getScene(), SCENE_FILE))) {
            ShareArchivePlan plan = resolveSharePlan(task);
            requireShareService().downloadPreparedShareAsZip(plan, outputStream);
            return plan.getEntries().size();
        }

        List<FileInfo> files = resolveTaskFiles(task);
        fileService.downloadResolvedFilesAsZip(files, task.getBucketName(), outputStream);
        return files.size();
    }

    private List<FileInfo> resolveTaskFiles(TransferArchiveTask task) {
        if (TASK_TYPE_BATCH.equals(task.getTaskType())) {
            return fileService.resolveBatchArchiveEntries(parseDescriptorLines(task.getSourceDescriptor()), task.getBucketName());
        }
        if (TASK_TYPE_FOLDER.equals(task.getTaskType())) {
            return fileService.resolveFolderArchiveEntries(task.getSourceDescriptor(), task.getBucketName());
        }
        throw new IllegalArgumentException("不支持的归档任务类型");
    }

    private ShareArchivePlan resolveSharePlan(TransferArchiveTask task) {
        ShareArchivePlan cachedPlan = shareArchivePlans.get(task.getId());
        if (cachedPlan != null) {
            return cachedPlan;
        }
        return requireShareService().prepareShareArchive(task.getShareCode(), extractSharePassword(task.getSourceDescriptor()));
    }

    private Path prepareArchivePath(TransferArchiveTask task) {
        Path path = archiveBaseDir.resolve(task.getId() + "-" + sanitizeFileName(task.getArchiveFileName()));
        if (!isDirectArchivePath(path)) {
            throw new IllegalArgumentException("归档文件路径不合法");
        }
        return path;
    }

    private Path parseArchiveLocation(String location) {
        if (location == null || location.isBlank()) {
            return null;
        }
        try {
            return Path.of(location).toAbsolutePath();
        } catch (InvalidPathException ex) {
            return null;
        }
    }

    private Path safeArchivePath(String location) {
        Path path = parseArchiveLocation(location);
        if (path == null) {
            return null;
        }
        for (Path part : path) {
            if ("..".equals(part.toString())) {
                return null;
            }
        }
        Path normalized = path.normalize();
        return isDirectArchivePath(normalized) ? normalized : null;
    }

    private boolean isDirectArchivePath(Path path) {
        return archiveBaseDir.equals(path.getParent())
                && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip");
    }

    private static boolean isRegularArchive(BasicFileAttributes attributes) {
        return attributes.isRegularFile() && !attributes.isOther();
    }

    private boolean ensureArchiveDirectory(boolean create) throws IOException {
        Path path = archiveBaseDir.getRoot();
        for (Path part : archiveBaseDir) {
            path = path.resolve(part);
            BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException ex) {
                if (!create) {
                    return false;
                }
                Files.createDirectory(path);
                attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            }
            if (!attributes.isDirectory() || attributes.isOther()) {
                throw new NotDirectoryException(path.toString());
            }
        }
        if (!archiveBaseDir.equals(archiveBaseDir.toRealPath())) {
            throw new NotDirectoryException(archiveBaseDir.toString());
        }
        return true;
    }

    private boolean tryDeleteArchive(Path path, Long olderThan) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!isRegularArchive(attributes)
                    || (olderThan != null && attributes.lastModifiedTime().toMillis() >= olderThan)) {
                return false;
            }
            // The archive root and its parent directories must not be writable by untrusted local users.
            if (ensureArchiveDirectory(false)) {
                Files.deleteIfExists(path);
            }
            return true;
        } catch (NoSuchFileException ex) {
            return true;
        } catch (IOException ex) {
            log.warn("删除归档文件失败 path={}", path, ex);
            return false;
        }
    }

    private String buildFolderArchiveName(String objectName) {
        String normalized = objectName;
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        int lastSlash = normalized.lastIndexOf('/');
        String folderName = lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized;
        if (folderName.isBlank()) {
            folderName = "folder";
        }
        return folderName + ".zip";
    }

    private String sanitizeFileName(String fileName) {
        return fileName.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private String buildShareSourceDescriptor(String objectName, String password) {
        String normalizedObjectName = objectName == null ? "" : objectName;
        String normalizedPassword = password == null ? "" : password;
        return "objectName=" + normalizedObjectName + "\npassword=" + normalizedPassword;
    }

    private String extractSharePassword(String descriptor) {
        if (descriptor == null || descriptor.isBlank()) {
            return null;
        }
        for (String line : descriptor.split("\\n")) {
            if (line.startsWith("password=")) {
                String value = line.substring("password=".length()).trim();
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    private List<String> parseDescriptorLines(String descriptor) {
        List<String> lines = new ArrayList<>();
        if (descriptor == null || descriptor.isBlank()) {
            return lines;
        }
        for (String line : descriptor.split("\\n")) {
            if (!line.isBlank()) {
                lines.add(line.trim());
            }
        }
        return lines;
    }

    private String resolveBucket(String bucket) {
        if (bucket == null || bucket.trim().isEmpty()) {
            return fileService.getDefaultBucket();
        }
        return bucket.trim();
    }

    private String normalizeUpper(String value, String defaultValue) {
        String text = value == null || value.trim().isEmpty() ? defaultValue : value.trim();
        return text.toUpperCase(Locale.ROOT);
    }

    private String requireText(String value, String fieldName) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(fieldName + "不能为空");
        }
        return value.trim();
    }

    private List<String> requireTextList(List<String> values, String fieldName) {
        if (values == null || values.isEmpty()) {
            throw new IllegalArgumentException(fieldName + "不能为空");
        }
        List<String> normalized = new ArrayList<>();
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) {
                normalized.add(value.trim());
            }
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(fieldName + "不能为空");
        }
        return normalized;
    }

    private String nullableText(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        return value.trim();
    }

    private ShareService requireShareService() {
        if (shareService == null) {
            throw new IllegalStateException("分享归档能力未初始化");
        }
        return shareService;
    }

    private void ensureDownloadable(TransferArchiveTask task) {
        if (!STATUS_COMPLETED.equals(task.getStatus()) || !STAGE_READY.equals(task.getStage())) {
            throw new IllegalArgumentException("归档任务尚未完成");
        }
        if (task.getArchiveLocation() == null || task.getArchiveLocation().isBlank()) {
            throw new IllegalArgumentException("归档文件不存在");
        }
        if (task.getExpireTime() != null && task.getExpireTime() <= System.currentTimeMillis()) {
            throw new IllegalArgumentException("归档文件已过期");
        }
    }

    public record ArchiveDownload(String fileName, Long contentLength, InputStream inputStream, HttpRangeUtils.ByteRange range) {
        public ArchiveDownload(String fileName, Long contentLength, InputStream inputStream) {
            this(fileName, contentLength, inputStream, null);
        }
    }

    static final class UnsatisfiableArchiveRangeException extends IllegalArgumentException {
        private final long totalSize;

        UnsatisfiableArchiveRangeException(long totalSize, IllegalArgumentException cause) {
            super(cause.getMessage(), cause);
            this.totalSize = totalSize;
        }

        long getTotalSize() {
            return totalSize;
        }
    }
}
