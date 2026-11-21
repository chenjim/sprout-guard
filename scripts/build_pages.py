#!/usr/bin/env python3
"""
青芽守护 (SproutGuard) 统一官网 + 文档中心 + 在线远程控制台静态站点生成器。
零外部依赖（仅用 Python 3 标准库），1 秒内将 docs/**/*.md、CHANGELOG.md 与 web/remote/
编译为 Apple / VitePress 极简美学风格的 GitLab Pages 站点。
"""

import argparse
import html
import json
import os
import re
import shutil
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
WORKBUDDY_INVITE_URL = "https://www.workbuddy.cn/events/invite?inviteCode=zk9gtlqezctw5d6z"
GITLAB_REPO_URL = "https://gitlab.com/altjz/sprout-guard"
MANIFEST_URL = "https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version.json"
MANIFEST_API_URL = "https://gitlab.com/api/v4/projects/88703576/repository/files/pad-time-guard%2Fversion.json/raw?ref=ota"
HISTORY_URL = "https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/history.json"
HISTORY_API_URL = "https://gitlab.com/api/v4/projects/88703576/repository/files/pad-time-guard%2Fhistory.json/raw?ref=ota"
PACKAGES_URL = "https://gitlab.com/altjz/apk-dist/-/packages"

NAV_SECTIONS = [
    (
        "快速开始",
        [
            ("guide/what-is-sproutguard", "认识青芽守护", "docs/guide/what-is-sproutguard.md"),
            ("guide/install-with-ai", "AI 助手 1 分钟装机", "docs/guide/install-with-ai.md"),
            ("guide/install-manual", "手动 ADB 与脚本激活", "docs/guide/install-manual.md"),
            ("guide/first-setup", "首次配置必做 4 件事", "docs/guide/first-setup.md"),
        ],
    ),
    (
        "核心功能",
        [
            ("features/time-rules", "四维控时引擎与场景", "docs/features/time-rules.md"),
            ("features/remote-control", "统一远程控制与安全", "docs/features/remote-control.md"),
            ("features/wechat-push", "微信推送与扫码绑定", "docs/features/wechat-push.md"),
            ("features/music-and-tools", "音乐软拦截与隐藏工具", "docs/features/music-and-tools.md"),
            ("features/security-and-escape", "身份认证、急救与卸载", "docs/features/security-and-escape.md"),
        ],
    ),
    (
        "参考与排障",
        [
            ("reference/devices", "设备兼容与实测状态", "docs/reference/devices.md"),
            ("reference/faq", "常见问题与排障 (FAQ)", "docs/reference/faq.md"),
            ("reference/changelog", "更新日志与历史版本", "CHANGELOG.md"),
        ],
    ),
    (
        "开发者",
        [
            ("dev/build", "本地构建与架构说明", "docs/dev/build.md"),
        ],
    ),
]


def read_app_version():
    gradle = ROOT / "app/build.gradle.kts"
    ver_name, ver_code = "3.23.1", 240
    if gradle.is_file():
        txt = gradle.read_text(encoding="utf-8")
        m1 = re.search(r'versionName\s*=\s*"([^"]+)"', txt)
        m2 = re.search(r"versionCode\s*=\s*(\d+)", txt)
        if m1:
            ver_name = m1.group(1)
        if m2:
            ver_code = int(m2.group(1))
    return ver_name, ver_code


def slugify(text, seen):
    clean = re.sub(r"<[^>]+>", "", text).strip().lower()
    clean = re.sub(r"[^\w\u4e00-\u9fff\- ]+", "", clean)
    clean = re.sub(r"\s+", "-", clean).strip("-") or "section"
    base = clean
    idx = 2
    while clean in seen:
        clean = f"{base}-{idx}"
        idx += 1
    seen.add(clean)
    return clean


def render_inline(text):
    placeholders = []

    def stash(fragment):
        key = f"\x00PH{len(placeholders)}\x00"
        placeholders.append(fragment)
        return key

    # Inline code first
    def repl_code(m):
        return stash(f"<code>{html.escape(m.group(1))}</code>")

    text = re.sub(r"`([^`]+)`", repl_code, text)

    # Markdown links [label](url)
    def repl_link(m):
        label = render_inline_no_links(m.group(1))
        href = html.escape(m.group(2).strip(), quote=True)
        extra = ' target="_blank" rel="noopener"' if href.startswith("http") else ""
        return stash(f'<a href="{href}"{extra}>{label}</a>')

    text = re.sub(r"\[([^\]]+)\]\(([^)]+)\)", repl_link, text)

    # Autolinks <https://...>
    def repl_auto(m):
        u = html.escape(m.group(1), quote=True)
        return stash(f'<a href="{u}" target="_blank" rel="noopener">{u}</a>')

    text = re.sub(r"<(https?://[^>]+)>", repl_auto, text)

    escaped = render_inline_no_links(text)
    for i, frag in enumerate(placeholders):
        escaped = escaped.replace(f"\x00PH{i}\x00", frag)
    return escaped


def render_inline_no_links(text):
    s = html.escape(text)
    s = re.sub(r"\*\*([^*]+)\*\*", r"<strong>\1</strong>", s)
    s = re.sub(r"\*([^*]+)\*", r"<em>\1</em>", s)
    return s


def render_markdown(md_text):
    lines = md_text.replace("\r\n", "\n").split("\n")
    out = []
    toc = []
    seen_ids = set()
    i = 0
    n = len(lines)

    while i < n:
        line = lines[i]
        stripped = line.strip()

        if not stripped:
            i += 1
            continue

        # Widget placeholder comment
        if stripped == "<!-- WORKBUDDY_PROMPT_WIDGET -->":
            out.append("<!-- WORKBUDDY_PROMPT_WIDGET -->")
            i += 1
            continue

        # Fenced code block
        if stripped.startswith("```"):
            lang = stripped[3:].strip()
            code_lines = []
            i += 1
            while i < n and not lines[i].strip().startswith("```"):
                code_lines.append(lines[i])
                i += 1
            i += 1
            code_escaped = html.escape("\n".join(code_lines))
            lang_badge = f'<span class="code-lang">{html.escape(lang)}</span>' if lang else ""
            out.append(
                f'<div class="code-wrap">{lang_badge}'
                f'<button type="button" class="code-copy" onclick="copyCodeBlock(this)">复制</button>'
                f"<pre><code>{code_escaped}</code></pre></div>"
            )
            continue

        # Horizontal rule
        if re.match(r"^-{3,}$|^\*{3,}$", stripped):
            out.append("<hr />")
            i += 1
            continue

        # Headings
        hm = re.match(r"^(#{1,4})\s+(.+)$", stripped)
        if hm:
            lvl = len(hm.group(1))
            raw_title = hm.group(2).strip()
            hid = slugify(raw_title, seen_ids)
            rendered = render_inline(raw_title)
            plain_title = re.sub(r"<[^>]+>", "", rendered)
            if lvl in (2, 3):
                toc.append({"level": lvl, "id": hid, "text": plain_title})
            out.append(f'<h{lvl} id="{hid}">{rendered}<a class="anchor" href="#{hid}" aria-label="锚点">#</a></h{lvl}>')
            i += 1
            continue

        # Blockquote / Callout
        if stripped.startswith(">"):
            bq_lines = []
            while i < n and lines[i].strip().startswith(">"):
                bq_lines.append(re.sub(r"^>\s?", "", lines[i].strip()))
                i += 1
            inner_html = "<br />".join(render_inline(x) for x in bq_lines if x.strip() != "")
            out.append(f'<blockquote class="callout">{inner_html}</blockquote>')
            continue

        # Table
        if "|" in stripped and i + 1 < n and re.match(r"^\|?[\s:\-|]+\|[\s:\-|]*$", lines[i + 1].strip()):
            def split_row(r):
                r = r.strip()
                if r.startswith("|"):
                    r = r[1:]
                if r.endswith("|"):
                    r = r[:-1]
                return [c.strip() for c in r.split("|")]

            headers = split_row(lines[i])
            i += 2
            rows = []
            while i < n and "|" in lines[i] and lines[i].strip():
                rows.append(split_row(lines[i]))
                i += 1
            thead = "".join(f"<th>{render_inline(c)}</th>" for c in headers)
            tbody_rows = []
            for row in rows:
                tds = "".join(f"<td>{render_inline(c)}</td>" for c in row)
                tbody_rows.append(f"<tr>{tds}</tr>")
            out.append(
                f'<div class="table-wrap"><table><thead><tr>{thead}</tr></thead>'
                f'<tbody>{"".join(tbody_rows)}</tbody></table></div>'
            )
            continue

        # Unordered list
        if re.match(r"^[\*\-]\s+", stripped):
            items = []
            while i < n:
                cur = lines[i]
                cs = cur.strip()
                if re.match(r"^[\*\-]\s+", cs):
                    item_txt = re.sub(r"^[\*\-]\s+", "", cs)
                    items.append([item_txt])
                    i += 1
                elif items and (cur.startswith("  ") or cur.startswith("\t")) and cs:
                    if re.match(r"^[\*\-]\s+", cs):
                        items[-1].append("· " + re.sub(r"^[\*\-]\s+", "", cs))
                    else:
                        items[-1].append(cs)
                    i += 1
                else:
                    break
            li_html = "".join("<li>" + "<br />".join(render_inline(p) for p in parts) + "</li>" for parts in items)
            out.append(f"<ul>{li_html}</ul>")
            continue

        # Ordered list
        if re.match(r"^\d+\.\s+", stripped):
            items = []
            while i < n:
                cur = lines[i]
                cs = cur.strip()
                if re.match(r"^\d+\.\s+", cs):
                    item_txt = re.sub(r"^\d+\.\s+", "", cs)
                    items.append([item_txt])
                    i += 1
                elif items and (cur.startswith("  ") or cur.startswith("\t")) and cs:
                    if re.match(r"^[\*\-]\s+", cs):
                        items[-1].append("· " + re.sub(r"^[\*\-]\s+", "", cs))
                    else:
                        items[-1].append(cs)
                    i += 1
                else:
                    break
            li_html = "".join("<li>" + "<br />".join(render_inline(p) for p in parts) + "</li>" for parts in items)
            out.append(f"<ol>{li_html}</ol>")
            continue

        # Paragraph
        para = []
        while i < n and lines[i].strip():
            s = lines[i].strip()
            if (
                s.startswith("#")
                or s.startswith("```")
                or s.startswith(">")
                or re.match(r"^[\*\-]\s+", s)
                or re.match(r"^\d+\.\s+", s)
                or re.match(r"^-{3,}$", s)
                or s == "<!-- WORKBUDDY_PROMPT_WIDGET -->"
            ):
                break
            para.append(s)
            i += 1
        out.append("<p>" + " ".join(render_inline(p) for p in para) + "</p>")

    return "\n".join(out), toc


