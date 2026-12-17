/* ===== API Layer ===== */
const API_BASE = '/api/analysis';

function formatHttpError(res, fallback) {
    if (res.status === 401) return '需要管理员认证 (401)，请刷新页面输入凭据';
    if (res.status === 503) return '扫描进行中或服务暂不可用 (503)，请稍后重试';
    return fallback;
}

const api = {
    async health() {
        const ctrl = new AbortController();
        const tid = setTimeout(() => ctrl.abort(), 180000);
        try {
            const res = await fetch('/api/health', { signal: ctrl.signal });
            return res.ok;
        } catch {
            return false;
        } finally {
            clearTimeout(tid);
        }
    },

    async list() {
        const res = await fetch(`${API_BASE}/list`);
        if (!res.ok) throw new Error('list failed');
        return res.json();
    },

    async latest() {
        const res = await fetch(`${API_BASE}/latest`);
        if (!res.ok) throw new Error('latest failed');
        return res.json();
    },

    async latestByName(name) {
        try {
            const res = await fetch(`${API_BASE}/latest/${encodeURIComponent(name)}`);
            if (!res.ok) return null;
            return res.json();
        } catch {
            return null;
        }
    },

    async params(name) {
        const res = await fetch(`${API_BASE}/params/${encodeURIComponent(name)}`);
        if (!res.ok) throw new Error('params failed');
        return res.json();
    },

    async sync(name, params) {
        const ctrl = new AbortController();
        const tid = setTimeout(() => ctrl.abort(), 180000);
        try {
            const res = await fetch(`${API_BASE}/sync/${encodeURIComponent(name)}`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(params),
                signal: ctrl.signal
            });
            if (res.status === 429) throw new Error('rate_limited');
            if (!res.ok) throw new Error(formatHttpError(res, `sync failed: ${res.status}`));
            return res.json();
        } finally {
            clearTimeout(tid);
        }
    },

    async symbols() {
        const res = await fetch(`${API_BASE}/symbols`);
        if (!res.ok) throw new Error('symbols failed');
        return res.json();
    }
};

/* ===== Market API Layer (/api/market) ===== */
const MARKET_BASE = '/api/market';
const marketApi = {
    async lsrRanking(type, limit) {
        const res = await fetch(`${MARKET_BASE}/lsr/ranking?type=${encodeURIComponent(type)}&period=1h&limit=${limit}`);
        if (!res.ok) throw new Error('lsr ranking failed');
        return res.json();
    },
    async lsr(symbol) {
        const res = await fetch(`${MARKET_BASE}/lsr/${encodeURIComponent(symbol)}?period=1h&limit=1`);
        if (!res.ok) throw new Error('lsr failed');
        return res.json();
    },
    async ticker(kind, limit) {
        const res = await fetch(`${MARKET_BASE}/ticker/${kind}?limit=${limit}`);
        if (!res.ok) throw new Error('ticker failed');
        return res.json();
    },
    async tickerOne(symbol) {
        try {
            const res = await fetch(`${MARKET_BASE}/ticker/${encodeURIComponent(symbol)}`);
            return res.ok ? res.json() : null;
        } catch { return null; }
    },
    async funding(limit, order) {
        const res = await fetch(`${MARKET_BASE}/premium/funding-ranking?limit=${limit}&order=${order}`);
        if (!res.ok) throw new Error('funding failed');
        return res.json();
    },
    async premiumOne(symbol) {
        try {
            const res = await fetch(`${MARKET_BASE}/premium/${encodeURIComponent(symbol)}`);
            return res.ok ? res.json() : null;
        } catch { return null; }
    },
    async flow(symbol, period, limit) {
        const res = await fetch(`${MARKET_BASE}/flow/${encodeURIComponent(symbol)}?period=${encodeURIComponent(period)}&limit=${limit}`);
        if (!res.ok) throw new Error('flow failed');
        return res.json();
    },
    async stage(stage, minMatch, limit) {
        const qs = new URLSearchParams({ minMatch: minMatch, limit: limit });
        if (stage) qs.set('stage', stage);
        const res = await fetch(`${MARKET_BASE}/stage?${qs.toString()}`);
        if (!res.ok) throw new Error('stage failed');
        return res.json();
    },
    async stageOne(symbol) {
        const res = await fetch(`${MARKET_BASE}/stage/${encodeURIComponent(symbol)}`);
        if (!res.ok) throw new Error('stage detail failed');
        return res.json();
    },
    async screenTypes() {
        const res = await fetch(`${MARKET_BASE}/screen/types`);
        if (!res.ok) throw new Error('screen types failed');
        return res.json();
    },
    async screen(type, limit) {
        const res = await fetch(`${MARKET_BASE}/screen?type=${encodeURIComponent(type)}&limit=${limit}`);
        if (!res.ok) throw new Error('screen failed');
        return res.json();
    },
    async alerts(hours) {
        const res = await fetch(`${MARKET_BASE}/alerts?hours=${hours || 6}`);
        if (!res.ok) throw new Error('alerts failed');
        return res.json();
    },
    async hourlyRise(periods, refresh) {
        const res = await fetch(`${MARKET_BASE}/hourly-rise-oi?periods=${periods || 4}&refresh=${refresh ? 'true' : 'false'}`);
        if (!res.ok) throw new Error(formatHttpError(res, 'hourly scan failed'));
        return res.json();
    },
    async fourHourRise(periods, refresh) {
        const q = new URLSearchParams({ refresh: refresh ? 'true' : 'false' });
        if (periods) q.set('periods', String(periods));
        const res = await fetch(`${MARKET_BASE}/four-hour-rise?${q.toString()}`);
        if (!res.ok) throw new Error(formatHttpError(res, '4h rise scan failed'));
        return res.json();
    },
    async sendFourHourRiseMail(periods) {
        const q = periods ? `?periods=${periods}` : '';
        const res = await fetch(`${MARKET_BASE}/four-hour-rise/send-mail${q}`, {
            method: 'POST'
        });
        const data = await res.json().catch(() => ({}));
        if (!res.ok || !data.success) {
            throw new Error(res.status === 401
                ? formatHttpError(res)
                : (data.error || `邮件发送失败 (${res.status})`));
        }
        return data;
    },
    async setupScanTypes() {
        const res = await fetch(`${MARKET_BASE}/setup-scan/types`);
        if (!res.ok) throw new Error('setup scan types failed');
        return res.json();
    },
    async setupScan(type, refresh) {
        const res = await fetch(`${MARKET_BASE}/setup-scan?type=${encodeURIComponent(type || 'volume-spike')}&refresh=${refresh ? 'true' : 'false'}`);
        if (!res.ok) throw new Error(formatHttpError(res, 'setup scan failed'));
        return res.json();
    }
};

/* ===== Market constants ===== */
const RATIO_LABELS = {
    TOP_POSITION: '大户持仓多空比',
    TOP_ACCOUNT: '大户账户多空比',
    GLOBAL_ACCOUNT: '散户账户多空比',
    TAKER: '主动买卖比'
};
const TICKER_TITLES = { gainers: '24h 涨幅榜', losers: '24h 跌幅榜', volume: '24h 成交额榜' };
const CORE_SCAN_ITEMS = [
    { view: 'market-workflow', label: '核心工作流' },
    { view: 'market-setup', label: '启动扫描' },
    { view: 'market-four-hour-rise', label: '4h连涨告警' },
    { view: 'market-hourly-rise', label: '小时连涨OI增' },
    { view: 'market-email-logs', label: '推送记录' }
];
const CORE_DAILY_ANALYZERS = new Set(['底部吸筹', '持仓背离', '首阴日']);
const MARKET_ITEMS = [
    { view: 'market-flow', label: '资金流' },
    { view: 'market-alert', label: '异动预警' },
    { view: 'market-screen', label: '选币' },
    { view: 'market-lsr', label: '多空比' },
    { view: 'market-funding', label: '资金费率' },
    { view: 'market-gainers', label: '涨幅榜' },
    { view: 'market-losers', label: '跌幅榜' },
    { view: 'market-volume', label: '成交额榜' }
];

/* ===== State ===== */
const state = {
    analyzers: [],
    latestReports: {},
    currentView: 'overview',
    currentAnalyzer: null,
    // 行情视图参数
    lsrType: 'TOP_POSITION',
    marketLimit: 50,
    fundingOrder: 'desc',
    // 资金流视图参数
    flowSymbol: 'BTCUSDT',
    flowPeriod: '1h',
    flowLimit: 72,
    // 阶段扫描参数
    stageFilter: '',
    stageMinMatch: 0,
    stageLimit: 200,
    // 选币参数
    screenType: 'anomaly',
    screenLimit: 50,
    // 预警
    alertHours: 12,
    alertTimer: null,
    // 小时连涨 OI 增
    hourlyRisePeriod: 4,
    hourlyRiseSeq: 0,
    hourlyRiseTimer: null,
    // 4h K线连涨告警
    fourHourRisePeriod: null,
    fourHourRiseSearch: '',
    fourHourRiseSeq: 0,
    fourHourRiseTimer: null,
    fourHourRiseLastData: null,
    // 启动扫描
    setupType: 'volume-spike',
    setupSeq: 0,
    setupTimer: null
};

/* ===== Sidebar ===== */
function renderSidebar() {
    const nav = document.querySelector('.sidebar-nav');
    let html = `<button class="nav-item${state.currentView === 'overview' ? ' active' : ''}" data-view="overview">总览</button>`;

    const renderAnalyzerBtn = (name) => {
        const report = state.latestReports[name];
        const count = report ? report.matchedCount : 0;
        const badgeClass = count === 0 ? 'nav-badge zero' : 'nav-badge';
        const isActive = state.currentView === 'detail' && state.currentAnalyzer === name;
        return `<button class="nav-item${isActive ? ' active' : ''}" data-view="detail" data-name="${escHtml(name)}">
            <span>${escHtml(name)}</span>
            <span class="${badgeClass}">${count}</span>
        </button>`;
    };

    html += `<div class="nav-group-label">核心主线</div>`;
    for (const m of CORE_SCAN_ITEMS) {
        const isActive = state.currentView === m.view;
        html += `<button class="nav-item${isActive ? ' active' : ''}" data-view="${m.view}">
            <span>${escHtml(m.label)}</span>
        </button>`;
    }
    for (const name of state.analyzers) {
        if (CORE_DAILY_ANALYZERS.has(name)) html += renderAnalyzerBtn(name);
    }

    html += `<div class="nav-group-label">行情工具</div>`;
    for (const m of MARKET_ITEMS) {
        const isActive = state.currentView === m.view;
        html += `<button class="nav-item${isActive ? ' active' : ''}" data-view="${m.view}">
            <span>${escHtml(m.label)}</span>
        </button>`;
    }

    const legacyAnalyzers = state.analyzers.filter(n => !CORE_DAILY_ANALYZERS.has(n));
    const inLegacy = state.currentView === 'market-stage'
        || (state.currentView === 'detail' && !CORE_DAILY_ANALYZERS.has(state.currentAnalyzer));
    html += `<details style="margin-top:8px"${inLegacy ? ' open' : ''}>
        <summary class="nav-group-label" style="cursor:pointer;user-select:none">辅助 / 历史工具 (${legacyAnalyzers.length + 1})</summary>`;
    for (const name of legacyAnalyzers) {
        html += renderAnalyzerBtn(name);
    }
    html += `<button class="nav-item${state.currentView === 'market-stage' ? ' active' : ''}" data-view="market-stage">
        <span>阶段扫描 (状态描述)</span>
    </button></details>`;

    nav.innerHTML = html;
    nav.querySelectorAll('.nav-item').forEach(el => {
        el.addEventListener('click', () => {
            const view = el.dataset.view;
            if (view === 'overview') {
                state.currentView = 'overview';
                state.currentAnalyzer = null;
            } else if (view === 'detail') {
                state.currentView = 'detail';
                state.currentAnalyzer = el.dataset.name;
            } else {
                state.currentView = view; // market-*
                state.currentAnalyzer = null;
            }
            renderSidebar();
            renderCurrentView();
        });
    });
}

/* ===== View Router ===== */
function renderCurrentView() {
    if (state.alertTimer) { clearTimeout(state.alertTimer); state.alertTimer = null; }
    if (state.hourlyRiseTimer) { clearTimeout(state.hourlyRiseTimer); state.hourlyRiseTimer = null; }
    if (state.fourHourRiseTimer) { clearTimeout(state.fourHourRiseTimer); state.fourHourRiseTimer = null; }
    if (state.setupTimer) { clearTimeout(state.setupTimer); state.setupTimer = null; }
    if (state.workflowTimer) { clearTimeout(state.workflowTimer); state.workflowTimer = null; }
    switch (state.currentView) {
        case 'detail': renderDetail(state.currentAnalyzer); break;
        case 'market-workflow': renderWorkflow(); break;
        case 'market-email-logs': renderEmailLogs(); break;
        case 'market-four-hour-rise': renderFourHourRise(); break;
        case 'market-hourly-rise': renderHourlyRise(); break;
        case 'market-setup': renderSetup(); break;
        case 'market-lsr': renderMarketLsr(); break;
        case 'market-stage': renderStage(); break;
        case 'market-screen': renderScreen(); break;
        case 'market-alert': renderAlert(); break;
        case 'market-flow': renderFlow(); break;
        case 'market-gainers': renderTickerBoard('gainers'); break;
        case 'market-losers': renderTickerBoard('losers'); break;
        case 'market-volume': renderTickerBoard('volume'); break;
        case 'market-funding': renderFunding(); break;
        default: renderOverview();
    }
}

