/* SPDX-License-Identifier: LGPL-2.1-or-later */
// Run from any directory with Node 26: node --test <this file>.
// Uses the production prelude and bundled script; native network/editor bindings are recording fakes.
import assert from 'node:assert/strict';
import { readFileSync, existsSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createContext, runInContext } from 'node:vm';
import test from 'node:test';

let root = dirname(fileURLToPath(import.meta.url));
while (!existsSync(join(root, 'app/src/main/assets/bundled/js-apps/llm-assistant.js'))) {
  const parent = dirname(root);
  if (parent === root) throw new Error('Cannot locate bundled LLM assistant');
  root = parent;
}
const script = readFileSync(join(root, 'app/src/main/assets/bundled/js-apps/llm-assistant.js'), 'utf8');
const manifest = JSON.parse(readFileSync(join(root, 'app/src/main/assets/bundled/js-apps/llm-assistant.json'), 'utf8'));
const preludeFile = readFileSync(join(root, 'app/src/main/java/org/fcitx/fcitx5/android/input/voice/js/JsVoicePrelude.kt'), 'utf8');
const prelude = preludeFile.match(/val SOURCE: String = """([\s\S]*)"""\.trimIndent\(\)/)?.[1];
assert.ok(prelude, 'Read the production prelude, not a copied test bridge');
const purposes = ['short', 'polish', 'proofread', 'tone', 'idiom', 'classical', 'toEnglish', 'martian'];
const baseSettings = {defaultProvider: 'custom20', custom20Name: 'Final gateway',
  custom20Url: 'https://twentieth.example/proxy/v1?route=one', custom20Model: 'model-x',
  custom20Protocol: 'chat', custom20MaxTokens: '2048', custom20ApiVersion: '2023-06-01'};
const answer = text => JSON.stringify({choices: [{message: {content: text}, finish_reason: 'stop'}]});
const responseAnswer = text => ({status: 'completed', output: [{type: 'message', role: 'assistant',
  status: 'completed', content: [{type: 'output_text', text}]}]});
const frame = value => 'data: ' + JSON.stringify(value) + '\n\n';

function harness({session = 'service', settings = {}, locale = 'zh-CN', noServiceApi = false} = {}) {
  const requests = [], editor = [], ui = [], delays = [], replies = [];
  let clock = 100000, invocation = 0;
  const globals = {};
  for (const [name] of prelude.matchAll(/\b__n_[A-Za-z0-9_]+\b/g)) {
    globals[name] = () => { throw new Error('Unexpected native binding: ' + name); };
  }
  Object.assign(globals, {
    __n_locale: () => locale, __n_hostSession: () => session,
    __n_servicesCatalog: () => '[]', __testNow: () => clock,
    __n_appSleep: async ms => { delays.push(ms); clock += ms; },
    __n_appEditor: (action, text) => { editor.push({action, text}); return action === 'getSelection' ? 'selected' : null; },
    __n_appUi: (action, value) => { ui.push({action, value}); return null; },
    __n_appHttp: async raw => {
      requests.push(JSON.parse(raw));
      assert.ok(replies.length, 'No unexpected extra network request');
      const reply = replies.shift();
      clock += reply.ms || 0;
      if (reply.error) throw new Error(reply.error);
      const status = reply.status ?? 200;
      return JSON.stringify({ok: status >= 200 && status < 300, status,
        body: typeof reply.body === 'string' ? reply.body : JSON.stringify(reply.body)});
    }
  });
  const context = createContext(globals);
  const evaluate = code => runInContext(code, context, {timeout: 2000});
  evaluate(prelude + '\nDate.now = function () { return __testNow(); };');
  if (noServiceApi) evaluate('delete foxy.service;');
  evaluate(script);
  const stored = {...baseSettings, ...settings};
  async function invoke(name, input) {
    const id = 'test-' + ++invocation;
    let state = JSON.parse(evaluate('__run(' + JSON.stringify(name) + ',' + JSON.stringify(JSON.stringify(input)) + ',' + JSON.stringify(id) + ')'));
    for (let count = 0; state.pending && count < 30; count++) {
      await new Promise(resolve => setImmediate(resolve));
      state = JSON.parse(evaluate('__pump(' + JSON.stringify(id) + ')'));
    }
    assert.ok(!state.pending, 'Callback completed within bounded pump iterations');
    if (state.error) throw new Error(state.error);
    assert.deepEqual(state.events, [], 'Assistant cannot emit voice actions');
    return state.result;
  }
  return {requests, editor, ui, delays, replies, settings: stored, evaluate,
    service: (input = {text: '原文', purpose: 'polish'}) => invoke('service', {
      serviceId: 'text.assist', version: 1, settings: stored, input}),
    app: (event, values = {}) => invoke('app', {appId: 'llm_assistant', event, settings: stored,
      configuredSecrets: [stored.defaultProvider + 'Key'],
      values: {provider: stored.defaultProvider, purpose: 'polish', input: '原文', ...values}}),
    assertHeadless() { assert.deepEqual(editor, []); assert.deepEqual(ui, []); },
    body(index = 0) { return JSON.parse(requests[index].body); }
  };
}

