'use strict';
const $ = (s, from = document) => from.querySelector(s);
const PAGES = ['uebersicht', 'clients', 'server'];
let csrf = null;      // null = not logged in
let page = '';
let timer = 0;
let last = null;      // previous counters, for the rates
let wasBusy = false;  // an update ran at the last look

// ---- helpers ----

function el(tag, props = {}, ...kids) {
  const e = Object.assign(document.createElement(tag), props);
  e.append(...kids);
  return e;
}

async function api(path, body) {
  const o = { headers: {}, signal: AbortSignal.timeout(25000) };
  if (body) {
    o.method = 'POST';
    o.headers = { 'Content-Type': 'application/json', 'X-CSRF': csrf || '' };
    o.body = JSON.stringify(body);
  }
  let r, v;
  try {
    r = await fetch('/api/' + path, o);
    v = await r.json();
  } catch {
    throw Object.assign(new Error('Die WebUI antwortet nicht. Läuft sie, und bist du im selben Netz?'), { offline: true });
  }
  if (r.status === 401 && csrf) showLogin('Bitte melde dich neu an.');
  if (!r.ok) throw Object.assign(new Error(v.error || 'Fehler ' + r.status), { status: r.status });
  return v;
}

const num = (n, d) => n.toLocaleString('de-DE', { minimumFractionDigits: d, maximumFractionDigits: d });

function bytes(n) {
  const u = ['B', 'KB', 'MB', 'GB', 'TB', 'PB'];
  let i = 0;
  while (n >= 1000 && i < u.length - 1) { n /= 1000; i++; }
  return num(n, i && n < 100 ? 1 : 0) + ' ' + u[i];
}

function rate(perSec) {
  const m = perSec * 8 / 1e6;
  return m >= 1 ? num(m, m < 10 ? 1 : 0) + ' Mbit/s' : num(m * 1000, 0) + ' kbit/s';
}

function time(s) {
  s = Math.max(0, Math.floor(s));
  const d = Math.floor(s / 86400), h = Math.floor(s / 3600) % 24, m = Math.floor(s / 60) % 60;
  return d ? `${d} d ${h} h` : h ? `${h} h ${m} min` : m ? `${m} min` : `${s} s`;
}

function setText(e, t) { if (e.textContent !== t) e.textContent = t; }

// ---- login and pages ----

function showLogin(msg = '') {
  csrf = null;
  last = null;
  clearTimeout(timer);
  document.querySelectorAll('dialog[open]').forEach(d => d.close());
  $('#app').hidden = true;
  $('#login').hidden = false;
  $('#login .error').textContent = msg;
  $('#login [name=password]').focus();
}

function showApp(token) {
  csrf = token;
  page = '';
  $('#login').hidden = true;
  $('#app').hidden = false;
  route();
}

function route() {
  if (!csrf) return;
  const want = location.hash.slice(1);
  page = PAGES.includes(want) ? want : PAGES[0];
  for (const p of PAGES) $('#' + p).hidden = p !== page;
  document.querySelectorAll('nav a').forEach(a => {
    if (a.hash === '#' + page) a.setAttribute('aria-current', 'page'); else a.removeAttribute('aria-current');
  });
  setDown('');
  setNote('#note', '');
  scrollTo(0, 0);
  lockSettings(true);
  tick();
}

function setDown(t) {
  setText($('#down'), t);
  $('#down').hidden = !t;
}

// A change the running server does not know yet: old keys still open the tunnel.
const later = v => v.live ? '' : 'Der laufende Server hat die Änderung nicht übernommen. Sie gilt erst nach seinem Neustart, bis dahin kann ein gelöschter oder alter Schlüssel noch gehen.';
function setNote(where, t) {
  setText($(where), t);
  $(where).hidden = !t;
}

