package main

import (
	"fmt"
	"go/ast"
	"go/token"
	"go/types"
	"regexp"
	"slices"
	"strings"

	"golang.org/x/tools/go/types/typeutil"
)

const maxLabel = 70

// diagram collects the steps of a sequence diagram.
type diagram struct {
	src      *source
	channels *channels
	maxDepth int
	excluded *regexp.Regexp
	assumed  []string
	home     *types.Package // whose names need no qualifier

	lanes    map[string]int // the position in labels by the full name
	labels   []string
	steps    []step
	arrows   int
	expanded map[*types.Func]int // the depth that was left when drawn
	stack    []*types.Func
	hasCalls map[*types.Func]bool
	literals map[*types.Var]bool // variables whose function literal was drawn

	undecided, dynamic []string
}

func newDiagram(src *source, depth int, excluded *regexp.Regexp) *diagram {
	return &diagram{src: src, channels: findChannels(src), maxDepth: depth, excluded: excluded,
		lanes: map[string]int{}, expanded: map[*types.Func]int{}, hasCalls: map[*types.Func]bool{},
		literals: map[*types.Var]bool{}}
}

// assume sets the types that calls to an interface are taken to reach.
func (d *diagram) assume(names []string) error {
	for _, name := range names {
		if !slices.ContainsFunc(d.src.types, func(t *types.Named) bool {
			return t.Obj().Name() == name
		}) {
			return fmt.Errorf("-impl type not found in the source: %s", name)
		}
	}
	d.assumed = names
	return nil
}

func (d *diagram) draw(entry *types.Func) {
	d.home = entry.Pkg()
	d.call(d.lane("", "Caller"), target{fn: entry}, 0, false, entry.Pos())
}

// target is what a call reaches: a function with a body, or an interface's method and the
// implementations to choose from.
type target struct {
	fn    *types.Func
	impls []*types.Func
}

// resolve finds what a call reaches in the module, if anything.
func (d *diagram) resolve(fn *types.Func, on types.Type) (target, bool) {
	fn = fn.Origin()
	recv := fn.Signature().Recv()
	if recv == nil || !types.IsInterface(recv.Type()) {
		f := d.src.bodies[fn]
		return target{fn: fn}, f != nil && !f.isTrivial() && !d.isExcluded(fn)
	}

	// The receiver may be a wider interface than the one that declares the method
	iface := recv.Type().Underlying().(*types.Interface)
	if on != nil {
		if _, generic := types.Unalias(on).(*types.TypeParam); !generic && types.IsInterface(on) {
			iface = on.Underlying().(*types.Interface)
		}
	}
	impls := d.src.implementations(iface, fn)
	for _, impl := range impls {
		if slices.Contains(d.assumed, receiver(impl)) {
			return target{fn: impl}, !d.src.bodies[impl].isTrivial() && !d.isExcluded(impl)
		}
	}
	if !d.inModule(fn.Pkg()) || d.isExcluded(fn) {
		return target{}, false // such as error or io.Reader, which most likely is not ours
	}
	if len(impls) > 0 && !slices.ContainsFunc(impls, func(impl *types.Func) bool {
		return !d.src.bodies[impl].isTrivial()
	}) {
		return target{}, false
	}
	if len(impls) == 1 {
		return target{fn: impls[0]}, !d.isExcluded(impls[0])
	}
	return target{fn, impls}, true
}

func (d *diagram) inModule(pkg *types.Package) bool {
	return pkg != nil && d.src.packages[pkg]
}

func (d *diagram) isExcluded(fn *types.Func) bool {
	return d.excluded != nil && d.excluded.MatchString(strings.TrimPrefix(receiver(fn)+"."+fn.Name(), "."))
}

