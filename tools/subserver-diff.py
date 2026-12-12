#!/usr/bin/env python3
"""MDT DO / MDC DO cross-platform branch diff classifier (R3a/R3b) and doc-path linter (R2b).

Read-only by default: classifies differences between main and subserver commits into:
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
import re
import subprocess
import sys
from typing import Dict, List, Optional, Tuple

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


def check_doc_paths(repo: pathlib.Path) -> int:
    """Mirror of tools/mdt-dev.ps1 doc-path & broken-link verification for cross-platform checks."""
    docs_dir = repo / "docs"
    md_files: List[pathlib.Path] = []
    for top in ("README.md", "AGENTS.md", "CONTRIBUTING.md", "CHANGELOG.md"):
        p = repo / top
        if p.exists():
            md_files.append(p)
    for sub in ("stats-web/README.md", "updater/README.md", "email-service/README.md"):
        p = repo / sub
        if p.exists():
            md_files.append(p)
    if docs_dir.exists():
        md_files.extend(sorted(docs_dir.glob("*.md")))

    link_re = re.compile(r"\[[^\]]+\]\(([^)#]+)(?:#[^)]+)?\)")
    script_re = re.compile(r"(?:mdtserver/config/)?(scripts/[a-zA-Z0-9_./-]+\.(?:kts|kt))")
    short_re = re.compile(r"\b((?:coreMindustry|coreLibrary|wayzer|mapScript|lemon|bootStrap|ext|user|cmds|map|reGrief|security)/[a-zA-Z0-9_.-]+\.(?:kts|kt))\b")
    repo_re = re.compile(r"`((?:docs|tools|updater|stats-web|email-service)/[a-zA-Z0-9_./-]+)`")

    errors: List[str] = []
    for mf in md_files:
        rel_mf = mf.relative_to(repo).as_posix()
        lines = mf.read_text(encoding="utf-8").splitlines()
        disabled = False
        in_fence = False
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

            line_no_code = re.sub(r"``.*?``|`[^`]+`", "", line)
            for m in link_re.finditer(line_no_code):
                target = m.group(1).strip()
                if not target or target.startswith(("http://", "https://", "mailto:")):
                    continue
                if target.endswith("/"):
                    cand = (mf.parent / target.rstrip("/")).resolve()
                else:
                    cand = (mf.parent / target).resolve()
                if not cand.exists():
                    errors.append(f"{rel_mf}:{idx} broken link -> {target}")

            if in_fence:
                continue

            for m in script_re.finditer(line):
                sp = m.group(1)
                if "*" in sp or "xxx" in sp or "<" in sp:
                    continue
                if not (repo / sp).exists():
                    errors.append(f"{rel_mf}:{idx} missing script path -> {sp}")

            for m in short_re.finditer(line):
                sp = m.group(1)
                if "xxx" in sp or "<" in sp:
                    continue
                if sp.startswith(("ext/", "user/", "cmds/", "map/", "reGrief/", "security/")):
                    ok = (repo / "scripts" / "wayzer" / sp).exists() or (repo / "scripts" / "wayzer" / "user" / sp).exists()
                else:
                    ok = (repo / "scripts" / sp).exists()
                if not ok:
                    errors.append(f"{rel_mf}:{idx} missing script shorthand -> {sp}")

            for m in repo_re.finditer(line):
                rp = m.group(1)
                if rp in DOC_PATH_ALLOWLIST or "*" in rp or "<" in rp or "xxx" in rp:
                    continue
                if rp.startswith(("scripts/data/", "scripts/cache/", "scripts/external-cp/", "stats-web/web-data/")):
                    continue
                if not (repo / rp).exists():
                    errors.append(f"{rel_mf}:{idx} missing repo path -> {rp}")

    if errors:
        print(f"DOC_PATH_CHECK FAIL ({len(errors)} errors):")
        for e in errors:
            print("  -", e)
        return 1
    print(f"DOC_PATH_CHECK PASS ({len(md_files)} markdown files, 0 broken paths/links)")
    return 0


def prepare_subserver_candidate(repo: pathlib.Path, main_ref: str, sub_ref: str, worktree_dir: pathlib.Path, main_base: str = "") -> int:
    """Create isolated worktree on sub_ref, sync pendingSync files cleanly, and emit hunk patches for dualCustom files."""
    if worktree_dir.exists():
        print(f"ERROR: target worktree directory already exists: {worktree_dir}", file=sys.stderr)
        return 2

    cls = classify_diff(repo, main_ref, sub_ref)
    if cls["unknown"]:
        print("ABORT: unknown divergent paths exist; inspect before preparing candidate:", file=sys.stderr)
        for u in cls["unknown"]:
            print("  -", u, file=sys.stderr)
        return 3

    main_sha = resolve_commit(repo, main_ref)
    sub_sha = resolve_commit(repo, sub_ref)
    worktree_dir.parent.mkdir(parents=True, exist_ok=True)
    run_git(repo, ["worktree", "add", "--detach", str(worktree_dir), sub_sha])

    copied: List[str] = []
    deleted: List[str] = []
    for item in cls["pendingSync"]:
        rel = item["path"]
        src_rc, _, _ = run_git(repo, ["cat-file", "-e", f"{main_sha}:{rel}"], check=False)
        dst = worktree_dir / rel
        if src_rc == 0:
            proc = subprocess.run(
                ["git", "-C", str(repo), "show", f"{main_sha}:{rel}"],
                capture_output=True,
                check=True,
            )
            dst.parent.mkdir(parents=True, exist_ok=True)
            dst.write_bytes(proc.stdout)
            copied.append(rel)
        else:
            if dst.exists():
                dst.unlink()
                deleted.append(rel)

    mb_sha = cls["mergeBase"]
    diff_base_sha = mb_sha
    if main_base:
        diff_base_sha = resolve_commit(repo, main_base)
    else:
        for cand_ref in ("main", "origin/main"):
            rc_c, _, _ = run_git(repo, ["rev-parse", "--verify", f"{cand_ref}^{{commit}}"], check=False)
            if rc_c != 0:
                continue
            cand_sha = resolve_commit(repo, cand_ref)
            rc_anc, _, _ = run_git(repo, ["merge-base", "--is-ancestor", cand_sha, main_sha], check=False)
            if rc_anc == 0 and cand_sha != main_sha:
                cand_cls = classify_diff(repo, cand_sha, sub_sha)
                if cand_cls["counts"]["pendingSync"] == 0 and cand_cls["counts"]["unknown"] == 0:
                    diff_base_sha = cand_sha
                    break

    patch_dir = worktree_dir / ".scratch" / "subserver-dualcustom"
    patch_files: List[str] = []
    if diff_base_sha:
        patch_dir.mkdir(parents=True, exist_ok=True)
        for dc in cls["dualCustom"]:
            rel = dc["path"]
            _, p_out, _ = run_git(repo, ["diff", f"{diff_base_sha}..{main_sha}", "--", rel])
            if p_out.strip():
                pf = patch_dir / (rel.replace("/", "__") + ".patch")
                pf.write_text(p_out, encoding="utf-8")
                patch_files.append(str(pf))

    print(json.dumps({
        "candidateWorktree": str(worktree_dir),
        "baseSubCommit": sub_sha[:7],
        "sourceMainCommit": main_sha[:7],
        "excludedMainOnlyCount": cls["counts"]["mainOnly"],
        "copiedPendingSync": copied,
        "deletedPendingSync": deleted,
        "dualCustomHunkPatches": patch_files,
        "nextStep": "Review/apply dualCustom patches hunk-by-hunk without overwriting branch email exclusions, then run cold verify.",
    }, ensure_ascii=False, indent=2))
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="MDT DO / MDC DO subserver diff & path verifier")
    parser.add_argument("--repo", default=".", help="Path to git repository root")
    parser.add_argument("--main", default="main", help="Main branch/commit ref")
    parser.add_argument("--sub", default="mdc-do", help="Subserver branch/commit ref")
    parser.add_argument("--json", action="store_true", help="Print JSON output")
    parser.add_argument("--verify-samples", action="store_true", help="Verify Issue #49 Section 5 fixed samples")
    parser.add_argument("--check-paths", action="store_true", help="Check broken markdown links and explicit repo paths")
    parser.add_argument("--prepare-candidate", default="", help="Optional detached worktree path to generate subserver candidate")
    parser.add_argument("--main-base", default="", help="Optional baseline ref for generating clean dualCustom hunk patches")
    args = parser.parse_args()

    repo = pathlib.Path(args.repo).resolve()

    if args.verify_samples:
        return verify_historical_samples(repo)
    if args.check_paths:
        return check_doc_paths(repo)
    if args.prepare_candidate:
        return prepare_subserver_candidate(repo, args.main, args.sub, pathlib.Path(args.prepare_candidate).resolve(), args.main_base)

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