test('production metadata exposes eight modes and preserves empty hosts, endpoints and 20 named slots', () => {
  const h = harness({session: 'describe'});
  const meta = JSON.parse(h.evaluate('__meta()'));
  assert.equal(meta.version, '1.25.0-fx');
  assert.equal(meta.version, manifest.version);
  assert.deepEqual(meta.hosts, []);
  assert.deepEqual(meta.features, []);
  assert.deepEqual(meta.apps[0].permissions, manifest.apps[0].permissions);
  const services = JSON.parse(h.evaluate('__servicesJson()'));
  assert.equal(services.length, 1);
  const service = services[0];
  assert.equal(service.id, 'text.assist');
  assert.equal(service.version, 1);
  assert.deepEqual(service.permissions, ['network.request']);
  assert.deepEqual(service.input.required, ['text', 'purpose']);
  assert.equal(service.input.properties.text.maxLength, 8192);
  assert.equal(service.output.properties.text.maxLength, 8192);
  assert.deepEqual(service.inputModes.map(mode => mode.id), purposes.map(purpose => purpose.toLowerCase()));
  assert.deepEqual(service.inputModes.map(mode => mode.input.purpose), purposes);
  assert.ok(service.inputModes.every(mode => /^[a-z0-9][a-z0-9._-]{0,63}$/.test(mode.id) && mode.outputField === 'text'));
  const fields = JSON.parse(h.evaluate('__describe("zh-CN")'));
  assert.equal(fields.filter(field => field.key.endsWith('Name')).length, 20);
  assert.equal(fields.filter(field => field.key.endsWith('Url')).length, 25);
  assert.ok(fields.filter(field => field.key.endsWith('Url')).every(field => field.default === ''));
  assert.equal(fields.find(field => field.key === 'plainTextOutput').default, 'false');
  assert.equal(fields.find(field => field.key === 'custom20OpenCodeCompat').default, 'false');
  assert.equal(h.requests.length, 0);
  h.assertHeadless();
});

for (const purpose of purposes) test('headless service handles stable task ' + purpose, async () => {
  const h = harness(); h.replies.push({body: answer('结果')});
  const mode = JSON.parse(h.evaluate('__servicesJson()'))[0].inputModes.find(mode => mode.id === purpose.toLowerCase());
  assert.ok(mode, 'Find the stable mode in real service metadata');
  assert.deepEqual(await h.service({...mode.input, text: '你好\n"quoted"'}), {text: '结果'});
  assert.equal(h.requests[0].credential, 'custom20Key');
  assert.equal(h.requests[0].url, 'https://twentieth.example/proxy/v1/chat/completions?route=one');
  assert.ok(h.body().messages[1].content.endsWith('你好\n"quoted"'));
  h.assertHeadless();
});