/* ===== Health Check ===== */
async function checkHealth() {
    const dot = document.getElementById('health-indicator');
    const txt = document.getElementById('health-text');
    const ok = await api.health();
    if (ok) {
        dot.className = 'status-dot online';
        txt.textContent = '在线';
    } else {
        dot.className = 'status-dot offline';
        txt.textContent = '离线';
    }
}

/* ===== Symbol Count ===== */
async function loadSymbolCount() {
    try {
        const data = await api.symbols();
        const count = Array.isArray(data) ? data.length : (data.count || '--');
        document.getElementById('symbol-count').textContent = `合约: ${count}`;
    } catch {
        document.getElementById('symbol-count').textContent = '合约: --';
    }
}

/* ===== Helpers ===== */
function escHtml(str) {
    return String(str)
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;')
        .replace(/'/g, '&#39;');
}

function formatTime(t) {
    if (!t) return '--';
    try { return new Date(t).toLocaleString('zh-CN'); } catch { return t; }
}

function clampLimit(v) {
    let n = parseInt(v, 10);
    if (isNaN(n)) n = 50;
    return Math.min(Math.max(n, 1), 500);
}

/** 大额成交量 → 亿/万 简写。 */
function fmtVol(n) {
    if (n == null || isNaN(n)) return '--';
    if (n >= 1e8) return (n / 1e8).toFixed(2) + '亿';
    if (n >= 1e4) return (n / 1e4).toFixed(2) + '万';
    return n.toFixed(0);
}

/** 带正负色的百分比 span (v 已是百分比数值)。 */
function pctSpan(v, digits = 2) {
    if (v == null || isNaN(v)) return '<span class="neutral">--</span>';
    const cls = v > 0 ? 'positive' : v < 0 ? 'negative' : 'neutral';
    const sign = v > 0 ? '+' : '';
    return `<span class="${cls}">${sign}${v.toFixed(digits)}%</span>`;
}

/* ===== Init ===== */
async function init() {
    checkHealth();
    loadSymbolCount();

    try {
        const [analyzerList, latestMap] = await Promise.all([api.list(), api.latest()]);
        state.analyzers = analyzerList || [];
        state.latestReports = latestMap || {};
    } catch (e) {
        console.error('Init load failed', e);
        state.analyzers = [];
        state.latestReports = {};
    }

    renderSidebar();
    renderOverview();

    document.getElementById('btn-refresh-symbols').addEventListener('click', async () => {
        const btn = document.getElementById('btn-refresh-symbols');
        btn.disabled = true;
        btn.textContent = '刷新中...';
        try {
            // GET /symbols 本身就是每次从MySQL实时读取, 无需单独的 refresh 接口
            await loadSymbolCount();
        } catch (e) {
            console.error('Refresh symbols failed', e);
        } finally {
            btn.disabled = false;
            btn.textContent = '刷新合约列表';
        }
    });
}

/* ===== Overview ===== */
function renderOverview() {
    const content = document.getElementById('content');
    if (state.analyzers.length === 0) {
        content.innerHTML = `<div class="empty-state">暂无分析器数据</div>`;
        return;
    }
    let cards = '';
    for (const name of state.analyzers) {
        const report = state.latestReports[name];
        const count = report ? report.matchedCount : 0;
        const badgeClass = count === 0 ? 'card-badge zero' : 'card-badge';
        const time = report ? formatTime(report.analysisTime) : '--';
        let coinsHtml = '';
        if (report && report.coins && report.coins.length > 0) {
            const show = report.coins.slice(0, 3);
            for (const c of show) coinsHtml += `<span class="coin-tag">${escHtml(c.symbol)}</span>`;
            if (report.coins.length > 3) {
                coinsHtml += `<span class="coin-tag-more">+${report.coins.length - 3}</span>`;
            }
        } else {
            coinsHtml = `<span style="color:#aaa;font-size:12px;">无符合条件</span>`;
        }
        cards += `
        <div class="card" data-name="${escHtml(name)}">
            <div class="card-header">
                <span class="card-title">${escHtml(name)}</span>
                <span class="${badgeClass}">${count}</span>
            </div>
            <div class="card-meta">更新: ${escHtml(time)}</div>
            <div class="card-coins">${coinsHtml}</div>
        </div>`;
    }
    content.innerHTML = `<div class="page-title">分析器总览</div><div class="overview-grid">${cards}</div>`;
    content.querySelectorAll('.card').forEach(card => {
        card.addEventListener('click', () => {
            const name = card.dataset.name;
            state.currentView = 'detail';
            state.currentAnalyzer = name;
            renderSidebar();
            renderDetail(name);
        });
    });
}

/* ===== Detail View ===== */
async function renderDetail(name) {
    const content = document.getElementById('content');
    content.innerHTML = `<div class="loading">加载中...</div>`;

    let paramSpec = null;
    let report = null;
    try {
        [paramSpec, report] = await Promise.all([api.params(name), api.latestByName(name)]);
    } catch (e) {
        content.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e))}</div>`;
        return;
    }

    let paramsHtml = '';
    if (paramSpec && paramSpec.params) {
        for (const [key, spec] of Object.entries(paramSpec.params)) {
            if (spec.type === 'select' && Array.isArray(spec.options)) {
                const options = spec.options.map(o => {
                    const value = String(o);
                    const selected = value === String(spec.default ?? '') ? ' selected' : '';
                    return `<option value="${escHtml(value)}"${selected}>${escHtml(value)}</option>`;
                }).join('');
                paramsHtml += `
                <div class="form-group">
                    <label for="param-${escHtml(key)}">${escHtml(key)}</label>
                    <select id="param-${escHtml(key)}" data-key="${escHtml(key)}" data-type="select">
                        ${options}
                    </select>
                    <span class="form-hint">${escHtml(spec.description || '')}</span>
                </div>`;
                continue;
            }
            const inputType = (spec.type === 'int' || spec.type === 'integer' || spec.type === 'double' || spec.type === 'float' || spec.type === 'number') ? 'number' : 'text';
            const step = (spec.type === 'double' || spec.type === 'float') ? 'step="any"' : '';
            paramsHtml += `
            <div class="form-group">
                <label for="param-${escHtml(key)}">${escHtml(key)}</label>
                <input type="${inputType}" id="param-${escHtml(key)}" data-key="${escHtml(key)}"
                    data-type="${escHtml(spec.type || 'string')}"
                    value="${escHtml(String(spec.default ?? ''))}"
                    placeholder="${escHtml(String(spec.default ?? ''))}" ${step}>
                <span class="form-hint">${escHtml(spec.description || '')}</span>
            </div>`;
        }
    }

    const desc = paramSpec ? escHtml(paramSpec.description || '') : '';

    content.innerHTML = `
        <div class="page-title">${escHtml(name)}</div>
        <div class="detail-section">
            <div class="detail-title">参数配置${desc ? ' — ' + desc : ''}</div>
            <div class="param-form" id="param-form">${paramsHtml || '<span style="color:#aaa">无可配置参数</span>'}</div>
            <div class="detail-actions">
                <button class="btn-primary" id="btn-execute">执行分析</button>
                <button class="btn-default" id="btn-reset">重置参数</button>
            </div>
            <div id="execute-error"></div>
        </div>
        <div class="detail-section" id="result-section">
            <div class="detail-title">分析结果</div>
            <div id="result-content"></div>
        </div>`;

    renderResultTable(report);
    bindDetailEvents(name, paramSpec);
}

/* ===== Result Table ===== */
function renderResultTable(report) {
    const container = document.getElementById('result-content');
    if (!container) return;
    if (!report || !report.coins || report.coins.length === 0) {
        container.innerHTML = `<div class="empty-state">暂无符合条件的交易对</div>`;
        return;
    }

    const hasScore = report.coins.some(c => c.score != null && c.score !== undefined);
    const isReversal = report.analysisType === '反转做多';
    const isFirstYin = report.analysisType === '首阴日';
    const hasTradePlan = isReversal || isFirstYin;
    const isNDayLow = report.analysisType === 'N日区间';
    const isOiDivergence = report.analysisType === '持仓背离';
    const isOiStreak = report.analysisType === 'OI连续上涨';
    // N日区间: 服务端已按"带标记优先 + 贴近低点优先"排好, 不再按涨跌幅重排
    const sorted = isNDayLow ? [...report.coins] : [...report.coins].sort((a, b) => {
        if (hasScore) return (b.score || 0) - (a.score || 0);
        return (b.changePercent || 0) - (a.changePercent || 0);
    });

    let leopardCount = 0;
    let integerCount = 0;

    let rows = '';
    for (const coin of sorted) {
        const pct = coin.changePercent != null ? coin.changePercent : null;
        let pctHtml = '<span class="neutral">--</span>';
        if (pct != null && isNDayLow) {
            // 区间位置(0=最低,100=最高)不是涨跌幅, 不加正负号与红绿色
            pctHtml = `<span class="neutral">${pct.toFixed(1)}%</span>`;
        } else if (pct != null) {
            const cls = pct > 0 ? 'positive' : pct < 0 ? 'negative' : 'neutral';
            const sign = pct > 0 ? '+' : '';
            pctHtml = `<span class="${cls}">${sign}${pct.toFixed(2)}%</span>`;
        }
        let scoreCell = '';
        if (hasScore) {
            const s = coin.score || 0;
            const cls = s >= 80 ? 'score-high' : s >= 60 ? 'score-mid' : 'score-low';
            scoreCell = `<td><span class="score-badge ${cls}">${s}</span></td>`;
        }

        // N日最低: parse detail for low price and date
        let lowPriceCell = '';
        let lowDateCell = '';
        let rowClass = '';
        if (isNDayLow && coin.detail) {
            const d = coin.detail;
            const lowMatch = d.match(/最低([\d.]+)\((\d{2}-\d{2})\)/);
            const lowPrice = lowMatch ? lowMatch[1] : '';
            const lowDate = lowMatch ? lowMatch[2] : '';
            const isLeopard = d.includes('[豹子号]');
            const isInteger = d.includes('[整数关口]');

            if (isLeopard) { rowClass = ' row-leopard'; leopardCount++; }
            else if (isInteger) { rowClass = ' row-integer'; integerCount++; }

            let lpClass = '';
            if (isLeopard) lpClass = ' class="price-leopard"';
            else if (isInteger) lpClass = ' class="price-integer"';
            lowPriceCell = `<td${lpClass}>${lowPrice}</td>`;
            lowDateCell = `<td>${lowDate}</td>`;
        }

        // 带交易计划的分析器(反转做多/首阴日做空): 高亮入场/止盈/止损/盈亏比
        let detailHtml = escHtml(coin.detail || '');
        if (hasTradePlan && coin.detail) {
            detailHtml = escHtml(coin.detail)
                .replace(/做空/g, '<span class="hl-sl">做空</span>')
                .replace(/入场([\d.]+)/g, '<span class="hl-entry">入场$1</span>')
                .replace(/止盈([\d.]+)\(([^)]+)\)/g, '<span class="hl-tp">止盈$1($2)</span>')
                .replace(/止损([\d.]+)\(([^)]+)\)/g, '<span class="hl-sl">止损$1($2)</span>')
                .replace(/盈亏比([\d.]+)/g, '<span class="hl-rr">盈亏比$1</span>')
                .replace(/\[([^\]]+)\]/, '<span class="hl-date">[$1]</span>');
        }

        rows += `<tr class="${rowClass}">
            <td><strong>${escHtml(coin.symbol)}</strong></td>
            <td>${coin.currentPrice != null ? escHtml(String(coin.currentPrice)) : '--'}</td>
            <td>${pctHtml}</td>
            ${scoreCell}
            ${lowPriceCell}
            ${lowDateCell}
            <td class="detail-cell">${detailHtml}</td>
        </tr>`;
    }

    const scoreHeader = hasScore ? '<th>评分</th>' : '';
    const priceHeader = hasTradePlan ? '<th>入场价</th>' : '<th>当前价格</th>';
    const chgHeader = isReversal ? '<th>反转涨幅</th>'
        : isFirstYin ? '<th>首阴跌幅</th>'
        : isNDayLow ? '<th>区间位置</th>'
        : isOiDivergence ? '<th>持仓变化</th>'
        : isOiStreak ? '<th>OI变化</th>'
        : '<th>涨跌幅</th>';
    const nDayHeaders = isNDayLow ? '<th>N日最低</th><th>最低日期</th>' : '';

    let specialSummary = '';
    if (isNDayLow && (leopardCount > 0 || integerCount > 0)) {
        let parts = [];
        if (leopardCount > 0) parts.push(`<span class="tag-leopard">豹子号: ${leopardCount}</span>`);
        if (integerCount > 0) parts.push(`<span class="tag-integer">整数关口: ${integerCount}</span>`);
        specialSummary = `&nbsp;|&nbsp; ${parts.join(' &nbsp; ')}`;
    }

    container.innerHTML = `
        <div class="result-summary">
            分析时间: ${escHtml(formatTime(report.analysisTime))} &nbsp;|&nbsp;
            共分析: ${escHtml(String(report.totalAnalyzed || '--'))} &nbsp;|&nbsp;
            符合条件: <strong>${escHtml(String(report.matchedCount || 0))}</strong>${specialSummary}
        </div>
        <div class="result-table-wrap">
            <table class="result-table">
                <thead><tr>
                    <th>币种</th>${priceHeader}${chgHeader}${scoreHeader}${nDayHeaders}<th>详情</th>
                </tr></thead>
                <tbody>${rows}</tbody>
            </table>
        </div>`;
}

/* ===== Bind Detail Events ===== */
function bindDetailEvents(name, paramSpec) {
    const btnExecute = document.getElementById('btn-execute');
    const btnReset = document.getElementById('btn-reset');
    const errDiv = document.getElementById('execute-error');

    if (btnExecute) {
        btnExecute.addEventListener('click', async () => {
            errDiv.innerHTML = '';
            const params = {};
            if (paramSpec && paramSpec.params) {
                document.querySelectorAll('#param-form [data-key]').forEach(input => {
                    const key = input.dataset.key;
                    const type = input.dataset.type;
                    const val = input.value.trim();
                    if (val === '') return;
                    if (type === 'integer' || type === 'int') {
                        const n = parseInt(val, 10);
                        if (!Number.isNaN(n)) params[key] = n;
                    } else if (type === 'number' || type === 'double' || type === 'float') {
                        const n = parseFloat(val);
                        if (!Number.isNaN(n)) params[key] = n;
                    } else if (type === 'boolean') {
                        params[key] = val === 'true';
                    } else {
                        params[key] = val;
                    }
                });
            }
            btnExecute.disabled = true;
            btnExecute.textContent = '执行中...';
            let rateLimited = false;
            try {
                const report = await api.sync(name, params);
                state.latestReports[name] = report;
                renderSidebar();
                renderResultTable(report);
                btnExecute.disabled = false;
                btnExecute.textContent = '执行分析';
            } catch (e) {
                rateLimited = e.message === 'rate_limited';
                if (rateLimited) {
                    errDiv.innerHTML = `<div class="error-msg">请求过于频繁，请稍后再试 (10秒冷却)</div>`;
                } else {
                    errDiv.innerHTML = `<div class="error-msg">执行失败: ${escHtml(String(e))}</div>`;
                }
                setTimeout(() => {
                    if (btnExecute) {
                        btnExecute.disabled = false;
                        btnExecute.textContent = '执行分析';
                    }
                }, 10000);
            }
        });
    }

    if (btnReset && paramSpec && paramSpec.params) {
        btnReset.addEventListener('click', () => {
            document.querySelectorAll('#param-form [data-key]').forEach(input => {
                const key = input.dataset.key;
                const spec = paramSpec.params[key];
                if (spec) input.value = String(spec.default ?? '');
            });
        });
    }

}

/* ===== Market: 多空比 (排名 + 单币快照) ===== */
function renderMarketLsr() {
    const content = document.getElementById('content');
    const typeOptions = Object.entries(RATIO_LABELS)
        .map(([k, v]) => `<option value="${k}"${state.lsrType === k ? ' selected' : ''}>${escHtml(v)}</option>`)
        .join('');
    content.innerHTML = `
        <div class="page-title">多空比</div>
        <div class="detail-section">
            <div class="market-toolbar">
                <select id="lsr-type" class="toolbar-select">${typeOptions}</select>
                <input type="number" id="lsr-limit" class="toolbar-input" value="${state.marketLimit}" min="1" max="500">
                <button class="btn-primary" id="lsr-go">查询排名</button>
                <span class="toolbar-sep"></span>
                <input type="text" id="lsr-symbol" class="toolbar-input wide" placeholder="单币查询 如 BTCUSDT">
                <button class="btn-default" id="lsr-symbol-go">查询单币</button>
            </div>
            <div id="market-result"><div class="loading">加载中...</div></div>
        </div>`;
    document.getElementById('lsr-go').addEventListener('click', () => {
        state.lsrType = document.getElementById('lsr-type').value;
        state.marketLimit = clampLimit(document.getElementById('lsr-limit').value);
        loadLsrRanking();
    });
    const symBox = document.getElementById('lsr-symbol');
    const doSymbol = () => {
        const sym = symBox.value.trim().toUpperCase();
        if (sym) loadSymbolSnapshot(sym);
    };
    document.getElementById('lsr-symbol-go').addEventListener('click', doSymbol);
    symBox.addEventListener('keydown', e => { if (e.key === 'Enter') doSymbol(); });
    loadLsrRanking();
}

async function loadLsrRanking() {
    const box = document.getElementById('market-result');
    if (!box) return;
    box.innerHTML = `<div class="loading">加载中...</div>`;
    try {
        const rows = await marketApi.lsrRanking(state.lsrType, state.marketLimit);
        if (!rows || rows.length === 0) { box.innerHTML = `<div class="empty-state">暂无数据</div>`; return; }
        let trs = '';
        rows.forEach((r, i) => {
            trs += `<tr>
                <td>${i + 1}</td>
                <td><strong>${escHtml(r.symbol)}</strong></td>
                <td>${(r.ratioValue ?? 0).toFixed(4)}</td>
                <td>${escHtml(String(r.longValue ?? '--'))}</td>
                <td>${escHtml(String(r.shortValue ?? '--'))}</td>
                <td>${escHtml(formatTime(r.timestamp))}</td>
            </tr>`;
        });
        box.innerHTML = `
            <div class="result-summary">${escHtml(RATIO_LABELS[state.lsrType])} 排名(降序) · 共 ${rows.length} 条</div>
            <div class="result-table-wrap"><table class="result-table">
                <thead><tr><th>#</th><th>币种</th><th>多空比</th><th>多头侧</th><th>空头侧</th><th>时间</th></tr></thead>
                <tbody>${trs}</tbody></table></div>`;
    } catch (e) {
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e))}</div>`;
    }
}

