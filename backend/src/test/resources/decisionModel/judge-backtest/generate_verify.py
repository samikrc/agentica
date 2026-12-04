#!/usr/bin/env python3
"""Generates verify.html — the manual-verification UI for the judge backtest.

Reads results.json (written by DecisionJudgeBacktest) and emits a self-contained
single-page HTML tool. Regenerate after any backtest rerun:

    python3 generate_verify.py

Blind-review design:
  - cases are shuffled with a fixed seed so position carries no signal about
    the qwen/shadow verdicts
  - the bucket label (which names both verdicts) and the reveal panels stay
    hidden until the reviewer commits their own verdict
  - an explicit "priority order" toggle exists for informed review, but it is
    off by default precisely because the ordering leaks the disagreement type
  - "needs document check" is a first-class verdict: some cases cannot be
    adjudicated from the reference alone (the judge rubric itself says the
    reference is not exhaustive)

Labels persist in browser localStorage and export to human-labels.json.
"""

import json
import random

SEED = 42

BUCKET_ORDER = [
    ("partial", "correct", "qwen partial / shadow correct"),
    ("correct", "wrong", "qwen correct / shadow wrong"),
    ("wrong", None, "qwen wrong / shadow not-wrong"),
    ("partial", "wrong", "qwen partial / shadow wrong"),
]

def bucket_of(case):
    q, s = case["qwenVerdict"], case["shadowVerdict"]
    if q == s:
        return 4, "agreement (spot-check)"
    for rank, (bq, bs, label) in enumerate(BUCKET_ORDER):
        if q == bq and (bs is None or s == bs):
            return rank, label
    return 5, "other disagreement"

def build_cases():
    data = json.load(open("results.json"))
    out = []
    for c in data["cases"]:
        rank, label = bucket_of(c)
        out.append({
            "id": c["id"], "document": c["document"], "category": c["category"],
            "provider": c["provider"], "question": c["question"],
            "reference": c["referenceAnswer"], "answer": c["actualAnswer"],
            "qwenVerdict": c["qwenVerdict"], "qwenRationale": c["qwenRationale"],
            "shadowVerdict": c["shadowVerdict"], "probs": c["probabilities"],
            "expectedLevel": c["expectedLevel"], "truncated": c["truncated"],
            "bucket": label, "rank": rank, "agree": c["qwenVerdict"] == c["shadowVerdict"],
        })
    random.Random(SEED).shuffle(out)
    return out

