"""Writes the calls of each function in a Python file, in the order they run, as JSON.

  python.py read < FILE     the functions and classes of a file
  python.py classes ROOT    the classes of every file below a folder

Lines count from 1 and columns, in UTF-16 units as in VS Code, from 0.
"""
import ast
import json
import os
import re
import sys

LAUNCHERS = {'Thread', 'Process', 'Timer', 'submit', 'run_in_executor', 'start_new_thread',
             'to_thread', 'apply_async', 'call_soon', 'call_later', 'call_soon_threadsafe'}
TASKS = {'create_task', 'ensure_future', 'gather', 'run_coroutine_threadsafe'}
SKIPPED = {'node_modules', 'site-packages', 'venv', 'env', 'build', 'dist', '__pycache__'}


class Reader:
    def __init__(self, text):
        self.lines = text.split('\n')
        self.functions = []
        self.classes = []

    def column(self, line, offset):
        """Converts a column that counts UTF-8 bytes."""
        before = self.lines[line - 1].encode()[:offset].decode(errors='ignore')
        return len(before.encode('utf-16-le')) // 2

    def at(self, node):
        return {'line': node.lineno, 'col': self.column(node.lineno, node.col_offset)}

    def name_of(self, node):
        """The name that a call or reference ends in, and where that name is."""
        if isinstance(node, ast.Name):
            return node.id, self.at(node)
        if isinstance(node, ast.Attribute):
            start = node.end_col_offset - len(node.attr.encode())
            return node.attr, {'line': node.end_lineno, 'col': self.column(node.end_lineno, start)}
        return None, None

    def declared(self, node):
        """Where the name in a def or class statement is."""
        line = self.lines[node.lineno - 1]
        match = re.compile(r'(?:async\s+)?(?:def|class)\s+').match(line, self.at(node)['col'])
        return {'line': node.lineno, 'col': match.end() if match else self.at(node)['col']}

    # Declarations

    def declarations(self, body, owner):
        for node in body:
            for inner in declared_in(node):
                if isinstance(inner, ast.ClassDef):
                    self.classes.append({'name': inner.name, **self.declared(inner),
                                         'bases': [self.name_of(b)[1] for b in inner.bases
                                                   if self.name_of(b)[1]]})
                    self.declarations(inner.body, inner.name)
                else:
                    self.function(inner, owner)
                    self.declarations(inner.body, owner)

    def function(self, node, owner):
        body = node.body
        if isinstance(body[0], ast.Expr) and isinstance(getattr(body[0], 'value', None), ast.Constant):
            body = body[1:]  # the docstring, or ...
        stub = not body or (len(body) == 1 and (isinstance(body[0], ast.Pass) or raises_abstract(body[0])))
        stub = stub or any(last_name(d) == 'abstractmethod' for d in node.decorator_list)
        steps = self.statements(body)
        self.functions.append({
            'name': node.name, 'owner': owner, **self.declared(node),
            'first': min([node.lineno] + [d.lineno for d in node.decorator_list]),
            'last': node.end_lineno, 'stub': stub, 'body': steps,
            'trivial': len(body) <= 1 and not any(isinstance(n, (ast.Call, ast.Await, ast.Yield, ast.YieldFrom))
                                                  for s in body for n in ast.walk(s))})

    # Steps

    def statements(self, body):
        return [step for node in body for step in self.scan(node)]

    def scan(self, node):
        if node is None or isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
            return []
        special = getattr(self, 'scan_' + type(node).__name__, None)
        if special:
            return special(node)
        return self.children(node)

    def children(self, *nodes):
        return [step for node in nodes for child in ast.iter_child_nodes(node) for step in self.scan(child)]

    def text(self, node):
        return ' '.join(ast.unparse(node).split())

    def branch(self, label, node, body):
        return {'label': label, **self.at(node), 'body': body}

    def block(self, kind, *branches):
        return {'k': 'block', 'block': kind, 'branches': list(branches)}

    def scan_Call(self, node):
        name, place = self.name_of(node.func)
        steps = self.scan(node.func.value) if isinstance(node.func, ast.Attribute) else (
            [] if name else self.scan(node.func))
        references = []
        for argument in [*node.args, *(k.value for k in node.keywords)]:
            value = argument.value if isinstance(argument, ast.Starred) else argument
            found = self.scan(value)
            if name in TASKS and isinstance(value, ast.Call) and found:
                found[-1]['async'] = True
            steps += found
            passed, where = self.name_of(value)
            if passed:
                references.append({'k': 'ref', 'name': passed, **where, 'text': self.text(value),
                                   'async': name in LAUNCHERS})
        if name:
            base = node.func.value if isinstance(node.func, ast.Attribute) else None
            steps.append({'k': 'call', 'name': name, **place, 'async': False,
                          'exact': isinstance(base, ast.Call) and last_name(base.func) == 'super'})
        return steps + references

    def scan_Assign(self, node):
        return self.scan(node.value) + [s for t in node.targets for s in self.scan(t)]

    def scan_AnnAssign(self, node):
        return self.scan(node.value) + self.scan(node.target)

    def scan_Lambda(self, node):
        return [self.block('opt', self.branch('when the lambda is run', node, self.scan(node.body)))]

    def scan_IfExp(self, node):
        test = self.text(node.test)
        return self.scan(node.test) + [self.block(
            'if', self.branch(test, node.body, self.scan(node.body)),
            self.branch(None, node.orelse, self.scan(node.orelse)))]

    def scan_If(self, node):
        branches = [self.if_branch(node)]
        rest = node.orelse
        while len(rest) == 1 and isinstance(rest[0], ast.If):
            branches.append({**self.if_branch(rest[0]), 'test': self.scan(rest[0].test)})
            rest = rest[0].orelse
        if rest:
            branches.append(self.branch(None, rest[0], self.statements(rest)))
        return self.scan(node.test) + [self.block('if', *branches)]

    def if_branch(self, node):
        last = node.body[-1]
        leaves = 'return' if isinstance(last, ast.Return) else 'raise' if isinstance(last, ast.Raise) else None
        return {**self.branch(self.text(node.test), node, self.statements(node.body)), 'leaves': leaves}

    def loop(self, label, node, body):
        return self.block('loop', self.branch(label, node, body))

    def scan_For(self, node):
        return self.scan(node.iter) + [self.loop('each of ' + self.text(node.iter), node,
                                                 self.statements(node.body))] + self.statements(node.orelse)

    scan_AsyncFor = scan_For

    def scan_While(self, node):
        forever = isinstance(node.test, ast.Constant) and node.test.value
        return [self.loop('forever' if forever else self.text(node.test), node,
                          self.scan(node.test) + self.statements(node.body))] + self.statements(node.orelse)

    def comprehension(self, node, *results):
        steps = [step for result in results for step in self.scan(result)]
        for generator in reversed(node.generators):
            steps = self.scan(generator.iter) + [self.loop(
                'each of ' + self.text(generator.iter), generator.iter,
                [s for test in generator.ifs for s in self.scan(test)] + steps)]
        return steps

    def scan_ListComp(self, node):
        return self.comprehension(node, node.elt)

    scan_SetComp = scan_GeneratorExp = scan_ListComp

    def scan_DictComp(self, node):
        return self.comprehension(node, node.key, node.value)

    def scan_Try(self, node):
        steps = self.statements(node.body)
        for handler in node.handlers:
            what = self.text(handler.type) if handler.type else 'anything'
            steps.append(self.block('opt', self.branch(f'if {what} is raised', handler,
                                                       self.statements(handler.body))))
        return steps + self.statements(node.orelse) + self.statements(node.finalbody)

    scan_TryStar = scan_Try

    def scan_Match(self, node):
        subject = self.text(node.subject)
        return self.scan(node.subject) + [self.block('if', *(
            self.branch(None if not case.guard and self.text(case.pattern) == '_'
                        else f'{subject} is {self.text(case.pattern)}'
                        + (f' if {self.text(case.guard)}' if case.guard else ''), case.pattern,
                        self.scan(case.guard) + self.statements(case.body)) for case in node.cases))]


