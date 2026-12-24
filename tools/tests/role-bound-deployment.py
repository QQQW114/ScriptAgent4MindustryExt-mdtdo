"""Isolated role-contract regression; no server, credentials, or network required."""
from pathlib import Path
import json
import runpy
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]
DEV = runpy.run_path(str(ROOT / "tools/mdt-dev.py"))
INTEGRATE = runpy.run_path(str(ROOT / "tools/mdt-integrate.py"))
SCRATCH = ROOT / ".scratch"
SCRATCH.mkdir(exist_ok=True)
passed = 0

def check(label, condition):
    global passed
    if not condition:
        raise AssertionError(label)
    passed += 1
    print("PASS", label)

def rejected(call):
    try:
        call()
    except (RuntimeError, ValueError):
        return True
    return False

with tempfile.TemporaryDirectory(prefix="role-guard-", dir=SCRATCH) as temp:
    t = Path(temp)
    main = t / "main"
    sub = t / "sub"
    for d in (main, sub):
        (d / "config/scripts/data").mkdir(parents=True)
        (d / "config/scripts/data/local-sentinel").write_text("preserve")
    # Only synthetic config text: no connection, no real credentials.
    def write_pg(folder, value):
        (folder / "config/scripts/data/config.conf").write_text(
            '"coreLibrary/DBConnector" {\n url = "' + value + '"\n}', encoding="utf-8")
    distinct = INTEGRATE["require_distinct_configured_pg"]
    write_pg(main, "jdbc:postgresql://LOCALHOST:5432/fixture?user=synthetic")
    check("unidentified PG target rejected", rejected(lambda: distinct(main, sub)))
    write_pg(sub, "jdbc:postgresql://127.0.0.1/fixture?currentSchema=sub")
    check("same business DB rejected despite driver options", rejected(lambda: distinct(main, sub)))
    write_pg(sub, "jdbc:postgresql://[::1]/fixture")
    check("same default port loopback target rejected", rejected(lambda: distinct(main, sub)))
    write_pg(sub, "jdbc:postgresql://localhost/another_fixture")
    check("distinct database on same server accepted", distinct(main, sub) is None)
    write_pg(sub, "jdbc:postgresql://localhost:6000/fixture")
    check("distinct configured endpoint accepted", distinct(main, sub) is None)
    write_pg(sub, "jdbc:postgresql://pool1,pool2/fixture")
    check("ambiguous multi-host target rejected", rejected(lambda: distinct(main, sub)))
    cf = sub / "config/scripts/data/config.conf"
    cf.write_text('"other" {\n url = "jdbc:postgresql://localhost/another"\n}', encoding="utf-8")
    check("unrelated URL cannot identify connector target", rejected(lambda: distinct(main, sub)))
    cf.write_text('"coreLibrary/DBConnector.url" = "jdbc:postgresql://localhost/another"', encoding="utf-8")
    check("flat literal connector key supported", distinct(main, sub) is None)
    cf.write_text(cf.read_text() + "\n" + cf.read_text(), encoding="utf-8")
    check("duplicate connector targets rejected", rejected(lambda: distinct(main, sub)))
    prop = main / "server.properties"
    prop.write_text("mdt.server.role=invalid\n", encoding="utf-8")
    import argparse
    app = DEV["MdtDevApp"](argparse.Namespace())
    for op in ("stop", "status"):
        check(op+" preflight tolerates invalid role", app.assert_safe_server_dir(str(main), op) is None)
    check("start still refuses invalid role", rejected(lambda: app.assert_safe_server_dir(str(main), "start")))
    lock = main / ".mdt-prod-lock"
    lock.touch()
    check("stop still refuses production marker", rejected(lambda: app.assert_safe_server_dir(str(main), "stop")))
    lock.unlink()
    for name, content, result in (
        ("default main", "# no role\n", "main"),
        ("explicit main", "mdt.server.role=main\n", "main"),
        ("explicit sub", "mdt.server.role=sub\n", "sub"),
        ("invalid", "mdt.server.role=other\n", None),
        ("empty", "mdt.server.role=\n", None),
        ("duplicate", "mdt.server.role=main\nmdt.server.role=sub\n", None),
        ("variant key", "MDT.SERVER.ROLE=sub\n", None),
        ("duplicate JVM property", "mdt.server.role=sub\njavaOptions=-Dmdt.server.role=main\n", None),
    ):
        prop.write_text(content, encoding="utf-8")
        check("Python " + name, DEV["read_local_server_role"](str(main)) == result if result else rejected(lambda: DEV["read_local_server_role"](str(main))))
    prop.write_text("mdt.server.role=main\n", encoding="utf-8")
    (sub / "server.properties").write_text("mdt.server.role=sub\n", encoding="utf-8")
    log = t / "console.log"
    log.write_text("MDT deployment role: sub\n", encoding="utf-8")
    check("runtime proof", DEV["observe_started_server_role"](str(log)) == "sub")
    log.write_text("MDT deployment role: sub\nMDT deployment role: main\n", encoding="utf-8")
    check("ambiguous proof rejected", DEV["observe_started_server_role"](str(log)) == "")
    fp = dict(osFamily="windows", java="21", serverJar="test", scriptAgentJar="test", database="PostgreSQL",
              serverRole="main", serverDir=str(main))
    rec = dict(treeSha="fixture", dirty=False, result="PASS", covers=[INTEGRATE["COLD"]],
               scope="cold", fingerprint=fp, metrics=dict(serverRoleVerified=True, expectedServerRole="main", observedServerRole="main", postgresqlProviderReady=True),
               scriptsVerification=dict(scriptsContentMatch=True,worktreeScriptsDigest="fixture",serverScriptsDigest="fixture"))
    seek=lambda record, expected: INTEGRATE["lookup"]([record],INTEGRATE["COLD"],"fixture",expected)["reused"]
    check("matching role evidence reuse", seek(rec,fp))
    check("main cannot satisfy sub evidence", not seek(rec,dict(fp,serverRole="sub",serverDir=str(sub))))
    check("same role different test directory not reused", not seek(rec,dict(fp,serverDir=str(sub))))
    check("legacy proof missing role not reused", not seek(dict(rec,metrics={}),fp))
    cfg0 = dict(repo="fixture/fixture", branch="main", backupPath=str(t/"backup"),
                gamePort=42051, consoleSocketPort=42052, logDir=str(t/"logs"))
    # Explicit local synthetic configurations, no real updater config or server data.
    main_cfg=dict(cfg0,serverRole="main",serverScriptsPath=str(main/"config/scripts"))
    sub_cfg=dict(cfg0,serverRole="sub",serverScriptsPath=str(sub/"config/scripts"))
    legacy_cfg=dict(cfg0,branch="mdc-do",serverScriptsPath=str(sub/"config/scripts"))
    independent=dict(cfg0,serverRole="sub",statsWebPath=str(t/"web"))
    email_target=t/"email-target"
    email_target.mkdir()
    email_independent=dict(cfg0,serverRole="main",emailServicePath=str(email_target),
                           backupPath=str(t/"email-backup"),restartEmailServiceAfterUpdate=False)
    unknown=dict(cfg0,statsWebPath=str(t/"web"))
    for n,cfg in [("main",main_cfg),("sub",sub_cfg),("legacy",legacy_cfg),("independent",independent),("email-independent",email_independent),("unknown",unknown)]:
        (t/(n+".json")).write_text(json.dumps(cfg),encoding="utf-8")
    launcher=ROOT/"tools/server-launchers/start-server.ps1"
    shutil.copyfile(launcher,sub/"start-server.ps1")
    ps=shutil.which("pwsh") or shutil.which("powershell.exe")
    if not ps:
        raise RuntimeError("Windows PowerShell required")
    test_ps=t/"helpers.ps1"
    test_ps.write_text(r"""
param([string]$Root,[string]$Tmp)
$ErrorActionPreference='Stop'
. (Join-Path $Root 'updater\UpdateCommon.ps1')
function Assert-True($Ok,$Label) { if (-not $Ok) { throw ('FAIL '+$Label) }; Write-Output ('PASS '+$Label) }
function Assert-Refused([scriptblock]$Action,$Label) { $refused=$false; try { & $Action | Out-Null } catch { $refused=$true }; Assert-True $refused $Label }
$up=Join-Path $Root 'updater'
$main=Get-EffectiveConfig -UpdaterDir $up -Cli @{Config=(Join-Path $Tmp 'main.json');ExpectedRole='main'}
$sub=Get-EffectiveConfig -UpdaterDir $up -Cli @{Config=(Join-Path $Tmp 'sub.json');ExpectedRole='sub'}
$legacy=Get-EffectiveConfig -UpdaterDir $up -Cli @{Config=(Join-Path $Tmp 'legacy.json');ExpectedRole='sub'}
Assert-True ($main.ServerRole -ceq 'main' -and $main.Branch -ceq 'main') 'main config role'
Assert-True ($sub.ServerRole -ceq 'sub' -and $sub.Branch -ceq 'main') 'sub config role'
Assert-True ($legacy.ServerRole -ceq 'sub' -and $legacy.Branch -ceq 'main') 'legacy role mapping'
Assert-Refused { Get-EffectiveConfig -UpdaterDir $up -Cli @{Config=(Join-Path $Tmp 'main.json');ExpectedRole='sub'} } 'wrong shortcut rejected'
$web=Get-EffectiveConfig -UpdaterDir $up -Cli @{Config=(Join-Path $Tmp 'independent.json')} -Kind web
Assert-True ($web.ServerRole -ceq 'sub' -and -not $web.ServerScriptsPath) 'independent web role'
$email=Get-EffectiveConfig -UpdaterDir $up -Cli @{Config=(Join-Path $Tmp 'email-independent.json')} -Kind email
Assert-True ($email.ServerRole -ceq 'main' -and -not $email.ServerScriptsPath) 'independent email role'
Assert-Refused { Get-EffectiveConfig -UpdaterDir $up -Cli @{Config=(Join-Path $Tmp 'email-independent.json')} } 'independent email default kind rejected'
Assert-Refused { Get-EffectiveConfig -UpdaterDir $up -Cli @{Config=(Join-Path $Tmp 'unknown.json')} -Kind web } 'unknown standalone role rejected'
$settings=Get-KindSettings -Config $sub -Kind plugins
$old=[pscustomobject]@{branch='mdc-do';repo=$sub.Repo;targetPath=$settings.TargetPath;kind='plugins'}
Assert-DeploymentRecordIdentity -Record $old -Config $sub -Settings $settings
Assert-True ((Get-DeploymentRecordRole -Record $old) -ceq 'sub') 'legacy sub snapshot recognized'
$bad=[pscustomobject]@{serverRole='main';branch='main';repo=$sub.Repo;targetPath=$settings.TargetPath;kind='plugins'}
Assert-Refused { Assert-DeploymentRecordIdentity -Record $bad -Config $sub -Settings $settings } 'wrong-role snapshot rejected'
Assert-True (Test-SubserverOfflineRollback -Config $sub -Settings $settings -Previous $null) 'unversioned historical sub snapshot requires stopped server'
Assert-True (Test-SubserverOfflineRollback -Config $sub -Settings $settings -Previous $old) 'legacy sub snapshot requires stopped server'
Assert-True (Test-SubserverOfflineRollback -Config $sub -Settings $settings -Previous ([pscustomobject]@{branch='main'})) 'sub snapshot without role contract requires stopped server'
Assert-True (-not (Test-SubserverOfflineRollback -Config $sub -Settings $settings -Previous ([pscustomobject]@{branch='main';roleContract='mdt-unified-role-v1'}))) 'known sub release retains ordinary rollback safety checks'
Assert-True (-not (Test-SubserverOfflineRollback -Config $main -Settings $settings -Previous $null)) 'main retains existing rollback rules'
Assert-RoleAwareRelease -ExtractDir $Root -Config $sub
Assert-True $true 'candidate role contract accepted'
Assert-Refused { Assert-RoleAwareRelease -ExtractDir $Tmp -Config $sub } 'old artifact refused'
$backupDir=$settings.BackupRoot
New-Item -Path $backupDir -ItemType Directory -Force | Out-Null
foreach($date in @('20260101-010101','20260102-010101','20260103-010101')) {
 New-Item -Path (Join-Path $backupDir $date) -ItemType Directory -Force | Out-Null
}
$old | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $backupDir '.meta-20260101-010101.json') -Encoding UTF8
$old | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $backupDir '.meta-20260102-010101.json') -Encoding UTF8
Remove-OldBackups -BackupRoot $backupDir -Keep 1 -CurrentTimestamp '20260102-010101' -Config $sub -Settings $settings
Assert-True (-not (Test-Path (Join-Path $backupDir '20260101-010101'))) 'owned old backup pruned'
Assert-True (Test-Path (Join-Path $backupDir '20260103-010101')) 'unknown backup preserved'
# Remove synthetic known backup root from use for unrelated wrapper fixtures.
""",encoding="utf-8-sig")
    result=subprocess.run([ps,"-NoProfile","-File",str(test_ps),str(ROOT),str(t)],capture_output=True)
    output=result.stdout.decode("utf-8",errors="replace")
    print(output)
    if result.returncode:
        raise RuntimeError(result.stderr.decode("utf-8",errors="replace"))
    check("PowerShell helper matrix finished",result.returncode==0)
    # Test actual entry point on two synthetic local artifacts. The comment is
    # only an isolated fixture commit identifier; no claimed release or remote write.
    def archive(path, valid, prefix="", ambiguous=False):
        with zipfile.ZipFile(path,"w") as z:
            z.comment=b"1"*40
            if ambiguous:
                z.writestr("other/readme", "ambiguous fixture")
            for i in range(101):
                z.writestr(prefix+"scripts/test/script%d.kts"%i,"// fixture\n")
            for p in ["scripts/wayzer/vote.lib.kt","scripts/coreLibrary/lib/CommandApi.kt"]:
                z.writestr(prefix+p,"// fixture\n")
            if valid:
                for n in ["updater/deployment-role-contract.json","scripts/coreLibrary/lib/MdtDeploymentRole.kt","tools/server-launchers/start-server.ps1"]:
                    z.write(ROOT/n,prefix+n)
    good=t/"good.zip"; oldzip=t/"old.zip"; archive(good,True);archive(oldzip,False)
    # New backup root ensures the helper regression cannot contaminate previews.
    sub_cfg["backupPath"]=str(t/"preview-backup")
    (t/"sub.json").write_text(json.dumps(sub_cfg),encoding="utf-8")
    entry=ROOT/"updater/update-subserver.ps1"
    def preview(z):
        rr=subprocess.run([ps,"-NoProfile","-File",str(entry),"-Config",str(t/"sub.json"),"-SourceZip",str(z),"-DryRun","-NoAssets","-NoHotReload"],capture_output=True)
        return rr
    result=preview(oldzip)
    check("real entrypoint refuses unsupported local release",result.returncode==2)
    result=preview(good)
    if result.returncode!=0:
        print(result.stdout.decode("utf-8",errors="replace"))
        print(result.stderr.decode("utf-8",errors="replace"))
    check("real entrypoint role-aware local DryRun",result.returncode==0)
    wrapped=t/"wrapped.zip"; archive(wrapped, True, "release/")
    ambiguous=t/"ambiguous.zip"; archive(ambiguous, True, "release/", ambiguous=True)
    check("real entrypoint accepts single archive prefix",preview(wrapped).returncode==0)
    check("ambiguous archive prefix refused",preview(ambiguous).returncode==2)
    check("target sentinel unchanged",(sub/"config/scripts/data/local-sentinel").read_text()=="preserve")
    check("DryRun did not place fixture scripts",not (sub/"config/scripts/test").exists())
    (sub/"start-server.ps1").write_text("# old launcher fixture\n",encoding="utf-8")
    check("real entrypoint requires matching installed launcher",preview(good).returncode==2)
    def decode_ps(data):
        try:
            return data.decode("utf-8")
        except UnicodeDecodeError:
            return data.decode("gb18030", errors="replace")
    email_zip = t / "email.zip"
    with zipfile.ZipFile(email_zip, "w") as z:
        z.comment = b"1" * 40
        for name in ("server.ps1", "Send-Email.ps1", "start-email-service.bat", "config.example.json", "README.md"):
            z.writestr("email-service/" + name, "# fixture\n")
    email_cfg_path = str(t / "email-independent.json")
    for label, script, extra in (
        ("standalone email entrypoint restart config", ROOT / "updater/update-email-service.ps1", []),
        ("mainserver email-only entrypoint restart config", ROOT / "updater/update-mainserver.ps1", ["-NoScripts", "-NoAssets", "-Force"]),
    ):
        rr = subprocess.run([ps, "-NoProfile", "-File", str(script), "-Config", email_cfg_path, "-SourceZip", str(email_zip)] + extra, capture_output=True)
        out = decode_ps(rr.stdout)
        err = decode_ps(rr.stderr)
        ok = (rr.returncode == 0 and "restartEmailServiceAfterUpdate=false" in out
              and "REFUSED" not in out and "请手动重启 email-service" not in out)
        if not ok:
            print(out)
            print(err)
        check(label, ok)
    exec_fn = INTEGRATE["execute_missing"]
    exec_globals = exec_fn.__globals__
    orig_subprocess = exec_globals["subprocess"]
    orig_record_verify = exec_globals["record_verify"]
    captured_cmds = []
    class FakeProc:
        returncode = 0
    class FakeSubprocess:
        stderr = subprocess.stderr if hasattr(subprocess, "stderr") else None
        @staticmethod
        def run(cmd, cwd=None, stdout=None):
            captured_cmds.append(list(cmd))
            return FakeProc()
    def fake_record_verify(cache, path, tip):
        role = "main" if "@main" in path.name else "sub"
        return dict(covers=["check", INTEGRATE["COLD"]], fingerprint=dict(serverRole=role))
    try:
        exec_globals["subprocess"] = FakeSubprocess
        exec_globals["record_verify"] = fake_record_verify
        fake_report = dict(
            pendingChecks=["check", f"{INTEGRATE['COLD']}@main", f"{INTEGRATE['COLD']}@sub"],
            candidateCommit="1" * 40,
            baseCommit="0" * 40,
            roleEndpoints={"main": {"socketPort": 6859, "gamePort": 6567}, "sub": {"socketPort": 6860, "gamePort": 6568}},
            executed={},
        )
        exec_fn(fake_report, {}, ROOT, {"main": main, "sub": sub})
    finally:
        exec_globals["subprocess"] = orig_subprocess
        exec_globals["record_verify"] = orig_record_verify
    check("execute_missing runs both role verify commands", len(captured_cmds) == 2)
    check("execute_missing runs check on first role only",
          "--skip-check" not in captured_cmds[0] and "--skip-check" in captured_cmds[1])
    check("execute_missing clears pendingChecks and incomplete flag",
          fake_report["pendingChecks"] == [] and not fake_report["incompleteRoleValidation"])
print("PASS all",passed,"checks (including PowerShell helper matrix)")
