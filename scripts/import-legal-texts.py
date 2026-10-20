#!/usr/bin/env python3
"""Writes the app's Terms of Service and Privacy Policy from the web app's dialogs.

The web shows both texts in dialogs, `DialogTerms` and `DialogPrivacy` (pubky-app, src/components/organisms/). This reads
their JSX and writes each one as Markdown under PubkyApp/Resources/Legal/, word for word: the dialog's title, then every
paragraph, list item, email address and link in the web's order. Re-run it whenever the web changes either dialog.

    python3 -I scripts/import-legal-texts.py <pubky-app checkout>

How the JSX becomes Markdown:
- Text follows JSX's whitespace rules (Babel's), then HTML's (runs of spaces collapse, a line starts with no space).
  `{' '}` is a space, `{LEGAL_ENTITY_NAME}` the name in src/config/legal.ts, `&quot;` and `&apos;` are quotes.
- `<Typography>` is a paragraph (in italics when its class is italic), `<br />` a hard line break (a backslash at the end
  of the line), `<strong>` bold, `<Link>` a link, `<List>` a bulleted list, a `<List>` inside an `<li>` a nested one.
- A paragraph whose first line is plain capitals is the web's section heading: `##`, with the rest of the paragraph
  under it. A one-line paragraph in Title Case ending with a colon ("SMS Messages:") is a sub-heading: `###`.
- A web path (`/copyright`) becomes a pubky.app link. Spaces at the edge of a link or bold text move outside it.

Anything else in the JSX (another element, an unknown constant) stops the import, so nothing is dropped unseen.
"""

import html
import re
import subprocess
import sys
from pathlib import Path

WEB_ORIGIN = "https://pubky.app"
DIALOGS = [
    ("src/components/organisms/DialogTerms/DialogTerms.tsx", "terms-of-service.md"),
    ("src/components/organisms/DialogPrivacy/DialogPrivacy.tsx", "privacy-policy.md"),
]
LEGAL_CONFIG = "src/config/legal.ts"
OUTPUT = Path(__file__).resolve().parent.parent / "PubkyApp" / "Resources" / "Legal"


class ImportFailure(Exception):
    pass


def fail(message):
    raise ImportFailure(message)


# MARK: - JSX


class Element:
    def __init__(self, name, attrs, children):
        self.name, self.attrs, self.children = name, attrs, children


class JSXText:
    """Text between tags, before JSX's whitespace rules."""

    def __init__(self, raw):
        self.raw = raw


class Literal:
    """A string expression, `{' '}`: kept exactly."""

    def __init__(self, value):
        self.value = value


class Identifier:
    def __init__(self, name):
        self.name = name


def string_constants(source):
    return dict(re.findall(r"const\s+(\w+)\s*=\s*'([^'\\]*)'\s*;", source))


def balanced_end(source, start, opener="{", closer="}"):
    """The index just past the brace that closes the one at `start`, skipping quoted strings."""
    depth, i, quote = 0, start, None
    while i < len(source):
        c = source[i]
        if quote:
            if c == "\\":
                i += 1
            elif c == quote:
                quote = None
        elif c in "'\"`":
            quote = c
        elif c == opener:
            depth += 1
        elif c == closer:
            depth -= 1
            if depth == 0:
                return i + 1
        i += 1
    fail(f"unbalanced {opener} at {start}")


def parse_expression(text):
    text = text.strip()
    if text.startswith("/*") and text.endswith("*/"):
        return None
    if len(text) >= 2 and text[0] == text[-1] and text[0] in "'\"":
        return Literal(text[1:-1])
    if re.fullmatch(r"[A-Za-z_]\w*", text):
        return Identifier(text)
    fail(f"unsupported expression {{{text}}}")


def parse_attributes(source, i):
    """Attributes up to `>` or `/>`: returns (attrs, index after the tag, self-closing)."""
    attrs = {}
    while True:
        while source[i].isspace():
            i += 1
        if source.startswith("/>", i):
            return attrs, i + 2, True
        if source[i] == ">":
            return attrs, i + 1, False
        match = re.compile(r"[A-Za-z_][\w-]*").match(source, i)
        if not match:
            fail(f"unexpected {source[i:i + 20]!r} in a tag")
        name, i = match.group(0), match.end()
        if source[i] != "=":
            attrs[name] = True
            continue
        i += 1
        if source[i] in "'\"":
            end = source.index(source[i], i + 1)
            attrs[name] = Literal(source[i + 1:end])
            i = end + 1
        elif source[i] == "{":
            end = balanced_end(source, i)
            attrs[name] = parse_expression(source[i + 1:end - 1])
            i = end
        else:
            fail(f"unexpected attribute value at {source[i:i + 20]!r}")


