package com.lan4jn.file.dto;

import java.util.List;

public record TrashRestoreRequest(List<String> ids, String conflictPolicy) {
}
