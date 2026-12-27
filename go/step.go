package main

import (
	"encoding/json"
	"fmt"
	"go/token"
	"go/types"
	"io"
	"strings"
)

// step is one line of a diagram. Lanes are numbered in the order that they appear.
type step struct {
	Kind    string   `json:"kind"`            // call, note, activate, deactivate, open, else or end
	Block   string   `json:"block,omitempty"` // of open: opt, alt, loop, par or break
	From    int      `json:"from"`
	To      int      `json:"to"`
	Text    string   `json:"text,omitempty"`
	Detail  string   `json:"detail,omitempty"` // why a call was not followed
	More    bool     `json:"more,omitempty"`   // a greater depth would show its calls
	Async   bool     `json:"async,omitempty"`
	Choices []string `json:"choices,omitempty"` // the implementations it can reach
	Site    *place   `json:"site,omitempty"`    // where it happens
	Target  *place   `json:"target,omitempty"`  // what it reaches
}

type place struct {
	File   string `json:"file"`
	Line   int    `json:"line"`
	Column int    `json:"column"`
}

func (s *source) place(pos token.Pos) *place {
	if !pos.IsValid() {
		return nil
	}
	p := s.fset.Position(pos)
	return &place{p.Filename, p.Line, p.Column}
}

// mermaid writes the diagram as Mermaid text.
func (d *diagram) mermaid() string {
	var text strings.Builder
	text.WriteString("sequenceDiagram\n  autonumber\n")
	for i, label := range d.labels {
		fmt.Fprintf(&text, "  participant p%d as %s\n", i, escape(label))
	}
	for _, s := range d.steps {
		text.WriteString("  ")
		switch s.Kind {
		case "call":
			arrow, detail := "->>", ""
			if s.Async {
				arrow = "-)"
			}
			if s.Detail != "" {
				detail = " [" + s.Detail + "]"
			}
			fmt.Fprintf(&text, "p%d%sp%d: %s", s.From, arrow, s.To, escape(s.Text+detail))
		case "note":
			fmt.Fprintf(&text, "Note over p%d: %s", s.From, escape(s.Text))
		case "activate", "deactivate":
			fmt.Fprintf(&text, "%s p%d", s.Kind, s.From)
		case "open":
			text.WriteString(s.Block + " " + escape(shorten(s.Text)))
		case "else":
			text.WriteString("else " + escape(shorten(s.Text)))
		case "end":
			text.WriteString("end")
		}
		text.WriteString("\n")
	}
	return text.String()
}

// writeJSON writes the diagram for a program to draw.
func (d *diagram) writeJSON(out io.Writer, entry *types.Func) error {
	return json.NewEncoder(out).Encode(map[string]any{
		"name":    d.src.fullName(entry),
		"root":    d.src.root,
		"depth":   d.maxDepth,
		"assumed": append([]string{}, d.assumed...),
		"lanes":   d.labels,
		"steps":   d.steps,
		"dynamic": unique(d.dynamic),
		"errors":  unique(d.src.errors),
	})
}
