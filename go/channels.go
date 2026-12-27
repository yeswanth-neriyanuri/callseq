package main

import (
	"go/ast"
	"go/token"
	"go/types"
	"slices"

	"golang.org/x/tools/go/types/typeutil"
)

type operation int

const (
	send operation = iota
	receive
	closing
)

// channels knows which functions use the same channel.
//
// A channel is told apart by the make call that creates it, or else by the first variable that is
// seen to hold it. It is followed through variables, fields, arguments, results and collections,
// regardless of the order in which they are assigned.
//
// ponytail: a channel that travels through another channel, or through a call to a function
// value, is not followed, so its two sides are reported as unrelated.
type channels struct {
	src   *source
	from  map[any][]any // what a variable was assigned: variables and make calls
	roots map[any][]any
	uses  map[any]map[operation][]*types.Func
}

func findChannels(src *source) *channels {
	c := &channels{src: src, from: map[any][]any{}, roots: map[any][]any{},
		uses: map[any]map[operation][]*types.Func{}}
	type use struct {
		op operation
		fn *types.Func
		on []any
	}
	var uses []use
	for fn, f := range src.bodies {
		if f.decl.Body != nil {
			c.collect(f, fn.Signature(), f.decl.Body, func(op operation, channel ast.Expr) {
				uses = append(uses, use{op, fn, c.places(f, channel)})
			})
		}
	}
	for _, u := range uses {
		for _, root := range c.rootsOf(u.on) {
			if c.uses[root] == nil {
				c.uses[root] = map[operation][]*types.Func{}
			}
			c.uses[root][u.op] = append(c.uses[root][u.op], u.fn)
		}
	}
	return c
}

// users returns the functions that perform an operation on a channel, in the order of the source.
func (c *channels) users(f *types.Info, channel ast.Expr, op operation) []*types.Func {
	var found []*types.Func
	for _, root := range c.rootsOf(c.places(&function{info: f}, channel)) {
		found = append(found, c.uses[root][op]...)
	}
	c.src.sort(found)
	return slices.Compact(found)
}

// collect records the assignments and the channel operations of a body.
func (c *channels) collect(f *function, signature *types.Signature, body ast.Node,
	use func(operation, ast.Expr)) {
	ast.Inspect(body, func(n ast.Node) bool {
		switch n := n.(type) {
		case *ast.FuncLit:
			c.collect(f, f.info.TypeOf(n).(*types.Signature), n.Body, use)
			return false
		case *ast.SendStmt:
			use(send, n.Chan)
		case *ast.UnaryExpr:
			if n.Op == token.ARROW {
				use(receive, n.X)
			}
		case *ast.RangeStmt:
			if isChannel(f.info.TypeOf(n.X)) {
				use(receive, n.X)
			} else if n.Value != nil {
				c.assign(f, n.Value, n.X)
			}
		case *ast.AssignStmt:
			if len(n.Lhs) == len(n.Rhs) {
				for i := range n.Lhs {
					c.assign(f, n.Lhs[i], n.Rhs[i])
				}
			} else if call, ok := ast.Unparen(n.Rhs[0]).(*ast.CallExpr); ok {
				for i, to := range n.Lhs {
					if carriesChannel(f.info.TypeOf(to)) {
						c.flow(c.places(f, to), c.result(f, call, i))
					}
				}
			} else {
				c.assign(f, n.Lhs[0], n.Rhs[0]) // such as v, ok := m[k]
			}
		case *ast.ValueSpec:
			if len(n.Names) == len(n.Values) {
				for i, name := range n.Names {
					c.assign(f, name, n.Values[i])
				}
			}
		case *ast.ReturnStmt:
			if len(n.Results) == signature.Results().Len() {
				for i, value := range n.Results {
					c.assignVar(f, signature.Results().At(i), value)
				}
			}
		case *ast.CompositeLit:
			c.fields(f, n)
		case *ast.CallExpr:
			if isClose(f.info, n) {
				use(closing, n.Args[0])
			} else {
				c.arguments(f, n)
			}
		}
		return true
	})
}

func (c *channels) fields(f *function, n *ast.CompositeLit) {
	t := f.info.TypeOf(n)
	if pointer, ok := t.Underlying().(*types.Pointer); ok {
		t = pointer.Elem() // an element whose &T is left out
	}
	fields, ok := t.Underlying().(*types.Struct)
	if !ok {
		return
	}
	for i, element := range n.Elts {
		if pair, ok := element.(*ast.KeyValueExpr); ok {
			c.assign(f, pair.Key, pair.Value)
		} else {
			c.assignVar(f, fields.Field(i), element)
		}
	}
}

func (c *channels) arguments(f *function, call *ast.CallExpr) {
	var signatures []*types.Signature
	for i, arg := range call.Args {
		if !carriesChannel(f.info.TypeOf(arg)) {
			continue
		}
		if signatures == nil {
			signatures = c.callees(f, call)
		}
		for _, signature := range signatures {
			if last := signature.Params().Len() - 1; last >= 0 {
				c.assignVar(f, signature.Params().At(min(i, last)), arg)
			}
		}
	}
}

