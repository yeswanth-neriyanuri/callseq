const vscode = require('vscode');
const { execFile } = require('child_process');
const crypto = require('crypto');
const path = require('path');
const calls = require('./calls');

const DEFAULT_DEPTH = 3;

let panel; // the only diagram window, while it is open
let request; // what the window shows or is loading: { language, root, entry, depth, assumed }
let running; // the process that reads the code

function activate(context) {
  context.subscriptions.push(
    vscode.commands.registerCommand('callseq.show', () => show(context)));
  return { panel: () => panel, receive, calls }; // for the tests
}

async function show(context) {
  const editor = vscode.window.activeTextEditor;
  if (!editor) return;
  const { document, selection: { active } } = editor;
  const language = languageOf(document);
  if (!language) return;
  const entry = language === 'go' ? await goEntry(document, active)
    : { file: document.uri.fsPath, line: active.line + 1, character: active.character };
  if (!entry) return;
  calls.refresh();
  const next = { language, entry, depth: DEFAULT_DEPTH, assumed: [] };
  if (panel) {
    panel.reveal(undefined, true);
    await draw(next);
  } else {
    request = next; // drawn when the page is ready
    open(context);
  }
}

function languageOf({ languageId, uri }) {
  // A header is taken for C++ unless the project says otherwise
  if (languageId === 'cpp' && uri.fsPath.endsWith('.h')) return 'c';
  return ['go', 'python', 'c'].includes(languageId) ? languageId : undefined;
}

/** The position of the cursor for gocallseq, which only reads saved files. */
async function goEntry(document, { line, character }) {
  const unsaved = vscode.workspace.textDocuments.filter(d => d.languageId === 'go' && d.isDirty);
  if (unsaved.length > 0) {
    const save = 'Save and Draw';
    const answer = await vscode.window.showWarningMessage(
      'Go files with unsaved changes: the diagram is drawn from the saved files.', save);
    if (answer !== save) return undefined;
    for (const other of unsaved) {
      if (!await other.save()) return undefined;
    }
  }
  const before = document.lineAt(line).text.slice(0, character);
  return `${document.uri.fsPath}:${line + 1}:${Buffer.byteLength(before) + 1}`;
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
    const diagram = next.language === 'go' ? await read(next)
      : await calls.read(next, () => request !== next || !panel);
    if (request !== next || !panel) return;
    // The name stays right when lines move, unlike the position that it was found by
    request = { ...next, root: diagram.root, entry: diagram.entry ?? diagram.name };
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
