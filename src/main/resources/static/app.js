'use strict';
// CaseSignal demo console. All data is rendered with textContent / DOM APIs (no innerHTML).

const SVG = 'http://www.w3.org/2000/svg';
const state = { selected: null, incidents: [], showTable: false };

function el(tag, attrs, ...kids) {
  const n = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v === null || v === undefined || v === false) continue;
    if (k === 'class') n.className = v;
    else if (k.startsWith('on')) n.addEventListener(k.slice(2), v);
    else n.setAttribute(k, v === true ? '' : v);
  }
  for (const k of kids.flat()) if (k !== null && k !== undefined) n.append(k instanceof Node ? k : String(k));
  return n;
}
function svg(tag, attrs) {
  const n = document.createElementNS(SVG, tag);
  for (const [k, v] of Object.entries(attrs || {})) n.setAttribute(k, v);
  return n;
}
const $ = (id) => document.getElementById(id);
const agent = () => $('agent').value.trim();
const hhmm = (iso) => iso ? iso.slice(11, 16) : '';
const pct = (x) => x === null || x === undefined ? 'n/a' : (x * 100).toFixed(1) + '%';

async function api(method, path, body) {
  const opts = { method, headers: {} };
  if (method !== 'GET') {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(body || {});
  }
  const res = await fetch('/api' + path, opts);
  const data = await res.json();
  if (!res.ok) throw new Error(data.message || res.statusText);
  return data;
}

function banner(text, ok) {
  const b = $('banner');
  b.textContent = text;
  b.className = 'banner ' + (ok ? 'ok' : 'err');
  b.hidden = false;
}

async function act(fn) {
  try {
    await fn();
  } catch (e) {
    banner(e.message, false);
  }
  await refresh();
}

// ------------------------------------------------------------------ timeline

function seriesClass(incidentId) {
  const i = state.incidents.findIndex((x) => x.incidentId === incidentId);
  return i < 0 ? 'u' : String(Math.min(i, 2) + 1); // fixed order by first seen; >3 folds into slot 3
}

function renderLegend() {
  const lg = $('legend');
  lg.replaceChildren();
  state.incidents.slice(0, 3).forEach((inc, i) => {
    lg.append(el('span', {}, el('i', { class: 'swatch sw-' + (i + 1) }), inc.incidentId + ' ' + inc.title));
  });
  lg.append(el('span', {}, el('i', { class: 'swatch sw-u' }), 'Not linked to an incident'));
}

function renderTimeline(tl) {
  const host = $('timeline');
  host.replaceChildren();
  const buckets = tl.buckets;
  if (!buckets.length) {
    host.append(el('p', { class: 'muted' }, 'No cases yet.'));
    $('tl-table').replaceChildren();
    return;
  }
  const W = 1200, H = 220, L = 32, R = 8, T = 10, B = 26;
  const pw = W - L - R, ph = H - T - B;
  const max = Math.max(4, ...buckets.map((b) => b.total));
  const step = Math.ceil(max / 4);
  const yMax = step * 4;
  const bw = pw / buckets.length;
  const y = (v) => T + ph - (v / yMax) * ph;
  const root = svg('svg', { viewBox: `0 0 ${W} ${H}`, preserveAspectRatio: 'none', role: 'img',
    'aria-label': 'Cases per 5-minute bucket, coloured by incident' });

  const axis = svg('g', { class: 'axis' });
  for (let v = 0; v <= yMax; v += step) {
    if (v > 0) axis.append(svg('line', { class: 'gridline', x1: L, x2: W - R, y1: y(v), y2: y(v) }));
    const t = svg('text', { x: L - 6, y: y(v) + 4, 'text-anchor': 'end' });
    t.textContent = v;
    axis.append(t);
  }
  buckets.forEach((b, i) => {
    if (b.start.slice(14, 16) === '00') {
      const t = svg('text', { x: L + i * bw, y: H - 8, 'text-anchor': 'start' });
      t.textContent = hhmm(b.start);
      axis.append(t);
    }
  });
  root.append(axis);

  const gap = 2;
  buckets.forEach((b, i) => {
    const x = L + i * bw + 1, w = Math.max(1, bw - 2);
    const g = svg('g', { class: 'bar' });
    const segs = Object.entries(b.byIncident).map(([id, n]) => ({ id, n, cls: seriesClass(id) }));
    segs.sort((a, c) => a.cls.localeCompare(c.cls));
    if (b.unlinked) segs.push({ id: null, n: b.unlinked, cls: 'u' });
    let acc = 0;
    segs.forEach((s, k) => {
      const y0 = y(acc), y1 = y(acc + s.n);
      const h = Math.max(1, y0 - y1 - (k > 0 ? gap : 0));
      const top = k === segs.length - 1;
      const r = top ? Math.min(4, w / 2, h) : 0;
      const yb = y0 - (k > 0 ? gap : 0);
      const d = `M${x},${yb} V${yb - h + r} Q${x},${yb - h} ${x + r},${yb - h} H${x + w - r} Q${x + w},${yb - h} ${x + w},${yb - h + r} V${yb} Z`;
      const p = svg('path', { d, class: 'fill-' + s.cls });
      if (state.selected && s.id && s.id !== state.selected) p.classList.add('dim');
      g.append(p);
      acc += s.n;
    });
    root.append(g);
    if (b.total) {
      const hit = svg('rect', { class: 'hit', x: L + i * bw, y: T, width: bw, height: ph, tabindex: 0,
        'aria-label': `${hhmm(b.start)}: ${b.total} cases` });
      hit.addEventListener('mousemove', (ev) => showTip(ev, b));
      hit.addEventListener('focus', (ev) => showTip(ev, b));
      hit.addEventListener('mouseleave', hideTip);
      hit.addEventListener('blur', hideTip);
      root.insertBefore(hit, g);
    }
  });
  root.append(svg('line', { class: 'baseline', x1: L, x2: W - R, y1: y(0), y2: y(0) }));
  host.append(root);
  renderTimelineTable(buckets);
}

