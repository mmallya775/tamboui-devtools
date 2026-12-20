#!/usr/bin/env python3
"""
Checks that relative links in the repository's Markdown files resolve: the target file or folder
exists, and a `#anchor` matches a heading of the target file (GitHub's anchor rules).

    python3 tools/check_links.py        # exit code 1 and one line per broken link
"""
import os, re, subprocess, sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LINK = re.compile(r"(?<!!)\[(?:[^\]\[]|\[[^\]]*\])*\]\(([^)\s]+)(?:\s+\"[^\"]*\")?\)")


def markdown_files():
    out = subprocess.run(["git", "ls-files", "*.md"], cwd=ROOT, capture_output=True, text=True, check=True)
    return [line for line in out.stdout.splitlines() if line]


def strip_code(text):
    """Removes fenced code blocks and inline code, where brackets aren't links."""
    text = re.sub(r"^```.*?^```", "", text, flags=re.S | re.M)
    return re.sub(r"`[^`\n]*`", "", text)


def anchors(path):
    """GitHub-style anchors of all headings in a Markdown file."""
    seen, result = {}, set()
    with open(path, encoding="utf-8") as f:
        text = re.sub(r"^```.*?^```", "", f.read(), flags=re.S | re.M)
    for m in re.finditer(r"^#{1,6}\s+(.*?)\s*#*\s*$", text, flags=re.M):
        title = re.sub(r"\[([^\]]*)\]\([^)]*\)", r"\1", m.group(1))  # links keep their text
        slug = re.sub(r"[^\w\- ]", "", title.lower()).replace(" ", "-")
        n = seen.get(slug, 0)
        seen[slug] = n + 1
        result.add(slug if n == 0 else f"{slug}-{n}")
    return result


def main():
    broken = []
    for md in markdown_files():
        with open(os.path.join(ROOT, md), encoding="utf-8") as f:
            text = strip_code(f.read())
        for target in LINK.findall(text):
            if re.match(r"[a-z]+:", target):  # http:, https:, mailto:
                continue
            path, _, anchor = target.partition("#")
            resolved = os.path.normpath(os.path.join(ROOT, os.path.dirname(md), path)) if path else os.path.join(ROOT, md)
            if not os.path.exists(resolved):
                broken.append(f"{md}: {target}: no such file")
            elif anchor and resolved.endswith(".md") and anchor not in anchors(resolved):
                broken.append(f"{md}: {target}: no heading with anchor #{anchor}")
    for line in broken:
        print(line)
    print(f"{len(broken)} broken link(s)" if broken else "all relative links resolve")
    sys.exit(1 if broken else 0)


if __name__ == "__main__":
    main()
