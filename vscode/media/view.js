// Draws the diagram that the extension sends, and asks it to open code or to draw again.
(() => {
  const vscode = acquireVsCodeApi();
  const SVG = 'http://www.w3.org/2000/svg';
  const HEAD = 44, MARGIN = 20, BAR = 5, PAD = 10;

  let diagram; // as sent by the extension
  let zoom = 1, width = 0, height = 0;
  let items = []; // what search looks through: { text, node }
  let found = [], current = -1;

  // The page

  const el = (tag, attributes = {}, ...children) => {
    const node = document.createElement(tag);
    Object.assign(node, attributes);
    node.append(...children);
    return node;
  };
  const button = (text, title, onclick) => el('button', { textContent: text, title, onclick });
  const svg = (tag, attributes = {}, parent) => {
    const node = document.createElementNS(SVG, tag);
    for (const [name, value] of Object.entries(attributes)) node.setAttribute(name, value);
    parent?.append(node);
    return node;
  };

  const depthLabel = el('span');
  const less = button('−', 'Show fewer calls deep', () => redraw({ depth: diagram.depth - 1 }));
  const more = button('+', 'Show more calls deep', () => redraw({ depth: diagram.depth + 1 }));
  const chips = el('span', { className: 'group' });
  const search = el('input', { type: 'search', placeholder: 'Search', ariaLabel: 'Search the diagram' });
  const count = el('span', { id: 'count' });
  const zoomLabel = button('100%', 'Back to 100%', () => setZoom(1));
  const problemsButton = button('', 'What the diagram may be missing', () => {
    problems.textContent = problems.textContent ? '' : problemText();
  });
  const bar = el('div', { id: 'bar' },
    el('span', { className: 'group' }, 'Depth', less, depthLabel, more), chips,
    el('span', { className: 'group' }, search,
      button('↑', 'Previous match (Shift+Enter)', () => step(-1)),
      button('↓', 'Next match (Enter)', () => step(1)), count),
    el('span', { className: 'group' },
      button('−', 'Zoom out', () => setZoom(zoom / 1.2)), zoomLabel,
      button('+', 'Zoom in', () => setZoom(zoom * 1.2)),
      button('Fit', 'Fit the whole diagram', fit)),
    problemsButton);
  const message = el('div', { id: 'message', role: 'status', textContent: 'Reading the code…' });
  const problems = el('div', { id: 'problems' });
  const head = svg('svg', { id: 'head' }), body = svg('svg', { id: 'body' });
  const scroll = el('div', { id: 'scroll' }, head, body);
  bar.hidden = true;
  document.body.append(bar, message, problems, scroll);

  window.addEventListener('message', ({ data }) => {
    scroll.classList.toggle('loading', data.type === 'loading');
    if (data.type === 'loading') {
      message.className = '';
      message.textContent = 'Reading the code…';
    } else if (data.type === 'error') {
      message.className = 'error';
      message.textContent = data.message;
    } else if (data.type === 'diagram') {
      message.textContent = '';
      const same = diagram?.name === data.diagram.name;
      diagram = data.diagram;
      show(same);
    }
  });

  function redraw({ depth = diagram.depth, assumed = diagram.assumed }) {
    vscode.postMessage({ type: 'redraw', depth, assumed });
  }

  function show(same) {
    bar.hidden = false;
    depthLabel.textContent = diagram.depth;
    less.disabled = diagram.depth <= 1;
    more.disabled = !diagram.steps.some(s => s.more);
    chips.replaceChildren(...diagram.assumed.map(name =>
      button(`${name} ✕`, `Stop assuming ${name} behind interfaces`,
        () => redraw({ assumed: diagram.assumed.filter(other => other !== name) }))));
    const missing = diagram.errors.length + diagram.dynamic.length + (diagram.unresolved ?? []).length;
    problemsButton.hidden = missing === 0;
    problemsButton.textContent = `⚠ ${missing}`;
    problems.textContent = '';
    draw();
    if (!same) {
      zoom = 1;
      scroll.scrollTo(0, 0);
    }
    setZoom(zoom);
    find();
    vscode.postMessage({ type: 'drawn', name: diagram.name, depth: diagram.depth, items: items.length });
  }

  function problemText() {
    const list = (title, lines) =>
      lines.length ? `${title}\n${lines.map(line => `  ${line}`).join('\n')}\n` : '';
    return list('Not followed, called through a variable:', diagram.dynamic)
      + list('Code that did not compile, so calls may be missing. If imports fail, run go mod download:',
        diagram.errors)
      + list('Not drawn, as the language extension does not know them. These are mostly macros, calls into '
        + 'libraries that are not installed, and C code that an #if leaves out:', diagram.unresolved ?? []);
  }

  // Layout and drawing

  const canvas = document.createElement('canvas').getContext('2d');
  const measure = text => Math.ceil(canvas.measureText(text).width);
  const labelOf = s => s.text + (s.detail && !s.more ? ` [${s.detail}]` : '') + (s.more ? '  +' : '');

  /** Spaces the lanes so that the text between them fits. */
  function placeLanes() {
    const widths = diagram.lanes.map(name => Math.max(70, measure(name) + 24));
    const gaps = widths.map((w, i) => (w + (widths[i + 1] ?? w)) / 2 + 24);
    const spans = [];
    for (const s of diagram.steps) {
      if (s.kind === 'note') {
        gaps[s.from] = Math.max(gaps[s.from], measure(s.text) + 60);
      } else if (s.kind === 'call' && s.from === s.to) {
        gaps[s.from] = Math.max(gaps[s.from], measure(labelOf(s)) + 80);
      } else if (s.kind === 'call') {
        spans.push([Math.min(s.from, s.to), Math.max(s.from, s.to), measure(labelOf(s)) + 60]);
      }
    }
    spans.sort((a, b) => (a[1] - a[0]) - (b[1] - b[0]));
    for (const [first, last, needed] of spans) {
      let room = 0;
      for (let i = first; i < last; i++) room += gaps[i];
      if (room < needed) gaps[last - 1] += needed - room;
    }
    const xs = [MARGIN + 40 + widths[0] / 2];
    for (let i = 1; i < widths.length; i++) xs.push(xs[i - 1] + gaps[i - 1]);
    return { widths, xs };
  }

  function draw() {
    canvas.font = `13px ${getComputedStyle(document.documentElement)
      .getPropertyValue('--vscode-editor-font-family') || 'monospace'}`;
    const { widths, xs } = placeLanes();
    items = [];
    head.replaceChildren();
    body.replaceChildren();
    const lines = svg('g', {}, body), bars = svg('g', {}, body), blocks = svg('g', {}, body);
    const calls = svg('g', {}, body);

    let y = 10, right = xs.at(-1) + widths.at(-1) / 2;
    const active = xs.map(() => []); // where the bars of each lane began
    const open = [];                 // the blocks around the current step
    const reach = (from, to) => {
      right = Math.max(right, to);
      const block = open.at(-1);
      if (block) {
        block.left = Math.min(block.left, from);
        block.right = Math.max(block.right, to);
      }
    };
    /** The side of a lane, or of its bar, that faces a direction. */
    const edge = (lane, side) => {
      const bars = active[lane].length;
      return xs[lane] + (side > 0 ? (bars ? bars * BAR : 0) : (bars ? -BAR : 0));
    };
    const condition = (block, s, top) => {
      const g = link(blocks, s, s.text);
      block.labels.push({ g, top });
      const text = s.text.length > 90 ? `[${s.text.slice(0, 90)}…]` : `[${s.text}]`;
      block.needed = Math.max(block.needed, measure(text));
      svg('text', { y: top + 15 }, g).textContent = text;
    };

    for (const s of diagram.steps) {
      switch (s.kind) {
        case 'call': y = drawCall(s, y); break;
        case 'note': {
          const x = xs[s.from] + 14 + active[s.from].length * BAR, w = measure(s.text) + 16;
          const g = link(calls, s, s.text);
          g.classList.add('note');
          svg('rect', { x, y: y + 4, width: w, height: 22, rx: 3 }, g);
          svg('text', { x: x + 8, y: y + 19 }, g).textContent = s.text;
          hit(g, x, y + 4, w, 22);
          reach(xs[s.from], x + w);
          y += 34;
          break;
        }
        case 'activate': active[s.from].push(y - 6); break;
        case 'deactivate': {
          const top = active[s.from].pop(), level = active[s.from].length;
          svg('rect', { class: 'active', x: xs[s.from] - BAR + level * BAR, y: top,
            width: 2 * BAR, height: Math.max(8, y - top) }, bars);
          y += 6;
          break;
        }
        case 'open': {
          const block = { kind: s.block, top: y + 4, left: Infinity, right: -Infinity, needed: 0,
            labels: [], dividers: [] };
          open.push(block);
          condition(block, s, y + 4);
          y += 32;
          break;
        }
        case 'else': {
          const block = open.at(-1);
          y += 4;
          block.dividers.push(y);
          condition(block, s, y);
          y += 28;
          break;
        }
        case 'end': y = closeBlock(open.pop(), y); break;
      }
    }

    function drawCall(s, top) {
      const self = s.from === s.to, label = labelOf(s), w = measure(label);
      const g = link(calls, s, label);
      if (s.async) g.classList.add('async');
      const text = svg('text', {}, g);
      text.append(s.text);
      if (s.detail && !s.more) svg('tspan', { class: 'detail' }, text).textContent = ` [${s.detail}]`;
      let x, line, end;
      if (self) {
        x = edge(s.from, 1);
        line = top + 10;
        text.setAttribute('x', x + 34);
        text.setAttribute('y', line + 10);
        svg('path', { class: 'arrow', d: `M${x} ${line} h26 v12 H${x + 5 + BAR}` }, g);
        tip(g, x + BAR, line + 12, -1, s.async);
        hit(g, x, line - 5, w + 40, 24);
        reach(xs[s.from], x + 40 + w);
        extras(s, g, x + 34, w, line + 10);
        return line + 24;
      }
      const side = s.to > s.from ? 1 : -1;
      x = edge(s.from, side);
      end = edge(s.to, -side);
      line = top + 24;
      const start = Math.min(x, end) + (Math.abs(end - x) - w) / 2;
      text.setAttribute('x', start);
      text.setAttribute('y', line - 6);
      svg('path', { class: 'arrow', d: `M${x} ${line} H${end - side * 5}` }, g);
      tip(g, end, line, side, s.async);
      hit(g, Math.min(x, end), line - 20, Math.abs(end - x), 24);
      reach(Math.min(xs[s.from], xs[s.to]), Math.max(xs[s.from], xs[s.to]));
      extras(s, g, start, w, line - 6);
      return line + 10;
    }

    /** Adds what can be done with a call: choosing an implementation, or going deeper. */
    function extras(s, g, x, w, base) {
      if (s.more) {
        const plus = svg('g', { class: 'more' }, calls);
        svg('text', { x: x + w - measure('+'), y: base }, plus).textContent = '+';
        svg('rect', { class: 'hit', x: x + w - 16, y: base - 13, width: 24, height: 18 }, plus);
        act(plus, 'Show one more level of calls', () => redraw({ depth: diagram.depth + 1 }));
      }
      if (s.choices) {
        g.classList.add('choose');
      }
    }

    function closeBlock(block, bottom) {
      const left = Math.min(block.left, xs.at(-1)) - PAD;
      const tag = measure(block.kind) + 14;
      const rightEdge = Math.max(block.right + PAD, left + tag + block.needed + 24);
      const box = svg('rect', { class: 'block', x: left, y: block.top, width: rightEdge - left,
        height: bottom + 4 - block.top, rx: 3 });
      blocks.prepend(box);
      svg('rect', { class: 'tag', x: left, y: block.top, width: tag, height: 18, rx: 3 }, blocks);
      svg('text', { class: 'kind', x: left + 7, y: block.top + 13 }, blocks).textContent = block.kind;
      for (const y of block.dividers) {
        svg('line', { class: 'divider', x1: left, x2: rightEdge, y1: y, y2: y }, blocks);
      }
      for (const { g, top } of block.labels) {
        const text = g.querySelector('text'), x = left + tag + 8;
        text.setAttribute('x', x);
        hit(g, x - 3, top + 1, measure(text.textContent) + 6, 20);
      }
      reach(left, rightEdge);
      return bottom + 12;
    }

    width = Math.max(right, ...xs) + MARGIN;
    height = y + 24;
    xs.forEach((x, i) => {
      svg('line', { class: 'lane', x1: x, x2: x, y1: 0, y2: height }, lines);
      const w = widths[i], g = svg('g', {}, head);
      svg('rect', { class: 'box', x: x - w / 2, y: 8, width: w, height: 26, rx: 4 }, g);
      svg('text', { x: x - measure(diagram.lanes[i]) / 2, y: 26 }, g).textContent = diagram.lanes[i];
    });
  }

  function tip(g, x, y, side, isOpen) {
    const d = `M${x - side * 8} ${y - 4} L${x} ${y} L${x - side * 8} ${y + 4}` + (isOpen ? '' : ' Z');
    svg('path', { class: isOpen ? 'open tip' : 'tip', d }, g);
  }

  function hit(g, x, y, w, h) {
    g.prepend(svg('rect', { class: 'hit', x, y, width: Math.max(w, 0), height: h }));
  }

  /** Makes a group that opens the code of a step. */
  function link(parent, s, text) {
    const g = svg('g', {}, parent);
    items.push({ text: text.toLowerCase(), node: g });
    if (s.choices) {
      act(g, `Choose which one to follow: ${s.choices.join(', ')}`, e => e.metaKey || e.ctrlKey
        ? go(s.target) : choose(s, g));
    } else if (s.site) {
      const where = `${s.site.file.split('/').pop()}:${s.site.line}`;
      act(g, s.target ? `${where}\n⌘-click to open what it reaches`
        : s.text.length > 90 ? `${s.text}\n${where}` : where,
        e => go((e.metaKey || e.ctrlKey) && s.target ? s.target : s.site));
    }
    return g;
  }

  function act(g, title, action) {
    g.classList.add('link');
    g.setAttribute('tabindex', 0);
    g.setAttribute('role', 'button');
    svg('title', {}, g).textContent = title;
    g.addEventListener('click', action);
    g.addEventListener('keydown', e => {
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault();
        action(e);
      }
    });
  }

  function go(place) {
    vscode.postMessage({ type: 'open', place });
  }

  /** Lists the implementations of an interface's method over the diagram. */
  function choose(s, g) {
    document.querySelector('dialog')?.remove();
    const dialog = el('dialog', {}, el('p', { textContent: `${s.text} can reach:` }));
    const others = diagram.assumed.filter(name => !s.choices.includes(name));
    const list = el('span', { className: 'group' }, ...s.choices.map(name =>
      button(name, `Follow ${name}`, () => {
        dialog.close();
        redraw({ assumed: [...others, name] });
      })));
    list.style.flexWrap = 'wrap';
    const openCall = button('Open the call', 'Go to the code of the call', () => {
      dialog.close();
      go(s.site);
    });
    dialog.append(list, el('p', {}, openCall));
    dialog.addEventListener('close', () => {
      dialog.remove();
      g.focus();
    });
    dialog.addEventListener('click', e => { if (e.target === dialog) dialog.close(); });
    document.body.append(dialog);
    dialog.showModal();
  }

  // Zoom and search

  function setZoom(next, atX = scroll.clientWidth / 2, atY = scroll.clientHeight / 2) {
    const before = zoom;
    zoom = Math.min(4, Math.max(0.1, next));
    zoomLabel.textContent = `${Math.round(zoom * 100)}%`;
    for (const [node, h] of [[head, HEAD], [body, height]]) {
      node.setAttribute('viewBox', `0 0 ${width} ${h}`);
      node.setAttribute('width', width * zoom);
      node.setAttribute('height', h * zoom);
    }
    scroll.scrollLeft = (scroll.scrollLeft + atX) * zoom / before - atX;
    scroll.scrollTop = (scroll.scrollTop + atY) * zoom / before - atY;
  }

  function fit() {
    setZoom(Math.min(1, scroll.clientWidth / width, scroll.clientHeight / (height + HEAD)));
    scroll.scrollTo(0, 0);
  }

  scroll.addEventListener('wheel', e => {
    if (!e.ctrlKey && !e.metaKey) return; // a pinch arrives with ctrlKey set
    e.preventDefault();
    const box = scroll.getBoundingClientRect();
    setZoom(zoom * Math.exp(-e.deltaY / 200), e.clientX - box.left, e.clientY - box.top);
  }, { passive: false });

  function find() {
    const wanted = search.value.trim().toLowerCase();
    items.forEach(({ node }) => node.classList.remove('found', 'current'));
    found = wanted ? items.filter(({ text }) => text.includes(wanted)) : [];
    found.forEach(({ node }) => node.classList.add('found'));
    current = -1;
    count.textContent = wanted ? `${found.length} found` : '';
  }

  function step(direction) {
    if (found.length === 0) return;
    found[current]?.node.classList.remove('current');
    current = current < 0 && direction < 0 ? found.length - 1
      : (current + direction + found.length) % found.length;
    const { node } = found[current];
    node.classList.add('current');
    node.scrollIntoView({ block: 'center', inline: 'center' });
    count.textContent = `${current + 1} of ${found.length}`;
  }

  search.addEventListener('input', () => {
    find();
    step(1);
  });
  search.addEventListener('keydown', e => {
    if (e.key === 'Enter') step(e.shiftKey ? -1 : 1);
    if (e.key === 'Escape') {
      search.value = '';
      find();
    }
  });
  window.addEventListener('keydown', e => {
    if ((e.metaKey || e.ctrlKey) && e.key === 'f' && !bar.hidden) {
      e.preventDefault();
      search.select();
    }
  });

  vscode.postMessage({ type: 'ready' });
})();
