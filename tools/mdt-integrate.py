#!/usr/bin/env python3
"""Discover and integrate MDT tasks, plan candidate verification and reuse local evidence."""

from __future__ import annotations

import argparse
import ipaddress
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import sys
import tempfile
from urllib.parse import urlsplit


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


def discover(folder, trees, candidates, args, base):
    base_ref = args.base
    markers = {m["branch"]: m for m in (json.loads(p.read_text(encoding="utf-8")) for p in folder.glob("*.json"))}
    active = {b: p for b, p in trees if b}
    refs = git("for-each-ref", "--format=%(refname:strip=2) %(objectname)", "refs/heads")
    heads = dict(line.split() for line in refs.splitlines())
    report = dict(baseRef=base_ref, baseCommit=base, ready=[], alreadyMerged=[], deferred=[],
                  unmarkedWithCommits=[], unreadyAncestorLeak=[])
    for branch, path in trees:
        if not branch:
            head = git("rev-parse", "HEAD", cwd=path) if path.is_dir() else None
            report["deferred"].append(dict(branch=None, worktree=str(path), headCommit=head, reason="未检出任务分支"))
    base_name = target(base_ref)
    expected = candidates.get(base_name, {}).get("target", base_name)
    for branch in sorted(markers.keys() | heads.keys()):
        if branch not in markers and branch in {"main", "mdc-do", base_name, *candidates}:
            continue
        path = active.get(branch)
        head = heads.get(branch)
        task = dict(markers.get(branch, {}), branch=branch, headCommit=head, worktree=str(path) if path else None,
                    extraUncommitted=bool(path and path.is_dir() and dirty(path)), extraCommitsAfterReady=False)
        sha = task.get("readyCommit")
        if not sha:
            fork = git("merge-base", base, head, allow_one=True)
            if fork and fork != head:
                report["unmarkedWithCommits"].append(dict(
                    task, aheadCount=int(git("rev-list", "--count", f"{base}..{head}")),
                    latestSubject=git("show", "-s", "--format=%s", head), changedFiles=changed(fork, head),
                    dirty=task["extraUncommitted"], hint="请确认是否补跑 mark-ready 或暂缓"))
                continue
            if not path:
                continue
            reason = "未标记完成"
        elif target(task["baseRef"]) != expected:
            reason = "目标基线不匹配"
        else:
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
                elif (args.only and branch not in args.only) or branch in args.exclude:
                    report["deferred"].append(dict(task, reason="未在本次选择范围内"))
                else:
                    if conflicts:
                        task["conflictsWithBase"] = conflicts
                    report["ready"].append(task)
                continue
        report["deferred"].append(dict(task, reason=reason))
    if args.command in ("discover", "integrate"):
        check_ancestors(report)
    return report


def check_ancestors(report):
    ready = report["ready"]
    unfinished = report["unmarkedWithCommits"] + report["deferred"]
    unfinished.extend(t for t in ready + report["alreadyMerged"] if t["extraCommitsAfterReady"])
    approved = {t["readyCommit"] for t in ready}
    for task in ready[:]:
        sha = task["readyCommit"]
        pending = set(git("rev-list", f"{report['baseCommit']}..{sha}").splitlines())
        leaks = []
        for other in unfinished:
            head = other.get("headCommit")
            if not head or task["branch"] == other["branch"]:
                continue
            for shared in git("merge-base", "--all", sha, head, allow_one=True).splitlines():
                if shared in pending and (shared == sha or shared not in approved):
                    leaks.append(dict(branch=other["branch"] or other["worktree"], commit=shared))
        if leaks:
            ready.remove(task)
            report["unreadyAncestorLeak"].append(dict(task, ancestors=leaks, reason="夹带未完成任务的提交"))


def start_task(args, trees, report):
    if not re.fullmatch(r"[\w-][\w.-]*", args.name):
        raise ValueError("--name 请使用单个任务短名")
    branch = args.branch or "feat/" + args.name
    if branch in ("main", "mdc-do", target(args.base)) or git("check-ref-format", "--branch", branch) != branch:
        raise ValueError("请使用独立的任务分支名")
    path = (args.dir or trees[0][1].parent / ".scratch" / "wt-tasks" / args.name).resolve()
    git("worktree", "add", "-b", branch, str(path), report["baseCommit"])
    report.update(branch=branch, worktree=str(path))
    return report


