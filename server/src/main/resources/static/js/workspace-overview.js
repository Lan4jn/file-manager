(function (globalScope) {
    function filterZones(zones, { status, datasourceId, query }) {
        const keyword = (query || '').trim().toLowerCase();
        return zones.filter(zone => {
            if (status === 'readonly' && !zone.readOnly) return false;
            if (status === 'writable' && zone.readOnly) return false;
            if (datasourceId != null && (zone.datasourceId || '') !== datasourceId) return false;
            const name = zone.displayName || zone.name || zone.zoneId || '';
            return !keyword || name.toLowerCase().includes(keyword);
        });
    }

    function summarizeZones(zones) {
        let writableCount = 0;
        let knownCount = 0;
        let fileCount = 0;
        let totalSize = 0;
        let latestStatsAt = null;
        for (const zone of zones) {
            if (!zone.readOnly) writableCount++;
            if (zone.statsStatus !== 'SUCCESS') continue;
            knownCount++;
            fileCount += zone.objectCount ?? 0;
            totalSize += zone.totalSize ?? 0;
            if (zone.statsUpdatedAt && (!latestStatsAt || zone.statsUpdatedAt > latestStatsAt)) {
                latestStatsAt = zone.statsUpdatedAt;
            }
        }
        const hasKnownTotals = knownCount > 0 || zones.length === 0;
        return {
            matchedCount: zones.length, writableCount, knownCount,
            fileCount: hasKnownTotals ? fileCount : null,
            totalSize: hasKnownTotals ? totalSize : null,
            latestStatsAt
        };
    }

    function projectWorkbenchShares(items, canManage, now = Date.now()) {
        if (!canManage || !Array.isArray(items)) return [];
        return items.flatMap(share => {
            if (share.valid === false || share.expired === true || share.cancelled || share.hiddenByCreator) return [];
            // validOnly is authoritative; LocalDateTime has no timezone for browser clock comparisons.
            const remaining = /(?:Z|[+-]\d{2}:?\d{2})$/i.test(share.expireTime)
                ? Date.parse(share.expireTime) - now : NaN;
            return [{
                id: share.id ?? share.shareCode,
                fileName: share.fileName || share.zipFileName || '文件分享',
                createTime: share.createTime,
                expireTime: share.expireTime,
                expiringSoon: remaining > 0 && remaining <= 3 * 24 * 60 * 60 * 1000
            }];
        }).slice(0, 4);
    }

    const exported = { filterZones, summarizeZones, projectWorkbenchShares };
    if (typeof module !== 'undefined' && module.exports) module.exports = exported;
    if (globalScope) globalScope.WorkspaceOverview = exported;
})(typeof window !== 'undefined' ? window : globalThis);
