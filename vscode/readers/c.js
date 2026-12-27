// Finds the calls of each function in a C file, in the order that they run, without a compiler.
//
// Macros are not expanded: one that is used like a call is reported as a call, and one that is
// followed by a block, such as TAILQ_FOREACH(...) { }, as a loop. Lines count from 1 and columns
// from 0, as in python.py, which describes the same result.

const NOT_CALLS = new Set(['if', 'while', 'for', 'switch', 'return', 'sizeof', 'do', 'else', 'case',
  '_Alignof', 'alignof', 'typeof', '__typeof__', '_Static_assert', 'static_assert', '__attribute__',
  '__declspec', '_Alignas', 'alignas', '__asm__', 'asm', '__volatile__', 'volatile', '_Generic', 'defined']);
const STATEMENTS = new Set(['if', 'while', 'for', 'switch', 'return', 'do', 'goto', 'break', 'continue']);
const LAUNCHERS = new Set(['pthread_create', 'thrd_create']);

/** Blanks what is not code, keeping every offset: comments, strings and preprocessor lines. */
function clean(text) {
  const blank = s => s.replace(/[^\n]/g, ' ');
  const code = text.replace(
    /\/\*[\s\S]*?(?:\*\/|$)|\/\/(?:\\\r?\n|[^\n])*|"(?:\\[\s\S]|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'/g,
    s => s[0] === '/' ? blank(s) : s[0] + '_'.repeat(s.length - 2) + s[0]);
  const lines = code.split('\n');
  const out = [], conditions = []; // the lines of each #if and of its branches
  let i = 0;

  /** Copies lines up to a directive that ends or continues the current #if. */
  function copy(nested) {
    const from = out.length;
    while (i < lines.length) {
      const directive = /^\s*#\s*(\w*)\s*(.*)/.exec(lines[i]);
      if (!directive) {
        out.push(lines[i++]);
      } else if (/^if/.test(directive[1])) {
        conditional(directive[1] === 'if' && /^0\s*$/.test(directive[2]));
      } else if (nested && /^(el|endif)/.test(directive[1])) {
        break;
      } else {
        do out.push(blank(lines[i])); while (/\\\r?$/.test(lines[i++]) && i < lines.length);
      }
    }
    return [from, out.length];
  }

  /**
   * Keeps every branch of an #if, as which ones are compiled is not known here. If that would
   * leave braces unmatched, only the first is kept.
   */
  function conditional(never) {
    const branches = [], from = i + 1;
    let otherwise = false;
    do {
      otherwise = /^\s*#\s*else/.test(lines[i]);
      do out.push(blank(lines[i])); while (/\\\r?$/.test(lines[i++]) && i < lines.length);
      branches.push(copy(true));
    } while (i < lines.length && !/^\s*#\s*endif/.test(lines[i]));
    if (i < lines.length) out.push(blank(lines[i++]));
    conditions.push({ from, to: i, branches: otherwise ? [...branches] : [] });
    const drop = ([from, to]) => { for (let l = from; l < to; l++) out[l] = blank(out[l]); };
    if (never) drop(branches.shift());
    const balanced = ([from, to]) => {
      let depth = 0;
      for (const c of out.slice(from, to).join('\n').replace(/[^(){}]/g, '')) {
        depth += c === '{' || c === '(' ? 1 : -1;
        if (depth < 0) return false;
      }
      return depth === 0;
    };
    if (!branches.every(balanced)) branches.slice(1).forEach(drop);
  }

  copy(false);
  return { code: out.join('\n'), conditions };
}

function read(text) {
  const { code, conditions } = clean(text);
  const codeLines = code.split('\n');
  const starts = [0];
  for (let i = code.indexOf('\n'); i >= 0; i = code.indexOf('\n', i + 1)) starts.push(i + 1);
  const tokens = [];
  let line = 1;
  for (const m of code.matchAll(/[A-Za-z_]\w*|\.?\d[\w.]*|"_*"|'_*'|->|\S/g)) {
    while (starts[line] <= m.index) line++;
    tokens.push({ text: m[0], start: m.index, end: m.index + m[0].length, line, col: m.index - starts[line - 1] });
  }
  // The token that closes each bracket
  const close = new Map(), open = [];
  tokens.forEach((t, i) => {
    if ('({['.includes(t.text)) open.push(i);
    else if (')}]'.includes(t.text) && open.length) close.set(open.pop(), i);
  });
  const is = (i, s) => tokens[i]?.text === s;
  const isName = i => /^[A-Za-z_]/.test(tokens[i]?.text ?? '');
  const after = i => (close.get(i) ?? tokens.length - 1) + 1;
  const source = (from, to) => from < to
    ? text.slice(tokens[from].start, tokens[to - 1].end).replace(/\/\*[\s\S]*?\*\/|\/\/[^\n]*/g, ' ')
      .replace(/\\\r?\n/g, ' ').replace(/\s+/g, ' ').trim() : '';
  const at = i => ({ line: tokens[i].line, col: tokens[i].col });
  const branch = (label, i, body) => ({ label, ...at(Math.min(i, tokens.length - 1)), body });
  const block = (kind, ...branches) => ({ k: 'block', block: kind, branches });

  /** The calls of an expression in tokens[from, to), innermost first. */
  function expression(from, to) {
    const question = find(from, to, '?');
    if (question >= 0) {
      let depth = 0, colon = question + 1;
      for (; colon < to; colon++) {
        if (is(colon, '?')) depth++;
        else if (is(colon, ':') && depth-- === 0) break;
        else if ('({['.includes(tokens[colon].text)) colon = after(colon) - 1;
      }
      let start = from;
      for (let i = from; i < question; i++) {
        if ('({['.includes(tokens[i].text)) i = after(i) - 1;
        else if (is(i, '=') || is(i, ',') || is(i, 'return')) start = i + 1;
      }
      return [...expression(from, question), block('if',
        branch(source(start, question), question, expression(question + 1, colon)),
        branch(null, Math.min(colon + 1, to - 1), expression(colon + 1, to)))];
    }
    const steps = [];
    for (let i = from; i < to; i++) {
      const isCall = isName(i) && is(i + 1, '(') && i + 1 < to;
      if (isCall && !NOT_CALLS.has(tokens[i].text)) {
        const end = Math.min(after(i + 1), to), name = tokens[i].text, passed = [];
        for (let a = i + 2; a < end - 1;) {
          const comma = find(a, end - 1, ','), last = comma < 0 ? end - 1 : comma;
          steps.push(...expression(a, last));
          const id = is(a, '&') ? a + 1 : a;
          if (id === last - 1 && isName(id)) {
            passed.push({ k: 'ref', name: tokens[id].text, ...at(id), text: tokens[id].text,
              async: LAUNCHERS.has(name) });
          }
          a = last + 1;
        }
        steps.push({ k: 'call', name, ...at(i), async: false, exact: false,
          ...condition(tokens[i].line, name) }, ...passed);
        i = end - 1;
      } else if (isCall && /^(sizeof|_?_?[aA]lign|_?_?typeof|__attribute|__declspec)/.test(tokens[i].text)) {
        i = after(i + 1) - 1; // not evaluated
      } else if ('({['.includes(tokens[i].text)) {
        const end = Math.min(after(i), to);
        steps.push(...(is(i, '(') && is(i + 1, '{') ? statements(i + 2, after(i + 1) - 1)
          : expression(i + 1, end - 1)));
        i = end - 1;
      }
    }
    return steps;
  }

  /** The first token with the given text that is not within brackets. */
  function find(from, to, wanted) {
    for (let i = from; i < to; i++) {
      if (is(i, wanted)) return i;
      if ('({['.includes(tokens[i].text)) i = after(i) - 1;
    }
    return -1;
  }

  function statements(from, to) {
    const steps = [];
    for (let i = from; i < to;) {
      const [found, next] = statement(i, to);
      steps.push(...found);
      i = Math.max(next, i + 1);
    }
    return steps;
  }

  /** The steps of the statement at a token, and the token after it. */
  function statement(i, to) {
    if (i >= to) return [[], to];
    const word = tokens[i].text;
    if (word === '{') return [statements(i + 1, after(i) - 1), after(i)];
    if (word === ';') return [[], i + 1];
    if (isName(i) && is(i + 1, ':') && word !== 'default') return statement(i + 2, to); // a label
    if (word === 'if' && is(i + 1, '(')) {
      const then = after(i + 1), condition = expression(i + 2, then - 1);
      const [body, next] = statement(then, to);
      const branches = [{ ...branch(source(i + 2, then - 1), i, body), leaves: leaves(then, next) }];
      if (!is(next, 'else') || next >= to) return [[...condition, block('if', ...branches)], next];
      const [other, end] = statement(next + 1, to);
      if (is(next + 1, 'if')) {
        const [first, ...others] = other.at(-1).branches;
        branches.push({ ...first, test: other.slice(0, -1) }, ...others);
      } else {
        branches.push(branch(null, next, other));
      }
      return [[...condition, block('if', ...branches)], end];
    }
    if (word === 'while' && is(i + 1, '(')) {
      const start = after(i + 1), [body, next] = statement(start, to);
      const condition = source(i + 2, start - 1);
      return [[block('loop', branch(/^(1|true)$/.test(condition) ? 'forever' : condition, i,
        [...expression(i + 2, start - 1), ...body]))], next];
    }
    if (word === 'do') {
      const [body, next] = statement(i + 1, to);
      if (!is(next, 'while') || !is(next + 1, '(')) return [body, next];
      const end = after(next + 1), condition = source(next + 2, end - 1);
      const steps = [...body, ...expression(next + 2, end - 1)];
      return [/^(0|false)$/.test(condition) ? steps : [block('loop', branch(condition, i, steps))],
        is(end, ';') ? end + 1 : end];
    }
    if (word === 'for' && is(i + 1, '(')) {
      const end = after(i + 1), first = find(i + 2, end - 1, ';');
      const second = first < 0 ? -1 : find(first + 1, end - 1, ';');
      const [body, next] = statement(end, to);
      if (second < 0) return [[block('loop', branch(source(i + 2, end - 1), i, body))], next];
      return [[...expression(i + 2, first), block('loop', branch(source(first + 1, second) || 'forever', i,
        [...expression(first + 1, second), ...body, ...expression(second + 1, end - 1)]))], next];
    }
    if (word === 'switch' && is(i + 1, '(')) {
      const start = after(i + 1), end = after(start);
      if (!is(start, '{')) return [expression(i + 2, start - 1), start];
      return [[...expression(i + 2, start - 1),
        block('if', ...cases(source(i + 2, start - 1), start + 1, end - 1))], end];
    }
    // A macro that is followed by a block is taken for a loop
    if (isName(i) && !STATEMENTS.has(word) && is(i + 1, '(') && is(after(i + 1), '{')) {
      const start = after(i + 1), [body, next] = statement(start, to);
      return [[...expression(i + 2, start - 1), block('loop', branch(source(i, start), i, body))], next];
    }
    let end = i + 1;
    for (; end < to && !is(end, ';'); end++) {
      if ('({['.includes(tokens[end].text)) end = after(end) - 1;
      else if (STATEMENTS.has(tokens[end].text) || is(end, '{')) break; // after a macro without a ;
    }
    return [expression(i, Math.min(end, to)), is(end, ';') ? end + 1 : end];
  }

  /** How the last statement of tokens[from, to) leaves, if it returns or jumps away. */
  function leaves(from, to) {
    let end = to - 1;
    if (is(from, '{')) {
      from++;
      end--;
    }
    if (!is(end, ';')) return null;
    let start = end;
    while (start > from && !';}'.includes(tokens[start - 1].text)) start--;
    if (is(start, 'return')) return 'return';
    return is(start, 'goto') ? `goto ${tokens[start + 1].text}` : null;
  }

  function cases(subject, from, to) {
    const branches = [];
    let i = from;
    while (i < to) {
      const labels = [], first = i;
      while (i < to && (is(i, 'case') || is(i, 'default'))) {
        const colon = find(i, to, ':');
        if (colon < 0) return branches;
        labels.push(is(i, 'default') ? null : source(i + 1, colon));
        i = colon + 1;
      }
      const start = i;
      while (i < to && !is(i, 'case') && !(is(i, 'default') && is(i + 1, ':'))) {
        i = '({['.includes(tokens[i].text) ? after(i) : i + 1;
      }
      const named = labels.filter(l => l);
      branches.push(branch(labels.includes(null) || !named.length ? 'otherwise'
        : `${subject} is ${named.join(' or ')}`, first, statements(start, i)));
      if (i === first) i++;
    }
    return branches;
  }

  /**
   * Whether a call is only compiled under a condition that its whole function is not under. One that
   * every branch of an #if makes is not, but only its last copy counts, which is marked as such.
   */
  function condition(line, name) {
    const around = conditions.filter(c => c.from < line && line < c.to && c.from >= definition);
    const makes = new RegExp(`\\b${name}\\s*\\(`);
    const always = around.every(({ branches }) => branches.length && branches.at(-1)[0] < line
      && branches.every(([from, to]) => makes.test(codeLines.slice(from, to).join('\n'))));
    return { conditional: !always, repeated: around.length > 0 };
  }

  let definition = 0; // the line where the current function starts
  const functions = [];
  for (let i = 0; i < tokens.length;) {
    // A declaration ends in a semicolon, and a definition in a block
    let end = i, name = -1, assigned = false;
    for (; end < tokens.length && !is(end, ';') && !is(end, '{'); end++) {
      if (is(end, '=')) assigned = true;
      if (is(end, '(')) {
        if (name < 0 && isName(end - 1) && !NOT_CALLS.has(tokens[end - 1].text)) name = end - 1;
        end = after(end) - 1;
      }
    }
    if (!is(end, '{')) {
      i = end + 1;
    } else if (is(i, 'extern') && end === i + 2) {
      i = end + 1; // extern "C" {
    } else if (name < 0 || assigned) {
      i = after(end);
    } else {
      definition = tokens[i].line;
      const last = after(end) - 1, body = statements(end + 1, last);
      const count = tokens.slice(end + 1, last).filter(t => t.text === ';').length;
      functions.push({ name: tokens[name].text, owner: null, ...at(name), first: tokens[i].line,
        last: tokens[Math.min(last, tokens.length - 1)].line, stub: false,
        static: tokens.slice(i, name).some(t => t.text === 'static'), body,
        trivial: count <= 1 && body.length === 0 });
      i = last + 1;
    }
  }
  return { functions, classes: [] };
}

module.exports = { read, clean };
