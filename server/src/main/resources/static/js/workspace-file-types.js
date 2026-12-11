(function (scope) {
    'use strict';
    const labels = {
        DIR: '文件夹', DOC: '文档', PDF: 'PDF 文件', XLS: '工作表', CODE: '代码',
        IMG: '图像', ZIP: '压缩包', CAD: '工程图', FILE: '文件'
    };
    const types = Object.fromEntries(Object.entries(labels).map(([code, label]) => [code, Object.freeze({ code, label })]));
    const extensions = {
        DOC: 'txt md markdown rst doc docx odt rtf ppt pptx odp pages epub log', PDF: 'pdf',
        XLS: 'xls xlsx xlsm xlsb csv tsv ods numbers',
        CODE: 'js mjs cjs jsx ts tsx vue svelte html htm css scss less xml xsd json jsonl yaml yml toml ini conf cfg env sh bash zsh ps1 bat cmd sql py java kt go rs c h cc cpp hpp cs rb php swift lua pl r dart ex exs ipynb',
        IMG: 'png jpg jpeg jpe jfif gif webp avif bmp svg svgz ico heic heif tif tiff raw dng psd',
        ZIP: 'zip rar 7z gz tgz xz txz bz2 tbz2 tar zst lz lzma cab',
        CAD: 'dwg dxf dwt dwf step stp igs iges stl obj ifc sat sldprt sldasm rvt f3d'
    };
    const byExtension = new Map(Object.entries(extensions).flatMap(([code, list]) => list.split(' ').map(ext => [ext, code])));
    const codeNames = new Set(['dockerfile', 'makefile', 'cmakelists.txt', 'jenkinsfile', 'gemfile', '.env', '.editorconfig', '.gitignore', '.gitattributes', '.dockerignore']);
    const byMime = new Map([
        ['application/pdf', 'PDF'], ['text/plain', 'DOC'], ['application/msword', 'DOC'],
        ['text/csv', 'XLS'], ['text/tab-separated-values', 'XLS'], ['application/vnd.ms-excel', 'XLS'],
        ['application/json', 'CODE'], ['application/javascript', 'CODE'], ['application/xml', 'CODE'],
        ['text/html', 'CODE'], ['text/css', 'CODE'], ['text/javascript', 'CODE'], ['text/xml', 'CODE'],
        ['application/zip', 'ZIP'], ['application/gzip', 'ZIP'], ['application/x-7z-compressed', 'ZIP'], ['application/vnd.rar', 'ZIP'],
        ['application/acad', 'CAD'], ['application/dxf', 'CAD'], ['model/step', 'CAD']
    ]);
    const lower = value => String(value ?? '').toLowerCase();
    function describe(row) {
        if (row?.isFolder) return types.DIR;
        const name = lower(row?.fileName).trim();
        if (codeNames.has(name) || name.startsWith('.env.')) return types.CODE;
        const dot = name.lastIndexOf('.');
        if (dot > 0 && dot < name.length - 1) return types[byExtension.get(name.slice(dot + 1))] || types.FILE;
        const mime = lower(row?.contentType).split(';', 1)[0].trim();
        if (mime.startsWith('image/')) return types.IMG;
        if (/^application\/(vnd\.openxmlformats-officedocument\.spreadsheetml|vnd\.oasis\.opendocument\.spreadsheet)/.test(mime)) return types.XLS;
        if (/^application\/(vnd\.openxmlformats-officedocument\.(wordprocessingml|presentationml)|vnd\.oasis\.opendocument\.(text|presentation))/.test(mime)) return types.DOC;
        return types[byMime.get(mime)] || types.FILE;
    }

    const compare = (left, right) => left < right ? -1 : left > right ? 1 : 0;
    function searchPage(rows, { query, sortBy = 'name', order = 'asc', folderFirst = true, page = 1, size = 25 }) {
        const needle = lower(query).trim();
        const matches = rows.filter(row => lower(row.fileName).includes(needle));
        const defaultSort = folderFirst && sortBy === 'name' && order === 'asc';
        matches.sort((a, b) => {
            const kind = Number(!!b.isFolder) - Number(!!a.isFolder);
            if (folderFirst && kind) return kind;
            // Mirror the normal list: for the default order keep files in their storage order.
            if (defaultSort) return a.isFolder ? compare(lower(a.fileName), lower(b.fileName)) : 0;
            const result = sortBy === 'size' ? (Number(a.size) || 0) - (Number(b.size) || 0)
                : sortBy === 'time' ? compare(a.uploadTime || '', b.uploadTime || '')
                : compare(lower(a.fileName), lower(b.fileName));
            return (order === 'desc' ? -1 : 1) * (result || compare(lower(a.objectName), lower(b.objectName)));
        });
        const offset = (page - 1) * size;
        return { items: matches.slice(offset, offset + size), total: matches.length };
    }

    function planFolderUpload(files) {
        const directories = new Set(), paths = new Set();
        const items = files.map(raw => {
            const relativePath = raw.webkitRelativePath || '';
            const parts = relativePath.split('/');
            if (parts.length < 2 || parts.some(part => !part || part.trim() !== part || /[\\:*?"<>|\x00-\x1f\x7f]/.test(part) || part.endsWith('.'))
                || parts.at(-1) !== raw.name || paths.has(relativePath)) {
                throw new Error('文件夹路径无效，或包含重复文件');
            }
            paths.add(relativePath);
            for (let depth = 1; depth < parts.length; depth++) directories.add(parts.slice(0, depth).join('/'));
            return { raw, folder: parts.slice(0, -1).join('/') + '/' };
        });
        if ([...directories].some(path => paths.has(path))) throw new Error('文件夹路径与文件名称冲突');
        return { directories: [...directories], items };
    }

    const exported = { describe, searchPage, planFolderUpload };
    if (typeof module !== 'undefined' && module.exports) module.exports = exported;
    if (scope) scope.WorkspaceFileTypes = exported;
})(typeof window !== 'undefined' ? window : null);