def candidate_name(args, base):
    scope = json.dumps([args.base, base, sorted(args.only), sorted(args.exclude)])
    return args.candidate_branch or "mdt-integrate/" + key(scope)[:12]


def integrate(args, folder, trees, candidates, report):
    base = report["baseCommit"]
    branch = candidate_name(args, base)
    if branch in ("main", "mdc-do", target(args.base)) or git("check-ref-format", "--branch", branch) != branch:
        raise ValueError("请使用独立的候选分支名")
    owner = candidates.get(branch)
    owner_file = folder / "candidates" / (key(branch) + ".json")
    path = args.candidate_dir or (Path(owner["dir"]) if owner else trees[0][1].parent / ("mdt-candidate-" + key(branch)[:12]))
    path = path.resolve()
    selected = report.pop("ready")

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


TOOLS = Path(__file__).resolve().parent
COLD = "verify:cold"
CLEAR = "verify:cold+clearCache"
WINDOWS = ("smoke-web", "smoke-email")
POWERSHELL = shutil.which("pwsh") or "powershell.exe"
NOTICE = "仅限本地。远端推送与生产部署仍须维护者分别明确授权。"


def historical_candidate(base, ref):
    tip = commit(ref)
    if not tip:
        raise ValueError(f"找不到候选 {ref}")
    # Count the changes actually landed by each PR, including merge resolutions.
    merges = git("rev-list", "--first-parent", "--merges", "--parents", f"{base}..{tip}")
    touched = Counter()
    tasks = []
    for line in reversed(merges.splitlines()):
        sha, parent, *heads = line.split()
        files = changed(parent, sha)
        touched.update(files)
        tasks.append(dict(mergeCommit=sha, heads=heads, changedFiles=files))
    return dict(candidateCommit=tip, candidateTreeSha=git("rev-parse", tip + "^{tree}"),
                changedFilesFromBase=changed(base, tip), mergedTasks=tasks,
                overlappingFiles=sorted(p for p, n in touched.items() if n > 1))


def requirements(report):
    files = report["changedFilesFromBase"]
    scripts = [p for p in files if p.endswith((".kt", ".kts"))]
    clear = any(p.endswith(".kt") for p in scripts)
    checks = ["check"]
    role_contract_change = any(p.startswith("tools/server-launchers/") or p in ("updater/deployment-role-contract.json", "updater/UpdateCommon.ps1") for p in files)
    if scripts or role_contract_change:
        checks.extend((f"{CLEAR if clear else COLD}@main", f"{CLEAR if clear else COLD}@sub"))
    menus = {p for p in files if p.startswith("tools/menu-preview/") or
             p.endswith("/menuPreviewCapture.kts") or re.search(r"/coreMindustry/menu[^/]*\.kts?$", p)}
    database = {p for p in files if p.startswith(("tools/db-migration/", "scripts/coreLibrary/db/"))
                or p.endswith(("/MdtStorage.kt", "/DBConnector.kts", "/DatabaseFeatureSettings.kt", ".sql"))}
    # Inspect both committed trees so deleted menus and removed schema code also count.
    for pattern, paths in ((r"MenuV[234]|MenuBuilder|MenuNav", menus),
                           (r"MdtStorage|DBConnector|SchemaUtils|Table\(|CREATE TABLE|ALTER TABLE", database)):
        if scripts:
            hits = git("grep", "-z", "-l", "-E", pattern, report["baseCommit"], report["candidateCommit"],
                       "--", *scripts, allow_one=True)
            paths.update(line.partition(":")[2] for line in hits.split("\0") if line)
    manual = {}
    if menus:
        checks.append("menu-preview")
        manual["菜单预览，逐图核对并复查 lint.json"] = sorted(menus)
    for prefix, check in zip(("stats-web/", "email-service/"), WINDOWS):
        if any(p.startswith(prefix) for p in files):
            checks.append(check)
    if database:
        manual["数据库建表、迁移与读写验证"] = sorted(database)
    if scripts:
        manual["受影响业务回归"] = scripts
    if report["overlappingFiles"]:
        manual["共同改动逐处核对"] = report["overlappingFiles"]
    updater = [p for p in files if p.startswith("updater/")]
    if updater:
        manual["更新器隔离演练，禁止操作生产"] = updater
    report.update(changedFileCount=len(files), requiresCoreLibClearCache=clear, requiredChecks=checks,
                  windowsOnly=[c for c in checks if c in WINDOWS], manualChecks=manual)


