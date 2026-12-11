package com.lan4jn.file.storage;

/** On a conflict, {@code restored} is false and {@code targetKey} identifies the occupied key. */
public record TrashRestoreResult(boolean restored, String targetKey) {
}