function showTip(ev, b) {
  const tip = $('tooltip');
  tip.replaceChildren(el('div', {}, el('b', {}, `${hhmm(b.start)} – ${b.total} case${b.total === 1 ? '' : 's'}`)));
  for (const [id, n] of Object.entries(b.byIncident)) {
    tip.append(el('div', { class: 'row' }, el('span', {}, el('i', { class: 'swatch sw-' + seriesClass(id) }), ' ' + id), el('span', {}, n)));
  }
  if (b.unlinked) tip.append(el('div', { class: 'row' }, el('span', {}, el('i', { class: 'swatch sw-u' }), ' not linked'), el('span', {}, b.unlinked)));
  const card = tip.parentElement.getBoundingClientRect();
  const px = ev.clientX !== undefined && ev.clientX ? ev.clientX : ev.target.getBoundingClientRect().left;
  tip.hidden = false;
  const left = Math.min(px - card.left + 12, card.width - tip.offsetWidth - 8);
  tip.style.left = left + 'px';
  tip.style.top = '64px';
}
function hideTip() { $('tooltip').hidden = true; }

function renderTimelineTable(buckets) {
  const rows = buckets.filter((b) => b.total).map((b) => el('tr', {},
    el('td', {}, hhmm(b.start)), el('td', { class: 'num' }, b.total),
    el('td', {}, Object.entries(b.byIncident).map(([id, n]) => `${id}: ${n}`).join(', ') || '–'),
    el('td', { class: 'num' }, b.unlinked)));
  $('tl-table').replaceChildren(el('table', {},
    el('thead', {}, el('tr', {}, el('th', {}, 'Bucket (UTC)'), el('th', { class: 'num' }, 'Cases'), el('th', {}, 'Linked'), el('th', { class: 'num' }, 'Not linked'))),
    el('tbody', {}, rows)));
}

// ------------------------------------------------------------------ incidents

function renderIncidents() {
  const host = $('incidents');
  if (!state.incidents.length) {
    host.replaceChildren(el('p', { class: 'muted' }, 'No incidents yet. Replay the dataset to start.'));
    return;
  }
  host.replaceChildren(...state.incidents.map((inc) => el('button', {
    class: 'incident' + (inc.incidentId === state.selected ? ' selected' : ''),
    onclick: () => { state.selected = inc.incidentId; refresh(); },
  },
  el('div', {}, el('b', {}, inc.title), ' ', el('span', { class: 'pill ' + inc.status }, inc.status)),
  el('div', { class: 'meta' }, `${inc.incidentId} · first case ${hhmm(inc.firstSeen)} · detected ${hhmm(inc.detectedAt)} (${inc.detector})`),
  el('div', { class: 'meta' }, `${inc.suggested} awaiting review · ${inc.confirmed} confirmed · ${inc.rejected} rejected`))));
}