def parse_children(source, i, closing):
    children = []
    while i < len(source):
        if source.startswith("</", i):
            end = source.index(">", i)
            name = source[i + 2:end].strip()
            if name != closing:
                fail(f"</{name}> closes <{closing}>")
            return children, end + 1
        if source[i] == "<":
            match = re.compile(r"<([A-Za-z][\w.]*)").match(source, i)
            if not match:
                fail(f"unexpected {source[i:i + 20]!r}")
            attrs, i, closed = parse_attributes(source, match.end())
            kids = []
            if not closed:
                kids, i = parse_children(source, i, match.group(1))
            children.append(Element(match.group(1), attrs, kids))
        elif source[i] == "{":
            end = balanced_end(source, i)
            expression = parse_expression(source[i + 1:end - 1])
            if expression is not None:
                children.append(expression)
            i = end
        else:
            end = min([j for j in (source.find("<", i), source.find("{", i)) if j != -1] or [len(source)])
            children.append(JSXText(source[i:end]))
            i = end
    fail(f"<{closing}> is never closed")


def element_body(source, opening):
    """The children of the element whose opening tag starts with `opening`."""
    start = source.find(opening)
    if start == -1:
        fail(f"no {opening!r}")
    name = re.match(r"<([A-Za-z][\w.]*)", opening).group(1)
    _, i, closed = parse_attributes(source, start + len(name) + 1)
    if closed:
        fail(f"{opening!r} has no children")
    children, _ = parse_children(source, i, name)
    return children


def clean_jsx_text(raw):
    """Babel's `cleanJSXElementLiteralChild`: lines trimmed where they meet a line break, blank lines dropped, the rest
    joined with one space."""
    lines = re.split(r"\r\n|\n|\r", raw)
    last_non_empty = max((i for i, line in enumerate(lines) if re.search(r"[^ \t]", line)), default=-1)
    out = ""
    for i, line in enumerate(lines):
        trimmed = line.replace("\t", " ")
        if i != 0:
            trimmed = trimmed.lstrip(" ")
        if i != len(lines) - 1:
            trimmed = trimmed.rstrip(" ")
        if trimmed:
            if i != last_non_empty:
                trimmed += " "
            out += trimmed
    return out


# MARK: - Inline runs


class Run:
    def __init__(self, text, bold=False, italic=False, href=None):
        self.text, self.bold, self.italic, self.href = text, bold, italic, href

    @property
    def plain(self):
        return not (self.bold or self.italic or self.href)

    def style(self):
        return (self.bold, self.italic, self.href)


BREAK = object()


def resolve_href(value, constants):
    href = value_of(value, constants)
    if href.startswith("/"):
        return WEB_ORIGIN + href
    if not re.match(r"(https?|mailto):", href):
        fail(f"unexpected link {href!r}")
    return href


def value_of(node, constants):
    if isinstance(node, Literal):
        return node.value
    if isinstance(node, Identifier):
        if node.name not in constants:
            fail(f"unknown constant {node.name}")
        return constants[node.name]
    fail(f"unexpected value {node!r}")


def runs(nodes, constants, bold=False, italic=False, href=None):
    out = []
    for node in nodes:
        if isinstance(node, JSXText):
            text = html.unescape(clean_jsx_text(node.raw))
            if text:
                out.append(Run(text, bold, italic, href))
        elif isinstance(node, (Literal, Identifier)):
            out.append(Run(value_of(node, constants), bold, italic, href))
        elif node.name == "br":
            out.append(BREAK)
        elif node.name in ("strong", "b"):
            out += runs(node.children, constants, True, italic, href)
        elif node.name in ("em", "i"):
            out += runs(node.children, constants, bold, True, href)
        elif node.name == "span":
            out += runs(node.children, constants, bold, italic, href)
        elif node.name in ("Link", "a"):
            if href:
                fail("a link inside a link")
            out += runs(node.children, constants, bold, italic, resolve_href(node.attrs.get("href"), constants))
        else:
            fail(f"unsupported inline element <{node.name}>")
    return out


def lines_of(inline):
    """The runs as rendered lines: split at `<br />`, spaces collapsed as HTML does, no space at a line's ends or at the
    edges of bold or linked text, neighbours of the same style merged."""
    lines = [[]]
    for run in inline:
        if run is BREAK:
            lines.append([])
        else:
            lines[-1].append(Run(re.sub(r"\s+", " ", run.text), run.bold, run.italic, run.href))
    result = []
    for line in lines:
        after_space = True
        for run in line:
            if after_space and run.text.startswith(" "):
                run.text = run.text[1:]
            if run.text:
                after_space = run.text.endswith(" ")
        for run in reversed(line):
            run.text = run.text.rstrip(" ")
            if run.text:
                break
        split = []
        for run in line:
            if not run.text:
                continue
            if run.plain:
                split.append(run)
                continue
            if run.text.startswith(" "):
                split.append(Run(" "))
            split.append(Run(run.text.strip(" "), run.bold, run.italic, run.href))
            if run.text.endswith(" "):
                split.append(Run(" "))
        merged = []
        for run in split:
            if merged and merged[-1].style() == run.style():
                merged[-1].text += run.text
            else:
                merged.append(run)
        result.append(merged)
    return result


