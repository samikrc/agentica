/**
 * permissions.js — Permission modal handler.
 * Listens for permission_required SSE events and shows modal with options.
 */

const Permissions = (() => {
  const modal = document.getElementById('permission-modal');
  const message = document.getElementById('permission-message');
  const toolSpan = document.getElementById('permission-tool');
  const pathSpan = document.getElementById('permission-path');
  const targetRow = document.getElementById('permission-target-row');
  const targetList = document.getElementById('permission-target-list');
  const urlDetails = document.getElementById('permission-url-details');
  const urlText = document.getElementById('permission-url');
  const actions = document.getElementById('permission-actions');
  const reviewActions = document.getElementById('permission-review-actions');
  const btnDeny = document.getElementById('btn-permission-deny');
  const btnOnce = document.getElementById('btn-permission-once');
  const btnSession = document.getElementById('btn-permission-session');
  const btnAlways = document.getElementById('btn-permission-always');
  const btnCancel = document.getElementById('btn-permission-cancel');
  const btnOK = document.getElementById('btn-permission-ok');

  let currentRunId = null;
  let currentRequestId = null;
  let currentTargets = [];
  let isResolving = false;

  const defaultLabels = {
    once: 'Allow once',
    session: 'Allow for session',
    always: 'Allow always'
  };

  /**
   * Normalize the target metadata emitted by the backend. The fallback keeps
   * the modal compatible with older permission_required events.
   * @param {Object} data - Permission data from SSE event
   * @returns {Array<Object>} UI-facing target descriptors
   */
  function normalizeTargets(data) {
    if (Array.isArray(data.targets) && data.targets.length > 0) {
      return data.targets.map((target, index) => ({
        key: target.key || `target-${index}`,
        label: target.label || data.path || '(none)',
        kind: target.kind || 'generic',
        fullURL: target.fullURL || null,
        reason: target.reason || null
      }));
    }
    return [{
      key: data.path || 'target',
      label: data.path || '(none)',
      kind: 'generic',
      fullURL: data.fullURL || null,
      reason: null
    }];
  }

  /**
   * Whether this prompt needs per-target radio controls rather than the
   * single-target approval buttons.
   * @param {Array<Object>} targets - Missing permission targets
   * @returns {boolean} true for multi-target or suspicious-URL review mode
   */
  function useReviewMode(targets) {
    return targets.length > 1 || targets.some(target => target.kind === 'suspicious_url');
  }

  /**
   * Update the single-target grant buttons to name the resource when possible.
   * @param {Object} target - Permission target descriptor
   */
  function updateGrantLabels(target) {
    if (target.kind === 'domain') {
      btnOnce.textContent = `Allow ${target.label} once`;
      btnSession.textContent = `Allow ${target.label} for session`;
      btnAlways.textContent = `Always allow ${target.label}`;
    } else {
      btnOnce.textContent = defaultLabels.once;
      btnSession.textContent = defaultLabels.session;
      btnAlways.textContent = defaultLabels.always;
    }
  }

  /**
   * Human-facing title for one review-mode target card.
   * @param {Object} target - Permission target descriptor
   * @returns {string} target title
   */
  function targetTitle(target) {
    if (target.kind === 'domain') return `Web domain: ${target.label}`;
    if (target.kind === 'download') return 'Download document into workspace';
    if (target.kind === 'suspicious_url') {
      const label = target.label || 'suspicious outbound URL';
      return label.charAt(0).toUpperCase() + label.slice(1);
    }
    if (target.kind === 'memory_key') return `Memory write: ${target.label}`;
    return target.label || 'Requested target';
  }

  /**
   * Append an explanatory metadata line to a target card.
   * @param {HTMLElement} card - Target card element
   * @param {string} text - Metadata text
   * @param {string} [className] - Additional CSS class
   */
  function appendMeta(card, text, className = '') {
    const line = document.createElement('div');
    line.className = `permission-target-meta ${className}`.trim();
    line.textContent = text;
    card.appendChild(line);
  }

  /**
   * Radio choices for one target. Suspicious URLs are deliberately limited to
   * deny-by-default and one-shot approval because their grant key is host-wide.
   * @param {Object} target - Permission target descriptor
   * @returns {Array<Object>} radio choices
   */
  function choicesForTarget(target) {
    if (target.kind === 'suspicious_url') {
      return [
        { value: 'deny', label: 'Deny', checked: true },
        { value: 'Once', label: 'Allow once', checked: false }
      ];
    }

    const sessionDefault = target.kind !== 'download';
    return [
      { value: 'deny', label: 'Deny', checked: false },
      { value: 'Once', label: 'Once', checked: !sessionDefault },
      { value: 'ForSession', label: 'For this session', checked: sessionDefault },
      { value: 'Always', label: 'Always', checked: false }
    ];
  }

  /**
   * Render one independently selectable card for each missing target.
   * @param {Array<Object>} targets - Missing permission targets
   */
  function renderTargetControls(targets) {
    targetList.replaceChildren();

    targets.forEach((target, index) => {
      const card = document.createElement('section');
      card.className = `permission-target-card permission-target-${target.kind}`;

      const title = document.createElement('div');
      title.className = 'permission-target-title';
      title.textContent = targetTitle(target);
      card.appendChild(title);

      if (target.kind === 'domain') {
        appendMeta(card, `Grant scope: ${target.key}`);
      } else if (target.kind === 'download') {
        appendMeta(card, 'Applies to files written under the workspace downloads folder.');
      } else if (target.kind === 'suspicious_url') {
        const reason = target.reason || 'unusual outbound URL';
        appendMeta(card, `Warning: ${reason}. The URL may carry sensitive data outbound.`, 'permission-target-warning');
      }

      const options = document.createElement('div');
      options.className = 'permission-radio-row';
      choicesForTarget(target).forEach(choice => {
        const id = `permission-target-${index}-${choice.value}`;
        const label = document.createElement('label');
        label.className = 'permission-radio';
        label.setAttribute('for', id);

        const input = document.createElement('input');
        input.type = 'radio';
        input.id = id;
        input.name = `permission-target-${index}`;
        input.value = choice.value;
        input.checked = choice.checked;

        const text = document.createElement('span');
        text.textContent = choice.label;

        label.appendChild(input);
        label.appendChild(text);
        options.appendChild(label);
      });
      card.appendChild(options);
      targetList.appendChild(card);
    });
  }

  /**
   * Collect the selected per-target decisions for review mode.
   * @returns {Array<Object>} backend decision objects
   */
  function collectReviewDecisions() {
    return currentTargets.map((target, index) => {
      const selected = targetList.querySelector(`input[name="permission-target-${index}"]:checked`);
      const value = selected ? selected.value : 'deny';
      return {
        key: target.key,
        ttl: value === 'deny' ? null : value
      };
    });
  }

  /**
   * Show the permission modal.
   * @param {Object} data - Permission data from SSE event
   * @param {string} data.tool - Tool name
   * @param {string} data.path - File path or combined target label
   * @param {string[]} data.options - Available options
   * @param {string} runId - Current run ID
   */
  function show(data, runId) {
    currentRunId = runId;
    currentRequestId = data.requestId;
    currentTargets = normalizeTargets(data);
    isResolving = false;

    const review = useReviewMode(currentTargets);
    const toolName = data.tool || 'unknown';
    toolSpan.textContent = toolName;
    pathSpan.textContent = data.path || currentTargets[0]?.label || '(none)';
    if (review && currentTargets.length === 1 && currentTargets[0]?.kind === 'suspicious_url') {
      message.textContent = `${toolName} wants to open a suspicious outbound URL. Review the expanded URL before allowing it.`;
    } else if (review) {
      message.textContent = `${toolName} is requesting multiple permissions. Choose each scope, then select OK. Cancel denies every target.`;
    } else if (currentTargets[0]?.kind === 'domain') {
      message.textContent = `${toolName} wants to access ${currentTargets[0].label}. Choose how long to trust this domain.`;
    } else {
      message.textContent = `${toolName} is requesting access.`;
    }
    targetRow.classList.toggle('permission-hidden', review);
    targetList.classList.toggle('permission-hidden', !review);
    actions.classList.toggle('permission-hidden', review);
    reviewActions.classList.toggle('permission-hidden', !review);

    const fullURLs = [...new Set(currentTargets.map(target => target.fullURL).filter(Boolean))];
    urlDetails.classList.toggle('permission-hidden', fullURLs.length === 0);
    urlDetails.open = false;
    urlText.textContent = fullURLs.join('\n');

    if (review) renderTargetControls(currentTargets);
    else {
      targetList.replaceChildren();
      updateGrantLabels(currentTargets[0] || {});
    }

    modal.classList.add('open');
  }

  /**
   * Hide the permission modal.
   */
  function hide() {
    modal.classList.remove('open');
    currentRunId = null;
    currentRequestId = null;
    currentTargets = [];
  }

  /**
   * Send one permission-decision payload to the backend.
   * @param {Object} payload - Decision body accepted by POST /permissions/:runId
   */
  async function postDecision(payload) {
    if (!currentRunId || !currentRequestId || isResolving) return;
    isResolving = true;

    try {
      await Api.post(`/permissions/${currentRunId}`, {
        requestId: currentRequestId,
        ...payload
      });
    } catch (err) {
      console.error('Failed to send permission decision:', err);
      alert(`Failed to send decision: ${err.message}`);
    } finally {
      hide();
    }
  }

  /**
   * Send a legacy uniform decision for single-target prompts or cancellation.
   * @param {string} decision - 'granted' or 'denied'
   * @param {string} ttl - 'Once', 'ForSession', or 'Always'
   */
  function sendDecision(decision, ttl) {
    postDecision({
      decision,
      ttl,
      pathPrefix: null
    });
  }

  /**
   * Send the independently selected target decisions from review mode.
   */
  function sendReviewDecisions() {
    postDecision({
      decision: 'targets',
      targets: collectReviewDecisions()
    });
  }

  /**
   * Cancel the whole prompt, denying every target.
   */
  function cancelPrompt() {
    sendDecision('denied', 'Once');
  }

  // Button handlers
  btnDeny?.addEventListener('click', cancelPrompt);

  btnOnce?.addEventListener('click', () => {
    sendDecision('granted', 'Once');
  });

  btnSession?.addEventListener('click', () => {
    sendDecision('granted', 'ForSession');
  });

  btnAlways?.addEventListener('click', () => {
    sendDecision('granted', 'Always');
  });

  btnCancel?.addEventListener('click', cancelPrompt);
  btnOK?.addEventListener('click', sendReviewDecisions);

  // Close modal on backdrop click
  modal?.addEventListener('click', (e) => {
    if (e.target === modal) {
      // Don't auto-close on backdrop click - user must make a decision
      // This prevents accidental dismissals
    }
  });

  // Handle Escape key - treat as Deny/Cancel
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && modal?.classList.contains('open')) {
      cancelPrompt();
    }
  });

  return {
    show,
    hide,
    get isOpen() { return modal?.classList.contains('open') || false; }
  };
})();