// callees returns the signatures, as declared, of the functions that a call can reach.
func (c *channels) callees(f *function, call *ast.CallExpr) []*types.Signature {
	if literal, ok := ast.Unparen(call.Fun).(*ast.FuncLit); ok {
		return []*types.Signature{f.info.TypeOf(literal).(*types.Signature)}
	}
	fn, ok := typeutil.Callee(f.info, call).(*types.Func)
	if !ok {
		return nil
	}
	fn = fn.Origin()
	signatures := []*types.Signature{fn.Signature()}
	if recv := fn.Signature().Recv(); recv != nil {
		if iface, ok := recv.Type().Underlying().(*types.Interface); ok {
			for _, impl := range c.src.implementations(iface, fn) {
				signatures = append(signatures, impl.Signature())
			}
		}
	}
	return signatures
}

func (c *channels) result(f *function, call *ast.CallExpr, i int) []any {
	var places []any
	for _, signature := range c.callees(f, call) {
		if i < signature.Results().Len() {
			places = append(places, signature.Results().At(i))
		}
	}
	return places
}

func (c *channels) assign(f *function, to, value ast.Expr) {
	if carriesChannel(f.info.TypeOf(value)) {
		c.flow(c.places(f, to), c.places(f, value))
	}
}

func (c *channels) assignVar(f *function, to *types.Var, value ast.Expr) {
	if carriesChannel(f.info.TypeOf(value)) {
		c.flow([]any{to.Origin()}, c.places(f, value))
	}
}

func (c *channels) flow(to, from []any) {
	for _, place := range to {
		c.from[place] = append(c.from[place], from...)
	}
}

// places returns the variables and make calls that an expression takes its channel from. A
// collection stands for its elements.
func (c *channels) places(f *function, e ast.Expr) []any {
	switch e := ast.Unparen(e).(type) {
	case *ast.Ident:
		if v, ok := f.info.ObjectOf(e).(*types.Var); ok {
			return []any{v.Origin()}
		}
	case *ast.SelectorExpr:
		return c.places(f, e.Sel)
	case *ast.IndexExpr:
		return c.places(f, e.X)
	case *ast.SliceExpr:
		return c.places(f, e.X)
	case *ast.StarExpr:
		return c.places(f, e.X)
	case *ast.UnaryExpr:
		if e.Op == token.AND {
			return c.places(f, e.X)
		}
	case *ast.CompositeLit:
		var places []any
		for _, element := range e.Elts {
			if pair, ok := element.(*ast.KeyValueExpr); ok {
				element = pair.Value
			}
			places = append(places, c.places(f, element)...)
		}
		return places
	case *ast.CallExpr:
		if f.info.Types[e.Fun].IsType() {
			return c.places(f, e.Args[0])
		}
		if builtin, ok := typeutil.Callee(f.info, e).(*types.Builtin); ok {
			switch {
			case builtin.Name() == "make" && isChannel(f.info.TypeOf(e)):
				return []any{e}
			case builtin.Name() == "append":
				var places []any
				for _, arg := range e.Args {
					places = append(places, c.places(f, arg)...)
				}
				return places
			}
			return nil
		}
		return c.result(f, e, 0)
	}
	return nil
}

// rootsOf returns where the channels in the given places first came from.
func (c *channels) rootsOf(places []any) []any {
	var roots []any
	for _, place := range places {
		if _, known := c.roots[place]; !known {
			c.roots[place] = c.trace(place)
		}
		roots = append(roots, c.roots[place]...)
	}
	return roots
}

func (c *channels) trace(place any) []any {
	seen := map[any]bool{place: true}
	queue := []any{place}
	var roots []any
	for i := 0; i < len(queue); i++ {
		if len(c.from[queue[i]]) == 0 {
			roots = append(roots, queue[i])
		}
		for _, next := range c.from[queue[i]] {
			if !seen[next] {
				seen[next] = true
				queue = append(queue, next)
			}
		}
	}
	if len(roots) == 0 {
		return queue // variables that are only assigned to each other
	}
	return roots
}

func isChannel(t types.Type) bool {
	if t == nil {
		return false
	}
	_, ok := t.Underlying().(*types.Chan)
	return ok
}

// carriesChannel reports whether a value is a channel, a pointer to one, or a collection of them.
func carriesChannel(t types.Type) bool {
	for range 4 {
		if t == nil {
			return false
		}
		switch u := t.Underlying().(type) {
		case *types.Chan:
			return true
		case *types.Pointer:
			t = u.Elem()
		case *types.Slice:
			t = u.Elem()
		case *types.Array:
			t = u.Elem()
		case *types.Map:
			t = u.Elem()
		default:
			return false
		}
	}
	return false
}

func isClose(info *types.Info, call *ast.CallExpr) bool {
	builtin, ok := typeutil.Callee(info, call).(*types.Builtin)
	return ok && builtin.Name() == "close"
}