def plain_excerpt(md_text):
    txt = re.sub(r"```[\s\S]*?```", " ", md_text)
    txt = re.sub(r"<!--.*?-->", " ", txt)
    txt = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", txt)
    txt = re.sub(r"[#>*`|_\-]", " ", txt)
    txt = re.sub(r"\s+", " ", txt).strip()
    return txt[:480]


COMMON_CSS = r"""
:root {
  --bg: #F5F5F7;
  --surface: #FFFFFF;
  --surface-soft: #FAFAFC;
  --ink: #1D1D1F;
  --ink-2: #515154;
  --ink-3: #86868B;
  --blue: #007AFF;
  --blue-hover: #0066D6;
  --blue-soft: rgba(0, 122, 255, 0.10);
  --green: #34C759;
  --green-dark: #1E8E3E;
  --green-soft: rgba(52, 199, 89, 0.13);
  --indigo: #5856D6;
  --orange: #FF9500;
  --border: rgba(0, 0, 0, 0.08);
  --shadow: 0 10px 30px rgba(0, 0, 0, 0.045), 0 1px 3px rgba(0, 0, 0, 0.03);
  --shadow-hero: 0 22px 54px rgba(0, 122, 255, 0.10), 0 4px 14px rgba(0, 0, 0, 0.04);
  --code-bg: #1C1C1E;
  --code-ink: #F2F2F7;
  --nav-bg: rgba(245, 245, 247, 0.84);
}
[data-theme="dark"] {
  --bg: #0D0D0F;
  --surface: #18181B;
  --surface-soft: #202024;
  --ink: #F5F5F7;
  --ink-2: #C7C7CC;
  --ink-3: #8E8E93;
  --blue: #0A84FF;
  --blue-hover: #409CFF;
  --blue-soft: rgba(10, 132, 255, 0.18);
  --green-dark: #30D158;
  --green-soft: rgba(48, 209, 88, 0.16);
  --border: rgba(255, 255, 255, 0.10);
  --shadow: 0 10px 30px rgba(0, 0, 0, 0.35);
  --shadow-hero: 0 22px 54px rgba(0, 0, 0, 0.45);
  --code-bg: #111114;
  --nav-bg: rgba(13, 13, 15, 0.82);
}
* { box-sizing: border-box; margin: 0; padding: 0; -webkit-font-smoothing: antialiased; }
html { scroll-behavior: smooth; }
body {
  font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", "SF Pro Text", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif;
  background: var(--bg);
  color: var(--ink);
  line-height: 1.65;
  overflow-x: hidden;
}
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; }

/* 顶部毛玻璃导航 */
.navbar {
  position: sticky; top: 0; z-index: 100;
  background: var(--nav-bg);
  backdrop-filter: saturate(180%) blur(20px);
  -webkit-backdrop-filter: saturate(180%) blur(20px);
  border-bottom: 1px solid var(--border);
}
.nav-inner {
  max-width: 1320px; margin: 0 auto; padding: 12px 24px;
  display: flex; align-items: center; justify-content: space-between; gap: 14px;
}
.nav-left { display: flex; align-items: center; gap: 14px; }
.brand { display: flex; align-items: center; gap: 10px; text-decoration: none; color: var(--ink); }
.brand-logo { width: 32px; height: 32px; border-radius: 9px; flex-shrink: 0; display: block; }
.brand-name { font-size: 16.5px; font-weight: 700; letter-spacing: -0.02em; }
.brand-sub { font-size: 11px; color: var(--ink-3); font-weight: 500; }
.search-trigger {
  display: inline-flex; align-items: center; gap: 8px;
  background: var(--surface); color: var(--ink-3);
  border: 1px solid var(--border); border-radius: 10px;
  padding: 6px 12px; font-size: 13px; cursor: pointer;
  transition: border-color .15s, color .15s;
}
.search-trigger:hover { border-color: var(--blue); color: var(--ink); }
.kbd {
  font-size: 11px; padding: 1px 6px; border-radius: 5px;
  background: var(--surface-soft); border: 1px solid var(--border); color: var(--ink-3);
}
.nav-links { display: flex; align-items: center; gap: 18px; }
.nav-links a {
  text-decoration: none; color: var(--ink-2); font-size: 14px; font-weight: 500;
  transition: color .15s;
}
.nav-links a:hover, .nav-links a.active { color: var(--blue); }
.nav-pill {
  background: var(--ink); color: var(--bg) !important;
  padding: 6px 14px; border-radius: 999px; font-size: 13px !important; font-weight: 600 !important;
}
.icon-btn {
  background: var(--surface); color: var(--ink-2); border: 1px solid var(--border);
  border-radius: 10px; width: 34px; height: 34px; display: inline-flex;
  align-items: center; justify-content: center; cursor: pointer; font-size: 15px;
}
.icon-btn:hover { color: var(--ink); border-color: var(--blue); }
.mobile-menu-btn { display: none; }

/* 通用按钮与徽章 */
.btn {
  display: inline-flex; align-items: center; justify-content: center; gap: 8px;
  padding: 12px 22px; border-radius: 14px; font-size: 14.5px; font-weight: 600;
  text-decoration: none; cursor: pointer; border: none; transition: transform .15s, background .15s, box-shadow .15s;
}
a.btn, .doc-body a.btn { text-decoration: none !important; }
.btn:hover { transform: translateY(-1px); }
.btn-primary, a.btn-primary, .doc-body a.btn-primary { background: var(--blue); color: #FFFFFF !important; box-shadow: 0 8px 20px rgba(0, 122, 255, 0.24); }
.btn-primary:hover, a.btn-primary:hover, .doc-body a.btn-primary:hover { background: var(--blue-hover); color: #FFFFFF !important; }
.btn-green, a.btn-green, .doc-body a.btn-green { background: linear-gradient(135deg, #28B84D 0%, #1E9E40 100%); color: #FFFFFF !important; box-shadow: 0 8px 20px rgba(52, 199, 89, 0.24); }
.btn-indigo, a.btn-indigo, .doc-body a.btn-indigo { background: var(--indigo); color: #FFFFFF !important; box-shadow: 0 8px 20px rgba(88, 86, 214, 0.24); }
.btn-secondary, a.btn-secondary, .doc-body a.btn-secondary { background: var(--surface-soft); color: var(--ink) !important; border: 1px solid var(--border); }
.btn-secondary:hover, a.btn-secondary:hover, .doc-body a.btn-secondary:hover { background: var(--border); color: var(--ink) !important; }
.badge {
  display: inline-flex; align-items: center; gap: 5px;
  padding: 3px 10px; border-radius: 999px; font-size: 12px; font-weight: 600;
}
.badge-green { background: var(--green-soft); color: var(--green-dark); }
.badge-blue { background: var(--blue-soft); color: var(--blue); }
.badge-gray { background: var(--surface-soft); color: var(--ink-2); border: 1px solid var(--border); }

/* 首页容器 */
.home-container { max-width: 1120px; margin: 0 auto; padding: 0 24px; }
.hero { padding: 44px 0 36px; display: grid; grid-template-columns: 1.08fr 0.96fr; gap: 34px; align-items: center; }
.hero-eyebrow {
  display: inline-flex; align-items: center; gap: 8px;
  background: var(--surface); border: 1px solid var(--border);
  padding: 5px 13px; border-radius: 999px; font-size: 12.5px; font-weight: 600;
  color: var(--green-dark); margin-bottom: 18px;
}
.pulse-dot { width: 8px; height: 8px; border-radius: 50%; background: var(--green); box-shadow: 0 0 0 4px rgba(52,199,89,0.2); }
.hero h1 {
  font-size: clamp(30px, 4.2vw, 46px); font-weight: 800; letter-spacing: -0.03em;
  line-height: 1.15; margin-bottom: 16px;
}
.hero-desc { font-size: 15.5px; color: var(--ink-2); margin-bottom: 24px; max-width: 540px; }
.hero-actions { display: flex; flex-wrap: wrap; gap: 11px; margin-bottom: 16px; }
.hero-sublinks { display: flex; flex-wrap: wrap; gap: 16px; font-size: 13px; color: var(--ink-3); }
.hero-sublinks a { color: var(--ink-2); text-decoration: none; }
.hero-sublinks a:hover { color: var(--blue); }

/* 首屏右侧 Apple 分段双标签卡片 */
.dl-card {
  background: var(--surface); border: 1px solid var(--border); border-radius: 24px;
  padding: 22px 24px; box-shadow: var(--shadow-hero);
}
.seg-control {
  display: grid; grid-template-columns: 1fr 1fr; gap: 4px;
  background: var(--bg); padding: 4px; border-radius: 14px;
  border: 1px solid var(--border); margin-bottom: 18px;
}
.seg-btn {
  border: none; background: transparent; color: var(--ink-2);
  padding: 9px 10px; border-radius: 10px; font-size: 13.5px; font-weight: 600;
  cursor: pointer; transition: background .18s, color .18s, box-shadow .18s;
  display: inline-flex; align-items: center; justify-content: center; gap: 6px;
}
.seg-btn:hover { color: var(--ink); }
.seg-btn.active {
  background: var(--surface); color: var(--ink);
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.08);
}
.seg-rec {
  font-size: 10.5px; font-weight: 700; padding: 1px 6px; border-radius: 999px;
  background: var(--green-soft); color: var(--green-dark);
}
.tab-panel { display: none; }
.tab-panel.active { display: block; }
.ai-step-card {
  background: var(--surface-soft); border: 1px solid var(--border);
  border-radius: 14px; padding: 13px 15px; margin-bottom: 12px;
}
.ai-step-row {
  display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap;
}
.ai-step-title { font-size: 13.5px; font-weight: 700; color: var(--ink); margin-bottom: 2px; }
.ai-step-desc { font-size: 12.5px; color: var(--ink-2); line-height: 1.5; }
.ai-footer-row {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  margin-top: 12px; padding-top: 12px; border-top: 1px solid var(--border);
  font-size: 12.5px;
}
.ai-footer-row a { color: var(--blue); text-decoration: none; font-weight: 600; }
.ai-footer-row a:hover { text-decoration: underline; }
.mini-text-btn {
  border: none; background: transparent; color: var(--ink-2); font-size: 12.5px; font-weight: 600;
  cursor: pointer; padding: 2px 0;
}
.mini-text-btn:hover { color: var(--blue); }
.dl-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-bottom: 12px; flex-wrap: wrap; }
.dl-ver { font-size: 21px; font-weight: 700; letter-spacing: -0.02em; margin-bottom: 10px; }
.dl-notes {
  background: var(--surface-soft); border: 1px solid var(--border); border-radius: 12px;
  padding: 10px 13px; font-size: 13px; color: var(--ink-2); margin-bottom: 16px; word-break: break-word;
}
.dl-qr-row { display: flex; align-items: center; gap: 16px; margin-bottom: 16px; }
.qr-box {
  width: 112px; height: 112px; flex-shrink: 0; background: #fff; border-radius: 14px;
  padding: 8px; border: 1px solid var(--border); display: flex; align-items: center; justify-content: center;
}
.qr-box canvas, .qr-box img { max-width: 100%; max-height: 100%; display: block; }
.dl-meta { font-size: 12.5px; color: var(--ink-2); display: flex; flex-direction: column; gap: 6px; min-width: 0; }
.dl-meta .sha { font-size: 11.5px; color: var(--ink-3); word-break: break-all; }
.dl-card-btns { display: flex; gap: 8px; flex-wrap: wrap; }
.dl-card-btns .btn { padding: 10px 14px; font-size: 13.5px; border-radius: 12px; flex: 1; min-width: 120px; }

/* 首页区块 */
.home-sec { padding: 34px 0; }
.home-sec-head { display: flex; align-items: flex-end; justify-content: space-between; gap: 14px; margin-bottom: 20px; flex-wrap: wrap; }
.home-sec-head h2 { font-size: 24px; font-weight: 700; letter-spacing: -0.02em; }
.home-sec-head p { font-size: 14.5px; color: var(--ink-2); margin-top: 4px; }
.grid-4 { display: grid; grid-template-columns: repeat(2, 1fr); gap: 16px; }
.feature-card {
  background: var(--surface); border: 1px solid var(--border); border-radius: 20px;
  padding: 22px; box-shadow: var(--shadow); text-decoration: none; color: inherit;
  display: flex; flex-direction: column; gap: 8px; transition: transform .18s, border-color .18s;
}
.feature-card:hover { transform: translateY(-2px); border-color: var(--blue); }
.feature-icon {
  width: 40px; height: 40px; border-radius: 12px; display: flex;
  align-items: center; justify-content: center; font-size: 19px;
}
.feature-card h3 { font-size: 17px; font-weight: 700; }
.feature-card p { font-size: 14px; color: var(--ink-2); }
.feature-more { font-size: 13px; font-weight: 600; color: var(--blue); margin-top: auto; padding-top: 4px; }

/* 3 步上手 */
.steps-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 16px; }
.step-card {
  background: var(--surface); border: 1px solid var(--border); border-radius: 20px;
  padding: 22px; box-shadow: var(--shadow); display: flex; flex-direction: column; gap: 8px;
}
.step-num {
  width: 28px; height: 28px; border-radius: 999px; background: var(--blue-soft); color: var(--blue);
  font-size: 13px; font-weight: 700; display: inline-flex; align-items: center; justify-content: center;
}
.step-card h3 { font-size: 16.5px; font-weight: 700; }
.step-card p { font-size: 13.5px; color: var(--ink-2); }
.step-card a { font-size: 13px; font-weight: 600; color: var(--blue); text-decoration: none; margin-top: auto; padding-top: 6px; }

/* 文档中心三栏布局 */
.doc-shell {
  max-width: 1320px; margin: 0 auto; padding: 24px;
  display: grid; grid-template-columns: 248px minmax(0, 1fr) 216px; gap: 32px; align-items: start;
}
.sidebar {
  position: sticky; top: 76px; max-height: calc(100vh - 96px); overflow-y: auto;
  padding-right: 8px;
}
.side-group { margin-bottom: 20px; }
.side-title {
  font-size: 12px; font-weight: 700; color: var(--ink-3); text-transform: uppercase;
  letter-spacing: 0.04em; padding: 4px 10px 6px;
}
.side-link {
  display: block; text-decoration: none; color: var(--ink-2); font-size: 14px; font-weight: 500;
  padding: 7px 12px; border-radius: 10px; margin-bottom: 2px; transition: background .15s, color .15s;
}
.side-link:hover { background: var(--surface); color: var(--ink); }
.side-link.active { background: var(--blue-soft); color: var(--blue); font-weight: 600; }

.doc-main {
  background: var(--surface); border: 1px solid var(--border); border-radius: 24px;
  padding: 34px 38px; box-shadow: var(--shadow); min-width: 0;
}
.doc-body h1 { font-size: 30px; font-weight: 800; letter-spacing: -0.025em; margin-bottom: 18px; line-height: 1.25; }
.doc-body h2 {
  font-size: 21px; font-weight: 700; letter-spacing: -0.015em;
  margin: 30px 0 12px; padding-top: 18px; border-top: 1px solid var(--border);
  scroll-margin-top: 84px;
}
.doc-body h3 { font-size: 17px; font-weight: 700; margin: 22px 0 8px; scroll-margin-top: 84px; }
.doc-body h4 { font-size: 15px; font-weight: 700; margin: 16px 0 6px; scroll-margin-top: 84px; }
.doc-body .anchor { opacity: 0; margin-left: 6px; color: var(--blue); text-decoration: none; font-weight: 500; }
.doc-body h2:hover .anchor, .doc-body h3:hover .anchor { opacity: 1; }
.doc-body p { margin-bottom: 14px; font-size: 15px; color: var(--ink-2); }
.doc-body strong { color: var(--ink); font-weight: 600; }
.doc-body a { color: var(--blue); text-decoration: none; font-weight: 500; }
.doc-body a:hover { text-decoration: underline; }
.doc-body ul, .doc-body ol { padding-left: 22px; margin-bottom: 16px; display: flex; flex-direction: column; gap: 7px; color: var(--ink-2); font-size: 15px; }
.doc-body code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 0.88em; background: var(--surface-soft); border: 1px solid var(--border);
  padding: 2px 6px; border-radius: 6px; color: var(--ink);
}
.doc-body hr { border: none; border-top: 1px solid var(--border); margin: 24px 0; }
.callout {
  background: var(--blue-soft); border-left: 4px solid var(--blue); border-radius: 12px;
  padding: 14px 16px; margin: 16px 0; font-size: 14px; color: var(--ink);
}
.code-wrap {
  position: relative; background: var(--code-bg); color: var(--code-ink);
  border-radius: 14px; padding: 16px 18px; margin: 14px 0 18px; overflow-x: auto;
}
.code-wrap pre { margin: 0; font-size: 13px; line-height: 1.65; }
.code-wrap code { background: none; border: none; padding: 0; color: inherit; font-size: inherit; }
.code-lang { position: absolute; top: 8px; right: 64px; font-size: 11px; color: #8E8E93; text-transform: uppercase; }
.code-copy {
  position: absolute; top: 8px; right: 10px; background: rgba(255,255,255,0.14); color: #fff;
  border: none; border-radius: 7px; padding: 4px 10px; font-size: 11px; font-weight: 600; cursor: pointer;
}
.code-copy:hover { background: rgba(255,255,255,0.25); }
.table-wrap { overflow-x: auto; border: 1px solid var(--border); border-radius: 14px; margin: 16px 0 20px; }
table { width: 100%; border-collapse: collapse; font-size: 14px; text-align: left; }
th { background: var(--surface-soft); padding: 12px 16px; font-weight: 600; color: var(--ink-2); border-bottom: 1px solid var(--border); white-space: nowrap; }
td { padding: 12px 16px; border-bottom: 1px solid var(--border); color: var(--ink); vertical-align: top; }
tr:last-child td { border-bottom: none; }

/* 上一篇 / 下一篇 */
.pager {
  margin-top: 34px; padding-top: 20px; border-top: 1px solid var(--border);
  display: grid; grid-template-columns: 1fr 1fr; gap: 14px;
}
.pager a {
  display: block; text-decoration: none; border: 1px solid var(--border); border-radius: 14px;
  padding: 14px 16px; background: var(--surface-soft); transition: border-color .15s;
}
.pager a:hover { border-color: var(--blue); }
.pager .p-dir { font-size: 12px; color: var(--ink-3); margin-bottom: 3px; }
.pager .p-title { font-size: 14.5px; font-weight: 600; color: var(--blue); }
.pager .next { text-align: right; }

/* 右侧 TOC */
.toc { position: sticky; top: 76px; max-height: calc(100vh - 96px); overflow-y: auto; font-size: 13px; }
.toc-title { font-size: 12px; font-weight: 700; color: var(--ink-3); margin-bottom: 10px; }
.toc a {
  display: block; text-decoration: none; color: var(--ink-3); padding: 4px 0 4px 12px;
  border-left: 2px solid var(--border); transition: color .15s, border-color .15s;
}
.toc a.lvl-3 { padding-left: 22px; font-size: 12.5px; }
.toc a:hover, .toc a.active { color: var(--blue); border-left-color: var(--blue); }

/* WorkBuddy Widget */
.wb-widget {
  background: var(--surface-soft); border: 1px solid var(--border); border-radius: 18px;
  padding: 20px; margin: 18px 0 22px;
}
.wb-step-bar {
  display: flex; align-items: center; justify-content: space-between; gap: 14px; flex-wrap: wrap;
  background: var(--surface); border: 1px solid rgba(0, 122, 255, 0.22); border-radius: 14px;
  padding: 14px 18px; margin-bottom: 14px;
}
.wb-toolbar { display: flex; flex-wrap: wrap; gap: 10px; margin-bottom: 14px; }
.wb-toolbar .btn { padding: 10px 16px; font-size: 13.5px; border-radius: 12px; }
.prompt-box { background: var(--code-bg); color: var(--code-ink); border-radius: 14px; overflow: hidden; }
.prompt-head {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 10px 14px; background: rgba(255,255,255,0.06); font-size: 12px; color: #AEAEB2;
}
.prompt-body {
  padding: 14px 16px; font-size: 12.5px; line-height: 1.6; white-space: pre-wrap; word-break: break-word;
  max-height: 220px; overflow-y: auto; transition: max-height .25s ease;
}
.prompt-body.expanded { max-height: 760px; }

/* 历史版本卡片 */
.rel-list { display: flex; flex-direction: column; gap: 12px; margin: 16px 0 24px; }
.rel-card {
  background: var(--surface-soft); border: 1px solid var(--border); border-radius: 16px;
  padding: 16px 18px;
}
.rel-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; flex-wrap: wrap; margin-bottom: 8px; }
.rel-actions { display: flex; gap: 6px; flex-wrap: wrap; }
.mini-pill-btn {
  padding: 5px 11px; border-radius: 9px; font-size: 12.5px; font-weight: 600;
  text-decoration: none; border: none; cursor: pointer;
  background: var(--blue-soft); color: var(--blue);
}
.mini-pill-btn.subtle { background: var(--surface); color: var(--ink-2); border: 1px solid var(--border); }

/* 模态弹窗（搜索 & WorkBuddy 透明说明） */
.modal-backdrop {
  position: fixed; inset: 0; background: rgba(15, 15, 18, 0.52);
  backdrop-filter: blur(8px); -webkit-backdrop-filter: blur(8px);
  display: flex; align-items: center; justify-content: center; padding: 20px;
  z-index: 1000; opacity: 0; pointer-events: none; transition: opacity .18s ease;
}
.modal-backdrop.open { opacity: 1; pointer-events: auto; }
.modal-card {
  width: 100%; max-width: 460px; background: var(--surface); color: var(--ink);
  border-radius: 22px; padding: 24px; border: 1px solid var(--border);
  box-shadow: 0 24px 60px rgba(0, 0, 0, 0.28);
}
.search-modal-card { max-width: 600px; align-self: flex-start; margin-top: 8vh; padding: 18px; }
.search-input {
  width: 100%; padding: 12px 14px; border-radius: 12px; border: 1px solid var(--border);
  background: var(--surface-soft); color: var(--ink); font-size: 15px; outline: none; margin-bottom: 10px;
}
.search-input:focus { border-color: var(--blue); }
.search-results { max-height: 360px; overflow-y: auto; display: flex; flex-direction: column; gap: 6px; }
.search-hit {
  display: block; text-decoration: none; padding: 10px 12px; border-radius: 11px;
  background: var(--surface-soft); color: var(--ink); border: 1px solid transparent;
}
.search-hit:hover { border-color: var(--blue); }
.search-hit-title { font-size: 14px; font-weight: 600; color: var(--blue); margin-bottom: 2px; }
.search-hit-desc { font-size: 12.5px; color: var(--ink-2); }

.toast {
  position: fixed; bottom: 26px; left: 50%; transform: translateX(-50%) translateY(16px);
  background: rgba(28, 28, 30, 0.92); color: #fff; padding: 10px 18px; border-radius: 999px;
  font-size: 13px; font-weight: 500; opacity: 0; pointer-events: none; transition: opacity .2s, transform .2s; z-index: 1200;
}
.toast.show { opacity: 1; transform: translateX(-50%) translateY(0); }
footer {
  text-align: center; padding: 34px 24px 44px; font-size: 13px; color: var(--ink-3);
  border-top: 1px solid var(--border); margin-top: 40px;
}
footer a { color: var(--ink-2); text-decoration: none; }
footer a:hover { color: var(--blue); }

@media (max-width: 1080px) {
  .doc-shell { grid-template-columns: 220px minmax(0, 1fr); }
  .toc { display: none; }
}
@media (max-width: 860px) {
  .hero { grid-template-columns: 1fr; padding-top: 28px; }
  .grid-4, .steps-grid, .pager { grid-template-columns: 1fr; }
  .nav-links a:not(.nav-pill) { display: none; }
  .search-trigger span.search-label, .search-trigger .kbd { display: none; }
  .mobile-menu-btn { display: inline-flex; }
  .doc-shell { grid-template-columns: 1fr; padding: 16px; }
  .doc-main { padding: 22px 18px; border-radius: 18px; }
  .sidebar {
    position: fixed; top: 60px; left: 0; bottom: 0; width: 270px; z-index: 950;
    background: var(--surface); border-right: 1px solid var(--border); padding: 18px 14px;
    transform: translateX(-105%); transition: transform .22s ease; max-height: none;
  }
  .sidebar.mobile-open { transform: translateX(0); box-shadow: 12px 0 32px rgba(0,0,0,0.22); }
}
"""


