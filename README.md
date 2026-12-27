# Call Sequence

**See everything a function does, as one picture.** Point at a function and get a sequence diagram of
the calls it makes, and the calls those make, as deep as you like. It reads your source code, so
nothing has to run.

| Editor | Languages | Folder |
|---|---|---|
| IntelliJ IDEA | Java, Kotlin | [`intellij/`](intellij) |
| VS Code | Go, Python, C | [`vscode/`](vscode) |
| Terminal | Java | [`java/`](java) |
| Terminal | Go | [`go/`](go) |

[![Watch the demo of the IntelliJ plugin](docs/images/video.png)](docs/call-sequence.mp4?raw=true)

*A 6½-minute tour of the IntelliJ plugin, with narration. Click to download it (9 MB).*

## What a diagram shows

- **Calls in the order they run**, with loops, conditions and early returns around them.
- **Every level at once.** Set the depth, and expand or collapse single calls.
- **Which implementation runs.** Where an interface or a base class leaves it open, you pick one.
- **Work on other threads**, drawn apart from the calls that wait.
- **The code behind it.** Click any call to open its source.

Getters and library calls are left out, so the main flow stays readable.

## IntelliJ IDEA: Java and Kotlin

Right-click a method and choose **Show Call Sequence**, or **Show Paths to Here** for the reverse: every
way the program gets to that method.

![Calls made while holding a lock are shaded, and a dashed arrow starts a task on another thread](docs/images/intellij-locks.png)

- **Locks:** calls made while holding a lock are shaded, with warnings for likely mistakes, such as
  waiting for another thread while holding one.
- **Spring:** web requests, transactions, async methods, and which bean is injected.
- **Compare:** what a change added and removed since a commit or branch.
- **What really ran:** gray out code that did not run, using coverage, and add times from a Java Flight
  Recorder profile.
- **Large diagrams:** search, hide, focus on a class, reorder columns, zoom, minimap.
- **Share:** notes, saved diagrams, and export to PNG, SVG, Mermaid and PlantUML.

| Spring | Compare two versions |
|---|---|
| ![A Spring web request with its transactions shaded](docs/images/intellij-spring.png) | ![Added calls in green and removed calls in red](docs/images/intellij-compare.png) |

## VS Code: Go, Python and C

Right-click inside a function and choose **Show Call Sequence**. The diagram opens beside the code, with
search, zoom and depth. A click shows where a call is made, and ⌘-click opens what it reaches.

![A Python method drawn in VS Code](docs/images/vscode-python.png)

| Go | C |
|---|---|
| ![A Go method drawn in VS Code](docs/images/vscode-go.png) | ![memcached's state machine drawn in VS Code](docs/images/vscode-c.png) |

Python needs the [Python](https://marketplace.visualstudio.com/items?itemName=ms-python.python) extension
with Pylance, and `python3`. C needs the
[C/C++](https://marketplace.visualstudio.com/items?itemName=ms-vscode.cpptools) extension.

## Install

There are no downloads yet: each part is built from source with one script. **So far it has only been
built and used on a Mac with Apple silicon.**

```sh
git clone https://github.com/yeswanth-neriyanuri/callseq.git
cd callseq
```

**IntelliJ IDEA 2026.3 or later**

```sh
intellij/build.sh
```

Then choose *Settings → Plugins → ⚙ → Install Plugin from Disk…* and pick `intellij/build/callseq.jar`.
If IntelliJ is not in `/Applications`, set `IDEA` to its path first.

**VS Code**, with Go 1.27 or later and Node.js

```sh
vscode/build.sh
code --install-extension vscode/build/callseq.vsix
```

**Terminal**, with Java 21 for Java code or Go 1.27 for Go code

```sh
java java/CallSeq.java --src java/test Sample.entry      # writes a web page
(cd go && go build -o ~/go/bin/gocallseq .)
gocallseq -C path/to/module -depth 4 Type.Method         # a web page, or Markdown with -out x.md
```

The web pages load [Mermaid](https://mermaid.js.org) from the internet to draw the diagram.

## What it can miss

The diagram shows what the source code says could run, which is not always the whole story.

- **All languages:** calls through reflection or generated code, and calls into libraries.
- **Python:** calls on objects whose type the editor cannot tell, and functions kept in variables.
- **C:** macros and function pointers. In a project that was never built, some calls are found by name
  only.

VS Code lists the calls that it could not follow under ⚠, and IntelliJ counts them above the diagram.

## How it works

- **IntelliJ** uses the IDE's own model of the code.
- **Go** uses Go's type checker, through [`go/packages`](https://pkg.go.dev/golang.org/x/tools/go/packages).
- **Python and C** combine two sources. The language's VS Code extension says which function a call
  reaches. A small reader ([`python.py`](vscode/readers/python.py), [`c.js`](vscode/readers/c.js)) says
  in what order calls run, and under which conditions.
- **The Java command** is a single file that uses `javac`'s own parser.

## Tests

```sh
java/test.sh
(cd go && go test ./...)
vscode/test.sh       # in a separate VS Code, with your Python and C/C++ extensions
intellij/test.sh     # in a separate IntelliJ; also needs Caffeine and Spring sources, see the script
```

## About

I wanted to read large codebases such as [Caffeine](https://github.com/ben-manes/caffeine) and see the
machinery beneath a simple method. The tools I found limited how deep a free diagram could go, so I made
this one, with the help of [Claude Code](https://claude.com/claude-code).

It is a personal project. Bug reports are welcome, best with the function that was drawn wrong.

[MIT license](LICENSE)
