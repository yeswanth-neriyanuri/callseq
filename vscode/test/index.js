// Runs inside VS Code: draws a function of the Go sample, and acts as the diagram's page does.
const vscode = require('vscode');
const assert = require('assert');
const path = require('path');

const FILE = path.join(__dirname, '../../go/testdata/sample/sample.go');

exports.run = async () => {
  const { panel, receive } = await vscode.extensions.getExtension('yeshwanth.callseq').activate();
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
