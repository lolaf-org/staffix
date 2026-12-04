#
# Copyright © 2024-2026 Lolaf.org
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

"""Stages the sources of staffix.lolaf.org for Zensical, which runs no MkDocs hooks.

The markdown is written for GitHub, where a link resolves against the repository. The site holds only docs/, so the
staged copy rewrites a link leaving docs/ to its GitHub URL, and the two READMEs become the home and guides pages. It
also writes llms.txt (llmstxt.org) from docs-site/llms.md and the guides table, and llms-full.txt, every page in nav
order with absolute links, so an agent gets the whole documentation in one fetch.

Usage: python3 docs-site/stage.py [staging directory, default target/docs-site], then zensical build there.
"""
import posixpath
import re
import shutil
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GITHUB = "https://github.com/lolaf-org/staffix"
BRANCH = "main"
LINK_TARGET = re.compile(r"\]\(([^)\s]+)")
FENCE = re.compile(r"^\s*(```|~~~)")
SCHEME = re.compile(r"^[a-zA-Z][a-zA-Z0-9+.-]*:")
SITE_URL = re.compile(r"^site_url: *(\S+)$", re.MULTILINE)
NAV_PAGE = re.compile(r"^ *- +(?:[^:\n]+: +)?(\S+\.md)$", re.MULTILINE)
SITE_PAGE_BY_REPO_PATH = {"README.md": "index.md", "docs/README.md": "guides.md"}
REPO_PATH_BY_SITE_PAGE = {page: path for path, page in SITE_PAGE_BY_REPO_PATH.items()}
GUIDE_ROW = re.compile(r"^\| *\[([^\]]+)\]\(([^)]+)\) *\| *(.+?) *\|$", re.MULTILINE)


def stage(staging):
    config = (ROOT / "mkdocs.yml").read_text(encoding="utf-8")
    site_url = SITE_URL.search(config).group(1)
    if staging.exists():
        shutil.rmtree(staging)
    shutil.copytree(ROOT / "docs", staging / "docs", ignore=shutil.ignore_patterns("README.md"))
    shutil.copy2(ROOT / "mkdocs.yml", staging)

    absolute_markdown_by_page = {}
    for site_path in site_pages():
        repo_path = REPO_PATH_BY_SITE_PAGE.get(site_path, "docs/" + site_path)
        markdown = rewrite_links((ROOT / repo_path).read_text(encoding="utf-8"),
                                 lambda match: "](" + site_target(match.group(1), site_path, repo_path))
        (staging / "docs" / site_path).write_text(markdown, encoding="utf-8")
        absolute_markdown_by_page[site_path] = rewrite_links(
            markdown, lambda match: "](" + absolute_url(match.group(1), site_path, site_url))

    full = [f"Source: {absolute_url(page, '', site_url)}\n\n{absolute_markdown_by_page[page]}"
            for page in nav_pages(config)]
    (staging / "docs" / "llms-full.txt").write_text("\n\n---\n\n".join(full), encoding="utf-8")
    (staging / "docs" / "llms.txt").write_text(llms_txt(site_url, absolute_markdown_by_page["guides.md"]),
                                               encoding="utf-8")


def site_pages():
    return [*REPO_PATH_BY_SITE_PAGE, *(page.name for page in (ROOT / "docs").glob("*.md") if page.name != "README.md")]


def nav_pages(config):
    return NAV_PAGE.findall(config.split("\nnav:\n", 1)[1])


def llms_txt(site_url, guides_markdown):
    intro = (ROOT / "docs-site" / "llms.md").read_text(encoding="utf-8").rstrip()
    guides = [f"- [Overview]({site_url}): what Staffix is, its figures and a quickstart"]
    guides += [f"- [{title}]({url}): {answers}" for title, url, answers in GUIDE_ROW.findall(guides_markdown)]
    return (f"{intro}\n\n## Docs\n\n" + "\n".join(guides)
            + f"\n\n## Optional\n\n- [llms-full.txt]({site_url}llms-full.txt): every page above in one"
            " markdown file\n")


def rewrite_links(markdown, rewrite):
    in_fence = False
    lines = markdown.split("\n")
    for i, line in enumerate(lines):
        if FENCE.match(line):
            in_fence = not in_fence
        elif not in_fence:
            lines[i] = LINK_TARGET.sub(rewrite, line)
    return "\n".join(lines)


def absolute_url(target, page_site_path, site_url):
    if SCHEME.match(target):
        return target
    path, hash_mark, fragment = target.partition("#")
    site_path = posixpath.normpath(posixpath.join(posixpath.dirname(page_site_path), path)) if path else page_site_path
    page_url = "" if site_path == "index.md" else site_path.removesuffix(".md") + "/"
    return site_url + page_url + hash_mark + fragment


def site_target(target, page_site_path, page_repo_path):
    if SCHEME.match(target) or target.startswith(("#", "/")):
        return target
    path, hash_mark, fragment = target.partition("#")
    repo_path = posixpath.normpath(posixpath.join(posixpath.dirname(page_repo_path), path))
    if repo_path.startswith(".."):
        return target
    if repo_path in SITE_PAGE_BY_REPO_PATH:
        site_path = SITE_PAGE_BY_REPO_PATH[repo_path]
    elif repo_path.startswith("docs/"):
        site_path = repo_path[len("docs/"):]
    else:
        kind = "tree" if (ROOT / repo_path).is_dir() else "blob"
        return f"{GITHUB}/{kind}/{BRANCH}/{repo_path}{hash_mark}{fragment}"
    relative = posixpath.relpath(site_path, posixpath.dirname(page_site_path) or ".")
    return relative + hash_mark + fragment


if __name__ == "__main__":
    stage(Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / "target" / "docs-site")
