/**
 * setup.js — First-use audio dependency setup approval and progress modal.
 */

const Setup = (() => {
  const modal = document.getElementById('setup-modal');
  const titleEl = document.getElementById('setup-title');
  const messageEl = document.getElementById('setup-message');
  const detectedEl = document.getElementById('setup-detected');
  const itemsEl = document.getElementById('setup-items');
  const manualEl = document.getElementById('setup-manual');
  const progressEl = document.getElementById('setup-progress');
  const actionsEl = document.getElementById('setup-actions');
  const closeRowEl = document.getElementById('setup-close-row');
  const btnCancel = document.getElementById('btn-setup-cancel');
  const btnManual = document.getElementById('btn-setup-manual');
  const btnDownload = document.getElementById('btn-setup-download');
  const btnClose = document.getElementById('btn-setup-close');

  let currentPlan = null;
  let currentRunId = null;
  let currentRequestId = null;
  let currentMode = 'run';
  let currentJobId = null;
  let pollTimer = null;
  let progressActive = false;
  const itemRows = new Map();

  function formatBytes(bytes) {
    if (!Number.isFinite(bytes) || bytes <= 0) return '0 MB';
    const mb = bytes / (1024 * 1024);
    if (mb >= 1024) return `${(mb / 1024).toFixed(2)} GB`;
    return `${mb.toFixed(1)} MB`;
  }

  function sourceHost(url) {
    try {
      return new URL(url).host;
    } catch (_) {
      return url || '';
    }
  }

  function renderDetected(plan) {
    detectedEl.replaceChildren();
    const available = (plan.detected || []).filter(c => c.available);
    if (available.length === 0) return;
    const section = document.createElement('div');
    section.className = 'setup-section';
    const heading = document.createElement('div');
    heading.className = 'setup-section-title';
    heading.textContent = 'Already detected';
    section.appendChild(heading);
    available.forEach(component => {
      const row = document.createElement('div');
      row.className = 'setup-row';
      const head = document.createElement('div');
      head.className = 'setup-row-head';
      const name = document.createElement('span');
      name.textContent = `✓ ${component.label}`;
      const version = document.createElement('span');
      version.className = 'setup-row-meta';
      version.textContent = component.version || '';
      head.append(name, version);
      const path = document.createElement('div');
      path.className = 'setup-row-meta';
      path.textContent = component.path || '';
      row.append(head, path);
      section.appendChild(row);
    });
    detectedEl.appendChild(section);
  }

  function renderItems(plan) {
    itemsEl.replaceChildren();
    itemRows.clear();
    if (!plan.items || plan.items.length === 0) return;
    const section = document.createElement('div');
    section.className = 'setup-section';
    const heading = document.createElement('div');
    heading.className = 'setup-section-title';
    heading.textContent = `Downloads (${formatBytes(plan.totalBytes || 0)} total)`;
    section.appendChild(heading);
    plan.items.forEach(item => {
      const row = document.createElement('div');
      row.className = 'setup-row';
      row.dataset.itemId = item.id;
      const head = document.createElement('div');
      head.className = 'setup-row-head';
      const name = document.createElement('span');
      name.textContent = item.label;
      const size = document.createElement('span');
      size.className = 'setup-row-meta';
      size.textContent = formatBytes(item.sizeBytes);
      head.append(name, size);
      const meta = document.createElement('div');
      meta.className = 'setup-row-meta';
      meta.textContent = `${sourceHost(item.url)} · ${item.version || ''}`;
      const status = document.createElement('div');
      status.className = 'setup-row-meta setup-item-status';
      status.textContent = 'Waiting';
      const track = document.createElement('div');
      track.className = 'setup-progress-track';
      const fill = document.createElement('div');
      fill.className = 'setup-progress-fill';
      track.appendChild(fill);
      row.append(head, meta, status, track);
      section.appendChild(row);
      itemRows.set(item.id, { row, status, fill });
    });
    itemsEl.appendChild(section);
  }

  function renderManual(plan) {
    manualEl.replaceChildren();
    if (!plan.manualSteps || plan.manualSteps.length === 0) return;
    const section = document.createElement('div');
    section.className = 'setup-section';
    const heading = document.createElement('div');
    heading.className = 'setup-section-title';
    heading.textContent = 'Manual setup required';
    section.appendChild(heading);
    plan.manualSteps.forEach(step => {
      const row = document.createElement('div');
      row.className = 'setup-manual-row';
      const title = document.createElement('div');
      title.className = 'audio-component-title';
      title.textContent = step.title;
      row.appendChild(title);
      if (step.detail) {
        const detail = document.createElement('div');
        detail.className = 'setup-row-meta';
        detail.textContent = step.detail;
        row.appendChild(detail);
      }
      if (step.command) {
        const command = document.createElement('code');
        command.className = 'setup-command';
        command.textContent = step.command;
        row.appendChild(command);
      }
      section.appendChild(row);
    });
    manualEl.appendChild(section);
  }

  function updateItemProgress(progress) {
    const entry = itemRows.get(progress.itemId);
    if (!entry) return;
    const pct = progress.totalBytes > 0
      ? Math.max(0, Math.min(100, Math.round((progress.downloadedBytes / progress.totalBytes) * 100)))
      : 0;
    if (progress.status === 'done') {
      entry.fill.style.width = '100%';
      entry.status.textContent = 'Installed';
    } else if (progress.status === 'failed') {
      entry.status.textContent = progress.message || 'Failed';
    } else if (progress.status === 'verifying') {
      entry.status.textContent = 'Verifying checksum...';
    } else if (progress.status === 'extracting') {
      entry.status.textContent = 'Extracting...';
    } else {
      entry.fill.style.width = `${pct}%`;
      entry.status.textContent = `Downloading ${pct}% (${formatBytes(progress.downloadedBytes)} / ${formatBytes(progress.totalBytes)})`;
    }
  }

  function setProgressMode() {
    progressActive = true;
    btnManual.classList.add('setup-hidden');
    btnDownload.classList.add('setup-hidden');
    closeRowEl.classList.add('setup-hidden');
    messageEl.textContent = 'Downloading and verifying components...';
  }

  function restoreActions() {
    progressActive = false;
    actionsEl.classList.remove('setup-hidden');
    btnDownload.classList.remove('setup-hidden');
    btnManual.classList.toggle('setup-hidden', currentMode === 'settings');
  }

  function showError(message) {
    const error = document.createElement('div');
    error.className = 'setup-error';
    error.textContent = message;
    progressEl.appendChild(error);
  }

  function openModal(plan, mode, runId, requestId) {
    currentPlan = plan;
    currentMode = mode;
    currentRunId = runId || null;
    currentRequestId = requestId || null;
    currentJobId = null;
    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
    titleEl.textContent = 'Audio transcription setup';
    messageEl.textContent = mode === 'settings'
      ? 'Agentica needs the following components for audio transcription.'
      : 'Agentica needs to download the following components to transcribe this audio.';
    progressEl.replaceChildren();
    renderDetected(plan);
    renderItems(plan);
    renderManual(plan);
    const gpu = plan.gpu;
    if (gpu) {
      const gpuRow = document.createElement('div');
      gpuRow.className = 'setup-row-meta';
      gpuRow.style.marginTop = '8px';
      const cuda = gpu.cudaVersion ? `, CUDA ${gpu.cudaVersion}` : '';
      gpuRow.textContent = `GPU: ${gpu.name} (driver ${gpu.driverVersion}, compute ${gpu.computeCapability}${cuda}) — variant: ${plan.variant}`;
      detectedEl.appendChild(gpuRow);
    }
    const hasItems = (plan.items || []).length > 0;
    btnDownload.disabled = !hasItems;
    btnDownload.textContent = mode === 'settings' ? 'Download components' : 'Download and continue';
    restoreActions();
    closeRowEl.classList.add('setup-hidden');
    modal.classList.add('open');
  }

  function closeModal() {
    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
    modal.classList.remove('open');
    currentPlan = null;
    currentRunId = null;
    currentRequestId = null;
    currentJobId = null;
    currentMode = 'none';
    progressActive = false;
    itemRows.clear();
  }

  async function sendRunDecision(decision) {
    if (!currentRunId || !currentRequestId) return;
    await Api.post(`/setup/${currentRunId}`, {
      requestId: currentRequestId,
      decision
    });
  }

  async function downloadRun() {
    setProgressMode();
    try {
      await sendRunDecision('download');
    } catch (err) {
      showError(`Failed to start setup: ${err.message}`);
      restoreActions();
    }
  }

  function settingsComponents() {
    if (!currentPlan) return [];
    return (currentPlan.detected || []).filter(c => !c.available).map(c => c.id);
  }

  async function downloadSettings() {
    setProgressMode();
    try {
      const components = settingsComponents();
      const result = await Api.post('/audio/setup/download', { components });
      currentJobId = result.jobId;
      pollTimer = setInterval(pollSettingsJob, 500);
      await pollSettingsJob();
    } catch (err) {
      showError(`Failed to start setup: ${err.message}`);
      restoreActions();
    }
  }

  async function pollSettingsJob() {
    if (!currentJobId) return;
    try {
      const job = await Api.get(`/audio/setup/jobs/${currentJobId}`);
      (job.progress || []).forEach(updateItemProgress);
      if (job.state === 'done') {
        if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
        progressActive = false;
        if (currentPlan && currentPlan.manualSteps && currentPlan.manualSteps.length > 0) {
          messageEl.textContent = 'Automatic downloads complete. Complete the manual steps, then retry transcription.';
          actionsEl.classList.add('setup-hidden');
          closeRowEl.classList.remove('setup-hidden');
        } else {
          closeModal();
          if (typeof AudioSettings !== 'undefined') AudioSettings.refresh();
        }
      } else if (job.state === 'failed' || job.state === 'cancelled') {
        if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
        showError(job.error || `Setup ${job.state}`);
        restoreActions();
      }
    } catch (err) {
      if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
      showError(`Failed to check setup progress: ${err.message}`);
      restoreActions();
    }
  }

  async function manualSetup() {
    if (currentMode === 'run') {
      try { await sendRunDecision('manual'); } catch (_) {}
      closeModal();
      if (typeof Settings !== 'undefined' && Settings.openAudioTab) Settings.openAudioTab();
    } else {
      closeModal();
    }
  }

  async function cancelSetup() {
    if (currentMode === 'run') {
      if (progressActive && currentRunId) {
        try { await Api.del(`/runs/${currentRunId}`); } catch (_) {}
      } else {
        try { await sendRunDecision('cancel'); } catch (_) {}
      }
    } else if (currentJobId) {
      try { await Api.post(`/audio/setup/jobs/${currentJobId}/cancel`, {}); } catch (_) {}
    }
    closeModal();
  }

  function show(data, runId) {
    openModal(data.plan, 'run', runId, data.requestId);
  }

  function showPlan(plan) {
    openModal(plan, 'settings', null, null);
  }

  function onProgress(progress) {
    if (currentMode === 'run') updateItemProgress(progress);
  }

  function onComplete(data) {
    if (currentMode !== 'run') return;
    progressActive = false;
    if (data.success) {
      messageEl.textContent = data.message || 'Setup complete. Continuing transcription...';
      setTimeout(() => {
        closeModal();
        if (typeof AudioSettings !== 'undefined') AudioSettings.refresh();
      }, 600);
    } else {
      messageEl.textContent = data.message || 'Audio setup failed.';
      actionsEl.classList.add('setup-hidden');
      closeRowEl.classList.remove('setup-hidden');
    }
  }

  btnDownload?.addEventListener('click', () => {
    if (currentMode === 'run') downloadRun();
    else downloadSettings();
  });
  btnManual?.addEventListener('click', manualSetup);
  btnCancel?.addEventListener('click', cancelSetup);
  btnClose?.addEventListener('click', () => {
    closeModal();
    if (typeof AudioSettings !== 'undefined') AudioSettings.refresh();
  });

  return { show, showPlan, onProgress, onComplete };
})();
