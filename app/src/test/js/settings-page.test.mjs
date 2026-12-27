// Tests of the settings page's decisions (assets/settings/logic.mjs): the
// endpoint draft rules and what closing the editor does, the certificate
// import's notes, the per-device values with the dashboard's bounds, the
// health, phone call, typing and wake lines, the phrase model rows, and the instance
// frame's message; and that the page (index.html) has the elements its script
// (page.mjs) works on. No dependencies:
//   node app/src/test/js/settings-page.test.mjs
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import * as L from '../../main/assets/settings/logic.mjs';

let passed = 0;
function ok(name, fn) { fn(); passed++; console.log('  ok  ' + name); }

const home = {
  id: 'home', label: 'Retinue', baseUrl: 'https://agents.example.com', certificateAlias: 'ara-phone',
  username: 'reto', hasPassword: true, healthUpload: true, current: true, name: 'Retinue',
};

ok('base URLs are normalised as the app does, https only', () => {
  assert.equal(L.normalizeBase('agents.example.com'), 'https://agents.example.com');
  assert.equal(L.normalizeBase(' https://agents.example.com/ '), 'https://agents.example.com');
  assert.equal(L.normalizeBase('https://agents.example.com/retinue/?x=1#y'), 'https://agents.example.com/retinue');
  assert.equal(L.normalizeBase('https://agents.example.com:8443'), 'https://agents.example.com:8443');
  for (const bad of ['', '   ', 'http://plain.example', 'ftp://x.example', 'https://']) {
    assert.equal(L.normalizeBase(bad), null, bad);
  }
  assert.ok(L.isCleartext('http://plain.example'));
  assert.ok(!L.isCleartext('https://agents.example.com'));
});

ok('an untouched draft just closes, also once changed and changed back', () => {
  assert.deepEqual(L.onClose(L.draftOf(home)), { action: 'close' });
  assert.deepEqual(L.onClose(L.newDraft('n')), { action: 'close' });
  const d = L.draftOf(home);
  d.baseUrl = 'https://else.example';
  d.baseUrl = ' https://agents.example.com ';
  d.username = 'reto ';
  assert.equal(L.draftChanged(d), false);
});

ok('changes that can be saved are saved on the way out', () => {
  for (const change of [
    (d) => { d.healthUpload = false; },
    (d) => { d.certificateAlias = null; },
    (d) => { d.password = 'new secret'; },
    (d) => { d.username = ''; d.forgetPassword = true; },
    (d) => { d.baseUrl = 'agents.example.com/retinue'; },
  ]) {
    const d = L.draftOf(home);
    change(d);
    assert.deepEqual(L.onClose(d), { action: 'save' });
  }
  const fresh = L.newDraft('n');
  fresh.baseUrl = 'https://admin.example.com';
  assert.deepEqual(L.onClose(fresh), { action: 'save' });
});

ok('changes that cannot be saved are asked about, never dropped', () => {
  const noAddress = L.newDraft('n');
  noAddress.healthUpload = true;
  assert.deepEqual(L.onClose(noAddress), { action: 'ask', problem: 'address' });
  const plain = L.draftOf(home);
  plain.baseUrl = 'http://plain.example';
  assert.deepEqual(L.onClose(plain), { action: 'ask', problem: 'address' });
  const forgot = L.draftOf(home);
  forgot.forgetPassword = true;
  assert.deepEqual(L.onClose(forgot), { action: 'ask', problem: 'password' });
  const noUser = L.newDraft('n');
  noUser.baseUrl = 'https://a.example';
  noUser.password = 'pw';
  assert.deepEqual(L.onClose(noUser), { action: 'ask', problem: 'user' });
  assert.ok(L.PROBLEM_TEXT.address && L.PROBLEM_TEXT.password && L.PROBLEM_TEXT.user);
});

