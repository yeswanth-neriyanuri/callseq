// Draws Python and C, as gocallseq does Go: the readers tell which calls a function makes and in
// what order, and the language's own VS Code extension tells which function each call reaches.
const vscode = require('vscode');
const { execFile } = require('child_process');
const path = require('path');
const c = require('./readers/c');

const WAIT = 30_000; // for a language extension that is starting
const OUTSIDE = /[\\/](site-packages|node_modules|\.venv|venv|\.tox)[\\/]|\.pyi$/;
const EXTENSIONS = { python: 'Python (with Pylance)', c: 'C/C++' };

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const baseName = name => name.replace(/\(.*/s, '').trim();

/** Runs the Python reader with the interpreter that is on the PATH. */
function python(args, input) {
  return new Promise((resolve, reject) => {
    const child = execFile('python3', ['-I', path.join(__dirname, 'readers', 'python.py'), ...args],
      { maxBuffer: 1 << 28 }, (error, stdout, stderr) => {
        if (error) reject(new Error(stderr.trim() || error.message));
        else resolve(JSON.parse(stdout));
      });
    child.stdin.on('error', () => {}); // reported by the exit code
    child.stdin.end(input ?? '');
  });
}

class Drawing {
  constructor({ language, root, depth, assumed }, cancelled) {
    Object.assign(this, { language, root, depth, assumed, cancelled });
    this.files = new Map();
    this.definitionsOf = new Map(); // C functions by name
    this.lanes = new Map(); // the position in labels by file and class
    this.labels = [];
    this.steps = [];
    this.expanded = new Map(); // the depth that was left when drawn
    this.stack = [];
    this.unresolved = new Set();
  }

  async draw(entry) {
    const fn = await this.find(entry);
    this.lane('', 'Caller');
    await this.call(0, { fn }, 0, { line: fn.line, col: fn.col }, fn);
    return {
      name: (fn.owner ? fn.owner + '.' : '') + fn.name, root: this.root, depth: this.depth,
      entry: { file: fn.file, name: fn.name, owner: fn.owner, line: fn.line },
      assumed: this.assumed, lanes: this.labels, steps: this.steps, dynamic: [], errors: [],
      unresolved: [...this.unresolved].filter(n => !this.steps.some(s => s.text === `${n}()`)).sort(),
    };
  }

  // Finding functions

  /** Reads the functions of a file as it is in the editor, saved or not. */
  file(name) {
    if (!this.files.has(name)) {
      this.files.set(name, (async () => {
        const text = (await vscode.workspace.openTextDocument(name)).getText().replace(/\r\n/g, '\n');
        const result = this.language === 'c' ? c.read(text) : await python(['read'], text);
        for (const fn of result.functions) fn.file = name;
        return result;
      })());
    }
    return this.files.get(name);
  }

  async find({ file, name, owner, line, character }) {
    const { functions } = await this.file(file);
    if (name) { // drawn before: the lines may have moved since
      const same = functions.filter(f => f.name === name && f.owner === owner)
        .sort((a, b) => Math.abs(a.line - line) - Math.abs(b.line - line));
      if (!same.length) throw new Error(`${name}() is no longer in ${path.basename(file)}`);
      return same[0];
    }
    const around = functions.filter(f => f.first <= line && line <= f.last)
      .sort((a, b) => (a.last - a.first) - (b.last - b.first))[0];
    if (!around) throw new Error(`line ${line} is not in a function`);
    // The name of a call, rather than the function that makes it
    const node = this.nodes(around.body).find(n =>
      n.line === line && n.col <= character && character <= n.col + n.name.length);
    if (node?.k === 'call') {
      const target = await this.resolve(node, around);
      if (target?.fn) return target.fn;
    }
    return around;
  }

  nodes(body) {
    return body.flatMap(n => n.k === 'block'
      ? n.branches.flatMap(b => this.nodes([...b.test ?? [], ...b.body])) : [n]);
  }

  /** What each call of a function reaches, by the position of the name in the call. */
  outgoing(fn) {
    fn.outgoing ??= (async () => {
      const uri = vscode.Uri.file(fn.file), at = new vscode.Position(fn.line - 1, fn.col);
      const expected = this.nodes(fn.body).some(n => n.k === 'call');
      const found = new Map();
      await vscode.workspace.openTextDocument(uri);
      // An extension that is still starting answers with nothing
      const until = Date.now() + (Drawing.ready.has(this.language) ? 0 : WAIT);
      for (let first = true; first || Date.now() < until; first = false) {
        if (!first) await sleep(500);
        this.check();
        const items = await vscode.commands.executeCommand('vscode.prepareCallHierarchy', uri, at);
        if (!items?.length) continue;
        // For a method that replaces another, Pylance answers with the one that it replaces
        if (this.language === 'python' && !items.some(i => i.uri.fsPath === fn.file
            && i.selectionRange.start.line === at.line)) return this.definitions(fn);
        const calls = await vscode.commands.executeCommand('vscode.provideOutgoingCalls', items[0]) ?? [];
        for (const { to, fromRanges } of calls) {
          for (const { start } of fromRanges) {
            const key = `${start.line + 1}:${start.character}`;
            found.set(key, [...found.get(key) ?? [], to]);
          }
        }
        if (found.size > 0) Drawing.ready.add(this.language);
        if (found.size > 0 || !expected || (first && Drawing.ready.has(this.language))) return found;
        if (Date.now() > until - WAIT + 8_000) return found; // it answers, but knows none of these
      }
      if (!Drawing.ready.has(this.language)) {
        throw new Error(`VS Code's ${EXTENSIONS[this.language]} extension did not say what `
          + `${fn.name}() calls. Is it installed and turned on?`);
      }
      return found;
    })();
    return fn.outgoing;
  }

  /** As outgoing, by looking up the definition of each name that is called. */
  async definitions(fn) {
    const found = new Map();
    for (const { k, name, line, col } of this.nodes(fn.body)) {
      if (k !== 'call') continue;
      this.check();
      const places = await this.definition(fn.file, line, col);
      if (places.length) {
        found.set(`${line}:${col}`, places.map(({ uri, range }) => ({ name, uri, selectionRange: range })));
      }
    }
    return found;
  }

  async definition(file, line, col) {
    const places = await vscode.commands.executeCommand('vscode.executeDefinitionProvider',
      vscode.Uri.file(file), new vscode.Position(line - 1, col)) ?? [];
    return places.map(p => ({ uri: p.targetUri ?? p.uri,
      range: p.targetSelectionRange ?? p.targetRange ?? p.range }));
  }

  inProject(uri) {
    return uri.scheme === 'file' && uri.fsPath.startsWith(this.root + path.sep)
      && !OUTSIDE.test(uri.fsPath.slice(this.root.length));
  }

  /** The function or class that is declared at a place. */
  async declared(file, line) {
    const { functions, classes } = await this.file(file);
    const fn = functions.find(f => f.line === line);
    if (fn) return { fn };
    const type = classes.find(t => t.line === line);
    if (!type) return undefined;
    return { type: { ...type, file }, fn: await this.initializer(type, file) };
  }

  /** The __init__ of a class, or else the one that it inherits. */
  async initializer(type, file, depth = 0) {
    const { functions } = await this.file(file);
    const own = functions.find(f => f.owner === type.name && f.name === '__init__');
    if (own || depth > 20) return own;
    for (const { line, col } of type.bases) {
      for (const { uri, range } of await this.definition(file, line, col)) {
        if (!this.inProject(uri)) continue;
        const base = (await this.file(uri.fsPath)).classes.find(t => t.line === range.start.line + 1);
        const inherited = base && await this.initializer(base, uri.fsPath, depth + 1);
        if (inherited) return inherited;
      }
    }
    return undefined;
  }

  /**
   * Finds what a call reaches in the project, if anything: { fn, type, choices, open }. The type
   * is of a new object. When open, it could be any of the choices, so that none is followed.
   */
  async resolve(node, from) {
    this.check();
    const outgoing = await this.outgoing(from);
    const items = outgoing.get(`${node.line}:${node.col}`);
    if (!items) {
      // The extension leaves out what is not compiled, and gives up on code whose headers are missing
      const elsewhere = node.repeated && this.nodes(from.body)
        .some(n => n.name === node.name && outgoing.has(`${n.line}:${n.col}`));
      const found = this.language === 'c' && !node.conditional && !elsewhere
        ? await this.byName(node.name, from) : [];
      if (found.length) return this.choose(found[0], found.slice(1));
      this.unresolved.add(node.name);
      return undefined;
    }
    const item = items.find(i => this.inProject(i.uri));
    if (!item) return undefined;
    const target = await this.declared(item.uri.fsPath, item.selectionRange.start.line + 1);
    if (!target) {
      // The C extension takes a function that it finds no declaration of for declared where it is used
      const { functions } = await this.file(item.uri.fsPath);
      const line = item.selectionRange.start.line + 1;
      if (functions.some(f => f.first <= line && line <= f.last)) {
        this.unresolved.add(node.name);
        return undefined;
      }
      return { missing: { file: item.uri.fsPath, name: baseName(item.name),
        line, col: item.selectionRange.start.character } };
    }
    if (target.type) return target;
    const others = this.language === 'c' ? await this.sameName(target.fn, from)
      : target.fn.owner && !node.exact ? await this.overrides(target.fn) : [];
    return this.choose(target.fn, others);
  }

  choose(fn, others) {
    if (!others.length) return { fn };
    const nameOf = f => f.owner ?? path.basename(f.file);
    const all = fn.stub ? others : [fn, ...others];
    const assumed = all.find(f => this.assumed.includes(nameOf(f)));
    if (assumed) return { fn: assumed };
    if (all.length === 1) return { fn: all[0] };
    // A method with code of its own is followed, though a subclass may replace it
    return { fn, choices: [...new Set(all.map(nameOf))], open: fn.stub || this.language === 'c' };
  }

  /**
   * The methods of subclasses that replace a method. Classes are told apart by name only, so
   * classes of the same name in different files are taken for one.
   */
  async overrides(method) {
    Drawing.classes ??= new Map();
    if (!Drawing.classes.has(this.root)) {
      Drawing.classes.set(this.root, python(['classes', this.root]).catch(() => []));
    }
    const classes = await Drawing.classes.get(this.root);
    const names = new Set([method.owner]), found = [];
    for (let size = 0; size !== names.size;) {
      size = names.size;
      for (const type of classes) {
        if (!names.has(type.name) && type.bases.some(b => names.has(b))) {
          names.add(type.name);
          if (type.methods.includes(method.name)) found.push(type);
        }
      }
    }
    const methods = await Promise.all(found.map(async type => (await this.file(type.file).catch(() => null))
      ?.functions.find(f => f.owner === type.name && f.name === method.name)));
    return methods.filter(f => f && !f.stub);
  }

  /** Other definitions of a C function: without a build, any of them could be the one that is linked. */
  async sameName(fn, from) {
    if (fn.file === from.file || fn.static) return [];
    return (await this.definedAs(fn.name)).filter(f => f !== fn);
  }

  /** The C functions that a name can mean in a file, for calls that the extension does not know. */
  async byName(name, from) {
    const own = (await this.file(from.file)).functions.find(f => f.name === name);
    return own ? [own] : this.definedAs(name);
  }

  /** Every definition of a C function that other files can call. */
  definedAs(name) {
    if (!this.definitionsOf.has(name)) {
      this.definitionsOf.set(name, (async () => {
        const symbols = await vscode.commands.executeCommand('vscode.executeWorkspaceSymbolProvider', name) ?? [];
        const files = new Set(symbols.filter(s => baseName(s.name) === name && this.inProject(s.location.uri))
          .map(s => s.location.uri.fsPath).filter(f => f.endsWith('.c')));
        const read = await Promise.all([...files].sort().map(f => this.file(f).catch(() => null)));
        return read.map(r => r?.functions.find(f => f.name === name && !f.static)).filter(f => f);
      })());
    }
    return this.definitionsOf.get(name);
  }

  /** Finds a function that is passed to another rather than called. */
  async reference(node, from) {
    this.check();
    const { functions } = await this.file(from.file);
    if (!node.async && !functions.some(f => f.name === node.name)) return undefined;
    for (const { uri, range } of await this.definition(from.file, node.line, node.col)) {
      if (!this.inProject(uri)) continue;
      const target = await this.declared(uri.fsPath, range.start.line + 1);
      if (target?.fn && !target.type) return { fn: target.fn };
    }
    return undefined;
  }

  /** What a call or reference draws, or nothing. */
  async target(node, from) {
    const target = node.k === 'ref' ? await this.reference(node, from) : await this.resolve(node, from);
    if (!target) return undefined;
    return target.type || target.missing || target.choices || !target.fn.trivial ? target : undefined;
  }

  /** Stops when a newer request replaced this one. */
  check() {
    if (this.cancelled()) throw new Error('cancelled');
  }

  // Drawing

  async call(from, target, depth, site, within, async) {
    const { fn, type, missing, choices, open } = target;
    const reached = type ?? missing ?? fn;
    const to = this.laneOf(type ? { file: type.file, owner: type.name } : reached);
    const remaining = this.depth - depth - 1;
    const step = { kind: 'call', from, to, text: `${reached.name}()`, async: !!async,
      site: this.place(within.file, site), target: this.place(reached.file, reached) };
    if (async) step.text = 'start ' + step.text;
    if (choices) {
      step.choices = choices;
      const others = open ? choices : choices.slice(1);
      step.detail = (open ? '' : 'or ') + (others.length > 3 ? `${others.length} others` : others.join(' or '));
      if (open && others.length > 3) step.detail = `${others.length} choices`;
    }
    let expand = false;
    if (missing) step.detail = 'no code found';
    else if (!fn || open) { /* nothing to follow */ }
    else if (this.stack.includes(fn)) step.detail = 'recursive';
    else if (!await this.makesCalls(fn)) { /* nothing more to show */ }
    else if (this.expanded.get(fn) >= remaining) step.detail = 'shown above';
    else if (remaining <= 0) step.more = true;
    else expand = true;

    this.steps.push(step);
    if (!expand) return;
    this.expanded.set(fn, remaining);
    this.stack.push(fn);
    this.steps.push({ kind: 'activate', from: to });
    await this.body(fn.body, fn, to, depth);
    this.steps.push({ kind: 'deactivate', from: to });
    this.stack.pop();
  }

  async body(nodes, fn, self, depth) {
    for (const node of nodes) {
      if (node.k === 'block') {
        await this.block(node, fn, self, depth);
        continue;
      }
      const target = await this.target(node, fn);
      if (!target) continue;
      const draw = () => this.call(self, target, depth + 1, node, fn, node.async);
      if (node.async) await this.fragment('par', 'at the same time', fn, node, draw);
      else if (node.k === 'ref') await this.fragment('opt', `when ${node.text} is run`, fn, node, draw);
      else await draw();
    }
  }

  async fragment(block, text, fn, site, draw) {
    this.steps.push({ kind: 'open', block, text, site: this.place(fn.file, site) });
    await draw();
    this.steps.push({ kind: 'end' });
  }

  async block({ block, branches }, fn, self, depth) {
    const drawn = [];
    for (let i = 0; i < branches.length; i++) {
      let branch = branches[i];
      const saved = this.steps;
      this.steps = [];
      if (branch.test) await this.body(branch.test, fn, self, depth);
      if (this.steps.length) {
        // The calls in the test of an else-if come before what is left to choose from
        const { test, ...first } = branch;
        await this.block({ block, branches: [first, ...branches.slice(i + 1)] }, fn, self, depth);
        branch = { ...branch, label: null, leaves: null };
        i = branches.length;
      } else {
        await this.body(branch.body, fn, self, depth);
      }
      const label = branch.label
        ?? (branches.length === 2 && !drawn.length ? `not (${branches[0].label})` : 'otherwise');
      if (this.steps.length) drawn.push({ ...branch, label, steps: this.steps, first: i === 0 });
      this.steps = saved;
    }
    if (!drawn.length) return;
    let kind = block;
    if (block === 'if') {
      kind = drawn.length > 1 ? 'alt' : 'opt';
      if (kind === 'opt' && drawn[0].first && drawn[0].leaves) {
        kind = 'break';
        drawn[0].label += `, then ${drawn[0].leaves}`;
      }
    }
    drawn.forEach(({ label, steps, ...site }, i) => {
      this.steps.push({ kind: i ? 'else' : 'open', block: kind, text: label, site: this.place(fn.file, site) });
      this.steps.push(...steps);
    });
    this.steps.push({ kind: 'end' });
  }

  /** Whether the body of a function draws anything. */
  makesCalls(fn) {
    fn.makesCalls ??= (async () => {
      for (const node of this.nodes(fn.body)) {
        if (await this.target(node, fn)) return true;
      }
      return false;
    })();
    return fn.makesCalls;
  }

  place(file, { line, col }) {
    return { file, line, column: col + 1 };
  }

  laneOf({ file, owner }) {
    const label = owner ?? path.basename(file, '.py');
    return this.lane(`${file}:${owner ?? ''}`, label, `${path.relative(this.root, file)}${owner ? ` ${owner}` : ''}`);
  }

  lane(key, label, longer) {
    if (!this.lanes.has(key)) {
      this.lanes.set(key, this.labels.length);
      this.labels.push(this.labels.includes(label) ? longer : label);
    }
    return this.lanes.get(key);
  }
}
Drawing.ready = new Set(); // the languages whose extension has answered

/** Draws an entry: { file, line, character } of a cursor, or the entry of an earlier drawing. */
async function read(request, cancelled) {
  const folder = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(request.entry.file));
  const root = folder?.uri.fsPath ?? path.dirname(request.entry.file);
  return new Drawing({ ...request, root }, cancelled).draw(request.entry);
}

/** Forgets the classes of the project, which may have changed since they were read. */
function refresh() {
  Drawing.classes = undefined;
}

module.exports = { read, refresh };
