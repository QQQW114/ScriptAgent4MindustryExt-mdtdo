"""Regression for formal PostgreSQL evidence. Uses only temporary text fixtures; starts no database/server."""
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


def module(name):
    spec = importlib.util.spec_from_file_location(name, ROOT / "tools" / (name + ".py"))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


dev = module("mdt-dev")
integrate = module("mdt-integrate")
POOL = "[数据库] 连接池已建立(PostgreSQL): "
READY = "[数据库] SA 3.4 Database Provider 已注册"


class PostgreSQLAcceptance(unittest.TestCase):
    def test_target_config(self):
        with tempfile.TemporaryDirectory() as tmp:
            f = Path(tmp, "config/scripts/data/config.conf")
            f.parent.mkdir(parents=True)
            self.assertFalse(dev.target_has_postgresql_url(tmp))
            for value, ok in [
                ('"coreLibrary/DBConnector" {\n url = "jdbc:postgresql://127.0.0.1/fixture"\n}', True),
                ('"coreLibrary/DBConnector.url" = "jdbc:postgresql://127.0.0.1/fixture"', True),
                ('driver = "org.postgresql.Driver"', False),
                ('# url="jdbc:postgresql:fixture"\n// url="jdbc:postgresql:fixture"', False),
                ('url = "jdbc:h2:mem:fixture"', False),
            ]:
                with self.subTest(value=value):
                    f.write_text(value, encoding="utf-8")
                    self.assertIs(dev.target_has_postgresql_url(tmp), ok)

    def test_runtime_observation(self):
        for log, ok in [
            ("", False), (POOL, False), (READY + "\n" + POOL, False),
            (POOL.replace("PostgreSQL", "H2") + "\n" + READY, False),
            (POOL + "fixture\n" + READY, True),
            (POOL + "fixture\n" + READY + "\n" + POOL.replace("PostgreSQL", "JDBC"), False),
        ]:
            with self.subTest(backend="PostgreSQL", ok=ok):
                self.assertIs(dev.postgresql_provider_ready(log), ok)
        h2_pool = POOL.replace("PostgreSQL", "H2")
        for log, ok in [
            ("", False), (h2_pool, False), (READY + "\n" + h2_pool, False),
            (POOL + "fixture\n" + READY, False),
            (h2_pool + "fixture\n" + READY, True),
        ]:
            with self.subTest(backend="H2", ok=ok):
                self.assertIs(dev.database_provider_ready(log, "H2"), ok)

    def test_cold_cache(self):
        fp = dict(osFamily="linux", java="21", serverJar="test", scriptAgentJar="test", database="PostgreSQL",
                  serverRole="main", serverDir="fixture-main")
        proof = dict(scriptsContentMatch=True, worktreeScriptsDigest="tree", serverScriptsDigest="tree")
        h2_ok = {"postgresqlProviderReady": False, "h2FallbackUsed": True, "databaseProviderReady": True}
        cases = [
            ("PostgreSQL", "PostgreSQL", {}, False),
            ("PostgreSQL", "PostgreSQL", {"postgresqlProviderReady": True}, True),
            ("H2", "PostgreSQL", {}, False),
            ("H2", "PostgreSQL", {"postgresqlProviderReady": True}, False),
            ("H2", "PostgreSQL", h2_ok, False),
            ("H2", "H2", {}, False),
            ("H2", "H2", {"postgresqlProviderReady": True}, False),
            ("H2", "H2", {"h2FallbackUsed": True, "databaseProviderReady": False}, False),
            ("H2", "H2", h2_ok, True),
        ]
        for rec_db, target_db, metrics, want in cases:
            rec_env = dict(fp, database=rec_db)
            target_env = dict(fp, database=target_db)
            for check in (integrate.COLD, integrate.CLEAR):
                rec = dict(dirty=False, result="PASS", treeSha="tree", scope="cold+clearCache",
                           covers=[integrate.COLD, integrate.CLEAR],
                           metrics=dict(metrics, expectedServerRole="main", observedServerRole="main", serverRoleVerified=True),
                           scriptsVerification=proof, fingerprint=rec_env)
                self.assertIs(integrate.lookup([rec], check, "tree", target_env)["reused"], want)

    def test_import_rejects_old_or_non_pg_evidence(self):
        commit = integrate.commit("HEAD")
        tree = integrate.git("rev-parse", "HEAD^{tree}")
        caps = dict(hostOs="linux", productionTargetOs="windows", windowsOnlyCapabilities=["windows"],
                    crossPlatformCapabilities=["cold"])
        env = dict(osFamily="linux", runtime="python", java="21", serverJar="fixture-B513",
                   scriptAgentJar="fixture-sa", serverRole="main", serverDir="fixture-main")
        metrics = dict(scriptsErrors=0, scriptDiagParsed=True, scriptDiagFailed=0, rootCommands=1,
                       listFailedVerified=True, listFailedCount=0, staticCheckRuns=0,
                       expectedServerRole="main", observedServerRole="main", serverRoleVerified=True)
        proof = dict(scriptsContentMatch=True, worktreeScriptsDigest="equal", serverScriptsDigest="equal")
        data = dict(schemaVersion=1, result="PASS", action="verify", scope="cold",
                    git=dict(headCommit=commit, treeSha=tree, dirty=False),
                    scriptsVerification=proof, platformCapabilities=caps, finishedAt="test", untested=[])
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp, "record.json")
            for backend, extra_metrics, ok in [
                ("H2", {"postgresqlProviderReady": True}, False),
                ("H2", {}, False),
                ("H2", {"h2FallbackUsed": True, "databaseProviderReady": False, "postgresqlProviderReady": False}, False),
                ("H2", {"h2FallbackUsed": True, "databaseProviderReady": True, "postgresqlProviderReady": False}, True),
                ("PostgreSQL", {}, False),
                ("unknown", {"postgresqlProviderReady": True}, False),
                ("PostgreSQL", {"postgresqlProviderReady": True}, True),
            ]:
                data.update(environment=dict(env, database=backend), metrics={**metrics, **extra_metrics})
                src.write_text(json.dumps(data))
                if ok:
                    self.assertIn(integrate.COLD, integrate.record_verify(Path(tmp, "cache"), src)["covers"])
                else:
                    with self.assertRaises(ValueError):
                        integrate.record_verify(Path(tmp, "cache"), src)

    def test_entrypoint_rejects_missing_pg_config_before_launch(self):
        with tempfile.TemporaryDirectory() as tmp:
            srv = Path(tmp) / "test-server"
            srv.mkdir()
            (srv / "server.properties").write_text("environment=test\n", encoding="utf-8")
            summary = Path(tmp) / "result.json"
            cmds = [
                ([sys.executable, "-B", str(ROOT / "tools/mdt-dev.py"), "verify",
                  "--server-dir", str(srv), "--summary-json", str(summary)], "--allow-h2-fallback"),
            ]
            shell = shutil.which("pwsh") or shutil.which("powershell")
            if shell:
                cmds.append(([shell, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
                              str(ROOT / "tools/mdt-dev.ps1"), "verify", "-ServerDir", str(srv),
                              "-SummaryJson", str(summary)], "-AllowH2Fallback"))
            for cmd, fallback_flag in cmds:
                with self.subTest(tool=cmd[0]):
                    summary.unlink(missing_ok=True)
                    proc = subprocess.run(cmd, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                          env={**os.environ, "PYTHONIOENCODING": "utf-8"}, timeout=45)
                    self.assertNotEqual(proc.returncode, 0)
                    result = json.loads(summary.read_text(encoding="utf-8-sig"))
                    self.assertEqual(result["result"], "FAIL")
                    self.assertIn("PostgreSQL", result["failure"]["firstError"])
                    self.assertIn(fallback_flag, result["failure"]["firstError"])
                    self.assertEqual([x.name for x in srv.iterdir()], ["server.properties"])


if __name__ == "__main__":
    unittest.main()