function reasonList(reasons) {
  return el('ul', { class: 'reasons' }, reasons.map((r) => el('li', {}, el('b', {}, r.kind.replace('_', ' ').toLowerCase()), ': ' + r.detail)));
}

async function renderDetail() {
  const host = $('detail');
  if (!state.selected) return;
  const d = await api('GET', '/incidents/' + encodeURIComponent(state.selected));
  const open = d.status === 'OPEN';
  const pending = d.links.filter((l) => l.status === 'SUGGESTED');
  const head = el('div', { class: 'detail-head' },
    el('div', {}, el('b', {}, d.title), ' ', el('span', { class: 'pill ' + d.status }, d.status),
      el('div', { class: 'muted' }, `${d.incidentId} · ${d.links.length} suggested cases · window ${hhmm(d.firstSeen)}–${hhmm(d.lastSeen)} UTC`
        + (d.resolvedAt ? ` · resolved by ${d.resolvedBy}` : ''))),
    el('div', { class: 'actions' },
      el('button', { disabled: !pending.length, onclick: () => act(async () => {
        for (const l of pending) await api('POST', `/incidents/${encodeURIComponent(d.incidentId)}/links/${encodeURIComponent(l.caseId)}/confirm`, { agent: agent() });
        banner(`Confirmed ${pending.length} links as ${agent()}.`, true);
      }) }, `Confirm all ${pending.length} awaiting review`),
      el('button', { class: 'primary', disabled: !open, onclick: () => act(async () => {
        const r = await api('POST', `/incidents/${encodeURIComponent(d.incidentId)}/resolve`, { agent: agent() });
        banner(`Resolved ${r.incidentId}. ${r.followUps.length} customers need a follow-up; ${r.pendingReview.length} cases still unreviewed.`, true);
      }) }, open ? 'Mark outage resolved' : 'Resolved')));

  const callouts = el('div', { class: 'callouts' },
    el('div', { class: 'callout' }, el('h3', {}, `Awaiting review (${d.pendingReview.length})`),
      el('div', { class: 'muted' }, d.pendingReview.join(', ') || 'None. Unreviewed cases never get an automatic follow-up.')),
    el('div', { class: 'callout' }, el('h3', {}, `Need individual attention (${d.needsIndividualAttention.length})`),
      el('div', { class: 'muted' }, d.needsIndividualAttention.join(', ') || 'None rejected.')),
    el('div', { class: 'callout' }, el('h3', {}, `Follow-ups (${d.followUps.length})`),
      el('div', { class: 'muted' }, d.followUps.map((f) => `${f.customerId} (${f.status.toLowerCase()})`).join(', ') || 'Created when the incident is resolved.')));

  const rows = d.links.map((l) => {
    const c = l.case || {};
    const decided = l.status !== 'SUGGESTED';
    const path = `/incidents/${encodeURIComponent(d.incidentId)}/links/${encodeURIComponent(l.caseId)}`;
    return el('tr', {},
      el('td', {}, el('b', {}, l.caseId), el('div', { class: 'muted' }, hhmm(c.createdAt) + ' · ' + (c.channel || ''))),
      el('td', {}, l.customerId),
      el('td', {}, c.subject || '', el('div', { class: 'muted' }, (c.errorCode || 'no error code') + ' · ' + (c.product || ''))),
      el('td', { class: 'num' }, l.score.toFixed(2)),
      el('td', {}, reasonList(l.reasons)),
      el('td', {}, el('span', { class: 'pill ' + l.status }, l.status), l.decidedBy ? el('div', { class: 'muted' }, 'by ' + l.decidedBy) : null),
      el('td', {}, el('div', { class: 'actions' },
        el('button', { class: 'small', disabled: decided, onclick: () => act(() => api('POST', path + '/confirm', { agent: agent() })) }, 'Confirm'),
        el('button', { class: 'small', disabled: decided, onclick: () => act(() => api('POST', path + '/reject', { agent: agent(), note: 'Different issue' })) }, 'Reject'))));
  });
  host.replaceChildren(head, callouts, el('div', { class: 'table-wrap' }, el('table', {},
    el('thead', {}, el('tr', {}, ['Case', 'Customer', 'Subject', 'Score', 'Why it was suggested', 'Status', ''].map((h, i) => el('th', { class: i === 3 ? 'num' : null }, h)))),
    el('tbody', {}, rows))));
}

// ------------------------------------------------------------------ follow-ups & evaluation

