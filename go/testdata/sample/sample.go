package main

import (
	"fmt"
	"sync"

	"sample/shape"
)

type store struct {
	mu   sync.Mutex
	size int
	jobs chan int
	hook func()
}

func (s *store) Size() int   { return s.size }
func (s *store) open() error { fmt.Println("open"); return nil }
func (s *store) close()      { fmt.Println("close"); s.size = 0 }
func (s *store) flush()      { fmt.Println("flush"); s.size = 0 }
func (s *store) work(n int)  { fmt.Println(n); s.size += n }
func key(n int) int          { fmt.Println(n); return n }

type cached struct{ *store }

func main() { branches(&store{}, 1) }

func branches(s *store, n int) {
	if err := s.open(); err != nil {
		s.close()
		return
	}
	if n > 1 && s.Size() < 3 {
		s.flush()
	} else {
		s.work(key(n))
	}
	switch n {
	case 1, 2:
		s.work(1)
	case 3:
	default:
		s.close()
	}
	for i := range n {
		s.work(i)
	}
	for {
		s.flush()
	}
}

func defers(s *store) {
	defer s.close()
	defer s.work(key(1))
	s.flush()
}

func goroutines(s *store) {
	go s.work(key(1))
	go func() {
		defer s.close()
		s.flush()
	}()
	go fmt.Println("hi")
	var group sync.WaitGroup
	group.Go(func() { s.work(2) })
	group.Go(s.flush)
}

func selects(s *store, done <-chan struct{}) {
	select {
	case n := <-s.jobs:
		s.work(n)
	case s.jobs <- key(1):
		s.flush()
	case <-done:
		s.close()
	default:
		s.open()
	}
}

func interfaces(area shape.Shape, name shape.Namer, err error) {
	area.Area()
	name.Name()
	err.Error()
	switch v := area.(type) {
	case *shape.Circle:
		v.Area()
	}
}

func values(s *store) {
	retry := func() { s.open() }
	retry()
	s.hook()
	apply(s.flush)
	func() { s.close() }()
	cached{s}.work(1)
	apply(func() { s.work(2) })
}

func apply(f func()) { f() }

func generic[T shape.Shape](items ...T) {
	for _, item := range items {
		item.Area()
	}
}

func generics() { generic[shape.Square](); generic(&shape.Circle{}) }

func recursive(n int) { fmt.Println(n); recursive(n - 1) }

func deep()  { deep2(); deep2() }
func deep2() { deep3() }
func deep3() { key(1) }

func (s *store) clash() { fmt.Println(); s.flush() }

type other struct{}

func (other) clash() { fmt.Println(); key(1) }
