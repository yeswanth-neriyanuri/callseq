const vscode = require('vscode');
const { execFile } = require('child_process');
const crypto = require('crypto');
const path = require('path');

const DEFAULT_DEPTH = 3;

let panel; // the only diagram window, while it is open
let request; // what the window shows or is loading: { root, entry, depth, assumed }
let running; // the process that reads the code

function activate(context) {
  context.subscriptions.push(
    vscode.commands.registerCommand('callseq.show', () => show(context)));
  return { panel: () => panel, receive }; // for the tests
}

async function show(context) {
  const editor = vscode.window.activeTextEditor;
  if (!editor || editor.document.languageId !== 'go') return;
  const unsaved = vscode.workspace.textDocuments.filter(d => d.languageId === 'go' && d.isDirty);
  if (unsaved.length > 0) {
    const save = 'Save and Draw';
    const answer = await vscode.window.showWarningMessage(
      'Go files with unsaved changes: the diagram is drawn from the saved files.', save);
    if (answer !== save) return;
    for (const document of unsaved) {
      if (!await document.save()) return;
    }
  }
  const { line, character } = editor.selection.active;
  const before = editor.document.lineAt(line).text.slice(0, character);
  const entry = `${editor.document.uri.fsPath}:${line + 1}:${Buffer.byteLength(before) + 1}`;
  const next = { entry, depth: DEFAULT_DEPTH, assumed: [] };
  if (panel) {
    panel.reveal(undefined, true);
    await draw(next);
  } else {
    request = next; // drawn when the page is ready
    open(context);
  }
}

function open(context) {
  const media = vscode.Uri.joinPath(context.extensionUri, 'media');
  panel = vscode.window.createWebviewPanel('callseq', 'Call Sequence',
    { viewColumn: vscode.ViewColumn.Beside, preserveFocus: true },
    { enableScripts: true, retainContextWhenHidden: true, localResourceRoots: [media] });
  panel.webview.onDidReceiveMessage(receive);
  panel.onDidDispose(() => {
    panel = undefined;
    running?.kill();
  });
  panel.webview.html = page(panel.webview, media);
}

function page(webview, media) {
  const nonce = crypto.randomBytes(16).toString('hex');
  const uri = name => webview.asWebviewUri(vscode.Uri.joinPath(media, name));
  return `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta http-equiv="Content-Security-Policy"
  content="default-src 'none'; style-src ${webview.cspSource}; script-src 'nonce-${nonce}'">
<link rel="stylesheet" href="${uri('view.css')}">
<title>Call Sequence</title>
</head>
<body>
<script nonce="${nonce}" src="${uri('view.js')}"></script>
</body>
</html>`;
}

/** Reads the code again and shows the result, unless a newer request replaces it. */
async function draw(next) {
  request = next;
  running?.kill();
  panel?.webview.postMessage({ type: 'loading' });
  try {
    const diagram = await read(next);
    if (request !== next || !panel) return;
    // The name stays right when lines move, unlike the position that it was found by
    request = { ...next, root: diagram.root, entry: diagram.name };
    panel.title = diagram.steps[0].text;
    panel.webview.postMessage({ type: 'diagram', diagram });
  } catch (e) {
    if (request === next) panel?.webview.postMessage({ type: 'error', message: e.message });
  }
}

function read({ root, entry, depth, assumed }) {
  const args = ['-json', '-depth', String(depth)];
  if (root) args.push('-C', root);
  if (assumed.length > 0) args.push('-impl', assumed.join(','));
  args.push(entry);
  const tool = path.join(__dirname, 'bin', 'gocallseq');
  return new Promise((resolve, reject) => {
    running = execFile(tool, args, { maxBuffer: 1 << 28 }, (error, stdout, stderr) => {
      if (error) {
        reject(new Error(stderr.trim() || error.message));
      } else {
        try {
          resolve(JSON.parse(stdout));
        } catch (e) {
          reject(e);
        }
      }
    });
  });
}

async function receive(message) {
  switch (message.type) {
    case 'ready':
      if (request) await draw(request);
      break;
    case 'open':
      await reveal(message.place);
      break;
    case 'redraw':
      if (request) await draw({ ...request, depth: message.depth, assumed: message.assumed });
      break;
  }
}

/** Opens a place in the code, in an editor other than the diagram's. */
async function reveal({ file, line, column }) {
  try {
    const document = await vscode.workspace.openTextDocument(file);
    const shown = vscode.window.visibleTextEditors.find(e => e.document === document)
      ?? vscode.window.visibleTextEditors.find(e => e.viewColumn !== panel?.viewColumn);
    const position = document.validatePosition(new vscode.Position(line - 1, column - 1));
    await vscode.window.showTextDocument(document, {
      viewColumn: shown?.viewColumn
        ?? (panel?.viewColumn === vscode.ViewColumn.One ? vscode.ViewColumn.Two : vscode.ViewColumn.One),
      selection: new vscode.Range(position, position),
    });
  } catch (e) {
    vscode.window.showErrorMessage(`Call Sequence: ${e.message}`);
  }
}

module.exports = { activate };