// One timer for everything that repeats; it rests while the page is hidden.
let turn = 0;
async function tick() {
  clearTimeout(timer);
  const me = ++turn;
  if (!csrf || document.hidden) return;
  let again = 2000;
  try {
    if (page === 'uebersicht') await loadOverview();
    if (page === 'clients') { await loadClients(); again = 5000; }
    if (page === 'server') {
      const busy = await loadUpdate();
      if (!filled) await loadServer();
      again = busy ? 1000 : 0;
    }
    if (me === turn) setDown('');
  } catch (e) {
    if (me === turn && csrf) setDown(e.message);
    last = null;
  }
  if (me === turn && csrf && again) timer = setTimeout(tick, again);
}

document.addEventListener('visibilitychange', () => { last = null; tick(); });
addEventListener('hashchange', route);

$('#login-form').addEventListener('submit', async e => {
  e.preventDefault();
  const f = e.target, b = $('button', f);
  b.disabled = true;
  $('.error', f).textContent = '';
  try {
    const v = await api('login', { password: f.password.value });
    f.reset();
    showApp(v.csrf);
  } catch (err) {
    $('.error', f).textContent = err.message;
    f.password.select();
  }
  b.disabled = false;
});

$('#logout').addEventListener('click', async () => {
  try { await api('logout', {}); } catch (e) { if (e.offline) return setDown(e.message); }
  showLogin();
});

// ---- overview ----

const STATES = { init: 'startet', validating: 'wird geprüft', active: 'aktiv', closing: 'endet', closed: 'beendet' };
const sharedName = 'Gemeinsamer Schlüssel';
const nameOf = u => u === '(global)' ? sharedName : u;
const rows = new Map();   // connection -> its elements

function facts(list) {
  return el('dl', { className: 'facts' }, ...list.map(([k, v]) => el('div', {}, el('dt', { textContent: k }), el('dd', { textContent: v }))));
}

function newRow() {
  const cell = () => el('span');
  const r = { name: cell(), ip: cell(), down: cell(), up: cell(), lines: cell(), more: el('div', { className: 'more', hidden: true }) };
  r.name.className = 'name';
  r.button = el('button', { className: 'row', type: 'button' }, r.name, r.ip, r.down, r.up, r.lines);
  r.button.setAttribute('aria-expanded', 'false');
  r.button.addEventListener('click', () => {
    r.more.hidden = !r.more.hidden;
    r.button.setAttribute('aria-expanded', String(!r.more.hidden));
    r.fill();
  });
  r.root = el('div', { className: 'item' }, r.button, r.more);
  return r;
}

function cellText(c, label, text) {
  if (!c.firstChild) c.append(el('small', { textContent: label }), el('span'));
  setText(c.lastChild, text);
}