def fingerprint(env, caps):
    java = re.search(r'(?:version\s+"?|^)(?:1\.)?(\d+)', env["java"])
    return dict(osFamily=env["osFamily"].lower(), java=java[1] if java else env["java"],
                serverJar=env["serverJar"], scriptAgentJar=env["scriptAgentJar"],
                 database=env["database"], runtime=env["runtime"], platformCapabilities=caps,
                 serverRole=env.get("serverRole") or "not-applicable",
                 serverDir=env.get("serverDir") or "not-applicable")


def verified_scripts(data):
    proof = data.get("scriptsVerification")
    if not isinstance(proof, dict) or proof.get("scriptsContentMatch") is not True:
        return False
    digest = proof.get("worktreeScriptsDigest")
    return isinstance(digest, str) and bool(digest.strip()) and digest == proof.get("serverScriptsDigest")


def record_verify(cache, path, expected=None):
    data = json.loads(path.read_text(encoding="utf-8-sig"))
    if data["schemaVersion"] != 1 or data["result"] != "PASS":
        raise ValueError("需要 schemaVersion 1 PASS 摘要")
    scope = data["scope"]
    if scope in ("cold", "cold+clearCache") and not verified_scripts(data):
        raise ValueError("unverified_server_scripts")
    ctx, metrics = data["git"], data["metrics"]
    if ctx["dirty"] is not False or ctx.get("dirtyCount", 0):
        raise ValueError("dirty_worktree")
    sha = ctx["headCommit"]
    if not sha or commit(sha) != sha or (expected and expected != sha):
        raise ValueError("commit_mismatch")
    if git("rev-parse", sha + "^{tree}") != ctx["treeSha"]:
        raise ValueError("tree_mismatch")
    env, caps = data["environment"], data["platformCapabilities"]
    fp = fingerprint(env, caps)
    if (not all(fp.values()) or caps["hostOs"] != fp["osFamily"] or not caps["productionTargetOs"]
            or not caps["windowsOnlyCapabilities"] or not caps["crossPlatformCapabilities"]):
        raise ValueError("env_incomplete")
    covers = []
    if scope in ("cold", "cold+clearCache"):
        if (fp["serverRole"] not in ("main", "sub") or metrics.get("serverRoleVerified") is not True
                or metrics.get("expectedServerRole") != fp["serverRole"] or metrics.get("observedServerRole") != fp["serverRole"]):
            raise ValueError("缺失本次运行的角色证据")
        db_ok = (
            (fp["database"] == "PostgreSQL" and metrics.get("postgresqlProviderReady") is True)
            or (fp["database"] == "H2" and metrics.get("h2FallbackUsed") is True
                and metrics.get("databaseProviderReady") is True
                and metrics.get("postgresqlProviderReady") is not True)
        )
        if (data["action"] not in ("verify", "start") or not db_ok
                or not fp["java"].isdigit() or fp["serverJar"] in ("N/A", "unknown")
                or metrics["scriptsErrors"] != 0 or metrics["scriptDiagParsed"] is not True
                or metrics["scriptDiagFailed"] != 0 or metrics["rootCommands"] <= 0
                or metrics["listFailedVerified"] is not True or metrics["listFailedCount"] != 0):
            raise ValueError("冷启动环境或三项硬证据不完整")
        covers.append(COLD)
        if scope == "cold+clearCache":
            if data["coreLibDiff"]["clearCacheEffective"] is not True:
                raise ValueError("未确认清缓存")
            covers.append(CLEAR)
    elif scope in WINDOWS and data["action"] == scope and fp["osFamily"] == "windows":
        covers.append(scope)
    elif scope != "check" or data["action"] != "check":
        raise ValueError("scope_insufficient")
    if data["action"] in ("check", "verify") and metrics["staticCheckRuns"] > 0 and metrics["staticCheckPassed"] is True:
        covers.append("check")
    if not covers or not data["finishedAt"]:
        raise ValueError("缺失实测证据或时间")
    record = dict(commit=sha, treeSha=ctx["treeSha"], scope=scope, covers=covers, result="PASS",
                  dirty=False, environment=env, fingerprint=fp, metrics=metrics, finishedAt=data["finishedAt"],
                  untested=data["untested"])
    if COLD in covers:
        record["scriptsVerification"] = data["scriptsVerification"]
    save(cache / (key(json.dumps(record, sort_keys=True)) + ".json"), record)
    return record