def declared_in(node):
    """The outermost functions and classes in a statement, such as a def below an if."""
    if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
        yield node
    elif isinstance(node, (ast.stmt, ast.ExceptHandler, getattr(ast, 'match_case', ast.stmt))):
        for child in ast.iter_child_nodes(node):
            yield from declared_in(child)


def last_name(node):
    if isinstance(node, ast.Subscript):
        node = node.value
    return node.attr if isinstance(node, ast.Attribute) else getattr(node, 'id', None)


def raises_abstract(node):
    if not isinstance(node, ast.Raise) or node.exc is None:
        return False
    return last_name(node.exc.func if isinstance(node.exc, ast.Call) else node.exc) == 'NotImplementedError'


def read(text):
    reader = Reader(text)
    reader.declarations(ast.parse(text).body, None)
    return {'functions': reader.functions, 'classes': reader.classes}


def classes(root):
    """The classes below a folder that have a base, with the methods that they define."""
    found = []
    for folder, folders, files in os.walk(root):
        folders[:] = sorted(f for f in folders if f not in SKIPPED and not f.startswith('.'))
        for name in sorted(files):
            if not name.endswith('.py'):
                continue
            path = os.path.join(folder, name)
            try:
                with open(path, encoding='utf-8') as file:
                    text = file.read()
                if not re.search(r'^\s*class\s+\w+\s*[(\[]', text, re.M):
                    continue
                tree = ast.parse(text)
            except (OSError, SyntaxError, ValueError, RecursionError):
                continue
            for node in ast.walk(tree):
                if isinstance(node, ast.ClassDef) and node.bases:
                    found.append({'name': node.name, 'file': path,
                                  'bases': [b for b in map(last_name, node.bases) if b],
                                  'methods': [m.name for m in node.body
                                              if isinstance(m, (ast.FunctionDef, ast.AsyncFunctionDef))]})
    return found


if __name__ == '__main__':
    sys.setrecursionlimit(5000)
    if sys.argv[1] == 'read':
        source = sys.stdin.buffer.read().decode('utf-8').replace('\r\n', '\n')
        try:
            result = read(source)
        except SyntaxError as e:
            sys.exit(f'line {e.lineno}: {e.msg} (read with Python {sys.version.split()[0]})')
    else:
        result = classes(sys.argv[2])
    json.dump(result, sys.stdout)