async function loadOverview() {
  const v = await api('overview');
  const now = performance.now() / 1000;
  const counts = new Map();
  const count = (key, n) => {
    counts.set(key, n);
    const old = last && last.counts.get(key);
    return old === undefined || old === null || n < old ? null : (n - old) / (now - last.now);
  };
  const show = r => r === null ? '…' : rate(r);
  const s = v.stats;
  setText($('#t-clients'), String(s.n_clients));
  // stats count from the TUN device: tx = out of the tunnel, so from the clients
  setText($('#t-down'), show(count('down', v.clients.reduce((a, c) => a + c.bytes_tx, 0))));
  setText($('#t-up'), show(count('up', v.clients.reduce((a, c) => a + c.bytes_rx, 0))));
  setText($('#t-uptime'), time(s.uptime_sec));
  $('#nobody').hidden = v.clients.length > 0;

  const seen = new Set();
  const list = [...v.clients].sort((a, b) => nameOf(a.user).localeCompare(nameOf(b.user), 'de') || a.vpn_ip.localeCompare(b.vpn_ip));
  for (const c of list) {
    const id = c.user + ' ' + c.vpn_ip;
    seen.add(id);
    if (!rows.has(id)) rows.set(id, newRow());
    const r = rows.get(id);
    setText(r.name, nameOf(c.user));
    cellText(r.ip, 'Im Tunnel', c.vpn_ip);
    cellText(r.down, 'Zum Client', show(count(id + ' d', c.bytes_tx)));
    cellText(r.up, 'Vom Client', show(count(id + ' u', c.bytes_rx)));
    const active = c.paths.filter(p => p.state_label === 'active').length;
    cellText(r.lines, 'Leitungen', active === c.paths.length ? String(active) : `${active} von ${c.paths.length}`);
    const perPath = c.paths.map(p => [count(`${id} ${p.path_id} d`, p.bytes_tx), count(`${id} ${p.path_id} u`, p.bytes_rx)]);
    r.fill = () => {
      if (r.more.hidden) return;
      r.more.replaceChildren(
        facts([['Verbunden seit', time(c.connected_sec)], ['Zum Client gesamt', bytes(c.bytes_tx)], ['Vom Client gesamt', bytes(c.bytes_rx)],
          ['Von', c.endpoint], ...(c.vpn_ip6 ? [['IPv6 im Tunnel', c.vpn_ip6]] : []), ['Scheduler', c.scheduler]]),
        ...c.paths.map((p, i) => el('div', { className: 'path' },
          el('h3', { textContent: `Leitung ${p.path_id + 1}: ${STATES[p.state_label] || 'unbekannt'}` }),
          facts([['Zum Client', show(perPath[i][0])], ['Vom Client', show(perPath[i][1])], ['Ping', num(p.srtt_ms, 0) + ' ms'],
            ['Bester Ping', num(p.min_rtt_ms, 0) + ' ms'],
            ['Verlust', p.pkt_sent ? num(100 * p.pkt_lost / p.pkt_sent, 2) + ' %' : '–'],
            ['Zum Client gesamt', bytes(p.bytes_tx)], ['Vom Client gesamt', bytes(p.bytes_rx)]]))));
    };
    r.fill();
    if (!r.root.isConnected) $('#sessions').append(r.root);
  }
  for (const [id, r] of rows) if (!seen.has(id)) { r.root.remove(); rows.delete(id); }
  last = { now, counts };
}

// ---- clients ----

let shownUsers = '';
async function loadClients() {
  const [v, o] = await Promise.all([api('clients'), api('overview').catch(() => null)]);
  const online = new Map();
  for (const c of o ? o.clients : []) online.set(c.user, (online.get(c.user) || 0) + 1);
  const text = JSON.stringify([v, [...online], !!o]);
  if (text === shownUsers) return; // keeps the focus where it is
  shownUsers = text;
  const state = name => {
    const n = online.get(name);
    return !o ? '' : n ? el('span', { className: 'good', textContent: n > 1 ? `${n}× verbunden` : 'verbunden' }) : 'nicht verbunden';
  };
  const item = (name, info, buttons) => el('div', { className: 'item user' },
    el('div', {}, el('div', { className: 'name', textContent: name }), el('div', { className: 'hint' }, ...info)),
    el('div', { className: 'buttons' }, ...buttons));
  const button = (t, label, f, cls = '') => {
    const b = el('button', { textContent: t, className: cls });
    b.setAttribute('aria-label', `${t}: ${label}`);
    b.addEventListener('click', f);
    return b;
  };
  const list = v.users.map(u => item(u.name, [state(u.name), u.ip ? ` · feste Adresse ${u.ip}` : ''], [
    button('QR-Code', u.name, () => showLink(u.name)),
    button('Neuer Schlüssel', u.name, () => askRenew(u.name)),
    button('Löschen', u.name, () => askRemove(u.name), 'danger')]));
  if (v.shared_key) {
    list.push(item(sharedName, [state('(global)'), ' · steht im Server als „Key“, gilt für jedes Gerät damit'],
      [button('QR-Code', sharedName, () => showLink(null))]));
  }
  if (!list.length) list.push(el('p', { className: 'hint', textContent: 'Noch kein Client. Lege den ersten an.' }));
  $('#users').replaceChildren(...list);
}

