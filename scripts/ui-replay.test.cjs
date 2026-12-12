const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const stateApi = require('../src/main/resources/static/run-state.js');

function browserFixture(currentRun, pendingEvents = []) {
  const elements = new Map();
  const node = () => ({ textContent: '', className: '', disabled: false, hidden: false, childElementCount: 0,
    append() { this.childElementCount++; }, replaceChildren() { this.childElementCount = 0; }, addEventListener() {} });
  const sources = [];
  const sandbox = {
    window: { FlowTrailState: stateApi, addEventListener() {} },
    document: { getElementById(id) { if (!elements.has(id)) elements.set(id, node()); return elements.get(id); }, createElement: node, querySelectorAll() { return []; } },
    EventSource: class { constructor(url) { this.url = url; this.closed = false; sources.push(this); } close() { this.closed = true; } addEventListener(name, callback) { this.receive = callback; } },
    fetch: async path => ({ ok: true, status: 200, json: async () => path.includes('/events/history') ? pendingEvents : path.includes('/workflows/') ? [] : currentRun }),
    setTimeout: () => 1, clearTimeout() {}, setInterval: () => 1, clearInterval() {}, console
  };
  vm.createContext(sandbox);
  const code = fs.readFileSync(require.resolve('../src/main/resources/static/app.js'), 'utf8').replace(/loadTemplate\(\); action\(refresh\);\s*$/, '');
  vm.runInContext(code, sandbox);
  return { sandbox, sources, elements, async watch() { await vm.runInContext("watchRun('run-a')", sandbox); return sources.at(-1); } };
}

test('hiding token events preserves the replay cursor and assembled output', async () => {
  const fixture = browserFixture({ id: 'run-a', workflowId: 'workflow-a', status: 'RUNNING', nodes: [] });
  const source = await fixture.watch();
  fixture.elements.get('hide-deltas').checked = true;
  source.receive({ data: JSON.stringify({ runId: 'run-a', seq: 1, type: 'LLM_DELTA', nodeId: 'n', attemptId: 'a', payload: {text: 'abc'} }) });
  source.receive({ data: JSON.stringify({ runId: 'run-a', seq: 2, type: 'NODE_STARTED', nodeId: 'n', attemptId: 'a', payload: {} }) });
  assert.equal(fixture.elements.get('events').childElementCount, 1);
  assert.equal(fixture.elements.get('cursor').textContent, 'seq 2');
  assert.equal(fixture.elements.get('attempts').childElementCount, 1);
});

test('resumed run replays past an old terminal event into the new attempt', async () => {
  const fixture = browserFixture({ id: 'run-a', workflowId: 'workflow-a', status: 'RUNNING', nodes: [] });
  const source = await fixture.watch();
  source.receive({ data: JSON.stringify({ runId: 'run-a', seq: 1, type: 'RUN_MANUAL_REVIEW', payload: {} }) });
  assert.equal(source.closed, false, 'Historical terminal event must not stop replay');
  source.receive({ data: JSON.stringify({ runId: 'run-a', seq: 2, type: 'RUN_QUEUED', payload: {} }) });
  source.receive({ data: JSON.stringify({ runId: 'run-a', seq: 3, nodeId: 'summary', attemptId: 2, type: 'LLM_DELTA', payload: { text: 'new output' } }) });
  assert.equal(vm.runInContext('active.state.cursor', fixture.sandbox), 3);
  assert.equal(vm.runInContext("active.state.attempts.get('summary:2').text", fixture.sandbox), 'new output');
});

test('EOF closes only after a terminal snapshot and no remaining committed events', async () => {
  const fixture = browserFixture({ id: 'run-a', workflowId: 'workflow-a', status: 'SUCCEEDED', nodes: [] });
  const source = await fixture.watch();
  await source.onerror();
  assert.equal(source.closed, true);
});

