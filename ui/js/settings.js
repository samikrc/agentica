const Settings = (() => {
  let _settings = {
    theme: 'light',
    showStatusLine: false,
    serverURL: 'http://172.23.64.1:1234',
    apiKey: '',
    apiKeySet: false,
    apiKeySource: 'none',
    modelName: 'mistralai/ministral-3-14b-reasoning',
    apiMode: 'chatcompletions',
    vlmServerURL: '',
    vlmAPIKey: '',
    vlmAPIKeySet: false,
    vlmAPIKeySource: 'none',
    vlmModel: '',
    debugMode: false,
    vlmParallelism: 4,
    allowedRoots: '',
    webSearchProvider: 'auto',
    braveAPIKey: '',
    braveAPIKeySet: false,
    braveAPIKeySource: 'none',
    tavilyAPIKey: '',
    tavilyAPIKeySet: false,
    tavilyAPIKeySource: 'none',
    youAPIKey: '',
    youAPIKeySet: false,
    youAPIKeySource: 'none',
    serpAPIKey: '',
    serpAPIKeySet: false,
    serpAPIKeySource: 'none',
    keychainAvailable: true,
    keychainWarning: null,
    webFetchPDFTextFallback: true,
    webTrustedDomains: [],
    webTrustPopularDomains: true,
    audioProvider: 'local',
    audioWhisperExecutable: '',
    audioWhisperVariant: 'auto',
    audioFFmpegExecutable: '',
    audioModel: 'large-v3-turbo',
    audioModelPath: '',
    audioUseGPU: true,
    audioYtDlpExecutable: ''
  };

  const btnSettings = document.getElementById('btn-settings');
  const dropdown    = document.getElementById('settings-dropdown');
  const menuSettings = document.getElementById('menu-settings');
  const menuDebugLog = document.getElementById('menu-debug-log');
  const modal       = document.getElementById('settings-modal');
  const form        = document.getElementById('settings-form');
  const btnCancel   = document.getElementById('settings-cancel');

  // General tab
  const themeSelect = document.getElementById('settings-theme');
  const showStatusLineCheckbox = document.getElementById('settings-show-status-line');
  const allowedRootsInput = document.getElementById('settings-allowed-roots');

  // LLM tab
  const serverURLInput = document.getElementById('settings-server-url');
  const apiKeyInput    = document.getElementById('settings-api-key');
  const modelNameInput = document.getElementById('settings-model-name');
  const apiModeSelect  = document.getElementById('settings-api-mode');

  // VLM tab
  const vlmServerURLInput    = document.getElementById('settings-vlm-server-url');
  const vlmAPIKeyInput       = document.getElementById('settings-vlm-api-key');
  const vlmModelInput        = document.getElementById('settings-vlm-model');
  const vlmParallelCheckbox  = document.getElementById('settings-vlm-parallel');
  const vlmParallelismInput  = document.getElementById('settings-vlm-parallelism');

  // Web Search tab
  const webSearchProviderSelect = document.getElementById('settings-web-search-provider');
  const braveAPIKeyInput        = document.getElementById('settings-brave-api-key');
  const tavilyAPIKeyInput       = document.getElementById('settings-tavily-api-key');
  const youAPIKeyInput          = document.getElementById('settings-you-api-key');
  const serpAPIKeyInput         = document.getElementById('settings-serpapi-api-key');
  const keychainWarning         = document.getElementById('settings-keychain-warning');
  const webFetchPDFTextFallbackCheckbox = document.getElementById('settings-web-fetch-pdf-text-fallback');
  const webTrustPopularCheckbox = document.getElementById('settings-web-trust-popular');
  const webTrustedDomainsInput  = document.getElementById('settings-web-trusted-domains');
  const btnTestWebSearch        = document.getElementById('settings-test-web-search');
  const webSearchTestResult     = document.getElementById('settings-web-search-test-result');

  // Debug tab
  const debugModeCheckbox = document.getElementById('settings-debug-mode');

  // Audio tab
  const audioWhisperPathInput = document.getElementById('settings-audio-whisper-path');
  const audioWhisperVariantSelect = document.getElementById('settings-audio-whisper-variant');
  const audioFFmpegPathInput = document.getElementById('settings-audio-ffmpeg-path');
  const audioModelSelect = document.getElementById('settings-audio-model');
  const audioModelPathInput = document.getElementById('settings-audio-model-path');
  const audioYtDlpPathInput = document.getElementById('settings-audio-ytdlp-path');
  const audioUseGPUCheckbox = document.getElementById('settings-audio-use-gpu');

  // Tab switching
  const tabs  = document.querySelectorAll('.settings-tab');
  const panes = document.querySelectorAll('.settings-tab-pane');

  tabs.forEach(tab => {
    tab.addEventListener('click', () => {
      const target = tab.dataset.tab;
      tabs.forEach(t => t.classList.toggle('active', t.dataset.tab === target));
      panes.forEach(p => p.classList.toggle('active', p.dataset.tab === target));
    });
  });

  const keyControls = [
    { input: apiKeyInput, status: document.getElementById('settings-api-key-status'),
      clear: document.getElementById('settings-api-key-clear'), setKey: 'apiKeySet',
      sourceKey: 'apiKeySource', slug: 'llm', label: 'LLM API key',
      placeholder: 'Leave empty for local servers' },
    { input: vlmAPIKeyInput, status: document.getElementById('settings-vlm-api-key-status'),
      clear: document.getElementById('settings-vlm-api-key-clear'), setKey: 'vlmAPIKeySet',
      sourceKey: 'vlmAPIKeySource', slug: 'vlm', label: 'VLM API key',
      placeholder: 'Leave empty for local servers' },
    { input: braveAPIKeyInput, status: document.getElementById('settings-brave-api-key-status'),
      clear: document.getElementById('settings-brave-api-key-clear'), setKey: 'braveAPIKeySet',
      sourceKey: 'braveAPIKeySource', slug: 'brave', label: 'Brave API key',
      placeholder: 'Leave empty to use BRAVE_API_KEY' },
    { input: tavilyAPIKeyInput, status: document.getElementById('settings-tavily-api-key-status'),
      clear: document.getElementById('settings-tavily-api-key-clear'), setKey: 'tavilyAPIKeySet',
      sourceKey: 'tavilyAPIKeySource', slug: 'tavily', label: 'Tavily API key',
      placeholder: 'Leave empty to use TAVILY_API_KEY' },
    { input: youAPIKeyInput, status: document.getElementById('settings-you-api-key-status'),
      clear: document.getElementById('settings-you-api-key-clear'), setKey: 'youAPIKeySet',
      sourceKey: 'youAPIKeySource', slug: 'you', label: 'You.com API key',
      placeholder: 'Leave empty to use YDC_API_KEY or YOU_API_KEY' },
    { input: serpAPIKeyInput, status: document.getElementById('settings-serpapi-api-key-status'),
      clear: document.getElementById('settings-serpapi-api-key-clear'), setKey: 'serpAPIKeySet',
      sourceKey: 'serpAPIKeySource', slug: 'serpapi', label: 'SerpApi API key',
      placeholder: 'Leave empty to use SERPAPI_KEY or SERPAPI_API_KEY' }
  ];

  function keySourceText(set, source) {
    if (!set) return 'Not set';
    if (source === 'env') return 'Set via environment variable';
    if (source === 'keychain') return 'Stored in OS keychain';
    if (source === 'config') return 'Stored in settings.json (keychain unavailable)';
    return 'Stored';
  }

  function renderKeyControls() {
    keyControls.forEach(control => {
      if (!control.input) return;
      const set = !!_settings[control.setKey];
      const source = _settings[control.sourceKey] || 'none';
      control.input.value = '';
      control.input.placeholder = set
        ? (source === 'env' ? 'Using environment variable' : 'Stored — type a new key to replace')
        : control.placeholder;
      if (control.status) control.status.textContent = keySourceText(set, source);
      if (control.clear) control.clear.style.display = (set && source !== 'env') ? '' : 'none';
    });
    if (keychainWarning) {
      if (_settings.keychainWarning) {
        keychainWarning.style.display = 'block';
        keychainWarning.textContent = `OS keychain unavailable: ${_settings.keychainWarning}. New keys are stored in settings.json with owner-only permissions.`;
      } else {
        keychainWarning.style.display = 'none';
        keychainWarning.textContent = '';
      }
    }
  }

  function apply(settings) {
    const general = settings?.general || {};
    const llm = settings?.llm || {};
    const vlm = settings?.vlm || {};
    const web = settings?.web || {};
    const audio = settings?.audio || {};
    _settings = {
      theme: general.theme === 'dark' ? 'dark' : 'light',
      showStatusLine: !!general.showStatusLine,
      serverURL: llm.serverURL ?? _settings.serverURL,
      apiKey: '',
      apiKeySet: !!llm.apiKeySet,
      apiKeySource: llm.apiKeySource ?? 'none',
      modelName: llm.modelName ?? _settings.modelName,
      apiMode: llm.apiMode === 'responses' ? 'responses' : 'chatcompletions',
      vlmServerURL: vlm.serverURL ?? '',
      vlmAPIKey: '',
      vlmAPIKeySet: !!vlm.apiKeySet,
      vlmAPIKeySource: vlm.apiKeySource ?? 'none',
      vlmModel: vlm.model ?? '',
      debugMode: !!general.debugMode,
      vlmParallelism: Math.max(1, Math.min(32, parseInt(vlm.parallelism) || 4)),
      allowedRoots: general.allowedRoots ?? '',
      webSearchProvider: ['auto', 'brave', 'tavily', 'you', 'serpapi'].includes(web.searchProvider) ? web.searchProvider : 'auto',
      braveAPIKey: '',
      braveAPIKeySet: !!web.braveAPIKeySet,
      braveAPIKeySource: web.braveAPIKeySource ?? 'none',
      tavilyAPIKey: '',
      tavilyAPIKeySet: !!web.tavilyAPIKeySet,
      tavilyAPIKeySource: web.tavilyAPIKeySource ?? 'none',
      youAPIKey: '',
      youAPIKeySet: !!web.youAPIKeySet,
      youAPIKeySource: web.youAPIKeySource ?? 'none',
      serpAPIKey: '',
      serpAPIKeySet: !!web.serpAPIKeySet,
      serpAPIKeySource: web.serpAPIKeySource ?? 'none',
      keychainAvailable: settings?.keychainAvailable !== false,
      keychainWarning: settings?.keychainWarning ?? null,
      webFetchPDFTextFallback: web.fetchPDFTextFallback !== false,
      webTrustedDomains: Array.isArray(web.trustedDomains) ? web.trustedDomains : [],
      webTrustPopularDomains: web.trustPopularDomains !== false,
      audioProvider: audio.provider === 'server' ? 'server' : 'local',
      audioWhisperExecutable: audio.whisperExecutable ?? '',
      audioWhisperVariant: ['auto', 'cpu', 'cuda118', 'cuda124'].includes(audio.whisperVariant) ? audio.whisperVariant : 'auto',
      audioFFmpegExecutable: audio.ffmpegExecutable ?? '',
      audioModel: audio.model || 'large-v3-turbo',
      audioModelPath: audio.modelPath ?? '',
      audioUseGPU: audio.useGPU !== false,
      audioYtDlpExecutable: audio.ytDlpExecutable ?? ''
    };
    document.documentElement.dataset.theme = _settings.theme;

    // General
    if (themeSelect) themeSelect.value = _settings.theme;
    if (showStatusLineCheckbox) showStatusLineCheckbox.checked = _settings.showStatusLine;
    if (allowedRootsInput) allowedRootsInput.value = _settings.allowedRoots;

    // LLM
    if (serverURLInput) serverURLInput.value = _settings.serverURL;
    if (modelNameInput) modelNameInput.value = _settings.modelName;
    if (apiModeSelect) apiModeSelect.value = _settings.apiMode;

    // VLM
    if (vlmServerURLInput) vlmServerURLInput.value = _settings.vlmServerURL;
    if (vlmModelInput) vlmModelInput.value = _settings.vlmModel;
    if (vlmParallelCheckbox) vlmParallelCheckbox.checked = _settings.vlmParallelism > 1;
    if (vlmParallelismInput) vlmParallelismInput.value = _settings.vlmParallelism;

    // Web Search
    if (webSearchProviderSelect) webSearchProviderSelect.value = _settings.webSearchProvider;
    if (webFetchPDFTextFallbackCheckbox) webFetchPDFTextFallbackCheckbox.checked = _settings.webFetchPDFTextFallback;
    if (webTrustPopularCheckbox) webTrustPopularCheckbox.checked = _settings.webTrustPopularDomains;
    if (webTrustedDomainsInput) webTrustedDomainsInput.value = _settings.webTrustedDomains.join('\n');

    // Debug
    if (debugModeCheckbox) debugModeCheckbox.checked = _settings.debugMode;

    // Audio
    if (audioWhisperPathInput) audioWhisperPathInput.value = _settings.audioWhisperExecutable;
    if (audioWhisperVariantSelect) audioWhisperVariantSelect.value = _settings.audioWhisperVariant;
    if (audioFFmpegPathInput) audioFFmpegPathInput.value = _settings.audioFFmpegExecutable;
    if (audioModelSelect) {
      if (!Array.from(audioModelSelect.options).some(o => o.value === _settings.audioModel)) {
        const opt = document.createElement('option');
        opt.value = _settings.audioModel;
        opt.textContent = _settings.audioModel;
        audioModelSelect.appendChild(opt);
      }
      audioModelSelect.value = _settings.audioModel;
    }
    if (audioModelPathInput) audioModelPathInput.value = _settings.audioModelPath;
    if (audioYtDlpPathInput) audioYtDlpPathInput.value = _settings.audioYtDlpExecutable;
    if (audioUseGPUCheckbox) audioUseGPUCheckbox.checked = _settings.audioUseGPU;

    renderKeyControls();

    // Status line visibility
    const statusLine = document.getElementById('status-line');
    if (statusLine) {
      statusLine.style.display = _settings.showStatusLine ? 'block' : 'none';
    }
  }

  async function load() {
    try {
      const settings = await API.get('/settings');
      apply(settings);
      return _settings;
    } catch (err) {
      apply(_settings);
      console.error('Failed to load settings:', err);
      return _settings;
    }
  }

  async function save(settings) {
    const saved = await API.post('/settings', settings);
    apply(saved);
    return saved;
  }

  function openModal() {
    // General
    themeSelect.value = _settings.theme;
    showStatusLineCheckbox.checked = _settings.showStatusLine;
    if (allowedRootsInput) allowedRootsInput.value = _settings.allowedRoots;
    // LLM
    serverURLInput.value = _settings.serverURL;
    modelNameInput.value = _settings.modelName;
    apiModeSelect.value = _settings.apiMode;
    // VLM
    vlmServerURLInput.value = _settings.vlmServerURL;
    vlmModelInput.value = _settings.vlmModel;
    if (vlmParallelCheckbox) vlmParallelCheckbox.checked = _settings.vlmParallelism > 1;
    if (vlmParallelismInput) vlmParallelismInput.value = _settings.vlmParallelism;
    // Web Search
    if (webSearchProviderSelect) webSearchProviderSelect.value = _settings.webSearchProvider;
    if (webFetchPDFTextFallbackCheckbox) webFetchPDFTextFallbackCheckbox.checked = _settings.webFetchPDFTextFallback;
    if (webTrustPopularCheckbox) webTrustPopularCheckbox.checked = _settings.webTrustPopularDomains;
    if (webTrustedDomainsInput) webTrustedDomainsInput.value = _settings.webTrustedDomains.join('\n');
    if (webSearchTestResult) webSearchTestResult.textContent = '';
    // Debug
    if (debugModeCheckbox) debugModeCheckbox.checked = _settings.debugMode;
    // Audio
    if (audioWhisperPathInput) audioWhisperPathInput.value = _settings.audioWhisperExecutable;
    if (audioWhisperVariantSelect) audioWhisperVariantSelect.value = _settings.audioWhisperVariant;
    if (audioFFmpegPathInput) audioFFmpegPathInput.value = _settings.audioFFmpegExecutable;
    if (audioModelSelect) audioModelSelect.value = _settings.audioModel;
    if (audioModelPathInput) audioModelPathInput.value = _settings.audioModelPath;
    if (audioYtDlpPathInput) audioYtDlpPathInput.value = _settings.audioYtDlpExecutable;
    if (audioUseGPUCheckbox) audioUseGPUCheckbox.checked = _settings.audioUseGPU;
    renderKeyControls();
    if (typeof AudioSettings !== 'undefined') AudioSettings.refresh();

    // Reset to General tab
    tabs.forEach(t => t.classList.toggle('active', t.dataset.tab === 'general'));
    panes.forEach(p => p.classList.toggle('active', p.dataset.tab === 'general'));

    modal.classList.add('open');
    themeSelect.focus();
  }

  function closeModal() {
    modal.classList.remove('open');
  }

  function switchTab(name) {
    tabs.forEach(t => t.classList.toggle('active', t.dataset.tab === name));
    panes.forEach(p => p.classList.toggle('active', p.dataset.tab === name));
  }

  function validate() {
    // Clear previous error styling
    [serverURLInput, modelNameInput, vlmServerURLInput, vlmModelInput].forEach(input => {
      input.style.borderColor = '';
    });

    const errors = [];

    const serverURL = serverURLInput.value.trim();
    const modelName = modelNameInput.value.trim();
    if (!serverURL) {
      errors.push({ input: serverURLInput, tab: 'llm', msg: 'LLM Server URL is required.' });
    }
    if (!modelName) {
      errors.push({ input: modelNameInput, tab: 'llm', msg: 'LLM Model is required.' });
    }

    const vlmServerURL = vlmServerURLInput.value.trim();
    const vlmModel = vlmModelInput.value.trim();
    if (vlmServerURL && !vlmModel) {
      errors.push({ input: vlmModelInput, tab: 'vlm', msg: 'VLM Model is required when VLM Server URL is filled.' });
    } else if (!vlmServerURL && vlmModel) {
      errors.push({ input: vlmServerURLInput, tab: 'vlm', msg: 'VLM Server URL is required when VLM Model is filled.' });
    }

    return errors;
  }

  function collectSettings() {
    return {
      general: {
        theme: themeSelect.value,
        showStatusLine: showStatusLineCheckbox.checked,
        debugMode: debugModeCheckbox.checked,
        allowedRoots: allowedRootsInput ? allowedRootsInput.value.trim() : ''
      },
      llm: {
        serverURL: serverURLInput.value.trim(),
        apiKey: apiKeyInput.value.trim(),
        modelName: modelNameInput.value.trim(),
        apiMode: apiModeSelect.value
      },
      vlm: {
        serverURL: vlmServerURLInput.value.trim(),
        apiKey: vlmAPIKeyInput.value.trim(),
        model: vlmModelInput.value.trim(),
        parallelism: vlmParallelCheckbox.checked ? Math.max(1, Math.min(32, parseInt(vlmParallelismInput.value) || 4)) : 1
      },
      web: {
        searchProvider: webSearchProviderSelect ? webSearchProviderSelect.value : 'auto',
        braveAPIKey: braveAPIKeyInput ? braveAPIKeyInput.value.trim() : '',
        tavilyAPIKey: tavilyAPIKeyInput ? tavilyAPIKeyInput.value.trim() : '',
        youAPIKey: youAPIKeyInput ? youAPIKeyInput.value.trim() : '',
        serpAPIKey: serpAPIKeyInput ? serpAPIKeyInput.value.trim() : '',
        fetchPDFTextFallback: webFetchPDFTextFallbackCheckbox ? webFetchPDFTextFallbackCheckbox.checked : true,
        trustedDomains: webTrustedDomainsInput
          ? webTrustedDomainsInput.value.split(/[\n,]/).map(value => value.trim()).filter(Boolean)
          : [],
        trustPopularDomains: webTrustPopularCheckbox ? webTrustPopularCheckbox.checked : true
      },
      audio: {
        provider: _settings.audioProvider || 'local',
        whisperExecutable: audioWhisperPathInput ? audioWhisperPathInput.value.trim() : '',
        whisperVariant: audioWhisperVariantSelect ? audioWhisperVariantSelect.value : 'auto',
        ffmpegExecutable: audioFFmpegPathInput ? audioFFmpegPathInput.value.trim() : '',
        model: audioModelSelect ? audioModelSelect.value : 'large-v3-turbo',
        modelPath: audioModelPathInput ? audioModelPathInput.value.trim() : '',
        useGPU: audioUseGPUCheckbox ? audioUseGPUCheckbox.checked : true,
        ytDlpExecutable: audioYtDlpPathInput ? audioYtDlpPathInput.value.trim() : ''
      }
    };
  }

  function showValidationErrors(errors) {
    const first = errors[0];
    switchTab(first.tab);
    first.input.focus();
    errors.forEach(err => { err.input.style.borderColor = 'var(--accent)'; });
    alert(errors.map(err => err.msg).filter(Boolean).join('\n'));
  }

  form.addEventListener('submit', async e => {
    e.preventDefault();
    const errors = validate();
    if (errors.length > 0) {
      showValidationErrors(errors);
      return;
    }
    try {
      await save(collectSettings());
      closeModal();
    } catch (err) {
      alert(`Failed to save settings: ${err.message}`);
    }
  });

  btnTestWebSearch?.addEventListener('click', async () => {
    const errors = validate();
    if (errors.length > 0) {
      showValidationErrors(errors);
      return;
    }

    const draft = collectSettings();
    btnTestWebSearch.disabled = true;
    if (webSearchTestResult) webSearchTestResult.textContent = 'Testing web search…';
    try {
      const result = await API.post('/settings/test-web-search', draft);
      if (result.ok) {
        await save(draft);
        if (webSearchTestResult) {
          const labels = { brave: 'Brave', tavily: 'Tavily', you: 'You.com', serpapi: 'SerpApi', 'keyless-scraper': 'keyless search' };
          const engineLabel = labels[result.engine] || result.engine;
          const action = result.mode === 'keyed' ? `Validated ${engineLabel}` : `Connected through ${engineLabel}`;
          webSearchTestResult.textContent = `${action}: ${result.resultCount} results in ${result.latencyMs} ms. Settings saved.`;
        }
      } else if (webSearchTestResult) {
        webSearchTestResult.textContent = `Web search test failed: ${result.error || 'unknown error'}. Settings were not saved.`;
      }
    } catch (err) {
      if (webSearchTestResult) webSearchTestResult.textContent = `Web search test failed: ${err.message}. Settings were not saved.`;
    } finally {
      btnTestWebSearch.disabled = false;
    }
  });

  keyControls.forEach(control => {
    control.clear?.addEventListener('click', async () => {
      if (!confirm(`Clear ${control.label}?`)) return;
      try {
        await API.del(`/keys/${control.slug}`);
        await load();
      } catch (err) {
        alert(`Failed to clear ${control.label}: ${err.message}`);
      }
    });
  });

  // Dropdown menu handlers
  function openDropdown() {
    dropdown.classList.add('open');
    btnSettings.setAttribute('aria-expanded', 'true');
  }

  function closeDropdown() {
    dropdown.classList.remove('open');
    btnSettings.setAttribute('aria-expanded', 'false');
  }

  btnSettings.addEventListener('click', (e) => {
    e.stopPropagation();
    if (dropdown.classList.contains('open')) {
      closeDropdown();
    } else {
      openDropdown();
    }
  });

  document.addEventListener('click', (e) => {
    if (!dropdown.contains(e.target)) {
      closeDropdown();
    }
  });

  menuSettings?.addEventListener('click', () => {
    closeDropdown();
    openModal();
  });

  menuDebugLog?.addEventListener('click', () => {
    closeDropdown();
    const token = API.getToken();
    window.open(`/log-viewer.html#token=${encodeURIComponent(token)}`, '_blank');
  });

  btnCancel.addEventListener('click', closeModal);
  modal.addEventListener('click', e => { if (e.target === modal) closeModal(); });

  function openAudioTab() {
    if (!modal.classList.contains('open')) openModal();
    switchTab('audio');
    if (typeof AudioSettings !== 'undefined') AudioSettings.refresh();
  }

  return { load, apply, save, openAudioTab };
})();