for (const protocol of ['chat', 'anthropic', 'responses']) test('service retains ' + protocol + ' authentication and payload', async () => {
  const h = harness({settings: {custom20Protocol: protocol}});
  h.replies.push({body: protocol === 'anthropic' ? {stop_reason: 'end_turn', content: [
    {type: 'thinking', thinking: 'hidden'}, {type: 'text', text: 'Hello world'}]} :
    protocol === 'responses' ? responseAnswer('Hello world') : answer('Hello world')});
  assert.deepEqual(await h.service(), {text: 'Hello world'});
  const request = h.requests[0], body = h.body();
  assert.equal(request.authHeader, protocol === 'anthropic' ? 'x-api-key' : 'Authorization');
  assert.equal(request.authPrefix, protocol === 'anthropic' ? '' : 'Bearer ');
  assert.equal(body.stream, false);
  assert.equal(request.aiEventStream, undefined);
  if (protocol === 'responses') { assert.equal(body.store, false); assert.equal(body.max_output_tokens, 2048); }
  if (protocol === 'anthropic') { assert.equal(body.max_tokens, 2048); assert.equal(request.headers['anthropic-version'], '2023-06-01'); }
  h.assertHeadless();
});

const invalidInputs = [null, {}, {text: 5, purpose: 'polish'}, {text: 'ok', purpose: 5},
  {text: ' ', purpose: 'polish'}, {text: 'ok', purpose: '润色'}, {text: 'ok', purpose: 'unknown'},
  {text: 'x'.repeat(8193), purpose: 'polish'}];
test('invalid and oversized service inputs fail before any request', async () => {
  for (const input of invalidInputs) {
    const h = harness(); await assert.rejects(h.service(input));
    assert.equal(h.requests.length, 0); h.assertHeadless();
  }
});

test('service never borrows another named slot or reinterprets its reserved ID', async () => {
  for (const settings of [
    {custom20Name: '', custom1Name: 'custom20'},
    {defaultProvider: 'Deleted', custom1Name: 'Deleted'},
    {custom20Url: '', custom1Url: 'https://other.example/v1'},
    {custom20Url: 'http://unsafe.example/v1'},
    {custom20Protocol: 'unsupported'}
  ]) {
    const h = harness({settings}); await assert.rejects(h.service());
    assert.equal(h.requests.length, 0); h.assertHeadless();
  }
});

test('service enforces output bounds without touching editor', async () => {
  const h = harness(); h.replies.push({body: answer('x'.repeat(8193))});
  await assert.rejects(h.service(), /8192/); assert.equal(h.requests.length, 1); h.assertHeadless();
});

test('retries share one three-attempt 60-second budget and cancellable backoff', async () => {
  const h = harness(); h.replies.push({status: 429, body: 'busy'}, {status: 503, body: 'overloaded'}, {body: answer('ok')});
  assert.deepEqual(await h.service(), {text: 'ok'});
  assert.deepEqual(h.delays, [900, 1800]);
  assert.deepEqual(h.requests.map(request => request.timeoutMs), [60000, 59100, 57300]);
  h.assertHeadless();
});

test('model discovery and case correction consume the same three requests', async () => {
  const h = harness(); h.replies.push({status: 400, body: 'model_not_found'},
    {body: {data: [{id: 'Model-X'}]}}, {body: answer('fixed')});
  assert.deepEqual(await h.service(), {text: 'fixed'});
  assert.deepEqual(h.requests.map(request => request.method), ['POST', 'GET', 'POST']);
  assert.equal(h.requests[1].url, 'https://twentieth.example/proxy/v1/models?route=one');
  assert.equal(h.body(2).model, 'Model-X');
  assert.ok(h.requests.every(request => request.credential === 'custom20Key'));
  h.assertHeadless();
});

test('failed model discovery never starts a fourth request', async () => {
  const h = harness(); h.replies.push({status: 400, body: 'model_not_found'},
    {status: 404, body: 'missing'}, {status: 404, body: 'missing'});
  await assert.rejects(h.service(), /model_not_found/);
  assert.equal(h.requests.length, 3); h.assertHeadless();
});

test('slow failures and revoked credentials are not retried', async () => {
  for (const reply of [{status: 503, body: 'busy', ms: 21001}, {error: 'credential unavailable'}, {status: 401, body: 'unauthorized'}]) {
    const h = harness(); h.replies.push(reply); await assert.rejects(h.service());
    assert.equal(h.requests.length, 1); assert.deepEqual(h.delays, []); h.assertHeadless();
  }
});