// call draws the arrow for a call and, depth permitting, the calls that its body makes.
func (d *diagram) call(from int, t target, depth int, async bool, site token.Pos) {
	to := d.laneOf(t.fn)
	remaining := d.maxDepth - depth - 1
	seen, wasDrawn := d.expanded[t.fn]
	drawn := step{Kind: "call", From: from, To: to, Text: t.fn.Name() + "()", Async: async,
		Site: d.src.place(site), Target: d.src.place(t.fn.Pos())}
	expand := false
	switch f := d.src.bodies[t.fn]; {
	case f == nil:
		drawn.Detail, drawn.Choices = d.choices(t)
	case f.decl.Body == nil:
		drawn.Detail = "no Go code"
	case slices.Contains(d.stack, t.fn):
		drawn.Detail = "recursive"
	case !d.makesCalls(t.fn):
	case wasDrawn && seen >= remaining:
		drawn.Detail = "shown above"
	case remaining <= 0:
		drawn.Detail, drawn.More = "more, raise -depth", true
	default:
		expand = true
	}

	if async {
		drawn.Text = "go " + drawn.Text
	}
	d.arrows++
	d.add(drawn)
	if expand {
		d.expanded[t.fn] = remaining
		d.add(step{Kind: "activate", From: to})
		d.body(t.fn, to, depth, false)
		d.add(step{Kind: "deactivate", From: to})
	}
}

// choices describes the implementations that a call was not followed into.
func (d *diagram) choices(t target) (string, []string) {
	if len(t.impls) == 0 {
		return "no implementation here", nil
	}
	var names []string
	for _, impl := range t.impls {
		names = append(names, receiver(impl))
	}
	all := strings.Join(names, ", ")
	d.undecided = append(d.undecided, receiver(t.fn)+"."+t.fn.Name()+": "+all)
	if len(names) > 3 {
		return fmt.Sprintf("%d implementations", len(names)), names
	}
	return strings.Join(names, " or "), names
}

func (d *diagram) makesCalls(fn *types.Func) bool {
	result, known := d.hasCalls[fn]
	if !known {
		result = len(d.capture(func() { d.body(fn, 0, 0, true) })) > 0
		d.hasCalls[fn] = result
	}
	return result
}

// body adds the calls of a function; a probe only finds out whether there are any.
func (d *diagram) body(fn *types.Func, self int, depth int, probe bool) {
	f := d.src.bodies[fn]
	d.stack = append(d.stack, fn)
	s := &scanner{diagram: d, info: f.info, self: self, depth: depth, probe: probe}
	s.function(f.decl.Body)
	d.stack = d.stack[:len(d.stack)-1]
}

func (d *diagram) add(s step) { d.steps = append(d.steps, s) }

func (d *diagram) capture(action func()) []step {
	saved := d.steps
	d.steps = nil
	action()
	steps := d.steps
	d.steps = saved
	return steps
}

func (d *diagram) fragment(block, label string, site token.Pos, action func()) bool {
	steps := d.capture(action)
	if len(steps) == 0 {
		return false
	}
	d.add(step{Kind: "open", Block: block, Text: label, Site: d.src.place(site)})
	d.steps = append(d.steps, steps...)
	d.add(step{Kind: "end"})
	return true
}

func (d *diagram) laneOf(fn *types.Func) int {
	pkg, name := fn.Pkg(), receiver(fn)
	if name == "" {
		return d.lane(pkg.Path(), "package "+pkg.Name())
	}
	label := name
	if pkg != d.home {
		label = pkg.Name() + "." + name
	}
	return d.lane(pkg.Path()+"."+name, label)
}

func (d *diagram) lane(key, label string) int {
	if _, known := d.lanes[key]; !known {
		if slices.Contains(d.labels, label) {
			label = key
		}
		d.lanes[key] = len(d.labels)
		d.labels = append(d.labels, label)
	}
	return d.lanes[key]
}

// shorten fits text on one line of a label.
func shorten(text string) string {
	runes := []rune(strings.Join(strings.Fields(text), " "))
	if len(runes) > maxLabel {
		return string(runes[:maxLabel]) + "…"
	}
	return string(runes)
}