ok('a draft goes to the app without what the app decides itself', () => {
  const d = L.draftOf(home);
  d.password = 'pw';
  assert.deepEqual(L.draftMessage(d), {
    id: 'home', isNew: false, baseUrl: 'https://agents.example.com', certificateAlias: 'ara-phone',
    username: 'reto', password: 'pw', forgetPassword: false, healthUpload: true, background: false,
  });
  assert.equal(L.endpointSummary(home), 'Certificate: ara-phone · Sign-in: reto · Health data: on');
  assert.equal(L.endpointSummary({ healthUpload: false }), 'Certificate: none · Sign-in: none · Health data: off');
});

ok('an import says how it ended, and errors read as errors', () => {
  // The keys the app sends (CertificateImport.Outcome), and the two the chooser's answer makes.
  for (const key of ['installed', 'cancelled', 'not-pkcs12', 'too-large', 'unreadable', 'unavailable', 'blocked', 'no-picker', 'selected', 'unselected']) {
    const note = L.importNote(key);
    assert.ok(note && note.text, key);
  }
  for (const quiet of ['none', null, undefined, 42, 'toString', 'unknown']) assert.equal(L.importNote(quiet), null, String(quiet));
  assert.equal(L.importNote('installed').error, false);
  assert.equal(L.importNote('cancelled').error, false, 'leaving the installer is no error');
  assert.equal(L.importNote('not-pkcs12').error, true);
  assert.equal(L.importNote('blocked').error, true);
  assert.match(L.importNote('not-pkcs12').text, /\.p12 or \.pfx/);
  assert.match(L.importNote('blocked').text, /turned off on this device/);
  assert.match(L.importNote('unavailable').text, /no certificate installer/);
});

ok("after an install, the chooser's answer decides what the note says", () => {
  assert.equal(L.importChosen('installed', 'reto-quest'), 'selected');
  assert.equal(L.importChosen('installed', null), 'unselected');
  // Select certificate on its own, or after an import that ended otherwise: nothing changes.
  assert.equal(L.importChosen(null, 'ara-phone'), null);
  assert.equal(L.importChosen('cancelled', 'ara-phone'), 'cancelled');
  assert.match(L.importNote('unselected').text, /Select certificate/);
});

ok('per-device values read with the dashboard bounds and defaults', () => {
  assert.deepEqual(L.voiceSeconds({}), { silence: 1.5, noSpeech: 8 });
  assert.deepEqual(L.voiceSeconds({ 'retinue-voice-silence-ms': '99999', 'retinue-voice-nospeech-ms': 'x' }), { silence: 5, noSpeech: 8 });
  assert.equal(L.voiceValue(L.VOICE_SILENCE, '0.2'), '500');
  assert.equal(L.voiceValue(L.VOICE_NO_SPEECH, '12.4'), '12400');
  assert.equal(L.shelfSize({}), 5);
  assert.equal(L.shelfSize({ 'retinue.shelf.size': '80' }), 50);
  assert.equal(L.shelfSize({ 'retinue.shelf.size': '0' }), 5);
  assert.equal(L.clampShelf('7.4'), 7);
});

ok('health lines mirror the dashboard', () => {
  assert.equal(L.describeHealthSync(null), '');
  assert.match(L.describeHealthSync({ permissions: 'none' }), /not granted yet/);
  assert.equal(L.describeHealthSync({ permissions: 'granted', last_sync_at: null }), 'No update yet.');
  const done = L.describeHealthSync({ permissions: 'partial', last_sync_at: '2026-11-01T10:00:00Z', last_result: 'ok', last_count: 1 }, 'en');
  assert.match(done, /^Last update .+, 1 change\. Access is granted for some data types only\.$/);
  assert.match(L.describeHealthSync({ permissions: 'granted', last_sync_at: '2026-11-01T10:00:00Z', last_result: 'error', last_error: 'HTTP 401' }, 'en'), /failed: HTTP 401$/);
  assert.equal(L.describeHealthSyncEvent({ state: 'started' }), 'Updating health data…');
  assert.equal(L.describeHealthSyncEvent({ state: 'done', count: 3 }), 'Health data updated, 3 changes.');
  assert.equal(L.describeHealthSyncEvent({ state: 'skipped', reason: 'disabled' }), 'Health data update skipped: health data is not uploaded to this endpoint.');
  assert.equal(L.describeHealthSyncEvent({ state: 'other' }), '');
});