def lookup(records, check, tree, env):
    # Report the closest match, not every unrelated commit in the shared cache.
    reasons = set()
    found_tree = False
    for record in records:
        if record["treeSha"] != tree:
            continue
        found_tree = True
        if record["dirty"] is not False or record["result"] != "PASS" or check not in record["covers"]:
            continue
        if record["scope"] in ("cold", "cold+clearCache") and not verified_scripts(record):
            reasons.add("unverified_server_scripts")
            continue
        if check in (COLD, CLEAR):
            rec_db = record["fingerprint"].get("database")
            rec_metrics = record["metrics"]
            if env.get("database") == "PostgreSQL":
                if rec_db != "PostgreSQL" or rec_metrics.get("postgresqlProviderReady") is not True:
                    reasons.add("unverified_postgresql")
                    continue
            elif rec_db == "PostgreSQL":
                if rec_metrics.get("postgresqlProviderReady") is not True:
                    reasons.add("unverified_postgresql")
                    continue
            elif rec_db == "H2":
                if (rec_metrics.get("h2FallbackUsed") is not True
                        or rec_metrics.get("databaseProviderReady") is not True
                        or rec_metrics.get("postgresqlProviderReady") is True):
                    reasons.add("unverified_h2_fallback")
                    continue
            else:
                reasons.add("unverified_postgresql")
                continue
        fields = tuple(k for k in env if k not in ("serverRole", "serverDir")) if check in WINDOWS else ("osFamily", "java", "serverJar", "scriptAgentJar", "database")
        if check in (COLD, CLEAR):
            fields += ("serverRole", "serverDir")
            metrics = record.get("metrics", {})
            if (env.get("serverRole") not in ("main", "sub") or not env.get("serverDir")
                    or metrics.get("serverRoleVerified") is not True or metrics.get("observedServerRole") != env["serverRole"]
                    or metrics.get("expectedServerRole") != env["serverRole"]):
                reasons.add("unverified_server_role")
                continue
        mismatch = [f"env_{k}_mismatch" for k in fields if record["fingerprint"].get(k) != env[k]]
        if not mismatch:
            return dict(reused=True, source=record)
        reasons.update(mismatch)
    reason = "scope_insufficient" if found_tree else "tree_mismatch" if records else "no_record"
    return dict(reused=False, reasons=sorted(reasons) or [reason])


