#!/usr/bin/env python3
"""MDT DO / MDC DO cross-platform read-only branch diff classifier and doc-path linter.

Classifies differences between main and subserver commits into:
  - mainOnly   (主服独有：QQ 邮箱验证与发信服务等按清单排除项)
  - dualCustom (两服定制：必须逐处合并，禁止整文件覆盖或整文件跳过)
  - pendingSync(待同步：仅主服侧相对 merge-base 新增/修改的通用功能与修复)
  - unknown    (无法判断：分服侧独自改动、历史分叉无共同祖先或未纳入规则的差异)

Never classifies by raw commit-ahead count or file count since merge-base alone.
"""

from __future__ import annotations

import argparse
import json
import pathlib
import posixpath
import re
import subprocess
import sys
from typing import Callable, Dict, List, Optional, Set, Tuple

MAIN_ONLY_PREFIXES = (
    "email-service/",
)

MAIN_ONLY_EXACT = {
    "docs/account-email-binding.md",
    "docs/email-service.md",
    "scripts/wayzer/user/accountMigrate.kts",
    "scripts/wayzer/user/emailBind.kts",
    "scripts/wayzer/user/emailOnboarding.kts",
    "updater/update-email-service.bat",
    "updater/update-email-service.ps1",
    "updater/update-mainserver-scripts.bat",
}

DUAL_CUSTOM_EXACT = {
    "scripts/coreMindustry/menu.kts",
    "scripts/wayzer/user/accountAuth.kts",
}

HISTORICAL_SAMPLES = [
    {
        "name": "sample-1-db-pending",
        "main": "2aa2414",
        "sub": "e81a627",
        "expect_main_only": 19,
        "expect_dual_custom": 2,
        "expect_pending": ["scripts/coreLibrary/db/lib/DBApi.kt"],
        "expect_unknown": 0,
    },
    {
        "name": "sample-2-db-synced",
        "main": "2aa2414",
        "sub": "72987ad",
        "expect_main_only": 19,
        "expect_dual_custom": 2,
        "expect_pending": [],
        "expect_unknown": 0,
    },
    {
        "name": "sample-3-mail-signin-synced",
        "main": "07f0604",
        "sub": "5d6ec78",
        "expect_main_only": 19,
        "expect_dual_custom": 2,
        "expect_pending": [],
        "expect_unknown": 0,
    },
]

# Gitignored / local-only / template / deleted-note paths explicitly allowed in docs without file existence.
DOC_PATH_ALLOWLIST = {
    "email-service/config.json",
    "stats-web/web-config.json",
    "mdtserver/server.properties",
    "tools/dev-local.json",
    "tools/sync-repo.ps1",
}


def run_git(repo: pathlib.Path, args: List[str], check: bool = True) -> Tuple[int, str, str]:
    proc = subprocess.run(
        ["git", "-c", "core.quotepath=false", "-C", str(repo)] + args,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if check and proc.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)} failed: {proc.stderr.strip()}")
    return proc.returncode, proc.stdout, proc.stderr


def is_main_only_path(rel_path: str) -> bool:
    if rel_path in MAIN_ONLY_EXACT:
        return True
    return any(rel_path.startswith(p) for p in MAIN_ONLY_PREFIXES)


def parse_name_status(raw: str) -> Dict[str, str]:
    result: Dict[str, str] = {}
    for line in raw.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t", 1)
        if len(parts) != 2:
            continue
        status, path = parts[0].strip(), parts[1].strip().strip('"')
        result[path] = status
    return result


def resolve_commit(repo: pathlib.Path, ref: str) -> str:
    _, out, _ = run_git(repo, ["rev-parse", "--verify", f"{ref}^{{commit}}"])
    return out.strip()


def merge_base(repo: pathlib.Path, ref_a: str, ref_b: str) -> Optional[str]:
    rc, out, _ = run_git(repo, ["merge-base", ref_a, ref_b], check=False)
    return out.strip() if rc == 0 and out.strip() else None


def file_blob_at(repo: pathlib.Path, ref: str, rel_path: str) -> Optional[str]:
    rc, out, _ = run_git(repo, ["rev-parse", "--verify", f"{ref}:{rel_path}"], check=False)
    return out.strip() if rc == 0 and out.strip() else None