TEMPLATE = r"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<title>Decision-judge backtest — manual verification</title>
<style>
  :root { --accent:#2563eb; --ok:#16a34a; --warn:#d97706; --bad:#dc2626; }
  * { box-sizing: border-box; }
  body { font-family: ui-sans-serif, system-ui, sans-serif; margin:0; background:#f8fafc; color:#0f172a; }
  header { position:sticky; top:0; background:#fff; border-bottom:1px solid #e2e8f0; padding:10px 20px; z-index:10; display:flex; align-items:center; gap:16px; flex-wrap:wrap; }
  header h1 { font-size:15px; margin:0; font-weight:600; }
  .progress-wrap { flex:1; min-width:180px; }
  .progress-bar { height:8px; background:#e2e8f0; border-radius:4px; overflow:hidden; }
  .progress-fill { height:100%; background:var(--accent); transition:width .2s; }
  .progress-text { font-size:12px; color:#475569; margin-top:2px; }
  button { font:inherit; cursor:pointer; border-radius:6px; border:1px solid #cbd5e1; background:#fff; padding:6px 12px; }
  button:hover { background:#f1f5f9; }
  label.toggle { font-size:12px; color:#475569; display:flex; gap:5px; align-items:center; cursor:pointer; }
  main { max-width:900px; margin:20px auto; padding:0 16px 80px; }
  .meta { font-size:12px; color:#64748b; margin-bottom:8px; display:flex; gap:12px; flex-wrap:wrap; }
  .meta .bucket { font-weight:600; color:var(--warn); }
  .meta .bucket.agree { color:var(--ok); }
  .card { background:#fff; border:1px solid #e2e8f0; border-radius:8px; padding:16px 20px; margin-bottom:14px; }
  .card h2 { font-size:13px; text-transform:uppercase; letter-spacing:.05em; color:#64748b; margin:0 0 6px; }
  .card .body { white-space:pre-wrap; font-size:14px; line-height:1.55; }
  .q { font-weight:600; font-size:15px; }
  .verdict-row { display:flex; gap:10px; margin:18px 0 6px; align-items:center; flex-wrap:wrap; }
  .verdict-btn { padding:10px 22px; font-size:15px; font-weight:600; border-width:2px; }
  .verdict-btn.selected-correct { border-color:var(--ok); background:#f0fdf4; }
  .verdict-btn.selected-partial { border-color:var(--warn); background:#fffbeb; }
  .verdict-btn.selected-wrong { border-color:var(--bad); background:#fef2f2; }
  .verdict-btn.selected-unsure { border-color:#64748b; background:#f1f5f9; }
  .verdict-btn.selected-check { border-color:#7c3aed; background:#f5f3ff; }
  .verdict-btn.small { font-size:13px; padding:8px 14px; font-weight:500; }
  .hint { font-size:12px; color:#94a3b8; }
  #reveal { display:none; border-top:2px dashed #e2e8f0; margin-top:14px; padding-top:14px; }
  #reveal.open { display:block; }
  .reveal-grid { display:grid; grid-template-columns:1fr 1fr; gap:14px; }
  @media (max-width:700px){ .reveal-grid { grid-template-columns:1fr; } }
  .panel { border:1px solid #e2e8f0; border-radius:8px; padding:12px 16px; background:#fff; }
  .panel h3 { margin:0 0 8px; font-size:14px; }
  .panel h3 .v { padding:2px 8px; border-radius:4px; font-size:12px; margin-left:6px; }
  .v-correct { background:#dcfce7; color:#166534; } .v-partial { background:#fef3c7; color:#92400e; } .v-wrong { background:#fee2e2; color:#991b1b; }
  .rationale { font-size:13px; white-space:pre-wrap; color:#334155; }
  .probs { font-family:ui-monospace,monospace; font-size:12px; }
  .matchline { margin-top:10px; font-weight:600; font-size:14px; }
  .match-yes { color:var(--ok); } .match-no { color:var(--bad); } .match-na { color:#94a3b8; }
  textarea { width:100%; min-height:44px; font:inherit; font-size:13px; border:1px solid #cbd5e1; border-radius:6px; padding:8px; margin-top:10px; }
  nav.bot { display:flex; justify-content:space-between; margin-top:18px; align-items:center; }
  kbd { background:#e2e8f0; border-radius:4px; padding:1px 5px; font-size:11px; font-family:ui-monospace,monospace; }
  #jumpbar { font-size:12px; color:#64748b; margin-bottom:14px; display:flex; gap:8px; align-items:center; flex-wrap:wrap;}
  #jumpbar input { width:70px; font:inherit; padding:3px 6px; border:1px solid #cbd5e1; border-radius:4px; }
  .done-chip { font-size:11px; background:#dcfce7; color:#166534; border-radius:4px; padding:1px 6px; }
</style>
</head>
<body>
<header>
  <h1>Judge backtest verification</h1>
  <div class="progress-wrap">
    <div class="progress-bar"><div class="progress-fill" id="pfill"></div></div>
    <div class="progress-text" id="ptext"></div>
  </div>
  <label class="toggle" title="Priority order groups disagreements by type and leaks that information — informed review only"><input type="checkbox" id="priorityToggle"> priority order (informed)</label>
  <button id="exportBtn">Export labels</button>
  <button id="importBtn">Import</button>
  <input type="file" id="importFile" accept=".json" style="display:none">
</header>
<main>
  <div id="jumpbar">
    <span id="pos"></span>
    <span class="hint">keys: <kbd>1</kbd> correct <kbd>2</kbd> partial <kbd>3</kbd> wrong <kbd>4</kbd> unsure <kbd>5</kbd> needs-document-check · <kbd>←</kbd><kbd>→</kbd> navigate · <kbd>n</kbd> next unlabeled</span>
    <span style="flex:1"></span>
    jump to <input id="jumpInput" placeholder="c001"> <button id="jumpBtn">go</button>
  </div>

  <div class="meta" id="metaline"></div>

  <div class="card"><h2>Question</h2><div class="body q" id="question"></div></div>
  <div class="card"><h2>Reference answer</h2><div class="body" id="reference"></div></div>
  <div class="card"><h2>Candidate answer — what is being judged</h2><div class="body" id="answer"></div></div>

  <div class="verdict-row" id="verdictRow">
    <span style="font-weight:600">Your verdict:</span>
    <button class="verdict-btn" data-v="correct">Correct</button>
    <button class="verdict-btn" data-v="partial">Partial</button>
    <button class="verdict-btn" data-v="wrong">Wrong</button>
    <button class="verdict-btn" data-v="unsure">Unsure</button>
    <button class="verdict-btn small" data-v="check">Needs document check</button>
    <span class="hint" id="blindHint">qwen + shadow hidden until you pick</span>
  </div>

  <div id="reveal">
    <div class="reveal-grid">
      <div class="panel" id="qwenPanel"></div>
      <div class="panel" id="shadowPanel"></div>
    </div>
    <div class="matchline" id="matchline"></div>
    <textarea id="note" placeholder="optional note — e.g. reference itself wrong, qwen nitpicking, borderline because…"></textarea>
  </div>

  <nav class="bot">
    <button id="prevBtn">← Prev</button>
    <button id="nextBtn">Next →</button>
  </nav>
</main>

<script>
const CASES = __CASES_BLOB__;
const COMPARABLE = ['correct','partial','wrong'];

const store = {
  load() { try { return JSON.parse(localStorage.getItem('judgeVerify') || '{}'); } catch(e){ return {}; } },
  save(labels) { localStorage.setItem('judgeVerify', JSON.stringify(labels)); }
};
let labels = store.load();
let priorityMode = false;
let pos = 0;

function el(id){ return document.getElementById(id); }
function esc(s){ const d=document.createElement('div'); d.textContent=s; return d.innerHTML; }
function vtag(v){ return '<span class="v v-'+v+'">'+v+'</span>'; }

// shuffled by default so position carries no signal; priority mode is opt-in
// because grouping by disagreement type leaks the verdicts being hidden
function ordered() {
  if (!priorityMode) return CASES;
  return CASES.slice().sort((a,b) => (a.rank - b.rank) || (a.id < b.id ? -1 : 1));
}
function currentCase() { return ordered()[pos]; }

function render() {
  const list = ordered();
  const c = list[pos];
  const lab = labels[c.id] || {};
  const revealed = !!lab.verdict;

  el('pos').innerHTML = 'position '+(pos+1)+'/'+list.length+' · case <b>'+c.id+'</b>' + (revealed ? ' <span class="done-chip">labeled: '+esc(lab.verdict)+'</span>' : '');
  el('metaline').innerHTML =
    (revealed ? '<span class="bucket'+(c.agree?' agree':'')+'">'+esc(c.bucket)+'</span>' : '') +
    '<span>'+esc(c.document)+'</span><span>'+esc(c.category)+'</span><span>provider: '+esc(c.provider)+'</span>';
  el('question').textContent = c.question;
  el('reference').textContent = c.reference;
  el('answer').textContent = c.answer;

  document.querySelectorAll('.verdict-btn').forEach(b => {
    b.className = (b.dataset.v === 'check' ? 'verdict-btn small' : 'verdict-btn') + (lab.verdict === b.dataset.v ? ' selected-'+b.dataset.v : '');
  });

  el('reveal').className = revealed ? 'open' : '';
  el('blindHint').textContent = revealed ? '' : 'qwen + shadow hidden until you pick';
  if (revealed) {
    el('qwenPanel').innerHTML = '<h3>Qwen judge '+vtag(c.qwenVerdict)+'</h3><div class="rationale">'+esc(c.qwenRationale)+'</div>';
    const p = c.probs;
    el('shadowPanel').innerHTML = '<h3>Shadow (decima) '+vtag(c.shadowVerdict)+'</h3>' +
      '<div class="probs">wrong='+(p.wrong||0).toFixed(3)+' partial='+(p.partial||0).toFixed(3)+' correct='+(p.correct||0).toFixed(3)+'<br>expected level '+c.expectedLevel.toFixed(3)+(c.truncated?' · truncated':'')+'</div>';
    const comparable = COMPARABLE.indexOf(lab.verdict) >= 0;
    const agreeYouQwen = lab.verdict === c.qwenVerdict;
    const agreeYouShadow = lab.verdict === c.shadowVerdict;
    el('matchline').innerHTML = comparable
      ? 'you vs qwen: <span class="'+(agreeYouQwen?'match-yes':'match-no')+'">'+(agreeYouQwen?'agree':'differ')+'</span>' +
        ' · you vs shadow: <span class="'+(agreeYouShadow?'match-yes':'match-no')+'">'+(agreeYouShadow?'agree':'differ')+'</span>'
      : '<span class="match-na">no comparison — you flagged this case as '+(lab.verdict === 'check' ? 'needing the source document' : 'unsure')+'</span>';
    el('note').value = lab.note || '';
  }
  updateProgress();
}

function updateProgress() {
  const n = Object.values(labels).filter(l => l && l.verdict).length;
  el('pfill').style.width = (100*n/CASES.length)+'%';
  el('ptext').textContent = n+'/'+CASES.length+' labeled (persisted locally in this browser)';
}

function setVerdict(v) {
  const c = currentCase();
  labels[c.id] = { verdict: v, note: (labels[c.id]||{}).note || '', ts: new Date().toISOString() };
  store.save(labels);
  render();
}
function nav(d){ pos = Math.max(0, Math.min(ordered().length-1, pos+d)); render(); window.scrollTo({top:0}); }
function nextUnlabeled(){
  const list = ordered();
  for (let i=1;i<=list.length;i++){ const p=(pos+i)%list.length; if (!labels[list[p].id] || !labels[list[p].id].verdict){ pos=p; render(); window.scrollTo({top:0}); return; } }
}

document.querySelectorAll('.verdict-btn').forEach(b => b.addEventListener('click', () => setVerdict(b.dataset.v)));
el('prevBtn').addEventListener('click', () => nav(-1));
el('nextBtn').addEventListener('click', () => nav(1));
el('priorityToggle').addEventListener('change', ev => {
  const id = currentCase().id;
  priorityMode = ev.target.checked;
  pos = Math.max(0, ordered().findIndex(c => c.id === id));
  render();
});
el('note').addEventListener('input', () => {
  const c = currentCase();
  if (labels[c.id]) { labels[c.id].note = el('note').value; store.save(labels); }
});
el('jumpBtn').addEventListener('click', () => {
  const t = el('jumpInput').value.trim().toLowerCase();
  const i = ordered().findIndex(c => c.id.toLowerCase() === t);
  if (i >= 0) { pos=i; render(); window.scrollTo({top:0}); }
});
el('exportBtn').addEventListener('click', () => {
  const payload = JSON.stringify({ exportedAt: new Date().toISOString(), ordering: ordered().map(c=>c.id), labels }, null, 2);
  navigator.clipboard.writeText(payload).catch(()=>{});
  const a = document.createElement('a');
  a.href = URL.createObjectURL(new Blob([payload], {type:'application/json'}));
  a.download = 'human-labels.json';
  a.click();
});
el('importBtn').addEventListener('click', () => el('importFile').click());
el('importFile').addEventListener('change', ev => {
  const f = ev.target.files[0]; if (!f) return;
  f.text().then(t => { const d = JSON.parse(t); labels = d.labels || d; store.save(labels); render(); });
});
document.addEventListener('keydown', ev => {
  if (ev.target.tagName === 'TEXTAREA' || ev.target.tagName === 'INPUT') return;
  if (ev.key === '1') setVerdict('correct');
  else if (ev.key === '2') setVerdict('partial');
  else if (ev.key === '3') setVerdict('wrong');
  else if (ev.key === '4') setVerdict('unsure');
  else if (ev.key === '5') setVerdict('check');
  else if (ev.key === 'ArrowLeft') nav(-1);
  else if (ev.key === 'ArrowRight') nav(1);
  else if (ev.key === 'n') nextUnlabeled();
});

render();
</script>
</body>
</html>
"""

def main():
    cases = build_cases()
    blob = json.dumps(cases, ensure_ascii=False).replace("</", "<\\/")
    html = TEMPLATE.replace("__CASES_BLOB__", blob)
    with open("verify.html", "w") as f:
        f.write(html)
    print(f"verify.html written: {len(cases)} cases, {len(html)//1024} KB")

if __name__ == "__main__":
    main()