test('interrupted replay with a terminal snapshot reconnects for remaining events', async () => {
  const fixture = browserFixture({ id: 'run-a', workflowId: 'workflow-a', status: 'SUCCEEDED', nodes: [] }, [{ seq: 2 }]);
  const source = await fixture.watch();
  await source.onerror();
  assert.equal(source.closed, false);
});

test('paused scrolling still receives and counts filtered live events', async () => {
  const fixture = browserFixture({ id: 'run-a', workflowId: 'workflow-a', status: 'RUNNING', nodes: [] });
  const source = await fixture.watch();
  const timeline = fixture.elements.get('events');
  timeline.scrollHeight = 500;
  timeline.scrollTop = 41;
  fixture.elements.get('pause-scroll').checked = true;
  fixture.elements.get('event-filter').value = 'node';
  for (const [seq, type] of [[1, 'RUN_STARTED'], [2, 'NODE_STARTED']]) {
    source.receive({ data: JSON.stringify({ runId: 'run-a', seq, type, payload: {} }) });
  }
  assert.equal(timeline.scrollTop, 41);
  assert.equal(fixture.elements.get('event-count').textContent, '显示 1 / 2');
  assert.equal(fixture.elements.get('cursor').textContent, 'seq 2');
  fixture.elements.get('pause-scroll').checked = false;
  vm.runInContext('showEvents(active.state)', fixture.sandbox);
  assert.equal(timeline.scrollTop, 500);
});

test('filtering event types and nodes leaves the replay buffer intact', async () => {
  const fixture = browserFixture({ id: 'run-a', workflowId: 'workflow-a', status: 'RUNNING', nodes: [] });
  const source = await fixture.watch();
  const query = fixture.elements.get('event-filter');
  query.value = '  Summ  ';
  for (const [seq, type, nodeId] of [[1, 'RUN_STARTED', null], [2, 'NODE_STARTED', 'summary'],
      [3, 'LLM_DELTA', 'summary'], [4, 'NODE_STARTED', 'report']]) {
    source.receive({ data: JSON.stringify({ runId: 'run-a', seq, type, nodeId, attemptId: 1, payload: { text: 'x' } }) });
  }
  const count = () => fixture.elements.get('events').childElementCount;
  assert.equal(count(), 2);
  fixture.elements.get('hide-deltas').checked = true;
  vm.runInContext('showEvents(active.state)', fixture.sandbox);
  assert.equal(count(), 1);
  query.value = 'started';
  vm.runInContext('showEvents(active.state)', fixture.sandbox);
  assert.equal(count(), 3);
  query.value = '';
  fixture.elements.get('hide-deltas').checked = false;
  vm.runInContext('showEvents(active.state)', fixture.sandbox);
  assert.equal(count(), 4);
  assert.equal(fixture.elements.get('cursor').textContent, 'seq 4');
  assert.equal(fixture.elements.get('attempts').childElementCount, 1);
});

test('issue filter reuses unchanged rows and preserves the unfiltered replay', async () => {
  const fixture = browserFixture({ id: 'run-a', workflowId: 'wf', status: 'RUNNING', nodes: [] });
  const source = await fixture.watch();
  const timeline = fixture.elements.get('events');
  const rows = [];
  timeline.append = function (line) { rows.push(line); this.childElementCount++; };
  fixture.elements.get('issues-only').checked = true;
  for (const [index, type] of ['NODE_FAILED', 'RUN_MANUAL_REVIEW', 'RUN_QUEUED'].entries()) {
    source.receive({ data: JSON.stringify({ runId: 'run-a', seq: index + 1, type }) });
  }
  assert.equal(timeline.childElementCount, 2);
  assert.equal(rows[0], rows[1]);
  fixture.elements.get('issues-only').checked = false;
  vm.runInContext('showEvents(active.state)', fixture.sandbox);
  assert.equal(timeline.childElementCount, 3);
  assert.equal(fixture.elements.get('cursor').textContent, 'seq 3');
});