def file_blob_history(repo: pathlib.Path, ref: str, rel_path: str) -> List[str]:
    """Return ordered list of blob SHAs (newest first) for rel_path reachable from ref."""
    rc, out, _ = run_git(
        repo,
        ["log", "--follow", "--no-renames", "--raw", "--no-abbrev", "--format=", ref, "--", rel_path],
        check=False,
    )
    if rc != 0:
        return []
    blobs: List[str] = []
    # --raw lines look like: :100644 100644 <old_sha> <new_sha> M\t<path>
    for line in out.splitlines():
        line = line.strip()
        if not line.startswith(":"):
            continue
        meta = line.split("\t", 1)[0].split()
        if len(meta) >= 4:
            old_sha, new_sha = meta[2], meta[3]
            if new_sha != "0" * 40 and new_sha not in blobs:
                blobs.append(new_sha)
            if old_sha != "0" * 40 and old_sha not in blobs:
                blobs.append(old_sha)
    return blobs


def classify_diff(repo: pathlib.Path, main_ref: str, sub_ref: str) -> Dict[str, object]:
    main_sha = resolve_commit(repo, main_ref)
    sub_sha = resolve_commit(repo, sub_ref)
    mb_sha = merge_base(repo, main_sha, sub_sha)

    _, diff_raw, _ = run_git(repo, ["diff", "--name-status", "--no-renames", main_sha, sub_sha])
    direct_diff = parse_name_status(diff_raw)

    main_since_mb: Dict[str, str] = {}
    sub_since_mb: Dict[str, str] = {}
    if mb_sha:
        _, m_raw, _ = run_git(repo, ["diff", "--name-status", "--no-renames", mb_sha, main_sha])
        _, s_raw, _ = run_git(repo, ["diff", "--name-status", "--no-renames", mb_sha, sub_sha])
        main_since_mb = parse_name_status(m_raw)
        sub_since_mb = parse_name_status(s_raw)

    main_only: List[Dict[str, object]] = []
    dual_custom: List[Dict[str, object]] = []
    pending_sync: List[Dict[str, object]] = []
    unknown: List[Dict[str, object]] = []

    for path in sorted(direct_diff):
        st = direct_diff[path]
        in_main_mb = path in main_since_mb
        in_sub_mb = path in sub_since_mb

        if is_main_only_path(path):
            if st == "D":
                main_only.append({"path": path, "diffStatus": st, "reason": "main-only-excluded"})
            else:
                unknown.append({
                    "path": path,
                    "diffStatus": st,
                    "reason": "excluded-path-present-or-modified-on-subserver",
                })
            continue

        if path in DUAL_CUSTOM_EXACT:
            dual_custom.append({
                "path": path,
                "diffStatus": st,
                "mainChangedSinceMergeBase": in_main_mb,
                "subChangedSinceMergeBase": in_sub_mb,
                "mergeAction": "hunk-by-hunk-required",
            })
            continue

        main_blob = file_blob_at(repo, main_sha, path)
        sub_blob = file_blob_at(repo, sub_sha, path)
        main_blobs = file_blob_history(repo, main_sha, path)
        sub_blobs = file_blob_history(repo, sub_sha, path)

        if main_blob is not None and sub_blob is None:
            # Exists on main, absent on sub.
            if not sub_blobs:
                pending_sync.append({
                    "path": path,
                    "diffStatus": st,
                    "reason": "added-on-main-never-on-sub",
                })
            else:
                unknown.append({
                    "path": path,
                    "diffStatus": st,
                    "reason": "deleted-on-sub-after-prior-history",
                })
        elif main_blob is None and sub_blob is not None:
            # Absent on main, exists on sub.
            if main_blobs and sub_blob in main_blobs:
                pending_sync.append({
                    "path": path,
                    "diffStatus": st,
                    "reason": "removed-on-main-after-shared-version",
                })
            else:
                unknown.append({
                    "path": path,
                    "diffStatus": st,
                    "reason": "subserver-only-or-divergent-file",
                })
        elif main_blob is not None and sub_blob is not None:
            sub_in_main_hist = sub_blob in main_blobs
            main_in_sub_hist = main_blob in sub_blobs
            if sub_in_main_hist and not main_in_sub_hist:
                pending_sync.append({
                    "path": path,
                    "diffStatus": st,
                    "reason": "main-evolved-from-sub-blob",
                })
            elif main_in_sub_hist and not sub_in_main_hist:
                unknown.append({
                    "path": path,
                    "diffStatus": st,
                    "reason": "subserver-ahead-of-main-blob",
                })
            else:
                unknown.append({
                    "path": path,
                    "diffStatus": st,
                    "reason": "diverged-branches-need-manual-review",
                })
        else:
            unknown.append({"path": path, "diffStatus": st, "reason": "unclassified"})

    return {
        "repo": str(repo),
        "mainRef": main_ref,
        "mainCommit": main_sha[:7],
        "subRef": sub_ref,
        "subCommit": sub_sha[:7],
        "mergeBase": mb_sha[:7] if mb_sha else None,
        "counts": {
            "totalDiffFiles": len(direct_diff),
            "mainOnly": len(main_only),
            "dualCustom": len(dual_custom),
            "pendingSync": len(pending_sync),
            "unknown": len(unknown),
        },
        "mainOnly": main_only,
        "dualCustom": dual_custom,
        "pendingSync": pending_sync,
        "unknown": unknown,
    }


