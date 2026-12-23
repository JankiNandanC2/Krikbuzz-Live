(() => {
  'use strict';

  const state = {
    matchId: 'demo',
    scorecard: null,
    balls: [],
    lastSeq: 0,
    ws: null,
    reconnectTimer: null,
    reconnectAttempts: 0,
    flashTimer: null,
    token: localStorage.getItem('kb_token') || null,
    user: JSON.parse(localStorage.getItem('kb_user') || 'null'),
    authMode: 'login',
    notifEnabled: localStorage.getItem('kb_notif') === '1',
    pingTimer: null,
    commentaryFilter: 'all',
    prevRuns: null,
    selectedScorecardInn: null,
  };

  const $ = (id) => document.getElementById(id);

  function authHeaders() {
    const h = { 'Content-Type': 'application/json' };
    if (state.token) h['Authorization'] = 'Bearer ' + state.token;
    return h;
  }

  function escapeHtml(str) {
    return String(str ?? '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function badgeClass(ball) {
    if (ball.wicket) return 'b-W';
    if (ball.extraType === 'WD' || ball.extraType === 'NB') return 'b-extra';
    if (ball.runsBatter === 6) return 'b-6';
    if (ball.runsBatter === 4) return 'b-4';
    if (ball.runs === 0) return 'b-0';
    return '';
  }

  function setConnStatus(mode, text) {
    $('connPill').className = 'cb-conn ' + mode;
    $('connText').textContent = text;
  }

  function setNotifIcon(enabled) {
    const slash = $('notifSlash');
    if (slash) slash.style.display = enabled ? 'none' : '';
  }

  function setThemeIcon(theme) {
    const icon = $('themeIcon');
    if (!icon) return;
    icon.innerHTML = theme === 'dark'
      ? '<circle cx="12" cy="12" r="5"/><line x1="12" y1="1" x2="12" y2="3"/><line x1="12" y1="21" x2="12" y2="23"/><line x1="4.22" y1="4.22" x2="5.64" y2="5.64"/><line x1="18.36" y1="18.36" x2="19.78" y2="19.78"/><line x1="1" y1="12" x2="3" y2="12"/><line x1="21" y1="12" x2="23" y2="12"/><line x1="4.22" y1="19.78" x2="5.64" y2="18.36"/><line x1="18.36" y1="5.64" x2="19.78" y2="4.22"/>'
      : '<path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/>';
  }

  function showFeedback(id, msg, ok = true) {
    const el = $(id);
    el.textContent = msg;
    el.className = 'feedback ' + (ok ? 'feedback-ok' : 'feedback-err');
    el.classList.remove('hidden');
  }

  function flashEvent(kind, text) {
    const el = $('eventFlash');
    el.textContent = text;
    el.className = 'event-flash ' + kind;
    clearTimeout(state.flashTimer);
    state.flashTimer = setTimeout(() => el.classList.add('hidden'), 2400);
  }

  function updateAuthUI() {
    const btn = $('authBtn');
    const adminBar = $('adminControls');
    if (state.user) {
      btn.textContent = state.user.name.split(' ')[0];
      btn.title = 'Click to log out';
      adminBar.classList.toggle('hidden', state.user.role !== 'admin');
    } else {
      btn.textContent = 'Sign in';
      adminBar.classList.add('hidden');
    }
  }

  function cacheScorecard(sc) {
    try { localStorage.setItem('kb_sc_' + sc.matchId, JSON.stringify(sc)); } catch (_) {}
  }

  function loadCachedScorecard(matchId) {
    try {
      const raw = localStorage.getItem('kb_sc_' + matchId);
      return raw ? JSON.parse(raw) : null;
    } catch (_) { return null; }
  }

  function renderManhattan() {
    const chart = $('manhattanChart');
    if (!state.scorecard) return;
    const curInn = state.scorecard.currentInnings || 1;
    const curCycle = state.scorecard.cycle || 1;
    const innBalls = state.balls.filter((b) => b.cycle === curCycle && b.innings === curInn);
    $('manhattanSub').textContent = `Innings ${curInn}`;

    if (!innBalls.length) {
      chart.innerHTML = '<div class="empty-state compact">Chart updates live as each over progresses.</div>';
      return;
    }

    const byOver = new Map();
    for (const b of innBalls) {
      const entry = byOver.get(b.over) || { runs: 0, wickets: 0 };
      entry.runs += b.runs;
      if (b.wicket) entry.wickets += 1;
      byOver.set(b.over, entry);
    }

    const overs = Array.from(byOver.keys()).sort((a, b) => a - b);
    const maxRuns = Math.max(10, ...Array.from(byOver.values()).map((v) => v.runs));

    chart.innerHTML = overs.map((ov) => {
      const d = byOver.get(ov);
      const pct = Math.max(8, Math.round((d.runs / maxRuns) * 100));
      return `
        <div class="m-col" title="Over ${ov}: ${d.runs} runs, ${d.wickets} wicket(s)">
          <span class="m-val">${d.runs}${d.wickets ? ' • ' + d.wickets + 'W' : ''}</span>
          <div class="m-bar-wrap"><div class="m-bar ${d.wickets ? 'has-wkt' : ''}" style="height:${pct}%"></div></div>
          <span class="m-label">Ov ${ov}</span>
        </div>
      `;
    }).join('');
  }

  function findBatterStats(batters, name) {
    const found = (batters || []).find((b) => b.name === name);
    if (found) return found;
    return { name, runs: 0, balls: 0, fours: 0, sixes: 0, strikeRate: 0 };
  }

  function renderScorecard(sc) {
    if (!sc) return;
    state.scorecard = sc;
    cacheScorecard(sc);

    $('matchStatusBadge').textContent = sc.status || 'LIVE';
    $('matchTitle').textContent = sc.title || sc.matchId;
    $('matchVenue').textContent = sc.venue || '';
    if (typeof sc.wsClients === 'number') $('clientsBadge').textContent = sc.wsClients;

    const inn1 = sc.innings1;
    const inn2 = sc.innings2;
    const isInn2 = sc.currentInnings === 2;

    $('crestA').textContent = sc.teamAShort;
    $('teamAName').textContent = sc.teamA;
    $('crestB').textContent = sc.teamBShort;
    $('teamBName').textContent = sc.teamB;

    if (!isInn2) {
      $('teamARow').classList.add('active-team');
      $('teamBRow').classList.remove('active-team');
      $('teamATag').textContent = 'Batting';
      $('teamBTag').textContent = 'Yet to bat';
      $('scoreRuns').textContent = inn1?.runs ?? 0;
      $('scoreWickets').textContent = inn1?.wickets ?? 0;
      $('scoreOvers').textContent = inn1?.overs ?? '0.0';
      $('teamBScore').textContent = 'Yet to bat';
    } else {
      $('teamARow').classList.remove('active-team');
      $('teamBRow').classList.add('active-team');
      $('teamATag').textContent = `${inn1?.runs ?? 0}/${inn1?.wickets ?? 0} (${inn1?.overs ?? '0.0'} ov)`;
      $('teamBTag').textContent = 'Chasing';
      $('scoreRuns').textContent = inn1?.runs ?? 0;
      $('scoreWickets').textContent = inn1?.wickets ?? 0;
      $('scoreOvers').textContent = inn1?.overs ?? '0.0';
      $('teamBScore').innerHTML = `<span class="score-num">${inn2?.runs ?? 0}</span><span class="score-sep">/</span><span class="score-num">${inn2?.wickets ?? 0}</span><span class="score-ov">(${inn2?.overs ?? '0.0'})</span>`;
    }

    $('statusText').textContent = sc.statusText || '';
    $('scoreCrr').textContent = Number(sc.runRate || 0).toFixed(2);
    const totalBnd = (inn1?.fours || 0) + (inn1?.sixes || 0) + (inn2?.fours || 0) + (inn2?.sixes || 0);
    $('scoreBoundaries').textContent = totalBnd;

    if (state.prevRuns !== null && sc.runs !== state.prevRuns) {
      const wrap = $('teamAScoreWrap');
      wrap.classList.remove('score-bump');
      void wrap.offsetWidth;
      wrap.classList.add('score-bump');
    }
    state.prevRuns = sc.runs;

    $('targetBox').style.display = sc.target != null ? '' : 'none';
    if (sc.target != null) $('scoreTarget').textContent = sc.target;
    $('rrrBox').style.display = sc.requiredRunRate != null ? '' : 'none';
    if (sc.requiredRunRate != null) $('scoreRrr').textContent = Number(sc.requiredRunRate).toFixed(2);

    // Current over deliveries + remaining empty legal ball slots (TV broadcast style)
    const curOverBalls = sc.currentOverBalls || [];
    const pills = $('currentOverPills');
    pills.innerHTML = '';
    const displayOver = curOverBalls.length ? curOverBalls[0].over : (sc.currentOver || 1);
    $('thisOverLabel').textContent = `Over ${displayOver}:`;
    let legalInOver = 0;
    for (const b of curOverBalls) {
      if (b.legal) legalInOver++;
      const sp = document.createElement('span');
      sp.className = 'ball-badge ' + badgeClass(b);
      sp.textContent = b.badge ?? b.runs;
      sp.title = `${b.overLabel}: ${b.batter} — ${b.commentary || ''}`;
      pills.appendChild(sp);
    }
    for (let slot = legalInOver + 1; slot <= 6; slot++) {
      const empty = document.createElement('span');
      empty.className = 'ball-slot-empty';
      empty.setAttribute('aria-hidden', 'true');
      pills.appendChild(empty);
    }

    // Live key-stats strip
    const activeForStrip = isInn2 ? inn2 : inn1;
    const maxLegal = Number(sc.oversPerInnings || 5) * 6;
    const ballsLeft = Math.max(0, maxLegal - Number(activeForStrip?.legalBalls || 0));
    const recent6Runs = (sc.recentBalls || []).slice(-6).reduce((acc, b) => acc + Number(b.runs || 0), 0);
    $('ksFours').textContent = activeForStrip?.fours ?? 0;
    $('ksSixes').textContent = activeForStrip?.sixes ?? 0;
    $('ksExtras').textContent = activeForStrip?.extras ?? 0;
    $('ksLast6').textContent = recent6Runs;
    $('ksBallsLeft').textContent = ballsLeft;

    $('predTargetOver').textContent = sc.openPredictionOver > 0
      ? `Inn ${sc.currentInnings} · Over ${sc.openPredictionOver} open`
      : 'Waiting for next innings';

    const sum = sc.innings2Summary || sc.innings1Summary;
    if (sum) {
      $('summaryText').textContent = sum;
      $('summaryCard').classList.remove('hidden');
    } else {
      $('summaryCard').classList.add('hidden');
    }

    // Two batters on crease with real strike rotation!
    const activeInn = isInn2 ? inn2 : inn1;
    const batters = activeInn?.batters || [];
    const bowlers = activeInn?.bowlers || [];
    $('scExtras').textContent = `Extras: ${activeInn?.extras ?? 0}`;

    if (activeInn?.striker && activeInn?.nonStriker) {
      const s = findBatterStats(batters, activeInn.striker);
      const ns = findBatterStats(batters, activeInn.nonStriker);
      $('onCreaseBody').innerHTML = `
        <div class="crease-row">
          <span>${escapeHtml(s.name)}*</span>
          <span class="crease-stats">${s.runs} (${s.balls}) · SR ${s.strikeRate}</span>
        </div>
        <div class="crease-row">
          <span>${escapeHtml(ns.name)}</span>
          <span class="crease-stats">${ns.runs} (${ns.balls}) · SR ${ns.strikeRate}</span>
        </div>
      `;
    } else {
      $('onCreaseBody').innerHTML = '<span class="muted">Awaiting delivery...</span>';
    }

    const curBowl = bowlers[bowlers.length - 1];
    $('currentBowlerBody').innerHTML = curBowl
      ? `<div>${escapeHtml(curBowl.name)}</div><div class="mini-sub">${curBowl.wickets}/${curBowl.runs} (${curBowl.overs} ov) · Econ ${curBowl.economy}</div>`
      : '<span class="muted">Awaiting delivery...</span>';

    // Scorecard Innings toggle (1st / 2nd)
    const inn2Available = isInn2 || ((inn2?.legalBalls || 0) > 0);
    $('innTab1').textContent = `${sc.teamAShort} (${inn1?.runs ?? 0}/${inn1?.wickets ?? 0})`;
    $('innTab2').textContent = inn2Available ? `${sc.teamBShort} (${inn2?.runs ?? 0}/${inn2?.wickets ?? 0})` : `${sc.teamBShort}`;
    $('innTab2').disabled = !inn2Available;
    const viewInnNum = state.selectedScorecardInn && (state.selectedScorecardInn === 1 || inn2Available)
      ? state.selectedScorecardInn
      : (isInn2 ? 2 : 1);
    $('innTab1').classList.toggle('active', viewInnNum === 1);
    $('innTab1').setAttribute('aria-selected', viewInnNum === 1 ? 'true' : 'false');
    $('innTab2').classList.toggle('active', viewInnNum === 2);
    $('innTab2').setAttribute('aria-selected', viewInnNum === 2 ? 'true' : 'false');

    const viewInn = viewInnNum === 2 ? inn2 : inn1;
    const scBatters = viewInn?.batters || [];
    const scBowlers = viewInn?.bowlers || [];
    $('scExtras').textContent = `Extras: ${viewInn?.extras ?? 0}`;

    $('battersBody').innerHTML = scBatters.length
      ? scBatters.map((bt) => {
          const isStriker = !bt.out && viewInn?.striker === bt.name && viewInnNum === (isInn2 ? 2 : 1);
          return `<tr>
            <td>${escapeHtml(bt.name)}${bt.out ? ' <span class="muted">(out)</span>' : (isStriker ? '*' : '')}</td>
            <td><strong>${bt.runs}</strong></td><td>${bt.balls}</td><td>${bt.fours}</td><td>${bt.sixes}</td><td>${bt.strikeRate}</td>
          </tr>`;
        }).join('')
      : '<tr><td colspan="6" class="muted">No batting data yet</td></tr>';

    $('bowlersBody').innerHTML = scBowlers.length
      ? scBowlers.map((bw) => `<tr>
          <td>${escapeHtml(bw.name)}</td>
          <td>${bw.overs}</td><td>${bw.runs}</td><td><strong>${bw.wickets}</strong></td><td>${bw.economy}</td>
        </tr>`).join('')
      : '<tr><td colspan="5" class="muted">No bowling data yet</td></tr>';

    renderManhattan();
  }

  function renderBallFeed() {
    const feed = $('ballFeed');
    $('ballCount').textContent = state.balls.length + (state.balls.length === 1 ? ' delivery' : ' deliveries');

    let filtered = state.balls.slice();
    if (state.commentaryFilter === 'wickets') filtered = filtered.filter((b) => b.wicket);
    else if (state.commentaryFilter === 'boundaries') filtered = filtered.filter((b) => b.runsBatter === 4 || b.runsBatter === 6);
    else if (state.commentaryFilter === 'extras') filtered = filtered.filter((b) => b.extraType && b.extraType !== 'NONE');

    if (!filtered.length) {
      feed.innerHTML = '<div class="empty-state">No deliveries match this filter yet.</div>';
      return;
    }

    const latestFirst = filtered.reverse().slice(0, 60);
    const overTotals = new Map();
    for (const b of state.balls) {
      const k = `${b.cycle}-${b.innings}-${b.over}`;
      const acc = overTotals.get(k) || { runs: 0, wkts: 0, bowler: b.bowler };
      acc.runs += b.runs;
      if (b.wicket) acc.wkts += 1;
      overTotals.set(k, acc);
    }

    const html = [];
    for (const b of latestFirst) {
      if (b.legal && b.ballInOver === 6) {
        const k = `${b.cycle}-${b.innings}-${b.over}`;
        const t = overTotals.get(k);
        html.push(`
          <div class="over-sep">
            <span>END OF OVER ${b.over} · Inn ${b.innings}</span>
            <span>${t.runs} ${t.runs === 1 ? 'run' : 'runs'} · ${t.wkts} ${t.wkts === 1 ? 'wkt' : 'wkts'} · ${escapeHtml(t.bowler)}</span>
          </div>
        `);
      }
      const rowCls = b.wicket ? 'fi-wicket' : (b.runsBatter === 6 ? 'fi-six' : (b.runsBatter === 4 ? 'fi-four' : ''));
      html.push(`
        <div class="feed-item ${rowCls}">
          <div class="feed-over">${escapeHtml(b.overLabel)}</div>
          <div class="ball-badge ${badgeClass(b)}">${escapeHtml(b.badge ?? b.runs)}</div>
          <div class="feed-body">
            <div>${escapeHtml(b.commentary)}</div>
            <div class="feed-meta">${escapeHtml(b.bowler)} to ${escapeHtml(b.batter)} · Inn ${b.innings}</div>
          </div>
        </div>
      `);
    }
    feed.innerHTML = html.join('');
  }

  function upsertBall(ball, fromLive) {
    const MAX_BALLS_IN_MEMORY = 100;
    if (state.balls.some((b) => b.seq === ball.seq)) return;
    state.balls.push(ball);
    state.balls.sort((a, b) => a.seq - b.seq);
    if (state.balls.length > MAX_BALLS_IN_MEMORY) {
      state.balls = state.balls.slice(-MAX_BALLS_IN_MEMORY);
    }
    if (ball.seq > state.lastSeq) state.lastSeq = ball.seq;
    renderBallFeed();
    renderManhattan();

    if (fromLive) {
      if (ball.wicket) {
        flashEvent('wicket', `WICKET! ${ball.batter} is out (${ball.wicketType || 'OUT'})`);
        if (state.notifEnabled && 'Notification' in window && Notification.permission === 'granted') {
          new Notification('WICKET! · Krikbuzz Live', { body: ball.commentary || `${ball.batter} is out!` });
        }
      } else if (ball.runsBatter === 6) {
        flashEvent('six', `SIX! ${ball.batter} sends it into the stands!`);
      } else if (ball.runsBatter === 4) {
        flashEvent('four', `FOUR! Crisp boundary from ${ball.batter}!`);
      }
    }
  }

  function appendChatMsg(msg) {
    const wrap = $('chatMessages');
    if (wrap.querySelector('.empty-state')) wrap.innerHTML = '';
    if (wrap.querySelector(`[data-chat-id="${msg.id}"]`)) return;
    const div = document.createElement('div');
    div.className = 'chat-msg';
    div.dataset.chatId = msg.id;
    div.innerHTML = `<span class="chat-author ${msg.userRole === 'admin' ? 'admin' : ''}">${escapeHtml(msg.userName)}${msg.userRole === 'admin' ? ' (Admin)' : ''}</span><span>${escapeHtml(msg.text)}</span>`;
    wrap.appendChild(div);
    wrap.scrollTop = wrap.scrollHeight;
  }

  function renderLeaderboard(rows) {
    const body = $('leaderboardBody');
    if (!rows || !rows.length) {
      body.innerHTML = '<tr><td colspan="6" class="empty-state compact">No scored predictions yet.</td></tr>';
      return;
    }
    body.innerHTML = rows.map((r) => `<tr>
      <td><strong>#${r.rank}</strong></td><td>${escapeHtml(r.name)}</td><td><strong>${r.points}</strong></td>
      <td>${r.exact}</td><td>${r.adjacent}</td><td>${r.accuracy}%</td>
    </tr>`).join('');
  }

  async function loadMyPredictions() {
    if (!state.token) {
      $('myPredList').innerHTML = '<div class="empty-state compact">Sign in to lock in predictions.</div>';
      return;
    }
    try {
      const res = await fetch(`/api/matches/${state.matchId}/predictions/me`, { headers: authHeaders() });
      if (!res.ok) return;
      const data = await res.json();
      const list = data.predictions || [];
      $('myPredList').innerHTML = list.length
        ? list.map((p) => `
          <div class="pred-item">
            <span>Inn ${p.innings}, Ov ${p.over} → <strong>${escapeHtml(p.bucket)}</strong></span>
            <span>${p.scored ? `${p.actualRuns} (${p.actualBucket}) · <strong>+${p.pointsAwarded}</strong>` : '<span class="muted">Pending</span>'}</span>
          </div>`).join('')
        : '<div class="empty-state compact">No predictions yet.</div>';
    } catch (_) {}
  }

  async function loadInitialData() {
    try {
      const [hRes, mRes] = await Promise.all([fetch('/api/health'), fetch('/api/matches')]);
      if (hRes.ok) {
        const h = await hRes.json();
        $('aiProviderBadge').textContent = h.aiProvider === 'deterministic-grounded' ? 'grounded' : h.aiProvider;
      }
      if (mRes.ok) {
        const data = await mRes.json();
        const cur = (data.matches || []).find((m) => m.matchId === state.matchId) || (data.matches || [])[0];
        if (cur) renderScorecard(cur);
      }
      $('offlineBanner').classList.add('hidden');
    } catch (_) {
      const cached = loadCachedScorecard(state.matchId);
      if (cached) renderScorecard(cached);
      $('offlineBanner').classList.remove('hidden');
    }

    const initialSince = Math.max(0, ((state.scorecard && state.scorecard.lastSeq) || 0) - 100);
    await Promise.all([loadBalls(initialSince), loadChat(), loadLeaderboard(), loadMyPredictions()]);
    connectWs();
  }

  async function loadBalls(since) {
    try {
      const res = await fetch(`/api/matches/${state.matchId}/balls?since=${since}`);
      if (!res.ok) return;
      const data = await res.json();
      for (const b of data.balls || []) upsertBall(b, false);
    } catch (_) {}
  }

  async function loadChat() {
    try {
      const res = await fetch(`/api/matches/${state.matchId}/chat`);
      if (!res.ok) return;
      const data = await res.json();
      $('chatMessages').innerHTML = '';
      if (!(data.messages || []).length) {
        $('chatMessages').innerHTML = '<div class="empty-state">No messages yet. Join the conversation!</div>';
        return;
      }
      for (const msg of data.messages) appendChatMsg(msg);
    } catch (_) {}
  }

  async function loadLeaderboard() {
    try {
      const res = await fetch(`/api/matches/${state.matchId}/leaderboard`);
      if (!res.ok) return;
      const data = await res.json();
      renderLeaderboard(data.leaderboard || []);
    } catch (_) {}
  }

  function connectWs() {
    if (state.ws) { state.ws.onclose = null; state.ws.close(); state.ws = null; }
    if (state.pingTimer) clearInterval(state.pingTimer);

    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
    const url = `${proto}//${location.host}/ws?matchId=${encodeURIComponent(state.matchId)}&since=${state.lastSeq}`;
    setConnStatus('connecting', 'Syncing');

    const ws = new WebSocket(url);
    state.ws = ws;

    ws.onopen = () => {
      state.reconnectAttempts = 0;
      setConnStatus('live', 'Live');
      $('offlineBanner').classList.add('hidden');
      state.pingTimer = setInterval(() => {
        if (ws.readyState === WebSocket.OPEN) ws.send('ping');
      }, 25000);
    };

    ws.onmessage = (evt) => {
      try {
        const msg = JSON.parse(evt.data);
        if (msg.type === 'ball') upsertBall(msg, true);
        else if (msg.type === 'scorecard') renderScorecard(msg.data);
        else if (msg.type === 'chat') appendChatMsg(msg);
        else if (msg.type === 'leaderboard') { renderLeaderboard(msg.data); loadMyPredictions(); }
        else if (msg.type === 'commentary') {
          const target = state.balls.find((b) => b.seq === msg.seq);
          if (target) { target.commentary = msg.commentary; renderBallFeed(); }
        } else if (msg.type === 'summary') {
          $('summaryText').textContent = msg.summary;
          $('summaryCard').classList.remove('hidden');
        }
      } catch (_) {}
    };

    ws.onclose = () => {
      if (state.pingTimer) clearInterval(state.pingTimer);
      setConnStatus('offline', 'Reconnecting');
      const delay = Math.min(8000, 1000 * Math.pow(1.5, state.reconnectAttempts++));
      clearTimeout(state.reconnectTimer);
      state.reconnectTimer = setTimeout(connectWs, delay);
    };
    ws.onerror = () => ws.close();
  }

  document.querySelectorAll('.inn-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.selectedScorecardInn = Number(btn.dataset.inn);
      if (state.scorecard) renderScorecard(state.scorecard);
    });
  });

  document.querySelectorAll('.filter-chip').forEach((chip) => {
    chip.addEventListener('click', () => {
      state.commentaryFilter = chip.dataset.filter;
      document.querySelectorAll('.filter-chip').forEach((c) => c.classList.toggle('active', c === chip));
      renderBallFeed();
    });
  });

  document.querySelectorAll('[data-jump-rail]').forEach((link) => {
    link.addEventListener('click', () => {
      const target = link.dataset.jumpRail;
      document.querySelectorAll('.rail-tab').forEach((b) => b.classList.toggle('active', b.dataset.rail === target));
      document.querySelectorAll('.rail-panel').forEach((p) => p.classList.toggle('active', p.id === 'panel-' + target));
    });
  });

  const savedTheme = localStorage.getItem('kb_theme') || 'light';
  document.documentElement.setAttribute('data-theme', savedTheme);
  setThemeIcon(savedTheme);
  $('themeBtn').addEventListener('click', () => {
    const next = document.documentElement.getAttribute('data-theme') === 'dark' ? 'light' : 'dark';
    document.documentElement.setAttribute('data-theme', next);
    localStorage.setItem('kb_theme', next);
    setThemeIcon(next);
  });

  document.querySelectorAll('.rail-tab').forEach((btn) => {
    btn.addEventListener('click', () => {
      const target = btn.dataset.rail;
      document.querySelectorAll('.rail-tab').forEach((b) => b.classList.toggle('active', b === btn));
      document.querySelectorAll('.rail-panel').forEach((p) => p.classList.toggle('active', p.id === 'panel-' + target));
    });
  });

  document.querySelectorAll('.tab-nav .tab-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      const target = btn.dataset.tab;
      document.querySelectorAll('.tab-nav .tab-btn').forEach((b) => {
        b.classList.toggle('active', b === btn);
        b.setAttribute('aria-selected', b === btn ? 'true' : 'false');
      });
      document.querySelectorAll('.tab-panel').forEach((p) => p.classList.toggle('active', p.id === 'panel-' + target));
    });
  });

  document.querySelectorAll('.bucket-btn').forEach((btn) => {
    btn.addEventListener('click', async () => {
      if (!state.token) { openAuthModal('login'); return; }
      if (!state.scorecard || !state.scorecard.openPredictionOver || state.scorecard.openPredictionOver < 1) {
        showFeedback('predFeedback', 'No upcoming over open for prediction right now.', false);
        return;
      }
      const res = await fetch(`/api/matches/${state.matchId}/predictions`, {
        method: 'POST', headers: authHeaders(),
        body: JSON.stringify({
          innings: state.scorecard.currentInnings,
          over: state.scorecard.openPredictionOver,
          bucket: btn.dataset.bucket,
        }),
      });
      const data = await res.json();
      if (!res.ok) showFeedback('predFeedback', data.error || 'Could not submit prediction', false);
      else {
        showFeedback('predFeedback', `Locked in ${btn.dataset.bucket} for Inn ${state.scorecard.currentInnings}, Over ${state.scorecard.openPredictionOver}.`, true);
        loadMyPredictions();
      }
    });
  });

  $('chatForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    if (!state.token) { openAuthModal('login'); return; }
    const text = $('chatInput').value.trim();
    if (!text) return;
    $('chatFeedback').classList.add('hidden');
    const res = await fetch(`/api/matches/${state.matchId}/chat`, {
      method: 'POST', headers: authHeaders(), body: JSON.stringify({ text }),
    });
    const data = await res.json();
    if (!res.ok) showFeedback('chatFeedback', `${res.status}: ${data.error || 'Message rejected'}`, false);
    else $('chatInput').value = '';
  });

  async function submitAsk(question) {
    const q = question.trim();
    if (!q) return;
    const hist = $('askHistory');
    if (hist.querySelector('.empty-state')) hist.innerHTML = '';

    const qEl = document.createElement('div');
    qEl.className = 'ask-q'; qEl.textContent = q;
    hist.appendChild(qEl);

    const aEl = document.createElement('div');
    aEl.className = 'ask-a'; aEl.textContent = 'Checking live match data...';
    hist.appendChild(aEl);
    hist.scrollTop = hist.scrollHeight;

    try {
      const res = await fetch(`/api/matches/${state.matchId}/ask`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ question: q }),
      });
      const data = await res.json();
      aEl.textContent = data.answer || data.error || 'Could not answer right now.';
    } catch (_) {
      aEl.textContent = 'Network error while querying match data.';
    }
    hist.scrollTop = hist.scrollHeight;
  }

  $('askForm').addEventListener('submit', (e) => {
    e.preventDefault();
    const q = $('askInput').value; $('askInput').value = ''; submitAsk(q);
  });
  document.querySelectorAll('[data-ask]').forEach((btn) => {
    btn.addEventListener('click', () => submitAsk(btn.dataset.ask));
  });

  const SpeechRec = window.SpeechRecognition || window.webkitSpeechRecognition;
  if (SpeechRec) {
    const rec = new SpeechRec();
    rec.lang = 'en-IN'; rec.interimResults = false;
    $('voiceBtn').addEventListener('click', () => { $('voiceBtn').classList.add('listening'); rec.start(); });
    rec.onresult = (e) => { const t = e.results[0][0].transcript; $('askInput').value = t; submitAsk(t); };
    rec.onend = () => $('voiceBtn').classList.remove('listening');
    rec.onerror = () => $('voiceBtn').classList.remove('listening');
  }

  setNotifIcon(state.notifEnabled);
  $('notifBtn').addEventListener('click', async () => {
    if (!('Notification' in window)) return;
    if (state.notifEnabled) {
      state.notifEnabled = false; localStorage.setItem('kb_notif', '0'); setNotifIcon(false); return;
    }
    const perm = await Notification.requestPermission();
    if (perm === 'granted') {
      state.notifEnabled = true; localStorage.setItem('kb_notif', '1'); setNotifIcon(true);
      new Notification('Krikbuzz Live Alerts Enabled', { body: 'You will be alerted on every live wicket.' });
    }
  });

  document.querySelectorAll('[data-sim]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const payload = JSON.parse(btn.dataset.sim);
      const res = await fetch(`/api/matches/${state.matchId}/simulate`, {
        method: 'POST', headers: authHeaders(), body: JSON.stringify(payload),
      });
      if (!res.ok) alert('Admin authorization required to simulate.');
    });
  });

  $('refreshLbBtn').addEventListener('click', loadLeaderboard);

  function openAuthModal(mode = 'login') {
    state.authMode = mode;
    $('authModalTitle').textContent = mode === 'login' ? 'Sign in to Krikbuzz Live' : 'Create your fan account';
    $('nameGroup').classList.toggle('hidden', mode === 'login');
    $('authName').required = mode === 'signup';
    $('modeLoginBtn').classList.toggle('active', mode === 'login');
    $('modeSignupBtn').classList.toggle('active', mode === 'signup');
    $('authSubmitBtn').textContent = mode === 'login' ? 'Login' : 'Sign Up';
    $('authError').classList.add('hidden');
    $('authModal').classList.remove('hidden');
  }

  $('authBtn').addEventListener('click', () => {
    if (state.user) {
      state.token = null; state.user = null;
      localStorage.removeItem('kb_token'); localStorage.removeItem('kb_user');
      updateAuthUI(); loadMyPredictions();
    } else openAuthModal('login');
  });
  $('closeAuthBtn').addEventListener('click', () => $('authModal').classList.add('hidden'));
  $('authBackdrop').addEventListener('click', () => $('authModal').classList.add('hidden'));
  $('modeLoginBtn').addEventListener('click', () => openAuthModal('login'));
  $('modeSignupBtn').addEventListener('click', () => openAuthModal('signup'));

  $('authForm').addEventListener('submit', async (e) => {
    e.preventDefault();
    const endpoint = state.authMode === 'login' ? '/api/auth/login' : '/api/auth/signup';
    const body = { email: $('authEmail').value.trim(), password: $('authPassword').value };
    if (state.authMode === 'signup') body.name = $('authName').value.trim();

    const res = await fetch(endpoint, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
    const data = await res.json();
    if (!res.ok) { $('authError').textContent = data.error || 'Authentication failed'; $('authError').classList.remove('hidden'); return; }
    state.token = data.token; state.user = data.user;
    localStorage.setItem('kb_token', data.token); localStorage.setItem('kb_user', JSON.stringify(data.user));
    updateAuthUI(); $('authModal').classList.add('hidden'); loadMyPredictions();
  });

  window.addEventListener('offline', () => $('offlineBanner').classList.remove('hidden'));
  window.addEventListener('online', () => { $('offlineBanner').classList.add('hidden'); connectWs(); });

  if ('serviceWorker' in navigator) navigator.serviceWorker.register('/sw.js').catch(() => {});

  updateAuthUI();
  loadInitialData();
})();