function openDialog(d) {
  const e = $('.error', d);
  if (e) e.textContent = '';
  d.showModal();
}
document.querySelectorAll('dialog .close').forEach(b => b.addEventListener('click', () => b.closest('dialog').close()));

// The link is a key: gone from the page when the dialog closes.
$('#dlg-link').addEventListener('close', () => { $('#qr').replaceChildren(); $('#link').value = ''; });

async function showLink(name, note = '') {
  let v;
  try { v = await api('clients/link', { name }); } catch (e) { return setNote('#note', (note + ' Kein Link: ' + e.message).trim()); }
  setNote('#link-note', note);
  $('#dlg-link-t').textContent = name || sharedName;
  const box = $('#qr');
  box.replaceChildren();
  if (v.qr) {
    const ns = 'http://www.w3.org/2000/svg', svg = document.createElementNS(ns, 'svg'), p = document.createElementNS(ns, 'path');
    svg.setAttribute('viewBox', `-4 -4 ${v.qr.size + 8} ${v.qr.size + 8}`);
    svg.setAttribute('shape-rendering', 'crispEdges');
    svg.setAttribute('role', 'img');
    svg.setAttribute('aria-label', 'QR-Code');
    p.setAttribute('d', v.qr.path);
    svg.append(p);
    box.append(svg);
  }
  $('#link').value = v.link;
  $('#copy').textContent = 'Link kopieren';
  openDialog($('#dlg-link'));
}

$('#copy').addEventListener('click', async () => {
  const t = $('#link');
  let ok = true;
  try { await navigator.clipboard.writeText(t.value); } catch { t.select(); ok = document.execCommand('copy'); }
  $('#copy').textContent = ok ? 'Kopiert' : 'Bitte von Hand kopieren';
});

$('#add').addEventListener('click', () => { $('#dlg-add form').reset(); openDialog($('#dlg-add')); });
$('#dlg-add form').addEventListener('submit', async e => {
  e.preventDefault();
  const f = e.target, name = f.elements.name.value.trim(), b = $('.main', f);
  b.disabled = true;
  try {
    const v = await api('clients/add', { name, ip: f.elements.ip.value });
    $('#dlg-add').close();
    tick();
    await showLink(name, later(v));
  } catch (err) { $('.error', f).textContent = err.message; }
  b.disabled = false;
});
let onYes = null;
function ask(title, text, yes, f) {
  $('#dlg-ask-t').textContent = title;
  $('#ask-text').textContent = text;
  $('#ask-yes').textContent = yes;
  onYes = f;
  openDialog($('#dlg-ask'));
}
$('#dlg-ask form').addEventListener('submit', async e => {
  e.preventDefault();
  const b = $('#ask-yes');
  b.disabled = true;
  try { await onYes(); } catch (err) { $('#dlg-ask .error').textContent = err.message; }
  b.disabled = false;
});

function askRemove(name) {
  ask(`„${name}“ löschen?`, 'Das Gerät wird sofort getrennt und kommt mit seinem Link nicht mehr hinein.', 'Löschen', async () => {
    const v = await api('clients/remove', { name });
    $('#dlg-ask').close();
    setNote('#note', later(v));
    tick();
  });
}

function askRenew(name) {
  ask(`Neuer Schlüssel für „${name}“?`, 'Das Gerät wird sofort getrennt. Du musst den neuen Code danach dort einscannen.', 'Neuer Schlüssel', async () => {
    const v = await api('clients/renew', { name });
    $('#dlg-ask').close();
    await showLink(name, later(v));
  });
}

// ---- server ----

// The form holds the real values: filled once when the page opens, never over
// what somebody is typing, and locked until then.
let filled = false;
function lockSettings(on) {
  filled = !on;
  for (const e of $('#settings-form').elements) e.disabled = on;
}