COMMON_JS = r"""
const ROOT_REL = document.documentElement.dataset.root || './';
const WORKBUDDY_URL = 'https://www.workbuddy.cn/events/invite?inviteCode=zk9gtlqezctw5d6z';
const MANIFEST_URL = 'https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/version.json';
const MANIFEST_API_URL = 'https://gitlab.com/api/v4/projects/88703576/repository/files/pad-time-guard%2Fversion.json/raw?ref=ota';
const HISTORY_URL = 'https://gitlab.com/altjz/apk-dist/-/raw/ota/pad-time-guard/history.json';
const HISTORY_API_URL = 'https://gitlab.com/api/v4/projects/88703576/repository/files/pad-time-guard%2Fhistory.json/raw?ref=ota';

function escapeHtml(s) {
  return String(s || '').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;').replace(/'/g,'&#39;');
}

function showToast(msg) {
  const el = document.getElementById('toast');
  if (!el) return;
  el.textContent = msg;
  el.classList.add('show');
  clearTimeout(window.__toastTimer);
  window.__toastTimer = setTimeout(() => el.classList.remove('show'), 2400);
}

function copyText(text, msg) {
  if (!text) return;
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(text).then(() => showToast(msg || '已复制')).catch(() => fallbackCopy(text, msg));
  } else {
    fallbackCopy(text, msg);
  }
}

function fallbackCopy(text, msg) {
  const ta = document.createElement('textarea');
  ta.value = text; ta.style.position = 'fixed'; ta.style.opacity = '0';
  document.body.appendChild(ta); ta.select(); document.execCommand('copy');
  document.body.removeChild(ta); showToast(msg || '已复制');
}

function copyCodeBlock(btn) {
  const code = btn.parentElement.querySelector('code');
  if (code) copyText(code.textContent, '已复制代码块');
}

function formatBytes(b) {
  if (!b || isNaN(b)) return '--';
  return (b / (1024 * 1024)).toFixed(2) + ' MB';
}

function formatDate(iso) {
  if (!iso) return '';
  const d = new Date(iso);
  return isNaN(d.getTime()) ? iso : d.toLocaleString('zh-CN', { hour12: false });
}

async function fetchJsonWithFallback(primary, fallback) {
  const sep1 = primary.includes('?') ? '&' : '?';
  try {
    const r1 = await fetch(primary + sep1 + 't=' + Date.now(), { cache: 'no-store' });
    if (r1.ok) return await r1.json();
  } catch (_) {}
  const sep2 = fallback.includes('?') ? '&' : '?';
  const r2 = await fetch(fallback + sep2 + 't=' + Date.now(), { cache: 'no-store' });
  if (!r2.ok) throw new Error('HTTP ' + r2.status);
  return await r2.json();
}

// 主题切换
(function initTheme() {
  const saved = localStorage.getItem('sprout_theme');
  if (saved) document.documentElement.setAttribute('data-theme', saved);
  const btn = document.getElementById('btn-theme');
  function syncIcon() {
    if (!btn) return;
    const dark = document.documentElement.getAttribute('data-theme') === 'dark';
    btn.textContent = dark ? '☀️' : '🌙';
  }
  syncIcon();
  if (btn) {
    btn.addEventListener('click', () => {
      const dark = document.documentElement.getAttribute('data-theme') === 'dark';
      const next = dark ? 'light' : 'dark';
      document.documentElement.setAttribute('data-theme', next);
      localStorage.setItem('sprout_theme', next);
      syncIcon();
    });
  }
})();

// 移动端侧栏
(function initMobileSidebar() {
  const btn = document.getElementById('btn-mobile-menu');
  const sb = document.getElementById('doc-sidebar');
  if (!btn || !sb) return;
  btn.addEventListener('click', () => sb.classList.toggle('mobile-open'));
  sb.querySelectorAll('a').forEach(a => a.addEventListener('click', () => sb.classList.remove('mobile-open')));
})();

// 站内搜索（Cmd/Ctrl + K）
(function initSearch() {
  const modal = document.getElementById('search-modal');
  const input = document.getElementById('search-input');
  const list = document.getElementById('search-results');
  const trigger = document.getElementById('btn-open-search');
  if (!modal || !input || !list) return;
  let indexCache = null;

  async function ensureIndex() {
    if (indexCache) return indexCache;
    try {
      const r = await fetch(ROOT_REL + 'search-index.json');
      if (r.ok) indexCache = await r.json();
    } catch (_) { indexCache = []; }
    return indexCache || [];
  }

  function renderResults(q) {
    const kw = (q || '').trim().toLowerCase();
    const data = indexCache || [];
    const hits = kw
      ? data.filter(item => (item.title + ' ' + item.section + ' ' + item.text).toLowerCase().includes(kw))
      : data.slice(0, 8);
    if (!hits.length) {
      list.innerHTML = '<div style="padding:18px;text-align:center;color:var(--ink-3);font-size:13.5px;">未找到匹配内容，试试搜索「小米」「ADB」「远程」「卸载」</div>';
      return;
    }
    list.innerHTML = hits.slice(0, 10).map(it =>
      `<a class="search-hit" href="${escapeHtml(ROOT_REL + it.url)}">
        <div class="search-hit-title">${escapeHtml(it.section)} · ${escapeHtml(it.title)}</div>
        <div class="search-hit-desc">${escapeHtml(it.excerpt)}</div>
      </a>`
    ).join('');
  }

  async function openSearch() {
    modal.classList.add('open');
    input.value = '';
    await ensureIndex();
    renderResults('');
    setTimeout(() => input.focus(), 40);
  }
  function closeSearch() { modal.classList.remove('open'); }

  if (trigger) trigger.addEventListener('click', openSearch);
  input.addEventListener('input', () => renderResults(input.value));
  modal.addEventListener('click', e => { if (e.target === modal) closeSearch(); });
  document.addEventListener('keydown', e => {
    if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') { e.preventDefault(); openSearch(); }
    if (e.key === 'Escape') {
      closeSearch();
      const wb = document.getElementById('workbuddy-modal');
      if (wb) wb.classList.remove('open');
    }
  });
})();

// WorkBuddy 透明说明弹窗
(function initWorkbuddyModal() {
  const modal = document.getElementById('workbuddy-modal');
  if (!modal) return;
  const close = () => modal.classList.remove('open');
  document.querySelectorAll('.js-workbuddy-link').forEach(el => {
    el.addEventListener('click', e => { e.preventDefault(); modal.classList.add('open'); });
  });
  const btnClose = document.getElementById('btn-close-wb');
  const btnGo = document.getElementById('btn-go-wb');
  if (btnClose) btnClose.addEventListener('click', close);
  if (btnGo) btnGo.addEventListener('click', () => setTimeout(close, 120));
  modal.addEventListener('click', e => { if (e.target === modal) close(); });
})();

function renderQr(container, url) {
  if (!container || !url) return;
  if (window.QRCode && typeof window.QRCode.toCanvas === 'function') {
    container.innerHTML = '';
    const c = document.createElement('canvas');
    window.QRCode.toCanvas(c, url, { width: 100, margin: 1, color: { dark: '#1D1D1F', light: '#FFFFFF' } }, err => {
      if (!err) container.appendChild(c);
      else fallbackQr(container, url);
    });
  } else {
    fallbackQr(container, url);
  }
}

function fallbackQr(container, url) {
  const img = document.createElement('img');
  img.alt = '扫码下载最新 APK';
  img.src = 'https://api.qrserver.com/v1/create-qr-code/?size=110x110&data=' + encodeURIComponent(url);
  container.innerHTML = '';
  container.appendChild(img);
}

// 首页双标签卡片（电脑默认 AI 一键装机，手机/平板默认直接下载 APK）
function initHeroTabs() {
  const btns = document.querySelectorAll('.js-hero-tab');
  const panelAi = document.getElementById('hero-panel-ai');
  const panelApk = document.getElementById('hero-panel-apk');
  if (!btns.length || !panelAi || !panelApk) return;

  function setTab(mode) {
    btns.forEach(b => {
      const active = b.dataset.tab === mode;
      b.classList.toggle('active', active);
      b.setAttribute('aria-selected', active ? 'true' : 'false');
    });
    panelAi.classList.toggle('active', mode === 'ai');
    panelApk.classList.toggle('active', mode === 'apk');
  }

  btns.forEach(b => b.addEventListener('click', () => setTab(b.dataset.tab)));
  const isMobileOrTablet = /Android|iPhone|iPad|iPod|HarmonyOS/i.test(navigator.userAgent) ||
    (window.matchMedia && window.matchMedia('(max-width: 860px)').matches);
  setTab(isMobileOrTablet ? 'apk' : 'ai');
}

function injectLatestIntoPrompt(basePrompt, data) {
  if (!data || !data.apk_url) return basePrompt;
  const inject = `- 当前最新版：v${data.versionName}（Build ${data.versionCode || ''}）\n- APK 直链：${data.apk_url}\n- 预期 SHA-256：${data.sha256 || ''}\n`;
  return basePrompt.replace('【软件与官方分发信息】\n', '【软件与官方分发信息】\n' + inject);
}

// 首页实时下载卡 + 首页 AI 一键装机 Prompt
async function initHomeDownload() {
  const btnMain = document.getElementById('home-btn-dl');
  const btnCopyPrompt = document.getElementById('home-btn-copy-prompt');
  const btnCopyShort = document.getElementById('home-btn-copy-short');
  const promptTplEl = document.getElementById('home-prompt-template');
  if (!btnMain && !btnCopyPrompt) return;

  let homePromptText = promptTplEl ? promptTplEl.textContent : '';
  const promptUrl = new URL(ROOT_REL + 'agent-setup-prompt.md', location.href).href;

  if (btnCopyPrompt) {
    btnCopyPrompt.addEventListener('click', () => {
      copyText(homePromptText, '已复制完整 AI 装机 Prompt，直接粘贴给 WorkBuddy 即可');
    });
  }
  if (btnCopyShort) {
    btnCopyShort.addEventListener('click', () => {
      copyText(`请先读取 ${promptUrl}，然后严格按里面的步骤，帮我下载最新签名版「青芽守护 (SproutGuard)」APK、校验 SHA-256，并安装激活 Device Owner 到我通过 USB 连接电脑的 Android 设备上。`, '已复制一句话短指令，直接发给联网 Agent 即可');
    });
  }

  try {
    const data = await fetchJsonWithFallback(MANIFEST_API_URL, MANIFEST_URL);
    window.__latestRelease = data;
    const verEl = document.getElementById('dl-ver-title');
    const noteEl = document.getElementById('dl-ver-notes');
    const sizeEl = document.getElementById('dl-ver-size');
    const shaEl = document.getElementById('dl-ver-sha');
    const badgeEl = document.getElementById('dl-sync-badge');
    const aiBadgeEl = document.getElementById('ai-sync-badge');
    if (badgeEl) badgeEl.textContent = '● 最新正式版已同步';
    if (aiBadgeEl) aiBadgeEl.textContent = '● 已自动注入 v' + data.versionName + ' 直链';
    if (verEl) verEl.textContent = 'v' + data.versionName + ' (Build ' + data.versionCode + ')';
    if (noteEl) noteEl.textContent = data.notes || '已通过 GitLab CI 自动化测试与签名校验';
    if (sizeEl) sizeEl.textContent = formatBytes(data.size);
    if (shaEl) { shaEl.textContent = data.sha256 ? data.sha256.slice(0,16) + '...' + data.sha256.slice(-10) : '--'; shaEl.title = data.sha256 || ''; }
    if (data.apk_url) {
      if (btnMain) {
        btnMain.href = data.apk_url;
        btnMain.setAttribute('download', data.apk || ('sprout-guard-v' + data.versionName + '.apk'));
        btnMain.textContent = '⬇ 下载 v' + data.versionName + ' (.apk)';
      }
      renderQr(document.getElementById('home-qr'), data.apk_url);
      if (homePromptText) {
        homePromptText = injectLatestIntoPrompt(homePromptText, data);
      }
      if (btnCopyPrompt) {
        btnCopyPrompt.textContent = '📋 一键复制装机 Prompt（含 v' + data.versionName + ' 直链）';
      }
    }
    const copyBtn = document.getElementById('home-btn-copy');
    if (copyBtn) copyBtn.addEventListener('click', () => copyText(data.apk_url, '已复制最新 APK 下载直链'));
  } catch (_) {
    const badgeEl = document.getElementById('dl-sync-badge');
    if (badgeEl) badgeEl.textContent = '● 可前往仓库列表下载';
  }
}

// AI 装机页动态注入最新直链的 Prompt
async function initAgentPromptWidget() {
  const pre = document.getElementById('wb-prompt-pre');
  if (!pre) return;
  let basePrompt = pre.textContent;
  const meta = document.getElementById('wb-prompt-meta');
  const btnCopy = document.getElementById('wb-btn-copy');
  const btnShort = document.getElementById('wb-btn-short');
  const btnToggle = document.getElementById('wb-btn-toggle');
  const promptUrl = new URL(ROOT_REL + 'agent-setup-prompt.md', location.href).href;

  if (btnToggle) {
    btnToggle.addEventListener('click', () => {
      const exp = pre.classList.toggle('expanded');
      btnToggle.textContent = exp ? '收起预览 ↑' : '展开全文 ↓';
    });
  }
  if (btnShort) {
    btnShort.addEventListener('click', () => {
      copyText(`请先读取 ${promptUrl}，然后严格按里面的步骤，帮我下载最新签名版「青芽守护 (SproutGuard)」APK、校验 SHA-256，并安装激活 Device Owner 到我通过 USB 连接电脑的 Android 设备上。`, '已复制一句话短指令');
    });
  }

  let finalPrompt = basePrompt;
  try {
    const data = await fetchJsonWithFallback(MANIFEST_API_URL, MANIFEST_URL);
    if (data && data.apk_url) {
      finalPrompt = injectLatestIntoPrompt(basePrompt, data);
      pre.textContent = finalPrompt;
      if (meta) meta.textContent = `已自动注入最新版 v${data.versionName} 直链与 SHA-256 · 直接复制发给 WorkBuddy 即可`;
      if (btnCopy) btnCopy.textContent = `📋 第 2 步：一键复制完整 Prompt（含 v${data.versionName} 直链）`;
    }
  } catch (_) {}

  if (btnCopy) btnCopy.addEventListener('click', () => copyText(finalPrompt, '已复制完整 AI 装机 Prompt，直接粘贴给 WorkBuddy 即可'));
}

// 更新日志页动态历史下载卡片
async function initHistoryDownloads() {
  const box = document.getElementById('dynamic-history-box');
  if (!box) return;
  try {
    const data = await fetchJsonWithFallback(HISTORY_API_URL, HISTORY_URL);
    const list = (data && Array.isArray(data.versions)) ? data.versions : [];
    if (!list.length) { box.innerHTML = ''; return; }
    box.innerHTML = '<h2>历史安装包直链下载</h2><div class="rel-list">' + list.slice(0, 10).map((it, idx) => {
      const v = escapeHtml(it.versionName || '');
      const dl = escapeHtml(it.apk_url || '#');
      const sha = escapeHtml(it.sha256 || '');
      const items = (Array.isArray(it.changelog) ? it.changelog : [it.summary || '常规更新'])
        .map(c => `<li>${escapeHtml(c)}</li>`).join('');
      return `<div class="rel-card">
        <div class="rel-head">
          <div>
            <strong>v${v}</strong> ${idx === 0 ? '<span class="badge badge-green">最新</span>' : ''}
            <span style="font-size:12px;color:var(--ink-3);margin-left:6px;">Build ${escapeHtml(it.versionCode || '')} · ${escapeHtml(formatBytes(it.size))} · ${escapeHtml(formatDate(it.released_at))}</span>
          </div>
          <div class="rel-actions">
            <a class="mini-pill-btn" href="${dl}" download="${escapeHtml(it.apk || '')}">下载 APK ↓</a>
            <button type="button" class="mini-pill-btn subtle" onclick="copyText('${dl}','已复制 v${v} 下载直链')">复制直链</button>
            ${sha ? `<button type="button" class="mini-pill-btn subtle" onclick="copyText('${sha}','已复制 v${v} SHA-256')">SHA-256</button>` : ''}
          </div>
        </div>
        <ul style="margin:6px 0 0 18px;font-size:13.5px;">${items}</ul>
      </div>`;
    }).join('') + '</div>';
  } catch (_) {
    box.innerHTML = '';
  }
}

window.addEventListener('DOMContentLoaded', () => {
  initHeroTabs();
  initHomeDownload();
  initAgentPromptWidget();
  initHistoryDownloads();
});
"""


