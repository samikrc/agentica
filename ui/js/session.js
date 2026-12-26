/**
 * session.js — Session and project list management.
 * Depends on: api.js
 */

const Sessions = (() => {
  let _sessions    = [];
  let _projects    = [];
  let _activeId    = null;
  let _onSelect    = null;
  let _newSessionProjectId = null;
  let _projectModalMode = null;
  let _projectModalProjectId = null;
  let _moveSessionId = null;
  let _draggedSessionId = null;
  let _folderInspectTimer = null;
  let _folderInspectSeq = 0;
  let _contextMenuEl = null;
  let _collapsed = loadCollapsed();

  const listEl       = document.getElementById('session-list');
  const btnNew       = document.getElementById('btn-new-session');
  const btnNewProject = document.getElementById('btn-new-project');
  const modal        = document.getElementById('new-session-modal');
  const modalForm    = document.getElementById('new-session-form');
  const inputTitle   = document.getElementById('new-session-title');
  const inputPath    = document.getElementById('new-session-path');
  const projectHint  = document.getElementById('new-session-project-hint');
  const folderWarning = document.getElementById('new-session-folder-warning');
  const btnCancel    = document.getElementById('new-session-cancel');
  const btnBrowse    = document.getElementById('btn-browse-folder');
  const folderPicker = document.getElementById('folder-picker');
  const renameModal  = document.getElementById('rename-session-modal');
  const renameForm   = document.getElementById('rename-session-form');
  const renameInput  = document.getElementById('rename-session-title');
  const renameCancel = document.getElementById('rename-session-cancel');
  const projectModal = document.getElementById('project-modal');
  const projectModalTitle = document.getElementById('project-modal-title');
  const projectForm  = document.getElementById('project-form');
  const projectNameInput = document.getElementById('project-name-input');
  const projectModalCancel = document.getElementById('project-modal-cancel');
  const moveSessionModal = document.getElementById('move-session-modal');
  const moveSessionForm = document.getElementById('move-session-form');
  const moveSessionProject = document.getElementById('move-session-project');
  const moveSessionCancel = document.getElementById('move-session-cancel');

  const COLLAPSE_KEY = 'agentica.collapsedProjects';

  function loadCollapsed() {
    try {
      const raw = localStorage.getItem(COLLAPSE_KEY);
      const arr = raw ? JSON.parse(raw) : [];
      return new Set(Array.isArray(arr) ? arr : []);
    } catch (_) {
      return new Set();
    }
  }

  function saveCollapsed() {
    try {
      localStorage.setItem(COLLAPSE_KEY, JSON.stringify([..._collapsed]));
    } catch (_) {}
  }

  function collapseKey(projectId) {
    return projectId ?? '__ungrouped__';
  }

  function onSelect(cb) { _onSelect = cb; }

  async function load() {
    const [projects, sessions] = await Promise.all([
      Api.get('/projects'),
      Api.get('/sessions')
    ]);
    _projects = projects;
    _sessions = sessions;
    render();
  }

  function render() {
    listEl.innerHTML = '';
    const byProject = new Map(_projects.map(p => [p.id, []]));
    const ungrouped = [];
    for (const s of _sessions) {
      if (s.projectId && byProject.has(s.projectId)) byProject.get(s.projectId).push(s);
      else ungrouped.push(s);
    }
    for (const project of _projects) {
      listEl.appendChild(renderProjectGroup(project, byProject.get(project.id) || []));
    }
    listEl.appendChild(renderProjectGroup(null, ungrouped));
  }

  function renderProjectGroup(project, sessions) {
    const projectId = project ? project.id : null;
    const key = collapseKey(projectId);
    const collapsed = _collapsed.has(key);

    const group = document.createElement('li');
    group.className = 'project-group';

    const header = document.createElement('div');
    header.className = project ? 'project-header' : 'project-header ungrouped-header';
    header.dataset.projectId = projectId || '';

    const caret = document.createElement('span');
    caret.className = 'project-caret';
    caret.textContent = collapsed ? '▸' : '▾';

    const name = document.createElement('span');
    name.className = 'project-name';
    name.textContent = project ? project.name : 'Ungrouped';
    name.title = project ? project.name : 'Conversations without a project';

    const count = document.createElement('span');
    count.className = 'project-count';
    count.textContent = String(sessions.length);

    const add = document.createElement('button');
    add.type = 'button';
    add.className = 'project-action';
    add.textContent = '+';
    add.title = project ? 'New session in project' : 'New ungrouped session';
    add.addEventListener('click', e => {
      e.stopPropagation();
      openModal(projectId);
    });

    header.appendChild(caret);
    header.appendChild(name);
    header.appendChild(count);
    header.appendChild(add);

    if (project) {
      const menu = document.createElement('button');
      menu.type = 'button';
      menu.className = 'project-action';
      menu.textContent = '…';
      menu.title = 'Project actions';
      menu.addEventListener('click', e => {
        e.stopPropagation();
        const rect = menu.getBoundingClientRect();
        showContextMenu(rect.left, rect.bottom, [
          { label: 'Rename project', onClick: () => openProjectModal('rename', project) },
          { label: 'Delete project', onClick: () => deleteProject(project) }
        ]);
      });
      header.appendChild(menu);
    }

    header.addEventListener('click', () => toggleCollapsed(key));
    attachDropTarget(header, projectId);
    group.appendChild(header);

    const ul = document.createElement('ul');
    ul.className = 'project-sessions';
    if (collapsed) ul.classList.add('collapsed');

    if (sessions.length === 0) {
      const empty = document.createElement('li');
      empty.className = 'project-empty';
      empty.textContent = 'No conversations yet';
      ul.appendChild(empty);
    } else {
      for (const s of sessions) ul.appendChild(renderSessionItem(s));
    }
    group.appendChild(ul);
    return group;
  }

  function renderSessionItem(s) {
    const li = document.createElement('li');
    li.className = 'session-item';
    li.dataset.id = s.id;
    li.draggable = true;
    if (s.id === _activeId) li.classList.add('active');

    const title = document.createElement('span');
    title.className   = 'session-title';
    title.textContent = s.title;
    title.title       = s.rootPath
      ? `${s.workspaceKind === 'ephemeral' ? 'Temporary workspace' : 'Working folder'}: ${s.rootPath}`
      : '';

    const del = document.createElement('button');
    del.type = 'button';
    del.className   = 'session-delete';
    del.textContent = '×';
    del.title       = 'Delete session';
    del.addEventListener('click', async e => {
      e.stopPropagation();
      if (!confirm(`Delete "${s.title}"?`)) return;
      await Api.del(`/sessions/${s.id}`);
      if (_activeId === s.id) { _activeId = null; _onSelect?.(null); }
      await load();
    });

    li.appendChild(title);
    li.appendChild(del);
    li.addEventListener('click', () => activate(s.id));
    li.addEventListener('dblclick', e => {
      e.stopPropagation();
      activate(s.id);
      openRenameModal();
    });
    li.addEventListener('contextmenu', e => {
      e.preventDefault();
      showContextMenu(e.clientX, e.clientY, [
        { label: 'Move to project…', onClick: () => openMoveModal(s) }
      ]);
    });
    li.addEventListener('dragstart', e => {
      _draggedSessionId = s.id;
      li.classList.add('dragging');
      e.dataTransfer.effectAllowed = 'move';
      e.dataTransfer.setData('text/plain', s.id);
    });
    li.addEventListener('dragend', () => {
      _draggedSessionId = null;
      li.classList.remove('dragging');
      document.querySelectorAll('.project-header.drop-target').forEach(el => el.classList.remove('drop-target'));
    });
    return li;
  }

  function attachDropTarget(header, projectId) {
    header.addEventListener('dragover', e => {
      if (!_draggedSessionId) return;
      e.preventDefault();
      e.dataTransfer.dropEffect = 'move';
      header.classList.add('drop-target');
    });
    header.addEventListener('dragleave', e => {
      if (!header.contains(e.relatedTarget)) header.classList.remove('drop-target');
    });
    header.addEventListener('drop', async e => {
      e.preventDefault();
      header.classList.remove('drop-target');
      const id = e.dataTransfer.getData('text/plain') || _draggedSessionId;
      _draggedSessionId = null;
      if (id) await moveSession(id, projectId);
    });
  }

  function toggleCollapsed(key) {
    if (_collapsed.has(key)) _collapsed.delete(key);
    else _collapsed.add(key);
    saveCollapsed();
    render();
  }

  async function moveSession(sessionId, projectId) {
    const session = _sessions.find(s => s.id === sessionId);
    if (!session) return;
    const target = projectId || null;
    if ((session.projectId || null) === target) return;
    try {
      await Api.post(`/sessions/${sessionId}/project`, { projectId: target });
      if (target) _collapsed.delete(target);
      saveCollapsed();
      await load();
    } catch (err) {
      console.error('Failed to move session:', err);
      alert(`Failed to move session: ${err.message}`);
    }
  }

  function setSession(updated, notify = true) {
    const idx = _sessions.findIndex(s => s.id === updated.id);
    if (idx >= 0) {
      _sessions[idx] = updated;
    } else {
      _sessions.unshift(updated);
    }
    render();
    if (notify && _activeId === updated.id) _onSelect?.(updated);
  }

  function activate(id) {
    _activeId = id;
    render();
    const session = _sessions.find(s => s.id === id);
    _onSelect?.(session ?? null);
  }

  function getActive() {
    return _sessions.find(s => s.id === _activeId) ?? null;
  }

  function openRenameModal() {
    const session = _sessions.find(s => s.id === _activeId);
    if (!session) return;
    renameInput.value = session.title;
    renameModal.classList.add('open');
    renameInput.focus();
    renameInput.select();
  }

  function closeRenameModal() {
    renameModal.classList.remove('open');
  }

  function openProjectModal(mode, project = null) {
    _projectModalMode = mode;
    _projectModalProjectId = project ? project.id : null;
    projectModalTitle.textContent = mode === 'rename' ? 'Rename Project' : 'New Project';
    projectNameInput.value = project ? project.name : '';
    projectModal.classList.add('open');
    projectNameInput.focus();
    projectNameInput.select();
  }

  function closeProjectModal() {
    projectModal.classList.remove('open');
  }

  async function deleteProject(project) {
    if (!confirm(`Delete project '${project.name}'? Its conversations will be moved to Ungrouped.`)) return;
    try {
      await Api.del(`/projects/${project.id}`);
      await load();
    } catch (err) {
      console.error('Failed to delete project:', err);
      alert(`Failed to delete project: ${err.message}`);
    }
  }

  function openMoveModal(session) {
    _moveSessionId = session.id;
    moveSessionProject.innerHTML = '';
    const ungrouped = document.createElement('option');
    ungrouped.value = '';
    ungrouped.textContent = 'Ungrouped';
    moveSessionProject.appendChild(ungrouped);
    for (const p of _projects) {
      const option = document.createElement('option');
      option.value = p.id;
      option.textContent = p.name;
      moveSessionProject.appendChild(option);
    }
    moveSessionProject.value = session.projectId || '';
    moveSessionModal.classList.add('open');
    moveSessionProject.focus();
  }

  function closeMoveModal() {
    moveSessionModal.classList.remove('open');
    _moveSessionId = null;
  }

  function openModal(projectId = null) {
    _newSessionProjectId = projectId || null;
    inputTitle.value = `Session ${new Date().toLocaleString()}`;
    inputPath.value  = '';
    resetFolderWarning();
    updateProjectHint();
    modal.classList.add('open');
    inputTitle.focus();
  }

  function closeModal() {
    modal.classList.remove('open');
    clearTimeout(_folderInspectTimer);
    _folderInspectSeq++;
    resetFolderWarning();
  }

  function updateProjectHint() {
    const project = _projects.find(p => p.id === _newSessionProjectId);
    projectHint.textContent = `Project: ${project ? project.name : 'Ungrouped'}`;
    projectHint.classList.remove('setup-hidden');
  }

  function resetFolderWarning() {
    folderWarning.textContent = '';
    folderWarning.classList.add('setup-hidden');
  }

  function scheduleFolderInspection() {
    clearTimeout(_folderInspectTimer);
    _folderInspectSeq++;
    const seq = _folderInspectSeq;
    const path = inputPath.value.trim();
    if (!path) {
      resetFolderWarning();
      return;
    }
    _folderInspectTimer = setTimeout(() => inspectFolder(path, seq), 350);
  }

  async function inspectFolder(path, seq) {
    try {
      const info = await Api.post('/folders/inspect', { path });
      if (seq !== _folderInspectSeq || inputPath.value.trim() !== path) return;
      if (!info || (!info.warning && !info.truncated)) {
        resetFolderWarning();
        return;
      }
      const count = Number(info.fileCount || 0).toLocaleString();
      const size = formatFolderSize(Number(info.totalBytes || 0));
      const atLeast = info.truncated ? 'at least ' : '';
      const plus = info.truncated ? '+' : '';
      folderWarning.textContent =
        `This folder contains ${atLeast}${count} files (≈ ${size}${plus}). ` +
        'Large folders can make search indexing partial, and the agent can read everything under this folder. ' +
        'Documents/images are converted to Markdown only when the agent asks for them.';
      folderWarning.classList.remove('setup-hidden');
    } catch (_) {
      if (seq === _folderInspectSeq) resetFolderWarning();
    }
  }

  function formatFolderSize(bytes) {
    if (bytes >= 1024 ** 3) return `${(bytes / 1024 ** 3).toFixed(1)} GB`;
    if (bytes >= 1024 ** 2) {
      const mb = bytes / 1024 ** 2;
      return `${mb >= 10 ? Math.round(mb).toLocaleString() : mb.toFixed(1)} MB`;
    }
    if (bytes >= 1024) return `${Math.round(bytes / 1024).toLocaleString()} KB`;
    return `${bytes} B`;
  }

  function hideContextMenu() {
    if (_contextMenuEl) {
      _contextMenuEl.remove();
      _contextMenuEl = null;
    }
  }

  function showContextMenu(x, y, items) {
    hideContextMenu();
    const menu = document.createElement('div');
    menu.className = 'context-menu';
    for (const item of items) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'context-menu-item';
      btn.textContent = item.label;
      btn.addEventListener('click', e => {
        e.stopPropagation();
        hideContextMenu();
        item.onClick();
      });
      menu.appendChild(btn);
    }
    document.body.appendChild(menu);
    const rect = menu.getBoundingClientRect();
    menu.style.left = `${Math.max(4, Math.min(x, window.innerWidth - rect.width - 8))}px`;
    menu.style.top  = `${Math.max(4, Math.min(y, window.innerHeight - rect.height - 8))}px`;
    _contextMenuEl = menu;
  }

  modalForm.addEventListener('submit', async e => {
    e.preventDefault();
    const title    = inputTitle.value.trim() || `Session ${new Date().toLocaleString()}`;
    const rootPath = inputPath.value.trim()  || null;
    try {
      const session = await Api.post('/sessions', {
        title,
        model: 'local-model',
        rootPath,
        projectId: _newSessionProjectId
      });
      if (_newSessionProjectId) {
        _collapsed.delete(_newSessionProjectId);
        saveCollapsed();
      }
      closeModal();
      await load();
      activate(session.id);
    } catch (err) {
      console.error('Failed to create session:', err);
      alert(`Failed to create session: ${err.message}`);
    }
  });

  renameForm.addEventListener('submit', async e => {
    e.preventDefault();
    const session = _sessions.find(s => s.id === _activeId);
    if (!session) return;
    const title = renameInput.value.trim();
    if (!title) return;
    try {
      const updated = await Api.post(`/sessions/${session.id}/title`, { title });
      closeRenameModal();
      setSession(updated);
    } catch (err) {
      console.error('Failed to rename session:', err);
      alert(`Failed to rename session: ${err.message}`);
    }
  });

  projectForm.addEventListener('submit', async e => {
    e.preventDefault();
    const name = projectNameInput.value.trim();
    if (!name) return;
    try {
      if (_projectModalMode === 'rename' && _projectModalProjectId) {
        await Api.patch(`/projects/${_projectModalProjectId}`, { name });
      } else {
        await Api.post('/projects', { name });
      }
      closeProjectModal();
      await load();
    } catch (err) {
      console.error('Failed to save project:', err);
      alert(`Failed to save project: ${err.message}`);
    }
  });

  moveSessionForm.addEventListener('submit', async e => {
    e.preventDefault();
    if (!_moveSessionId) return;
    const projectId = moveSessionProject.value || null;
    try {
      await Api.post(`/sessions/${_moveSessionId}/project`, { projectId });
      if (projectId) {
        _collapsed.delete(projectId);
        saveCollapsed();
      }
      closeMoveModal();
      await load();
    } catch (err) {
      console.error('Failed to move session:', err);
      alert(`Failed to move session: ${err.message}`);
    }
  });

  btnBrowse.addEventListener('click', () => folderPicker.click());
  folderPicker.addEventListener('change', () => {
    const file = folderPicker.files[0];
    if (!file) return;
    // webkitRelativePath is "folderName/..." — extract just the root folder name
    // and append to whatever the user already typed as a parent path prefix.
    const folderName = file.webkitRelativePath.split('/')[0];
    const current    = inputPath.value.trim();
    // If field is empty just put the folder name; user can prepend the parent path.
    inputPath.value = current ? current : folderName;
    folderPicker.value = '';
    scheduleFolderInspection();
  });

  inputPath.addEventListener('input', scheduleFolderInspection);
  btnNew.addEventListener('click', () => {
    const active = getActive();
    openModal(active?.projectId ?? null);
  });
  btnNewProject.addEventListener('click', () => openProjectModal('create'));
  btnCancel.addEventListener('click', closeModal);
  modal.addEventListener('click', e => { if (e.target === modal) closeModal(); });
  renameCancel.addEventListener('click', closeRenameModal);
  renameModal.addEventListener('click', e => { if (e.target === renameModal) closeRenameModal(); });
  projectModalCancel.addEventListener('click', closeProjectModal);
  projectModal.addEventListener('click', e => { if (e.target === projectModal) closeProjectModal(); });
  moveSessionCancel.addEventListener('click', closeMoveModal);
  moveSessionModal.addEventListener('click', e => { if (e.target === moveSessionModal) closeMoveModal(); });
  document.addEventListener('click', e => {
    if (_contextMenuEl && !_contextMenuEl.contains(e.target)) hideContextMenu();
  });
  document.addEventListener('keydown', e => { if (e.key === 'Escape') hideContextMenu(); });
  window.addEventListener('blur', hideContextMenu);
  listEl.addEventListener('scroll', hideContextMenu);

  return {
    load,
    onSelect,
    setSession,
    openRenameModal,
    getActive
  };
})();