def execute_missing(report, cache, root, servers, allow_h2_fallback=False):
    pending = report["pendingChecks"]
    tip = report["candidateCommit"]
    cold_roles = [c for c in pending if c.partition("@")[0] in (COLD, CLEAR)]
    commands = []
    dev = [sys.executable, "-X", "utf8", "tools/mdt-dev.py"]
    base = ["--base-ref", report["baseCommit"]]
    need_check = "check" in pending
    for name in cold_roles:
        cold, _, role = name.partition("@")
        server = servers.get(role)
        if not server:
            continue  # Never reuse or invent a second role's result.
        endpoints = report["roleEndpoints"][role]
        cmd = dev + ["verify", "--mode", "cold", "--server-dir", str(server),
                     "--server-role", role, "--sync-to-server", "--socket-host", "127.0.0.1",
                     "--socket-port", str(endpoints["socketPort"]), "--game-port", str(endpoints["gamePort"])] + base
        if allow_h2_fallback:
            cmd.append("--allow-h2-fallback")
        if cold == CLEAR:
            cmd.append("--clear-cache")
        if not need_check:
            cmd.append("--skip-check")
        else:
            need_check = False
        commands.append((name, cmd))
    if not commands and "check" in pending:
        commands.append(("check", dev + ["check"] + base))
    if sys.platform == "win32":
        for name in WINDOWS:
            if name in pending:
                commands.append((name, [POWERSHELL, "-NoProfile", "-File", "tools/mdt-dev.ps1", name]))
    with tempfile.TemporaryDirectory() as folder:
        for name, cmd in commands:
            path = Path(folder) / (name.replace(":", "-") + ".json")
            cmd.extend(["-SummaryJson" if name in WINDOWS else "--summary-json", str(path)])
            proc = subprocess.run(cmd, cwd=root, stdout=sys.stderr)
            if proc.returncode:
                report["failedCheck"] = name
                break
            record = record_verify(cache, path, tip)
            report["executed"][name] = record
            role = record["fingerprint"].get("serverRole")
            covers = set(record["covers"])
            pending[:] = [c for c in pending if not (
                c in covers or (c.partition("@")[2] == role and c.partition("@")[0] in covers)
            )]
    report["incompleteRoleValidation"] = any(c.partition("@")[0] in (COLD, CLEAR) for c in pending)


def _configured_pg_target(directory):
    """Recognize one literal DBConnector URL. Keep the identity only in memory."""
    try:
        with (Path(directory) / "config/scripts/data/config.conf").open(encoding="utf-8-sig") as conf:
            urls, connector = [], False
            for line in conf:
                line = line.strip()
                if not line or line.startswith(("#", "//")):
                    continue
                if re.match(r"^include\b", line) or '"""' in line:
                    return None  # Cannot resolve additional configuration offline.
                block = re.match(r'^"?coreLibrary/DBConnector"?\s*(?:[=:]\s*)?\{\s*', line)
                if block:
                    connector, line = True, line[block.end():]
                if line.startswith("}"):
                    connector = False
                    continue
                key = r'(?:"?coreLibrary/DBConnector"?\."?url"?|"coreLibrary/DBConnector\.url")'
                if connector:
                    key = r'(?:"?url"?|' + key + ')'
                match = re.match(key + r'\s*[=:]\s*(.*)$', line)
                if match:
                    value = re.fullmatch(r'"(jdbc:postgresql://[^"\\$\s]+)"\s*[,}]?\s*(?:(?:#|//).*)?', match[1])
                    if not value:
                        return None
                    urls.append(value[1])
                if connector and re.search(r"}\s*,?\s*$", line):
                    connector = False
        if len(urls) != 1:
            return None
        target = urlsplit(urls[0][len("jdbc:"):])
        if (not target.hostname or target.username is not None or target.fragment
                or not re.fullmatch(r"/[A-Za-z0-9_.-]+", target.path)
                or not re.fullmatch(r"[A-Za-z0-9._:-]+", target.hostname) or "," in target.netloc):
            return None
        # Only ignore options known not to designate a different target.
        if target.query and any(q.partition("=")[0].lower() not in
                {"user", "password", "ssl", "sslmode", "currentschema", "applicationname",
                 "connecttimeout", "sockettimeout", "tcpkeepalive"} for q in target.query.split("&")):
            return None
        port = 5432 if target.port is None else target.port
        if port == 0:
            return None
        host = target.hostname.lower().rstrip(".")
        try:
            addr = ipaddress.ip_address(host)
            host = "localhost" if addr.is_loopback else addr.compressed
        except ValueError:
            pass
        return host, port, target.path[1:]
    except (OSError, UnicodeError, ValueError):
        return None


def require_distinct_configured_pg(main_dir, sub_dir):
    main, sub = _configured_pg_target(main_dir), _configured_pg_target(sub_dir)
    if main is None or sub is None:
        raise ValueError("无法核对双服 PostgreSQL 目标；两份隔离测试配置均须显式指定单一连接器目标。")
    if main == sub:
        raise ValueError("两套测试服的 PostgreSQL 配置指向相同业务库，不能用于双服隔离验收。")


