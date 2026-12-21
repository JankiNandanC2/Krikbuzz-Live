(() => {
  'use strict';

  const state = {
    matches: [],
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

  function crestClass(shortName) {
    const s = (shortName || '').toLowerCase();
    if (s.includes('aus')) return 'crest-aus';
    if (s.includes('mum')) return 'crest-mum';
    if (s.includes('blr')) return 'crest-blr';
    return 'crest-ind';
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
    $('connPill').className = 'conn-pill ' + mode;
    $('connText').textContent = text;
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
    state.flashTimer = setTimeout(() => el.classList.add('hidden'), 2600);
  }

  function updateAuthUI() {
    const btn = $('authBtn');
    const adminBar = $('adminControls');
    if (state.user) {
      btn.textContent = state.user.name.split(' ')[0] + (state.user.role === 'admin' ? ' ★' : '');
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

  function renderMatchTabs() {
    const wrap = $('matchTabs');
    wrap.innerHTML = '';
    for (const m of state.matches) {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'match-card-tab' + (m.matchId === state.matchId ? ' active' : '');
      b.innerHTML = `
        <div class="mct-top">
          <span class="mct-live">● ${escapeHtml(m.status || 'LIVE')}</span>
          <span>${m.oversPerInnings} ov T20</span>
        </div>
        <div class="mct-teams">${escapeHtml(m.teamAShort)} vs ${escapeHtml(m.teamBShort)}</div>
        <div class="mct-score">${m.runs}/${m.wickets} (${escapeHtml(m.overs)} ov) · CRR ${Number(m.runRate || 0).toFixed(2)}</div>
      `;
      b.addEventListener('click', () => switchMatch(m.matchId));
      wrap.appendChild(b);
    }
  }

  function computeWinProb(sc) {
    // Real heuristic derived strictly from live match state (no fake random numbers)
    if (sc.currentInnings === 1) {
      const crr = Number(sc.runRate || 0);
      const wkts = Number(sc.wickets || 0);
      let a = 50 + (crr - 8.5) * 4 - (wkts * 4);
      return Math.max(15, Math.min(85, Math.round(a)));
    }
    const target = Number(sc.target || 1);
    const runs = Number(sc.runs || 0);
    const wkts = Number(sc.wickets || 0);
    const totalBalls = Number(sc.oversPerInnings || 5) * 6;
    const ballsLeft = Math.max(0, totalBalls - Number(sc.legalBalls || 0));
    const need = target - runs;
    if (need <= 0) return 0; // Team B won
    if (ballsLeft === 0 || wkts >= 10) return 100; // Team A won
    const rrr = (need * 6) / ballsLeft;
    const crr = Number(sc.runRate || 0);
    let teamBProb = 50 + (crr - rrr) * 6 - (wkts * 5);
    teamBProb = Math.max(8, Math.min(92, Math.round(teamBProb)));
    return 100 - teamBProb;
  }

  function renderManhattan() {
    const chart = $('manhattanChart');
    if (!state.scorecard) return;
    const curInn = state.scorecard.currentInnings || 1;
    const curCycle = state.scorecard.cycle || 1;
    const innBalls = state.balls.filter((b) => b.cycle === curCycle && b.innings === curInn);
    $('manhattanSub').textContent = `Innings ${curInn}`;

    if (!innBalls.length) {
      chart.innerHTML = '<div class="empty-state compact">Chart builds automatically as overs progress.</div>';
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
          <div class="m-bar-wrap">
            <div class="m-bar ${d.wickets ? 'has-wkt' : ''}" style="height:${pct}%"></div>
          </div>
          <span class="m-label">Ov ${ov}</span>
        </div>
      `;
    }).join('');
  }

  function renderScorecard(sc) {
    if (!sc) return;
    state.scorecard = sc;
    cacheScorecard(sc);

    $('matchStatusBadge').textContent = sc.status || 'LIVE';
    $('matchTitle').textContent = sc.title || sc.matchId;
    $('matchVenue').textContent = sc.venue || '';
    $('seqBadge').textContent = 'Ball #' + (sc.lastSeq ?? state.lastSeq);
    if (typeof sc.wsClients === 'number') {
      $('clientsBadge').textContent = sc.wsClients;
    }

    // Update team strip entry so carousel stays live
    const idx = state.matches.findIndex((m) => m.matchId === sc.matchId);
    if (idx >= 0) {
      state.matches[idx] = { ...state.matches[idx], ...sc };
      renderMatchTabs();
    }

    const inn1 = sc.innings1;
    const inn2 = sc.innings2;
    const isInn2 = sc.currentInnings === 2;

    $('crestA').textContent = sc.teamAShort;
    $('crestA').className = 'team-crest ' + crestClass(sc.teamAShort);
    $('teamAName').textContent = sc.teamA;
    $('crestB').textContent = sc.teamBShort;
    $('crestB').className = 'team-crest ' + crestClass(sc.teamBShort);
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
    $('targetBox').style.display = sc.target != null ? '' : 'none';
    if (sc.target != null) $('scoreTarget').textContent = sc.target;
    $('rrrBox').style.display = sc.requiredRunRate != null ? '' : 'none';
    if (sc.requiredRunRate != null) $('scoreRrr').textContent = Number(sc.requiredRunRate).toFixed(2);

    // Win probability bar
    const probA = computeWinProb(sc);
    const probB = 100 - probA;
    $('wpLeftLabel').textContent = `${sc.teamAShort} ${probA}%`;
    $('wpRightLabel').textContent = `${sc.teamBShort} ${probB}%`;
    $('wpBarA').style.width = probA + '%';
    $('wpBarB').style.width = probB + '%';

    // Recent balls strip
    const pills = $('recentPills');
    pills.innerHTML = '';
    for (const b of (sc.recentBalls || []).slice(-10)) {
      const sp = document.createElement('span');
      sp.className = 'ball-badge ' + badgeClass(b);
      sp.textContent = b.badge ?? b.runs;
      sp.title = `${b.overLabel}: ${b.batter} — ${b.commentary || ''}`;
      pills.appendChild(sp);
    }

    // Prediction target over
    $('predTargetOver').textContent = sc.openPredictionOver > 0
      ? `Inn ${sc.currentInnings} · Over ${sc.openPredictionOver} open`
      : 'Waiting for next innings';

    // AI Innings summary (G2)
    const sum = sc.innings2Summary || sc.innings1Summary;
    if (sum) {
      $('summaryText').textContent = sum;
      $('summaryCard').classList.remove('hidden');
    } else {
      $('summaryCard').classList.add('hidden');
    }

    // Spotlight: real current batter & bowler
    const activeInn = isInn2 ? inn2 : inn1;
    const batters = activeInn?.batters || [];
    const bowlers = activeInn?.bowlers || [];
    $('scExtras').textContent = `Extras: ${activeInn?.extras ?? 0}`;

    const notOut = batters.filter((b) => !b.out);
    const curBat = notOut[notOut.length - 1] || batters[batters.length - 1];
    $('onCreaseBody').innerHTML = curBat
      ? `<div>${escapeHtml(curBat.name)}*</div><div class="mini-sub">${curBat.runs} (${curBat.balls}) · ${curBat.fours}×4, ${curBat.sixes}×6 · SR ${curBat.strikeRate}</div>`
      : '<span class="muted">Awaiting delivery...</span>';

    const curBowl = bowlers[bowlers.length - 1];
    $('currentBowlerBody').innerHTML = curBowl
      ? `<div>${escapeHtml(curBowl.name)}</div><div class="mini-sub">${curBowl.wickets}/${curBowl.runs} (${curBowl.overs} ov) · Econ ${curBowl.economy}</div>`
      : '<span class="muted">Awaiting delivery...</span>';

    // Scorecard tables
    $('battersBody').innerHTML = batters.length
      ? batters.map((bt) => `<tr>
          <td>${escapeHtml(bt.name)}${bt.out ? ' <span class="muted">(out)</span>' : '*'}</td>
          <td><strong>${bt.runs}</strong></td><td>${bt.balls}</td><td>${bt.fours}</td><td>${bt.sixes}</td><td>${bt.strikeRate}</td>
        </tr>`).join('')
      : '<tr><td colspan="6" class="muted">No batting data yet</td></tr>';

    $('bowlersBody').innerHTML = bowlers.length
      ? bowlers.map((bw) => `<tr>
          <td>${escapeHtml(bw.name)}</td>
          <td>${bw.overs}</td><td>${bw.runs}</td><td><strong>${bw.wickets}</strong></td><td>${bw.economy}</td>
        </tr>`).join('')
      : '<tr><td colspan="5" class="muted">No bowling data yet</td></tr>';

    renderManhattan();
  }

  function renderBallFeed() {
    const feed = $('ballFeed');
    $('ballCount').textContent = state.balls.length + ' deliveries';
    if (!state.balls.length) {
      feed.innerHTML = '<div class="empty-state">Waiting for live deliveries...</div>';
      return;
    }

    const latestFirst = state.balls.slice().reverse().slice(0, 60);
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
            <span>${t.runs} runs · ${t.wkts} wkt · ${escapeHtml(t.bowler)}</span>
          </div>
        `);
      }
      html.push(`
        <div class="feed-item">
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
    if (state.balls.some((b) => b.seq === ball.seq)) return;
    state.balls.push(ball);
    state.balls.sort((a, b) => a.seq - b.seq);
    if (ball.seq > state.lastSeq) state.lastSeq = ball.seq;
    $('seqBadge').textContent = 'Ball #' + state.lastSeq;
    renderBallFeed();
    renderManhattan();

    if (fromLive) {
      if (ball.wicket) {
        flashEvent('wicket', `WICKET! ${ball.batter} is out (${ball.wicketType || 'OUT'})`);
        if (state.notifEnabled && 'Notification' in window && Notification.permission === 'granted') {
          new Notification('WICKET! · Krikbuzz Live', { body: ball.commentary || `${ball.batter} is out!` });
        }
      } else if (ball.runsBatter === 6) {
        flashEvent('six', `SIX! ${ball.batter} launches it into the stands!`);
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
    div.innerHTML = `<span class="chat-author ${msg.userRole === 'admin' ? 'admin' : ''}">${escapeHtml(msg.userName)}${msg.userRole === 'admin' ? ' ★' : ''}</span><span>${escapeHtml(msg.text)}</span>`;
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
      $('myPredList').innerHTML = '<div class="empty-state compact">Sign in to lock in over predictions.</div>';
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
        : '<div class="empty-state compact">No predictions yet for this match.</div>';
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
        state.matches = data.matches || [];
        renderMatchTabs();
        const cur = state.matches.find((m) => m.matchId === state.matchId) || state.matches[0];
        if (cur) {
          state.matchId = cur.matchId;
          renderScorecard(cur);
        }
      }
      $('offlineBanner').classList.add('hidden');
    } catch (_) {
      const cached = loadCachedScorecard(state.matchId);
      if (cached) renderScorecard(cached);
      $('offlineBanner').classList.remove('hidden');
    }

    await Promise.all([loadBalls(0), loadChat(), loadLeaderboard(), loadMyPredictions()]);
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
        $('chatMessages').innerHTML = '<div class="empty-state">No messages yet. Start the conversation!</div>';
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
    setConnStatus('connecting', 'Connecting');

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

  async function switchMatch(id) {
    if (id === state.matchId) return;
    state.matchId = id;
    state.balls = [];
    state.lastSeq = 0;
    renderMatchTabs();
    renderBallFeed();
    await loadInitialData();
  }

  // Desktop right-rail tabs
  document.querySelectorAll('.rail-tab').forEach((btn) => {
    btn.addEventListener('click', () => {
      const target = btn.dataset.rail;
      document.querySelectorAll('.rail-tab').forEach((b) => b.classList.toggle('active', b === btn));
      document.querySelectorAll('.rail-panel').forEach((p) => p.classList.toggle('active', p.id === 'panel-' + target));
    });
  });

  // Mobile tabs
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

  // Predictions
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

  // Chat submit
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

  // Ask the Match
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

  // Voice Ask (Bonus)
  const SpeechRec = window.SpeechRecognition || window.webkitSpeechRecognition;
  if (SpeechRec) {
    const rec = new SpeechRec();
    rec.lang = 'en-IN'; rec.interimResults = false;
    $('voiceBtn').addEventListener('click', () => { $('voiceBtn').classList.add('listening'); rec.start(); });
    rec.onresult = (e) => { const t = e.results[0][0].transcript; $('askInput').value = t; submitAsk(t); };
    rec.onend = () => $('voiceBtn').classList.remove('listening');
    rec.onerror = () => $('voiceBtn').classList.remove('listening');
  }

  // Wicket Push Notifications (Bonus)
  $('notifBtn').addEventListener('click', async () => {
    if (!('Notification' in window)) return;
    if (state.notifEnabled) {
      state.notifEnabled = false; localStorage.setItem('kb_notif', '0'); $('notifIcon').textContent = '🔕'; return;
    }
    const perm = await Notification.requestPermission();
    if (perm === 'granted') {
      state.notifEnabled = true; localStorage.setItem('kb_notif', '1'); $('notifIcon').textContent = '🔔';
      new Notification('Krikbuzz Live Alerts Enabled', { body: 'You will be alerted on every live wicket.' });
    }
  });
  $('notifIcon').textContent = state.notifEnabled ? '🔔' : '🔕';

  // Admin sim buttons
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

  // Auth modal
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
