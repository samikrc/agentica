/**
 * audio-settings.js — Settings → Audio status and setup actions.
 */

const AudioSettings = (() => {
  const summaryEl = document.getElementById('audio-status-summary');
  const componentEl = document.getElementById('audio-component-status');
  const btnAuto = document.getElementById('audio-auto-setup');
  const btnRecheck = document.getElementById('audio-recheck');
  const btnTest = document.getElementById('audio-test-setup');

  function renderComponent(component) {
    const row = document.createElement('div');
    row.className = `audio-component-row ${component.available ? 'available' : 'missing'}`;
    const title = document.createElement('div');
    title.className = 'audio-component-title';
    title.textContent = `${component.available ? '✓' : '✗'} ${component.label}`;
    row.appendChild(title);
    const meta = document.createElement('div');
    meta.className = 'audio-component-meta';
    if (component.available) {
      meta.textContent = `${component.path || ''}${component.version ? ` — ${component.version}` : ''}`;
    } else {
      meta.textContent = component.detail || component.manualHint || 'Not found';
    }
    row.appendChild(meta);
    return row;
  }

  function render(status) {
    if (!status) return;
    summaryEl.textContent = status.ready ? 'Audio transcription is ready.' : 'Audio transcription needs setup.';
    summaryEl.className = `audio-status-summary ${status.ready ? 'ready' : 'needs-setup'}`;
    componentEl.replaceChildren();
    (status.components || []).forEach(component => componentEl.appendChild(renderComponent(component)));
    if (status.gpu) {
      const gpu = document.createElement('div');
      gpu.className = 'audio-component-meta';
      const cuda = status.gpu.cudaVersion ? `, CUDA ${status.gpu.cudaVersion}` : '';
      gpu.textContent = `GPU: ${status.gpu.name} (driver ${status.gpu.driverVersion}, compute ${status.gpu.computeCapability}${cuda}) — variant: ${status.variant}`;
      componentEl.appendChild(gpu);
    }
  }

  async function refresh() {
    try {
      const result = await Api.get('/audio/status');
      render(result.status);
      return result.status;
    } catch (err) {
      summaryEl.textContent = `Could not check audio setup: ${err.message}`;
      summaryEl.className = 'audio-status-summary needs-setup';
      return null;
    }
  }

  async function autoSetup() {
    try {
      const plan = await Api.post('/audio/setup/plan', {
        components: ['whisper-cli', 'ffmpeg', 'model', 'yt-dlp']
      });
      const hasItems = (plan.items || []).length > 0;
      const hasManual = (plan.manualSteps || []).length > 0;
      if (!hasItems && !hasManual) {
        alert('Audio transcription setup is already ready.');
        await refresh();
        return;
      }
      Setup.showPlan(plan);
    } catch (err) {
      alert(`Failed to prepare audio setup: ${err.message}`);
    }
  }

  async function testSetup() {
    const status = await refresh();
    if (!status) return;
    if (status.ready) alert('Audio transcription setup is ready.');
    else {
      const missing = (status.components || []).filter(c => !c.available).map(c => c.label);
      alert(`Audio transcription setup is incomplete. Missing: ${missing.join(', ')}`);
    }
  }

  btnAuto?.addEventListener('click', autoSetup);
  btnRecheck?.addEventListener('click', refresh);
  btnTest?.addEventListener('click', testSetup);

  return { refresh, render };
})();