def verify_candidate(args, cache, report):
    tip = report["candidateCommit"]
    root = Path(report.get("candidateDir") or git("rev-parse", "--show-toplevel"))
    requirements(report)
    report.update(subserver=dict(summary="统一源码；双角色独立验收，旧分支仅作迁移依据"), notice=NOTICE)

    overrides = {k: getattr(args, "env_" + opt) for opt, k in
                 (("os", "osFamily"), ("db", "database"), ("jar", "serverJar"), ("java", "java"),
                  ("runtime", "runtime"), ("agent", "scriptAgentJar")) if getattr(args, "env_" + opt)}
    if args.execute and overrides:
        raise ValueError("执行时使用真实环境，--env-* 仅用于规划")
    if args.execute and (git("rev-parse", "HEAD", cwd=root) != tip or dirty(root)):
        raise ValueError("执行须在候选提交的干净工作树中进行 (commit_mismatch / dirty_worktree)")
    server = args.server_dir.resolve() if args.server_dir else None
    sub_server = args.sub_server_dir.resolve() if args.sub_server_dir else None
    if server and sub_server and server == sub_server:
        raise ValueError("主服、分服须使用两个不同的隔离测试目录")
    # Planning arbitrary revisions never loads code from the target revision.
    dev = runpy.run_path(str((root / "tools" if args.execute else TOOLS) / "mdt-dev.py"))
    app = dev["MdtDevApp"](argparse.Namespace())
    caps = dev["get_platform_capabilities"]()
    for explicit_target in (server, sub_server):
        if explicit_target is not None:
            app.assert_safe_server_dir(str(explicit_target), "verify-candidate")
    detected = str(server) if server else app.get_effective_server_dir(required=False)
    env = app.get_environment_summary(detected)
    env.update(overrides)
    caps["hostOs"] = env["osFamily"].lower()
    fp = fingerprint(env, caps)
    role_fps = {}
    role_endpoints = {}
    def local_endpoints(path):
        props = dev["read_server_properties"](str(path))
        address = props.get("socketInputAddress", "127.0.0.1")
        if address not in ("127.0.0.1", "localhost"):
            raise ValueError("验收仅允许独立测试服的本地控制台")
        return dict(socketPort=int(props.get("socketInputPort", "6859")), gamePort=int(props.get("port","6567")))
    servers = {"main": server, "sub": sub_server}
    if server:
        if fp["serverRole"] != "main":
            raise ValueError("--server-dir 须指向 main 角色隔离测试服")
        role_fps["main"] = fp
        role_endpoints["main"] = local_endpoints(server)
    if sub_server:
        sub_env = app.get_environment_summary(str(sub_server))
        sub_env.update(overrides)
        sub_fp = fingerprint(sub_env, caps)
        if sub_fp["serverRole"] != "sub":
            raise ValueError("--sub-server-dir 须指向 sub 角色隔离测试服")
        role_fps["sub"] = sub_fp
        role_endpoints["sub"] = local_endpoints(sub_server)
    if server and sub_server and any(c.partition("@")[0] in (COLD, CLEAR) for c in report["requiredChecks"]):
        both_pg = all(v["database"] == "PostgreSQL" for v in role_fps.values())
        if both_pg:
            require_distinct_configured_pg(server, sub_server)
        elif args.execute and not getattr(args, "allow_h2_fallback", False):
            raise ValueError("双服正式验收须明确配置两个独立 PostgreSQL 测试库。")
        # Config comparison, including for a cached plan, is not proof of live storage isolation.
        report["distinctPgTargetsConfigured"] = both_pg
        report["manualChecks"]["独立业务库运行与持久化实证（配置比较或旧缓存不能替代）"] = []
    smoke_fp = fp
    if report["windowsOnly"] and sys.platform == "win32" and "runtime" not in overrides:
        version = subprocess.check_output([POWERSHELL, "-NoProfile", "-Command",
            "'powershell ' + $PSVersionTable.PSVersion.ToString() + ' (' + $PSVersionTable.PSEdition + ')'"],
            text=True).strip()
        smoke_env = app.get_environment_summary() if detected else env
        smoke_env.update(overrides)
        smoke_fp = fingerprint(dict(smoke_env, runtime=version), caps)

    records = []
    for path in cache.glob("*.json"):
        record = json.loads(path.read_text(encoding="utf-8"))
        if key(json.dumps(record, sort_keys=True)) != path.stem:
            raise ValueError(f"验收记录内容已变化：{path.name}")
        records.append(record)
    records.sort(key=lambda r: r["finishedAt"], reverse=True)
    results = {}
    for check in report["requiredChecks"]:
        base_check, _, role = check.partition("@")
        expected = smoke_fp if check in WINDOWS else fp
        if check == "menu-preview":
            results[check] = dict(reused=False, reasons=["manual_review"])
        elif role:
            results[check] = lookup(records, base_check, report["candidateTreeSha"], role_fps[role]) if role in role_fps else dict(reused=False, reasons=["missing_role_server_dir"])
        else:
            results[check] = lookup(records, check, report["candidateTreeSha"], expected)
    report.update(fingerprint=fp, roleFingerprints=role_fps, roleEndpoints=role_endpoints, checks=results, executed={},
                  reusedChecks=[c for c in results if results[c]["reused"]],
                  pendingChecks=[c for c in results if not results[c]["reused"]])
    if report["windowsOnly"]:
        report["smokeFingerprint"] = smoke_fp
    if args.execute:
        execute_missing(report, cache, root, servers, allow_h2_fallback=bool(getattr(args, "allow_h2_fallback", False)))
    return report


