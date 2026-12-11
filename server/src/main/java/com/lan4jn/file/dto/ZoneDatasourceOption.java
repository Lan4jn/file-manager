package com.lan4jn.file.dto;

/** Non-sensitive datasource metadata needed to create a file zone. */
public record ZoneDatasourceOption(String id, String name, String type, boolean enabled,
                                   boolean readOnly, boolean defaultDatasource) {
}