async function loadSymbolSnapshot(symbol) {
    const box = document.getElementById('market-result');
    if (!box) return;
    box.innerHTML = `<div class="loading">加载中...</div>`;
    try {
        const [lsrMap, tk, pm] = await Promise.all([
            marketApi.lsr(symbol), marketApi.tickerOne(symbol), marketApi.premiumOne(symbol)
        ]);
        let lsrRows = '';
        for (const [type, label] of Object.entries(RATIO_LABELS)) {
            const arr = (lsrMap && lsrMap[type]) || [];
            const latest = arr.length ? arr[arr.length - 1] : null;
            lsrRows += `<tr>
                <td>${escHtml(label)}</td>
                <td>${latest ? (latest.ratioValue ?? 0).toFixed(4) : '--'}</td>
                <td>${latest ? escHtml(String(latest.longValue)) : '--'}</td>
                <td>${latest ? escHtml(String(latest.shortValue)) : '--'}</td>
            </tr>`;
        }
        const tkHtml = tk
            ? `现价 ${escHtml(tk.lastPrice)} · 24h ${pctSpan(tk.priceChangePercentNum)} · 成交额 ${fmtVol(tk.quoteVolumeNum)}`
            : '无 24h 行情';
        const pmHtml = pm
            ? `标记价 ${escHtml(pm.markPrice)} · 资金费率 ${pctSpan((pm.lastFundingRateNum || 0) * 100, 4)} · 下次结算 ${escHtml(formatTime(pm.nextFundingTime))}`
            : '无标记价数据';
        box.innerHTML = `
            <div class="result-summary"><strong>${escHtml(symbol)}</strong> 单币快照<br>${tkHtml}<br>${pmHtml}</div>
            <div class="result-table-wrap"><table class="result-table">
                <thead><tr><th>多空比类型</th><th>最新值</th><th>多头侧</th><th>空头侧</th></tr></thead>
                <tbody>${lsrRows}</tbody></table></div>`;
    } catch (e) {
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e))}</div>`;
    }
}

/* ===== Market: 24h 行情榜 (涨幅/跌幅/成交额) ===== */
function renderTickerBoard(kind) {
    const content = document.getElementById('content');
    content.innerHTML = `
        <div class="page-title">${escHtml(TICKER_TITLES[kind])}</div>
        <div class="detail-section">
            <div class="market-toolbar">
                <label class="toolbar-label">条数</label>
                <input type="number" id="tk-limit" class="toolbar-input" value="${state.marketLimit}" min="1" max="500">
                <button class="btn-primary" id="tk-go">刷新</button>
            </div>
            <div id="market-result"><div class="loading">加载中...</div></div>
        </div>`;
    document.getElementById('tk-go').addEventListener('click', () => {
        state.marketLimit = clampLimit(document.getElementById('tk-limit').value);
        loadTicker(kind);
    });
    loadTicker(kind);
}

async function loadTicker(kind) {
    const box = document.getElementById('market-result');
    if (!box) return;
    box.innerHTML = `<div class="loading">加载中...</div>`;
    try {
        const rows = await marketApi.ticker(kind, state.marketLimit);
        if (!rows || rows.length === 0) { box.innerHTML = `<div class="empty-state">暂无数据</div>`; return; }
        let trs = '';
        rows.forEach((r, i) => {
            trs += `<tr>
                <td>${i + 1}</td>
                <td><strong>${escHtml(r.symbol)}</strong></td>
                <td>${escHtml(r.lastPrice)}</td>
                <td>${pctSpan(r.priceChangePercentNum)}</td>
                <td>${fmtVol(r.quoteVolumeNum)}</td>
            </tr>`;
        });
        box.innerHTML = `
            <div class="result-summary">共 ${rows.length} 条</div>
            <div class="result-table-wrap"><table class="result-table">
                <thead><tr><th>#</th><th>币种</th><th>现价</th><th>24h涨跌</th><th>成交额(USDT)</th></tr></thead>
                <tbody>${trs}</tbody></table></div>`;
    } catch (e) {
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e))}</div>`;
    }
}

/* ===== Market: 资金费率榜 ===== */
function renderFunding() {
    const content = document.getElementById('content');
    content.innerHTML = `
        <div class="page-title">资金费率榜</div>
        <div class="detail-section">
            <div class="market-toolbar">
                <select id="fd-order" class="toolbar-select">
                    <option value="desc"${state.fundingOrder === 'desc' ? ' selected' : ''}>最高在前</option>
                    <option value="asc"${state.fundingOrder === 'asc' ? ' selected' : ''}>最低/最负在前</option>
                </select>
                <input type="number" id="fd-limit" class="toolbar-input" value="${state.marketLimit}" min="1" max="500">
                <button class="btn-primary" id="fd-go">刷新</button>
            </div>
            <div id="market-result"><div class="loading">加载中...</div></div>
        </div>`;
    document.getElementById('fd-go').addEventListener('click', () => {
        state.fundingOrder = document.getElementById('fd-order').value;
        state.marketLimit = clampLimit(document.getElementById('fd-limit').value);
        loadFunding();
    });
    loadFunding();
}