// escape replaces the characters that Mermaid gives a meaning to with its entity codes.
var escape = strings.NewReplacer("#", "#35;", ";", "#59;", "<", "#lt;", ">", "#gt;").Replace

// scanner adds the calls of one function in the order that they run.
type scanner struct {
	*diagram
	info     *types.Info
	self     int
	depth    int
	probe    bool
	deferred []func()
}

// function scans a body, followed by what it deferred.
func (s *scanner) function(body *ast.BlockStmt) {
	outer := s.deferred
	s.deferred = nil
	s.scan(body)
	deferred := s.deferred
	s.deferred = outer
	s.fragment("opt", "on return, deferred", body.Rbrace, func() {
		for _, run := range slices.Backward(deferred) {
			run()
		}
	})
}

func (s *scanner) emit(t target, async bool, site token.Pos) {
	if s.probe {
		s.add(step{})
	} else {
		s.call(s.self, t, s.depth+1, async, site)
	}
}

func (s *scanner) scan(node ast.Node) {
	ast.Inspect(node, func(n ast.Node) bool {
		switch n := n.(type) {
		case *ast.CallExpr:
			s.prepare(n)(false)
		case *ast.DeferStmt:
			run := s.prepare(n.Call)
			s.deferred = append(s.deferred, func() { run(false) })
		case *ast.GoStmt:
			run := s.prepare(n.Call)
			s.goroutine(n.Call.Fun, func() { run(true) })
		case *ast.FuncLit:
			s.fragment("opt", "when the function is run", n.Pos(), func() { s.function(n.Body) })
		case *ast.SendStmt:
			s.scanAll(n.Chan, n.Value)
			s.signal("send to", n.Chan, n.Pos())
		case *ast.UnaryExpr:
			s.scan(n.X)
			if n.Op == token.ARROW {
				s.origin("receives from "+types.ExprString(n.X)+", ", n.X)
			}
		case *ast.AssignStmt:
			if len(n.Lhs) != len(n.Rhs) {
				return true
			}
			for i, value := range n.Rhs {
				s.scan(n.Lhs[i])
				s.assign(n.Lhs[i], value)
			}
		case *ast.ValueSpec:
			for i, value := range n.Values {
				s.assign(n.Names[min(i, len(n.Names)-1)], value)
			}
		case *ast.SelectorExpr:
			s.scan(n.X)
			s.reference(n, n.Sel)
		case *ast.Ident:
			s.reference(n, n)
		case *ast.IfStmt:
			s.ifStmt(n)
		case *ast.ForStmt:
			s.scanAll(n.Init)
			label := "forever"
			if n.Cond != nil {
				label = types.ExprString(n.Cond)
			}
			s.fragment("loop", label, n.Pos(), func() {
				s.scanAll(n.Cond, n.Body, n.Post)
			})
		case *ast.RangeStmt:
			s.scan(n.X)
			if isChannel(s.info.TypeOf(n.X)) {
				s.fragment("loop", "each received from "+types.ExprString(n.X), n.Pos(), func() {
					s.origin("", n.X)
					s.scan(n.Body)
				})
				return false
			}
			s.fragment("loop", "each of "+types.ExprString(n.X), n.Pos(), func() { s.scan(n.Body) })
		case *ast.SwitchStmt:
			s.scanAll(n.Init, n.Tag)
			s.switchStmt(n)
		case *ast.TypeSwitchStmt:
			s.scanAll(n.Init, n.Assign)
			s.typeSwitch(n)
		case *ast.SelectStmt:
			s.selectStmt(n)
		default:
			return true
		}
		return false
	})
}

func (s *scanner) scanAll(nodes ...ast.Node) {
	for _, n := range nodes {
		if n != nil {
			s.scan(n)
		}
	}
}

