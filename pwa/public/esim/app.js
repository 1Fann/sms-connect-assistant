'use strict';
const $ = id => document.getElementById(id);
const slotButtons = Array.from(document.querySelectorAll('[data-slot]'));
let state, paired = false, waiting = false, loading = false, checking = false;
let timer, toastTimer, selected, editTarget, deleteTarget, downloadTarget, rotating;
let selectedSlot = 0;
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
  idle: '等待读取', reading: '正在读取', switching: '正在切换', downloading: '正在下载', deleting: '正在删除', ready: 'eSIM 已连接',
  unknown: '需要核实', error: '读取或操作失败', disabled: '未授权', busy: '其他卡槽正在操作'
};
const busy = () => loading || Boolean(state?.busySlot) || ['reading', 'switching', 'downloading', 'deleting', 'busy'].includes(state?.state);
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
  const number = profile.manualNumber || profile.systemNumber;
  const phone = node('div', 'profile-number' + (!number ? ' missing' : ''), number || '未登记手机号');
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
  item.append(header, numberRow);
  if (number) item.append(node('p', 'source-label', profile.manualNumber ? '号码备注' : profile.systemNumberCurrent ? '系统号码' : '上次系统号码'));
  item.append(data, actions);
  return item;
}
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
      state.busySlot === slot ? '操作中' : slot === state.slot ? '当前查看' : '点按读取';
  }
  $('connection').dataset.state = state.state;
  $('stateTitle').textContent = titles[state.state] || '状态未知';
  $('stateMessage').textContent = state.message || '';
  $('refresh').disabled = isBusy || !allowed.includes(state.slot);
  $('refresh').classList.toggle('spinning', isBusy);
  $('logout').disabled = isBusy;
  const card = state.card;
  $('card').hidden = !card;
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
  if (paired && !document.hidden && busy()) {
    timer = setTimeout(() => update(false), 1800);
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
    applyState(next);
    error();
    shouldRead = autoRead && !busy() && next.allowedSlots?.includes(next.slot) && ['idle', 'ready'].includes(next.state);
    poll();
  } catch (e) {
    if (e.status === 401) showPair();
    else {
      $('startup').hidden = true;
      if (paired && state) { state = { ...state, state: 'unknown', card: null, busySlot: null }; render(); }
      else $('refresh').disabled = false;
      error('连接中断，请刷新重试。');
      if (paired && !document.hidden) timer = setTimeout(() => update(false), 5000);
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
      state = { ...state, state: 'unknown', card: null, busySlot: null };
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
    if (slot === selectedSlot) return;
    rememberSlot(slot);
    state = { ...state, slot, state: 'idle', message: '请选择读取配置', card: null };
    render();
    await readSlot();
  };
}
$('read').onclick = readSlot;
$('refresh').onclick = () => paired ? readSlot() : update(true);
$('cancel').onclick = () => $('confirm').close();
$('confirm').addEventListener('close', () => { selected = undefined; });
$('apply').onclick = () => {
  const target = selected;
  $('confirm').close();
  if (target) void action('switch', target);
};
$('numberCancel').onclick = () => $('numberDialog').close();
$('numberForm').onsubmit = async event => {
  event.preventDefault();
  if (!editTarget || busy() || checking) return;
  const target = editTarget;
  loading = true; $('numberSave').disabled = true; error('', 'numberError');
  try {
    state = await request('number', { ...target, number: $('numberInput').value.trim() });
    $('numberDialog').close();
    editTarget = undefined;
    toast('号码已保存');
  } catch (e) {
    error(e.message, 'numberError');
    if (e.status === 401) { $('numberDialog').close(); showPair(); }
  } finally {
    loading = false; $('numberSave').disabled = false;
    if (paired) render();
  }
};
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
  $('downloadSlot').textContent = '安装到红米 · 卡槽 ' + card.slot;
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
window.addEventListener('pageshow', event => { if (event.persisted && !waiting) void update(false); });
document.addEventListener('visibilitychange', () => {
  if (document.hidden) clearTimeout(timer);
  else if (!waiting) void update(false);
});
void update(true);

