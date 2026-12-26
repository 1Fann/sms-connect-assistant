'use strict';
const $ = id => document.getElementById(id);
const slotButtons = Array.from(document.querySelectorAll('[data-slot]'));
let state, paired = false, waiting = false, loading = false, checking = false;
let timer, toastTimer, selected, editTarget, deleteTarget, downloadTarget, rotating;
let selectedSlot = 0, connectionFailures = 0;
try { selectedSlot = Number(localStorage.getItem('esim-slot')) || 0; } catch {}
if (![1, 2].includes(selectedSlot)) selectedSlot = 0;

async function request(path, body, retry = true) {
  const response = await fetch('/esim/api/' + path, {
    credentials: 'same-origin', cache: 'no-store', signal: AbortSignal.timeout(15000),
    method: body === undefined ? 'GET' : 'POST',
    ...(body === undefined ? {} : { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
  });
  if (response.status === 401 && retry && !['pair', 'pair/finish', 'refresh'].includes(path)) {
    rotating ||= request('refresh', {}, false).then(() => true).catch(() => false).finally(() => { rotating = null; });
    if (await rotating) return request(path, body, false);
  }
  const value = await response.json().catch(() => ({}));
  if (!response.ok) throw Object.assign(new Error(value.error || (response.status === 401 ? '请重新配对' : '操作未完成，请稍后检查')), { status: response.status });
  return value;
}
const titles = {
  idle: '等待读取', reading: '正在读取', switching: '正在切换', editing: '正在保存', downloading: '正在下载', deleting: '正在删除', ready: '已读取卡内配置', notifying: '正在处理回执',
  unknown: '需要核实', error: '读取或操作失败', disabled: '未授权', busy: '其他卡槽正在操作'
};
const busy = () => loading || Boolean(state?.busySlot) || ['reading', 'switching', 'editing', 'downloading', 'deleting', 'notifying', 'busy'].includes(state?.state);
function error(message = '', id = 'error') {
  const node = $(id);
  node.textContent = message;
  node.hidden = !message;
}
function toast(message) {
  clearTimeout(toastTimer);
  $('toast').textContent = message;
  $('toast').hidden = false;
  toastTimer = setTimeout(() => { $('toast').hidden = true; }, 1800);
}
function rememberSlot(slot) {
  selectedSlot = slot;
  try { localStorage.setItem('esim-slot', String(slot)); } catch {}
}
function showPair() {
  clearTimeout(timer);
  paired = false; state = undefined;
  $('startup').hidden = true; $('login').hidden = false; $('content').hidden = true;
  $('refresh').disabled = true;
}
function applyState(next) {
  state = next;
  if (next.slot && next.allowedSlots?.includes(next.slot)) rememberSlot(next.slot);
  render();
}
function node(tag, className, text) {
  const element = document.createElement(tag);
  if (className) element.className = className;
  if (text !== undefined) element.textContent = text;
  return element;
}
function button(text, className, callback, disabled) {
  const element = node('button', className, text);
  element.type = 'button';
  element.disabled = disabled;
  element.onclick = callback;
  return element;
}
async function copyValue(value, message) {
  try {
    await navigator.clipboard.writeText(value);
    toast(message);
  } catch { toast('复制失败，请长按号码或 ICCID 复制'); }
}
function reference(card, profile) {
  return { slot: card.slot, card: card.card, revision: card.revision, profile: profile.id };
}
function dateStatus(iso) {
  const [year, month, day] = iso.split('-').map(Number);
  const now = new Date();
  const today = Date.UTC(now.getFullYear(), now.getMonth(), now.getDate());
  const days = Math.round((Date.UTC(year, month - 1, day) - today) / 86400000);
  if (days < 0) return { label: '已过期', tone: 'expired' };
  if (days === 0) return { label: '今天到期', tone: 'soon' };
  return { label: '剩余 ' + days + ' 天', tone: days <= 7 ? 'soon' : 'valid' };
}
function profileMetadata(profile) {
  const labels = Array.isArray(profile.labels) ? profile.labels : [];
  const dates = Array.isArray(profile.dates) ? profile.dates : [];
  if (!labels.length && !dates.length) return null;
  const meta = node('div', 'profile-meta');
  if (labels.length) {
    const group = node('ul', 'profile-tags');
    group.setAttribute('aria-label', '标签');
    for (const label of labels) group.append(node('li', 'profile-tag', label));
    meta.append(group);
  }
  if (dates.length) {
    const schedule = node('ul', 'profile-dates');
    schedule.setAttribute('aria-label', '有效期');
    for (const tag of dates) {
      if (!/^\d{4}-\d{2}-\d{2}$/.test(tag.date)) continue;
      const row = node('li', 'profile-date');
      const icon = node('span', 'calendar-icon');
      icon.setAttribute('aria-hidden', 'true');
      const info = node('div', 'date-info');
      const value = node('time', 'date-value', tag.date.replaceAll('-', '.'));
      value.dateTime = tag.date;
      info.append(node('span', 'date-label', '到期日期'), value);
      if (tag.note) info.append(node('span', 'date-note', tag.note));
      const status = dateStatus(tag.date);
      row.append(icon, info, node('span', 'date-badge ' + status.tone, status.label));
      schedule.append(row);
    }
    if (schedule.childElementCount) meta.append(schedule);
  }
  return meta;
}
function profileCard(card, profile) {
  const item = node('article', 'profile' + (profile.enabled ? ' is-active' : ''));
  const header = node('div', 'profile-head');
  const symbol = node('span', 'profile-symbol');
  symbol.setAttribute('aria-hidden', 'true');
  symbol.append(node('span', 'chip'));
  const identity = node('div', 'profile-identity');
  identity.append(node('div', 'profile-name', profile.name));
  if (profile.provider && profile.provider !== profile.name) identity.append(node('p', 'profile-provider', profile.provider));
  const badge = node('span', 'profile-badge', profile.enabled ? '已启用' : '未启用');
  header.append(symbol, identity, badge);
  const number = profile.manualNumber ?? profile.systemNumber;
  const numberText = number || (profile.manualNumber === '' ? '号码已隐藏' : '未登记手机号');
  const phone = node('div', 'profile-number' + (!number ? ' missing' : ''), numberText);
  const numberRow = node('div', 'number-row');
  numberRow.append(phone);
  if (number) { const copy = button('复制', 'inline-copy', () => copyValue(number, '号码已复制'), false); copy.setAttribute('aria-label', '复制号码'); numberRow.append(copy); }
  const data = node('div', 'profile-data');
  data.append(node('span', 'data-label', 'ICCID'), node('span', 'data-value', profile.iccid || '末四位 ' + profile.last4));
  if (profile.iccid) { const copy = button('复制', 'inline-copy', () => copyValue(profile.iccid, 'ICCID 已复制'), false); copy.setAttribute('aria-label', '复制 ICCID'); data.append(copy); }
  const actions = node('div', 'profile-actions');
  const cannotEdit = busy() || state.state !== 'ready';
  actions.append(button('编辑号码', 'profile-action', () => {
    editTarget = reference(card, profile);
    $('numberProfile').textContent = '卡槽 ' + card.slot + ' · ' + profile.name;
    $('numberInput').value = number || '';
    $('numberSystem').hidden = profile.manualNumber == null;
    error('', 'numberError');
    $('numberDialog').showModal();
  }, cannotEdit));
  if (!profile.enabled) actions.append(button(profile.switchable ? '启用' : '不可切换', 'profile-action switch', () => {
    selected = reference(card, profile);
    $('confirmText').textContent = '卡槽 ' + card.slot + ' · ' + profile.name;
    $('confirmNumber').textContent = [number, profile.iccid ? 'ICCID ' + profile.iccid : null].filter(Boolean).join(' · ');
    $('confirm').showModal();
  }, cannotEdit || !profile.switchable));
  if (!profile.enabled && profile.switchable && state.provisioning) {
    actions.append(button('删除', 'profile-action danger-link', () => {
      deleteTarget = reference(card, profile);
      $('deleteProfile').textContent = '卡槽 ' + card.slot + ' · ' + profile.name;
      $('deleteIccid').textContent = 'ICCID ' + profile.iccid;
      $('deleteAck').checked = false;
      $('deleteApply').disabled = true;
      $('deleteDialog').showModal();
    }, cannotEdit));
  }
  item.append(header);
  const meta = profileMetadata(profile);
  if (meta) item.append(meta);
  item.append(numberRow);
  if (number) item.append(node('p', 'source-label', profile.manualNumber ? '号码备注' : profile.systemNumberCurrent ? '系统号码' : '上次系统号码'));
  item.append(data);
  if (state.provisioning) {
    const organize = node('div', 'metadata-actions');
    organize.append(
      button('重命名', 'profile-action', () => openMetadata(card, profile, 'name'), cannotEdit),
      button('管理标签', 'profile-action', () => openMetadata(card, profile, 'tags'), cannotEdit)
    );
    item.append(organize);
  }
  item.append(actions);
  return item;
}
const slotLabels = {
  absent: '未插卡', fault: '卡片异常', locked: '需要解锁', loading: '初始化中', occupied: '读卡器占用'
};
const networkLabels = {
  registered: '已启用 · 已注册网络', roaming: '已启用 · 漫游网络',
  noService: '已启用 · 暂无服务', emergency: '已启用 · 仅限紧急呼叫',
  powerOff: '已启用 · 蜂窝网络已关闭', absent: '卡片已移除，请重新读取',
  locked: 'SIM 卡需要解锁', fault: 'SIM 卡异常', inactive: '没有启用的配置',
  unverified: '已读卡 · 无法核实网络状态', registering: 'SIM 正在初始化',
  mismatch: '安卓识别的线路与当前配置不一致'
};
function render() {
  if (!state) return;
  paired = true;
  $('startup').hidden = true; $('login').hidden = true; $('content').hidden = false;
  const allowed = state.allowedSlots || [];
  const isBusy = busy();
  for (const el of slotButtons) {
    const slot = Number(el.dataset.slot);
    const permitted = allowed.includes(slot);
    el.setAttribute('aria-pressed', String(slot === state.slot));
    el.disabled = !permitted || isBusy;
    $('slot' + slot + 'Hint').textContent = !permitted ? '未授权' :
      state.busySlot === slot ? '操作中' : slotLabels[state.slots?.[slot]] ||
      (slot === state.slot ? state.card ? 'eSIM · 当前查看' : '当前查看' : '点按读取');
  }
  const live = state.state === 'ready' && state.card && state.network;
  const warning = live && !['registered', 'roaming', 'inactive'].includes(live);
  $('connection').dataset.state = state.checkingNetwork ? 'pending' : warning ? 'warning' : state.state;
  $('stateTitle').textContent = state.checkingNetwork ? '已启用 · 正在核对网络注册' :
    networkLabels[live] || titles[state.state] || '状态未知';
  const help = live === 'mismatch' && !state.checkingNetwork ? '请重新读取卡片，核对安卓当前线路。' :
    live === 'unverified' ? '请确认读卡助手已更新至 1.5。' :
    live === 'noService' && !state.checkingNetwork ? '请在安卓检查信号与运营商注册状态。' : '';
  $('stateMessage').textContent = [state.message, help].filter(Boolean).join(' · ');
  $('refresh').disabled = isBusy || !allowed.includes(state.slot);
  $('refresh').classList.toggle('spinning', isBusy);
  $('logout').disabled = isBusy;
  const card = state.card;
  $('card').hidden = !card;
  $('review').hidden = !card || !state.review;
  $('receipt').hidden = !card || !state.receipts;
  $('receipt').textContent = '处理运营商回执（' + Math.min(state.receipts || 0, 3) + ' / ' + (state.receipts || 0) + ' 条）';
  $('receipt').disabled = $('review').disabled = isBusy;
  $('download').hidden = !state.provisioning;
  $('download').disabled = isBusy || state.state !== 'ready';
  $('empty').hidden = Boolean(card);
  $('read').disabled = isBusy || !allowed.includes(state.slot);
  $('read').textContent = state.state === 'error' || state.state === 'unknown' ? '重新读取' : '读取卡内配置';
  $('read').hidden = !allowed.includes(state.slot);
  $('emptyTitle').textContent = titles[state.state] || '等待读取';
  $('emptyMessage').textContent = state.state === 'error' || state.state === 'disabled' || state.state === 'unknown'
    ? state.message || '' : state.state === 'idle' ? '读取所选卡槽中的 eSIM 配置。' : '';
  $('activeProfiles').replaceChildren();
  $('profiles').replaceChildren();
  if (!card) return;
  const active = card.profiles.filter(profile => profile.enabled);
  const other = card.profiles.filter(profile => !profile.enabled);
  $('activeCount').textContent = active.length + ' 个';
  $('count').textContent = other.length + ' 个';
  for (const profile of active) $('activeProfiles').append(profileCard(card, profile));
  for (const profile of other) $('profiles').append(profileCard(card, profile));
  if (!active.length) $('activeProfiles').append(node('p', 'empty-card', '当前没有启用的配置'));
  if (!other.length) $('profiles').append(node('p', 'empty-card', '没有其他配置'));
}
function poll() {
  clearTimeout(timer);
  if (paired && !document.hidden && (busy() || state?.checkingNetwork)) {
    timer = setTimeout(() => update(false), busy() ? 1800 : 4000);
  }
}
async function update(autoRead = false) {
  if (loading || checking) return;
  checking = true;
  let shouldRead = false;
  try {
    let next = await request('status' + (selectedSlot ? '?slot=' + selectedSlot : ''));
    if (next.allowedSlots?.length && !next.allowedSlots.includes(next.slot)) {
      next = await request('status');
    }
    connectionFailures = 0;
    shouldRead = autoRead && !next.busySlot && next.allowedSlots?.includes(next.slot) &&
      ['idle', 'ready', 'error', 'unknown'].includes(next.state) && !next.fresh &&
      !(next.checkingNetwork && next.network !== 'mismatch');
    // Never flash a previous card while a fresh read is being scheduled.
    applyState(shouldRead ? { ...next, state: 'idle', message: '正在核对卡片', card: null, provisioning: false } : next);
    error();
    poll();
  } catch (e) {
    if (e.status === 401) showPair();
    else {
      $('startup').hidden = true;
      if (paired && state) { state = { ...state, state: 'unknown', card: null, busySlot: null, checkingNetwork: false, provisioning: false }; render(); }
      else $('refresh').disabled = false;
      error('连接中断，请刷新重试。');
      // A sleeping gateway must not keep a foreground page polling indefinitely.
      if (paired && !document.hidden && ++connectionFailures <= 3) timer = setTimeout(() => update(false), 5000);
    }
  } finally { checking = false; }
  if (shouldRead) await readSlot();
}
async function action(path, body) {
  if (busy() || checking) return;
  loading = true;
  clearTimeout(timer);
  error();
  if (state && paired) render();
  let succeeded = false;
  try {
    state = await request(path, body);
    succeeded = true;
  } catch (e) {
    error(e.message);
    if (e.status === 401) showPair();
    else if (paired && state) {
      // A lost response might still have initiated a switch. Require a fresh server state.
      state = { ...state, state: 'unknown', card: null, busySlot: null, checkingNetwork: false, provisioning: false };
    }
  } finally { loading = false; }
  if (paired) { render(); poll(); }
  if (!succeeded && paired) {
    const message = $('error').textContent;
    await update(false);
    if (message) error(message);
  }
}
async function readSlot() {
  if (!selectedSlot || !state?.allowedSlots?.includes(selectedSlot)) return;
  await action('read', { slot: selectedSlot });
}
for (const el of slotButtons) {
  el.onclick = async () => {
    if (busy() || checking || el.disabled) return;
    const slot = Number(el.dataset.slot);
    if (slot === selectedSlot) return readSlot();
    rememberSlot(slot);
    state = { ...state, slot, state: 'idle', message: '请选择读取配置', card: null };
    render();
    await readSlot();
  };
}
$('read').onclick = readSlot;
$('refresh').onclick = () => paired ? readSlot() : update(true);
for (const name of ['review', 'receipt']) {
  $(name).onclick = () => {
    const card = state?.card;
    if (!card || checking || busy()) return;
    if (name === 'review' && !window.confirm('确认已核对卡内配置？将结束上次操作的核对，不会重新写卡。')) return;
    void action(name, { slot: card.slot, card: card.card, revision: card.revision, confirm: name });
  };
}
$('cancel').onclick = () => $('confirm').close();
$('confirm').addEventListener('close', () => { selected = undefined; });
$('apply').onclick = () => {
  const target = selected;
  $('confirm').close();
  if (target) void action('switch', target);
};
$('numberCancel').onclick = () => $('numberDialog').close();
$('numberForm').onsubmit = event => {
  event.preventDefault();
  const number = $('numberInput').value.trim();
  void saveNumber({ number }, number ? '号码已保存' : '号码已隐藏');
};
$('numberSystem').onclick = () => void saveNumber({ mode: 'system' }, '已恢复使用系统号码');
async function saveNumber(change, message) {
  if (!editTarget || busy() || checking) return;
  const target = editTarget;
  loading = true; $('numberSave').disabled = true; $('numberSystem').disabled = true;
  error('', 'numberError');
  try {
    state = await request('number', { ...target, ...change });
    $('numberDialog').close();
    editTarget = undefined;
    toast(message);
  } catch (e) {
    error(e.message, 'numberError');
    if (e.status === 401) { $('numberDialog').close(); showPair(); }
  } finally {
    loading = false; $('numberSave').disabled = false; $('numberSystem').disabled = false;
    if (paired) render();
  }
}
$('logout').onclick = async () => {
  if (busy()) return;
  try { await request('logout', {}); showPair(); } catch (e) { error(e.message); }
};
$('pair').onsubmit = async event => {
  event.preventDefault();
  if (waiting) return;
  waiting = true; error();
  const submit = $('pair').querySelector('button');
  submit.disabled = true;
  try {
    await request('pair', { code: $('code').value.trim().toLowerCase() });
    submit.textContent = '等待安卓确认…';
    for (let i = 0; i < 80; i++) {
      await new Promise(resolve => setTimeout(resolve, 2000));
      if ((await request('pair/finish', {})).status === 'ok') { await update(true); return; }
    }
    throw new Error('配对已超时，请重新生成配对码');
  } catch (e) { error(e.message); }
  finally { waiting = false; submit.disabled = false; submit.textContent = '请求配对'; }
};
$('deleteCancel').onclick = () => $('deleteDialog').close();
$('deleteDialog').addEventListener('close', () => { deleteTarget = undefined; });
$('deleteAck').onchange = () => { $('deleteApply').disabled = !$('deleteAck').checked; };
$('deleteApply').onclick = () => {
  const target = deleteTarget;
  if (!target || !$('deleteAck').checked) return;
  $('deleteDialog').close();
  void action('delete', { ...target, confirm: 'delete' });
};
function resetDownload() {
  downloadTarget = undefined;
  $('downloadForm').reset();
  error('', 'downloadError');
}
$('download').onclick = () => {
  if (busy() || checking || !state?.card || !state.provisioning) return;
  resetDownload();
  const card = state.card;
  downloadTarget = { slot: card.slot, card: card.card, revision: card.revision };
  $('downloadSlot').textContent = '安装到安卓主设备 · 卡槽 ' + card.slot;
  $('downloadDialog').showModal();
};
$('downloadCancel').onclick = () => $('downloadDialog').close();
$('downloadDialog').addEventListener('close', resetDownload);
let qrDecoder;
function loadQrDecoder() {
  return qrDecoder ||= new Promise((resolve, reject) => {
    const script = document.createElement('script');
    script.src = '/esim/jsqr.js';
    script.onload = () => typeof window.jsQR === 'function' ? resolve(window.jsQR) : reject(new Error());
    script.onerror = reject;
    document.head.append(script);
  }).catch(err => { qrDecoder = undefined; throw err; });
}
async function qrFromPhoto(file) {
  const decode = await loadQrDecoder();
  const url = await new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result);
    reader.onerror = reject;
    reader.readAsDataURL(file);
  });
  const image = new Image();
  image.src = url;
  await image.decode();
  const canvas = document.createElement('canvas');
  const scale = Math.min(1, 2200 / Math.max(image.naturalWidth, image.naturalHeight));
  canvas.width = Math.max(1, Math.round(image.naturalWidth * scale));
  canvas.height = Math.max(1, Math.round(image.naturalHeight * scale));
  const ctx = canvas.getContext('2d', { willReadFrequently: true });
  ctx.drawImage(image, 0, 0, canvas.width, canvas.height);
  return decode(ctx.getImageData(0, 0, canvas.width, canvas.height).data, canvas.width, canvas.height)?.data;
}
$('qrImage').onchange = async () => {
  const file = $('qrImage').files[0];
  if (!file) return;
  const target = downloadTarget;
  $('downloadApply').disabled = true;
  error('', 'downloadError');
  try {
    if (file.size > 16 * 1024 * 1024) throw new Error();
    const code = await qrFromPhoto(file);
    if (!code || !/^(?:LPA:)?1\$/i.test(code.trim())) throw new Error();
    if (target === downloadTarget) $('activationCode').value = code.trim();
  } catch {
    if (target === downloadTarget) error('没有识别到 eSIM 激活二维码，请换一张清晰图片或直接粘贴激活码。', 'downloadError');
  } finally { $('downloadApply').disabled = false; $('qrImage').value = ''; }
};
$('downloadForm').onsubmit = event => {
  event.preventDefault();
  if (!downloadTarget || busy() || checking) return;
  const activationCode = $('activationCode').value.trim();
  if (!/^(?:LPA:)?1\$[^$]+\$/i.test(activationCode)) {
    error('请输入完整的运营商激活码。', 'downloadError');
    return;
  }
  const payload = { ...downloadTarget, activationCode, confirmationCode: $('confirmationCode').value.trim() };
  $('downloadDialog').close();
  resetDownload();
  void action('download', payload);
};
let metadataEdit;
function addTagRow(kind, value = '', note = '') {
  const row = node('div', 'tag-editor-row');
  row.dataset.kind = kind;
  const fields = node('div', 'tag-editor-fields');
  const field = node('input', 'tag-editor-input');
  field.type = kind === 'label' ? 'text' : 'date';
  field.setAttribute('aria-label', kind === 'label' ? '文字标签' : '到期日期');
  field.value = value;
  if (kind === 'label') {
    field.placeholder = '标签名称';
    field.maxLength = 64;
  } else {
    field.min = '2000-01-01';
    field.max = '2100-12-31';
  }
  field.required = true;
  fields.append(field);
  if (kind === 'date') {
    const caption = node('input', 'tag-note-input');
    caption.setAttribute('aria-label', '日期备注');
    caption.placeholder = '日期备注（可选）';
    caption.maxLength = 64;
    caption.value = note;
    fields.append(caption);
  }
  const remove = button('−', 'close-button remove-tag', () => row.remove(), false);
  remove.setAttribute('aria-label', kind === 'label' ? '移除文字标签' : '移除日期标签');
  row.append(fields, remove);
  $('tagRows').append(row);
  return field;
}
function openMetadata(card, profile, kind) {
  metadataEdit = { ...reference(card, profile), kind };
  const rename = kind === 'name';
  $('metadataTitle').textContent = rename ? '重命名' : '管理标签';
  $('metadataProfile').textContent = '卡槽 ' + card.slot + ' · ' + profile.name;
  $('nicknameFields').hidden = !rename;
  $('tagFields').hidden = rename;
  $('nicknameInput').value = profile.nickname || '';
  $('tagRows').replaceChildren();
  if (!rename) {
    for (const label of profile.labels || []) addTagRow('label', label);
    for (const tag of profile.dates || []) addTagRow('date', tag.date, tag.note);
  }
  error('', 'metadataError');
  $('metadataDialog').showModal();
}
$('addLabel').onclick = () => addTagRow('label').focus();
$('addDate').onclick = () => addTagRow('date').focus();
$('metadataCancel').onclick = () => $('metadataDialog').close();
$('metadataForm').onsubmit = async event => {
  event.preventDefault();
  if (!metadataEdit || busy() || checking) return;
  const payload = { ...metadataEdit };
  if (payload.kind === 'name') {
    payload.name = $('nicknameInput').value.trim();
  } else {
    payload.labels = Array.from($('tagRows').querySelectorAll('[data-kind=label] input'), field => field.value.trim());
    payload.dates = Array.from($('tagRows').querySelectorAll('[data-kind=date]'), row => {
      const [date, note] = row.querySelectorAll('input');
      return { date: date.value, note: note.value.trim() };
    });
  }
  loading = true;
  $('metadataSave').disabled = true;
  error('', 'metadataError');
  clearTimeout(timer);
  try {
    state = await request('metadata', payload);
    $('metadataDialog').close();
  } catch (e) {
    if (e.status === 401) { $('metadataDialog').close(); showPair(); }
    else error(e.message, 'metadataError');
  } finally {
    loading = false;
    $('metadataSave').disabled = false;
    if (paired) { render(); poll(); }
  }
};
// Coalesce iOS pageshow + visibilitychange. Never dismiss a draft or retry a write on resume.
let resumeTimer;
function resume() {
  clearTimeout(resumeTimer);
  if (document.hidden || waiting || !paired) return;
  if (!loading && !checking && !busy() && !document.querySelector('dialog[open]')) {
    $('card').hidden = true;
    $('stateTitle').textContent = '正在核对卡片';
    $('stateMessage').textContent = '';
    $('connection').dataset.state = 'pending';
  }
  resumeTimer = setTimeout(() => {
    if (document.hidden || waiting || !paired) return;
    if (loading || checking) { resume(); return; }
    const editing = Boolean(document.querySelector('dialog[open]'));
    void update(!editing && !busy());
  }, 200);
}
window.addEventListener('pageshow', event => { if (event.persisted) resume(); });
document.addEventListener('visibilitychange', () => {
  if (document.hidden) {
    clearTimeout(timer);
    clearTimeout(resumeTimer);
  } else resume();
});
void update(true);