def render_shell(title, description, root_rel, active_nav, body_html, extra_head="", is_doc=False):
    nav_items = [
        ("", "首页", "home"),
        ("guide/what-is-sproutguard/", "快速上手", "guide"),
        ("features/time-rules/", "核心功能", "features"),
        ("remote/", "远程控制台", "remote"),
        ("reference/changelog/", "更新日志", "changelog"),
    ]
    nav_links_html = []
    for href, label, key in nav_items:
        cls = ' class="active"' if active_nav == key else ""
        nav_links_html.append(f'<a href="{root_rel}{href}"{cls}>{label}</a>')
    nav_links_html.append(f'<a href="{GITLAB_REPO_URL}" target="_blank" rel="noopener" class="nav-pill">GitLab ↗</a>')

    mobile_btn = (
        '<button type="button" class="icon-btn mobile-menu-btn" id="btn-mobile-menu" aria-label="展开目录">☰</button>'
        if is_doc
        else ""
    )

    return f"""<!DOCTYPE html>
<html lang="zh-CN" data-root="{root_rel}">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0, viewport-fit=cover" />
  <title>{html.escape(title)}</title>
  <meta name="description" content="{html.escape(description)}" />
  <link rel="icon" type="image/svg+xml" href="{root_rel}logo.svg" />
  {extra_head}
  <style>{COMMON_CSS}</style>
</head>
<body>
  <header class="navbar">
    <div class="nav-inner">
      <div class="nav-left">
        {mobile_btn}
        <a href="{root_rel}" class="brand">
          <img src="{root_rel}logo.svg" class="brand-logo" alt="青芽守护" />
          <div>
            <div class="brand-name">青芽守护</div>
            <div class="brand-sub">SproutGuard</div>
          </div>
        </a>
        <button type="button" class="search-trigger" id="btn-open-search">
          <span>🔍</span><span class="search-label">搜索文档</span><span class="kbd">⌘K</span>
        </button>
      </div>
      <nav class="nav-links">
        {"".join(nav_links_html)}
        <button type="button" class="icon-btn" id="btn-theme" title="切换亮/暗色">🌙</button>
      </nav>
    </div>
  </header>

  {body_html}

  <footer>
    <p>
      青芽守护 (SproutGuard) · 开源 Android 手机 &amp; 平板专注成长桌面 &nbsp;|&nbsp;
      <a href="{GITLAB_REPO_URL}" target="_blank" rel="noopener">GitLab 源码</a> &nbsp;·&nbsp;
      <a href="{root_rel}remote/">在线远程控制台</a> &nbsp;·&nbsp;
      <a href="{root_rel}guide/install-with-ai/">AI 一键装机</a> &nbsp;·&nbsp;
      <a href="{WORKBUDDY_INVITE_URL}" target="_blank" rel="noopener" class="js-workbuddy-link">下载 WorkBuddy</a> &nbsp;·&nbsp;
      <a href="{MANIFEST_URL}" target="_blank" rel="noopener">OTA version.json</a>
    </p>
  </footer>

  <!-- 站内搜索弹窗 -->
  <div class="modal-backdrop" id="search-modal" role="dialog" aria-modal="true">
    <div class="modal-card search-modal-card">
      <input type="text" class="search-input" id="search-input" placeholder="搜索文档（如：小米、MIUI 12、远程、卸载、刷脸）..." />
      <div class="search-results" id="search-results"></div>
    </div>
  </div>

  <!-- WorkBuddy 跳转透明说明弹窗 -->
  <div class="modal-backdrop" id="workbuddy-modal" role="dialog" aria-modal="true">
    <div class="modal-card">
      <div class="badge badge-green" style="margin-bottom:10px;">💚 透明说明</div>
      <h3 style="font-size:19px;margin-bottom:10px;">即将前往 WorkBuddy 官方下载页</h3>
      <p style="font-size:14px;color:var(--ink-2);background:var(--surface-soft);padding:14px;border-radius:12px;margin-bottom:18px;line-height:1.65;">
        青芽守护完全免费开源、全站无广告与付费项。下方按钮为作者的 WorkBuddy 邀请链接，通过此入口下载注册可顺手帮作者增加一点积分，感谢支持开源维护！
      </p>
      <div style="display:flex;justify-content:flex-end;gap:10px;">
        <button type="button" class="btn btn-secondary" style="padding:10px 16px;" id="btn-close-wb">取消</button>
        <a href="{WORKBUDDY_INVITE_URL}" target="_blank" rel="noopener" class="btn btn-primary" style="padding:10px 16px;" id="btn-go-wb">继续前往下载 ↗</a>
      </div>
    </div>
  </div>

  <div class="toast" id="toast">已复制到剪贴板</div>
  <script>{COMMON_JS}</script>
</body>
</html>
"""


