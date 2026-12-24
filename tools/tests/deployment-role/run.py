"""Synthetic deployment-role launcher regression. Never starts a Java server."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[3]
LAUNCHERS = ROOT / "tools" / "server-launchers"
CASES = [
    ("default-main", "", "", "main"),
    ("explicit-main", "mdt.server.role=main\n", "", "main"),
    ("explicit-sub", "mdt.server.role=sub\n", "", "sub"),
    ("invalid", "mdt.server.role=unknown\n", "", None),
    ("empty", "mdt.server.role=\n", "", None),
    ("blank", "mdt.server.role=  \n", "", None),
    ("duplicate", "mdt.server.role=main\nmdt.server.role=main\n", "", None),
    ("noncanonical", "MDT.SERVER.ROLE=main\n", "", None),
    ("duplicate-option", "mdt.server.role=main\n", "javaOptions=-Dmdt.server.role=main\n", None),
    ("duplicate-alias-option", "mdt.server.role=main\n", "javaOptions=-Xmx128m\njavaOpts=-Dmdt.server.role=main\n", None),
    ("duplicate-env", "mdt.server.role=main\n", "__TEST_JVM_ENV__", None),
]

def launchers():
    pwsh = shutil.which("pwsh") or shutil.which("powershell")
    bash = shutil.which("bash")
    if os.name == "nt" and not bash:
        git_bash = Path(os.environ.get("ProgramFiles", r"C:\\Program Files")) / "Git" / "bin" / "bash.exe"
        if git_bash.is_file():
            bash = str(git_bash)
    if pwsh:
        yield "PowerShell", "start-server.ps1", [pwsh, "-NoProfile", "-File", "start-server.ps1", "-DryRun"]
    if bash:
        yield "Bash", "start-server.sh", [bash, "./start-server.sh", "--dry-run"]

def main():
    available = list(launchers())
    if not available:
        raise RuntimeError("No supported launcher shell available")
    env_base = {k: v for k, v in os.environ.items() if k not in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")}
    for label, filename, command in available:
        for case, props, options, expected in CASES:
            with tempfile.TemporaryDirectory(prefix="mdt-role-regression-") as folder:
                test_dir = Path(folder)
                shutil.copyfile(LAUNCHERS / filename, test_dir / filename)
                (test_dir / "server-dry-run.jar").touch()
                config = "jar=server-dry-run.jar\njava=java\nhostOnStart=false\nsocketInput=false\nautoRestartOnCrash=false\n"
                if options == "__TEST_JVM_ENV__":
                    env = dict(env_base, JAVA_TOOL_OPTIONS="-Dmdt.server.role=main")
                else:
                    env = dict(env_base)
                    config += options
                (test_dir / "server.properties").write_text(config + props, encoding="utf-8")
                result = subprocess.run(command, cwd=test_dir, env=env,
                                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                        text=True, encoding="utf-8", errors="replace", timeout=30)
                output = result.stdout
                if expected is None:
                    assert result.returncode != 0 and "mdt.server.role" in output and "[DryRun] Java was not started." not in output, (label, case)
                else:
                    assert result.returncode == 0 and "[DryRun] Java was not started." in output, (label, case)
                    assert output.count(f"-Dmdt.server.role={expected}") == 1, (label, case)
                print(f"{label} {case}: PASS")
    print(f"{len(available) * len(CASES)} synthetic cases passed; no JVM launched")

if __name__ == "__main__":
    main()
