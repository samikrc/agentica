/**
 * chat.js — Chat rendering and SSE stream management.
 * Depends on: api.js, marked.min.js
 */

const Chat = (() => {
  let _sessionId    = null;
  let _session      = null;
  let _activeStream = null;
  let _activeRunId  = null;

  const messagesEl = document.getElementById('messages');
  const inputEl    = document.getElementById('msg-input');
  const btnSend    = document.getElementById('btn-send');
  const titleEl    = document.getElementById('chat-title');
  const pathEl     = document.getElementById('chat-path');
  const createdEl  = document.getElementById('chat-created');
  const researchBtn = document.getElementById('btn-research-mode');

  function setSession(session) {
    _sessionId = session?.id ?? null;
    _session   = session ?? null;
    updateHeader(session);
    messagesEl.innerHTML = '';
    inputEl.disabled     = !session;
    btnSend.disabled     = !session;
    if (session) loadHistory();
  }

  function updateHeader(session) {
    titleEl.textContent  = session ? session.title : 'Select or create a session';
    titleEl.disabled     = !session;
    const workspaceLabel = session?.workspaceKind === 'ephemeral' ? 'Temporary workspace' : 'Working folder';
    pathEl.textContent   = session?.rootPath ? `${workspaceLabel}: ${session.rootPath}` : '';
    createdEl.textContent = session ? `Created: ${formatSessionTime(session.createdAt)}` : '';
    if (researchBtn) {
      const enabled = !!session?.researchMode;
      researchBtn.disabled = !session;
      researchBtn.classList.toggle('active', enabled);
      researchBtn.textContent = `Research mode: ${enabled ? 'on' : 'off'}`;
      researchBtn.title = enabled
        ? 'All public web domains are allowed for this session; document downloads and suspicious URLs still prompt'
        : 'Allow all public web domains for this session; document downloads and suspicious URLs still prompt';
    }
  }

  researchBtn?.addEventListener('click', async () => {
    if (!_sessionId || !_session) return;
    const enabling = !_session.researchMode;
    if (enabling && !confirm(
      'Research mode skips first-seen-domain prompts for this session.\n\n' +
      'Document downloads and suspicious outbound URLs will still require approval.\n\n' +
      'Enable research mode?'
    )) return;

    researchBtn.disabled = true;
    try {
      const updated = await Api.post(`/sessions/${_sessionId}/research-mode`, {
        enabled: enabling
      });
      _session = updated;
      updateHeader(updated);
      Sessions.setSession(updated, false);
    } catch (err) {
      console.error('Failed to toggle research mode:', err);
      alert(`Failed to update research mode: ${err.message}`);
    } finally {
      researchBtn.disabled = !_session;
    }
  });

  function formatSessionTime(value) {
    if (!value) return '';
    const date = new Date(value);
    if (Number.isNaN(date.getTime())) return value;
    return date.toLocaleString();
  }

  // ── Markdown ──────────────────────────────────────────────────────────────

  function bulletPlanSteps(text) {
    if (!text) return '';

    const actionLine = /^(\s*)(?![-*]\s+)(?:\*\*)?(List|Search|Read|Analyze|Synthesize|Extract|Compare|Review|Check|Run|Execute|Fetch|Get|Look|Find|Scan|Summarize|Draft|Write|Create|Generate|Query|Call)\b/i;
    const lines = text.split(/\r?\n/);
    const out = [];
    let inPlan = false;
    let inBullets = false;

    for (const line of lines) {
      const trimmed = line.trim();
      const isActionLine = actionLine.test(line);
      const isToolOrCommand = /^run\(|^files\.|^```/.test(trimmed);

      if (/\b(my plan|plan|i will)[:;]/i.test(line)) {
        inPlan = true;
      }

      if (inPlan && isActionLine && !isToolOrCommand) {
        if (!inBullets && out.length > 0 && out[out.length - 1] !== '') {
          out.push('');
        }
        out.push(line.replace(actionLine, (match, indent) => `${indent}- ${match.slice(indent.length)}`));
        inBullets = true;
        continue;
      }

      if (inBullets && trimmed !== '' && !isActionLine) {
        if (out.length > 0 && out[out.length - 1] !== '') {
          out.push('');
        }
        inBullets = false;
        inPlan = false;
      }

      out.push(line);
    }

    return out.join('\n');
  }

  function renderMarkdown(text) {
    return marked.parse(bulletPlanSteps(text || ''), { breaks: true, gfm: true });
  }

  // ── Step/turn DOM helpers ─────────────────────────────────────────────────

  /**
   * Creates the outer agent-steps block that sits above the final answer bubble.
   * Returns { stepsEl, addIteration }.
   * addIteration(n) → { thinkingEl, addToolChip }
   */
  function createStepsBlock() {
    const wrap = document.createElement('div');
    wrap.className = 'agent-steps';

    const header = document.createElement('div');
    header.className = 'agent-steps-header';
    header.textContent = 'Steps';
    header.addEventListener('click', () => wrap.classList.toggle('collapsed'));
    wrap.appendChild(header);

    const body = document.createElement('div');
    body.className = 'agent-steps-body';
    wrap.appendChild(body);

    function addIteration(n) {
      const iterEl = document.createElement('div');
      iterEl.className = 'agent-iter';

      const iterHeader = document.createElement('div');
      iterHeader.className = 'agent-iter-header';
      iterHeader.textContent = `Turn ${n}`;
      iterHeader.addEventListener('click', () => iterEl.classList.toggle('collapsed'));
      iterEl.appendChild(iterHeader);

      const thinkingEl = document.createElement('div');
      thinkingEl.className = 'agent-thinking';
      iterEl.appendChild(thinkingEl);

      function addToolChip(command) {
        const chip = document.createElement('div');
        chip.className = 'agent-tool-chip';

        const cmdEl = document.createElement('div');
        cmdEl.className = 'agent-tool-cmd';
        const cmdText = document.createElement('span');
        cmdText.className = 'agent-tool-cmd-text';
        cmdText.textContent = command;
        cmdEl.appendChild(cmdText);
        const pctEl = document.createElement('span');
        pctEl.className = 'agent-tool-progress-pct';
        cmdEl.appendChild(pctEl);
        chip.appendChild(cmdEl);

        // Thin progress strip under the header — hidden until the first
        // tool_progress event arrives, removed again on tool_result.
        const trackEl = document.createElement('div');
        trackEl.className = 'agent-tool-progress';
        const fillEl = document.createElement('div');
        fillEl.className = 'agent-tool-progress-fill';
        trackEl.appendChild(fillEl);
        chip.appendChild(trackEl);

        const resultEl = document.createElement('div');
        resultEl.className = 'agent-tool-result';
        chip.appendChild(resultEl);

        iterEl.appendChild(chip);
        return resultEl;
      }

      body.appendChild(iterEl);
      return { thinkingEl, addToolChip };
    }

    return { stepsEl: wrap, addIteration };
  }

  // ── Web tool result cards ─────────────────────────────────────────────────

  function parseToolEnvelope(output) {
    const lines = String(output || '').split('\n');
    const meta = {};
    let bodyStart = -1;
    for (let i = 0; i < lines.length; i++) {
      if (lines[i] === '─────') { bodyStart = i + 1; break; }
      const match = lines[i].match(/^─\s+([^:]+):\s*(.*)$/);
      if (match) meta[match[1].trim()] = match[2].trim();
    }
    return { meta, body: bodyStart >= 0 ? lines.slice(bodyStart).join('\n') : '' };
  }

  function parseSearchResults(body) {
    const results = [];
    let current = null;
    for (const line of String(body || '').split('\n')) {
      const title = line.match(/^\d+\.\s+(.*)$/);
      if (title) {
        current = { title: title[1], url: '', snippet: '' };
        results.push(current);
        continue;
      }
      const url = line.match(/^\s+URL:\s+(.*)$/);
      if (url && current) { current.url = url[1].trim(); continue; }
      const snippet = line.match(/^\s+Snippet:\s+(.*)$/);
      if (snippet && current) current.snippet = snippet[1].trim();
    }
    return results;
  }

  function safeHost(url) {
    try { return new URL(url).hostname; } catch { return ''; }
  }

  function safePath(url) {
    try {
      const parsed = new URL(url);
      return parsed.pathname === '/' ? '' : parsed.pathname;
    } catch { return ''; }
  }

  function searchCard(meta, body) {
    const wrap = document.createElement('div');
    wrap.className = 'web-results';

    const header = document.createElement('div');
    header.className = 'web-results-header';
    const count = Number(meta.results || 0);
    header.textContent = `${count} result${count === 1 ? '' : 's'}` +
      (meta.engine ? ` · ${meta.engine}` : '') +
      (meta.domain ? ` · ${meta.domain}` : '');
    wrap.appendChild(header);

    const results = parseSearchResults(body);
    if (!results.length) {
      const empty = document.createElement('div');
      empty.className = 'web-results-empty';
      empty.textContent = body.trim() ||
        (meta.stored ? `Full results stored at ${meta.stored}` : 'No web results found.');
      wrap.appendChild(empty);
      return wrap;
    }

    for (const result of results) {
      const card = document.createElement('div');
      card.className = 'web-result';

      const badge = document.createElement('span');
      badge.className = 'web-result-badge';
      badge.textContent = (safeHost(result.url) || '?').charAt(0).toUpperCase();
      card.appendChild(badge);

      const main = document.createElement('div');
      main.className = 'web-result-main';

      const title = document.createElement(result.url ? 'a' : 'div');
      title.className = 'web-result-title';
      title.textContent = result.title;
      if (result.url) {
        title.href = result.url;
        title.target = '_blank';
        title.rel = 'noopener noreferrer';
      }
      main.appendChild(title);

      const location = document.createElement('div');
      location.className = 'web-result-location';
      location.textContent = safeHost(result.url) + safePath(result.url);
      main.appendChild(location);

      if (result.snippet) {
        const snippet = document.createElement('div');
        snippet.className = 'web-result-snippet';
        snippet.textContent = result.snippet;
        main.appendChild(snippet);
      }
      card.appendChild(main);
      wrap.appendChild(card);
    }
    return wrap;
  }

  function fetchCard(meta, body) {
    const wrap = document.createElement('div');
    wrap.className = 'web-fetch-card';

    const title = document.createElement('a');
    title.className = 'web-result-title';
    title.textContent = meta.title || meta.finalUrl || meta.url || 'Fetched page';
    if (meta.finalUrl || meta.url) {
      title.href = meta.finalUrl || meta.url;
      title.target = '_blank';
      title.rel = 'noopener noreferrer';
    }
    wrap.appendChild(title);

    const location = document.createElement('div');
    location.className = 'web-result-location';
    location.textContent = (safeHost(meta.finalUrl || meta.url) + safePath(meta.finalUrl || meta.url)) || (meta.finalUrl || meta.url || '');
    wrap.appendChild(location);

    const facts = [];
    if (meta.contentType) facts.push(meta.contentType);
    if (meta.conversion) facts.push(meta.conversion);
    if (meta.chars) facts.push(`${meta.chars} chars`);
    if (meta.pages) facts.push(`${meta.pages} pages`);
    if (meta.truncated === 'true') facts.push('truncated');
    if (facts.length) {
      const factEl = document.createElement('div');
      factEl.className = 'web-fetch-facts';
      factEl.textContent = facts.join(' · ');
      wrap.appendChild(factEl);
    }

    if (body.trim()) {
      const pre = document.createElement('pre');
      pre.className = 'web-fetch-content';
      pre.textContent = body.trim();
      wrap.appendChild(pre);
    } else if (meta.stored) {
      const stored = document.createElement('div');
      stored.className = 'web-results-empty';
      stored.textContent = `Full content stored at ${meta.stored}`;
      wrap.appendChild(stored);
    }
    return wrap;
  }

  function renderToolResult(resultEl, command, output) {
    const text = String(output || '');
    const isSearch = /^\$\s+web_search\b/.test(command) || text.startsWith('$ web_search');
    const isFetch  = /^\$\s+web_fetch\b/.test(command) || text.startsWith('$ web_fetch');
    if (!isSearch && !isFetch) {
      resultEl.textContent = text;
      return;
    }
    const parsed = parseToolEnvelope(text);
    if (/^error:/m.test(text) && !parsed.body.trim()) {
      resultEl.textContent = text;
      return;
    }
    while (resultEl.firstChild) resultEl.removeChild(resultEl.firstChild);
    resultEl.appendChild(isSearch ? searchCard(parsed.meta, parsed.body) : fetchCard(parsed.meta, parsed.body));
    resultEl.classList.add('web-tool-result');
  }

  /**
   * Renders a complete AgentTurn (from history reload) as a steps block.
   * Groups steps by iteration and populates thinking/tool_call rows.
   */
  function renderTurnSteps(turn) {
    const { stepsEl, addIteration } = createStepsBlock();
    stepsEl.classList.add('collapsed');  // start collapsed on reload

    // Group steps by iteration number
    const byIter = {};
    for (const step of turn.steps) {
      if (!byIter[step.iteration]) byIter[step.iteration] = [];
      byIter[step.iteration].push(step);
    }

    for (const iterNum of Object.keys(byIter).sort((a, b) => a - b)) {
      const { thinkingEl, addToolChip } = addIteration(Number(iterNum));
      for (const step of byIter[iterNum]) {
        if (step.stepType === 'thinking') {
          thinkingEl.innerHTML = renderMarkdown(step.content);
        } else if (step.stepType === 'tool_call') {
          const resultEl = addToolChip(step.command);
          renderToolResult(resultEl, step.command, step.result);
          resultEl.classList.add(step.result.includes('\nerror:') ? 'error' : 'ok');
          // Tool result starts collapsed; click chip header to expand
          const chip = resultEl.parentElement;
          chip.querySelector('.agent-tool-cmd').addEventListener('click', () =>
            chip.classList.toggle('expanded')
          );
        }
      }
    }

    return stepsEl;
  }

  // ── Token stats UI ────────────────────────────────────────────────────────

  function tokenStatRow(label, value, className = 'msg-token-stat') {
    return `<div class="${className}"><span class="msg-token-stat-label">${label}</span>` +
      `<span class="msg-token-stat-value">${value}</span></div>`;
  }

  function makeTokenStatsUI(stats) {
    const chartBtn = document.createElement('button');
    chartBtn.className = 'msg-action-btn';
    chartBtn.title = 'Token usage';
    chartBtn.innerHTML = '<img src="icons/chart.svg" alt="" width="16" height="16"/>';

    const statsEl = document.createElement('div');
    statsEl.className = 'msg-token-stats';
    const latencySec = (stats.latencyMs / 1000).toFixed(1) + 's';

    if (stats.vision) {
      // Split text-chat calls from page transcription calls so the popup shows
      // where the tokens actually went.
      const textCalls = Math.max(stats.turns - stats.vision.pages, 0);
      const textIn    = Math.max(stats.inputTokens - stats.vision.inputTokens, 0);
      const textOut   = Math.max(stats.outputTokens - stats.vision.outputTokens, 0);
      const visionPages = `${stats.vision.pages} ${stats.vision.pages === 1 ? 'page' : 'pages'}`;
      const visionValue = (tokens) => {
        if (stats.vision.reportedPages === 0) return 'not reported';
        const base = tokens.toLocaleString();
        return stats.vision.reportedPages < stats.vision.pages
          ? `${base} (${stats.vision.reportedPages}/${stats.vision.pages} pages)`
          : base;
      };
      statsEl.innerHTML =
        tokenStatRow('Tokens In', stats.inputTokens.toLocaleString()) +
        tokenStatRow(`↳ Text (${textCalls} ${textCalls === 1 ? 'call' : 'calls'})`,
          textIn.toLocaleString(), 'msg-token-stat msg-token-stat-sub') +
        tokenStatRow(`↳ Vision (${visionPages})`,
          visionValue(stats.vision.inputTokens), 'msg-token-stat msg-token-stat-sub') +
        tokenStatRow('Tokens Out', stats.outputTokens.toLocaleString()) +
        tokenStatRow(`↳ Text (${textCalls} ${textCalls === 1 ? 'call' : 'calls'})`,
          textOut.toLocaleString(), 'msg-token-stat msg-token-stat-sub') +
        tokenStatRow(`↳ Vision (${visionPages})`,
          visionValue(stats.vision.outputTokens), 'msg-token-stat msg-token-stat-sub') +
        tokenStatRow('Total Time', latencySec) +
        tokenStatRow('LLM Calls', `${stats.turns} (${textCalls} text + ${stats.vision.pages} vision)`);
    } else {
      statsEl.innerHTML =
        tokenStatRow('Tokens In', stats.inputTokens.toLocaleString()) +
        tokenStatRow('Tokens Out', stats.outputTokens.toLocaleString()) +
        tokenStatRow('Total Time', latencySec) +
        tokenStatRow('Turns', stats.turns);
    }

    chartBtn.addEventListener('click', () => statsEl.classList.toggle('visible'));
    return [chartBtn, statsEl];
  }

  // ── Token usage aggregation ───────────────────────────────────────────────

  /**
   * Sums token usage rows for one trace, splitting out VLM transcription calls
   * (rows recorded with kind "vision") when they exist.
   * Null token counts mean "provider reported no usage" and are summed as zero
   * while being tracked so the popup can say so instead of showing a false 0.
   */
  function sumTokenStats(usageList, traceId) {
    const stats  = { inputTokens: 0, outputTokens: 0, latencyMs: 0, turns: 0, vision: null };
    const vision = { inputTokens: 0, outputTokens: 0, latencyMs: 0, pages: 0, reportedPages: 0 };
    for (const u of usageList) {
      if (u.traceId !== traceId) continue;
      stats.inputTokens  += u.promptTokens ?? 0;
      stats.outputTokens += u.completionTokens ?? 0;
      stats.latencyMs    += u.latencyMs;
      stats.turns        += 1;
      if (u.kind === 'vision') {
        vision.inputTokens  += u.promptTokens ?? 0;
        vision.outputTokens += u.completionTokens ?? 0;
        vision.latencyMs    += u.latencyMs;
        vision.pages        += 1;
        if (u.promptTokens != null || u.completionTokens != null) vision.reportedPages += 1;
      }
    }
    if (vision.pages > 0 && vision.pages < stats.turns) stats.vision = vision;
    return stats;
  }

  // ── Message rendering ─────────────────────────────────────────────────────

  function appendMessage(role, content, stepsEl = null, messageId = null, tokenStats = null) {
    const wrap = document.createElement('div');
    wrap.className = `msg ${role}`;
    if (messageId) wrap.dataset.messageId = messageId;

    const roleEl = document.createElement('div');
    roleEl.className   = 'msg-role';
    roleEl.textContent = role === 'user' ? 'You' : 'Agentica';

    const bubble = document.createElement('div');
    bubble.className = 'msg-bubble';
    if (role === 'assistant') {
      bubble.innerHTML = renderMarkdown(content);
    } else {
      bubble.textContent = content;
    }

    // Actions bar with copy/restart icons
    const actionsEl = document.createElement('div');
    actionsEl.className = 'msg-actions';

    // Copy icon (both user and agent)
    const copyBtn = document.createElement('button');
    copyBtn.className = 'msg-action-btn';
    copyBtn.title = 'Copy';
    copyBtn.innerHTML = '<img src="icons/copy.svg" alt="" width="16" height="16"/>';
    copyBtn.addEventListener('click', () => copyMessage(role, bubble));
    actionsEl.appendChild(copyBtn);

    // Restart icon (only for user turns)
    if (role === 'user' && messageId) {
      const restartBtn = document.createElement('button');
      restartBtn.className = 'msg-action-btn';
      restartBtn.title = 'Restart from here';
      restartBtn.innerHTML = '<img src="icons/restart.svg" alt="" width="16" height="16"/>';
      restartBtn.addEventListener('click', () => confirmRestart(messageId));
      actionsEl.appendChild(restartBtn);
    }

    let tokenStatsEl = null;
    if (role === 'assistant' && tokenStats) {
      const [chartBtn, sEl] = makeTokenStatsUI(tokenStats);
      actionsEl.appendChild(chartBtn);
      tokenStatsEl = sEl;
    }

    wrap.appendChild(roleEl);
    if (stepsEl) wrap.appendChild(stepsEl);
    wrap.appendChild(bubble);
    wrap.appendChild(actionsEl);
    if (tokenStatsEl) wrap.appendChild(tokenStatsEl);
    messagesEl.appendChild(wrap);
    messagesEl.scrollTop = messagesEl.scrollHeight;
    return bubble;
  }

  // ── History load ──────────────────────────────────────────────────────────

  async function loadHistory() {
    const [messages, turns, usageList] = await Promise.all([
      Api.get(`/sessions/${_sessionId}/messages`),
      Api.get(`/sessions/${_sessionId}/agent-turns`),
      Api.get(`/sessions/${_sessionId}/token-usage`).catch(() => [])
    ]);

    // Build lookup: assistantMsgId → AgentTurn
    const turnByMsgId = {};
    for (const t of turns) {
      if (t.assistantMsgId) turnByMsgId[t.assistantMsgId] = t;
    }

    messagesEl.innerHTML = '';
    for (const m of messages) {
      const turn       = m.role === 'assistant' ? (turnByMsgId[m.id] ?? null) : null;
      const stepsEl    = turn ? renderTurnSteps(turn) : null;
      const tokenStats = turn ? sumTokenStats(usageList, turn.traceId) : null;
      appendMessage(m.role, m.content, stepsEl, m.id, tokenStats);
    }
  }

  // ── Live run ──────────────────────────────────────────────────────────────

  async function send() {
    if (!_sessionId) return;
    const content = inputEl.value.trim();
    if (!content) return;

    inputEl.value    = '';
    inputEl.disabled = true;
    setRunning();

    // Append user message and capture its ID for restart functionality
    const userBubble = appendMessage('user', content, null, null);
    let userMsgId = null;

    // Create the assistant message wrap now; steps block and bubble live inside it
    const wrap = document.createElement('div');
    wrap.className = 'msg assistant';
    const roleEl = document.createElement('div');
    roleEl.className   = 'msg-role';
    roleEl.textContent = 'Agentica';
    wrap.appendChild(roleEl);
    messagesEl.appendChild(wrap);
    messagesEl.scrollTop = messagesEl.scrollHeight;

    const { stepsEl, addIteration } = createStepsBlock();
    wrap.appendChild(stepsEl);

    const asstBubble = document.createElement('div');
    asstBubble.className = 'msg-bubble streaming';
    wrap.appendChild(asstBubble);

    let result;
    try {
      result = await Api.post(`/sessions/${_sessionId}/messages`, { content });
    } catch (err) {
      asstBubble.textContent = `[Error sending message: ${err.message}]`;
      asstBubble.classList.remove('streaming');
      setIdle();
      return;
    }

    userMsgId = result.userMessageId;
    _activeRunId = result.runId;

    // Update user message element with the ID
    if (userMsgId) {
      const userMsgEl = userBubble.parentElement;
      userMsgEl.dataset.messageId = userMsgId;
      // Add restart button now that we have the ID
      const actionsEl = userMsgEl.querySelector('.msg-actions');
      if (actionsEl && !actionsEl.querySelector('.restart-btn')) {
        const restartBtn = document.createElement('button');
        restartBtn.className = 'msg-action-btn restart-btn';
        restartBtn.title = 'Restart from here';
        restartBtn.innerHTML = '<img src="icons/restart.svg" alt="" width="16" height="16"/>';
        restartBtn.addEventListener('click', () => confirmRestart(userMsgId));
        actionsEl.appendChild(restartBtn);
      }
    }

    // Per-iteration state
    let currentThinkingEl = null;
    let currentAddToolChip = null;
    let currentToolResultEl = null;
    let rawThinking = '';

    _activeStream = Api.stream(`/sessions/${_sessionId}/stream/${result.runId}`, {
      onIteration: ({ iteration }) => {
        rawThinking = '';
        const iter = addIteration(iteration);
        currentThinkingEl  = iter.thinkingEl;
        currentAddToolChip = iter.addToolChip;
        currentToolResultEl = null;
        messagesEl.scrollTop = messagesEl.scrollHeight;
      },
      onToken: tok => {
        // Tokens stream into the thinking div for the current iteration.
        // The final answer tokens (last iteration, no tool calls) go into asstBubble.
        if (currentThinkingEl) {
          rawThinking += tok;
          currentThinkingEl.innerHTML = renderMarkdown(rawThinking);
        } else {
          // No iteration boundary fired yet (single-shot response) — goes straight to bubble
          asstBubble.innerHTML = renderMarkdown((asstBubble.dataset.raw || '') + tok);
          asstBubble.dataset.raw = (asstBubble.dataset.raw || '') + tok;
        }
        messagesEl.scrollTop = messagesEl.scrollHeight;
      },
      onToolStart: ({ tool }) => {
        if (currentAddToolChip) {
          currentToolResultEl = currentAddToolChip(tool);
          const chip = currentToolResultEl.parentElement;
          chip.querySelector('.agent-tool-cmd').addEventListener('click', () =>
            chip.classList.toggle('expanded')
          );
        }
        messagesEl.scrollTop = messagesEl.scrollHeight;
      },
      onToolProgress: ({ message, current, total }) => {
        if (currentToolResultEl) {
          const chip  = currentToolResultEl.parentElement;
          const track = chip.querySelector('.agent-tool-progress');
          const fill  = chip.querySelector('.agent-tool-progress-fill');
          const pctEl = chip.querySelector('.agent-tool-progress-pct');
          const pct   = total > 0 ? Math.min(100, Math.round((current / total) * 100)) : 0;
          track.classList.add('active');
          fill.style.width = pct + '%';
          pctEl.textContent = `${message} · ${pct}%`;
        }
        messagesEl.scrollTop = messagesEl.scrollHeight;
      },
      onToolResult: ({ tool, output }) => {
        if (currentToolResultEl) {
          const chip = currentToolResultEl.parentElement;
          chip.querySelector('.agent-tool-progress')?.classList.remove('active');
          chip.querySelector('.agent-tool-progress-pct').textContent = '';
          const command = chip.querySelector('.agent-tool-cmd-text')?.textContent || tool;
          renderToolResult(currentToolResultEl, command, output);
          currentToolResultEl.classList.add(output.includes('\nerror:') ? 'error' : 'ok');
          currentToolResultEl = null;
        }
        // After a tool result the next tokens belong to the next LLM call —
        // reset thinking so the next onIteration starts fresh.
        rawThinking = '';
        currentThinkingEl = null;
        messagesEl.scrollTop = messagesEl.scrollHeight;
      },
      onFinal: ({ assistantMessageId, sessionTitle }) => {
        // Move the accumulated thinking text out of the last iteration's thinking div
        // (that was the final answer, not a tool-calling step) and into the main bubble.
        if (currentThinkingEl && rawThinking) {
          asstBubble.innerHTML = renderMarkdown(rawThinking);
          currentThinkingEl.innerHTML = '';
          currentThinkingEl.closest('.agent-iter')?.remove();
        }
        asstBubble.classList.remove('streaming');
        delete asstBubble.dataset.raw;
        // Collapse the steps block if there are no iterations (simple answer)
        if (!stepsEl.querySelector('.agent-iter')) stepsEl.remove();
        if (sessionTitle) {
          const active = Sessions.getActive();
          if (active && active.id === _sessionId) {
            const updated = { ...active, title: sessionTitle };
            Sessions.setSession(updated, false);
            updateHeader(updated);
          }
        }
        // Add copy button (live run wrap is built manually and has no actions bar yet)
        const actionsEl = document.createElement('div');
        actionsEl.className = 'msg-actions';
        const copyBtn = document.createElement('button');
        copyBtn.className = 'msg-action-btn';
        copyBtn.title = 'Copy';
        copyBtn.innerHTML = '<img src="icons/copy.svg" alt="" width="16" height="16"/>';
        copyBtn.addEventListener('click', () => copyMessage('assistant', asstBubble));
        actionsEl.appendChild(copyBtn);
        wrap.appendChild(actionsEl);
        setIdle();
        // Async: fetch token usage and append chart button once available
        Api.get(`/sessions/${_sessionId}/token-usage`).then(usageList => {
          const stats = sumTokenStats(usageList, result.traceId);
          if (stats.inputTokens > 0 || stats.outputTokens > 0) {
            const [chartBtn, statsEl] = makeTokenStatsUI(stats);
            actionsEl.appendChild(chartBtn);
            wrap.appendChild(statsEl);
          }
        }).catch(() => {});
      },
      onCancelled: () => {
        asstBubble.classList.remove('streaming');
        asstBubble.innerHTML += '<em> [cancelled]</em>';
        setIdle();
      },
      onError: msg => {
        asstBubble.innerHTML += `<em>\n[Error: ${msg}]</em>`;
        asstBubble.classList.remove('streaming');
        setIdle();
      },
      onDone: () => setIdle(),
      onPermissionRequired: data => Permissions.show(data, result.runId),
      onSetupRequired: data => Setup.show(data, result.runId),
      onSetupProgress: data => Setup.onProgress(data),
      onSetupComplete: data => Setup.onComplete(data)
    });
  }

  // ── Run control ───────────────────────────────────────────────────────────

  function setRunning() {
    btnSend.textContent = '■ Stop';
    btnSend.classList.add('stopping');
    btnSend.disabled = false;
  }

  function cancel() {
    if (_activeRunId) {
      Api.del(`/runs/${_activeRunId}`).catch(() => {});
      _activeRunId = null;
    }
    _activeStream?.close();
    _activeStream = null;
  }

  function setIdle() {
    inputEl.disabled    = !_sessionId;
    btnSend.textContent = 'Send';
    btnSend.classList.remove('stopping');
    btnSend.disabled    = !_sessionId;
    _activeStream       = null;
    _activeRunId        = null;
  }

  // ── Copy functionality ────────────────────────────────────────────────────────

  function copyMessage(role, bubble) {
    let text;
    if (role === 'user') {
      // Simple text copy for user messages
      text = bubble.textContent;
    } else {
      // Rich HTML copy for agent messages
      text = bubble.innerHTML;
    }

    if (navigator.clipboard && navigator.clipboard.writeText) {
      if (role === 'assistant') {
        const htmlBlob  = new Blob([text], { type: 'text/html' });
        const plainBlob = new Blob([bubble.innerText], { type: 'text/plain' });
        const item = new ClipboardItem({ 'text/html': htmlBlob, 'text/plain': plainBlob });
        navigator.clipboard.write([item]).catch(err => {
          console.error('Failed to copy HTML:', err);
          navigator.clipboard.writeText(bubble.innerText);
        });
      } else {
        navigator.clipboard.writeText(text).catch(err => {
          console.error('Failed to copy text:', err);
        });
      }
    } else {
      // Fallback for older browsers
      const textarea = document.createElement('textarea');
      textarea.value = bubble.textContent;
      document.body.appendChild(textarea);
      textarea.select();
      document.execCommand('copy');
      document.body.removeChild(textarea);
    }
  }

  // ── Restart functionality ────────────────────────────────────────────────────

  function confirmRestart(userMessageId) {
    if (!_sessionId) return;
    // Find the user message text from the DOM before confirming
    const msgEl  = messagesEl.querySelector(`[data-message-id="${userMessageId}"]`);
    const bubble = msgEl ? msgEl.querySelector('.msg-bubble') : null;
    const text   = bubble ? bubble.textContent.trim() : null;
    if (!text) return;
    if (!window.confirm('This will delete all messages after this point and re-send your message. Are you sure?')) {
      return;
    }
    restartFrom(userMessageId, text);
  }

  async function restartFrom(userMessageId, messageText) {
    try {
      // Cancel any in-flight run first so its SSE stream doesn't corrupt the UI
      cancel();
      await Api.post(`/sessions/${_sessionId}/restart`, { fromMessageId: userMessageId });
      // Reload history (now fully truncated — inclusive delete)
      await loadHistory();
      // Re-submit the user message so the agent runs again from that point
      inputEl.value = messageText;
      send();
    } catch (err) {
      console.error('Failed to restart:', err);
      alert('Failed to restart conversation: ' + err.message);
    }
  }

  btnSend.addEventListener('click', () => {
    if (_activeRunId) cancel();
    else send();
  });

  inputEl.addEventListener('keydown', e => {
    if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); send(); }
  });

  titleEl.addEventListener('click', () => {
    if (_sessionId) Sessions.openRenameModal();
  });

  return { setSession };
})();