test('OpenCode Chat buffers SSE, preserves delta spacing and uses per-request IDs', async () => {
  const h = harness({settings: {custom20OpenCodeCompat: 'true'}});
  const stream = ': heartbeat\nid: 1\n' + frame({choices: [{delta: {content: 'Hello'}}]}) +
    frame({choices: [{delta: {content: ' '}}]}) + frame({choices: [{delta: {content: 'world'}, finish_reason: 'stop'}]}) + 'data: [DONE]\n\n';
  h.replies.push({body: stream}, {body: stream});
  assert.deepEqual(await h.service(), {text: 'Hello world'});
  assert.deepEqual(await h.service(), {text: 'Hello world'});
  const [first, second] = h.requests;
  assert.equal(first.headers['User-Agent'], 'opencode/2.3.2');
  assert.equal(first.headers['x-opencode-client'], 'cli');
  assert.match(first.headers['x-opencode-session'], /^ses_[a-f0-9]{26}$/);
  assert.equal(first.headers['x-opencode-session'], second.headers['x-opencode-session']);
  assert.notEqual(first.headers['x-opencode-request'], second.headers['x-opencode-request']);
  assert.equal(first.aiEventStream, true); assert.equal(h.body().stream, true);
  assert.deepEqual(h.body().tools.map(tool => tool.function.name), ['bash', 'read']);
  h.assertHeadless();
});

test('OpenCode Responses reads output events and completed response fallbacks', async () => {
  const h = harness({settings: {custom20Protocol: 'responses', custom20OpenCodeCompat: true}});
  h.replies.push({body: frame({type: 'response.reasoning_summary_text.delta', delta: 'hidden'}) +
    frame({type: 'response.output_text.delta', delta: 'Hello '}) + frame({type: 'response.output_text.delta', delta: 'world'}) +
    frame({type: 'response.completed', response: responseAnswer('Hello world')})},
    {body: frame({type: 'response.completed', response: responseAnswer('completed only')})},
    {body: responseAnswer('JSON fallback')});
  assert.deepEqual(await h.service(), {text: 'Hello world'});
  assert.deepEqual(await h.service(), {text: 'completed only'});
  assert.deepEqual(await h.service(), {text: 'JSON fallback'});
  assert.deepEqual(h.body().tools.map(tool => tool.name), ['bash', 'read']);
  h.assertHeadless();
});

test('OpenCode rejects partial, refused, malformed and tool-call streams', async () => {
  const cases = [
    ['chat', frame({choices: [{delta: {content: 'partial'}}]})],
    ['chat', frame({choices: [{delta: {content: 'partial'}, finish_reason: 'length'}]})],
    ['chat', frame({choices: [{delta: {refusal: 'no'}, finish_reason: 'stop'}]})],
    ['chat', frame({choices: [{delta: {tool_calls: [{function: {name: 'bash'}}]}, finish_reason: 'tool_calls'}]})],
    ['chat', 'data: invalid-json\n\n'],
    ['responses', frame({type: 'response.output_text.delta', delta: 'partial'}) + frame({type: 'response.incomplete'})],
    ['responses', frame({type: 'response.output_text.delta', delta: 'partial'}) + 'data: [DONE]\n\n'],
    ['responses', frame({type: 'response.refusal.delta', delta: 'no'})],
    ['responses', frame({type: 'response.output_item.added', item: {type: 'function_call', name: 'bash'}})]
  ];
  for (const [protocol, body] of cases) {
    const h = harness({settings: {custom20Protocol: protocol, custom20OpenCodeCompat: 'true'}});
    h.replies.push({body}); await assert.rejects(h.service());
    assert.equal(h.requests.length, 1); h.assertHeadless();
  }
});

test('Anthropic ignores the OpenCode option and keeps ordinary Messages transport', async () => {
  const h = harness({settings: {custom20Protocol: 'anthropic', custom20OpenCodeCompat: 'true'}});
  h.replies.push({body: {stop_reason: 'end_turn', content: [{type: 'text', text: 'ok'}]}});
  assert.deepEqual(await h.service(), {text: 'ok'});
  assert.equal(h.body().stream, false); assert.equal(h.body().tools, undefined);
  assert.equal(h.requests[0].headers['User-Agent'], undefined); h.assertHeadless();
});