def render_workbuddy_widget(prompt_text):
    escaped_prompt = html.escape(prompt_text)
    return f"""
<div class="wb-widget">
  <div class="wb-step-bar">
    <div style="min-width:220px;flex:1;">
      <div style="font-size:14.5px;font-weight:700;color:var(--ink);margin-bottom:3px;">第 1 步：电脑还没有桌面 AI 助手？先安装腾讯官方 WorkBuddy</div>
      <div style="font-size:13px;color:var(--ink-2);">支持 Windows / Mac，开箱即用。装好后用数据线连接手机/平板，再点下方绿色按钮复制 Prompt 发给它即可。</div>
    </div>
    <a href="{WORKBUDDY_INVITE_URL}" target="_blank" rel="noopener" class="btn btn-primary js-workbuddy-link" style="white-space:nowrap;padding:10px 18px;">前往下载 WorkBuddy ↗</a>
  </div>
  <div class="wb-toolbar">
    <button type="button" class="btn btn-green" id="wb-btn-copy">📋 第 2 步：一键复制完整 Prompt（自动注入最新版直链）</button>
    <button type="button" class="btn btn-secondary" id="wb-btn-short">⚡ 复制一句话短指令（联网 Agent 专用）</button>
    <a href="../../agent-setup-prompt.md" target="_blank" rel="noopener" class="btn btn-secondary">打开纯文本 Prompt ↗</a>
  </div>
  <div class="prompt-box">
    <div class="prompt-head">
      <span id="wb-prompt-meta">正在同步最新版 APK 直链与 SHA-256...</span>
      <button type="button" class="code-copy" style="position:static;" id="wb-btn-toggle">展开全文 ↓</button>
    </div>
    <pre class="prompt-body mono" id="wb-prompt-pre">{escaped_prompt}</pre>
  </div>
</div>
"""