async function loadFunding() {
    const box = document.getElementById('market-result');
    if (!box) return;
    box.innerHTML = `<div class="loading">加载中...</div>`;
    try {
        const rows = await marketApi.funding(state.marketLimit, state.fundingOrder);
        if (!rows || rows.length === 0) { box.innerHTML = `<div class="empty-state">暂无数据</div>`; return; }
        let trs = '';
        rows.forEach((r, i) => {
            trs += `<tr>
                <td>${i + 1}</td>
                <td><strong>${escHtml(r.symbol)}</strong></td>
                <td>${pctSpan((r.lastFundingRateNum || 0) * 100, 4)}</td>
                <td>${escHtml(r.markPrice)}</td>
                <td>${escHtml(formatTime(r.nextFundingTime))}</td>
            </tr>`;
        });
        box.innerHTML = `
            <div class="result-summary">共 ${rows.length} 条 · 资金费每 8 小时结算</div>
            <div class="result-table-wrap"><table class="result-table">
                <thead><tr><th>#</th><th>币种</th><th>资金费率</th><th>标记价</th><th>下次结算</th></tr></thead>
                <tbody>${trs}</tbody></table></div>`;
    } catch (e) {
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e))}</div>`;
    }
}

/* ===== Market: 异动预警 ===== */
const ALERT_TYPES = {
    PUMP: { label: '放量拉升', cls: 'pump' },
    DUMP: { label: '放量下杀', cls: 'dump' },
    VOL: { label: '单纯放量', cls: 'vol' },
    OI: { label: '持仓突变', cls: 'oi' }
};

function renderAlert() {
    const content = document.getElementById('content');
    content.innerHTML = `
        <div class="page-title">异动预警</div>
        <div class="detail-section">
            <div class="flow-hint">
                扫描窗口 26 小时，用<strong>已收盘的小时线</strong>判断（避免半根量误判）。每 60 秒自动刷新。
                规则：拉升/下杀 = 1h 涨跌 ≥8% 且 量比 ≥5；单纯放量 = 量比 ≥10；持仓突变 = OI 1h 变化 ≥15%。
                24h 成交额低于 300 万的币不参与（避免小盘噪声）。
            </div>
            <div class="market-toolbar" style="margin-top:10px">
                <label class="toolbar-label">回溯</label>
                <select id="al-hours" class="toolbar-select">
                    <option value="6">近 6 小时</option>
                    <option value="12">近 12 小时</option>
                    <option value="24">近 24 小时</option>
                </select>
                <button class="btn-primary" id="al-go">立即刷新</button>
            </div>
            <div id="market-result"><div class="loading">扫描中…</div></div>
        </div>`;
    const sel = document.getElementById('al-hours');
    sel.value = String(state.alertHours);
    sel.addEventListener('change', () => {
        state.alertHours = parseInt(sel.value, 10) || 12;
        loadAlerts();
    });
    document.getElementById('al-go').addEventListener('click', loadAlerts);
    loadAlerts();
}

async function loadAlerts() {
    if (state.currentView !== 'market-alert') return;
    const box = document.getElementById('market-result');
    if (!box) return;
    if (state.alertTimer) { clearTimeout(state.alertTimer); state.alertTimer = null; }

    try {
        const rows = await marketApi.alerts(state.alertHours);
        if (state.currentView !== 'market-alert') return;
        const now = new Date().toLocaleTimeString('zh-CN', { hour12: false });
        if (!rows || rows.length === 0) {
            box.innerHTML = `<div class="result-summary">所选时间范围内没有触发任何信号 · 更新于 ${now}</div>
                <div class="empty-state">市场平静</div>`;
        } else {
            const trs = rows.map(r => {
                const t = ALERT_TYPES[r.type] || { label: String(r.type || ''), cls: 'vol' };
                const d = new Date(r.time);
                const tm = `${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')} ${String(d.getHours()).padStart(2, '0')}:00`;
                return `<tr class="alert-row" data-symbol="${escHtml(r.symbol)}" style="cursor:pointer">
                    <td>${tm}</td>
                    <td><strong>${escHtml(r.symbol)}</strong></td>
                    <td><span class="alert-tag ${escHtml(t.cls)}">${escHtml(t.label)}</span></td>
                    <td>${fmtNum(r.price)}</td>
                    <td>${pctSpan(r.chg1h * 100, 2)}</td>
                    <td>${r.volRatio.toFixed(1)}x</td>
                    <td>${fmtNum(r.quote24h / 10000)} 万</td>
                    <td>${pctSpan(r.oiChg1h * 100, 1)}</td>
                    <td>${pctSpan(r.funding * 100, 4)}</td>
                </tr>`;
            }).join('');
            box.innerHTML = `
                <div class="result-summary">共 ${rows.length} 条信号 · 更新于 ${now} · 点行看该币资金流</div>
                <div class="result-table-wrap"><table class="result-table">
                    <thead><tr><th>时间</th><th>币种</th><th>类型</th><th>价格</th><th>1h</th>
                    <th>量比</th><th>24h 成交</th><th>OI 1h</th><th>费率</th></tr></thead>
                    <tbody>${trs}</tbody></table></div>`;
            box.querySelectorAll('.alert-row').forEach(tr => tr.addEventListener('click', () => {
                state.flowSymbol = tr.dataset.symbol;
                state.currentView = 'market-flow';
                renderSidebar();
                renderCurrentView();
            }));
        }
    } catch (e) {
        if (state.currentView !== 'market-alert') return;
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e))}</div>`;
    }
    if (state.currentView === 'market-alert') {
        state.alertTimer = setTimeout(loadAlerts, 60000);
    }
}

/* ===== Market: 4h K线连涨告警 ===== */
function renderFourHourRise() {
    const content = document.getElementById('content');
    // 每次进入页面回到配置默认值
    state.fourHourRisePeriod = null;
    content.innerHTML = `
        <div class="page-title">4h 连涨告警</div>
        <div class="detail-section">
            <div class="flow-hint">
                口径：全市场合约最近 N 根<strong>已收盘</strong> 4h K 线全部 <code>close &gt; open</code>（按配置过滤 24h 成交额、累计涨幅、末根放量与相对 BTC 超额强度）。
                后台定时任务每 4 小时（北京时间 <code>00:05 / 04:05 / 08:05 / 12:05 / 16:05 / 20:05</code>）自动扫描并在命中时发送汇总邮件；同一 4h 收盘窗口不重复发信。
            </div>
            <div id="fhr-mail-banner" class="mail-status-banner">邮件状态：加载中…</div>
            <div class="market-toolbar" style="margin-top:10px">
                <label class="toolbar-label">连涨根数</label>
                <select id="fhr-periods" class="toolbar-select">
                    <option value="">加载中…</option>
                </select>
                <input type="text" id="fhr-search" class="toolbar-input" style="width:150px"
                    placeholder="搜币种 (如 EVAA)" value="${escHtml(state.fourHourRiseSearch || '')}">
                <button class="btn-primary" id="fhr-go">立即扫描</button>
                <button class="btn-default" id="fhr-send-mail">发送告警邮件</button>
            </div>
            <div id="fhr-status" class="hr-status" style="display:none"></div>
            <div id="market-result"><div class="loading">扫描中…</div></div>
        </div>`;

    const sel = document.getElementById('fhr-periods');
    sel.addEventListener('change', () => {
        state.fourHourRisePeriod = parseInt(sel.value, 10) || null;
        loadFourHourRise(false);
    });

    const searchInput = document.getElementById('fhr-search');
    searchInput.addEventListener('input', () => {
        state.fourHourRiseSearch = (searchInput.value || '').trim().toUpperCase();
        if (state.fourHourRiseLastData) {
            renderFourHourRiseTable(state.fourHourRiseLastData);
        }
    });

    document.getElementById('fhr-go').addEventListener('click', () => loadFourHourRise(true));
    document.getElementById('fhr-send-mail').addEventListener('click', async () => {
        const btn = document.getElementById('fhr-send-mail');
        const status = document.getElementById('fhr-status');
        btn.disabled = true;
        btn.textContent = '发送中…';
        status.style.display = '';
        status.textContent = '正在发送 4h 连涨告警邮件…';
        try {
            const res = await marketApi.sendFourHourRiseMail(state.fourHourRisePeriod);
            status.textContent = `邮件发送成功：${res.message || '已发送'}`;
            if (res.mailStatus && state.fourHourRiseLastData) {
                state.fourHourRiseLastData.mailStatus = res.mailStatus;
                updateFourHourMailBanner(res.mailStatus);
            }
        } catch (e) {
            status.textContent = `邮件发送失败：${e.message || e}`;
        } finally {
            btn.disabled = false;
            btn.textContent = '发送告警邮件';
        }
    });

    loadFourHourRise(false);
}

function applyFourHourRiseOptions(r) {
    const sel = document.getElementById('fhr-periods');
    if (!sel || !r) return;
    const min = r.minPeriods || 2;
    const max = r.maxPeriods || 10;
    let html = '';
    for (let i = min; i <= max; i++) {
        html += `<option value="${i}">连续 ${i} 根 4h (${i * 4}小时)</option>`;
    }
    sel.innerHTML = html;
    sel.value = String(r.periods);
}

function setFourHourRiseBusy(busy) {
    const btn = document.getElementById('fhr-go');
    if (btn) {
        btn.disabled = busy;
        btn.textContent = busy ? '扫描中…' : '立即扫描';
    }
    const sel = document.getElementById('fhr-periods');
    if (sel) sel.disabled = busy;
    const status = document.getElementById('fhr-status');
    if (status) {
        status.style.display = busy ? '' : 'none';
        status.textContent = busy ? '正在扫描全市场 4h K 线，完成后自动刷新…' : '';
    }
}

function updateFourHourMailBanner(mailStatus) {
    const banner = document.getElementById('fhr-mail-banner');
    if (!banner || !mailStatus) return;
    const badgeCls = mailStatus.configured
        ? (mailStatus.enabled ? 'mail-badge on' : 'mail-badge manual')
        : 'mail-badge off';
    const badgeLabel = mailStatus.configured
        ? (mailStatus.enabled ? '定时邮件已启用' : '仅手动发信')
        : 'SMTP未配置';
    banner.innerHTML = `<span class="${badgeCls}">${escHtml(badgeLabel)}</span>
        <span>${escHtml(mailStatus.statusText || '')}</span>`;
}

async function loadFourHourRise(refresh, silent) {
    if (state.currentView !== 'market-four-hour-rise') return;
    const box = document.getElementById('market-result');
    if (!box) return;
    if (state.fourHourRiseTimer) { clearTimeout(state.fourHourRiseTimer); state.fourHourRiseTimer = null; }
    const requestedPeriods = state.fourHourRisePeriod;
    const seq = (state.fourHourRiseSeq || 0) + 1;
    state.fourHourRiseSeq = seq;
    if (!silent) setFourHourRiseBusy(true);
    try {
        const r = await marketApi.fourHourRise(requestedPeriods, refresh);
        if (state.currentView !== 'market-four-hour-rise' || seq !== state.fourHourRiseSeq) return;
        if (requestedPeriods == null) {
            // 首次加载：采用后端配置值，并据此生成下拉
            state.fourHourRisePeriod = r.periods;
            applyFourHourRiseOptions(r);
        }
        state.fourHourRiseLastData = r;
        updateFourHourMailBanner(r.mailStatus);
        renderFourHourRiseTable(r);
    } catch (e) {
        if (state.currentView !== 'market-four-hour-rise' || seq !== state.fourHourRiseSeq) return;
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e.message || e))}</div>`;
    } finally {
        if (seq === state.fourHourRiseSeq) setFourHourRiseBusy(false);
    }
    state.fourHourRiseTimer = setTimeout(() => loadFourHourRise(false, true), 60000);
}

function renderFourHourRiseTable(r) {
    const box = document.getElementById('market-result');
    if (!box || !r) return;
    const scanned = new Date(r.scannedAt).toLocaleString('zh-CN');
    const kw = (state.fourHourRiseSearch || '').trim().toUpperCase();
    const allMatches = r.matches || [];
    const filtered = kw ? allMatches.filter(m => m.symbol.toUpperCase().includes(kw)) : allMatches;

    if (filtered.length === 0) {
        box.innerHTML = `<div class="result-summary">共 ${r.matchedCount} 个命中${kw ? ` (过滤后 0 个)` : ''} · 扫描 ${r.totalSymbols} 个币 · 扫描于 ${scanned}</div>
            <div class="empty-state">没有符合条件的币种</div>`;
        return;
    }

    const trs = filtered.map((m, idx) => {
        const endStr = new Date(m.windowEnd + 1).toLocaleString('zh-CN', { hour12: false });
        const badge = m.confluenceTag
            ? ` <span class="wf-badge">${escHtml(m.confluenceTag.replace('🔥', ''))}</span>`
            : '';
        const excessCell = Number.isFinite(m.excessOverBtcPercent) ? pctSpan(m.excessOverBtcPercent * 100, 2) : '--';
        const volRatioCell = Number.isFinite(m.lastBarVolumeRatio) ? `${m.lastBarVolumeRatio.toFixed(1)}x` : '--';
        return `<tr class="fhr-row${m.confluenceTag ? ' wf-hit-row' : ''}" data-symbol="${escHtml(m.symbol)}" style="cursor:pointer">
            <td>${idx + 1}</td>
            <td><strong>${escHtml(m.symbol)}</strong>${badge}</td>
            <td>${fmtNum(m.price)}</td>
            <td>${pctSpan(m.windowChangePercent * 100, 2)}</td>
            <td>${excessCell}</td>
            <td>${pctSpan(m.prevBarChangePercent * 100, 2)}</td>
            <td>${pctSpan(m.lastBarChangePercent * 100, 2)}</td>
            <td>${volRatioCell}</td>
            <td><span class="streak-pill">${m.streak}根</span> ${pctSpan(m.streakChangePercent * 100, 2)}</td>
            <td>${fmtVol(m.lastBarQuoteVolume)}</td>
            <td>${fmtVol(m.quoteVolume24h)}</td>
            <td>${endStr}</td>
        </tr>`;
    }).join('');

    box.innerHTML = `
        <div class="result-summary">共 ${r.matchedCount} 个命中${kw ? ` (筛选显示 ${filtered.length} 个)` : ''} · 扫描 ${r.totalSymbols} 个币 ·
            过期跳过 ${r.skippedStale || 0} 个 · 扫描于 ${scanned} · 点行看资金流</div>
        <div class="result-table-wrap"><table class="result-table">
            <thead><tr>
                <th>#</th>
                <th>币种</th>
                <th>现价</th>
                <th>${r.periods}根4h涨幅</th>
                <th>相对BTC</th>
                <th>前一根4h</th>
                <th>最新4h</th>
                <th>最新量比</th>
                <th>实际连阳(累计)</th>
                <th>最新4h成交额</th>
                <th>24h成交额</th>
                <th>窗口收盘</th>
            </tr></thead>
            <tbody>${trs}</tbody></table></div>`;
    box.querySelectorAll('.fhr-row').forEach(tr => tr.addEventListener('click', () => {
        state.flowSymbol = tr.dataset.symbol;
        state.currentView = 'market-flow';
        renderSidebar();
        renderCurrentView();
    }));
}