// assign names a function literal by the variable that holds it, so that its calls can be drawn.
func (s *scanner) assign(to, value ast.Expr) {
	id, _ := to.(*ast.Ident)
	literal, _ := ast.Unparen(value).(*ast.FuncLit)
	if id == nil || literal == nil {
		s.scan(value)
		return
	}
	drawn := s.fragment("opt", "when "+id.Name+" is run", literal.Pos(), func() { s.function(literal.Body) })
	if v, ok := s.info.ObjectOf(id).(*types.Var); ok && drawn {
		s.literals[v] = true
	}
}

// reference follows a function that is passed around rather than called.
func (s *scanner) reference(n ast.Expr, id *ast.Ident) {
	fn, ok := s.info.Uses[id].(*types.Func)
	if !ok {
		return
	}
	if t, ok := s.resolve(fn, s.receiverType(n)); ok {
		s.fragment("opt", "when "+types.ExprString(n)+" is run", n.Pos(), func() { s.emit(t, false, n.Pos()) })
	}
}

// receiverType returns the static type that a method is selected on.
func (s *scanner) receiverType(fun ast.Expr) types.Type {
	if selector, ok := fun.(*ast.SelectorExpr); ok {
		// A promoted method belongs to an embedded field rather than to the selected type
		if selection := s.info.Selections[selector]; selection != nil && len(selection.Index()) == 1 {
			return selection.Recv()
		}
	}
	return nil
}

// prepare scans what is evaluated before a call is made, and returns the call itself.
func (s *scanner) prepare(call *ast.CallExpr) func(async bool) {
	fun := ast.Unparen(call.Fun)
	if s.info.Types[fun].IsType() || s.info.Types[fun].IsBuiltin() {
		for _, arg := range call.Args {
			s.scan(arg)
		}
		return func(bool) {
			if isClose(s.info, call) {
				s.signal("close", call.Args[0], call.Pos())
			}
		}
	}
	switch index := fun.(type) {
	case *ast.IndexExpr:
		if s.info.Types[index.Index].IsType() {
			fun = ast.Unparen(index.X)
		}
	case *ast.IndexListExpr:
		fun = ast.Unparen(index.X)
	}
	literal, _ := fun.(*ast.FuncLit)
	switch f := fun.(type) {
	case *ast.FuncLit, *ast.Ident:
	case *ast.SelectorExpr:
		s.scan(f.X)
	default:
		s.scan(fun)
	}
	var callbacks []ast.Expr
	for _, arg := range call.Args {
		if s.isCallback(arg) {
			callbacks = append(callbacks, arg)
		} else {
			s.scan(arg)
		}
	}

	return func(async bool) {
		callee := typeutil.Callee(s.info, call)
		switch callee := callee.(type) {
		case *types.Func:
			if t, ok := s.resolve(callee, s.receiverType(fun)); ok {
				s.emit(t, async, call.Pos())
			}
			if name := callee.FullName(); len(callbacks) == 1 && (name == "(*sync.WaitGroup).Go" ||
				name == "(*golang.org/x/sync/errgroup.Group).Go") {
				s.goroutine(callbacks[0], func() { s.callback(callbacks[0]) })
				return
			}
		case *types.Var:
			if s.literals[callee] && !s.probe {
				s.add(step{Kind: "call", From: s.self, To: s.self, Text: callee.Name() + "()",
					Site: s.src.place(call.Pos()), Target: s.src.place(callee.Pos())})
				s.arrows++
			} else if !s.probe {
				s.dynamic = append(s.dynamic, shorten(types.ExprString(fun)))
			}
		default:
			if literal != nil {
				s.function(literal.Body)
			}
		}
		for _, callback := range callbacks {
			s.scan(callback)
		}
	}
}

// callback adds what a function value does, without the fragment that says it may run.
func (s *scanner) callback(value ast.Expr) {
	value = ast.Unparen(value)
	if literal, ok := value.(*ast.FuncLit); ok {
		s.function(literal.Body)
	} else if fn, ok := s.funcOf(value); ok {
		if t, ok := s.resolve(fn, s.receiverType(value)); ok {
			s.emit(t, true, value.Pos())
		}
	}
}