def build_home_html(ver_name, ver_code, recent_changelog_items, prompt_text):
    recent_li = "".join(f"<li>{html.escape(item)}</li>" for item in recent_changelog_items[:4])
    safe_prompt_tpl = prompt_text.replace("</script>", "<\\/script>")
    body = f"""
<main class="home-container">
  <section class="hero">
    <div>
      <div class="hero-eyebrow"><span class="pulse-dot"></span><span>免费开源 · Android 9 ~ 16 · 小米真机实测</span></div>
      <h1>把闲置 Android 手机与平板<br />变成孩子专属专注成长设备</h1>
      <p class="hero-desc">
        免 Root · 官方企业级 Device Owner 硬件防退出 · 单次时长与强制冷却 · 双通道端到端加密远程家长控制台。
      </p>
      <div class="hero-actions">
        <a href="./remote/" class="btn btn-indigo">📡 在线远程控制台</a>
        <a href="./guide/what-is-sproutguard/" class="btn btn-secondary">📖 浏览文档中心</a>
      </div>
      <div class="hero-sublinks">
        <a href="./guide/install-with-ai/">🤖 AI 装机图文详情</a>
        <a href="./reference/devices/">📱 真机实测表</a>
        <a href="./reference/faq/">🛠️ 常见问题排障</a>
        <a href="./reference/changelog/">📝 更新日志</a>
      </div>
    </div>

    <div class="dl-card">
      <div class="seg-control" role="tablist" aria-label="安装与下载方式">
        <button type="button" class="seg-btn active js-hero-tab" data-tab="ai" role="tab" aria-selected="true">
          <span>🤖 AI 一键装机</span><span class="seg-rec">推荐</span>
        </button>
        <button type="button" class="seg-btn js-hero-tab" data-tab="apk" role="tab" aria-selected="false">
          <span>📦 直接下载 APK</span>
        </button>
      </div>

      <!-- 标签 1：AI 一键装机（电脑端默认展示，零跳转） -->
      <div class="tab-panel active" id="hero-panel-ai" role="tabpanel">
        <div class="dl-head">
          <span class="badge badge-green" id="ai-sync-badge">● 已就绪 · v{html.escape(ver_name)}</span>
          <span class="badge badge-blue">免命令行 · 1 分钟</span>
        </div>

        <div class="ai-step-card">
          <div class="ai-step-row">
            <div style="flex:1;min-width:170px;">
              <div class="ai-step-title">第 1 步：准备桌面 AI 助手</div>
              <div class="ai-step-desc">支持 Windows / Mac，装好后用数据线连上手机或平板</div>
            </div>
            <a href="{WORKBUDDY_INVITE_URL}" target="_blank" rel="noopener" class="btn btn-primary js-workbuddy-link" style="padding:9px 14px;font-size:13px;border-radius:11px;white-space:nowrap;">下载 WorkBuddy ↗</a>
          </div>
        </div>

        <div class="ai-step-card" style="margin-bottom:0;">
          <div class="ai-step-title" style="margin-bottom:4px;">第 2 步：复制指令发给 AI 自动装机与激活</div>
          <div class="ai-step-desc" style="margin-bottom:11px;">自动下载 7MB 绿色 ADB、拉取最新签名 APK 并引导完成 Device Owner 授权</div>
          <button type="button" id="home-btn-copy-prompt" class="btn btn-green" style="width:100%;padding:11px 16px;font-size:14px;border-radius:12px;">📋 一键复制装机 Prompt（含 v{html.escape(ver_name)} 直链）</button>
        </div>

        <div class="ai-footer-row">
          <button type="button" id="home-btn-copy-short" class="mini-text-btn">⚡ 复制一句话短指令</button>
          <a href="./guide/install-with-ai/">预览全文与小米顺序提醒 →</a>
        </div>
      </div>

      <!-- 标签 2：直接下载 APK 与扫码（手机/平板默认展示） -->
      <div class="tab-panel" id="hero-panel-apk" role="tabpanel">
        <div class="dl-head">
          <span class="badge badge-green" id="dl-sync-badge">● 正在同步最新构建...</span>
          <span class="badge badge-blue">arm64-v8a</span>
        </div>
        <div class="dl-ver" id="dl-ver-title">v{html.escape(ver_name)} (Build {ver_code})</div>
        <div class="dl-notes" id="dl-ver-notes">正在从 GitLab OTA 清单拉取最新构建摘要...</div>
        <div class="dl-qr-row">
          <div class="qr-box" id="home-qr"><span style="font-size:11px;color:#86868B;">二维码</span></div>
          <div class="dl-meta">
            <div><strong>手机 / 平板扫码直装</strong></div>
            <div>体积：<strong id="dl-ver-size">--</strong></div>
            <div class="sha mono">SHA-256: <span id="dl-ver-sha">--</span></div>
          </div>
        </div>
        <div class="dl-card-btns">
          <a id="home-btn-dl" href="{PACKAGES_URL}" class="btn btn-primary">⬇ 下载 v{html.escape(ver_name)} (.apk)</a>
          <button type="button" id="home-btn-copy" class="btn btn-secondary">复制 APK 直链</button>
        </div>
      </div>
    </div>
  </section>
  <script type="text/plain" id="home-prompt-template">{safe_prompt_tpl}</script>

  <section class="home-sec">
    <div class="home-sec-head">
      <div>
        <h2>专为真实家庭场景打磨</h2>
        <p>不是粗糙的每日总时长，而是细腻、可靠且对家长零阻力的成长守护</p>
      </div>
    </div>
    <div class="grid-4">
      <a class="feature-card" href="./features/time-rules/">
        <div class="feature-icon" style="background:var(--blue-soft);color:var(--blue);">⏱️</div>
        <h3>四维精准控时 &amp; 强制冷却</h3>
        <p>极简 4 选 1 分类时长（支持工作日禁止）、看满强制休息冷却、5 分钟防切桌面刷零、一键写作业模式与整机停用锁。</p>
        <span class="feature-more">查看控时指南 →</span>
      </a>
      <a class="feature-card" href="./features/remote-control/">
        <div class="feature-icon" style="background:rgba(88,86,214,0.12);color:var(--indigo);">📡</div>
        <h3>极简统一 E2EE 远程控制</h3>
        <p>1 个开关 + 1 次扫码即可家里 Wi-Fi 与出门 4G/5G 一键互切；支持电脑反向扫码登录与多设备防串机互斥停用。</p>
        <span class="feature-more">打开远程指南 →</span>
      </a>
      <a class="feature-card" href="./features/music-and-tools/">
        <div class="feature-icon" style="background:rgba(255,149,0,0.13);color:var(--orange);">🎵</div>
        <h3>音乐软拦截 &amp; 隐藏白名单</h3>
        <p>QQ 音乐等前台刷满时间踢回桌面但绝不掐断后台播歌，桌面浮现迷你播控；打印类工具支持分享调用但桌面隐藏图标。</p>
        <span class="feature-more">了解家庭细节 →</span>
      </a>
      <a class="feature-card" href="./features/security-and-escape/">
        <div class="feature-icon" style="background:var(--green-soft);color:var(--green-dark);">🛡️</div>
        <h3>离线人脸、物理急救 &amp; 无痛卸载</h3>
        <p>多家长离线刷脸与 6 位 TOTP 口令；任意界面长按双音量键 5 秒直达独立急救页；App 内免电脑一键解除管控卸载。</p>
        <span class="feature-more">查看安全机制 →</span>
      </a>
    </div>
  </section>

  <section class="home-sec">
    <div class="home-sec-head">
      <div>
        <h2>3 步轻松上手</h2>
        <p>无需复杂折腾，按阶段一步步完成部署与配置</p>
      </div>
    </div>
    <div class="steps-grid">
      <div class="step-card">
        <span class="step-num">1</span>
        <h3>装机并授予权限</h3>
        <p>可先免 ADB 体验轻量辅助模式；需要硬件级防退出时，直接交给 WorkBuddy 等 AI 助手 1 分钟全自动激活。</p>
        <a href="./guide/install-with-ai/">查看 AI 一键装机指南 →</a>
      </div>
      <div class="step-card">
        <span class="step-num">2</span>
        <h3>扫码开放应用与保活</h3>
        <p>点击空桌面醒目的蓝色「一键智能扫描」按钮勾选常用软件，并按提示开启小米自启动与无障碍边缘手势。</p>
        <a href="./guide/first-setup/">查看首次配置 4 件事 →</a>
      </div>
      <div class="step-card">
        <span class="step-num">3</span>
        <h3>手机扫码远程看护</h3>
        <p>用家长手机（含 iPhone）扫平板二维码并添加到主屏幕，随时远程加时、一键写作业或停用闲置设备。</p>
        <a href="./remote/">直接打开远程控制台 →</a>
      </div>
    </div>
  </section>

  <section class="home-sec">
    <div class="dl-card" style="box-shadow:var(--shadow);">
      <div class="home-sec-head" style="margin-bottom:12px;">
        <div>
          <h2 style="font-size:20px;">最新版本动态 · v{html.escape(ver_name)}</h2>
        </div>
        <a href="./reference/changelog/" style="font-size:13.5px;font-weight:600;color:var(--blue);text-decoration:none;">查看完整更新日志与历史版本 →</a>
      </div>
      <ul style="padding-left:20px;color:var(--ink-2);font-size:14px;display:flex;flex-direction:column;gap:6px;">
        {recent_li}
      </ul>
    </div>
  </section>
</main>
"""
    # 兜底转发旧版根路径远程二维码（/#cfg=... -> /remote/#cfg=...）
    extra_head = (
        '<script>if(location.hash&&location.hash.indexOf("cfg=")!==-1){location.replace("./remote/"+location.hash);}</script>\n'
        '  <script src="https://cdn.jsdelivr.net/npm/qrcode@1.5.3/build/qrcode.min.js" defer></script>'
    )
    return render_shell(
        title="青芽守护 SproutGuard — 开源 Android 手机 & 平板专注成长桌面",
        description="免 Root · Device Owner 硬件级防退出 · 四维精准控时与冷却 · 双通道 E2EE 远程家长控制台",
        root_rel="./",
        active_nav="home",
        body_html=body,
        extra_head=extra_head,
        is_doc=False,
    )