ok('a phrase model is downloaded before it can be used, and stays listed after another is chosen', () => {
  const jarvis = { id: 'oww:hey_jarvis_v0.1', name: 'Hey Jarvis', source: 'builtin', url: 'https://x/hey_jarvis.onnx', downloaded: false, active: false, removable: false };
  const types = (r) => r.actions.map((a) => a.msg.type);
  let row = L.wakeModelRow(jarvis, { busy: false });
  assert.deepEqual(types(row), ['wake.model.download'], 'no Use before the download');
  assert.equal(row.detail, 'openWakeWord · not downloaded');
  row = L.wakeModelRow({ ...jarvis, downloaded: true }, { busy: false });
  assert.deepEqual(types(row), ['wake.model.use', 'wake.model.remove']);
  assert.equal(row.actions[0].label, 'Use this model');
  assert.equal(row.actions[1].label, 'Delete download');
  row = L.wakeModelRow({ ...jarvis, downloaded: true, active: true }, { busy: false });
  assert.ok(row.active);
  assert.deepEqual(types(row), ['wake.model.none'], 'the model in use is not deleted from under the listener');

  const mine = { id: 'user:1', name: 'hey_retinue.onnx', source: 'file', url: null, downloaded: true, active: false, removable: true };
  row = L.wakeModelRow(mine, { busy: false });
  assert.equal(row.name, 'hey_retinue.onnx', 'an upload is listed under its file name');
  assert.deepEqual(types(row), ['wake.model.use', 'wake.model.remove']);
  assert.ok(row.actions[1].confirm && row.actions[1].danger);
  assert.equal(row.detail, 'Your file');

  // While a job runs, choosing stays possible; downloads and removals wait.
  row = L.wakeModelRow(jarvis, { busy: true, busyId: jarvis.id });
  assert.equal(row.detail, 'openWakeWord · downloading…');
  assert.ok(row.actions[0].disabled);
  row = L.wakeModelRow(mine, { busy: true, busyId: 'other' });
  assert.ok(!row.actions[0].disabled);
  assert.ok(row.actions[1].disabled);

  assert.equal(L.wakeActiveLine({ models: [jarvis, { ...mine, active: true }] }), 'In use: hey_retinue.onnx');
  assert.equal(L.wakeActiveLine({ models: [jarvis] }), 'No phrase model in use.');
  assert.equal(L.wakeActiveLine(undefined), 'No phrase model in use.');
});

ok('a phrase model another endpoint uses says so, and is not deleted or removed from here', () => {
  const types = (r) => r.actions.map((a) => a.msg.type);
  const jarvis = { id: 'oww:hey_jarvis_v0.1', name: 'Hey Jarvis', source: 'builtin', url: 'https://x/hey_jarvis.onnx', downloaded: true, active: false, removable: false, usedBy: ['Work'] };
  let row = L.wakeModelRow(jarvis, { busy: false });
  assert.equal(row.usedBy, 'Also used by Work');
  assert.deepEqual(types(row), ['wake.model.use'], 'no Delete download: Work listens for it');
  // The endpoint shown uses it too: it can stop, the model stays.
  row = L.wakeModelRow({ ...jarvis, active: true }, { busy: false });
  assert.deepEqual(types(row), ['wake.model.none']);

  const mine = { id: 'user:1', name: 'hey_retinue.onnx', source: 'file', url: null, downloaded: true, active: false, removable: true, usedBy: ['Work', 'Family'] };
  row = L.wakeModelRow(mine, { busy: false });
  assert.equal(row.usedBy, 'Also used by Work, Family');
  assert.deepEqual(types(row), ['wake.model.use'], 'no Remove');
  row = L.wakeModelRow({ ...mine, active: true }, { busy: false });
  assert.deepEqual(types(row), ['wake.model.none']);

  // Its download is gone, and it is still theirs: it can be downloaded again, nothing else.
  row = L.wakeModelRow({ ...jarvis, downloaded: false }, { busy: false });
  assert.equal(row.usedBy, 'Also used by Work');
  assert.deepEqual(types(row), ['wake.model.download']);

  // Used by no other endpoint (or an app that names none): removable as ever.
  for (const none of [[], undefined, null, 'Work', [7, '']]) {
    row = L.wakeModelRow({ ...mine, usedBy: none }, { busy: false });
    assert.equal(row.usedBy, '', String(none));
    assert.deepEqual(types(row), ['wake.model.use', 'wake.model.remove'], String(none));
  }
});

