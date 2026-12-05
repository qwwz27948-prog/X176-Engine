import React from 'react';

export const inject = ['slots', 'theme', 'locale'];

const NS = 'transparent-desktop';
const SKIN_ID = 'transparent-desktop';
const SETTINGS_KEY = 'transparent-desktop.settings.v1';
const DB_NAME = 'transparent-desktop';
const DB_STORE = 'wallpaper';
const MAX_WALLPAPER_BYTES = 32 * 1024 * 1024;

const DEFAULTS = Object.freeze({ enabled: true, opacity: 0.92, veil: 0.22, blur: 0, name: '' });

// 找不到用户壁纸时的内置底图：带 alpha 的柔和渐层，保证“透明”也有层次。
const DEFAULT_WALLPAPER =
    'radial-gradient(120% 90% at 18% 8%, rgba(96, 165, 250, 0.30), rgba(96, 165, 250, 0) 62%),' +
    'radial-gradient(90% 80% at 88% 22%, rgba(244, 114, 182, 0.22), rgba(244, 114, 182, 0) 60%),' +
    'radial-gradient(100% 100% at 50% 108%, rgba(20, 184, 166, 0.24), rgba(20, 184, 166, 0) 64%),' +
    'linear-gradient(160deg, rgba(148, 163, 184, 0.16), rgba(15, 23, 42, 0.10))';

// 玻璃化调色板：只改“表面”，文字与强调色继续跟随用户原生主题。
const GLASS = Object.freeze({
    light: {
        'bg-primary': 'transparent',
        'bg-secondary': 'rgba(255, 255, 255, 0.42)',
        'bg-tertiary': 'rgba(255, 255, 255, 0.34)',
        'bg-card': 'rgba(255, 255, 255, 0.56)',
        'bg-input': 'rgba(255, 255, 255, 0.68)',
        'bg-hover': 'rgba(15, 23, 42, 0.06)',
        'bg-chip': 'rgba(255, 255, 255, 0.52)',
        'login-bg': 'transparent',
    },
    dark: {
        'bg-primary': 'transparent',
        'bg-secondary': 'rgba(15, 23, 42, 0.42)',
        'bg-tertiary': 'rgba(15, 23, 42, 0.34)',
        'bg-card': 'rgba(15, 23, 42, 0.56)',
        'bg-input': 'rgba(15, 23, 42, 0.68)',
        'bg-hover': 'rgba(255, 255, 255, 0.08)',
        'bg-chip': 'rgba(15, 23, 42, 0.52)',
        'login-bg': 'transparent',
    },
});

const state = { ...DEFAULTS, imageUrl: '' };
const listeners = new Set();
let styleDisposer = null;
let panelStyleDisposer = null;
let lastCss = '';
let currentObjectUrl = '';
let themeService = null;

function readSettings() {
    try {
        const raw = localStorage.getItem(SETTINGS_KEY);
        if (!raw) return;
        const saved = JSON.parse(raw);
        if (!saved || typeof saved !== 'object') return;
        if (typeof saved.enabled === 'boolean') state.enabled = saved.enabled;
        for (const key of ['opacity', 'veil', 'blur']) {
            const value = Number(saved[key]);
            if (Number.isFinite(value)) state[key] = value;
        }
        if (typeof saved.name === 'string') state.name = saved.name;
    } catch {
        // 读取失败就退回默认值，不影响原生外观。
    }
}

function writeSettings() {
    try {
        localStorage.setItem(SETTINGS_KEY, JSON.stringify({
            enabled: state.enabled,
            opacity: state.opacity,
            veil: state.veil,
            blur: state.blur,
            name: state.name,
        }));
    } catch {
        // 隐私模式或配额不足时只保留本次会话内的状态。
    }
}

function notify() {
    for (const listener of listeners) {
        try {
            listener();
        } catch {
            // 单个订阅者出错不影响其他面板。
        }
    }
}