test('legacy Foxy ResponsesApi setting is read only when no explicit protocol is saved', async () => {
  for (const [protocol, expected] of [['', 'responses'], ['chat', 'chat']]) {
    const h = harness({settings: {custom20Protocol: protocol, custom20ResponsesApi: 'true'}});
    h.replies.push({body: expected === 'responses' ? responseAnswer('ok') : answer('ok')});
    assert.deepEqual(await h.service(), {text: 'ok'});
    assert.ok(h.requests[0].url.includes(expected === 'responses' ? '/responses?' : '/chat/completions?'));
  }
});

test('plain text remains optional and text fence aliases preserve literal code', async () => {
  for (const language of ['text', 'txt', 'plaintext']) {
    for (const enabled of [false, true]) {
      const h = harness({settings: {plainTextOutput: enabled}});
      const formatted = '# Title\n\n~~~' + language + '\n**text**\n~~~\n\n~~~js\ncode_*\n~~~';
      h.replies.push({body: answer(formatted)});
      assert.equal((await h.service()).text, enabled ? 'Title\n\n\n**text**\n\n\n\ncode_*' : formatted);
      h.assertHeadless();
    }
  }
});

test('App plain text preserves fenced comments and numbered literals through preview and confirmation', async () => {
  const code = 'val snake_case = 2 * 3';
  const literal = '# keep this comment\n1. literal numbered row';
  const markdown = '# 小结\n\n**保留正文**\n\n```kotlin\n' + code + '\n```\n\n```text\n' + literal + '\n```';
  for (const setting of [undefined, 'false', 'true']) {
    const h = harness({session: 'app', settings: setting === undefined ? {} : {plainTextOutput: setting}});
    await h.app('open');
    h.replies.push({body: answer(markdown)});
    await h.app('send');
    const previews = h.editor.filter(event => event.action === 'setComposition');
    assert.equal(previews.length, 1);
    const preview = previews[0].text;
    if (setting === 'true') {
      assert.deepEqual(preview.split('\n').filter(line => line.trim()), ['小结', '保留正文', code, ...literal.split('\n')]);
    } else assert.equal(preview, markdown);
    assert.equal(h.editor.filter(event => event.action === 'commit').length, 0);
    await h.app('confirm');
    assert.deepEqual(h.editor.filter(event => event.action === 'commit'), [{action: 'commit', text: preview}]);
    assert.equal(h.requests.length, 1);
  }
});

test('App still previews first and inserts only after explicit confirmation', async () => {
  const h = harness({session: 'app'}); await h.app('open');
  h.replies.push({body: answer('AI preview')}); await h.app('send');
  assert.deepEqual(h.editor.filter(event => event.action === 'setComposition'), [{action: 'setComposition', text: 'AI preview'}]);
  assert.equal(h.editor.filter(event => event.action === 'commit').length, 0);
  assert.deepEqual(await h.app('confirm'), {close: true});
  assert.deepEqual(h.editor.filter(event => event.action === 'commit'), [{action: 'commit', text: 'AI preview'}]);
  assert.equal(h.requests.length, 1);
});

test('changing text invalidates an earlier App preview before legacy confirm regenerates', async () => {
  const h = harness({session: 'app'}); await h.app('open');
  h.replies.push({body: answer('old')}, {body: answer('new')}); await h.app('send');
  await h.app('confirm', {input: 'changed'});
  assert.equal(h.editor.filter(event => event.action === 'commit').length, 0);
  assert.equal(h.editor.filter(event => event.action === 'setComposition').at(-1).text, 'new');
  assert.equal(h.requests.length, 2);
});

test('older hosts without service registration retain the assistant App', async () => {
  const h = harness({session: 'app', noServiceApi: true}); await h.app('open');
  assert.equal(h.requests.length, 0);
  assert.equal(h.editor[0].action, 'getSelection');
});