ok('the model a job works on is not chosen while the job runs', () => {
  const mine = { id: 'user:1', name: 'hey_retinue.onnx', source: 'file', url: null, downloaded: true, active: false, removable: true };
  let row = L.wakeModelRow(mine, { busy: true, busyId: mine.id });
  assert.equal(row.detail, 'Your file · working…');
  assert.ok(row.actions.length === 2 && row.actions.every((a) => a.disabled), 'it may be on its way out');
  row = L.wakeModelRow({ ...mine, active: true }, { busy: true, busyId: mine.id });
  assert.ok(row.actions.every((a) => a.disabled));
  // Any other model can be chosen meanwhile.
  row = L.wakeModelRow({ ...mine, id: 'user:2' }, { busy: true, busyId: mine.id });
  assert.ok(!row.actions[0].disabled && row.actions[1].disabled);
});

ok('direct calls say when Android has not allowed them, for the endpoint shown', () => {
  // `direct` is the current endpoint's own switch (SettingsPageState.callsInfo). Off for it,
  // the missing permission stands in nobody's way, whatever another endpoint has switched on.
  for (const quiet of [undefined, null, {}, { direct: false, permissionGranted: false }, { direct: true, permissionGranted: true }]) {
    assert.deepEqual(L.callNotes(quiet), []);
  }
  const notes = L.callNotes({ direct: true, permissionGranted: false, telephony: true });
  assert.equal(notes.length, 1);
  assert.match(notes[0].text, /calls open the dialer/);
  assert.equal(notes[0].action, 'calls.permission');
});

ok("the call switch is its card's: an endpoint's draft neither carries nor changes it", () => {
  // The list's rows have no call switch; one that slipped into a row would still not reach
  // the editor, so a save sends none and the app keeps the endpoint's own (EndpointDraft.toEndpoint).
  const row = { ...home, directCalls: true };
  const d = L.draftOf(row);
  assert.equal('directCalls' in d, false);
  assert.equal('directCalls' in L.newDraft('n'), false);
  d.healthUpload = false;
  assert.deepEqual(L.onClose(d), { action: 'save' });
  // What is sent is the editor's own, its background switch included; no card's setting is.
  assert.deepEqual(Object.keys(L.draftMessage(d)).sort(), [
    'background', 'baseUrl', 'certificateAlias', 'forgetPassword', 'healthUpload', 'id', 'isNew', 'password', 'username',
  ]);
});

ok('the Ara keyboard card leads from off to in use, the microphone once', () => {
  const off = L.imeCard({ enabled: false, selected: false, micGranted: false });
  assert.match(off.line, /^Off\./);
  assert.equal(off.enableLabel, 'Switch on in Android');
  assert.ok(!off.showPick && !off.showMic, 'nothing to pick or allow before it is on');
  const on = L.imeCard({ enabled: true, selected: false, micGranted: false });
  assert.match(on.line, /not the keyboard in use/);
  assert.match(on.line, /needs the microphone/);
  assert.ok(on.showPick && on.showMic);
  assert.equal(on.enableLabel, 'Keyboard settings');
  const used = L.imeCard({ enabled: true, selected: true, micGranted: true });
  assert.equal(used.line, 'On and in use.');
  assert.ok(!used.showPick && !used.showMic);
  assert.match(L.imeCard(undefined).line, /^Off\./, 'an older state without the card');
});