def verify_historical_samples(repo: pathlib.Path) -> int:
    all_ok = True
    for s in HISTORICAL_SAMPLES:
        res = classify_diff(repo, s["main"], s["sub"])
        pending_paths = [x["path"] for x in res["pendingSync"]]
        ok = (
            res["counts"]["mainOnly"] == s["expect_main_only"]
            and res["counts"]["dualCustom"] == s["expect_dual_custom"]
            and pending_paths == s["expect_pending"]
            and res["counts"]["unknown"] == s["expect_unknown"]
        )
        tag = "PASS" if ok else "FAIL"
        print(f"[{tag}] {s['name']} ({s['main']} vs {s['sub']}): counts={res['counts']} pending={pending_paths}")
        if not ok:
            all_ok = False
    return 0 if all_ok else 1


def _github_heading_slug(heading: str) -> str:
    s = heading.strip()
    s = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", s)
    s = s.replace("`", "").lower()
    kept = [ch for ch in s if ch.isalnum() or ch in (" ", "-", "_")]
    return "".join(kept).replace(" ", "-")


def _extract_md_anchors(text: str) -> Set[str]:
    anchors: Set[str] = set()
    counts: Dict[str, int] = {}
    in_fence = False
    for line in text.splitlines():
        if line.strip().startswith("```"):
            in_fence = not in_fence
            continue
        if in_fence:
            continue
        m = re.match(r"^#{1,6}\s+(.+?)\s*#*\s*$", line)
        if not m:
            continue
        base = _github_heading_slug(m.group(1))
        if not base:
            continue
        n = counts.get(base, 0)
        counts[base] = n + 1
        anchors.add(base if n == 0 else f"{base}-{n}")
    return anchors


def _is_main_only_citation_exempt(is_subserver: bool, rel_mf: str, line: str, target_path: str) -> bool:
    """In subserver trees, allow backticked main-only path citations only in mdc-do-sync.md
    or on lines explicitly marked as main-server-only. Never exempts broken Markdown links."""
    if not is_subserver or not is_main_only_path(target_path):
        return False
    return rel_mf == "docs/mdc-do-sync.md" or ("主服" in line)


