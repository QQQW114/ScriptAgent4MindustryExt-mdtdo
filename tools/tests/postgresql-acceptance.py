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
            with self.subTest(ok=ok):
                self.assertIs(dev.postgresql_provider_ready(log), ok)

    def test_cold_cache(self):
        fp = dict(osFamily="linux", java="21", serverJar="test", scriptAgentJar="test", database="PostgreSQL")
        proof = dict(scriptsContentMatch=True, worktreeScriptsDigest="tree", serverScriptsDigest="tree")
        for backend, metrics, want in [("PostgreSQL", {}, False), ("H2", {}, False),
                                        ("H2", {"postgresqlProviderReady": True}, False),
                                        ("PostgreSQL", {"postgresqlProviderReady": True}, True)]:
            env = dict(fp, database=backend)
            for check in (integrate.COLD, integrate.CLEAR):
                rec = dict(dirty=False, result="PASS", treeSha="tree", scope="cold+clearCache",
                           covers=[integrate.COLD, integrate.CLEAR], metrics=metrics,
                           scriptsVerification=proof, fingerprint=env)
                self.assertIs(integrate.lookup([rec], check, "tree", env)["reused"], want)

    def test_import_rejects_old_or_non_pg_evidence(self):
        commit = integrate.commit("HEAD")
        tree = integrate.git("rev-parse", "HEAD^{tree}")
        caps = dict(hostOs="linux", productionTargetOs="windows", windowsOnlyCapabilities=["windows"],
                    crossPlatformCapabilities=["cold"])
        env = dict(osFamily="linux", runtime="python", java="21", serverJar="fixture-B513",
                   scriptAgentJar="fixture-sa")
        metrics = dict(scriptsErrors=0, scriptDiagParsed=True, scriptDiagFailed=0, rootCommands=1,
                       listFailedVerified=True, listFailedCount=0, staticCheckRuns=0)
        proof = dict(scriptsContentMatch=True, worktreeScriptsDigest="equal", serverScriptsDigest="equal")
        data = dict(schemaVersion=1, result="PASS", action="verify", scope="cold",
                    git=dict(headCommit=commit, treeSha=tree, dirty=False),
                    scriptsVerification=proof, platformCapabilities=caps, finishedAt="test", untested=[])
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp, "record.json")
            for backend, ready, ok in [("H2", True, False), ("PostgreSQL", None, False),
                                       ("unknown", True, False), ("PostgreSQL", True, True)]:
                data.update(environment=dict(env, database=backend), metrics=dict(metrics))
                if ready is not None:
                    data["metrics"]["postgresqlProviderReady"] = ready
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
            cmds = [[sys.executable, "-B", str(ROOT / "tools/mdt-dev.py"), "verify",
                     "--server-dir", str(srv), "--summary-json", str(summary)]]
            shell = shutil.which("pwsh") or shutil.which("powershell")
            if shell:
                cmds.append([shell, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
                             str(ROOT / "tools/mdt-dev.ps1"), "verify", "-ServerDir", str(srv),
                             "-SummaryJson", str(summary)])
            for cmd in cmds:
                with self.subTest(tool=cmd[0]):
                    summary.unlink(missing_ok=True)
                    proc = subprocess.run(cmd, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                          env={**os.environ, "PYTHONIOENCODING": "utf-8"}, timeout=45)
                    self.assertNotEqual(proc.returncode, 0)
                    result = json.loads(summary.read_text(encoding="utf-8-sig"))
                    self.assertEqual(result["result"], "FAIL")
                    self.assertIn("PostgreSQL", result["failure"]["firstError"])
                    self.assertEqual([x.name for x in srv.iterdir()], ["server.properties"])


if __name__ == "__main__":
    unittest.main()