ok('typing on other devices says when the phone\'s keyboard is off, for the endpoint shown', () => {
  // `allowed` is the current endpoint's own switch (SettingsPageState.typingInfo), the keyboard
  // the phone's: off for this endpoint, the keyboard being off stands in nobody's way.
  const on = { available: true, enabled: true }, off = { available: true, enabled: false };
  for (const [t, k] of [[undefined, off], [null, off], [{}, off], [{ allowed: false }, off], [{ allowed: true }, on],
    // A phone without Bluetooth: the keyboard card says so, nothing here can fix it.
    [{ allowed: true }, { available: false, enabled: false }]]) {
    assert.deepEqual(L.typingNotes(t, k), [], JSON.stringify([t, k]));
  }
  for (const k of [off, undefined, null]) {
    const notes = L.typingNotes({ allowed: true }, k);
    assert.equal(notes.length, 1);
    assert.match(notes[0].text, /keyboard for other devices is off/);
    assert.equal(notes[0].action, 'keyboard.open');
  }
});

ok("the typing switch is its card's: an endpoint's draft neither carries nor changes it", () => {
  // As the call switch: one that slipped into a row would not reach the editor, so a save
  // sends none and the app keeps the endpoint's own (EndpointDraft.toEndpoint).
  const d = L.draftOf({ ...home, typeOnDevices: true });
  assert.equal('typeOnDevices' in d, false);
  assert.equal('typeOnDevices' in L.newDraft('n'), false);
  assert.equal('typeOnDevices' in L.draftMessage(d), false);
});

ok('the wake notes follow the mode, with the action that fixes each', () => {
  assert.deepEqual(L.wakeNotes({ mode: 'off', micGranted: false, modelsReady: false }), []);
  const visible = L.wakeNotes({ mode: 'visible', micGranted: false, modelsReady: false, notificationsAllowed: false });
  assert.equal(visible.length, 2);
  assert.ok(visible.every((n) => !n.action), 'nothing to open for these');
  assert.match(visible[1].text, /No phrase model is in use/);
  const offline = L.wakeNotes({ mode: 'visible', micGranted: true, modelsReady: false, models: [{ id: 'user:1', active: true }] });
  assert.match(offline[0].text, /feature models are missing/, 'a model in use is not reported as none');
  const always = L.wakeNotes({ mode: 'always', micGranted: true, modelsReady: true, notificationsAllowed: false, fullScreenAllowed: false, overlayAllowed: false });
  assert.deepEqual(always.map((n) => n.action), ['wake.notifications', 'wake.fullScreen', 'wake.overlay']);
  assert.equal(L.wakeModelsLine({ melspectrogram: true, embedding: false }),
    'Feature models: melspectrogram present · embedding missing. They are downloaded with the first phrase model.');
});

ok('every endpoint is shown, working in the background, or disabled', () => {
  assert.equal(L.instanceState(home), 'foreground');
  assert.equal(L.instanceState({ current: false, state: 'background' }), 'background');
  assert.equal(L.instanceState({ current: false, state: 'disabled', background: true }), 'disabled');
  // An app that sends no state: the switch decides.
  assert.equal(L.instanceState({ current: false, background: true }), 'background');
  assert.equal(L.instanceState({ current: false }), 'disabled');
  assert.equal(L.instanceState(null), 'disabled');
  for (const k of ['foreground', 'background', 'disabled']) assert.ok(L.STATE_TEXT[k], k);
});

ok('the background switch is part of the draft, and a change to it is saved', () => {
  const d = L.draftOf({ ...home, current: false, background: true });
  assert.equal(d.background, true);
  assert.equal(L.draftChanged(d), false);
  d.background = false;
  assert.equal(L.draftChanged(d), true);
  assert.deepEqual(L.onClose(d), { action: 'save' });
  assert.equal(L.draftMessage(d).background, false);
  assert.equal(L.newDraft('n').background, false);
});

