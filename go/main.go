// Command gocallseq draws a sequence diagram of everything a Go function calls, by reading the
// source with Go's own type checker.
//
//	gocallseq [-C DIR] [-depth N] [-impl Type,Type] [-exclude REGEX] [-out FILE] Type.Method
//
// Only calls into the module at DIR are drawn. Trivial getters are hidden. An interface call is
// followed when the interface has one implementation, or when -impl names the type to assume.
// The output is a web page, or Markdown when FILE ends in .md.
package main

import (
	"flag"
	"fmt"
	"go/types"
	"html"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
)

func main() {
	if err := run(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func run(args []string) error {
	flags := flag.NewFlagSet("gocallseq", flag.ExitOnError)
	flags.Usage = func() {
		fmt.Fprintln(flags.Output(), "Usage: gocallseq [options] function\n"+
			"The function is a name such as main, Type.Method or package.Function,\n"+
			"or a position such as file.go:12:5.")
		flags.PrintDefaults()
	}
	dir := flags.String("C", ".", "folder of the Go module to read")
	depth := flags.Int("depth", 5, "how many calls deep to go")
	impls := flags.String("impl", "", "types to assume behind interfaces, separated by commas")
	exclude := flags.String("exclude", "", "hide functions whose Type.Method matches this regular expression")
	output := flags.String("out", "", "file to write, .html or .md (default: the function's name.html)")
	asJSON := flags.Bool("json", false, "write the diagram to standard output for a program to draw")
	flags.Parse(args)
	if flags.NArg() != 1 {
		flags.Usage()
		return fmt.Errorf("expected one function, after the options")
	}
	if *depth < 1 {
		return fmt.Errorf("-depth must be at least 1")
	}
	var excluded *regexp.Regexp
	if *exclude != "" {
		var err error
		if excluded, err = regexp.Compile(*exclude); err != nil {
			return fmt.Errorf("-exclude: %w", err)
		}
	}

	position := regexp.MustCompile(`^(.+\.go):(\d+):(\d+)$`).FindStringSubmatch(flags.Arg(0))
	if position != nil && *dir == "." {
		*dir = moduleOf(position[1])
	}
	src, err := load(*dir)
	if err != nil {
		return err
	}
	d := newDiagram(src, *depth, excluded)
	if *impls != "" {
		if err := d.assume(strings.Split(*impls, ",")); err != nil {
			return err
		}
	}
	var entry *types.Func
	if position != nil {
		line, _ := strconv.Atoi(position[2])
		column, _ := strconv.Atoi(position[3])
		entry, err = src.at(position[1], line, column)
	} else {
		entry, err = src.find(flags.Arg(0))
	}
	if err != nil {
		return err
	}
	d.draw(entry)
	if *asJSON {
		return d.writeJSON(os.Stdout, entry)
	}
	text := d.mermaid()

	if *output == "" {
		*output = strings.Trim(regexp.MustCompile(`\W+`).ReplaceAllString(flags.Arg(0), "-"), "-") + ".html"
	}
	title := src.fullName(entry)
	page := htmlPage(title, text)
	if filepath.Ext(*output) == ".md" {
		page = "# " + title + "\n\n```mermaid\n" + text + "```\n"
	}
	if err := os.WriteFile(*output, []byte(page), 0o644); err != nil {
		return err
	}
	path, err := filepath.Abs(*output)
	if err != nil {
		return err
	}
	fmt.Printf("%d calls across %d lanes, depth %d -> %s\n", d.arrows, len(d.lanes)-1, *depth, path)
	report("Not followed, several implementations (choose with -impl)", d.undecided)
	report("Not followed, called through a variable", d.dynamic)
	report("Code that did not compile, so calls may be missing (if imports fail, run go mod download there)", src.errors)
	return nil
}

// moduleOf returns the folder of the go.mod that a file belongs to, or else the file's own.
func moduleOf(file string) string {
	if path, err := filepath.Abs(file); err == nil {
		file = path
	}
	for dir := filepath.Dir(file); ; dir = filepath.Dir(dir) {
		if _, err := os.Stat(filepath.Join(dir, "go.mod")); err == nil {
			return dir
		}
		if dir == filepath.Dir(dir) {
			return filepath.Dir(file)
		}
	}
}

func unique(items []string) []string {
	items = append([]string{}, items...)
	slices.Sort(items)
	return slices.Compact(items)
}

func report(title string, items []string) {
	items = unique(items)
	if len(items) == 0 {
		return
	}
	fmt.Println(title + ":")
	for i, item := range items {
		if i == 10 {
			fmt.Printf("  and %d more\n", len(items)-i)
			break
		}
		fmt.Println("  " + item)
	}
}

func htmlPage(title, diagram string) string {
	title = html.EscapeString(title)
	return `<!DOCTYPE html>
<html lang="en">
<meta charset="utf-8">
<title>` + title + `</title>
<style>
  body { font: 14px system-ui; margin: 16px; background: white; color: #222 }
  pre { margin: 0 }
</style>
<h1 style="font-size: 18px">` + title + `</h1>
<pre class="mermaid">
` + html.EscapeString(diagram) + `</pre>
<script type="module">
  import mermaid from 'https://cdn.jsdelivr.net/npm/mermaid@11/dist/mermaid.esm.min.mjs';
  mermaid.initialize({ maxTextSize: 5000000, sequence: { useMaxWidth: false } });
  await mermaid.run();
</script>
</html>
`
}
