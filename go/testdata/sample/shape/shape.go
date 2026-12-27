// Package shape is what the sample draws from another package.
package shape

type Shape interface{ Area() int }

type Square struct{ Side int }

func (s Square) Area() int { return multiply(s.Side, s.Side) }

type Circle struct{ Radius int }

func (c *Circle) Area() int { return 3 * multiply(c.Radius, c.Radius) }

type Namer interface{ Name() string }

func (c *Circle) Name() string { return label("circle") }

func label(s string) string { s += "!"; return s }

func multiply(a, b int) int { println(a); return a * b }