function escapeUrl(url) {
    return String(url).replace(/\\/g, '\\\\').replace(/"/g, '\\"');
}

function resolveMode() {
    try {
        return themeService && themeService.getSnapshot().resolved === 'light' ? 'light' : 'dark';
    } catch {
        return 'dark';
    }
}

function buildCss() {
    const mode = resolveMode();
    const veilColor = mode === 'light' ? '255, 255, 255' : '6, 10, 20';
    const image = state.imageUrl ? `url("${escapeUrl(state.imageUrl)}")` : DEFAULT_WALLPAPER;
    const veil = state.veil > 0
        ? `linear-gradient(rgba(${veilColor}, ${Number(state.veil).toFixed(3)}), rgba(${veilColor}, ${Number(state.veil).toFixed(3)}))`
        : 'none';
    return [
        'html,body{background-color:transparent!important}',
        '#root{background-color:transparent!important}',
        '[data-mod-surface="app"],[data-mod-surface="chat"],[data-mod-surface="messages"]{background-color:transparent!important}',
        `body::before{content:"";position:fixed;inset:-3%;z-index:-1;pointer-events:none;` +
            `background-image:${image};background-position:center;background-size:cover;background-repeat:no-repeat;` +
            `opacity:${Number(state.opacity).toFixed(3)};filter:blur(${Number(state.blur).toFixed(1)}px);` +
            'transform:translateZ(0)}',
        `body::after{content:"";position:fixed;inset:0;z-index:-1;pointer-events:none;background-image:${veil}}`,
    ].join('');
}

function paint() {
    const css = state.enabled ? buildCss() : '';
    if (css === lastCss) return;
    if (styleDisposer) {
        styleDisposer();
        styleDisposer = null;
    }
    if (css) styleDisposer = styles.insert(css);
    lastCss = css;
}

function openDb() {
    return new Promise((resolve, reject) => {
        const request = indexedDB.open(DB_NAME, 1);
        request.onupgradeneeded = () => {
            const db = request.result;
            if (!db.objectStoreNames.contains(DB_STORE)) db.createObjectStore(DB_STORE);
        };
        request.onsuccess = () => resolve(request.result);
        request.onerror = () => reject(request.error);
    });
}

async function withStore(mode, run) {
    const db = await openDb();
    try {
        return await new Promise((resolve, reject) => {
            const tx = db.transaction(DB_STORE, mode);
            const request = run(tx.objectStore(DB_STORE));
            tx.oncomplete = () => resolve(request ? request.result : undefined);
            tx.onerror = () => reject(tx.error);
            tx.onabort = () => reject(tx.error);
        });
    } finally {
        db.close();
    }
}

const saveWallpaper = blob => withStore('readwrite', store => store.put(blob, 'current'));
const readWallpaper = () => withStore('readonly', store => store.get('current'));
const dropWallpaper = () => withStore('readwrite', store => store.delete('current'));

function releaseWallpaperUrl() {
    if (!currentObjectUrl) return;
    try {
        URL.revokeObjectURL(currentObjectUrl);
    } catch {
        // 已经被浏览器释放过就忽略。
    }
    currentObjectUrl = '';
    state.imageUrl = '';
}

function adoptWallpaperUrl(url) {
    releaseWallpaperUrl();
    currentObjectUrl = url;
    state.imageUrl = url;
}

async function pickWallpaper(file) {
    if (!file || !/^image\//.test(file.type)) return 'invalid';
    if (file.size > MAX_WALLPAPER_BYTES) return 'too-large';
    await saveWallpaper(file);
    adoptWallpaperUrl(URL.createObjectURL(file));
    state.name = file.name || '';
    writeSettings();
    paint();
    notify();
    return '';
}

async function clearWallpaper() {
    try {
        await dropWallpaper();
    } catch {
        // 存储不可用时也要能清掉当前显示。
    }
    releaseWallpaperUrl();
    state.name = '';
    writeSettings();
    paint();
    notify();
}

function setEnabled(enabled) {
    state.enabled = enabled;
    writeSettings();
    if (themeService) {
        if (enabled) {
            themeService.select(SKIN_ID);
        } else {
            themeService.select(null);
        }
    }
    paint();
    notify();
}

function setOption(key, value) {
    const next = Number(value);
    if (!Number.isFinite(next)) return;
    state[key] = next;
    writeSettings();
    paint();
    notify();
}

function formatPercent(value, scale = 100) {
    return `${Math.round(Number(value) * scale)}%`;
}

/** @param {import('@tencent-ai/codebuddy-code/mods/client').ModContext<['slots','theme','locale']>} ctx */
export function apply(ctx) {
    const t = (key) => ctx.locale.t(NS, key);
    themeService = ctx.theme;
    listeners.clear();
    // 重启/热更新时旧的 style 已由宿主回收，强制重画一次。
    styleDisposer = null;
    panelStyleDisposer = null;
    lastCss = '';

    ctx.locale.register(NS, {
        en: {
            title: 'Transparent desktop',
            intro: 'Turn app surfaces transparent and place your own wallpaper behind them.',
            enable: 'Transparent desktop',
            enableHint: 'Applies a glass palette; turning it off restores your previous appearance.',
            tune: 'Fine-tune',
            collapse: 'Collapse',
            wallpaper: 'Wallpaper',
            choose: 'Choose image…',
            remove: 'Remove wallpaper',
            none: 'Built-in translucent gradient',
            current: 'Current',
            opacity: 'Wallpaper opacity',
            veil: 'Readability veil',
            blur: 'Background blur',
            checker: 'Transparency preview',
            invalid: 'That file is not a supported image.',
            tooLarge: 'The image is larger than 32 MB.',
            unreadable: 'The image could not be read.',
            alphaHint: 'PNG / WebP with alpha keeps its transparent areas; the browser backdrop shows through.',
        },
        zh: {
            title: '透明桌面',
            intro: '把应用表面改为透明，并在其后放置你自己的壁纸。',
            enable: '启用透明桌面',
            enableHint: '应用玻璃化配色；关闭后恢复你之前的外观。',
            tune: '微调',
            collapse: '收起',
            wallpaper: '壁纸',
            choose: '选择图片…',
            remove: '移除壁纸',
            none: '内置半透明渐层',
            current: '当前',
            opacity: '壁纸不透明度',
            veil: '可读性蒙层',
            blur: '背景模糊',
            checker: '透明度预览',
            invalid: '这个文件不是受支持的图片。',
            tooLarge: '图片超过 32 MB 上限。',
            unreadable: '图片读取失败。',
            alphaHint: '带透明通道的 PNG / WebP 会保留透明区域，透出浏览器背景。',
        },
    });

    readSettings();

    ctx.theme.register(SKIN_ID, {
        name: t('title'),
        description: t('intro'),
        light: GLASS.light,
        dark: GLASS.dark,
    });

    if (state.enabled) ctx.theme.select(SKIN_ID);

    // 主题切换（浅色/深色）会影响蒙层颜色，跟随重绘。
    ctx.theme.subscribe(() => paint());
    paint();

    // 壁纸存在 IndexedDB，异步恢复；取消标志避免迟到结果写入已释放的页面。
    ctx.effect(() => {
        let cancelled = false;
        (async () => {
            try {
                const blob = await readWallpaper();
                if (cancelled || !blob) return;
                const url = URL.createObjectURL(blob);
                if (cancelled) {
                    URL.revokeObjectURL(url);
                    return;
                }
                adoptWallpaperUrl(url);
                paint();
                notify();
            } catch {
                // 无 IndexedDB（隐私模式等）时只保留内置底图。
            }
        })();
        return () => {
            cancelled = true;
            releaseWallpaperUrl();
        };
    });

    if (panelStyleDisposer) {
        try {
            panelStyleDisposer();
        } catch {
            // 旧版本的样式可能已被宿主回收。
        }
    }
    panelStyleDisposer = styles.insert(`.cbc-td{font:inherit;color:var(--color-text-primary);width:100%;max-width:var(--conversation-content-max-width,880px);margin:0 auto}
.cbc-td__bar{display:flex;align-items:center;flex-wrap:wrap;gap:8px;padding:6px 8px;border:1px solid var(--color-border-default);border-radius:12px;background:var(--color-bg-card)}
.cbc-td__check{display:flex;align-items:center;gap:6px;font-size:12px;cursor:pointer;flex:none}
.cbc-td__check input{margin:0}
.cbc-td__thumb{width:32px;height:22px;flex:none;border-radius:5px;border:1px solid var(--color-border-muted);background-size:cover;background-position:center;background-repeat:no-repeat;background-color:#fff}
.cbc-td__name{flex:1 1 80px;min-width:0}
.cbc-td__body{display:flex;flex-direction:column;gap:10px;margin-top:8px;padding:12px;border:1px solid var(--color-border-default);border-radius:12px;background:var(--color-bg-card)}
.cbc-td h3{margin:0;font-size:14px;font-weight:600}
.cbc-td p{margin:0;color:var(--color-text-secondary);font-size:12px;line-height:1.5}
.cbc-td__preview{position:relative;height:84px;border-radius:8px;overflow:hidden;border:1px solid var(--color-border-muted);background-color:#fff;background-image:linear-gradient(45deg,#d8dee9 25%,transparent 25%),linear-gradient(-45deg,#d8dee9 25%,transparent 25%),linear-gradient(45deg,transparent 75%,#d8dee9 75%),linear-gradient(-45deg,transparent 75%,#d8dee9 75%);background-size:16px 16px;background-position:0 0,0 8px,8px -8px,-8px 0}
.cbc-td__layer{position:absolute;inset:0;background-size:cover;background-position:center;background-repeat:no-repeat}
.cbc-td__actions{display:flex;flex-wrap:wrap;gap:8px}
.cbc-td button{font:inherit;font-size:12px;padding:4px 10px;border-radius:var(--skin-radius,8px);border:1px solid var(--color-border-default);background:var(--color-bg-input);color:var(--color-text-primary);cursor:pointer}
.cbc-td button:hover:not(:disabled){background:var(--color-bg-hover)}
.cbc-td button:disabled{opacity:.45;cursor:default}
.cbc-td__bar button{padding:3px 9px}
.cbc-td button:focus-visible,.cbc-td input:focus-visible{outline:2px solid var(--color-focus-ring);outline-offset:2px}
.cbc-td__slider{display:grid;grid-template-columns:1fr auto;gap:4px 12px;align-items:center;font-size:12px}
.cbc-td__slider input{grid-column:1/-1;width:100%;accent-color:var(--color-accent-brand)}
.cbc-td__slider output{color:var(--color-text-secondary);font-variant-numeric:tabular-nums}
.cbc-td__meta{font-size:12px;color:var(--color-text-tertiary);overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.cbc-td__error{margin:0;font-size:12px;color:var(--color-accent-red)}
@media (max-width:560px){
.cbc-td__bar{flex-wrap:nowrap}
.cbc-td__name{display:none}
.cbc-td__check{flex:1 1 auto;min-width:0}
.cbc-td__check span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.cbc-td__bar button{flex:none}
}`);

    ctx.slots.register({ name: 'chat.input.dock', id: 'transparent-desktop', order: 20 }, function TransparentDesktopDock() {
        const [open, setOpen] = React.useState(false);
        const [error, setError] = React.useState('');
        const inputRef = React.useRef(null);
        const [, force] = React.useReducer((value) => value + 1, 0);

        React.useEffect(() => {
            const listener = () => force();
            listeners.add(listener);
            return () => listeners.delete(listener);
        }, []);

        const onPick = async (event) => {
            const file = event.target.files && event.target.files[0];
            event.target.value = '';
            if (!file) return;
            setError('');
            try {
                const problem = await pickWallpaper(file);
                if (problem === 'invalid') setError(t('invalid'));
                if (problem === 'too-large') setError(t('tooLarge'));
            } catch {
                setError(t('unreadable'));
            }
        };

        const wallpaper = state.imageUrl ? `url("${escapeUrl(state.imageUrl)}")` : DEFAULT_WALLPAPER;

        return React.createElement('section', { className: 'cbc-td cbc-td--dock', 'aria-label': t('title') },
            React.createElement('div', { className: 'cbc-td__bar' },
                React.createElement('label', { className: 'cbc-td__check', title: t('enableHint') },
                    React.createElement('input', {
                        type: 'checkbox',
                        checked: state.enabled,
                        onChange: event => setEnabled(event.target.checked),
                    }),
                    React.createElement('span', null, t('enable'))),
                React.createElement('span', {
                    className: 'cbc-td__thumb',
                    'aria-hidden': true,
                    style: { backgroundImage: wallpaper, opacity: state.enabled ? 1 : 0.45 },
                }),
                React.createElement('span', {
                    className: 'cbc-td__meta cbc-td__name',
                    title: state.name || t('none'),
                }, state.name || t('none')),
                React.createElement('button', {
                    type: 'button',
                    onClick: () => inputRef.current && inputRef.current.click(),
                }, t('choose')),
                React.createElement('button', {
                    type: 'button',
                    'aria-expanded': open,
                    title: open ? t('collapse') : t('tune'),
                    onClick: () => setOpen(!open),
                }, open ? t('collapse') : t('tune'))),
            open ? React.createElement('div', { className: 'cbc-td__body' },
                React.createElement('p', null, t('intro')),
                React.createElement('div', {
                    className: 'cbc-td__preview',
                    role: 'img',
                    'aria-label': state.imageUrl ? (state.name || t('wallpaper')) : t('none'),
                    title: t('checker'),
                }, React.createElement('div', {
                    className: 'cbc-td__layer',
                    style: { backgroundImage: wallpaper, opacity: Number(state.opacity) },
                })),
                React.createElement('p', { className: 'cbc-td__meta' },
                    state.name ? `${t('current')}: ${state.name}` : t('none')),
                React.createElement('div', { className: 'cbc-td__actions' },
                    React.createElement('button', {
                        type: 'button',
                        disabled: !state.imageUrl,
                        onClick: () => { setError(''); clearWallpaper(); },
                    }, t('remove'))),
                React.createElement('label', { className: 'cbc-td__slider' },
                    React.createElement('span', null, t('opacity')),
                    React.createElement('output', null, formatPercent(state.opacity)),
                    React.createElement('input', {
                        type: 'range',
                        min: 0,
                        max: 100,
                        step: 1,
                        value: Math.round(state.opacity * 100),
                        onChange: event => setOption('opacity', Number(event.target.value) / 100),
                    })),
                React.createElement('label', { className: 'cbc-td__slider' },
                    React.createElement('span', null, t('veil')),
                    React.createElement('output', null, formatPercent(state.veil)),
                    React.createElement('input', {
                        type: 'range',
                        min: 0,
                        max: 80,
                        step: 1,
                        value: Math.round(state.veil * 100),
                        onChange: event => setOption('veil', Number(event.target.value) / 100),
                    })),
                React.createElement('label', { className: 'cbc-td__slider' },
                    React.createElement('span', null, t('blur')),
                    React.createElement('output', null, `${Math.round(state.blur)}px`),
                    React.createElement('input', {
                        type: 'range',
                        min: 0,
                        max: 24,
                        step: 1,
                        value: Math.round(state.blur),
                        onChange: event => setOption('blur', Number(event.target.value)),
                    })),
                React.createElement('p', { className: 'cbc-td__meta' }, t('alphaHint'))) : null,
            React.createElement('input', {
                ref: inputRef,
                type: 'file',
                accept: 'image/png,image/webp,image/jpeg,image/avif,image/gif,image/svg+xml',
                hidden: true,
                onChange: onPick,
            }),
            error ? React.createElement('p', { className: 'cbc-td__error', role: 'alert' }, error) : null);
    });
}