def check_doc_paths(repo: pathlib.Path, ref: Optional[str] = None) -> int:
    """Mirror of tools/mdt-dev.ps1 5f doc-path & broken-link verification.

    Supports both working-tree layouts (outer server/mdtdo workspace and standalone plugin repo)
    as well as read-only inspection of any Git commit/branch via --ref (e.g. --ref origin/mdc-do).
    """
    top_docs = ("README.md", "AGENTS.md", "CONTRIBUTING.md", "CHANGELOG.md")
    sub_docs = ("stats-web/README.md", "updater/README.md", "email-service/README.md", "tools/menu-preview/README.md")

    if ref is not None:
        commit_sha = resolve_commit(repo, ref)
        _, ls_out, _ = run_git(repo, ["ls-tree", "-r", "--name-only", commit_sha])
        tree_files: Set[str] = {line.strip() for line in ls_out.splitlines() if line.strip()}
        tree_dirs: Set[str] = set()
        for f in tree_files:
            parent = posixpath.dirname(f)
            while parent:
                tree_dirs.add(parent)
                parent = posixpath.dirname(parent)

        def exists_rel(rel_p: str) -> bool:
            norm = rel_p.strip("/")
            return norm in tree_files or norm in tree_dirs

        def read_rel(rel_p: str) -> Optional[str]:
            norm = rel_p.strip("/")
            if norm not in tree_files:
                return None
            rc, out, _ = run_git(repo, ["show", f"{commit_sha}:{norm}"], check=False)
            return out if rc == 0 else None

        md_rel_paths: List[str] = []
        for p in top_docs + sub_docs:
            if p in tree_files:
                md_rel_paths.append(p)
        md_rel_paths.extend(sorted(f for f in tree_files if f.startswith("docs/") and f.endswith(".md") and f.count("/") == 1))
        scope_label = f"{ref}@{commit_sha[:7]}"
    else:
        outer_scripts = repo / "mdtserver" / "config" / "scripts"
        outer_assets = repo / "mdtserver" / "config" / "assets"
        is_outer_workspace = outer_scripts.is_dir() and not (repo / "scripts").is_dir()
        scripts_dir = outer_scripts if is_outer_workspace else (repo / "scripts")
        assets_dir = outer_assets if (is_outer_workspace and outer_assets.is_dir()) else (repo / "assets")

        def resolve_fs_path(rel_p: str) -> pathlib.Path:
            norm = rel_p.strip("/")
            if norm == "scripts":
                return scripts_dir
            if norm.startswith("scripts/"):
                return scripts_dir / norm[len("scripts/"):]
            if norm == "assets":
                return assets_dir
            if norm.startswith("assets/"):
                return assets_dir / norm[len("assets/"):]
            direct = repo / norm
            if is_outer_workspace and norm == "LICENSE.md" and not direct.exists():
                nested_lic = repo / "ScriptAgent4MindustryExt-mdtdo" / "LICENSE.md"
                if nested_lic.exists():
                    return nested_lic
            return direct

        def exists_rel(rel_p: str) -> bool:
            return resolve_fs_path(rel_p).exists()

        def read_rel(rel_p: str) -> Optional[str]:
            p = resolve_fs_path(rel_p)
            if not p.is_file():
                return None
            return p.read_text(encoding="utf-8", errors="replace")

        md_rel_paths = []
        for p in top_docs + sub_docs:
            if (repo / p).is_file():
                md_rel_paths.append(p)
        docs_dir = repo / "docs"
        if docs_dir.is_dir():
            md_rel_paths.extend(sorted(f"docs/{p.name}" for p in docs_dir.glob("*.md") if p.is_file()))
        scope_label = "mdtdo-workspace" if is_outer_workspace else "plugin-repo"

    is_subserver = (
        not exists_rel("email-service")
        and not exists_rel("docs/account-email-binding.md")
        and (exists_rel("docs/architecture.md") or exists_rel("docs/mdc-do-sync.md"))
    )

    anchor_cache: Dict[str, Set[str]] = {}

    def get_anchors(rel_doc: str) -> Set[str]:
        if rel_doc not in anchor_cache:
            txt = read_rel(rel_doc)
            anchor_cache[rel_doc] = _extract_md_anchors(txt) if txt is not None else set()
        return anchor_cache[rel_doc]

    link_re = re.compile(r"\[[^\]]+\]\(([^)]+)\)")
    script_re = re.compile(r"(?:mdtserver/config/)?(scripts/[a-zA-Z0-9_./-]+\.(?:kts|kt))")
    short_re = re.compile(
        r"(?<![a-zA-Z0-9_./-])((?:coreMindustry|coreLibrary|wayzer|mapScript|lemon|bootStrap|ext|user|cmds|map|reGrief|security)/[a-zA-Z0-9_./-]+\.(?:kts|kt))\b"
    )
    repo_re = re.compile(r"`((?:docs|tools|updater|stats-web|email-service)/[a-zA-Z0-9_./-]+)`")

    errors: List[str] = []
    for rel_mf in md_rel_paths:
        content = read_rel(rel_mf)
        if content is None:
            continue
        lines = content.splitlines()
        mf_dir = posixpath.dirname(rel_mf)
        disabled = False
        in_fence = False
        is_changelog = (rel_mf == "CHANGELOG.md")
        for idx, line in enumerate(lines, 1):
            stripped = line.strip()
            if stripped.startswith("```"):
                in_fence = not in_fence
                continue
            if re.search(r"<!--\s*doc-lint-disable\s*-->", line):
                disabled = True
                continue
            if re.search(r"<!--\s*doc-lint-enable\s*-->", line):
                disabled = False
                continue
            if disabled or re.search(r"<!--\s*doc-lint-ignore\s*-->", line):
                continue
            if in_fence:
                continue

            line_no_code = re.sub(r"``.*?``|`[^`]+`", "", line)
            for m in link_re.finditer(line_no_code):
                raw_target = m.group(1).strip()
                if not raw_target or raw_target.startswith(("http://", "https://", "mailto:")):
                    continue
                if "#" in raw_target:
                    path_part, frag = raw_target.split("#", 1)
                else:
                    path_part, frag = raw_target, None

                if path_part:
                    joined = posixpath.join(mf_dir, path_part.rstrip("/")) if mf_dir else path_part.rstrip("/")
                    resolved = posixpath.normpath(joined)
                    if resolved == ".." or resolved.startswith("../") or not exists_rel(resolved):
                        errors.append(f"{rel_mf}:{idx} broken link -> {path_part}")
                        continue
                    anchor_doc = resolved
                else:
                    anchor_doc = rel_mf

                if frag and anchor_doc.endswith(".md"):
                    if frag.lower() not in get_anchors(anchor_doc):
                        errors.append(f"{rel_mf}:{idx} broken anchor -> {raw_target}")

            if is_changelog:
                continue

            for m in script_re.finditer(line):
                sp = m.group(1)
                if "*" in sp or "xxx" in sp or "<" in sp:
                    continue
                if not exists_rel(sp) and not _is_main_only_citation_exempt(is_subserver, rel_mf, line, sp):
                    errors.append(f"{rel_mf}:{idx} missing script path -> {sp}")

            for m in short_re.finditer(line):
                sp = m.group(1)
                if "*" in sp or "xxx" in sp or "<" in sp:
                    continue
                if sp.startswith(("ext/", "user/", "cmds/", "map/", "reGrief/", "security/")):
                    cands = [f"scripts/wayzer/{sp}", f"scripts/wayzer/user/{sp}"]
                else:
                    cands = [f"scripts/{sp}"]
                if not any(exists_rel(c) for c in cands) and not any(
                    _is_main_only_citation_exempt(is_subserver, rel_mf, line, c) for c in cands
                ):
                    errors.append(f"{rel_mf}:{idx} missing script shorthand -> {sp}")

            for m in repo_re.finditer(line):
                rp = m.group(1)
                if rp in DOC_PATH_ALLOWLIST or "*" in rp or "<" in rp or "xxx" in rp:
                    continue
                if rp.startswith(("scripts/data/", "scripts/cache/", "scripts/external-cp/", "stats-web/web-data/")):
                    continue
                if not exists_rel(rp) and not _is_main_only_citation_exempt(is_subserver, rel_mf, line, rp):
                    errors.append(f"{rel_mf}:{idx} missing repo path -> {rp}")

    if errors:
        print(f"DOC_PATH_CHECK FAIL [{scope_label}] ({len(errors)} errors):")
        for e in errors:
            print("  -", e)
        return 1
    print(f"DOC_PATH_CHECK PASS [{scope_label}] ({len(md_rel_paths)} markdown files, 0 broken paths/links)")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="MDT DO / MDC DO subserver diff & path verifier")
    parser.add_argument("--repo", default=".", help="Path to git repository root")
    parser.add_argument("--main", default="main", help="Main branch/commit ref")
    parser.add_argument("--sub", default="mdc-do", help="Subserver branch/commit ref")
    parser.add_argument("--ref", default=None, help="Git ref/commit for --check-paths (e.g. origin/mdc-do)")
    parser.add_argument("--json", action="store_true", help="Print JSON output")
    parser.add_argument("--verify-samples", action="store_true", help="Verify Issue #49 Section 5 fixed samples")
    parser.add_argument("--check-paths", action="store_true", help="Check broken markdown links and explicit repo paths")
    args = parser.parse_args()

    repo = pathlib.Path(args.repo).resolve()

    if args.verify_samples:
        return verify_historical_samples(repo)
    if args.check_paths:
        return check_doc_paths(repo, ref=args.ref)

    res = classify_diff(repo, args.main, args.sub)
    if args.json:
        print(json.dumps(res, ensure_ascii=False, indent=2))
    else:
        c = res["counts"]
        print(f"Diff {res['mainRef']} ({res['mainCommit']}) vs {res['subRef']} ({res['subCommit']}) [merge-base={res['mergeBase']}]:")
        print(f"  mainOnly={c['mainOnly']} | dualCustom={c['dualCustom']} | pendingSync={c['pendingSync']} | unknown={c['unknown']}")
        if res["dualCustom"]:
            print("  [DualCustom - 逐处合并]: " + ", ".join(x["path"] for x in res["dualCustom"]))
        if res["pendingSync"]:
            print("  [PendingSync - 待跟进]: " + ", ".join(x["path"] for x in res["pendingSync"]))
        if res["unknown"]:
            print("  [Unknown - 需复核]: " + ", ".join(f"{x['path']}({x['reason']})" for x in res["unknown"]))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