async function loadServer() {
  const v = await api('server');
  setText($('#version'), v.version ? `mqvpn ${v.version}` : 'Version unbekannt');
  setText($('#webui-version'), v.webui ? `WebUI ${v.webui}` : '');
  $('#update-check').hidden = !v.update_enabled;
  $('#rollback').hidden = !v.rollback;
  if (filled) return;
  const f = $('#settings-form');
  f.link_host.value = v.link_host;
  f.allow_tunnel.checked = v.allow_tunnel;
  lockSettings(false);
}

// true while something runs
async function loadUpdate() {
  let u;
  try { u = (await api('update')).update; } catch (e) {
    if (!wasBusy || !csrf) throw e;
    setText($('#update-text'), 'Der Server startet neu, die Verbindung kommt gleich wieder …');
    return true;
  }
  const busy = u.phase !== '';
  const p = u.progress, a = u.available;
  $('#update-run').hidden = !busy;
  const bar = $('#update-bar');
  if (p && p.total && u.phase === 'loading') bar.value = p.done / p.total; else bar.removeAttribute('value');
  let line = '';
  if (p && u.phase === 'loading') {
    line = bytes(p.done) + (p.total ? ` von ${bytes(p.total)}` : '');
    if (p.rate > 0) line += ` · ${bytes(p.rate)}/s` + (p.total ? ` · noch ${time(Math.ceil((p.total - p.done) / p.rate))}` : '');
  }
  setText($('#update-progress'), line);
  setText($('#update-text'), {
    checking: 'Suche nach Updates …', loading: 'Update wird geladen …', installing: 'Wird eingebaut, der Server startet kurz neu …',
  }[u.phase] || u.note || (a ? `Version ${a.tag} ist da.` : ''));
  $('#update-text').classList.toggle('error', u.failed);
  for (const b of ['#update-check', '#update-start', '#rollback']) $(b).disabled = busy;
  $('#update-start').hidden = !a;
  if (a) setText($('#update-start'), `Auf ${a.tag} aktualisieren`);
  if (wasBusy && !busy && filled) loadServer().catch(() => {}); // the new version
  wasBusy = busy;
  return busy;
}

async function startUpdate(what) {
  await api('update/' + what, {});
  wasBusy = true;
  tick();
}
$('#update-check').addEventListener('click', () => startUpdate('check').catch(e => setDown(e.message)));
$('#update-start').addEventListener('click', () => ask('Jetzt aktualisieren?',
  'Der Server startet dabei neu, alle Verbindungen sind kurz weg. Die Geräte verbinden sich von selbst wieder.', 'Aktualisieren',
  async () => { await startUpdate('start'); $('#dlg-ask').close(); }));
$('#rollback').addEventListener('click', () => ask('Zurück zur vorigen Version?',
  'Der Server startet dabei neu, alle Verbindungen sind kurz weg.', 'Zurück',
  async () => { await startUpdate('rollback'); $('#dlg-ask').close(); }));

function result(f, text, bad) {
  const r = $('.result', f);
  r.textContent = text;
  r.classList.toggle('error', bad);
}
$('#settings-form').addEventListener('submit', async e => {
  e.preventDefault();
  const f = e.target;
  try {
    await api('settings', { link_host: f.link_host.value, allow_tunnel: f.allow_tunnel.checked });
    result(f, 'Gespeichert.', false);
  } catch (err) { result(f, err.message, true); }
});
$('#password-form').addEventListener('submit', async e => {
  e.preventDefault();
  const f = e.target;
  if (f.elements.new.value !== f.again.value) return result(f, 'Die beiden neuen Passwörter sind verschieden.', true);
  try {
    await api('password', { old: f.old.value, new: f.elements.new.value });
    f.reset();
    result(f, '', false);
    showLogin('Passwort geändert. Bitte melde dich neu an.');
  } catch (err) { result(f, err.message, true); }
});

// ---- start ----

api('session').then(v => showApp(v.csrf), () => showLogin());
