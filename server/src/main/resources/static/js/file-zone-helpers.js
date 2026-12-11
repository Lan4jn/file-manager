(function (globalScope) {
    const zoneId = zone => zone?.zoneId || zone?.name || '';
    const zoneDisplayName = zone => zone?.displayName || zone?.name || zoneId(zone);
    const canEnterFileZone = zone => !!zoneId(zone) && (zone.compatible !== false || (!!zone.datasourceType && zone.datasourceType !== 'MINIO'));

    const datasourceTypeBadges = {
        FS: { label: '原生目录 / LUKS 挂载', className: 'datasource-type-fs' },
        MINIO: { label: 'MinIO 对象存储', className: 'datasource-type-minio' },
        LOCAL_ENCRYPTED: { label: '应用层加密存储', className: 'datasource-type-encrypted' },
        REMOTE_AGENT: { label: '远程 Agent 存储' }
    };
    const datasourceTypeBadge = type => Object.hasOwn(datasourceTypeBadges, type)
        ? datasourceTypeBadges[type]
        : { label: '未知类型' };

    function groupFileZones(zones) {
        const groups = new Map();
        for (const zone of zones || []) {
            if (!zoneId(zone)) continue;
            const value = zone.datasourceId || '';
            if (!groups.has(value)) {
                groups.set(value, { value, label: zone.datasourceName || value || '未标注数据源', zones: [] });
            }
            groups.get(value).zones.push(zone);
        }
        return [...groups.values()];
    }

    function trashZoneDisplayName(item, zone) {
        return (item?.zoneName !== item?.bucketName && item?.zoneName) || zoneDisplayName(zone) || item?.bucketName || '';
    }

    function trashDatasourceDisplayName(item, zone) {
        return item?.datasourceName || zone?.datasourceName || item?.datasourceId || zone?.datasourceId || '';
    }

    const exported = {
        zoneId, zoneDisplayName, canEnterFileZone, groupFileZones, datasourceTypeBadge,
        trashZoneDisplayName, trashDatasourceDisplayName
    };
    if (typeof module !== 'undefined' && module.exports) module.exports = exported;
    if (globalScope) globalScope.FileZoneHelpers = exported;
})(typeof window !== 'undefined' ? window : globalThis);
