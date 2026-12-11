package com.lan4jn.file.service;

import cn.hutool.core.util.StrUtil;
import com.lan4jn.file.common.PageResult;
import com.lan4jn.file.model.FileInfo;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageObjectStat;
import com.lan4jn.file.storage.StorageObjectSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Service
final class FileQueryService {

    private static final Logger log = LoggerFactory.getLogger(FileQueryService.class);

    private final ObjectStorageProvider storageProvider;
    private final FileDomainSupport support;

    @Autowired
    FileQueryService(ObjectStorageProvider storageProvider, FileDomainSupport support) {
        this.storageProvider = storageProvider;
        this.support = support;
    }

    List<FileInfo> listFiles(String folder, String bucket, String defaultBucket, String publicUrl,
                             String sortBy, String order) {
        String resolvedBucket = support.resolveBucket(bucket, defaultBucket);
        String normalizedFolder = support.normalizeFolder(folder);
        try {
            Iterable<StorageObjectSummary> results = storageProvider.listObjects(resolvedBucket, normalizedFolder, false);
            String publicObjectBase = support.publicObjectBase(publicUrl, resolvedBucket);

            List<FileInfo> fileList = new ArrayList<>();
            for (StorageObjectSummary item : results) {
                String objectName = item.objectName();
                if (objectName.equals(normalizedFolder)) {
                    continue;
                }

                boolean isFolder = item.dir() || objectName.endsWith("/");
                if (!isFolder && item.size() == 0 && hasFolderWithSameName(fileList, support.getFileName(objectName))) {
                    continue;
                }

                fileList.add(support.buildFileInfo(item, publicObjectBase, objectName, isFolder));
            }

            sortFiles(fileList, sortBy, order, true);
            return fileList;
        } catch (Exception e) {
            log.error("Failed to list files", e);
            throw new RuntimeException("获取文件列表失败: " + e.getMessage(), e);
        }
    }

    PageResult<FileInfo> listFiles(String folder, String bucket, String defaultBucket, String publicUrl,
                                   String sortBy, String order, int page, int size) {
        boolean folderFirst = (StrUtil.isBlank(sortBy) || "name".equalsIgnoreCase(sortBy))
                && !"desc".equalsIgnoreCase(order);
        return listFiles(folder, bucket, defaultBucket, publicUrl, sortBy, order, folderFirst, page, size);
    }

    PageResult<FileInfo> listFiles(String folder, String bucket, String defaultBucket, String publicUrl,
                                   String sortBy, String order, boolean folderFirst, int page, int size) {
        int normalizedPage = page < 1 ? 1 : page;
        int normalizedSize = size > 0 ? size : 10;
        String resolvedBucket = support.resolveBucket(bucket, defaultBucket);
        String normalizedFolder = support.normalizeFolder(folder);

        try {
            Iterable<StorageObjectSummary> results = storageProvider.listObjects(resolvedBucket, normalizedFolder, false);
            String publicObjectBase = support.publicObjectBase(publicUrl, resolvedBucket);
            List<FileInfo> fileList = new ArrayList<>();

            for (StorageObjectSummary item : results) {
                String objectName = item.objectName();
                if (objectName.equals(normalizedFolder)) {
                    continue;
                }

                boolean isFolder = item.dir() || objectName.endsWith("/");
                if (!isFolder && item.size() == 0 && hasFolderWithSameName(fileList, support.getFileName(objectName))) {
                    continue;
                }

                fileList.add(support.buildFileInfo(item, publicObjectBase, objectName, isFolder));
            }

            sortFiles(fileList, sortBy, order, folderFirst);

            int fromIndex = Math.min((normalizedPage - 1) * normalizedSize, fileList.size());
            int toIndex = Math.min(fromIndex + normalizedSize, fileList.size());
            List<FileInfo> pageItems = new ArrayList<>(fileList.subList(fromIndex, toIndex));
            boolean hasMore = toIndex < fileList.size();
            String nextMarker = hasMore && !pageItems.isEmpty()
                    ? pageItems.get(pageItems.size() - 1).getObjectName()
                    : null;
            return new PageResult<>(pageItems, fileList.size(), normalizedPage, normalizedSize, nextMarker, hasMore);
        } catch (Exception e) {
            log.error("Failed to list files with pagination", e);
            throw new RuntimeException("获取文件列表失败: " + e.getMessage(), e);
        }
    }

    java.io.InputStream getFileStream(String objectName, String bucket, String defaultBucket) {
        return support.getFileStream(objectName, bucket, defaultBucket);
    }