func (s *scanner) isCallback(arg ast.Expr) bool {
	arg = ast.Unparen(arg)
	_, isLiteral := arg.(*ast.FuncLit)
	_, isFunc := s.funcOf(arg)
	return isLiteral || isFunc
}

func (s *scanner) funcOf(value ast.Expr) (*types.Func, bool) {
	var id *ast.Ident
	switch v := value.(type) {
	case *ast.Ident:
		id = v
	case *ast.SelectorExpr:
		id = v.Sel
	}
	fn, ok := s.info.Uses[id].(*types.Func)
	return fn, ok
}

// goroutine draws what runs concurrently, or notes that something does if it calls nothing here.
func (s *scanner) goroutine(fun ast.Expr, action func()) {
	if s.fragment("par", "in a new goroutine", fun.Pos(), action) {
		return
	}
	name := "a function"
	if _, literal := ast.Unparen(fun).(*ast.FuncLit); !literal {
		name = shorten(types.ExprString(fun))
	}
	s.note("starts a goroutine for "+name, fun.Pos())
}

// signal draws an arrow from a send or a close to the code that receives it.
func (s *scanner) signal(verb string, channel ast.Expr, site token.Pos) {
	label := verb + " " + shorten(types.ExprString(channel))
	all := len(s.channels.users(s.info, channel, receive))
	receivers := s.visible(s.channels.users(s.info, channel, receive))
	if all > 0 && len(receivers) == 0 {
		return // excluded
	}
	if s.probe {
		if len(receivers) > 0 || verb != "close" {
			s.add(step{})
		}
		return
	}
	switch {
	case len(receivers) == 0 && verb == "close":
	case len(receivers) == 0:
		s.note(label+", no receiver found", site)
	case len(receivers) == 1:
		s.add(step{Kind: "call", From: s.self, To: s.laneOf(receivers[0]), Text: label, Async: true,
			Detail: "received in " + receivers[0].Name() + "()", Site: s.src.place(site),
			Target: s.src.place(receivers[0].Pos())})
	default:
		s.note(label+", received in "+s.names(receivers), site)
	}
}

// origin notes which code sends to or closes the channel that is received from.
func (s *scanner) origin(prefix string, channel ast.Expr) {
	var parts []string
	if senders := s.visible(s.channels.users(s.info, channel, send)); len(senders) > 0 {
		parts = append(parts, "sent by "+s.names(senders))
	}
	if closers := s.visible(s.channels.users(s.info, channel, closing)); len(closers) > 0 {
		parts = append(parts, "closed by "+s.names(closers))
	}
	if len(parts) > 0 {
		s.note(prefix+strings.Join(parts, ", "), channel.Pos())
	}
}

func (s *scanner) note(text string, site token.Pos) {
	s.add(step{Kind: "note", From: s.self, Text: text, Site: s.src.place(site)})
}

func (d *diagram) visible(fns []*types.Func) []*types.Func {
	return slices.DeleteFunc(fns, d.isExcluded)
}

func (d *diagram) names(fns []*types.Func) string {
	if len(fns) > 4 {
		return fmt.Sprintf("%d functions", len(fns))
	}
	var names []string
	for _, fn := range fns {
		names = append(names, strings.TrimPrefix(receiver(fn)+"."+fn.Name()+"()", "."))
	}
	return strings.Join(names, " or ")
}

func (s *scanner) ifStmt(n *ast.IfStmt) {
	s.scanAll(n.Init, n.Cond)
	then := branch{types.ExprString(n.Cond), n.Pos(), s.capture(func() { s.scan(n.Body) })}
	otherwise := branch{label: "otherwise"}
	if n.Else != nil {
		otherwise.site = n.Else.Pos()
		otherwise.steps = s.capture(func() { s.scan(n.Else) })
	}
	if len(then.steps) == 0 {
		otherwise.label = "not (" + then.label + ")"
	} else if last, ok := n.Body.List[len(n.Body.List)-1].(*ast.ReturnStmt); ok && last != nil &&
		len(otherwise.steps) == 0 {
		s.fragment("break", then.label+", then return", n.Pos(), func() { s.steps = then.steps })
		return
	}
	s.branches([]branch{then, otherwise})
}