/* ===== Market: 核心共振工作流总览 ===== */
const workflowApi = {
    async dashboard() {
        const res = await fetch('/api/workflow/dashboard');
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        return res.json();
    },
    async run() {
        const res = await fetch('/api/workflow/run', { method: 'POST' });
        if (!res.ok) throw new Error(formatHttpError(res, `HTTP ${res.status}`));
        return res.json();
    },
    async sendDigest() {
        const res = await fetch('/api/workflow/send-digest', { method: 'POST' });
        const body = await res.json().catch(() => ({}));
        if (res.status === 401) {
            return { ok: false, success: false, message: formatHttpError(res) };
        }
        return { ok: res.ok, ...body };
    },
    async emailLogs(scene, keyword, limit) {
        const q = new URLSearchParams();
        if (scene && scene !== 'ALL') q.set('scene', scene);
        if (keyword) q.set('keyword', keyword);
        q.set('limit', String(limit || 50));
        const res = await fetch(`/api/workflow/email-logs?${q.toString()}`);
        if (!res.ok) throw new Error(formatHttpError(res, `HTTP ${res.status}`));
        return res.json();
    },
    async emailLogDetail(batchNo) {
        const res = await fetch(`/api/workflow/email-logs/${encodeURIComponent(batchNo)}`);
        if (!res.ok) throw new Error(formatHttpError(res, `HTTP ${res.status}`));
        return res.json();
    }
};

/* ===== Market: 邮件推送记录 & 回溯查询 ===== */
function renderEmailLogs() {
    const content = document.getElementById('content');
    content.innerHTML = `
        <div class="page-title">邮件推送记录（回溯存档）</div>
        <div class="detail-section">
            <div class="flow-hint">
                每次发送的告警与早报邮件均已自动落库并分配唯一<strong>回溯标号</strong>（如 <code>SC-</code> 共振、<code>4H-</code> 连涨、<code>DY-</code> 早报），
                支持按标号或币种检索，点击任意行可预览原始推送内容。
            </div>
            <div class="market-toolbar" style="margin-top:10px">
                <label class="toolbar-label">场景</label>
                <select id="el-scene" class="toolbar-select">
                    <option value="ALL">全部</option>
                    <option value="S级共振告警">S级共振告警</option>
                    <option value="突发异动快报">突发异动快报</option>
                    <option value="4h连涨告警">4h连涨告警</option>
                    <option value="每日早报">每日早报</option>
                </select>
                <input type="text" id="el-keyword" class="toolbar-input wide" placeholder="搜索标号 / 币种 / 标题">
                <button class="btn-primary" id="el-go">查询</button>
            </div>
            <div id="email-log-list"><div class="loading">加载推送记录…</div></div>
        </div>
        <div id="email-log-preview" class="detail-section" style="display:none"></div>`;
    document.getElementById('el-go').addEventListener('click', loadEmailLogs);
    document.getElementById('el-scene').addEventListener('change', loadEmailLogs);
    document.getElementById('el-keyword').addEventListener('keydown', e => {
        if (e.key === 'Enter') loadEmailLogs();
    });
    loadEmailLogs();
}

async function loadEmailLogs() {
    if (state.currentView !== 'market-email-logs') return;
    const box = document.getElementById('email-log-list');
    if (!box) return;
    const scene = document.getElementById('el-scene')?.value || 'ALL';
    const keyword = document.getElementById('el-keyword')?.value.trim() || '';
    try {
        const rows = await workflowApi.emailLogs(scene, keyword, 100);
        if (state.currentView !== 'market-email-logs') return;
        if (!rows || rows.length === 0) {
            box.innerHTML = '<div class="empty-state">暂无匹配的推送记录（触发邮件发送后会自动记录到这里）</div>';
            return;
        }
        const trs = rows.map(r => {
            const timeStr = new Date(r.createdAt).toLocaleString('zh-CN', { hour12: false });
            const statusHtml = r.success
                ? '<span class="positive">成功</span>'
                : '<span class="negative">失败</span>';
            const syms = r.symbols ? (r.symbols.length > 60 ? r.symbols.slice(0, 60) + '…' : r.symbols) : '--';
            return `<tr class="el-row" data-batch="${escHtml(r.batchNo)}" style="cursor:pointer">
                <td><code>${escHtml(r.batchNo)}</code></td>
                <td>${escHtml(r.scene)}</td>
                <td>${r.matchedCount}</td>
                <td class="wf-note-dim">${escHtml(syms)}</td>
                <td>${statusHtml}</td>
                <td>${escHtml(r.subject)}</td>
                <td>${timeStr}</td>
            </tr>`;
        }).join('');
        box.innerHTML = `<div class="result-table-wrap"><table class="result-table">
            <thead><tr><th>回溯标号</th><th>场景</th><th>命中数</th><th>涉及币种</th><th>状态</th><th>邮件标题</th><th>推送时间</th></tr></thead>
            <tbody>${trs}</tbody></table></div>`;
        box.querySelectorAll('.el-row').forEach(tr => tr.addEventListener('click', () => loadEmailLogDetail(tr.dataset.batch)));
    } catch (e) {
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e.message || e))}</div>`;
    }
}

async function loadEmailLogDetail(batchNo) {
    const preview = document.getElementById('email-log-preview');
    if (!preview) return;
    preview.style.display = '';
    preview.innerHTML = '<div class="loading">加载邮件正文…</div>';
    try {
        const d = await workflowApi.emailLogDetail(batchNo);
        const timeStr = new Date(d.createdAt).toLocaleString('zh-CN', { hour12: false });
        preview.innerHTML = `
            <div class="detail-title">标号 ${escHtml(d.batchNo)} · ${escHtml(d.scene)}</div>
            <div class="flow-hint">
                <strong>推送时间：</strong>${timeStr} ·
                <strong>收件人：</strong>${escHtml(d.recipients || '--')} ·
                <strong>状态：</strong>${escHtml(d.sendMessage || '')}<br>
                <strong>涉及币种 (${d.matchedCount})：</strong><code>${escHtml(d.symbols || '无')}</code>
            </div>
            <iframe id="el-iframe" sandbox="" style="width:100%;min-height:420px;border:1px solid var(--border);border-radius:4px;background:#fff;"></iframe>`;
        const iframe = document.getElementById('el-iframe');
        if (iframe) iframe.srcdoc = d.htmlBody || '<p>无正文</p>';
        preview.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    } catch (e) {
        preview.innerHTML = `<div class="error-msg">读取详情失败: ${escHtml(String(e.message || e))}</div>`;
    }
}

function renderWorkflow() {
    const content = document.getElementById('content');
    content.innerHTML = `
        <div class="page-title">跨策略共振工作流</div>
        <div class="detail-section">
            <div class="flow-hint">
                闭环流水线：<strong>08:15 建潜伏池</strong>（底部吸筹 + 持仓背离偏多） + <strong>每小时 :12 散户空头拥挤</strong>
                → <strong>盘中点火扫描</strong>（放量突破 / 高位旗形 / 突破回踩 / 4h连涨）→ 命中交集即标为
                <strong class="wf-source">S级共振</strong> 并即时发邮件告警（12h防重）。
            </div>
            <div class="market-toolbar" style="margin-top:10px;gap:8px;flex-wrap:wrap">
                <button class="btn-primary" id="wf-run">一键运行完整工作流</button>
                <button class="btn-small" id="wf-refresh">刷新视图</button>
                <button class="btn-small" id="wf-digest">发送今日早报邮件</button>
                <span id="wf-status" class="flow-hint" style="margin:0"></span>
            </div>
            <div id="workflow-body" style="margin-top:12px"><div class="loading">加载工作流状态…</div></div>
        </div>`;
    document.getElementById('wf-run').addEventListener('click', async () => {
        const st = document.getElementById('wf-status');
        try {
            const res = await workflowApi.run();
            if (st) st.textContent = res.message || '已触发';
            loadWorkflow(true);
        } catch (e) {
            if (st) st.textContent = '触发失败: ' + e.message;
        }
    });
    document.getElementById('wf-refresh').addEventListener('click', () => {
        const st = document.getElementById('wf-status');
        if (st) st.textContent = '刷新中…';
        loadWorkflow(false);
    });
    document.getElementById('wf-digest').addEventListener('click', async () => {
        const st = document.getElementById('wf-status');
        if (st) st.textContent = '正在发送早报邮件…';
        try {
            const res = await workflowApi.sendDigest();
            const msg = res.message || res.error || (res.success ? '早报已发送' : '发送失败');
            if (st) st.textContent = (res.success ? '✅ ' : '⚠️ ') + msg;
            loadWorkflow(false);
        } catch (e) {
            if (st) st.textContent = '⚠️ 发送失败: ' + e.message;
        }
    });
    loadWorkflow(false);
}

async function loadWorkflow(fastPoll) {
    if (state.currentView !== 'market-workflow') return;
    if (state.workflowTimer) { clearTimeout(state.workflowTimer); state.workflowTimer = null; }
    const box = document.getElementById('workflow-body');
    const stEl = document.getElementById('wf-status');
    const runBtn = document.getElementById('wf-run');
    if (!box) return;
    try {
        const d = await workflowApi.dashboard();
        if (state.currentView !== 'market-workflow') return;
        const st = d.status || {};
        if (runBtn) {
            runBtn.disabled = !!st.running;
            runBtn.textContent = st.running ? '工作流执行中…' : '一键运行完整工作流';
        }
        const lastRun = st.lastRunAt ? new Date(st.lastRunAt).toLocaleString('zh-CN', { hour12: false }) : '尚未完成';
        if (stEl && !stEl.textContent.startsWith('✅') && !stEl.textContent.startsWith('⚠️')) {
            stEl.textContent = `状态：${st.lastRunStatus || '--'} · 最近完成：${lastRun} · 早报：${st.lastDigestDate || '未发'}`;
        }

        const hits = d.confluenceHits || [];
        const wl = d.watchlist || {};
        const accum = wl.accumulation || [];
        const oiLong = wl.oiLong || [];
        const retail = wl.retailShort || [];
        const fy = d.firstYin || [];

        const renderFlowLinkRows = (rows, colsHtml) => rows.length === 0
            ? '<div class="empty-state" style="padding:14px">暂无命中</div>'
            : `<div class="result-table-wrap"><table class="result-table">${colsHtml}</table></div>`;

        const hitTable = renderFlowLinkRows(hits, `
            <thead><tr><th>币种</th><th>点火形态</th><th>共振来源</th><th>现价</th><th>涨跌</th><th>详情</th></tr></thead>
            <tbody>${hits.map(h => `
                <tr class="wf-row wf-hit-row" data-symbol="${escHtml(h.symbol)}" style="cursor:pointer">
                    <td><strong>${escHtml(h.symbol)}</strong></td>
                    <td class="wf-trigger">${escHtml(h.triggerType)}</td>
                    <td class="wf-source">${escHtml((h.confluenceTag || '').replace('🔥', ''))}</td>
                    <td>${fmtNum(h.price)}</td>
                    <td>${pctSpan((h.changePercent || 0) * 100, 2)}</td>
                    <td class="wf-note-dim">${escHtml(h.detail || '')}</td>
                </tr>`).join('')}</tbody>`);

        const renderPoolTable = (items) => renderFlowLinkRows(items, `
            <thead><tr><th>币种</th><th>现价</th><th>评分</th><th>明细 / 盯盘点火线</th></tr></thead>
            <tbody>${items.map(it => `
                <tr class="wf-row" data-symbol="${escHtml(it.symbol)}" style="cursor:pointer">
                    <td><strong>${escHtml(it.symbol)}</strong></td>
                    <td>${it.price ? fmtNum(it.price) : '--'}</td>
                    <td>${it.score != null ? it.score : '-'}</td>
                    <td class="wf-note-dim">${escHtml(it.detail || '')}</td>
                </tr>`).join('')}</tbody>`);

        const fyTable = renderFlowLinkRows(fy, `
            <thead><tr><th>币种</th><th>入场价</th><th>见顶分</th><th>做空 / 止盈止损计划</th></tr></thead>
            <tbody>${fy.map(c => `
                <tr class="wf-row" data-symbol="${escHtml(c.symbol)}" style="cursor:pointer">
                    <td><strong>${escHtml(c.symbol)}</strong></td>
                    <td>${fmtNum(c.currentPrice)}</td>
                    <td>${c.score != null ? c.score : '-'}</td>
                    <td class="wf-note-dim">${escHtml(c.detail || '')}</td>
                </tr>`).join('')}</tbody>`);

        box.innerHTML = `
            <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:10px;margin-bottom:14px">
                <div class="stat-card"><div class="stat-label">当前共振信号</div><div class="stat-value hit">${hits.length}</div></div>
                <div class="stat-card"><div class="stat-label">底部吸筹 (72h池)</div><div class="stat-value">${accum.length}</div></div>
                <div class="stat-card"><div class="stat-label">持仓偏多 (72h池)</div><div class="stat-value">${oiLong.length}</div></div>
                <div class="stat-card"><div class="stat-label">空头拥挤 (1h池)</div><div class="stat-value">${retail.length}</div></div>
                <div class="stat-card"><div class="stat-label">首阴见顶风控</div><div class="stat-value">${fy.length}</div></div>
            </div>
            <h4 class="wf-title-hit">1. 当前共振点火信号（潜伏池 ∩ 点火器，共 ${hits.length} 条）</h4>
            ${hitTable}
            <h4 class="wf-title-ok">2. 底部吸筹潜伏池（共 ${accum.length} 个）</h4>
            ${renderPoolTable(accum)}
            <h4 class="wf-title-info">3. 持仓背离偏多池（共 ${oiLong.length} 个）</h4>
            ${renderPoolTable(oiLong)}
            <h4 class="wf-title-warn">4. 散户空头拥挤池（共 ${retail.length} 个）</h4>
            ${renderPoolTable(retail)}
            <h4 class="wf-title-risk">5. 首阴日见顶风控（共 ${fy.length} 个）</h4>
            ${fyTable}`;

        box.querySelectorAll('.wf-row').forEach(tr => tr.addEventListener('click', () => {
            state.flowSymbol = tr.dataset.symbol;
            state.currentView = 'market-flow';
            renderSidebar();
            renderCurrentView();
        }));

        const interval = (st.running || fastPoll) ? 4000 : 30000;
        state.workflowTimer = setTimeout(() => loadWorkflow(false), interval);
    } catch (e) {
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e.message || e))}</div>`;
    }
}

