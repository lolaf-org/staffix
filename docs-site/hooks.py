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

"""MkDocs hooks building staffix.lolaf.org from docs/ and the root README.

The markdown is written for GitHub, where a link resolves against the repository. The site holds only docs/, so a
link leaving docs/ is rewritten to its GitHub URL, and the two READMEs become the home and guides pages. The hooks
also write llms.txt (llmstxt.org) from docs-site/llms.md and the guides table, and llms-full.txt, every page in nav
order with absolute links, so an agent gets the whole documentation in one fetch.
"""
import posixpath
import re
from pathlib import Path

from mkdocs.structure.files import File

GITHUB = "https://github.com/lolaf-org/staffix"
BRANCH = "main"
LINK_TARGET = re.compile(r"\]\(([^)\s]+)")
FENCE = re.compile(r"^\s*(```|~~~)")
SCHEME = re.compile(r"^[a-zA-Z][a-zA-Z0-9+.-]*:")
SITE_PAGE_BY_REPO_PATH = {"README.md": "index.md", "docs/README.md": "guides.md"}
REPO_PATH_BY_SITE_PAGE = {page: path for path, page in SITE_PAGE_BY_REPO_PATH.items()}
GUIDE_ROW = re.compile(r"^\| *\[([^\]]+)\]\(([^)]+)\) *\| *(.+?) *\|$", re.MULTILINE)

nav_order = []
absolute_markdown_by_page = {}


def on_files(files, config):
    root = repo_root(config)
    docs_readme = files.get_file_from_path("README.md")
    files.remove(docs_readme)
    files.append(File.generated(config, "guides.md", abs_src_path=docs_readme.abs_src_path))
    files.append(File.generated(config, "index.md", abs_src_path=str(root / "README.md")))
    return files


def on_nav(nav, config, files):
    nav_order[:] = [page.file.src_uri for page in nav.pages]
    return nav


def on_page_markdown(markdown, page, config, files):
    root = repo_root(config)
    page_site_path = page.file.src_uri
    page_repo_path = REPO_PATH_BY_SITE_PAGE.get(page_site_path, "docs/" + page_site_path)

    def rewrite(match):
        return "](" + site_target(match.group(1), page_site_path, page_repo_path, root)

    def make_absolute(match):
        return "](" + absolute_url(match.group(1), page_site_path, config.site_url)

    site_markdown = rewrite_links(markdown, rewrite)
    absolute_markdown_by_page[page_site_path] = rewrite_links(site_markdown, make_absolute)
    return site_markdown


def on_post_build(config):
    site_dir = Path(config.site_dir)
    full = [f"Source: {absolute_url(page, '', config.site_url)}\n\n{absolute_markdown_by_page[page]}"
            for page in nav_order]
    (site_dir / "llms-full.txt").write_text("\n\n---\n\n".join(full), encoding="utf-8")
    (site_dir / "llms.txt").write_text(llms_txt(config), encoding="utf-8")


def llms_txt(config):
    intro = (repo_root(config) / "docs-site" / "llms.md").read_text(encoding="utf-8").rstrip()
    guides = [f"- [Overview]({config.site_url}): what Staffix is, its figures and a quickstart"]
    guides += [f"- [{title}]({url}): {answers}"
               for title, url, answers in GUIDE_ROW.findall(absolute_markdown_by_page["guides.md"])]
    return (f"{intro}\n\n## Docs\n\n" + "\n".join(guides)
            + f"\n\n## Optional\n\n- [llms-full.txt]({config.site_url}llms-full.txt): every page above in one"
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


def site_target(target, page_site_path, page_repo_path, root):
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
        kind = "tree" if (root / repo_path).is_dir() else "blob"
        return f"{GITHUB}/{kind}/{BRANCH}/{repo_path}{hash_mark}{fragment}"
    relative = posixpath.relpath(site_path, posixpath.dirname(page_site_path) or ".")
    return relative + hash_mark + fragment


def repo_root(config):
    return Path(config.config_file_path).parent