type branch struct {
	label string
	site  token.Pos
	steps []step
}

// branches draws the alternatives that make calls.
func (s *scanner) branches(all []branch) {
	all = slices.DeleteFunc(all, func(b branch) bool { return len(b.steps) == 0 })
	kind, block := "open", "alt"
	if len(all) == 1 {
		block = "opt"
	}
	for _, b := range all {
		s.add(step{Kind: kind, Block: block, Text: b.label, Site: s.src.place(b.site)})
		s.steps = append(s.steps, b.steps...)
		kind, block = "else", ""
	}
	if len(all) > 0 {
		s.add(step{Kind: "end"})
	}
}

func (s *scanner) switchStmt(n *ast.SwitchStmt) {
	for _, c := range n.Body.List {
		for _, value := range c.(*ast.CaseClause).List {
			s.scan(value)
		}
	}
	prefix := ""
	if n.Tag != nil {
		prefix = types.ExprString(n.Tag) + " is "
	}
	s.cases(n.Body, prefix)
}

func (s *scanner) typeSwitch(n *ast.TypeSwitchStmt) {
	var assertion ast.Expr
	switch assign := n.Assign.(type) {
	case *ast.ExprStmt:
		assertion = assign.X
	case *ast.AssignStmt:
		assertion = assign.Rhs[0]
	}
	s.cases(n.Body, types.ExprString(ast.Unparen(assertion).(*ast.TypeAssertExpr).X)+" is ")
}

func (s *scanner) cases(body *ast.BlockStmt, prefix string) {
	var all []branch
	for _, c := range body.List {
		c := c.(*ast.CaseClause)
		var values []string
		for _, value := range c.List {
			values = append(values, types.ExprString(value))
		}
		label := prefix + strings.Join(values, " or ")
		if c.List == nil {
			label = "otherwise"
		}
		all = append(all, branch{label, c.Pos(), s.capture(func() { s.scanStmts(c.Body) })})
	}
	s.branches(all)
}

func (s *scanner) selectStmt(n *ast.SelectStmt) {
	// The channels and values of every case are evaluated before one is chosen
	for _, c := range n.Body.List {
		switch comm := c.(*ast.CommClause).Comm.(type) {
		case nil:
		case *ast.SendStmt:
			s.scanAll(comm.Chan, comm.Value)
		default:
			s.scan(received(comm))
		}
	}
	var all []branch
	for _, c := range n.Body.List {
		c := c.(*ast.CommClause)
		label, action := "no channel is ready", func() {}
		switch comm := c.Comm.(type) {
		case nil:
		case *ast.SendStmt:
			label = "sent to " + types.ExprString(comm.Chan)
			action = func() { s.signal("send to", comm.Chan, comm.Pos()) }
		default:
			channel := received(comm)
			label = "received from " + types.ExprString(channel)
			action = func() { s.origin("", channel) }
		}
		all = append(all, branch{label, c.Pos(), s.capture(func() {
			action()
			s.scanStmts(c.Body)
		})})
	}
	s.branches(all)
}

// received returns the channel of a select case that receives.
func received(comm ast.Stmt) ast.Expr {
	var value ast.Expr
	switch comm := comm.(type) {
	case *ast.ExprStmt:
		value = comm.X
	case *ast.AssignStmt:
		value = comm.Rhs[0]
	}
	return ast.Unparen(value).(*ast.UnaryExpr).X
}

func (s *scanner) scanStmts(list []ast.Stmt) {
	for _, stmt := range list {
		s.scan(stmt)
	}
}
