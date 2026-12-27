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
	"html"
	"os"
	"path/filepath"
	"regexp"
	"slices"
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
			"The function is a name such as main, Type.Method or package.Function.")
		flags.PrintDefaults()
	}
	dir := flags.String("C", ".", "folder of the Go module to read")
	depth := flags.Int("depth", 5, "how many calls deep to go")
	impls := flags.String("impl", "", "types to assume behind interfaces, separated by commas")
	exclude := flags.String("exclude", "", "hide functions whose Type.Method matches this regular expression")
	output := flags.String("out", "", "file to write, .html or .md (default: the function's name.html)")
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
	entry, err := src.find(flags.Arg(0))
	if err != nil {
		return err
	}
	text := d.draw(entry)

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

func report(title string, items []string) {
	slices.Sort(items)
	items = slices.Compact(items)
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
