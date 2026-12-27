package main

import "fmt"

type event struct{ reply chan int }

type loop struct {
	events chan event
	done   chan struct{}
	peers  map[string]chan string
	extra  chan int
}

func newLoop() *loop {
	l := &loop{events: make(chan event), done: make(chan struct{}), peers: map[string]chan string{}}
	for _, name := range []string{"a", "b"} {
		ch := make(chan string, 1)
		l.peers[name] = ch
		go deliver(ch)
	}
	go l.run()
	return l
}

func deliver(messages <-chan string) {
	for message := range messages {
		fmt.Println(message)
	}
}

func (l *loop) run() {
	for {
		select {
		case <-l.done:
			return
		case e := <-l.events:
			e.reply <- 1
		}
	}
}

func (l *loop) ask() int {
	e := event{reply: make(chan int)}
	select {
	case l.events <- e:
	case <-l.done:
		return 0
	}
	return <-e.reply
}

func (l *loop) stop() {
	defer close(l.done)
	l.peers["a"] <- "bye"
	l.extra <- 1
}

func channels() {
	l := newLoop()
	l.ask()
	l.stop()
}

// notify is given two channels, and must not make their receivers look like the same ones.
func notify(ch chan int) { ch <- 1 }

func waitLeft(left chan int)   { <-left }
func waitRight(right chan int) { <-right }

func separate() {
	left, right := make(chan int), make(chan int)
	go waitLeft(left)
	go waitRight(right)
	notify(left)
	notify(right)
	left <- 2
}
