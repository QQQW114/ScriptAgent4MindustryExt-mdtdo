/* ============================================================================
 * MDT DO 服务器门户 - 社区生态模拟盘纯只读 K 线大盘 (markets.html)
 * ==========================================================================*/
(function (global) {
  'use strict';

  var U = global.PortalUtil;
  var Api = global.PortalApi;
  var Chart = global.PortalChart;
  var UI = global.PortalUi;

  var state = {
    data: null,
    selectedSymbol: 'MDTIDX',
    autoRefresh: true,
    timer: null
  };

  function el(id) { return document.getElementById(id); }

  function fmtPrice(milli) {
    var n = Number(milli);
    if (!isFinite(n)) return '--';
    return (n / 1000).toFixed(3).replace(/(\.\d*?[1-9])0+$/, '$1').replace(/\.0+$/, '');
  }

  function fmtPct(curMilli, prevMilli) {
    var c = Number(curMilli);
    var p = Number(prevMilli);
    if (!isFinite(c) || !isFinite(p) || p <= 0) return { text: '0.00%', cls: 'flat' };
    var pct = (c - p) * 100 / p;
    if (pct > 0.005) return { text: '+' + pct.toFixed(2) + '%', cls: 'up' };
    if (pct < -0.005) return { text: pct.toFixed(2) + '%', cls: 'down' };
    return { text: '0.00%', cls: 'flat' };
  }

  function statusBadgeClass(code) {
    if (code === 'OPEN') return 'mkt-status-badge is-open';
    if (code === 'HALTED_PVP') return 'mkt-status-badge is-pvp';
    if (code === 'HALTED_SANDBOX') return 'mkt-status-badge is-sandbox';
    return 'mkt-status-badge';
  }

  function renderOrderSide(container, levels, cls) {
    if (!container) return;
    var list = Array.isArray(levels) ? levels : [];
    if (!list.length) {
      container.innerHTML = '<div class="dim small">暂无委托</div>';
      return;
    }
    container.innerHTML = list.slice(0, 5).map(function (lv) {
      var tag = lv.isMaker ? '[做市]' : '[玩家]';
      return '<div class="mkt-book-row ' + cls + '"><span>' + U.esc(fmtPrice(lv.priceMilli)) +
        '</span><span>' + U.esc(U.fmtInt(lv.qty)) + ' 股 ' + U.esc(tag) + '</span></div>';
    }).join('');
  }

  function renderSelectedDetail() {
    var d = state.data;
    if (!d || !d.available || !d.symbols.length) {
      Chart.clear(el('mktCandleChart'));
      return;
    }
    var sym = d.symbols.filter(function (s) { return s.symbol === state.selectedSymbol; })[0] || d.symbols[0];
    state.selectedSymbol = sym.symbol;
    var chg = fmtPct(sym.lastPriceMilli, sym.prevCloseMilli);
    var day1Badge = (!sym.isIndex && sym.ipoListedDay > 0 && sym.ipoListedDay === d.tradingDay) ? ' · IPO首日±20%' : '';

    el('mktChartTitle').innerHTML = '<span class="dot ' + (chg.cls === 'up' ? 'green' : (chg.cls === 'down' ? '' : 'yellow')) +
      '"></span>' + U.esc(sym.symbol) + ' · ' + U.esc(sym.name) + ' 日线 K 线';
    el('mktSymSector').textContent = (sym.sector || '--') + day1Badge;
    el('dLast').textContent = fmtPrice(sym.lastPriceMilli) + ' MDC (' + chg.text + ')';
    el('dAnchor').textContent = fmtPrice(sym.anchorPriceMilli) + ' / ' + fmtPrice(sym.markPriceMilli) + ' MDC';
    el('dLimits').textContent = sym.isIndex
      ? fmtPrice(sym.prevCloseMilli) + ' / 指数不设限幅'
      : (fmtPrice(sym.prevCloseMilli) + ' / ' + fmtPrice(sym.limitDownMilli) + ' ~ ' + fmtPrice(sym.limitUpMilli));
    el('dMaker').textContent = sym.isIndex
      ? '指数仅参考定价，不可交易'
      : (fmtPrice(sym.makerBidMilli) + ' / ' + fmtPrice(sym.makerAskMilli) + ' (库存 ' + U.fmtInt(sym.makerShares) + ' 股)');
    el('dVol').textContent = U.fmtInt(sym.dayVolume) + ' 股 / ' + U.fmtInt(sym.dayTurnoverMdc) + ' MDC';

    if (sym.isIndex) {
      el('mktBids').innerHTML = '<div class="dim small">综合指数不直接交易</div>';
      el('mktAsks').innerHTML = '<div class="dim small">综合指数不直接交易</div>';
    } else {
      renderOrderSide(el('mktBids'), sym.bids, 'bid');
      renderOrderSide(el('mktAsks'), sym.asks, 'ask');
    }

    Chart.candlestick(el('mktCandleChart'), {
      bars: sym.bars || [],
      height: 320,
      ariaLabel: sym.symbol + ' 日线 K 线图'
    });
  }

  function renderTabs() {
    var d = state.data;
    var wrap = el('mktTabs');
    if (!wrap) return;
    if (!d || !d.available || !d.symbols.length) {
      wrap.innerHTML = '<div class="card"><div class="dim">暂无可用行情快照（请确认游戏服已启用 <code>/stocktoggle on</code> 且已生成 <code>config/stats/stock-market.json</code>）。</div></div>';
      return;
    }
    wrap.innerHTML = d.symbols.map(function (sym) {
      var chg = fmtPct(sym.lastPriceMilli, sym.prevCloseMilli);
      var active = sym.symbol === state.selectedSymbol ? ' active' : '';
      var tag = sym.isIndex ? '指数' : (sym.ipoListedDay > 0 && sym.ipoListedDay === d.tradingDay ? 'IPO首日' : (sym.sector || '个股'));
      return '<button type="button" class="mkt-ticker' + active + '" data-sym="' + U.esc(sym.symbol) + '">' +
        '<div class="mkt-ticker-top"><span class="mkt-sym">' + U.esc(sym.symbol) + '</span>' +
        '<span class="mkt-chg ' + chg.cls + '">' + U.esc(chg.text) + '</span></div>' +
        '<div class="mkt-ticker-name">' + U.esc(sym.name) + '</div>' +
        '<div class="mkt-ticker-price">' + U.esc(fmtPrice(sym.lastPriceMilli)) + ' MDC</div>' +
        '<div class="mkt-ticker-sub">' + U.esc(tag) + ' · 量 ' + U.esc(U.fmtInt(sym.dayVolume)) + '</div>' +
        '</button>';
    }).join('');
  }

  function renderIposAndNews() {
    var d = state.data || {};
    var ipoEl = el('mktIpos');
    var newsEl = el('mktNews');
    var ipos = Array.isArray(d.openIpos) ? d.openIpos : [];
    var news = Array.isArray(d.recentNews) ? d.recentNews : [];

    if (ipoEl) {
      if (!ipos.length) {
        ipoEl.innerHTML = '<div class="dim small">当前暂无正在招股或近期新股 IPO 记录</div>';
      } else {
        ipoEl.innerHTML = ipos.map(function (ipo) {
          var badge = ipo.status === 'OPEN'
            ? '<span class="pill" style="border-color:rgba(74,214,141,.45);color:var(--green)">招股中</span>'
            : '<span class="pill">第 ' + U.esc(String(ipo.listedDay)) + ' 日已上市</span>';
          return '<div class="mkt-item">' +
            '<div class="mkt-item-head"><span><b>#' + U.esc(String(ipo.id)) + ' ' + U.esc(ipo.symbol) + '</b> ' + U.esc(ipo.name) + '</span>' + badge + '</div>' +
            '<div class="dim small">行业 ' + U.esc(ipo.sector || '--') + ' · 发行价 ' + U.esc(fmtPrice(ipo.issuePriceMilli)) + ' MDC · 发行 ' + U.esc(U.fmtInt(ipo.offerShares)) + ' 股 · 已认缴 ' + U.esc(U.fmtInt(ipo.totalSubscribedMdc)) + ' MDC</div>' +
            '</div>';
        }).join('');
      }
    }

    if (newsEl) {
      if (!news.length) {
        newsEl.innerHTML = '<div class="dim small">暂无模拟盘快讯</div>';
      } else {
        newsEl.innerHTML = news.map(function (n) {
          var bps = Number(n.impactBps) || 0;
          var impText = bps === 0 ? '公告' : ((bps > 0 ? '+' : '') + (bps / 100).toFixed(2) + '%');
          var impCls = bps > 0 ? 'up' : (bps < 0 ? 'down' : 'flat');
          var tm = n.createdAtMs ? U.fmtDateTime(n.createdAtMs) : ('第' + U.esc(String(n.tradingDay)) + '日');
          return '<div class="mkt-item">' +
            '<div class="mkt-item-head"><span><b>' + U.esc(n.symbol) + '</b> <span class="mkt-chg ' + impCls + '">' + U.esc(impText) + '</span></span>' +
            '<span class="dim small">' + U.esc(tm) + '</span></div>' +
            '<div>' + U.esc(n.headline) + '</div>' +
            '</div>';
        }).join('');
      }
    }
  }

  function render() {
    var d = state.data;
    if (!d) return;
    var badge = el('mktStatusBadge');
    badge.className = statusBadgeClass(d.marketStatus);
    badge.textContent = (d.marketLabel || d.marketStatus || '未知状态') + (Api.isMock() ? '（演示数据）' : '');

    var notice = el('mktNotice');
    if (d.marketStatus === 'HALTED_PVP') {
      notice.hidden = false;
      notice.className = 'notice notice-error rise';
      notice.textContent = '当前地图为 PvP 对战模式：社区模拟盘已强制休市停盘，暂停下单、强平与交易日计时。';
    } else if (d.marketStatus === 'HALTED_SANDBOX') {
      notice.hidden = false;
      notice.className = 'notice notice-warn rise';
      notice.textContent = '当前地图为沙盒/编辑器/无限资源模式：社区模拟盘休市停盘，禁止交易与基本面采集。';
    } else if (d.marketStatus === 'CLOSED_ADMIN') {
      notice.hidden = false;
      notice.className = 'notice notice-warn rise';
      notice.textContent = '社区生态模拟盘当前已被管理员关闭（/stocktoggle）。';
    } else {
      notice.hidden = true;
    }

    el('mktUpdatedAt').textContent = '数据时间：' + (d.generatedAtMs ? U.fmtDateTime(d.generatedAtMs) : (d.serverTime || '--'));
    var activeMin = Math.floor((Number(d.activeRoundMillis) || 0) / 60000);
    el('mktRoundHint').textContent = '有效局累计：' + activeMin + ' / ' + (d.minEffectiveRoundMinutes || 15) + ' 分钟（自动切日 ' + (d.autoRolloverRoundMinutes || 90) + 'm）';

    el('mktDay').textContent = d.available ? ('第 ' + d.tradingDay + ' 日') : '--';
    var idx = (d.symbols || []).filter(function (s) { return s.isIndex; })[0];
    if (idx) {
      var ic = fmtPct(idx.lastPriceMilli, idx.prevCloseMilli);
      el('mktIdx').textContent = fmtPrice(idx.lastPriceMilli);
      el('mktIdx').className = 'v ' + (ic.cls === 'up' ? 'green' : (ic.cls === 'down' ? 'pink' : ''));
      el('mktIdxChg').textContent = '涨跌 ' + ic.text + ' · 成交额 ' + U.fmtInt(idx.dayTurnoverMdc) + ' MDC';
    } else {
      el('mktIdx').textContent = '--';
      el('mktIdxChg').textContent = '--';
    }
    el('mktPool').textContent = d.available ? (U.fmtInt(d.insurancePoolMdc) + ' MDC') : '--';
    el('mktBurned').textContent = d.available ? (U.fmtInt(d.burnedFeeMdc) + ' MDC') : '--';
    el('mktMakerSpent').textContent = d.available ? ('做市当日净买出 ' + U.fmtInt(d.makerDailyNetSpentMdc) + ' MDC') : '--';

    if (d.available && d.symbols.length && !d.symbols.some(function (s) { return s.symbol === state.selectedSymbol; })) {
      state.selectedSymbol = d.symbols[0].symbol;
    }
    renderTabs();
    renderSelectedDetail();
    renderIposAndNews();
  }

  function loadMarkets(manual) {
    return Api.markets().then(function (d) {
      state.data = d;
      render();
      if (manual && UI && UI.toast) UI.toast('已刷新最新模拟盘行情', 'info');
    }).catch(function (err) {
      var notice = el('mktNotice');
      if (notice) {
        notice.hidden = false;
        notice.className = 'notice notice-error';
        notice.textContent = '获取模拟盘行情失败：' + ((err && err.message) || '网络异常');
      }
    });
  }

  function restartTimer() {
    if (state.timer) { clearInterval(state.timer); state.timer = null; }
    if (state.autoRefresh) {
      state.timer = setInterval(function () { loadMarkets(false); }, 15000);
    }
  }

  document.addEventListener('DOMContentLoaded', function () {
    el('mktTabs').addEventListener('click', function (e) {
      var btn = e.target && e.target.closest ? e.target.closest('.mkt-ticker') : null;
      if (!btn) return;
      var sym = btn.getAttribute('data-sym');
      if (!sym) return;
      state.selectedSymbol = sym;
      renderTabs();
      renderSelectedDetail();
    });
    el('mktRefreshBtn').addEventListener('click', function () { loadMarkets(true); });
    el('mktAutoBtn').addEventListener('click', function () {
      state.autoRefresh = !state.autoRefresh;
      el('mktAutoBtn').setAttribute('aria-pressed', state.autoRefresh ? 'true' : 'false');
      el('mktAutoBtn').textContent = state.autoRefresh ? '⏱ 自动刷新：开' : '⏸ 自动刷新：停';
      restartTimer();
    });
    global.addEventListener('resize', function () {
      if (state.data && state.data.available) renderSelectedDetail();
    });

    Api.ready().then(function () {
      loadMarkets(false);
      restartTimer();
    });
  });
})(window);
