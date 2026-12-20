'use strict';
const $ = id => document.getElementById(id);
const { createState, acceptEvent, isTerminal } = window.FlowTrailState;
let selectedId = null;
let savedDefinition = '';
let active = null;
let generation = 0;
let initialLoad = true;
const templates = {
  hello: {
    definition: { name: '离线文本流程', nodes: [
      { id: 'summary', type: 'TEXT', dependsOn: ['greeting'], text: '流程完成：${greeting.output}' },
      { id: 'greeting', type: 'TEXT', dependsOn: [], text: '你好，${input.name}！' }
    ] }, inputs: { name: '开发者' }
  },
  summary: {
    definition: { name: '文档摘要（mock）', nodes: [
      { id: 'summary', type: 'LLM', dependsOn: [], modelRef: 'mock-demo', systemPrompt: '归纳用户提供的文档，给出简洁摘要。', userPrompt: '${input.document}' }
    ] }, inputs: { document: 'FlowTrail 使用有界并行调度执行 DAG，并保存每个节点的检查点与事件。' }
  },
  analysis: {
    definition: { name: '接口数据解读（mock）', nodes: [
      { id: 'metrics', type: 'HTTP', dependsOn: [], url: '${input.metricsUrl}', method: 'GET' },
      { id: 'analysis', type: 'LLM', dependsOn: ['metrics'], modelRef: 'mock-demo', systemPrompt: '解释指标并指出需要关注的变化。', userPrompt: '${metrics.output}' }
    ] }, inputs: { metricsUrl: 'http://127.0.0.1:18082/metrics' }
  },
  report: {
    definition: { name: '并行生成业务报告（mock）', nodes: [
      { id: 'project', type: 'TEXT', dependsOn: [], text: '${input.project}' },
      { id: 'metrics', type: 'HTTP', dependsOn: ['project'], url: '${input.metricsUrl}', method: 'GET' },
      { id: 'summary', type: 'LLM', dependsOn: ['metrics'], modelRef: 'mock-demo', systemPrompt: '根据声明的项目与指标生成业务摘要。', userPrompt: '项目：${project.output}\n指标：${metrics.output}' },
      { id: 'risks', type: 'LLM', dependsOn: ['metrics'], modelRef: 'mock-demo', systemPrompt: '根据声明的项目与指标分析风险。', userPrompt: '项目：${project.output}\n指标：${metrics.output}' },
      { id: 'report', type: 'TEXT', dependsOn: ['summary', 'risks'], text: '# 业务报告\n\n## 摘要\n${summary.output}\n\n## 风险\n${risks.output}' },
      { id: 'save', type: 'HTTP', dependsOn: ['report'], url: 'http://127.0.0.1:18082/reports', method: 'POST', headers: { 'Content-Type': 'text/plain; charset=utf-8' }, body: '${report.output}', idempotency: { supported: true, lookupUrl: 'http://127.0.0.1:18082/reports/by-key/{key}' } }
    ] }, inputs: { project: '面向 Java 开发者的可恢复工作流演示', metricsUrl: 'http://127.0.0.1:18082/metrics' }
  }
};
function notice(message, error = false) {
  $('notice').hidden = false; $('notice').className = 'notice' + (error ? ' error' : ''); $('notice').textContent = message;
}
async function api(path, options = {}, readHeaders) {
  const response = await fetch(path, { ...options, headers: { 'Content-Type': 'application/json', ...options.headers } });
  const value = response.status === 204 ? null : await response.json();
  if (!response.ok) {
    const error = new Error(value?.message || '请求失败（' + response.status + '）');
    error.status = response.status;
    throw error;
  }
  if (readHeaders) readHeaders(response.headers);
  return value;
}
function element(tag, text, className) {
  const node = document.createElement(tag); if (text != null) node.textContent = text; if (className) node.className = className; return node;
}
function empty(container, text) { container.replaceChildren(element('div', text, 'empty')); }
function badge(value) { return element('span', value, 'status ' + (value || '').toLowerCase()); }
function pendingReview() {
  return active?.reviews?.pending.find(item => item.nodeId === $('review-node').value);
}
let inboxVersion = 0;
let nextOffset = null;
const inboxIds = new Set();
async function refreshInbox(offset = 0) {
  const request = ++inboxVersion;
  let next;
  const pending = await api('/api/reviews/pending?offset=' + offset, {},
    headers => { next = headers?.get('X-Next-Offset'); });
  if (request !== inboxVersion) return;
  nextOffset = next ? Number(next) : null;
  $('inbox-more').hidden = !nextOffset;
  const tasks = $('review-tasks');
  if (!offset) {
    tasks.replaceChildren();
    inboxIds.clear();
  }
  for (const task of pending) {
    if (inboxIds.has(task.runId)) continue;
    inboxIds.add(task.runId);
    const link = element('a', task.workflowName + ' · ' + task.pendingCount + ' 笔待核查');
    link.href = '/?run=' + encodeURIComponent(task.runId);
    link.target = '_blank';
    link.rel = 'noopener';
    link.append(element('div', new Date(task.waitingSince).toLocaleString() + ' · ' + task.runId, 'meta'));
    tasks.append(link);
  }
  $('review-inbox').hidden = !inboxIds.size;
  $('review-count').textContent = '待复核运行 · 已显示 ' + inboxIds.size + ' 条';
}
$('inbox-refresh').addEventListener('click', () => action(() => refreshInbox()));
$('inbox-more').addEventListener('click', () => { if (nextOffset) action(() => refreshInbox(nextOffset)); });
function previewReceipt() {
  const pending = pendingReview();
  const preview = $('receipt-preview');
  const status = $('receipt-status');
  $('review-confirm').disabled = true;
  preview.hidden = true;
  preview.textContent = '';
  status.className = 'hint';
  if (!pending || !active.reviews.enabled) return;
  $('review-key').textContent = pending.operationKey;
  $('review-hash').textContent = pending.requestHash;
  const raw = $('review-receipt').value.trim();
  if (!raw) {
    status.textContent = '收到有效回执前保留待核查状态。确认操作不会重发原始写入请求。';
    return;
  }
  status.className = 'hint invalid';
  let receipt;
  try { receipt = JSON.parse(raw); }
  catch { status.textContent = '请粘贴完整的 JSON 回执。'; return; }
  if (!receipt?.signature || typeof receipt.response !== 'string' || !receipt.receiptId) {
    status.textContent = '请检查回执编号、原始响应和签名。';
    return;
  }
  if (receipt.operationKey !== pending.operationKey || receipt.requestHash !== pending.requestHash) {
    status.textContent = '操作键或请求摘要与此节点不符。请检查选中的节点。';
    return;
  }
  status.className = 'hint';
  status.textContent = '回执 ' + receipt.receiptId + ' · 待服务端验签。请核对以下响应，确认后将作为节点输出。';
  preview.textContent = receipt.response || '（空响应）';
  preview.hidden = false;
  $('review-confirm').disabled = !!active.submittingReview || !$('reviewer').value.trim();
}
function showDeliveries(reviews) {
  const list = $('receipt-deliveries');
  list.replaceChildren();
  list.hidden = !reviews.deliveries?.length;
  const states = {
    WAITING: '下游返回 202，任务已接单，仍需最终签名回执。',
    RECEIVED: '签名回执已保存，等待运行进入可确认状态。',
    APPLIED: '签名回执已生效，节点使用下游的最终结果。',
    MANUAL: '人工复核已确认，后续同一回执无需重复提交。',
    HTTP_CONFIRMED: '下游直接确认成功，提前收到的回执与响应一致。',
    CONFLICT: '回执与下游响应冲突，停止自动处理，请人工核查。'
  };
  for (const delivery of reviews.deliveries || []) {
    const card = element('div', null, 'item ' + delivery.state.toLowerCase());
    card.append(element('strong', delivery.nodeId + ' · ' + (states[delivery.state] || delivery.state)));
    const label = delivery.receiptId ? '回执 ' + delivery.receiptId : '等待收件';
    card.append(element('div', label + ' · ' + new Date(delivery.updatedAt).toLocaleString(), 'meta'));
    list.append(card);
  }
}
// MANUAL_REVIEW closes SSE. Probe the cursor only while a verified callback could resume this run.
function followReceipts(monitor) {
  clearTimeout(monitor.inboxTimer);
  if (active !== monitor || !monitor.reviews?.inboxEnabled || !monitor.reviews.pending.length) return;
  monitor.inboxTimer = setTimeout(async () => {
    try {
      if (document.hidden || monitor.submittingReview) return;
      const cursor = monitor.state.cursor;
      const tail = await api('/api/runs/' + encodeURIComponent(monitor.runId) + '/events/history?after=' + cursor);
      if (active !== monitor || !tail.length || monitor.state.cursor !== cursor) return;
      monitor.reviewLoaded = false;
      await refreshRun(monitor);
      if (active === monitor) connect(monitor);
    } catch {
      if (active === monitor) $('connection').textContent = '暂时无法查询回执，稍后自动重试';
    } finally {
      if (active === monitor) followReceipts(monitor);
    }
  }, 2000);
}
async function loadReviews(monitor) {
  const version = ++monitor.reviewVersion;
  const reviews = await api('/api/runs/' + encodeURIComponent(monitor.runId) + '/reviews');
  if (active !== monitor || version !== monitor.reviewVersion) return;
  monitor.reviews = reviews;
  const { enabled, pending, audit } = reviews;
  $('review-panel').hidden = !pending.length && !audit.length && !reviews.deliveries?.length;
  $('review-form').hidden = !enabled || !pending.length;
  $('review-info').textContent = !pending.length ? '此运行暂无待复核写入。' : !enabled
    ? '未配置信任公钥，无法确认回执。请联系本地服务维护人。'
    : reviews.inboxEnabled ? '签名回执收件箱已启用。收到有效回执后将自动核验并更新此页，也可在下方人工复核。'
    : '有 ' + pending.length + ' 笔写入结果待核查。全部确认且没有其他失败后，工作流会继续执行。';
  showDeliveries(reviews);
  followReceipts(monitor);
  const nodes = $('review-node');
  const selected = nodes.value;
  nodes.replaceChildren();
  for (const item of pending) {
    const option = element('option', item.nodeId + ' · 第 ' + item.attemptId + ' 次尝试');
    option.value = item.nodeId;
    nodes.append(option);
  }
  if (pending.some(item => item.nodeId === selected)) nodes.value = selected;
  else if (selected) $('review-receipt').value = '';
  previewReceipt();
  const history = $('review-history');
  history.replaceChildren();
  for (const entry of audit) {
    const card = element('details', null, 'item');
    const decision = entry.type !== 'REVIEW_CONFIRMED' ? '冲突，未生效'
      : entry.details.source === 'INBOX' ? '签名回执自动确认' : '已确认';
    card.append(element('summary', '#' + entry.seq + ' · ' + entry.nodeId + ' · ' + decision
      + ' · ' + entry.details.reviewer + ' · ' + new Date(entry.createdAt).toLocaleString()));
    const { signature, ...summary } = entry.details;
    card.append(element('pre', JSON.stringify(summary, null, 2)));
    history.append(card);
  }
}
$('review-node').addEventListener('change', previewReceipt);
$('reviewer').addEventListener('input', previewReceipt);
$('review-receipt').addEventListener('input', previewReceipt);
$('review-refresh').addEventListener('click', () => { if (active) action(() => watchRun(active.runId)); });
$('review-form').addEventListener('submit', event => {
  event.preventDefault();
  const pending = pendingReview();
  if (!pending || $('review-confirm').disabled) return;
  const monitor = active;
  const path = '/api/runs/' + encodeURIComponent(monitor.runId) + '/reviews/' + encodeURIComponent(pending.nodeId);
  const body = { reviewer: $('reviewer').value.trim(), receipt: JSON.parse($('review-receipt').value) };
  monitor.submittingReview = true;
  action(async () => {
    let message;
    try {
      await api(path, { method: 'POST', body: JSON.stringify(body) });
    } catch (error) {
      if (error.status === 400) throw new Error('回执或复核人标记无效，未确认写入。请使用下游提供的完整签名回执。');
      if (error.status !== 409) throw error;
      message = '复核未生效，回执与待办不匹配或该节点已完成。请核对复核记录。';
    } finally {
      monitor.submittingReview = false;
    }
    if (active !== monitor) return;
    await watchRun(monitor.runId);
    notice(message || '回执已核验，写入结果已保存。请查看更新后的执行轨迹。', !!message);
  });
});
function showRun(run) {
  $('run-status').textContent = run.status; $('run-status').className = 'status ' + run.status.toLowerCase();
  $('run-meta').textContent = run.id + ' · ' + (run.startedAt ? new Date(run.startedAt).toLocaleString() : '等待执行');
  $('resume').disabled = !['FAILED', 'INTERRUPTED', 'MANUAL_REVIEW'].includes(run.status);
  $('nodes').replaceChildren();
  for (const result of run.nodes || []) {
    const card = element('div', null, 'item'); const head = element('div', null, 'item-head');
    head.append(element('span', result.id, 'item-title'), badge(result.status)); card.append(head);
    card.append(element('div', (result.durationMs ?? 0) + ' ms' + (result.attemptId != null ? ' · attempt ' + result.attemptId : ''), 'meta'));
    const skipped = run.status === 'MANUAL_REVIEW' ? '待核查完成后再判断能否执行' : '前序失败，未执行';
    card.append(element('pre', result.error || result.output || (result.status === 'SKIPPED' ? skipped : '等待节点输出')));
    if (Array.isArray(result.attempts) && result.attempts.length) {
      const details = element('details'); details.append(element('summary', '查看 ' + result.attempts.length + ' 次尝试'));
      for (const attempt of result.attempts) details.append(element('pre', JSON.stringify(attempt, null, 2)));
      card.append(details);
    }
    $('nodes').append(card);
  }
}
// Event objects are immutable while replaying. Expired entries leave the cache with them.
const eventRows = new WeakMap();
function showEvents(state) {
  $('cursor').textContent = 'seq ' + state.cursor;
  const timeline = $('events');
  const previousTop = timeline.scrollTop;
  timeline.replaceChildren();
  const query = ($('event-filter').value || '').trim().toLowerCase();
  const issuesOnly = $('issues-only').checked;
  for (const event of state.events) {
    if (issuesOnly && !/_(FAILED|INTERRUPTED|MANUAL_REVIEW|CANCELLED|CONFLICT)$/.test(event.type)) continue;
    if (query && !event.type.toLowerCase().includes(query) &&
        !(event.nodeId || '').toLowerCase().includes(query)) continue;
    if ($('hide-deltas').checked && event.type === 'LLM_DELTA') continue;
    let line = eventRows.get(event);
    if (!line) {
      line = element('div', null, 'event');
      line.append(element('span', '#' + event.seq, 'event-seq'), element('span', event.type + (event.nodeId ? ' · ' + event.nodeId : '') + (event.attemptId != null ? ' / ' + event.attemptId : '')));
      eventRows.set(event, line);
    }
    $('events').append(line);
  }
  timeline.scrollTop = $('pause-scroll').checked ? previousTop : timeline.scrollHeight;
  $('event-count').textContent = '显示 ' + timeline.childElementCount + ' / ' + state.events.length;
  $('attempts').replaceChildren();
  for (const attempt of state.attempts.values()) {
    if (!attempt.text) continue;
    const card = element('div', null, 'item');
    const head = element('div', null, 'item-head');
    head.append(element('span', attempt.nodeId + ' · attempt ' + attempt.attemptId, 'item-title'), badge(attempt.status));
    card.append(head, element('pre', attempt.text)); $('attempts').append(card);
  }
  if (!$('attempts').childElementCount) empty($('attempts'), '尚无模型流式输出');
}
function stopMonitor() {
  generation++;
  if (active) { active.source?.close(); clearTimeout(active.retry); clearInterval(active.poll); clearTimeout(active.inboxTimer); }
  active = null;
  $('review-panel').hidden = true;
  $('review-receipt').value = '';
  $('reviewer').value = '';
  $('reconnect').disabled = true; $('resume').disabled = true; $('connection').textContent = '未连接';
}
async function refreshRun(monitor) {
  const request = ++monitor.refreshVersion;
  const run = await api('/api/runs/' + encodeURIComponent(monitor.runId));
  if (active !== monitor || request !== monitor.refreshVersion) return;
  monitor.run = run; showRun(run);
  if (isTerminal(run.status)) {
    clearInterval(monitor.poll);
    if (!monitor.reviewLoaded && (run.status === 'MANUAL_REVIEW'
      || run.nodes?.some(node => node.attempts?.some(a => a.status === 'MANUAL_REVIEW' || a.status === 'INTERRUPTED'))
      || monitor.state.events.some(e => e.type.startsWith('REVIEW_') || e.type.startsWith('RECEIPT_')))) {
      monitor.reviewLoaded = true;
      try { await Promise.all([loadReviews(monitor), refreshInbox()]); }
      catch (error) { monitor.reviewLoaded = false; throw error; }
    }
    await history(run.workflowId);
  }
}
function connect(monitor) {
  if (active !== monitor) return;
  monitor.source?.close(); clearTimeout(monitor.retry);
  $('connection').textContent = '连接中 · 从 seq ' + monitor.state.cursor + ' 回放';
  const source = new EventSource('/api/runs/' + encodeURIComponent(monitor.runId) + '/events?after=' + monitor.state.cursor);
  monitor.source = source;
  source.onopen = () => { if (active === monitor) $('connection').textContent = '事件流已连接'; };
  const receive = event => {
    if (active !== monitor) return;
    try {
      const value = JSON.parse(event.data);
      if (!acceptEvent(monitor.state, value)) return;
      if (value.type.startsWith('REVIEW_') || value.type.startsWith('RECEIPT_') || value.type === 'RUN_QUEUED') monitor.reviewLoaded = false;
      showEvents(monitor.state);
      if (value.type !== 'LLM_DELTA') refreshRun(monitor).catch(error => notice(error.message, true));
    } catch (error) {
      source.close(); $('connection').textContent = '补齐事件中';
      monitor.retry = setTimeout(() => connect(monitor), 1000);
    }
  };
  source.addEventListener('workflow', receive); source.onmessage = receive;
  source.onerror = async () => {
    if (active !== monitor || monitor.source !== source) return;
    $('connection').textContent = '连接中断，核对事件游标';
    try {
      await refreshRun(monitor);
      const remaining = await api('/api/runs/' + encodeURIComponent(monitor.runId) + '/events/history?after=' + monitor.state.cursor);
      if (active !== monitor || monitor.source !== source) return;
      // A resumed run contains historical terminal events. Finish only at the current persisted tail.
      if (isTerminal(monitor.run.status) && remaining.length === 0) {
        source.close(); $('connection').textContent = '事件回放结束 · seq ' + monitor.state.cursor;
      } else $('connection').textContent = '连接中断，自动重连并补齐事件';
    } catch (error) {
      if (active === monitor && monitor.source === source) $('connection').textContent = '连接中断，自动重连并补齐事件';
    }
  };
}
async function watchRun(runId) {
  stopMonitor();
  const monitor = { runId, state: createState(runId), source: null, run: null, refreshVersion: 0, reviewVersion: 0 };
  active = monitor; $('reconnect').disabled = false; showEvents(monitor.state);
  await refreshRun(monitor);
  if (active !== monitor) return;
  connect(monitor);
  if (!isTerminal(monitor.run.status)) monitor.poll = setInterval(() => refreshRun(monitor).catch(() => {}), 2000);
}
async function history(id) {
  const values = await api('/api/workflows/' + encodeURIComponent(id) + '/runs');
  if (id !== selectedId) return;
  if (!values.length) return empty($('history'), '暂无运行记录');
  $('history').replaceChildren();
  for (const run of values) {
    const card = element('div', null, 'item'); const head = element('div', null, 'item-head');
    const button = element('button', run.startedAt ? new Date(run.startedAt).toLocaleString() : run.id, 'link-button');
    button.addEventListener('click', () => action(() => watchRun(run.id)));
    head.append(button, badge(run.status)); card.append(head, element('div', run.id, 'meta')); $('history').append(card);
  }
}
async function refresh() {
  if (initialLoad) {
    initialLoad = false;
    await openSharedRun();
  }
  const [values] = await Promise.all([api('/api/workflows'), refreshInbox()]);
  if (!values.length) return empty($('workflows'), '尚未保存工作流');
  $('workflows').replaceChildren();
  for (const workflow of values) {
    const card = element('div', null, 'item'); const button = element('button', workflow.name, 'link-button');
    button.addEventListener('click', () => action(async () => {
      const value = await api('/api/workflows/' + encodeURIComponent(workflow.id));
      stopMonitor();
      const definition = { name: value.name, nodes: value.nodes };
      selectedId = value.id; savedDefinition = JSON.stringify(definition);
      $('definition').value = JSON.stringify(definition, null, 2); await history(value.id);
      $('run-status').textContent = 'READY'; $('run-status').className = 'status';
      $('run-meta').textContent = '已选择：' + value.name;
      empty($('nodes'), '运行工作流，或点击历史记录回放执行轨迹。'); notice('已载入：' + value.name);
    }));
    card.append(button, element('div', workflow.id, 'meta')); $('workflows').append(card);
  }
}
async function action(work) {
  $('operation-status').hidden = false;
  document.querySelector('main').setAttribute('aria-busy', 'true');
  const buttons = [...document.querySelectorAll('button')];
  const previouslyDisabled = new Set(buttons.filter(button => button.disabled));
  buttons.forEach(button => button.disabled = true);
  try { await work(); } catch (error) { notice(error.message, true); }
  finally {
    $('operation-status').hidden = true;
    document.querySelector('main').setAttribute('aria-busy', 'false');
    buttons.forEach(button => button.disabled = previouslyDisabled.has(button));
    $('reconnect').disabled = !active;
    $('resume').disabled = !active?.run || !['FAILED', 'INTERRUPTED', 'MANUAL_REVIEW'].includes(active.run.status);
    previewReceipt();
  }
}
function loadTemplate() {
  const template = templates[$('template').value]; stopMonitor();
  $('definition').value = JSON.stringify(template.definition, null, 2);
  $('inputs').value = JSON.stringify(template.inputs, null, 2);
  selectedId = null; savedDefinition = ''; empty($('history'), '保存模板后可查看历史');
  notice('已载入：' + template.definition.name);
}
$('example').addEventListener('click', loadTemplate);
$('validate').addEventListener('click', () => action(async () => {
  const value = await api('/api/workflows/validate', { method: 'POST', body: $('definition').value });
  notice('校验通过。拓扑顺序：' + value.order.join(' → '));
}));
$('run').addEventListener('click', () => action(async () => {
  const definition = JSON.parse($('definition').value); const inputs = JSON.parse($('inputs').value);
  await api('/api/workflows/validate', { method: 'POST', body: $('definition').value });
  if (!selectedId || savedDefinition !== JSON.stringify(definition)) {
    const workflow = await api('/api/workflows', { method: 'POST', body: $('definition').value });
    selectedId = workflow.id; savedDefinition = JSON.stringify(definition);
  }
  const run = await api('/api/workflows/' + encodeURIComponent(selectedId) + '/runs', { method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() }, body: JSON.stringify({ inputs }) });
  await watchRun(run.id); await refresh(); await history(selectedId);
  notice('运行已创建，后台执行中。可切换页面后从历史记录查看。');
}));
$('reconnect').addEventListener('click', () => { if (active) connect(active); });
$('issues-only').addEventListener('change', () => { if (active) showEvents(active.state); });
$('hide-deltas').addEventListener('change', () => { if (active) showEvents(active.state); });
$('event-filter').addEventListener('input', () => {
  $('events').scrollTop = 0;
  if (active) showEvents(active.state);
});
$('pause-scroll').addEventListener('change', () => { if (active) showEvents(active.state); });
$('resume').addEventListener('click', () => action(async () => {
  if (!active) return;
  const id = active.runId;
  await api('/api/runs/' + encodeURIComponent(id) + '/resume', { method: 'POST' });
  await watchRun(id); notice('恢复请求已接受，继续检查运行状态与外部操作核查结果。');
}));
$('refresh').addEventListener('click', () => action(refresh));
window.addEventListener('beforeunload', stopMonitor);
async function openSharedRun() {
  const id = new URLSearchParams(window.location.search).get('run');
  if (!id || !/^[0-9a-f-]{36}$/.test(id)) return;
  const run = await api('/api/runs/' + id);
  const workflow = await api('/api/workflows/' + encodeURIComponent(run.workflowId));
  const definition = { name: workflow.name, nodes: workflow.nodes };
  selectedId = workflow.id;
  savedDefinition = JSON.stringify(definition);
  $('definition').value = JSON.stringify(definition, null, 2);
  $('inputs').value = JSON.stringify(run.inputs, null, 2);
  await watchRun(id);
  notice('已载入运行记录 · ' + workflow.name);
}
loadTemplate(); action(refresh);