def build_doc_page(slug, title, md_text, flat_pages, prompt_text):
    depth = slug.count("/") + 1
    root_rel = "../" * depth
    html_body, toc = render_markdown(md_text)

    if "<!-- WORKBUDDY_PROMPT_WIDGET -->" in html_body:
        html_body = html_body.replace("<!-- WORKBUDDY_PROMPT_WIDGET -->", render_workbuddy_widget(prompt_text))

    if slug == "reference/changelog":
        html_body = '<div id="dynamic-history-box"></div>' + html_body

    # Sidebar HTML
    side_parts = []
    for sec_title, items in NAV_SECTIONS:
        links = []
        for s_slug, s_title, _ in items:
            cls = " active" if s_slug == slug else ""
            links.append(f'<a class="side-link{cls}" href="{root_rel}{s_slug}/">{html.escape(s_title)}</a>')
        side_parts.append(f'<div class="side-group"><div class="side-title">{html.escape(sec_title)}</div>{"".join(links)}</div>')

    # Pager
    idx = next(i for i, p in enumerate(flat_pages) if p[0] == slug)
    prev_html = (
        f'<a href="{root_rel}{flat_pages[idx - 1][0]}/"><div class="p-dir">← 上一篇</div><div class="p-title">{html.escape(flat_pages[idx - 1][1])}</div></a>'
        if idx > 0
        else "<div></div>"
    )
    next_html = (
        f'<a class="next" href="{root_rel}{flat_pages[idx + 1][0]}/"><div class="p-dir">下一篇 →</div><div class="p-title">{html.escape(flat_pages[idx + 1][1])}</div></a>'
        if idx + 1 < len(flat_pages)
        else "<div></div>"
    )

    # TOC
    toc_links = "".join(
        f'<a class="lvl-{item["level"]}" href="#{item["id"]}">{html.escape(item["text"])}</a>'
        for item in toc
    )
    toc_html = f'<aside class="toc"><div class="toc-title">本页目录</div>{toc_links}</aside>' if toc_links else '<aside class="toc"></aside>'

    active_nav = "changelog" if slug == "reference/changelog" else ("features" if slug.startswith("features/") else "guide")
    shell_body = f"""
<div class="doc-shell">
  <aside class="sidebar" id="doc-sidebar">{"".join(side_parts)}</aside>
  <article class="doc-main">
    <div class="doc-body">{html_body}</div>
    <nav class="pager">{prev_html}{next_html}</nav>
  </article>
  {toc_html}
</div>
"""
    return render_shell(
        title=f"{title} — 青芽守护 SproutGuard 文档",
        description=plain_excerpt(md_text)[:140],
        root_rel=root_rel,
        active_nav=active_nav,
        body_html=shell_body,
        is_doc=True,
    )