async function renderFollowUps() {
  const { followUps } = await api('GET', '/followups');
  const host = $('followups');
  if (!followUps.length) {
    host.replaceChildren(el('p', { class: 'muted' }, 'Follow-ups appear when an incident with confirmed links is resolved.'));
    return;
  }
  const open = followUps.filter((f) => f.status === 'OPEN').length;
  host.replaceChildren(el('p', {}, el('b', {}, open), ` of ${followUps.length} customers still need a response.`),
    el('div', { class: 'table-wrap' }, el('table', {},
      el('thead', {}, el('tr', {}, el('th', {}, 'Customer'), el('th', {}, 'Cases'), el('th', {}, 'Incident'), el('th', {}, 'Status'), el('th', {}, ''))),
      el('tbody', {}, followUps.map((f) => el('tr', {},
        el('td', {}, f.customerId), el('td', {}, f.caseIds.join(', ')), el('td', {}, f.incidentId),
        el('td', {}, el('span', { class: 'pill ' + f.status }, f.status), f.completedBy ? el('div', { class: 'muted' }, 'by ' + f.completedBy) : null),
        el('td', {}, el('button', { class: 'small', disabled: f.status === 'DONE',
          onclick: () => act(() => api('POST', `/followups/${encodeURIComponent(f.followUpId)}/complete`, { agent: agent() })) }, 'Mark responded'))))))));
}

async function renderEvaluation() {
  const ev = await api('GET', '/evaluation');
  const fmt = (v) => v === null || v === undefined ? 'n/a' : v;
  $('evaluation').replaceChildren(el('div', { class: 'table-wrap' }, el('table', {},
    el('thead', {}, el('tr', {}, ['Detector', 'Detected', 'Time to detect', 'Outage cases before detection', 'Recall', 'Precision', 'False-link rate', 'False incidents'].map((h, i) => el('th', { class: i > 1 ? 'num' : null }, h)))),
    el('tbody', {}, ev.detectors.map((m) => el('tr', {},
      el('td', {}, el('b', {}, m.detector)), el('td', {}, m.detected ? 'yes' : 'no'),
      el('td', { class: 'num' }, m.detectionLatencyMinutes === null ? 'n/a' : m.detectionLatencyMinutes + ' min'),
      el('td', { class: 'num' }, fmt(m.casesBeforeDetection)),
      el('td', { class: 'num' }, `${pct(m.recall)} (${m.truePositives}/${m.labelledPositives})`),
      el('td', { class: 'num' }, `${pct(m.precision)} (${m.truePositives}/${m.suggested})`),
      el('td', { class: 'num' }, `${pct(m.falseLinkRate)} (${m.falsePositives}/${m.suggested})`),
      el('td', { class: 'num' }, m.falseIncidents))))),
  el('p', { class: 'muted' }, 'Synthetic data; thresholds fixed in advance, not tuned on this set. The live console uses the hybrid detector.')));
}

// ------------------------------------------------------------------ main loop

async function refresh() {
  try {
    const [health, inc, tl] = await Promise.all([api('GET', '/health'), api('GET', '/incidents'), api('GET', '/timeline?bucketMinutes=5')]);
    $('health').textContent = `${health.events} events stored · detector: ${health.detector}`;
    state.incidents = inc.incidents;
    if (!state.selected && state.incidents.length) state.selected = state.incidents[0].incidentId;
    renderLegend();
    renderTimeline(tl);
    renderIncidents();
    await Promise.all([renderDetail(), renderFollowUps()]);
  } catch (e) {
    banner('Could not reach the CaseSignal service: ' + e.message, false);
  }
}

document.addEventListener('DOMContentLoaded', () => {
  $('replay').addEventListener('click', () => act(async () => {
    const r = await api('POST', '/replay', {});
    banner(`Replay: ${r.received} received, ${r.ingested} new, ${r.duplicates} duplicates, ${r.conflicts} conflicts · `
      + `${r.newIncidents} new incidents, ${r.newSuggestions} new link suggestions, ${r.newFollowUps} new follow-ups.`, true);
  }));
  $('tl-toggle').addEventListener('click', () => {
    state.showTable = !state.showTable;
    $('tl-table').hidden = !state.showTable;
    $('timeline').hidden = state.showTable;
    $('tl-toggle').textContent = state.showTable ? 'Show as chart' : 'Show as table';
  });
  refresh();
  renderEvaluation().catch((e) => banner(e.message, false));
});