# MARK: - Markdown


def escape(text, line_start):
    text = re.sub(r"([\\`*_\[\]<~])", r"\\\1", text)
    if line_start:
        text = re.sub(r"^([#>+-])", r"\\\1", text)
        text = re.sub(r"^(\d+)([.)])", r"\1\\\2", text)
    return text


def markdown_line(line):
    out = ""
    for run in line:
        text = escape(run.text, line_start=not out)
        if run.italic:
            text = f"*{text}*"
        if run.bold:
            text = f"**{text}**"
        if run.href:
            text = f"[{text}]({run.href})"
        out += text
    return out


def is_capitals(line):
    return len(line) == 1 and line[0].plain and line[0].text.upper() == line[0].text and re.search(r"[A-Z]", line[0].text)


def is_title_case_label(line):
    if len(line) != 1 or not line[0].plain or not line[0].text.endswith(":"):
        return False
    words = line[0].text.split(" ")
    return all(word == "&" or word[0].isupper() for word in words)


def paragraph_blocks(node, constants):
    italic = "italic" in value_of(node.attrs.get("className"), constants)
    lines = [line for line in lines_of(runs(node.children, constants, italic=italic)) if line]
    if not lines:
        return []
    if not italic and is_capitals(lines[0]):
        heading = "## " + escape(lines[0][0].text, line_start=False)
        rest = lines[1:]
        return [heading] + (["\\\n".join(markdown_line(line) for line in rest)] if rest else [])
    if not italic and len(lines) == 1 and is_title_case_label(lines[0]):
        return ["### " + escape(lines[0][0].text, line_start=False)]
    return ["\\\n".join(markdown_line(line) for line in lines)]


def list_lines(node, constants, depth, marker):
    out = []
    for item in node.children:
        if isinstance(item, JSXText) and not clean_jsx_text(item.raw):
            continue
        if not isinstance(item, Element) or item.name != "li":
            fail(f"a <List> holds {item!r}")
        inline, nested = [], []
        for child in item.children:
            if isinstance(child, Element) and child.name == "List":
                nested.append(child)
            elif nested and not (isinstance(child, JSXText) and not clean_jsx_text(child.raw)):
                fail("text after a nested <List>")
            else:
                inline.append(child)
        lines = [line for line in lines_of(runs(inline, constants)) if line]
        indent = "  " * (depth - 1)
        text = ("\\\n" + indent + "  ").join(markdown_line(line) for line in lines)
        out.append(f"{indent}{marker} {text}")
        for sublist in nested:
            out += list_lines(sublist, constants, depth + 1, marker)
    return out


def document(source, constants, web_file, revision):
    titles = element_body(source, "<DialogTitle>")
    title = "".join(markdown_line(line) for line in lines_of(runs(titles, constants)))
    blocks = [f"# {title}"]
    previous_was_list = False
    for node in element_body(source, '<Container className="flex-col gap-4">'):
        if isinstance(node, JSXText) and not clean_jsx_text(node.raw):
            continue
        if isinstance(node, Element) and node.name == "Typography":
            blocks += paragraph_blocks(node, constants)
            previous_was_list = False
        elif isinstance(node, Element) and node.name == "List":
            # Two lists in a row would read as one in Markdown: the second takes the other bullet.
            blocks.append("\n".join(list_lines(node, constants, 1, "*" if previous_was_list else "-")))
            previous_was_list = True
        else:
            fail(f"unsupported block {getattr(node, 'name', node)!r}")
    comment = (
        f"<!-- Imported from pubky-app {web_file} at {revision} by scripts/import-legal-texts.py. "
        "Re-run the script when the web changes it; do not edit by hand. -->"
    )
    return comment + "\n\n" + "\n\n".join(blocks) + "\n"


def git(web, *args):
    return subprocess.run(["git", "-C", str(web), *args], check=True, capture_output=True, text=True).stdout.strip()


def main(argv):
    if len(argv) != 2:
        print(f"usage: python3 -I {argv[0]} <pubky-app checkout>", file=sys.stderr)
        return 2
    web = Path(argv[1]).resolve()
    files = [web_file for web_file, _ in DIALOGS] + [LEGAL_CONFIG]
    if git(web, "status", "--porcelain", "--", *files):
        print("the dialogs have uncommitted changes in the checkout: commit or stash them first", file=sys.stderr)
        return 1
    revision = git(web, "rev-parse", "--short=7", "HEAD")
    constants = string_constants((web / LEGAL_CONFIG).read_text(encoding="utf-8"))
    OUTPUT.mkdir(parents=True, exist_ok=True)
    for web_file, name in DIALOGS:
        source = (web / web_file).read_text(encoding="utf-8")
        text = document(source, {**constants, **string_constants(source)}, web_file, revision)
        (OUTPUT / name).write_text(text, encoding="utf-8")
        print(f"wrote {OUTPUT / name}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv))
    except ImportFailure as error:
        print(f"import-legal-texts: {error}", file=sys.stderr)
        sys.exit(1)
