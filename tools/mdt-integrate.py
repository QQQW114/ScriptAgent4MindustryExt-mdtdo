#!/usr/bin/env python3
"""Discover local MDT task markers and merge their pinned commits in a separate worktree."""

from __future__ import annotations

import argparse
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import subprocess
import sys


def git(*args, cwd=".", allow_one=False):
    result = subprocess.run(
        ["git", "--no-optional-locks", "-C", str(cwd), *args],
        capture_output=True, encoding="utf-8",
    )
    if result.returncode and not (allow_one and result.returncode == 1):
        raise RuntimeError(result.stderr.strip() or result.stdout.strip() or f"git {args[0]} failed")
    return result.stdout.rstrip("\n")


def commit(ref):
    return git("rev-parse", "--verify", "-q", "--end-of-options", f"{ref}^{{commit}}", allow_one=True)


def target(ref):
    return ref.removeprefix("refs/heads/").removeprefix("refs/remotes/").removeprefix("origin/")


def default_base():
    local, remote = commit("refs/heads/main"), commit("refs/remotes/origin/main")
    if not remote or local == remote:
        return "main"
    if not local:
        return "origin/main"
    fork = git("merge-base", local, remote, allow_one=True)
    if fork not in (local, remote):
        raise ValueError("main 与 origin/main 已分叉，请用 --base 指定目标")
    return "origin/main" if fork == local else "main"


def key(name):
    return hashlib.sha256(name.encode()).hexdigest()