def run(args):
    common = Path(git("rev-parse", "--path-format=absolute", "--git-common-dir"))
    folder = common / "mdt-tasks"
    cache = common / "mdt-verify-cache"
    if args.command == "record-verify":
        return {"recorded": record_verify(cache, args.summary_json)}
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
    if args.command in ("plan-verify", "verify-candidate"):
        report = dict(baseRef=args.base, baseCommit=base, **historical_candidate(base, args.candidate))
        return verify_candidate(args, cache, report)

    trees = list(worktrees())
    candidates = {c["branch"]: c for c in (json.loads(p.read_text(encoding="utf-8"))
                                          for p in (folder / "candidates").glob("*.json"))}
    report = discover(folder, trees, candidates, args, base)
    if args.command == "start-task":
        return start_task(args, trees, report)
    if args.command == "clear-merged":
        merged = [t["branch"] for t in report["alreadyMerged"]]
        for branch in merged:
            (folder / (key(branch) + ".json")).unlink()
        return {"unmarked": merged}
    if report["unreadyAncestorLeak"]:
        if args.command == "integrate":
            report.update(included=[], planned=[], candidateCommit=None, dryRun=args.dry_run)
        return report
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
    report = integrate(args, folder, trees, candidates, report)
    if report["candidateCommit"] and not report["dryRun"] and not report["conflicts"]:
        verify_candidate(args, cache, report)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    parser.set_defaults(only=set(), exclude=set(), candidate_branch=None, execute=False)
    for name in ("start-task", "mark-ready", "unmark", "clear-merged", "discover", "integrate",
                 "record-verify", "plan-verify", "verify-candidate"):
        sub = commands.add_parser(name)
        sub.add_argument("--json", action="store_true")
        if name == "unmark":
            sub.add_argument("--branch")
        elif name == "record-verify":
            sub.add_argument("--summary-json", required=True, type=Path)
        else:
            sub.add_argument("--base")
        if name in ("plan-verify", "verify-candidate", "integrate"):
            sub.add_argument("--sub-ref", default="origin/mdc-do")
            sub.add_argument("--server-dir", type=Path, help="main 角色隔离测试服目录")
            sub.add_argument("--sub-server-dir", type=Path, help="sub 角色独立隔离测试服目录")
            for option in ("os", "db", "java", "jar", "agent", "runtime"):
                sub.add_argument("--env-" + option, help="仅用于规划")
        if name in ("plan-verify", "verify-candidate"):
            sub.add_argument("--candidate", default="HEAD")
        if name == "verify-candidate":
            sub.add_argument("--execute", action="store_true", help="在当前干净候选工作树执行缺失的自动检查")
            sub.add_argument("--allow-h2-fallback", action="store_true", help="无法运行独立 PostgreSQL 测试库时显式降级为 H2 冷启动验收")
        if name == "mark-ready":
            sub.add_argument("--note")
            sub.add_argument("--commit", default="HEAD")
        if name == "start-task":
            sub.add_argument("--name", required=True)
            sub.add_argument("--branch")
            sub.add_argument("--dir", type=Path)
        if name == "integrate":
            sub.add_argument("--verify", dest="execute", action="store_true", help="在整合工作树执行缺失的自动检查")
            sub.add_argument("--allow-h2-fallback", action="store_true", help="无法运行独立 PostgreSQL 测试库时显式降级为 H2 冷启动验收")
            sub.add_argument("--candidate-branch")
            sub.add_argument("--candidate-dir", type=Path)
            sub.add_argument("--dry-run", action="store_true")
        if name in ("discover", "integrate"):
            for option in ("--only", "--exclude"):
                sub.add_argument(option, type=lambda value: set(value.split(",")), default=set())

    args = parser.parse_args()
    try:
        result = run(args)
    except (OSError, RuntimeError, ValueError, KeyError, TypeError, subprocess.CalledProcessError) as exc:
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
    elif "recorded" in result:
        print("已登记", json.dumps(result["recorded"], ensure_ascii=False))
    elif "unmarked" in result:
        print("已取消标记", ", ".join(result["unmarked"]))
    else:
        print(result["baseRef"], result["baseCommit"])
        if result.get("unmarkedWithCommits"):
            print(f"发现 {len(result['unmarkedWithCommits'])} 个未登记完成但已有独立提交的任务分支，请确认是否补跑 mark-ready 或暂缓")
            for task in result["unmarkedWithCommits"]:
                print(task["branch"], task["aheadCount"], task["headCommit"], task["latestSubject"],
                      task["worktree"] or "", "有未提交改动" if task["dirty"] else "")
        for task in result.get("unreadyAncestorLeak", []):
            for other in task["ancestors"]:
                print("unreadyAncestorLeak", task["branch"], "夹带", other["branch"], other["commit"])
        for group in ("ready", "planned", "included", "deferred", "alreadyMerged", "conflicts"):
            for task in result.get(group, []):
                print(group, task["branch"] or task["worktree"], task.get("readyCommit", ""),
                      task.get("reason", ""), task.get("note", ""),
                      "有未提交改动" if task.get("extraUncommitted") else "",
                      "标记后另有提交" if task.get("extraCommitsAfterReady") else "")
                if group == "conflicts":
                    print(", ".join(task["files"]), task["suggestion"])
        if args.command == "start-task":
            print("新任务", result["branch"], result["worktree"])
        if result.get("candidateCommit") and "candidateDir" in result:
            print(result["candidateBranch"], result["candidateCommit"], result["candidateDir"])
        if result.get("overlappingFiles"):
            print("共同改动", ", ".join(result["overlappingFiles"]))
        if "checks" in result:
            print("主服候选", result["candidateCommit"], "tree", result["candidateTreeSha"], result["changedFileCount"], "个文件")
            for name, decision in result["checks"].items():
                print(name, "(Windows)" if name in WINDOWS else "",
                      "复用，跳过 " + json.dumps(decision["source"], ensure_ascii=False) if decision["reused"]
                      else ", ".join(decision["reasons"]))
            for name, record in result["executed"].items():
                print(name, "已执行", json.dumps(record, ensure_ascii=False))
            print("待完成", ", ".join(result["pendingChecks"]) or "无自动检查")
            for label, paths in result["manualChecks"].items():
                print(label, ", ".join(paths))
            sub = result["subserver"]
            print(sub["summary"])
            print(NOTICE)
    return 1 if result.get("conflicts") or result.get("failedCheck") or result.get("unreadyAncestorLeak") or result.get("incompleteRoleValidation") else 0


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")
    sys.exit(main())