ok('the threshold slider is logarithmic towards 0.99, its dots every 0.05 growing apart', () => {
  assert.equal(L.wakePos(0.1), 0);
  assert.equal(L.wakePos(0.99), 1);
  assert.equal(L.wakePos(0), 0, 'clamped');
  assert.equal(L.wakePos(1), 1, 'clamped');
  assert.equal(L.wakeAt(0), 0.1);
  assert.equal(L.wakeAt(1), 0.99);
  // The same track distance halves 1 - threshold anywhere: 0.8 -> 0.9 as far as 0.9 -> 0.95.
  assert.ok(Math.abs((L.wakePos(0.9) - L.wakePos(0.8)) - (L.wakePos(0.95) - L.wakePos(0.9))) < 1e-9);
  // Round trip, at the precision that matters there.
  for (const v of [0.1, 0.35, 0.5, 0.9, 0.93, 0.95, 0.973, 0.99]) assert.equal(L.wakeAt(L.wakePos(v)), v, String(v));
  assert.equal(L.wakeRound(0.9734), 0.973);
  assert.equal(L.wakeRound(0.4712), 0.47);
  assert.equal(L.wakeRound(0.995), 0.99, 'clamped to the top');
  assert.equal(L.wakeRound(0.05), 0.1, 'clamped to the bottom');
  for (const bad of ['', 'x', null, NaN]) assert.equal(L.wakeRound(bad), null, String(bad));
  assert.equal(L.wakeRound('0.96'), 0.96);
  // A dot every 0.05 and one at the end; the gaps between them grow to the right.
  const T = L.WAKE_TICKS;
  assert.deepEqual([T[0], T[8], T[17], T[18]], [0.1, 0.5, 0.95, 0.99]);
  for (let i = 2; i < T.length - 1; i++) {
    assert.ok(L.wakePos(T[i]) - L.wakePos(T[i - 1]) > L.wakePos(T[i - 1]) - L.wakePos(T[i - 2]), `gap at ${T[i]}`);
  }
});

ok('the teach note says what the setting lacks', () => {
  assert.equal(L.teachNote({ teach: false }), '');
  assert.match(L.teachNote({ teach: true, teachUrl: ' ' }), /Enter the project/);
  assert.match(L.teachNote({ teach: true, teachUrl: 'https://x', teachUrlValid: false }), /not a project/);
  assert.equal(L.teachNote({ teach: true, teachUrl: 'https://x/#p/a', teachUrlValid: true }), '');
  assert.equal(L.teachNote(undefined), '');
});

ok('the wake clips list: keep time, heading, rows and the silent button', () => {
  assert.equal(L.teachKeep(168), 168);
  assert.equal(L.teachKeep(undefined), 24);
  assert.equal(L.teachKeep(5), 24);
  assert.equal(L.clipsLine([]), 'No wake clips waiting.');
  const a = { id: 'wake-1', heard: 'Sat 02:14', silent: true, sending: false, error: null };
  const b = { id: 'wake-2', heard: 'Sat 03:40', silent: null, sending: false, error: null };
  assert.equal(L.clipsLine([a, b]), '2 wake clips wait: 1 silent.');
  assert.equal(L.clipsLine([b]), '1 wake clip waits.');
  let row = L.clipRow(a, null);
  assert.equal(row.status, 'silent');
  assert.deepEqual(row.actions.map((x) => x.label), ['Play', 'Right', 'Wrong', 'Discard']);
  assert.ok(row.actions.find((x) => x.label === 'Wrong').primary, 'Wrong leads for a silent clip');
  assert.deepEqual(row.actions[2].msg, { type: 'wake.clip.answer', id: 'wake-1', answer: 'wrong' });
  assert.equal(L.clipRow(a, 'wake-1').actions[0].label, 'Stop');
  row = L.clipRow({ ...a, sending: true }, null);
  assert.deepEqual(row.actions, [], 'nothing to answer while it is sent');
  assert.equal(row.status, 'Sending…');
  assert.equal(L.clipRow({ ...b, error: 'The generator answered 502' }, null).status, 'Not sent: The generator answered 502');
  assert.equal(L.clipRow({ ...b, silent: false }, null).status, 'speech followed');
  assert.ok(L.anySilent([a, b]));
  assert.ok(!L.anySilent([b, { ...a, sending: true }]));
  assert.ok(!L.anySilent(undefined));
  const u = { id: 'wake-3', heard: 'Sat 03:00', silent: null, unanswered: true, sending: false, error: null };
  assert.equal(L.clipRow(u, null).status, 'unanswered');
  assert.ok(!L.clipRow(u, null).actions.find((x) => x.label === 'Wrong').primary);
  assert.ok(!L.anySilent([u]), 'unanswered clips stay out of the bulk Wrong');
  assert.equal(L.clipsLine([a, u]), '2 wake clips wait: 1 silent, 1 unanswered.');
});