/* ===== Market: 小时连涨 + OI 净增 ===== */
function renderHourlyRise() {
    const content = document.getElementById('content');
    content.innerHTML = `
        <div class="page-title">小时连涨 OI 增</div>
        <div class="detail-section">
            <div class="flow-hint">
                口径：最近 N 根<strong>已收盘</strong> 1h K 线全部 <code>close &gt; open</code>，
                且同窗口 <code>sum_open_interest</code>（币数）净增。OI 为整点快照，页面展示实际使用的 OI 区间。
                每小时 :10 自动扫描，页面每 60 秒读一次缓存。
            </div>
            <div class="market-toolbar" style="margin-top:10px">
                <label class="toolbar-label">连涨</label>
                <select id="hr-hours" class="toolbar-select">
                    <option value="2">2 小时</option><option value="3">3 小时</option>
                    <option value="4">4 小时</option><option value="5">5 小时</option>
                    <option value="6">6 小时</option>
                </select>
                <button class="btn-primary" id="hr-go">立即扫描</button>
            </div>
            <div id="hr-status" class="hr-status" style="display:none"></div>
            <div id="market-result"><div class="loading">扫描中…</div></div>
        </div>`;
    const sel = document.getElementById('hr-hours');
    sel.value = String(state.hourlyRisePeriod);
    sel.addEventListener('change', () => {
        state.hourlyRisePeriod = parseInt(sel.value, 10) || 4;
        loadHourlyRise(false);
    });
    document.getElementById('hr-go').addEventListener('click', () => loadHourlyRise(true));
    loadHourlyRise(false);
}

/** 扫描期间给出明确反馈：按钮置灰改文案 + 状态行提示（全市场扫描要 10~20 秒）。 */
function setHourlyRiseBusy(busy) {
    const btn = document.getElementById('hr-go');
    if (btn) {
        btn.disabled = busy;
        btn.textContent = busy ? '扫描中…' : '立即扫描';
    }
    const sel = document.getElementById('hr-hours');
    if (sel) sel.disabled = busy;
    const status = document.getElementById('hr-status');
    if (status) {
        status.style.display = busy ? '' : 'none';
        status.textContent = busy ? '正在扫描全市场（约 10~20 秒），完成后自动刷新…' : '';
    }
}

async function loadHourlyRise(refresh, silent) {
    if (state.currentView !== 'market-hourly-rise') return;
    const box = document.getElementById('market-result');
    if (!box) return;
    if (state.hourlyRiseTimer) { clearTimeout(state.hourlyRiseTimer); state.hourlyRiseTimer = null; }
    const periods = state.hourlyRisePeriod;
    // 请求序号：慢响应回来时若已有更新的请求（重复点击/切周期），丢弃旧结果
    const seq = (state.hourlyRiseSeq || 0) + 1;
    state.hourlyRiseSeq = seq;
    if (!silent) setHourlyRiseBusy(true);
    try {
        const r = await marketApi.hourlyRise(periods, refresh);
        // 慢响应回来时用户可能已经切视图、改了周期或又点了扫描：丢弃，别写进别的视图共用的 #market-result
        if (state.currentView !== 'market-hourly-rise' || state.hourlyRisePeriod !== periods
                || seq !== state.hourlyRiseSeq) return;
        const scanned = new Date(r.scannedAt).toLocaleString('zh-CN');
        if (!r.matches || r.matches.length === 0) {
            box.innerHTML = `<div class="result-summary">扫描 ${r.totalSymbols} 个币 · 无命中 · 扫描于 ${scanned}</div>
                <div class="empty-state">没有符合条件的币种</div>`;
        } else {
            const trs = r.matches.map(m => {
                const end = new Date(m.oiEndTime).toLocaleString('zh-CN', { hour12: false });
                const span = ((m.oiEndTime - m.oiStartTime) / 3600000).toFixed(0);
                const badge = m.confluenceTag
                    ? ` <span class="wf-badge">${escHtml(m.confluenceTag.replace('🔥', ''))}</span>`
                    : '';
                const excessCell = Number.isFinite(m.excessOverBtcPercent) ? pctSpan(m.excessOverBtcPercent * 100, 2) : '--';
                const frCell = Number.isFinite(m.fundingRate) ? pctSpan(m.fundingRate * 100, 4) : '--';
                return `<tr class="hr-row${m.confluenceTag ? ' wf-hit-row' : ''}" data-symbol="${escHtml(m.symbol)}" style="cursor:pointer">
                    <td><strong>${escHtml(m.symbol)}</strong>${badge}</td>
                    <td>${fmtNum(m.price)}</td>
                    <td>${pctSpan(m.priceChangePercent * 100, 2)}</td>
                    <td>${excessCell}</td>
                    <td>${pctSpan(m.oiChangePercent * 100, 2)}</td>
                    <td>${frCell}</td>
                    <td>${m.periods}h</td>
                    <td>${span}h</td>
                    <td>${fmtVol(m.quoteVolume24h)}</td>
                    <td>${end}</td>
                </tr>`;
            }).join('');
            box.innerHTML = `
                <div class="result-summary">共 ${r.matchedCount} 个命中 · 扫描 ${r.totalSymbols} 个币 ·
                    OI 缺失 ${r.skippedNoOi} 个 · 扫描于 ${scanned} · 点行看资金流</div>
                <div class="result-table-wrap"><table class="result-table">
                    <thead><tr><th>币种</th><th>现价</th><th>窗口涨幅</th><th>相对BTC</th><th>OI 变化</th><th>费率</th>
                    <th>连涨</th><th>OI 区间</th><th>24h 成交额</th><th>OI 截止</th></tr></thead>
                    <tbody>${trs}</tbody></table></div>`;
            box.querySelectorAll('.hr-row').forEach(tr => tr.addEventListener('click', () => {
                state.flowSymbol = tr.dataset.symbol;
                state.currentView = 'market-flow';
                renderSidebar();
                renderCurrentView();
            }));
        }
    } catch (e) {
        if (state.currentView !== 'market-hourly-rise' || state.hourlyRisePeriod !== periods
                || seq !== state.hourlyRiseSeq) return;
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e.message || e))}</div>`;
    } finally {
        if (seq === state.hourlyRiseSeq) setHourlyRiseBusy(false);
    }
    state.hourlyRiseTimer = setTimeout(() => loadHourlyRise(false, true), 60000);
}

/* ===== Market: 启动扫描（放量突破 / 高位旗形 / 突破回踩 / 散户空头拥挤） ===== */
const SETUP_FALLBACK = [
    { type: 'volume-spike', title: '放量突破', desc: '1h 涨幅 + 量能倍数 + 站上 20 日高' },
    { type: 'flag-breakout', title: '高位旗形', desc: '大涨后窄幅横盘，放量突破旗形上沿' },
    { type: 'pullback-confirm', title: '突破回踩', desc: '脉冲后回踩 38.2%~78.6%，放量收阳确认' },
    { type: 'retail-short', title: '散户空头拥挤', desc: '散户账户比 ≤0.55 + 大户比 ≥1.3 抬升' }
];

function rrText(v) {
    if (v == null || isNaN(v) || v <= 0) return '<span class="neutral">--</span>';
    return `${v.toFixed(1)}:1`;
}

function setupTime(ts) {
    if (!ts) return '--';
    return new Date(ts).toLocaleString('zh-CN', { hour12: false });
}

/** 每个 type 的列定义 + 单元格渲染，避免一张大宽表塞进所有字段。 */
const SETUP_COLUMNS = {
    'volume-spike': {
        head: ['币种', '现价', '小时涨幅', '量能', '破位(20日高)', '止损', '目标', '盈亏比', '24h成交额', '触发时间'],
        cells: m => [
            fmtNum(m.price),
            pctSpan(m.changePercent * 100, 2),
            `${m.volumeRatio.toFixed(0)}x`,
            fmtNum(m.breakoutPrice),
            fmtNum(m.stopPrice),
            fmtNum(m.targetPrice),
            rrText(m.riskReward),
            fmtVol(m.quoteVolume24h),
            setupTime(m.triggerTime)
        ]
    },
    'flag-breakout': {
        head: ['币种', '现价', '30日涨幅', '旗形振幅', '旗形上沿', '量能', '止损', '目标', '盈亏比', '24h成交额'],
        cells: m => [
            fmtNum(m.price),
            pctSpan(m.priorGainPercent * 100, 0),
            pctSpan(m.rangePercent * 100, 1),
            fmtNum(m.breakoutPrice),
            `${m.volumeRatio.toFixed(1)}x`,
            fmtNum(m.stopPrice),
            fmtNum(m.targetPrice),
            rrText(m.riskReward),
            fmtVol(m.quoteVolume24h)
        ]
    },
    'pullback-confirm': {
        head: ['币种', '现价', '回踩幅度', '确认涨幅', '脉冲高(目标)', '止损', '盈亏比', '24h成交额', '触发时间'],
        cells: m => [
            fmtNum(m.price),
            pctSpan(m.rangePercent * 100, 1),
            pctSpan(m.changePercent * 100, 2),
            fmtNum(m.breakoutPrice),
            fmtNum(m.stopPrice),
            rrText(m.riskReward),
            fmtVol(m.quoteVolume24h),
            setupTime(m.triggerTime)
        ]
    },
    'retail-short': {
        head: ['币种', '现价', '散户多空比', '大户持仓比', 'OI 24h', '费率(4h)', '24h成交额', '数据时间'],
        cells: m => [
            fmtNum(m.price),
            `<strong>${m.retailRatio.toFixed(2)}</strong>`,
            `<strong>${m.topPositionRatio.toFixed(2)}</strong>`,
            pctSpan(m.oiChange24h * 100, 1),
            pctSpan(m.fundingRate * 100, 4),
            fmtVol(m.quoteVolume24h),
            setupTime(m.triggerTime)
        ]
    }
};

function renderSetup() {
    const content = document.getElementById('content');
    content.innerHTML = `
        <div class="page-title">启动扫描</div>
        <div class="detail-section">
            <div class="flow-hint">
                四个捕捉器，共用一次全市场加载（1h + 1d K 线、1h OI、多空比、费率）。
                <strong>放量突破</strong>抓点火那一根；<strong>高位旗形</strong>抓空中加油；
                <strong>突破回踩</strong>抓回踩确认；<strong>散户空头拥挤</strong>是点火前的观察名单。
                全部只用<strong>已收盘</strong> 1h K 线，并过滤 24h 成交额 &lt; 200 万的币。每小时 :12 自动扫描。
            </div>
            <div id="setup-tabs" class="screen-tabs" style="margin-top:10px"><div class="loading">加载捕捉器…</div></div>
            <div class="market-toolbar" style="margin-top:8px">
                <button class="btn-primary" id="su-go">立即扫描</button>
                <span id="su-desc" class="flow-hint" style="margin:0"></span>
            </div>
            <div id="su-status" class="hr-status" style="display:none"></div>
            <div id="market-result"><div class="loading">扫描中…</div></div>
        </div>`;
    document.getElementById('su-go').addEventListener('click', () => loadSetup(true));
    loadSetup(false);
}

function setSetupBusy(busy) {
    const btn = document.getElementById('su-go');
    if (btn) {
        btn.disabled = busy;
        btn.textContent = busy ? '扫描中…' : '立即扫描';
    }
    const status = document.getElementById('su-status');
    if (status) {
        status.style.display = busy ? '' : 'none';
        status.textContent = busy ? '正在扫描全市场（约 10~30 秒），完成后自动刷新…' : '';
    }
}

function renderSetupTabs(defs) {
    const tabs = document.getElementById('setup-tabs');
    if (!tabs) return;
    tabs.innerHTML = defs.map(d =>
        `<button class="screen-tab${d.type === state.setupType ? ' active' : ''}" data-type="${escHtml(d.type)}" title="${escHtml(d.desc || '')}">${escHtml(d.title)}</button>`
    ).join('');
    const desc = document.getElementById('su-desc');
    const cur = defs.find(d => d.type === state.setupType);
    if (desc) desc.textContent = cur ? cur.desc : '';
    tabs.querySelectorAll('.screen-tab').forEach(btn => btn.addEventListener('click', () => {
        state.setupType = btn.dataset.type;
        renderSetupTabs(defs);
        loadSetup(false);
    }));
}

async function loadSetup(refresh) {
    if (state.currentView !== 'market-setup') return;
    const box = document.getElementById('market-result');
    if (!box) return;
    if (state.setupTimer) { clearTimeout(state.setupTimer); state.setupTimer = null; }

    const type = state.setupType;
    const seq = (state.setupSeq || 0) + 1;
    state.setupSeq = seq;
    if (refresh) setSetupBusy(true);

    try {
        const tabs = document.getElementById('setup-tabs');
        if (!tabs.dataset.ready) {
            let defs = SETUP_FALLBACK;
            try {
                const fromApi = await marketApi.setupScanTypes();
                if (Array.isArray(fromApi) && fromApi.length) defs = fromApi;
            } catch (e) {
                // 接口异常时退回内置定义，页面仍可用
            }
            tabs.dataset.ready = '1';
            renderSetupTabs(defs);
        }

        const r = await marketApi.setupScan(type, refresh);
        if (state.currentView !== 'market-setup' || state.setupType !== type
                || seq !== state.setupSeq) return;

        const scanned = new Date(r.scannedAt).toLocaleString('zh-CN');
        if (!r.matches || r.matches.length === 0) {
            box.innerHTML = `<div class="result-summary">扫描 ${r.totalSymbols} 个币 · 无命中 · 扫描于 ${scanned}</div>
                <div class="empty-state">当前没有符合条件的币种</div>`;
        } else {
            const cols = SETUP_COLUMNS[type] || SETUP_COLUMNS['volume-spike'];
            const head = `<th>${cols.head.join('</th><th>')}</th><th>说明</th>`;
            const rows = r.matches.map(m => {
                const tds = cols.cells(m).map(v => `<td>${v}</td>`).join('');
                const isConfluence = m.note && m.note.startsWith('[🔥');
                const noteCls = isConfluence ? 'wf-note-hit' : 'wf-note-dim';
                const cleanNote = (m.note || '').replace('[🔥', '[');
                return `<tr class="su-row${isConfluence ? ' wf-hit-row' : ''}" data-symbol="${escHtml(m.symbol)}" style="cursor:pointer">
                    <td><strong>${escHtml(m.symbol)}</strong></td>${tds}
                    <td class="${noteCls}">${escHtml(cleanNote)}</td></tr>`;
            }).join('');
            box.innerHTML = `
                <div class="result-summary">共 ${r.matchedCount} 个命中 · 扫描 ${r.totalSymbols} 个币 ·
                    扫描于 ${scanned} · 点行看资金流</div>
                <div class="result-table-wrap"><table class="result-table">
                    <thead><tr>${head}</tr></thead><tbody>${rows}</tbody></table></div>`;
            box.querySelectorAll('.su-row').forEach(tr => tr.addEventListener('click', () => {
                state.flowSymbol = tr.dataset.symbol;
                state.currentView = 'market-flow';
                renderSidebar();
                renderCurrentView();
            }));
        }
    } catch (e) {
        if (state.currentView !== 'market-setup' || state.setupType !== type
                || seq !== state.setupSeq) return;
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e.message || e))}</div>`;
    } finally {
        if (seq === state.setupSeq) setSetupBusy(false);
    }
    state.setupTimer = setTimeout(() => loadSetup(false), 60000);
}

