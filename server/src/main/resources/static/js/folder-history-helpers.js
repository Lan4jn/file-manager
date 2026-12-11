(function (root, factory) {
    const helpers = factory();
    if (typeof module === 'object' && module.exports) module.exports = helpers;
    if (root) root.FolderHistoryHelpers = helpers;
})(typeof window === 'undefined' ? null : window, function () {
    const normalizeEntry = (bucket, folder) => ({ bucket: String(bucket || '').trim(), folder: String(folder || '') });
    const createHistoryState = () => ({ entries: [], index: -1 });

    function seedHistory(state, bucket, folder) {
        const entry = normalizeEntry(bucket, folder);
        return entry.bucket ? { entries: [entry], index: 0 } : createHistoryState();
    }

    function pushHistory(state, currentBucket, currentFolder, nextBucket, nextFolder) {
        const current = normalizeEntry(currentBucket, currentFolder);
        const next = normalizeEntry(nextBucket, nextFolder);
        if (!next.bucket) return state;

        let { entries, index } = state;
        if (!entries.length && current.bucket) {
            entries = [current];
            index = 0;
        }
        const currentEntry = entries[index];
        if (currentEntry && currentEntry.bucket === next.bucket && currentEntry.folder === next.folder) {
            return entries === state.entries ? state : { entries, index };
        }
        const nextEntries = [...entries.slice(0, index + 1), next];
        return { entries: nextEntries, index: nextEntries.length - 1 };
    }

    const canStepBack = ({ index }) => index > 0;
    const canStepForward = ({ entries, index }) => index >= 0 && index < entries.length - 1;

    function step(state, index) {
        return { state: { entries: state.entries, index }, target: state.entries[index] };
    }

    const stepBack = state => canStepBack(state) ? step(state, state.index - 1) : { state, target: null };
    const stepForward = state => canStepForward(state) ? step(state, state.index + 1) : { state, target: null };

    return { createHistoryState, seedHistory, pushHistory, canStepBack, canStepForward, stepBack, stepForward };
});
