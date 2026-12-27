package main

import (
	"fmt"
	"go/ast"
	"go/token"
	"go/types"
	"slices"
	"strings"

	"golang.org/x/tools/go/packages"
)

// source is the type-checked code of a module.
type source struct {
	fset     *token.FileSet
	packages map[*types.Package]bool
	bodies   map[*types.Func]*function
	types    []*types.Named // declared in the module, excluding interfaces
	errors   []string
}

type function struct {
	decl *ast.FuncDecl
	info *types.Info
}

func load(dir string) (*source, error) {
	s := &source{fset: token.NewFileSet(), packages: map[*types.Package]bool{},
		bodies: map[*types.Func]*function{}}
	pkgs, err := packages.Load(&packages.Config{
		Dir:  dir,
		Fset: s.fset,
		// NeedDeps reads imports from source; compiled ones need an x/tools as new as the go command
		Mode: packages.NeedName | packages.NeedFiles | packages.NeedCompiledGoFiles |
			packages.NeedImports | packages.NeedDeps | packages.NeedTypes | packages.NeedTypesSizes |
			packages.NeedSyntax | packages.NeedTypesInfo,
	}, "./...")
	if err != nil {
		return nil, err
	}
	for _, pkg := range pkgs {
		for _, e := range pkg.Errors {
			s.errors = append(s.errors, e.Error())
		}
		if pkg.Types == nil {
			continue
		}
		s.packages[pkg.Types] = true
		for _, file := range pkg.Syntax {
			for _, decl := range file.Decls {
				if decl, ok := decl.(*ast.FuncDecl); ok {
					if fn, ok := pkg.TypesInfo.Defs[decl.Name].(*types.Func); ok {
						s.bodies[fn] = &function{decl, pkg.TypesInfo}
					}
				}
			}
		}
		scope := pkg.Types.Scope()
		for _, name := range scope.Names() {
			if t, ok := scope.Lookup(name).(*types.TypeName); ok && !t.IsAlias() {
				if named, ok := t.Type().(*types.Named); ok && !types.IsInterface(named) {
					s.types = append(s.types, named)
				}
			}
		}
	}
	if len(s.bodies) == 0 {
		return nil, fmt.Errorf("no Go functions found in %s\n%s", dir, strings.Join(s.errors, "\n"))
	}
	return s, nil
}

// find returns the only function whose full name ends in the given one.
func (s *source) find(name string) (*types.Func, error) {
	name = strings.NewReplacer("(", "", ")", "", "*", "").Replace(name)
	var found []*types.Func
	for fn, f := range s.bodies {
		full := s.fullName(fn)
		if f.decl.Body != nil && (full == name ||
			strings.HasSuffix(full, "."+name) || strings.HasSuffix(full, "/"+name)) {
			found = append(found, fn)
		}
	}
	s.sort(found)
	switch len(found) {
	case 0:
		return nil, fmt.Errorf("no function matches %s", name)
	case 1:
		return found[0], nil
	}
	message := "several functions match, pick one:"
	for _, fn := range found {
		message += fmt.Sprintf("\n  %s  (%s)", s.fullName(fn), s.fset.Position(fn.Pos()))
	}
	return nil, fmt.Errorf("%s", message)
}

// implementations returns the methods that a call to an interface's method can reach.
//
// ponytail: generic types are missed, since they only implement an interface once instantiated;
// collect the instances from types.Info if a project needs them.
func (s *source) implementations(iface *types.Interface, method *types.Func) []*types.Func {
	var found []*types.Func
	for _, t := range s.types {
		pointer := types.NewPointer(t)
		if t.TypeParams().Len() > 0 || !types.Implements(pointer, iface) {
			continue
		}
		object, _, _ := types.LookupFieldOrMethod(pointer, false, method.Pkg(), method.Name())
		fn, ok := object.(*types.Func)
		if ok && s.bodies[fn.Origin()] != nil && !slices.Contains(found, fn.Origin()) {
			found = append(found, fn.Origin())
		}
	}
	s.sort(found)
	return found
}

func (s *source) sort(fns []*types.Func) {
	slices.SortFunc(fns, func(a, b *types.Func) int {
		x, y := s.fset.Position(a.Pos()), s.fset.Position(b.Pos())
		if order := strings.Compare(x.Filename, y.Filename); order != 0 {
			return order
		}
		return x.Offset - y.Offset
	})
}

func (s *source) fullName(fn *types.Func) string {
	if owner := receiver(fn); owner != "" {
		return fn.Pkg().Path() + "." + owner + "." + fn.Name()
	}
	return fn.Pkg().Path() + "." + fn.Name()
}

// receiver returns the name of the type that declares a method, or nothing for a function.
func receiver(fn *types.Func) string {
	recv := fn.Signature().Recv()
	if recv == nil {
		return ""
	}
	t := types.Unalias(recv.Type())
	if pointer, ok := t.(*types.Pointer); ok {
		t = types.Unalias(pointer.Elem())
	}
	if named, ok := t.(*types.Named); ok {
		return named.Obj().Name()
	}
	return "interface"
}

// isTrivial reports whether a body is at most one statement that calls nothing, such as a getter.
func (f *function) isTrivial() bool {
	if f.decl.Body == nil {
		return false
	}
	trivial := len(f.decl.Body.List) <= 1
	ast.Inspect(f.decl.Body, func(n ast.Node) bool {
		switch n := n.(type) {
		case *ast.CallExpr:
			fun := f.info.Types[n.Fun]
			trivial = trivial && (fun.IsType() || fun.IsBuiltin()) && !isClose(f.info, n)
		case *ast.RangeStmt:
			trivial = trivial && !isChannel(f.info.TypeOf(n.X))
		case *ast.GoStmt, *ast.SendStmt, *ast.SelectStmt:
			trivial = false
		case *ast.UnaryExpr:
			trivial = trivial && n.Op != token.ARROW
		}
		return trivial
	})
	return trivial
}