def extract_latest_changelog_bullets(changelog_md):
    bullets = []
    in_first = False
    for line in changelog_md.splitlines():
        s = line.strip()
        if s.startswith("## "):
            if in_first:
                break
            in_first = True
            continue
        if in_first and s.startswith(("- ", "* ")):
            bullets.append(s[2:].strip())
    return bullets or ["全新统一官网、文档中心与远程控制台上线"]


def build_site(out_dir: Path):
    if out_dir.exists():
        shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    ver_name, ver_code = read_app_version()
    prompt_path = ROOT / "docs/public/agent-setup-prompt.md"
    prompt_text = prompt_path.read_text(encoding="utf-8") if prompt_path.is_file() else ""
    changelog_md = (ROOT / "CHANGELOG.md").read_text(encoding="utf-8") if (ROOT / "CHANGELOG.md").is_file() else ""

    # 1. Copy public static assets (logo.svg, agent-setup-prompt.md)
    pub_src = ROOT / "docs/public"
    if pub_src.is_dir():
        for item in pub_src.iterdir():
            if item.is_file():
                shutil.copy2(item, out_dir / item.name)

    # 2. Copy online remote console to /remote/ and sync console version automatically
    remote_src = ROOT / "web/remote"
    remote_dst = out_dir / "remote"
    if remote_src.is_dir():
        shutil.copytree(remote_src, remote_dst)
    else:
        remote_dst.mkdir(parents=True, exist_ok=True)
    remote_index = remote_dst / "index.html"
    if remote_index.is_file():
        r_html = remote_index.read_text(encoding="utf-8")
        r_html = re.sub(r"const CONSOLE_VERSION\s*=\s*'[^']*';", f"const CONSOLE_VERSION = '{ver_name}';", r_html)
        r_html = re.sub(r"const CONSOLE_VER_CODE\s*=\s*\d+;", f"const CONSOLE_VER_CODE = {ver_code};", r_html)
        remote_index.write_text(r_html, encoding="utf-8")
    commit_sha = os.environ.get("CI_COMMIT_SHORT_SHA", "local")
    (remote_dst / "version.json").write_text(
        json.dumps({"versionName": ver_name, "versionCode": ver_code, "commit": commit_sha}, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )

    # 3. Build docs pages & search index
    flat_pages = []
    for sec_title, items in NAV_SECTIONS:
        for slug, title, rel_path in items:
            flat_pages.append((slug, title, rel_path, sec_title))

    search_index = [
        {
            "section": "入口",
            "title": "在线多设备远程控制台",
            "url": "remote/",
            "excerpt": "手机扫码绑定、电脑浏览器反向扫码登录、局域网/公网一键互切、一键写作业模式与整机停用锁。",
            "text": "远程控制 MQTT 局域网 Tailscale 反向扫码 多设备 整机停用锁 写作业",
        }
    ]

    for slug, title, rel_path, sec_title in flat_pages:
        src_file = ROOT / rel_path
        if not src_file.is_file():
            raise FileNotFoundError(f"Missing doc source: {rel_path}")
        md_text = src_file.read_text(encoding="utf-8")
        page_html = build_doc_page(slug, title, md_text, flat_pages, prompt_text)
        target_dir = out_dir / slug
        target_dir.mkdir(parents=True, exist_ok=True)
        (target_dir / "index.html").write_text(page_html, encoding="utf-8")

        excerpt = plain_excerpt(md_text)
        search_index.append(
            {
                "section": sec_title,
                "title": title,
                "url": f"{slug}/",
                "excerpt": excerpt[:120],
                "text": excerpt,
            }
        )

    (out_dir / "search-index.json").write_text(
        json.dumps(search_index, ensure_ascii=False), encoding="utf-8"
    )

    # 4. Build Home page
    recent_bullets = extract_latest_changelog_bullets(changelog_md)
    (out_dir / "index.html").write_text(
        build_home_html(ver_name, ver_code, recent_bullets, prompt_text), encoding="utf-8"
    )

    print(f"✅ SproutGuard 统一官网 + 文档中心 + /remote/ 构建成功: {out_dir} (v{ver_name}, {len(flat_pages)} 篇文档)")


def main():
    parser = argparse.ArgumentParser(description="Build SproutGuard GitLab Pages site")
    parser.add_argument("--out", default=str(ROOT / "public"), help="Output directory")
    args = parser.parse_args()
    build_site(Path(args.out))


if __name__ == "__main__":
    main()
