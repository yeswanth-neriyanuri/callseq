package main

import (
	"flag"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
)

var update = flag.Bool("update", false, "rewrite the expected diagrams")

// TestDiagrams compares the diagram of each function with testdata/<name>.mmd.
func TestDiagrams(t *testing.T) {
	src, err := load("testdata/sample")
	if err != nil {
		t.Fatal(err)
	}
	if len(src.errors) > 0 {
		t.Fatal(src.errors)
	}
	tests := []struct {
		name, entry string
		depth       int
		impl        []string
		exclude     string
	}{
		{name: "branches", entry: "main"},
		{name: "defers"},
		{name: "goroutines"},
		{name: "selects"},
		{name: "interfaces"},
		{name: "assumed", entry: "interfaces", impl: []string{"Square"}},
		{name: "excluded", entry: "values", exclude: `^store\.(work|flush)$`},
		{name: "values"},
		{name: "generics"},
		{name: "recursive"},
		{name: "deep"},
		{name: "channels"},
		{name: "separate"},
		{name: "silent", entry: "channels", exclude: `^(loop\.run|deliver)$`},
		{name: "shallow", entry: "deep", depth: 2},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			if test.entry == "" {
				test.entry = test.name
			}
			if test.depth == 0 {
				test.depth = 5
			}
			var exclude *regexp.Regexp
			if test.exclude != "" {
				exclude = regexp.MustCompile(test.exclude)
			}
			d := newDiagram(src, test.depth, exclude)
			if err := d.assume(test.impl); err != nil {
				t.Fatal(err)
			}
			entry, err := src.find(test.entry)
			if err != nil {
				t.Fatal(err)
			}
			got := d.draw(entry)
			file := filepath.Join("testdata", test.name+".mmd")
			if *update {
				if err := os.WriteFile(file, []byte(got), 0o644); err != nil {
					t.Fatal(err)
				}
			}
			want, err := os.ReadFile(file)
			if err != nil {
				t.Fatal(err)
			}
			if got != string(want) {
				t.Errorf("got:\n%s\nwant:\n%s", got, want)
			}
		})
	}
}

func TestFind(t *testing.T) {
	src, err := load("testdata/sample")
	if err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"store.clash", "(*store).clash", "sample.store.clash"} {
		if fn, err := src.find(name); err != nil || src.fullName(fn) != "sample.store.clash" {
			t.Errorf("%s: got %v, %v", name, fn, err)
		}
	}
	for name, want := range map[string]string{"clash": "several functions", "nothing": "no function"} {
		if _, err := src.find(name); err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%s: got %v", name, err)
		}
	}
}