ok('the frames in a row are one of 1 to 4, else 1', () => {
  assert.equal(L.wakeFrames(3), 3);
  for (const bad of [undefined, 0, 5, 'x', -1]) assert.equal(L.wakeFrames(bad), 1, String(bad));
});

ok('the wake card names the other instances it listens for', () => {
  assert.equal(L.alsoListeningLine({}), '');
  assert.equal(L.alsoListeningLine({ alsoListening: [] }), '');
  assert.match(L.alsoListeningLine({ alsoListening: ['Work'] }), /Work: its own phrase/);
  assert.match(L.alsoListeningLine({ alsoListening: ['Work', 'Family', 7] }), /Work, Family: each one/);
});

ok('the launcher card says whether the tray sees apps opened elsewhere', () => {
  for (const off of [undefined, null, {}, { usageAccess: false }]) {
    const note = L.usageAccessNote(off);
    assert.equal(note.label, 'Allow usage access');
    assert.match(note.text, /apps you open from Ara/);
  }
  const on = L.usageAccessNote({ usageAccess: true });
  assert.equal(on.label, 'Usage access settings');
  assert.match(on.text, /however they were opened/);
});

ok("only the instance section's own message sizes its frame", () => {
  assert.equal(L.instanceHeight({ type: 'retinue-instance-settings', state: 'ready', height: 412.3 }), 413);
  assert.equal(L.instanceHeight({ type: 'retinue-instance-settings', height: 999999 }), 20000);
  for (const bad of [null, 'x', { type: 'other', height: 10 }, { type: 'retinue-instance-settings', height: -1 }, { type: 'retinue-instance-settings' }]) {
    assert.equal(L.instanceHeight(bad), null);
  }
});

ok('the page has every element its script reaches for, and the script names every element that starts hidden', () => {
  // page.mjs wires its elements up as it loads: one that index.html lacks stops the whole page
  // there, and a card that starts hidden is never shown once the script no longer names it. A
  // merge of two changes to the page that takes one side leaves either; nothing else loads page.mjs.
  const asset = (name) => readFileSync(new URL(`../../main/assets/settings/${name}`, import.meta.url), 'utf8');
  const page = asset('page.mjs');
  const html = asset('index.html');
  const selectors = [...new Set(page.match(/\[data-[a-z-]+(?:="[^"]*")?\]|input\[name="[^"]+"\]/g))];
  assert.ok(selectors.includes('[data-close]') && selectors.includes('input[name="wake-mode"]'), 'the selectors are found');
  const missing = selectors.filter((sel) => {
    const [, attr, value] = /\[([a-z-]+)(?:="([^"]*)")?\]$/.exec(sel);
    return !(value === undefined ? new RegExp(`\\s${attr}[\\s=>]`).test(html) : html.includes(` ${attr}="${value}"`));
  });
  assert.deepEqual(missing, []);
  const hidden = html.match(/<[a-z0-9]+\b[^>]*\shidden(?=[\s>])[^>]*>/g);
  assert.ok(hidden.some((tag) => tag.includes('data-dialog')), 'the elements that start hidden are found');
  const named = (tag) => (tag.match(/\sdata-[a-z-]+/g) || []).some((a) => page.includes(`[${a.trim()}]`) || page.includes(`[${a.trim()}=`));
  assert.deepEqual(hidden.filter((tag) => !named(tag)), []);
});

console.log(`${passed} settings page checks passed`);