/* ===== Market: 选币（六种筛选器） ===== */
function renderScreen() {
    const content = document.getElementById('content');
    content.innerHTML = `
        <div class="page-title">选币</div>
        <div class="detail-section">
            <div id="screen-tabs" class="screen-tabs"><div class="loading">加载筛选器…</div></div>
            <div class="market-toolbar" style="margin-top:10px">
                <label class="toolbar-label">条数</label>
                <input type="number" id="sc-limit" class="toolbar-input" value="${state.screenLimit}" min="5" max="500" step="5">
                <button class="btn-primary" id="sc-go">刷新</button>
                <span id="sc-desc" class="flow-hint" style="margin:0"></span>
            </div>
            <div id="market-result"><div class="loading">加载中...</div></div>
        </div>`;
    document.getElementById('sc-go').addEventListener('click', () => {
        state.screenLimit = clampLimit(document.getElementById('sc-limit').value);
        loadScreen();
    });
    loadScreen();
}

async function loadScreen() {
    const tabs = document.getElementById('screen-tabs');
    const box = document.getElementById('market-result');
    if (!box) return;
    try {
        if (!tabs.dataset.ready) {
            const defs = await marketApi.screenTypes();
            tabs.innerHTML = defs.map(d =>
                `<button class="screen-tab${d.type === state.screenType ? ' active' : ''}" data-type="${escHtml(d.type)}" title="${escHtml(d.desc)}">${escHtml(d.title)}</button>`
            ).join('');
            tabs.dataset.ready = '1';
            tabs.querySelectorAll('.screen-tab').forEach(btn => btn.addEventListener('click', () => {
                state.screenType = btn.dataset.type;
                tabs.querySelectorAll('.screen-tab').forEach(b => b.classList.toggle('active', b === btn));
                const def = defs.find(d => d.type === state.screenType);
                document.getElementById('sc-desc').textContent = def ? def.desc : '';
                loadScreen();
            }));
            const def = defs.find(d => d.type === state.screenType);
            if (def) document.getElementById('sc-desc').textContent = def.desc;
        }

        box.innerHTML = `<div class="loading">筛选中…</div>`;
        const rows = await marketApi.screen(state.screenType, state.screenLimit);
        if (!rows || rows.length === 0) { box.innerHTML = `<div class="empty-state">当前没有符合条件的币</div>`; return; }

        const trs = rows.map(r => `<tr>
            <td><strong>${escHtml(r.symbol)}</strong></td>
            <td>${fmtNum(r.close)}</td>
            <td>${pctSpan(r.ret1 * 100, 1)}</td>
            <td>${pctSpan(r.ret7 * 100, 1)}</td>
            <td>${r.volRatio.toFixed(2)}</td>
            <td>${fmtZ(r.volRatioZ)}</td>
            <td>${r.range20.toFixed(1)}%</td>
            <td>${pctSpan(r.distHigh20 * 100, 1)}</td>
            <td>${pctSpan(r.oiChg1 * 100, 1)}</td>
            <td>${pctSpan(r.oiChg7 * 100, 1)}</td>
            <td>${pctSpan(r.fundingApr * 100, 0)}</td>
            <td>${r.divergence > 0 ? '+' : ''}${r.divergence.toFixed(2)}</td>
            <td class="screen-reason">${escHtml(r.reason)}</td>
        </tr>`).join('');

        box.innerHTML = `
            <div class="result-summary">共 ${rows.length} 个币</div>
            <div class="result-table-wrap"><table class="result-table">
                <thead><tr>
                    <th>币种</th><th>现价</th><th>24h</th><th>7d</th><th>量比</th><th>量比z</th>
                    <th>20d振幅</th><th>距高</th><th>OI 1d</th><th>OI 7d</th><th>费率年化</th><th>大户-散户</th><th>理由</th>
                </tr></thead>
                <tbody>${trs}</tbody></table></div>`;
    } catch (e) {
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e))}</div>`;
    }
}

/* ===== Market: 阶段扫描 ===== */
function renderStage() {
    const content = document.getElementById('content');
    const stages = ['', '吸筹', '试盘', '拉升', '派发', '砸盘', '冷却'];
    content.innerHTML = `
        <div class="page-title">阶段扫描</div>
        <div class="detail-section">
            <div class="market-toolbar">
                <select id="st-filter" class="toolbar-select">
                    ${stages.map(s => `<option value="${s}"${state.stageFilter === s ? ' selected' : ''}>${s === '' ? '全部阶段' : s}</option>`).join('')}
                </select>
                <label class="toolbar-label">匹配度 ≥</label>
                <input type="number" id="st-min" class="toolbar-input" value="${state.stageMinMatch}" min="0" max="100" step="5">
                <button class="btn-primary" id="st-go">扫描</button>
            </div>
            <div class="flow-hint">阶段标签是<strong>状态描述</strong>，不是买卖信号——回测显示各阶段后续 7 天收益与基线无显著差异。点某一行看单币详情。</div>
            <div id="market-result"><div class="loading">加载中...</div></div>
        </div>`;
    document.getElementById('st-go').addEventListener('click', () => {
        state.stageFilter = document.getElementById('st-filter').value;
        state.stageMinMatch = parseInt(document.getElementById('st-min').value, 10) || 0;
        loadStage();
    });
    loadStage();
}

async function loadStage() {
    const box = document.getElementById('market-result');
    if (!box) return;
    box.innerHTML = `<div class="loading">扫描全市场…</div>`;
    try {
        const rows = await marketApi.stage(state.stageFilter, state.stageMinMatch, state.stageLimit);
        if (!rows || rows.length === 0) { box.innerHTML = `<div class="empty-state">没有符合条件的币</div>`; return; }
        const trs = rows.map(r => `<tr class="stage-row" data-symbol="${escHtml(r.symbol)}" style="cursor:pointer">
            <td><strong>${escHtml(r.symbol)}</strong></td>
            <td><span class="stage-tag ${stageClass(r.stage)}">${escHtml(r.stage)}</span></td>
            <td>${r.match}</td>
            <td>${r.consistent ? '是' : '<span class="negative">冲突</span>'}</td>
            <td>${pctSpan(r.ret * 100, 1)}</td>
            <td>${pctSpan(r.excess7 * 100, 1)}</td>
            <td>${fmtZ(r.volRatioZ)}</td>
            <td>${fmtZ(r.oiChgZ)}</td>
            <td>${pctSpan(r.funding * 100, 4)}</td>
            <td>${pctSpan(r.drawdown * 100, 1)}</td>
            <td>${r.dataDays}</td>
        </tr>`).join('');
        box.innerHTML = `
            <div class="result-summary">共 ${rows.length} 个币 · 按匹配度降序</div>
            <div class="result-table-wrap"><table class="result-table">
                <thead><tr><th>币种</th><th>阶段</th><th>匹配</th><th>一致</th><th>24h</th><th>超额7d</th>
                <th>量比z</th><th>OI z</th><th>费率</th><th>距高</th><th>天数</th></tr></thead>
                <tbody>${trs}</tbody></table></div>`;
        box.querySelectorAll('.stage-row').forEach(tr =>
            tr.addEventListener('click', () => loadStageDetail(tr.dataset.symbol)));
    } catch (e) {
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e))}</div>`;
    }
}

