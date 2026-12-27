// Runs inside VS Code: draws a function of the Go sample, and acts as the diagram's page does.
const vscode = require('vscode');
const assert = require('assert');
const fs = require('fs');
const path = require('path');

const FILE = path.join(__dirname, '../../go/testdata/sample/sample.go');

/** Diagrams of Python and C, as text that is compared with expected/<name>.txt. */
const DIAGRAMS = [
  ['shop.py', 'def branches', {}], ['shop.py', 'def branches', { assumed: ['Memory'], as: 'assumed' }],
  ['shop.py', 'def threads', {}], ['shop.py', 'def tasks', {}], ['shop.py', 'def create', {}],
  ['shop.py', 'def unknown', {}], ['shop.py', 'def create', { depth: 1, as: 'shallow' }],
  ['shop.py', 'first(names))', { as: 'cursor' }], ['store.py', 'super', { as: 'super' }],
  ['headless.c', 'missing_type_t', { as: 'main' }],
  ['market.c', 'n == 0', { as: 'branches' }], ['market.c', 'pthread_t thread', { as: 'threads' }],
  ['market.c', 'pthread_t thread', { assumed: ['other.c'], as: 'assumed' }],
];

async function diagrams(calls) {
  const failures = [];
  for (const [file, text, { assumed = [], depth = 5, as = text.split(' ').pop() }] of DIAGRAMS) {
    const document = await vscode.workspace.openTextDocument(path.join(__dirname, 'sample', file));
    const at = document.positionAt(document.getText().indexOf(text));
    const diagram = await calls.read({
      language: file.endsWith('.c') ? 'c' : 'python', depth, assumed,
      entry: { file: document.uri.fsPath, line: at.line + 1, character: at.character },
    }, () => false);
    const expected = path.join(__dirname, 'expected', `${file}-${as}.txt`);
    const got = write(diagram);
    if (process.env.UPDATE) fs.writeFileSync(expected, got);
    else if (fs.readFileSync(expected, 'utf8') !== got) failures.push(`${file} ${as}:\n${got}`);
    // A diagram that is drawn again starts from the name, even if the function has moved
    const again = await calls.read({ language: file.endsWith('.c') ? 'c' : 'python', depth, assumed,
      entry: { ...diagram.entry, line: 1 } }, () => false);
    if (write(again) !== got) failures.push(`${file} ${as} differs when drawn again`);
  }
  assert.equal(failures.join('\n'), '');
}

function write({ name, lanes, steps, unresolved }) {
  let indent = '';
  const lines = steps.map(s => {
    if (['end', 'else', 'deactivate'].includes(s.kind)) indent = indent.slice(2);
    const line = indent + (s.kind === 'call'
      ? `${s.async ? '~' : '-'}> ${lanes[s.to]}: ${s.text}${s.detail ? ` [${s.detail}]` : ''}${s.more ? ' +' : ''}`
        + ` @${s.site.line}:${s.site.column}`
      : s.kind === 'open' ? `${s.block} ${s.text}` : s.kind === 'else' ? `else ${s.text}` : s.kind);
    if (['open', 'else', 'activate'].includes(s.kind)) indent += '  ';
    return line;
  }).filter(line => !/^\s*(de)?activate$|^\s*end$/.test(line));
  return [name, ...lines, `unresolved: ${unresolved.join(' ')}`, ''].join('\n');
}

exports.run = async () => {
  const { panel, receive, calls } = await vscode.extensions.getExtension('yeshwanth.callseq').activate();
  await diagrams(calls);
  const drawn = () => new Promise((resolve, reject) => {
    const listener = panel().webview.onDidReceiveMessage(message => {
      if (message.type !== 'drawn') return;
      listener.dispose();
      resolve(message);
    });
    setTimeout(() => reject(new Error('nothing was drawn')), 30_000).unref?.();
  });

  const document = await vscode.workspace.openTextDocument(FILE);
  const editor = await vscode.window.showTextDocument(document);
  const cursor = text => {
    const at = document.positionAt(document.getText().indexOf(text));
    editor.selection = new vscode.Selection(at, at);
    return at;
  };

  // The function around the cursor is drawn beside the code, by the real page
  cursor('s.flush()\n\t} else');
  cursor('switch n {');
  await vscode.commands.executeCommand('callseq.show');
  let message = await drawn();
  assert.equal(message.name, 'sample.branches');
  assert.equal(message.depth, 3);
  assert.ok(message.items > 10, `only ${message.items} items`);
  assert.equal(panel().title, 'branches()');
  assert.notEqual(panel().viewColumn, vscode.ViewColumn.One);
  assert.equal(vscode.window.activeTextEditor?.document, document, 'the code keeps the focus');

  // Another function replaces it in the same window
  const first = panel();
  cursor('area.Area()');
  let next = drawn();
  await vscode.commands.executeCommand('callseq.show');
  message = await next;
  assert.equal(message.name, 'sample.interfaces');
  assert.equal(panel(), first);

  // Choosing an implementation and a depth draws again
  next = drawn();
  await receive({ type: 'redraw', depth: 4, assumed: ['Square'] });
  message = await next;
  assert.equal(message.name, 'sample.interfaces');
  assert.equal(message.depth, 4);

  // Python and C are drawn in the same window, and unsaved text counts
  for (const [file, text, name, type, depth] of [
    ['shop.py', 'check("few")', 'branches', 'Memory', 4], ['market.c', 'stats();', 'threads', 'other.c', 2]]) {
    const other = await vscode.workspace.openTextDocument(path.join(__dirname, 'sample', file));
    const shown = await vscode.window.showTextDocument(other, vscode.ViewColumn.One);
    await shown.edit(edit => edit.insert(new vscode.Position(0, 0), '\n\n'));
    const at = other.positionAt(other.getText().indexOf(text));
    shown.selection = new vscode.Selection(at.line, 0, at.line, 0);
    next = drawn();
    await vscode.commands.executeCommand('callseq.show');
    message = await next;
    assert.equal(message.name, name);
    assert.equal(panel(), first);
    next = drawn();
    await receive({ type: 'redraw', depth, assumed: [type] });
    message = await next;
    assert.deepEqual([message.name, message.depth], [name, depth]);
    await vscode.window.showTextDocument(other, vscode.ViewColumn.One);
    await vscode.commands.executeCommand('workbench.action.files.revert');
  }

  // A click opens the code beside the diagram, not over it
  const shape = path.join(path.dirname(FILE), 'shape/shape.go');
  await receive({ type: 'open', place: { file: shape, line: 8, column: 17 } });
  const opened = vscode.window.activeTextEditor;
  assert.equal(opened.document.uri.fsPath, shape);
  assert.equal(opened.selection.active.line, 7);
  assert.notEqual(opened.viewColumn, panel().viewColumn);
  assert.ok(panel().visible);

  // Closing the window is final until the next time
  panel().dispose();
  assert.equal(panel(), undefined);
};
