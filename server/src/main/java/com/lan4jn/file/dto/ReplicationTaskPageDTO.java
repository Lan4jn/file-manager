package com.lan4jn.file.dto;

import java.util.List;

public record ReplicationTaskPageDTO(List<ReplicationTaskDTO> items, long total, int page, int size, int totalPages) {
}