async function loadStageDetail(symbol) {
    const box = document.getElementById('market-result');
    if (!box) return;
    box.innerHTML = `<div class="loading">加载 ${escHtml(symbol)} 详情…</div>`;
    try {
        const d = await marketApi.stageOne(symbol);
        const r = d.row;
        const ev = (d.evidence && d.evidence.length)
            ? d.evidence.map(e => `<li>${escHtml(e)}</li>`).join('')
            : '<li>无明显异常项</li>';
        box.innerHTML = `
            <div class="result-summary">
                <button class="btn-small" id="st-back">← 返回列表</button>
                &nbsp; <strong>${escHtml(r.symbol)}</strong>
                <span class="stage-tag ${stageClass(r.stage)}">${escHtml(r.stage)}</span>
                匹配度 ${r.match}/100 ${r.consistent ? '' : '<span class="negative">（多周期冲突）</span>'}
            </div>
            <div class="stage-detail">
                <div class="stage-kv">
                    <div><span>收盘</span><b>${fmtNum(r.close)}</b></div>
                    <div><span>24h</span><b>${pctSpan(r.ret * 100, 1)}</b></div>
                    <div><span>7d</span><b>${pctSpan(r.ret7 * 100, 1)}</b></div>
                    <div><span>相对 BTC</span><b>${pctSpan(r.excess7 * 100, 1)}</b></div>
                    <div><span>距 30d 高点</span><b>${pctSpan(r.drawdown * 100, 1)}</b></div>
                    <div><span>OI 距峰</span><b>${pctSpan(r.oiFromPeak * 100, 1)}</b></div>
                    <div><span>费率</span><b>${pctSpan(r.funding * 100, 4)}</b></div>
                    <div><span>大户比</span><b>${fmtNum(r.topPos)}</b></div>
                </div>
                <div class="stage-spark">${sparkline(d.closes)}</div>
                <div class="stage-why">
                    <div><b>证据</b><ul>${ev}</ul></div>
                    <div><b>证伪条件</b><p>${escHtml(d.falsify)}</p></div>
                </div>
            </div>`;
        document.getElementById('st-back').addEventListener('click', loadStage);
    } catch (e) {
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e))}</div>`;
    }
}

function stageClass(stage) {
    return { '拉升': 'up', '吸筹': 'acc', '试盘': 'test', '派发': 'dist', '砸盘': 'down' }[stage] || 'idle';
}

/** z-score 显示：正负号 + 两位小数。 */
function fmtZ(v) {
    if (v == null || isNaN(v)) return '--';
    const cls = v > 0 ? 'positive' : v < 0 ? 'negative' : 'neutral';
    return `<span class="${cls}">${v > 0 ? '+' : ''}${v.toFixed(2)}</span>`;
}

/** 近 90 天收盘价迷你折线。 */
function sparkline(points) {
    if (!points || points.length < 2) return '';
    const W = 900, H = 120, pad = 6;
    const ys = points.map(p => p[1]);
    const lo = Math.min(...ys), hi = Math.max(...ys);
    const xAt = i => pad + (W - pad * 2) * i / (points.length - 1);
    const yAt = v => H - pad - (hi === lo ? (H - pad * 2) / 2 : (v - lo) / (hi - lo) * (H - pad * 2));
    let path = '';
    points.forEach((p, i) => { path += (i === 0 ? 'M' : 'L') + xAt(i).toFixed(1) + ',' + yAt(p[1]).toFixed(1) + ' '; });
    const up = ys[ys.length - 1] >= ys[0];
    const cs = getComputedStyle(document.documentElement);
    const strokeCol = (up ? cs.getPropertyValue('--up') : cs.getPropertyValue('--down')).trim() || '#3b5c8e';
    return `<svg viewBox="0 0 ${W} ${H}" class="spark"><path d="${path}" fill="none"
        stroke="${strokeCol}" stroke-width="2"/></svg>`;
}

/* ===== Market: 资金流 (价格 / 主动买占比 / OI) ===== */
function renderFlow() {
    const content = document.getElementById('content');
    content.innerHTML = `
        <div class="page-title">资金流：价格 / 主动买占比 / OI / 大户持仓比</div>
        <div class="detail-section">
            <div class="market-toolbar">
                <input type="text" id="flow-symbol" class="toolbar-input wide" placeholder="币种 如 AINUSDT" value="${escHtml(state.flowSymbol)}">
                <select id="flow-period" class="toolbar-select">
                    ${['15m', '1h', '4h', '1d'].map(p => `<option value="${p}"${state.flowPeriod === p ? ' selected' : ''}>${p}</option>`).join('')}
                </select>
                <input type="number" id="flow-limit" class="toolbar-input" value="${state.flowLimit}" min="10" max="500">
                <button class="btn-primary" id="flow-go">查询</button>
            </div>
            <div class="flow-hint">主动买占比 = 主动买入成交额 ÷ 总成交额（&gt;50% 为主动买占优）；OI 看币数变化判断加仓还是减仓（名义值会随价格膨胀）；大户持仓比 &gt;1 表示大户持仓偏多。</div>
            <div id="market-result"><div class="loading">加载中...</div></div>
        </div>`;
    const doLoad = () => {
        state.flowSymbol = (document.getElementById('flow-symbol').value || '').trim().toUpperCase();
        state.flowPeriod = document.getElementById('flow-period').value;
        state.flowLimit = clampLimit(document.getElementById('flow-limit').value);
        if (state.flowSymbol) loadFlow();
    };
    document.getElementById('flow-go').addEventListener('click', doLoad);
    document.getElementById('flow-symbol').addEventListener('keydown', e => { if (e.key === 'Enter') doLoad(); });
    loadFlow();
}

async function loadFlow() {
    const box = document.getElementById('market-result');
    if (!box) return;
    box.innerHTML = `<div class="loading">加载中...</div>`;
    try {
        const data = await marketApi.flow(state.flowSymbol, state.flowPeriod, state.flowLimit);
        const pts = (data && data.points) || [];
        if (pts.length === 0) { box.innerHTML = `<div class="empty-state">暂无数据（该币种可能未入库）</div>`; return; }

        const last = pts[pts.length - 1];
        const first = pts[0];
        const oiChg = (last.oiCoin != null && first.oiCoin != null && first.oiCoin > 0)
            ? (last.oiCoin - first.oiCoin) / first.oiCoin * 100 : null;
        const buyCls = last.buyPct == null ? 'neutral' : (last.buyPct >= 50 ? 'positive' : 'negative');

        const sum = `<div class="result-summary">
            <strong>${escHtml(data.symbol)}</strong> · ${escHtml(data.period)} · 共 ${pts.length} 根<br>
            最新收盘 ${fmtNum(last.close)} · 主动买 <span class="${buyCls}">${last.buyPct == null ? '--' : last.buyPct.toFixed(1) + '%'}</span>
            · OI ${last.oiCoin == null ? '--' : fmtNum(last.oiCoin) + ' 枚'}
            · 大户持仓比 ${last.topPos == null ? '--' : last.topPos.toFixed(3)}
            · 区间 OI 变化 ${pctSpan(oiChg, 1)}
        </div>`;

        const rows = pts.slice(-12).reverse().map(p => `<tr>
            <td>${escHtml(formatTime(p.t))}</td>
            <td>${p.close == null ? '--' : fmtNum(p.close)}</td>
            <td>${p.buyPct == null ? '--' : `<span class="${p.buyPct >= 50 ? 'positive' : 'negative'}">${p.buyPct.toFixed(1)}%</span>`}</td>
            <td>${p.oiCoin == null ? '--' : fmtNum(p.oiCoin)}</td>
            <td>${p.oiUsd == null ? '--' : fmtNum(p.oiUsd)}</td>
            <td>${p.topPos == null ? '--' : p.topPos.toFixed(3)}</td>
        </tr>`).join('');

        box.innerHTML = sum
            + `<div class="flow-chart-wrap">${flowChart(pts)}</div>`
            + `<div class="result-table-wrap"><table class="result-table">
                 <thead><tr><th>时间</th><th>收盘价</th><th>主动买占比</th><th>OI(币)</th><th>OI(USDT)</th><th>大户持仓比</th></tr></thead>
                 <tbody>${rows}</tbody></table></div>`;
    } catch (e) {
        box.innerHTML = `<div class="error-msg">加载失败: ${escHtml(String(e))}</div>`;
    }
}

/** 四面板 SVG 图: 价格折线 / 主动买占比柱(50% 基准) / OI 币数折线 / 大户持仓比折线。 */
function flowChart(pts) {
    const W = 980, H = 560, padL = 72, padR = 18, padT = 14, padB = 22, gap = 28;
    const n = pts.length;
    const plotW = W - padL - padR;
    const panelH = (H - padT - padB - gap * 3) / 4;
    const xAt = i => padL + (n <= 1 ? plotW / 2 : plotW * i / (n - 1));

    const cs = getComputedStyle(document.documentElement);
    const cv = (k, fb) => cs.getPropertyValue(k).trim() || fb;
    const colAccent = cv('--accent', '#3b5c8e');
    const colUp = cv('--up', '#2e7d5b');
    const colDown = cv('--down', '#b34a4a');
    const colWarn = cv('--warn', '#a67c2e');
    const colPurple = cv('--purple', '#6b5b95');
    const colChartBg = cv('--chart-bg', '#f8f9fb');
    const colChartGrid = cv('--chart-grid', '#e1e5eb');
    const colChartText = cv('--chart-text', '#64748b');

    const panels = [
        { key: 'close', label: '收盘价', color: colAccent, kind: 'line' },
        { key: 'buyPct', label: '主动买占比 %', color: colUp, kind: 'bar', min: 0, max: 100, base: 50 },
        { key: 'oiCoin', label: 'OI（币数）', color: colWarn, kind: 'line' },
        { key: 'topPos', label: '大户持仓多空比', color: colPurple, kind: 'line', base: 1 }
    ];

    let svg = `<svg class="flow-chart" viewBox="0 0 ${W} ${H}" preserveAspectRatio="none">`;
    panels.forEach((s, si) => {
        const top = padT + si * (panelH + gap);
        const vals = pts.map(p => p[s.key]).filter(v => v != null && !isNaN(v));
        if (!vals.length) {
            svg += `<rect x="${padL}" y="${top}" width="${plotW}" height="${panelH}" fill="${colChartBg}" stroke="${colChartGrid}"/>`
                 + `<text x="${padL + 8}" y="${top + 16}" font-size="12" fill="${colChartText}">${s.label}（无数据）</text>`;
            return;
        }
        let lo = s.min != null ? s.min : Math.min(...vals);
        let hi = s.max != null ? s.max : Math.max(...vals);
        if (s.min == null) { const pad = (hi - lo) * 0.08 || Math.abs(hi) * 0.01 || 1; lo -= pad; hi += pad; }
        const yAt = v => top + panelH - (hi === lo ? panelH / 2 : (v - lo) / (hi - lo) * panelH);

        svg += `<rect x="${padL}" y="${top}" width="${plotW}" height="${panelH}" fill="${colChartBg}" stroke="${colChartGrid}"/>`;
        svg += `<text x="8" y="${top + 13}" font-size="12" fill="${colChartText}">${s.label}</text>`;
        svg += `<text x="${padL - 6}" y="${top + 10}" font-size="10" fill="${colChartText}" text-anchor="end">${fmtNum(hi)}</text>`;
        svg += `<text x="${padL - 6}" y="${top + panelH}" font-size="10" fill="${colChartText}" text-anchor="end">${fmtNum(lo)}</text>`;

        if (s.base != null) {
            svg += `<line x1="${padL}" y1="${yAt(s.base)}" x2="${padL + plotW}" y2="${yAt(s.base)}" stroke="${colChartGrid}" stroke-dasharray="3 3"/>`;
        }

        if (s.kind === 'bar') {
            const bw = Math.max(1, plotW / n * 0.6);
            pts.forEach((p, i) => {
                const v = p[s.key];
                if (v == null || isNaN(v)) return;
                const y = yAt(v), y0 = yAt(s.base);
                svg += `<rect x="${(xAt(i) - bw / 2).toFixed(1)}" y="${Math.min(y, y0).toFixed(1)}" width="${bw.toFixed(1)}"`
                     + ` height="${Math.max(1, Math.abs(y0 - y)).toFixed(1)}" fill="${v >= s.base ? colUp : colDown}" opacity="0.72"/>`;
            });
        } else {
            let path = '', seg = '';
            pts.forEach((p, i) => {
                const v = p[s.key];
                if (v == null || isNaN(v)) { if (seg) { path += seg; seg = ''; } return; }
                seg += (seg === '' ? 'M' : 'L') + xAt(i).toFixed(1) + ',' + yAt(v).toFixed(1) + ' ';
            });
            if (seg) path += seg;
            svg += `<path d="${path}" fill="none" stroke="${s.color}" stroke-width="1.8"/>`;
        }
    });

    svg += `<text x="${padL}" y="${H - 6}" font-size="10" fill="${colChartText}">${escHtml(formatTime(pts[0].t))}</text>`;
    svg += `<text x="${W - padR}" y="${H - 6}" font-size="10" fill="${colChartText}" text-anchor="end">${escHtml(formatTime(pts[n - 1].t))}</text>`;
    return svg + '</svg>';
}

/** 紧凑数字: 亿 / 万 / 两位小数 / 四位有效数字。 */
function fmtNum(v) {
    if (v == null || isNaN(v)) return '--';
    const a = Math.abs(v);
    if (a >= 1e8) return (v / 1e8).toFixed(2) + '亿';
    if (a >= 1e4) return (v / 1e4).toFixed(2) + '万';
    if (a >= 1) return v.toFixed(2);
    return Number(v.toPrecision(4)).toString();
}

/* ===== Theme Switcher (office | stealth | dark) ===== */
const VALID_THEMES = new Set(['office', 'stealth', 'dark']);

function applyTheme(theme) {
    const t = VALID_THEMES.has(theme) ? theme : 'office';
    document.documentElement.setAttribute('data-theme', t);
    try { localStorage.setItem('ba_theme', t); } catch {}
    document.querySelectorAll('#theme-switcher .theme-btn').forEach(btn => {
        btn.classList.toggle('active', btn.dataset.theme === t);
    });
}

function initTheme() {
    let saved = 'office';
    try { saved = localStorage.getItem('ba_theme') || 'office'; } catch {}
    applyTheme(saved);
    document.querySelectorAll('#theme-switcher .theme-btn').forEach(btn => {
        btn.addEventListener('click', () => {
            applyTheme(btn.dataset.theme);
            if (state.currentView === 'market-flow' || state.currentView === 'market-stage') {
                renderCurrentView();
            }
        });
    });
}

/* ===== Bootstrap ===== */
document.addEventListener('DOMContentLoaded', () => {
    initTheme();
    init();
});