    java.io.InputStream getFileStream(String objectName, String bucket, String defaultBucket, Long offset, Long length) {
        return support.getFileStream(objectName, bucket, defaultBucket, offset, length);
    }

    FileInfo getFileInfo(String objectName, String bucket, String defaultBucket, String publicUrl) {
        String resolvedBucket = support.resolveBucket(bucket, defaultBucket);
        try {
            StorageObjectStat stat = storageProvider.statObject(resolvedBucket, objectName);
            return support.buildFileInfo(stat, objectName, resolvedBucket, publicUrl);
        } catch (Exception e) {
            log.error("Failed to get file info: {}", objectName, e);
            throw new RuntimeException("获取文件信息失败: " + e.getMessage(), e);
        }
    }

    String getPreviewUrl(String objectName, String bucket, String defaultBucket, String publicUrl) {
        String resolvedBucket = support.resolveBucket(bucket, defaultBucket);
        return support.buildPublicObjectUrl(publicUrl, resolvedBucket, objectName);
    }

    List<FileInfo> listFilesRecursive(String folder, String bucket, String defaultBucket) {
        String resolvedBucket = support.resolveBucket(bucket, defaultBucket);
        String normalizedFolder = support.normalizeFolder(folder);
        try {
            Iterable<StorageObjectSummary> results = storageProvider.listObjects(resolvedBucket, normalizedFolder, true);

            List<FileInfo> fileList = new ArrayList<>();
            for (StorageObjectSummary item : results) {
                if (item.dir() || item.objectName().endsWith("/")) {
                    continue;
                }
                FileInfo fileInfo = new FileInfo();
                fileInfo.setObjectName(item.objectName());
                String relativePath = item.objectName();
                if (StrUtil.isNotEmpty(normalizedFolder) && relativePath.startsWith(normalizedFolder)) {
                    relativePath = relativePath.substring(normalizedFolder.length());
                }
                fileInfo.setFileName(relativePath);
                fileInfo.setSize(item.size());
                fileInfo.setIsFolder(false);
                fileInfo.setUploadTime(item.lastModified());
                fileList.add(fileInfo);
            }
            return fileList;
        } catch (Exception e) {
            log.error("Failed to list files recursively", e);
            throw new RuntimeException("获取文件列表失败: " + e.getMessage(), e);
        }
    }

    private void sortFiles(List<FileInfo> fileList, String sortBy, String order, boolean folderFirst) {
        fileList.sort((f1, f2) -> {
            boolean defaultFolderFirstMode = folderFirst
                    && (StrUtil.isBlank(sortBy) || "name".equalsIgnoreCase(sortBy))
                    && !"desc".equalsIgnoreCase(order);
            if (folderFirst) {
                boolean f1IsFolder = Boolean.TRUE.equals(f1.getIsFolder());
                boolean f2IsFolder = Boolean.TRUE.equals(f2.getIsFolder());

                if (f1IsFolder != f2IsFolder) {
                    return f1IsFolder ? -1 : 1;
                }
                if (defaultFolderFirstMode) {
                    if (f1IsFolder) {
                        return valueOf(f1.getFileName()).compareToIgnoreCase(valueOf(f2.getFileName()));
                    }
                    return 0;
                }
            }

            int result;
            switch (sortBy) {
                case "size":
                    result = Long.compare(f1.getSize() != null ? f1.getSize() : 0, f2.getSize() != null ? f2.getSize() : 0);
                    break;
                case "time":
                    result = valueOf(f1.getUploadTime()).compareTo(valueOf(f2.getUploadTime()));
                    break;
                default:
                    result = valueOf(f1.getFileName()).compareToIgnoreCase(valueOf(f2.getFileName()));
            }
            if (result == 0) {
                result = valueOf(f1.getObjectName()).compareToIgnoreCase(valueOf(f2.getObjectName()));
            }
            return "desc".equalsIgnoreCase(order) ? -result : result;
        });
    }

    private boolean hasFolderWithSameName(List<FileInfo> fileList, String fileName) {
        for (FileInfo fi : fileList) {
            if (Boolean.TRUE.equals(fi.getIsFolder()) && valueOf(fi.getFileName()).equals(fileName)) {
                return true;
            }
        }
        return false;
    }

    private String valueOf(String value) {
        return value != null ? value : "";
    }

    private LocalDateTime valueOf(LocalDateTime value) {
        return value != null ? value : LocalDateTime.MIN;
    }
}