def save(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def dirty(path):
    return bool(git("status", "--porcelain", "-uall", cwd=path))


def worktrees():
    for record in git("worktree", "list", "--porcelain", "-z").split("\0\0"):
        if record:
            fields = dict(line.partition(" ")[::2] for line in record.split("\0"))
            if "bare" not in fields:
                yield fields.get("branch", "").removeprefix("refs/heads/"), Path(fields["worktree"])


def changed(before, after):
    return git("diff", "--name-only", "--no-renames", "-z", before, after, "--").split("\0")[:-1]


def mark_ready(args, folder, base):
    branch = git("branch", "--show-current")
    if not branch or branch in ("main", "mdc-do", target(args.base)):
        raise ValueError("请在独立任务分支标记完成")
    sha = commit(args.commit)
    if not sha or git("merge-base", sha, "HEAD", allow_one=True) != sha:
        raise ValueError("标记提交必须在当前分支历史中")
    if not git("merge-base", sha, base, allow_one=True):
        raise ValueError("任务与基线没有共同历史")
    path = git("rev-parse", "--show-toplevel")
    marker = dict(branch=branch, readyCommit=sha, baseRef=args.base, sourceWorktree=path,
                  markedAt=datetime.now(timezone.utc).isoformat(), note=args.note or git("show", "-s", "--format=%s", sha))
    save(folder / (key(branch) + ".json"), marker)
    pending = dirty(path)
    if pending:
        print(f"有未提交改动，仅标记 {sha}，未提交内容留在原工作树。", file=sys.stderr)
    return dict(**marker, extraUncommitted=pending, extraCommitsAfterReady=commit("HEAD") != sha)


def compare(tip, sha, fork=None):
    """Return an equivalence reason or any paths blocking a three-way merge."""
    if (fork or git("merge-base", tip, sha)) == sha:
        return "ancestor", []
    result = git("merge-tree", "--write-tree", "--name-only", "--no-messages", "-z",
                 tip, sha, allow_one=True).split("\0")
    if result[0] == git("rev-parse", tip + "^{tree}"):
        return "content", []
    conflicts = [p for p in result[1:] if p]
    # git cherry ignores merge commits, including their conflict resolutions.
    if conflicts and not git("rev-list", "--merges", "-1", f"{tip}..{sha}"):
        patches = git("cherry", tip, sha).splitlines()
        if patches and all(line.startswith("-") for line in patches):
            return "patch-id", []
    return None, conflicts


def discover(folder, trees, candidates, base_ref, base):
    markers = {m["branch"]: m for m in (json.loads(p.read_text(encoding="utf-8")) for p in folder.glob("*.json"))}
    active = {b: p for b, p in trees if b}
    report = dict(baseRef=base_ref, baseCommit=base, ready=[], alreadyMerged=[], deferred=[])
    for branch, path in trees:
        if not branch:
            report["deferred"].append(dict(branch=None, worktree=str(path), reason="未检出任务分支"))
    base_name = target(base_ref)
    expected = candidates.get(base_name, {}).get("target", base_name)
    for branch in sorted(markers.keys() | active.keys()):
        if branch not in markers and branch in {"main", "mdc-do", base_name, *candidates}:
            continue
        path = active.get(branch)
        task = dict(markers.get(branch, {}), branch=branch, worktree=str(path) if path else None,
                    extraUncommitted=bool(path and path.is_dir() and dirty(path)), extraCommitsAfterReady=False)
        sha = task.get("readyCommit")
        if not sha:
            reason = "未标记完成"
        elif target(task["baseRef"]) != expected:
            reason = "目标基线不匹配"
        else:
            head = commit("refs/heads/" + branch)
            if not head or not commit(sha) or git("merge-base", head, sha, allow_one=True) != sha:
                reason = "分支或标记提交缺失，或标记已不在分支历史中"
            elif not (fork := git("merge-base", base, sha, allow_one=True)):
                reason = "与基线没有共同历史"
            else:
                task["extraCommitsAfterReady"] = head != sha
                task["changedFiles"] = changed(fork, sha)
                match, conflicts = compare(base, sha, fork)
                if match:
                    report["alreadyMerged"].append(dict(task, reason=match, mergedInto=base_ref))
                else:
                    if conflicts:
                        task["conflictsWithBase"] = conflicts
                    report["ready"].append(task)
                continue
        report["deferred"].append(dict(task, reason=reason))
    return report


def candidate_name(args, base):
    scope = json.dumps([args.base, base, sorted(args.only), sorted(args.exclude)])
    return args.candidate_branch or "mdt-integrate/" + key(scope)[:12]


def integrate(args, folder, trees, candidates, report):
    base = report["baseCommit"]
    only, exclude = args.only, args.exclude
    branch = candidate_name(args, base)
    if branch in ("main", "mdc-do", target(args.base)) or git("check-ref-format", "--branch", branch) != branch:
        raise ValueError("请使用独立的候选分支名")
    owner = candidates.get(branch)
    owner_file = folder / "candidates" / (key(branch) + ".json")
    path = args.candidate_dir or (Path(owner["dir"]) if owner else trees[0][1].parent / ("mdt-candidate-" + key(branch)[:12]))
    path = path.resolve()
    selected = []
    for task in report.pop("ready"):
        if (only and task["branch"] not in only) or task["branch"] in exclude:
            report["deferred"].append(dict(task, reason="未在本次选择范围内"))
        else:
            selected.append(task)

    tip = commit("refs/heads/" + branch)
    if tip:
        if (not owner or owner["commit"] != tip or dict(trees).get(branch) != path or
                Path(owner["dir"]) != path or owner["target"] != target(args.base) or
                not (path / ".git").is_file() or git("branch", "--show-current", cwd=path) != branch or dirty(path)):
            raise ValueError("候选分支或工作树已被占用、移动或修改，请另选候选分支和目录")
        fork = git("merge-base", tip, base)
        if fork == tip and tip != base:
            if not args.dry_run:
                git("merge", "--ff-only", "--no-autostash", base, cwd=path)
                owner["commit"] = base
                save(owner_file, owner)
                tip = base
        elif fork != base:
            raise ValueError("基线已更新，请从新基线另建候选分支")
        # Do not silently carry a withdrawn or excluded task into the new result.
        previous = git("rev-list", "--first-parent", "--parents", f"{base}..{tip}").splitlines()
        for line in previous:
            parent = line.split()[-1]
            if not any(git("merge-base", parent, t["readyCommit"]) == parent for t in selected):
                raise ValueError("旧候选含本次范围外的任务，请另选候选分支")
    elif path.exists() or any(root.resolve() in path.parents for _, root in trees):
        raise ValueError("新候选目录必须在现有工作树外且尚不存在")

    report.update(candidateBranch=branch, candidateDir=str(path), dryRun=args.dry_run,
                  included=[], conflicts=[], overlappingFiles=[], planned=[])
    touched = Counter()
    for index, task in enumerate(selected):
        sha = task["readyCommit"]
        match, conflicts = compare(tip, sha) if tip and tip != base else (None, task.get("conflictsWithBase", []))
        touched.update(task["changedFiles"])
        if match:
            report["alreadyMerged"].append(dict(task, reason=match, mergedInto=branch))
            continue
        if args.dry_run:
            report["planned"].append(task)
            continue
        if not tip:
            git("worktree", "add", "-b", branch, str(path), base)
            tip = base
            owner = dict(branch=branch, dir=str(path), target=target(args.base), commit=tip)
            save(owner_file, owner)
        if conflicts:
            report["conflicts"].append(dict(task, files=conflicts,
                                            suggestion="在独立任务分支协调冲突，重新提交并标记完成后再整合"))
            report["deferred"].extend(dict(t, reason="前序合并冲突，未尝试") for t in selected[index + 1:])
            break
        try:
            git("merge", "--no-ff", "--no-edit", "--no-autostash", "-m",
                f"Merge MDT task {task['branch']} at {sha}", sha, cwd=path)
        except RuntimeError:
            if git("rev-parse", "-q", "--verify", "MERGE_HEAD", cwd=path, allow_one=True):
                git("merge", "--abort", cwd=path)
            raise
        tip = git("rev-parse", "HEAD", cwd=path)
        owner["commit"] = tip
        save(owner_file, owner)
        report["included"].append(dict(task, mergeCommit=tip))

    files = changed(base, tip) if tip else []
    report.update(candidateCommit=tip or None, candidateTreeSha=git("rev-parse", tip + "^{tree}") if tip else None,
                  overlappingFiles=sorted(p for p, count in touched.items() if count > 1),
                  changedFilesFromBase=files, requiresCoreLibClearCache=any(p.endswith(".kt") for p in files))
    return report


def run(args):
    common = Path(git("rev-parse", "--path-format=absolute", "--git-common-dir"))
    folder = common / "mdt-tasks"
    if args.command == "unmark":
        branch = args.branch or git("branch", "--show-current")
        (folder / (key(branch) + ".json")).unlink()
        return {"unmarked": [branch]}

    if not args.base:
        args.base = default_base()
    base = commit(args.base)
    if not base:
        raise ValueError(f"找不到本地基线 {args.base}")
    if args.command == "mark-ready":
        return mark_ready(args, folder, base)

    trees = list(worktrees())
    candidates = {c["branch"]: c for c in (json.loads(p.read_text(encoding="utf-8"))
                                          for p in (folder / "candidates").glob("*.json"))}
    report = discover(folder, trees, candidates, args.base, base)
    if args.command == "clear-merged":
        merged = [t["branch"] for t in report["alreadyMerged"]]
        for branch in merged:
            (folder / (key(branch) + ".json")).unlink()
        return {"unmarked": merged}
    if args.command == "discover":
        branch = candidate_name(args, base)
        owner = candidates.get(branch)
        if owner and commit("refs/heads/" + branch) == owner["commit"]:
            for task in report["ready"][:]:
                match, _ = compare(owner["commit"], task["readyCommit"])
                if match:
                    report["ready"].remove(task)
                    report["alreadyMerged"].append(dict(task, reason=match, mergedInto=branch))
        return report
    return integrate(args, folder, trees, candidates, report)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    parser.set_defaults(only=set(), exclude=set(), candidate_branch=None)
    for name in ("mark-ready", "unmark", "clear-merged", "discover", "integrate"):
        sub = commands.add_parser(name)
        sub.add_argument("--json", action="store_true")
        if name == "unmark":
            sub.add_argument("--branch")
        else:
            sub.add_argument("--base")
        if name == "mark-ready":
            sub.add_argument("--note")
            sub.add_argument("--commit", default="HEAD")
        if name == "integrate":
            sub.add_argument("--candidate-branch")
            sub.add_argument("--candidate-dir", type=Path)
            sub.add_argument("--dry-run", action="store_true")
            for option in ("--only", "--exclude"):
                sub.add_argument(option, type=lambda value: set(value.split(",")), default=set())

    args = parser.parse_args()
    try:
        result = run(args)
    except (OSError, RuntimeError, ValueError) as exc:
        if args.json:
            print(json.dumps({"error": str(exc)}))
        else:
            print(str(exc), file=sys.stderr)
        return 2
    if args.json:
        # ASCII escapes also round-trip through Windows PowerShell's legacy code page.
        print(json.dumps(result, indent=2))
    elif args.command == "mark-ready":
        print(f"{result['branch']} -> {result['baseRef']} @ {result['readyCommit']}")
    elif "unmarked" in result:
        print("已取消标记", ", ".join(result["unmarked"]))
    else:
        print(result["baseRef"], result["baseCommit"])
        for group in ("ready", "planned", "included", "deferred", "alreadyMerged", "conflicts"):
            for task in result.get(group, []):
                print(group, task["branch"] or task["worktree"], task.get("readyCommit", ""),
                      task.get("reason", ""), task.get("note", ""),
                      "有未提交改动" if task.get("extraUncommitted") else "",
                      "标记后另有提交" if task.get("extraCommitsAfterReady") else "")
                if group == "conflicts":
                    print(", ".join(task["files"]), task["suggestion"])
        if result.get("candidateCommit"):
            print(result["candidateBranch"], result["candidateCommit"], result["candidateDir"])
        if result.get("overlappingFiles"):
            print("共同改动", ", ".join(result["overlappingFiles"]))
    return 1 if result.get("conflicts") else 0


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")
    sys.exit(main())
