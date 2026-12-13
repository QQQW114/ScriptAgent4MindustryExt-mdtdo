#!/usr/bin/env python3
"""
MDT DO 跨平台标准化开发调试与验收工具（Windows / macOS / Linux，纯 Python 标准库）。

与 tools/mdt-dev.ps1 共享完全一致的协议：
  - 目录占用锁：<ServerDir>/.mdt-dev-lock.json（原子排他创建 + 死锁清理 + 跨工作树/跨工具互操作）
  - 托管进程记录：<ServerDir>/.mdt-dev-server.pid
  - 验收摘要 JSON：schemaVersion = 1（含受测版本、OS/runtime/Java/JAR/DB、Windows 专属能力清单与诚实未测项）
"""

from __future__ import annotations

import argparse
import ctypes
import datetime
import json
import os
import platform
import re
import shutil
import signal
import socket
import subprocess
import sys
import time
import uuid
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

if hasattr(sys.stdout, "reconfigure"):
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass
if hasattr(sys.stderr, "reconfigure"):
    try:
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

TOOL_DIR = Path(__file__).resolve().parent
REPO_ROOT = TOOL_DIR.parent
LEGACY_PID_FILE = TOOL_DIR / ".dev-server.pid"
LOCAL_CONFIG_PATH = TOOL_DIR / "dev-local.json"

WINDOWS_ONLY_CAPABILITIES = [
    "smoke-web (stats-web/server/*.ps1 Windows HttpListener)",
    "smoke-email (email-service/server.ps1 Windows HttpListener)",
    "updater/*.ps1 (Windows production auto-updater)",
    "wayzer/reGrief/trafficMonitor.kts (Windows netstat -e bandwidth sampling)",
]

CROSS_PLATFORM_CAPABILITIES = [
    "check (static checks & subserver-diff path verification)",
    "start/stop/status/cmd/reload/verify (Java + MindustryX + ScriptAgent server)",
    "diff-subserver / sync-subserver (tools/subserver-diff.py)",
    "menu-preview (Node.js offline/live menu render)",
]


def detect_repo_layout() -> Tuple[str, Path, Optional[Path]]:
    ws_scripts = REPO_ROOT / "mdtserver" / "config" / "scripts"
    if ws_scripts.is_dir():
        return "mdtdo-workspace", ws_scripts.resolve(), (REPO_ROOT / "mdtserver").resolve()
    plugin_scripts = REPO_ROOT / "scripts"
    if plugin_scripts.is_dir():
        return "plugin-repo", plugin_scripts.resolve(), None
    raise RuntimeError(f"未识别到脚本目录（期望 ../mdtserver/config/scripts 或 ../scripts），当前根路径: {REPO_ROOT}")


REPO_LAYOUT, SCRIPTS_SOURCE_DIR, DEFAULT_SERVER_DIR = detect_repo_layout()


def load_local_config() -> Dict[str, Any]:
    if not LOCAL_CONFIG_PATH.is_file():
        return {}
    try:
        return json.loads(LOCAL_CONFIG_PATH.read_text(encoding="utf-8-sig"))
    except Exception as exc:
        print(f"[WARN] 读取 tools/dev-local.json 失败：{exc}", file=sys.stderr)
        return {}


def get_os_family() -> str:
    if os.name == "nt" or sys.platform.startswith("win"):
        return "windows"
    if sys.platform == "darwin":
        return "macos"
    return "linux"


def get_os_version_string() -> str:
    fam = get_os_family()
    if fam == "windows":
        ver = platform.version().strip()
        parts = ver.split(".")
        if len(parts) == 3:
            ver = ver + ".0"
        return f"Microsoft Windows NT {ver}"
    if fam == "macos":
        mac_ver = platform.mac_ver()[0] or platform.release()
        return f"macOS {mac_ver} ({platform.machine()})"
    return f"Linux {platform.release()} ({platform.machine()})"


def now_local_iso() -> str:
    return datetime.datetime.now().astimezone().isoformat(timespec="seconds")


def normalize_path_key(path_text: str) -> str:
    if not path_text:
        return ""
    try:
        full = os.path.abspath(path_text)
    except Exception:
        full = path_text
    full = full.rstrip("\\/")
    if get_os_family() == "windows":
        return full.lower()
    try:
        return os.path.realpath(full).rstrip("/")
    except Exception:
        return full


def read_json_file_safe(path: Path) -> Optional[Dict[str, Any]]:
    if not path or not path.is_file():
        return None
    try:
        raw = path.read_text(encoding="utf-8-sig").strip()
        if not raw:
            return None
        data = json.loads(raw)
        return data if isinstance(data, dict) else None
    except Exception:
        return None


def is_process_alive(pid: int) -> bool:
    if pid <= 0:
        return False
    if get_os_family() == "windows":
        PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
        STILL_ACTIVE = 259
        ERROR_ACCESS_DENIED = 5
        kernel32 = ctypes.windll.kernel32
        handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, int(pid))
        if not handle:
            err = ctypes.get_last_error()
            if err == 0:
                err = kernel32.GetLastError()
            return err == ERROR_ACCESS_DENIED
        try:
            exit_code = ctypes.c_ulong(0)
            if kernel32.GetExitCodeProcess(handle, ctypes.byref(exit_code)):
                return int(exit_code.value) == STILL_ACTIVE
            return False
        finally:
            kernel32.CloseHandle(handle)
    try:
        os.kill(pid, 0)
        return True
    except PermissionError:
        return True
    except ProcessLookupError:
        return False
    except OSError:
        return False


def terminate_process(pid: int) -> None:
    if pid <= 0 or not is_process_alive(pid):
        return
    if get_os_family() == "windows":
        try:
            subprocess.run(
                ["taskkill", "/PID", str(pid), "/F"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                check=False,
                timeout=10,
            )
            return
        except Exception:
            pass
        try:
            PROCESS_TERMINATE = 0x0001
            kernel32 = ctypes.windll.kernel32
            handle = kernel32.OpenProcess(PROCESS_TERMINATE, False, int(pid))
            if handle:
                try:
                    kernel32.TerminateProcess(handle, 1)
                finally:
                    kernel32.CloseHandle(handle)
        except Exception:
            pass
    else:
        try:
            os.kill(pid, signal.SIGTERM)
        except ProcessLookupError:
            return
        except Exception:
            return
        deadline = time.time() + 4.0
        while time.time() < deadline:
            if not is_process_alive(pid):
                return
            time.sleep(0.15)
        try:
            os.kill(pid, signal.SIGKILL)
        except Exception:
            pass


def run_git_capture(git_args: Sequence[str], cwd: Path = REPO_ROOT) -> Tuple[int, List[str]]:
    git_exe = shutil.which("git")
    if not git_exe:
        return -1, []
    try:
        cp = subprocess.run(
            [git_exe, "-c", "core.quotepath=false", "-C", str(cwd), *git_args],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
        return cp.returncode, cp.stdout.splitlines()
    except Exception:
        return -1, []


def get_git_context() -> Dict[str, Any]:
    ctx: Dict[str, Any] = {
        "repoRoot": str(REPO_ROOT),
        "repoLayout": REPO_LAYOUT,
        "branch": "",
        "headCommit": "",
        "headShort": "",
        "treeSha": "",
        "dirty": False,
        "dirtyCount": 0,
    }
    if not (REPO_ROOT / ".git").exists():
        return ctx
    code, lines = run_git_capture(["rev-parse", "--abbrev-ref", "HEAD"])
    if code == 0 and lines:
        ctx["branch"] = lines[0].strip()
    code, lines = run_git_capture(["rev-parse", "HEAD"])
    if code == 0 and lines:
        sha = lines[0].strip()
        ctx["headCommit"] = sha
        ctx["headShort"] = sha[:7]
    code, lines = run_git_capture(["rev-parse", "HEAD^{tree}"])
    if code == 0 and lines:
        ctx["treeSha"] = lines[0].strip()
    code, lines = run_git_capture(["status", "--porcelain", "-uall"])
    if code == 0:
        non_empty = [ln for ln in lines if ln.strip()]
        ctx["dirtyCount"] = len(non_empty)
        ctx["dirty"] = len(non_empty) > 0
    return ctx


def read_server_properties(target_server_dir: Optional[str]) -> Dict[str, str]:
    props: Dict[str, str] = {}
    if not target_server_dir:
        return props
    prop_path = Path(target_server_dir) / "server.properties"
    if not prop_path.is_file():
        return props
    try:
        for raw_line in prop_path.read_text(encoding="utf-8-sig", errors="replace").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("#") or line.startswith(";"):
                continue
            eq = line.find("=")
            if eq <= 0:
                continue
            k = line[:eq].strip()
            v = line[eq + 1 :].strip()
            if k:
                props[k] = v
    except Exception:
        pass
    return props


def get_server_prop_value(props: Dict[str, str], names: Sequence[str], default: str = "") -> str:
    for name in names:
        val = props.get(name, "")
        if val and val.strip():
            return val.strip()
    return default


def get_server_jar_name(target_server_dir: Optional[str], props: Dict[str, str], jar_override: str = "") -> str:
    if jar_override and jar_override.strip():
        return Path(jar_override.strip()).name
    if not target_server_dir or not Path(target_server_dir).is_dir():
        return "N/A"
    cfg_jar = get_server_prop_value(props, ["jar", "serverJar"], "")
    if cfg_jar:
        return Path(cfg_jar).name
    jars = sorted(
        (p for p in Path(target_server_dir).glob("server-*.jar") if p.is_file()),
        key=lambda p: p.stat().st_mtime,
        reverse=True,
    )
    if jars:
        return jars[0].name
    return "N/A"


def get_script_agent_jar_name(target_server_dir: Optional[str]) -> str:
    if not target_server_dir:
        return "N/A"
    mods_dir = Path(target_server_dir) / "config" / "mods"
    if not mods_dir.is_dir():
        return "N/A"
    jars = sorted(
        (p for p in mods_dir.glob("ScriptAgent*.jar") if p.is_file()),
        key=lambda p: p.stat().st_mtime,
        reverse=True,
    )
    return jars[0].name if jars else "N/A"


def get_server_database_type(target_server_dir: Optional[str], local_cfg: Optional[Dict[str, Any]] = None) -> str:
    candidates: List[Path] = []
    if target_server_dir:
        candidates.append(Path(target_server_dir) / "config" / "scripts" / "data" / "config.conf")
    candidates.append(SCRIPTS_SOURCE_DIR / "data" / "config.conf")

    for cf in candidates:
        if not cf.is_file():
            continue
        try:
            for raw_line in cf.read_text(encoding="utf-8-sig", errors="replace").splitlines():
                t = raw_line.strip()
                if not t or t.startswith("#") or t.startswith("//"):
                    continue
                if re.search(r"(org\.postgresql\.Driver|jdbc:postgresql:)", t, re.IGNORECASE):
                    return "PostgreSQL"
            return "H2"
        except Exception:
            pass
    if local_cfg and str(local_cfg.get("databaseType", "")).strip():
        return str(local_cfg["databaseType"]).strip()
    if target_server_dir:
        return "H2"
    return "N/A"


def get_java_version_summary(props: Dict[str, str]) -> str:
    java_exe = get_server_prop_value(props, ["java", "javaExe"], "java")
    try:
        cp = subprocess.run(
            [java_exe, "-version"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=5,
            check=False,
        )
        combined = cp.stderr.strip() or cp.stdout.strip()
        for line in combined.splitlines():
            if line.strip():
                return line.strip()
    except Exception:
        pass
    return "unknown"


def get_platform_capabilities() -> Dict[str, Any]:
    return {
        "hostOs": get_os_family(),
        "productionTargetOs": "windows",
        "windowsOnlyCapabilities": list(WINDOWS_ONLY_CAPABILITIES),
        "crossPlatformCapabilities": list(CROSS_PLATFORM_CAPABILITIES),
    }


def clean_text_no_ansi(text: Optional[str]) -> str:
    if not text:
        return ""
    no_ansi = re.sub(r"\x1B\[[0-?]*[ -/]*[@-~]", "", text)
    return re.sub(r"\[[a-zA-Z0-9_#]+\]", "", no_ansi)


def filter_list_failed_output(raw_text: str) -> str:
    clean = clean_text_no_ansi(raw_text)
    if not clean.strip():
        return ""
    kept: List[str] = []
    for raw_line in clean.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if re.search(r"(加载地图脚本完成:|卸载地图脚本完成:|已热注册/刷新 \d+ 个服务器小音效资产|自动存档|Opened a server on port)", line):
            continue
        if re.match(r"^(强制换图为MapInfo\(|Autosaving\.\.\.$|Autosave completed\.$|可使用/mapcmd .+来打开地图特定指令!$)", line):
            continue
        if re.match(r"^Modifying the tech tree is not allowed \(.+\.json\)$", line):
            continue
        kept.append(line)
    return "\n".join(kept).strip()


def test_tcp_port_open(host: str, port: int, timeout_ms: int = 400) -> bool:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.settimeout(timeout_ms / 1000.0)
    try:
        sock.connect((host, port))
        return True
    except OSError:
        return False
    finally:
        try:
            sock.close()
        except Exception:
            pass


def test_udp_or_tcp_port_listening(port: int) -> bool:
    fam = get_os_family()
    try:
        if fam == "windows":
            cp = subprocess.run(
                ["netstat", "-ano"],
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=5,
                check=False,
            )
            pat = re.compile(rf"[:\]]{port}\s+")
            for line in cp.stdout.splitlines():
                if pat.search(line) and (re.search(r"\bLISTENING\b", line) or re.match(r"^\s*UDP\b", line)):
                    return True
            return False
        if shutil.which("lsof"):
            cp = subprocess.run(
                ["lsof", "-nP", f"-i:{port}"],
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=5,
                check=False,
            )
            lines = [ln for ln in cp.stdout.splitlines() if ln.strip()]
            return len(lines) > 1
        if shutil.which("ss"):
            cp = subprocess.run(
                ["ss", "-lntu"],
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=5,
                check=False,
            )
            pat = re.compile(rf"[:\]]{port}\s+")
            return any(pat.search(ln) for ln in cp.stdout.splitlines())
    except Exception:
        pass
    return test_tcp_port_open("127.0.0.1", port, 250)


def invoke_console_socket_command(
    cmd_text: str,
    host: str,
    port: int,
    max_wait_ms: int = 2500,
    idle_timeout_ms: int = 600,
) -> str:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.settimeout(3.0)
    try:
        try:
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass
        try:
            sock.connect((host, port))
        except OSError as exc:
            raise RuntimeError(f"连接控制台 Socket 超时或失败（{host}:{port}）: {exc}") from exc

        sock.sendall((cmd_text + "\n").encode("utf-8"))
        sock.settimeout(0.05)

        chunks: List[bytes] = []
        start = time.monotonic()
        last_data: Optional[float] = None

        while (time.monotonic() - start) * 1000.0 < max_wait_ms:
            try:
                data = sock.recv(8192)
                if data:
                    chunks.append(data)
                    last_data = time.monotonic()
                else:
                    break
            except socket.timeout:
                if last_data is not None and (time.monotonic() - last_data) * 1000.0 >= idle_timeout_ms:
                    break
            except OSError:
                break

        return b"".join(chunks).decode("utf-8", errors="replace").rstrip("\r\n")
    finally:
        try:
            sock.close()
        except Exception:
            pass


def invoke_console_socket_list_failed_verified(host: str, port: int, total_wait_ms: int = 5500) -> Dict[str, Any]:
    res: Dict[str, Any] = {
        "SaListOk": False,
        "SaListRaw": "",
        "SentinelReceived": False,
        "ScriptDiagFailed": -1,
        "ListFailedItems": [],
        "ListFailedRaw": "",
        "Error": "",
    }

    sa_list_out = ""
    for _ in range(3):
        try:
            sa_list_out = clean_text_no_ansi(
                invoke_console_socket_command("sa list", host, port, max_wait_ms=3000, idle_timeout_ms=500)
            )
            if "已加载模块" in sa_list_out:
                res["SaListOk"] = True
                res["SaListRaw"] = sa_list_out
                break
        except Exception as exc:
            res["Error"] = f"调用 sa list 失败: {exc}"
        time.sleep(0.35)

    if not res["SaListOk"]:
        if not res["Error"]:
            preview = re.sub(r"\r?\n", " | ", sa_list_out).strip()
            res["Error"] = f"sa list 未返回已加载模块列表（回显: '{preview}'）"
        return res

    for attempt in range(3):
        if attempt > 0:
            time.sleep(0.45)
        res["SentinelReceived"] = False
        res["ScriptDiagFailed"] = -1
        res["ListFailedItems"] = []
        res["ListFailedRaw"] = ""
        res["Error"] = ""

        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.settimeout(3.0)
        try:
            try:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass
            try:
                sock.connect((host, port))
            except OSError as exc:
                res["Error"] = f"连接控制台 Socket 超时（{host}:{port}）: {exc}"
                continue

            sock.sendall(b"sa listFailed\n")
            time.sleep(0.35)
            sock.sendall(b"scriptdiag failed\n")
            sock.settimeout(0.05)

            chunks: List[bytes] = []
            start = time.monotonic()
            sentinel_seen: Optional[float] = None
            last_data: Optional[float] = None

            while (time.monotonic() - start) * 1000.0 < total_wait_ms:
                try:
                    data = sock.recv(8192)
                    if data:
                        chunks.append(data)
                        last_data = time.monotonic()
                    else:
                        break
                except socket.timeout:
                    pass
                except OSError:
                    break

                cur_clean = clean_text_no_ansi(b"".join(chunks).decode("utf-8", errors="replace"))
                if sentinel_seen is None and re.search(r"失败脚本：(\d+)\s*个", cur_clean):
                    sentinel_seen = time.monotonic()
                if sentinel_seen is not None and last_data is not None and (time.monotonic() - last_data) * 1000.0 >= 400:
                    break

            all_clean = clean_text_no_ansi(b"".join(chunks).decode("utf-8", errors="replace"))
            lines = all_clean.splitlines()
            sentinel_idx = -1
            for i, line in enumerate(lines):
                m = re.search(r"失败脚本：(\d+)\s*个", line)
                if m:
                    sentinel_idx = i
                    res["SentinelReceived"] = True
                    res["ScriptDiagFailed"] = int(m.group(1))
                    break

            if not res["SentinelReceived"]:
                res["Error"] = "sa listFailed 执行完成哨兵（scriptdiag failed）未返回预期输出"
                continue

            before_sentinel = "\n".join(lines[:sentinel_idx]) if sentinel_idx > 0 else ""
            filtered = filter_list_failed_output(before_sentinel)
            res["ListFailedRaw"] = filtered
            if filtered.strip():
                items = [ln.strip() for ln in filtered.splitlines() if ln.strip()]
                res["ListFailedItems"] = items
                res["Error"] = f"sa listFailed 返回非空异常/故障脚本: {items[0]}"
            elif res["ScriptDiagFailed"] != 0:
                res["Error"] = f"scriptdiag failed 报告存在 {res['ScriptDiagFailed']} 个失败脚本"
            return res
        except Exception as exc:
            res["Error"] = f"执行 sa listFailed 校验异常: {exc}"
        finally:
            try:
                sock.close()
            except Exception:
                pass
    return res


def get_first_log_error_line(candidate_paths: Sequence[str]) -> str:
    err_re = re.compile(
        r"(ERROR|SEVERE|Exception\b|Error\b|Unresolved reference|编译.*失败|加载失败|无法启用|BindException|StackOverflowError|OutOfMemoryError|\[E\])",
        re.IGNORECASE,
    )
    for p_str in candidate_paths:
        if not p_str:
            continue
        p = Path(p_str)
        if not p.is_file():
            continue
        try:
            with p.open("r", encoding="utf-8", errors="replace") as fh:
                for raw in fh:
                    clean = clean_text_no_ansi(raw).strip()
                    if clean and err_re.search(clean):
                        return clean
        except Exception:
            pass
    return ""


class MdtDevApp:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.local_cfg = load_local_config()
        self.start_time = datetime.datetime.now().astimezone()
        self.static_check_run_count = 0
        self.last_static_check_result: Optional[Dict[str, Any]] = None
        self.cached_core_lib_diff: Optional[Dict[str, Any]] = None

        self.socket_host = (
            getattr(args, "socket_host", "") or str(self.local_cfg.get("socketHost", "")).strip() or "127.0.0.1"
        )
        arg_sock_port = int(getattr(args, "socket_port", 0) or 0)
        cfg_sock_port = int(self.local_cfg.get("socketPort", 0) or 0)
        self.socket_port = arg_sock_port if arg_sock_port > 0 else (cfg_sock_port if cfg_sock_port > 0 else 6859)

        arg_game_port = int(getattr(args, "game_port", 0) or 0)
        cfg_game_port = int(self.local_cfg.get("gamePort", 0) or 0)
        self.game_port = arg_game_port if arg_game_port > 0 else (cfg_game_port if cfg_game_port > 0 else 6567)

        self.server_jar_override = (
            getattr(args, "server_jar", "") or str(self.local_cfg.get("serverJar", "")).strip() or ""
        )

    def get_effective_server_dir(self, required: bool = True) -> str:
        cand = (
            getattr(self.args, "server_dir", "")
            or os.environ.get("MDT_SERVER_DIR", "")
            or str(self.local_cfg.get("serverDir", "")).strip()
            or (str(DEFAULT_SERVER_DIR) if DEFAULT_SERVER_DIR else "")
        )
        if not cand:
            if required:
                raise RuntimeError(
                    "未指定本机测试服目录。请复制 tools/dev-local.example.json 为 tools/dev-local.json 并设置 serverDir，或传入 --server-dir <路径>。"
                )
            return ""
        p = Path(cand)
        if not p.exists():
            if required:
                raise RuntimeError(f"测试服目录不存在: {cand}")
            return str(p)
        return os.path.abspath(str(p))

    def get_environment_summary(self, target_server_dir: str = "") -> Dict[str, Any]:
        props = read_server_properties(target_server_dir) if target_server_dir else {}
        return {
            "os": get_os_version_string(),
            "osFamily": get_os_family(),
            "runtime": f"python {platform.python_version()}",
            "tool": "mdt-dev.py",
            "java": get_java_version_summary(props),
            "serverDir": target_server_dir if target_server_dir else None,
            "serverJar": get_server_jar_name(target_server_dir, props, self.server_jar_override),
            "scriptAgentJar": get_script_agent_jar_name(target_server_dir),
            "database": get_server_database_type(target_server_dir, self.local_cfg),
            "gamePort": self.game_port,
            "socketHost": self.socket_host,
            "socketPort": self.socket_port,
        }

    # ---------- Core-lib diff detection ----------
    def get_core_lib_diff_info(self, force_refresh: bool = False) -> Dict[str, Any]:
        if self.cached_core_lib_diff is not None and not force_refresh:
            return self.cached_core_lib_diff

        base_ref_arg = getattr(self.args, "base_ref", "") or ""
        clear_cache_req = bool(getattr(self.args, "clear_cache", False))

        committed_kt: List[str] = []
        uncommitted_kt: List[str] = []
        all_scripts: set[str] = set()
        all_kt: set[str] = set()
        resolved_base_ref = ""
        merge_base_sha = ""
        merge_base_short = ""
        detection_mode = "worktree-only"

        if (REPO_ROOT / ".git").exists():
            b_code, b_lines = run_git_capture(["rev-parse", "--abbrev-ref", "HEAD"])
            cur_branch = b_lines[0].strip() if b_code == 0 and b_lines else ""

            if base_ref_arg:
                chk_code, chk_lines = run_git_capture(["rev-parse", "--verify", f"{base_ref_arg}^{{commit}}"])
                if chk_code != 0 or not chk_lines:
                    raise RuntimeError(f"无法解析指定的 --base-ref 提交引用: {base_ref_arg}")
                resolved_base_ref = base_ref_arg
                mb_code, mb_lines = run_git_capture(["merge-base", base_ref_arg, "HEAD"])
                if mb_code == 0 and mb_lines:
                    merge_base_sha = mb_lines[0].strip()
                    detection_mode = "explicit-merge-base"
                else:
                    merge_base_sha = chk_lines[0].strip()
                    detection_mode = "explicit-commit"
            else:
                if cur_branch.lower() == "mdc-do" or re.match(r"^(mdc-|fix/mdc-)", cur_branch):
                    candidates = ["origin/mdc-do", "mdc-do", "origin/main", "main"]
                else:
                    candidates = ["origin/main", "main", "origin/mdc-do", "mdc-do"]
                for cand in candidates:
                    chk_code, chk_lines = run_git_capture(["rev-parse", "--verify", f"{cand}^{{commit}}"])
                    if chk_code == 0 and chk_lines:
                        mb_code, mb_lines = run_git_capture(["merge-base", cand, "HEAD"])
                        if mb_code == 0 and mb_lines:
                            resolved_base_ref = cand
                            merge_base_sha = mb_lines[0].strip()
                            detection_mode = "auto-merge-base"
                            break

            if merge_base_sha:
                merge_base_short = merge_base_sha[:7]
                d_code, d_lines = run_git_capture(["diff", "--name-only", merge_base_sha, "HEAD"])
                if d_code == 0:
                    for dl in d_lines:
                        p = dl.strip().strip('"').replace("\\", "/")
                        if not p:
                            continue
                        if re.search(r"(^|/)scripts/.*\.(kts|kt)$", p) and not re.search(r"/(cache|data|external-cp)/", p):
                            all_scripts.add(p)
                        if re.search(r"(^|/)scripts/.*\.kt$", p) and not re.search(r"/(cache|data|external-cp)/", p):
                            rc, _ = run_git_capture(["diff", "--ignore-cr-at-eol", "--quiet", merge_base_sha, "HEAD", "--", p])
                            if rc != 0:
                                committed_kt.append(p)
                                all_kt.add(p)

            s_code, s_lines = run_git_capture(["status", "--porcelain", "-uall"])
            if s_code == 0:
                for s_line in s_lines:
                    if len(s_line) < 4:
                        continue
                    status_tag = s_line[:2]
                    path_part = s_line[3:].strip().strip('"').replace("\\", "/")
                    if " -> " in path_part:
                        path_part = path_part.split(" -> ", 1)[1].strip().strip('"')
                    if re.search(r"(^|/)scripts/.*\.(kts|kt)$", path_part) and not re.search(r"/(cache|data|external-cp)/", path_part):
                        all_scripts.add(path_part)
                    if re.search(r"(^|/)scripts/.*\.kt$", path_part) and not re.search(r"/(cache|data|external-cp)/", path_part):
                        include_it = True
                        if "?" not in status_tag and "A" not in status_tag and "D" not in status_tag:
                            rc, r_lines = run_git_capture(["diff", "--ignore-cr-at-eol", "HEAD", "--", path_part])
                            if rc == 0 and not r_lines:
                                include_it = False
                        if include_it:
                            uncommitted_kt.append(path_part)
                            all_kt.add(path_part)

        all_kt_sorted = sorted(all_kt)
        info: Dict[str, Any] = {
            "baseRef": resolved_base_ref,
            "mergeBase": merge_base_sha,
            "mergeBaseShort": merge_base_short,
            "detectionMode": detection_mode,
            "hasCoreLibChanges": len(all_kt_sorted) > 0,
            "committedKtFiles": sorted(set(committed_kt)),
            "uncommittedKtFiles": sorted(set(uncommitted_kt)),
            "allKtFiles": all_kt_sorted,
            "scriptChangeCount": len(all_scripts),
            "clearCacheRequested": clear_cache_req,
            "clearCacheEffective": clear_cache_req,
            "clearCacheAutoUpgraded": False,
            "upgradeReason": "",
        }
        self.cached_core_lib_diff = info
        return info

    # ---------- Target server dir safety & port consistency ----------
    def assert_safe_server_dir(self, target_server_dir: str, operation: str = "operation") -> None:
        if not target_server_dir or not target_server_dir.strip():
            raise RuntimeError(f"拒绝执行 {operation}：测试服目录为空。")
        srv_path = Path(target_server_dir)
        if not srv_path.is_dir():
            raise RuntimeError(f"拒绝执行 {operation}：测试服目录不存在或不是目录: {target_server_dir}")

        full_srv = os.path.abspath(str(srv_path))
        srv_key = normalize_path_key(full_srv)
        repo_key = normalize_path_key(str(REPO_ROOT))
        scripts_key = normalize_path_key(str(SCRIPTS_SOURCE_DIR))
        sep = "\\" if get_os_family() == "windows" else "/"

        if (srv_path / ".git").exists():
            raise RuntimeError(f"拒绝执行 {operation}：目标目录包含 .git（疑似 Git 源码仓或工作树），严禁当作测试服目录操作: {full_srv}")

        if (srv_path / "tools" / "mdt-dev.ps1").exists() or (srv_path / "tools" / "mdt-dev.py").exists():
            raise RuntimeError(f"拒绝执行 {operation}：目标目录包含 tools/mdt-dev 工具（疑似源码仓根目录），严禁当作测试服目录操作: {full_srv}")

        top_scripts = srv_path / "scripts"
        if top_scripts.is_dir():
            for p in top_scripts.rglob("*"):
                if p.is_file() and p.suffix.lower() in (".kts", ".kt"):
                    raise RuntimeError(f"拒绝执行 {operation}：目标目录存在顶层 scripts/ 源码目录，疑似插件源码仓而非独立测试服目录: {full_srv}")

        if srv_key == repo_key or srv_key == scripts_key:
            raise RuntimeError(f"拒绝执行 {operation}：目标目录与当前源码路径重叠，严禁操作: {full_srv}")
        if repo_key.startswith(srv_key + sep):
            raise RuntimeError(f"拒绝执行 {operation}：目标目录是当前源码仓的上级目录，严禁操作: {full_srv}")
        if srv_key.startswith(scripts_key + sep):
            raise RuntimeError(f"拒绝执行 {operation}：目标目录位于当前脚本源码目录内部，严禁操作: {full_srv}")
        if REPO_LAYOUT == "plugin-repo" and scripts_key.startswith(srv_key + sep):
            raise RuntimeError(f"拒绝执行 {operation}：目标目录包含当前插件仓源码，严禁操作: {full_srv}")
        if re.search(r"[/\\]scriptagent4mindustryext-mdtdo([/\\]|$)", srv_key, re.IGNORECASE):
            raise RuntimeError(f"拒绝执行 {operation}：目标目录位于开源插件仓路径下，严禁当作测试服目录操作: {full_srv}")
        if REPO_LAYOUT == "mdtdo-workspace" and DEFAULT_SERVER_DIR is not None:
            expected_default_key = normalize_path_key(str(DEFAULT_SERVER_DIR))
            scratch_key = normalize_path_key(str(REPO_ROOT / ".scratch"))
            if srv_key.startswith(repo_key + sep) and srv_key != expected_default_key and not srv_key.startswith(scratch_key + sep):
                raise RuntimeError(f"拒绝执行 {operation}：主工作区内仅允许操作 mdtserver 或 .scratch 隔离测试目录: {full_srv}")

        for marker in (".mdt-prod-lock", ".production", "PRODUCTION.lock"):
            if (srv_path / marker).exists():
                raise RuntimeError(f"拒绝执行 {operation}：目标目录存在生产保护标记 ({marker})，严禁开发工具触碰生产服: {full_srv}")

        props = read_server_properties(full_srv)
        forbid_flag = get_server_prop_value(props, ["mdtDevForbid", "forbidMdtDev"], "")
        env_flag = get_server_prop_value(props, ["environment", "env", "serverEnv"], "")
        if re.match(r"^(true|1|yes|on)$", forbid_flag, re.IGNORECASE) or re.match(r"^(prod|production)$", env_flag, re.IGNORECASE):
            raise RuntimeError(f"拒绝执行 {operation}：目标 server.properties 标记为生产服/禁止开发工具操作: {full_srv}")

        has_launcher = (srv_path / "start-server.ps1").is_file() or (srv_path / "start-server.sh").is_file()
        has_props = (srv_path / "server.properties").is_file()
        has_jar = any(p.is_file() for p in srv_path.glob("server-*.jar"))
        if not (has_launcher or has_props or has_jar):
            raise RuntimeError(f"拒绝执行 {operation}：目标目录缺少独立测试服特征（未发现 start-server.ps1/sh、server.properties 或 server-*.jar）: {full_srv}")

    def test_server_port_consistency(self, target_server_dir: str) -> List[str]:
        warnings_list: List[str] = []
        props = read_server_properties(target_server_dir)
        if not props:
            return warnings_list
        cfg_game_str = get_server_prop_value(props, ["port"], "6567")
        cfg_sock_str = get_server_prop_value(props, ["socketInputPort"], "6859")
        cfg_sock_enabled = get_server_prop_value(props, ["socketInput"], "false")
        cfg_sock_addr = get_server_prop_value(props, ["socketInputAddress"], "localhost")

        try:
            cfg_game = int(cfg_game_str)
            if cfg_game != self.game_port:
                msg = f"端口不一致：当前探测 gamePort={self.game_port}，但目标 server.properties 的 port={cfg_game}（修改 tools/dev-local.json 探测端口不会自动改变启动器实际监听端口）。"
                warnings_list.append(msg)
                print(f"[WARN] {msg}", file=sys.stderr)
        except ValueError:
            pass

        try:
            cfg_sock = int(cfg_sock_str)
            if cfg_sock != self.socket_port:
                msg = f"端口不一致：当前探测 socketPort={self.socket_port}，但目标 server.properties 的 socketInputPort={cfg_sock}（修改 tools/dev-local.json 或 --socket-port 不会自动改变启动器实际监听端口）。"
                warnings_list.append(msg)
                print(f"[WARN] {msg}", file=sys.stderr)
        except ValueError:
            pass

        if not re.match(r"^(true|1|yes|on)$", cfg_sock_enabled, re.IGNORECASE):
            msg = f"目标 server.properties 未开启 socketInput=true（当前值: '{cfg_sock_enabled}'，地址: '{cfg_sock_addr}'），冷启动诊断门禁将因无法连接控制台 Socket 而 FAIL。"
            warnings_list.append(msg)
            print(f"[WARN] {msg}", file=sys.stderr)
        return warnings_list

    # ---------- Shared Lock & PID Protocol ----------
    @staticmethod
    def get_lock_file_path(target_server_dir: str) -> Path:
        return Path(target_server_dir) / ".mdt-dev-lock.json"

    @staticmethod
    def get_pid_file_path(target_server_dir: str) -> Path:
        return Path(target_server_dir) / ".mdt-dev-server.pid"

    def read_pid_meta(self, target_server_dir: str = "") -> Optional[Dict[str, Any]]:
        if target_server_dir:
            meta = read_json_file_safe(self.get_pid_file_path(target_server_dir))
            if meta is not None:
                return meta
        legacy = read_json_file_safe(LEGACY_PID_FILE)
        if legacy is not None:
            if not target_server_dir:
                return legacy
            leg_srv = normalize_path_key(str(legacy.get("serverDir", "")))
            if not leg_srv or leg_srv == normalize_path_key(target_server_dir):
                return legacy
        return None

    def get_server_managed_processes(self, target_server_dir: str) -> List[Dict[str, Any]]:
        result: List[Dict[str, Any]] = []
        seen: set[int] = set()
        my_pid = os.getpid()

        meta = self.read_pid_meta(target_server_dir)
        if meta:
            for key, label in (("javaPid", "java"), ("wrapperPid", "wrapper")):
                try:
                    pid_val = int(meta.get(key) or 0)
                except (ValueError, TypeError):
                    pid_val = 0
                if pid_val > 0 and pid_val != my_pid and pid_val not in seen and is_process_alive(pid_val):
                    seen.add(pid_val)
                    result.append({"Id": pid_val, "Name": label, "Source": "pidfile"})

        if target_server_dir:
            lock_obj = read_json_file_safe(self.get_lock_file_path(target_server_dir))
            if lock_obj:
                for key, label in (("serverJavaPid", "java"), ("serverWrapperPid", "wrapper")):
                    try:
                        pid_val = int(lock_obj.get(key) or 0)
                    except (ValueError, TypeError):
                        pid_val = 0
                    if pid_val > 0 and pid_val != my_pid and pid_val not in seen and is_process_alive(pid_val):
                        seen.add(pid_val)
                        result.append({"Id": pid_val, "Name": label, "Source": "lockfile"})

            # POSIX cmdline fallback
            if get_os_family() != "windows":
                try:
                    cp = subprocess.run(
                        ["ps", "-eo", "pid=,comm=,args="],
                        stdout=subprocess.PIPE,
                        stderr=subprocess.DEVNULL,
                        text=True,
                        encoding="utf-8",
                        errors="replace",
                        timeout=5,
                        check=False,
                    )
                    norm_srv = normalize_path_key(target_server_dir)
                    for line in cp.stdout.splitlines():
                        parts = line.strip().split(None, 2)
                        if len(parts) < 3:
                            continue
                        try:
                            pid_val = int(parts[0])
                        except ValueError:
                            continue
                        comm, cmdline = parts[1], parts[2]
                        if pid_val == my_pid or pid_val in seen:
                            continue
                        if norm_srv in cmdline and ("server-" in cmdline and ".jar" in cmdline or "start-server.sh" in cmdline):
                            seen.add(pid_val)
                            result.append({"Id": pid_val, "Name": comm, "Source": "cmdline"})
                except Exception:
                    pass

        return result

    def get_server_dir_lock_status(self, target_server_dir: str) -> Dict[str, Any]:
        lock_path = self.get_lock_file_path(target_server_dir)
        exists = lock_path.is_file()
        lock_obj = read_json_file_safe(lock_path) if exists else None

        my_wt_key = normalize_path_key(str(REPO_ROOT))
        lock_wt_key = normalize_path_key(str(lock_obj.get("worktreePath", ""))) if lock_obj else ""
        is_same_wt = exists and bool(lock_wt_key) and (lock_wt_key == my_wt_key)

        try:
            owner_pid = int(lock_obj.get("ownerPid") or 0) if lock_obj else 0
        except (ValueError, TypeError):
            owner_pid = 0
        owner_alive = owner_pid > 0 and owner_pid != os.getpid() and is_process_alive(owner_pid)

        try:
            lock_java_pid = int(lock_obj.get("serverJavaPid") or 0) if lock_obj else 0
        except (ValueError, TypeError):
            lock_java_pid = 0
        try:
            lock_wrap_pid = int(lock_obj.get("serverWrapperPid") or 0) if lock_obj else 0
        except (ValueError, TypeError):
            lock_wrap_pid = 0

        lock_server_alive = is_process_alive(lock_java_pid) or is_process_alive(lock_wrap_pid)
        dir_procs = self.get_server_managed_processes(target_server_dir)
        any_server_alive = lock_server_alive or len(dir_procs) > 0

        is_active = owner_alive or any_server_alive
        is_foreign_active = exists and (not is_same_wt) and is_active
        is_stale = exists and (not is_active)

        return {
            "LockPath": lock_path,
            "Exists": exists,
            "Lock": lock_obj,
            "IsSameWorktree": is_same_wt,
            "OwnerPid": owner_pid,
            "OwnerAlive": owner_alive,
            "ServerAlive": any_server_alive,
            "ManagedProcs": dir_procs,
            "IsActive": is_active,
            "IsForeignActive": is_foreign_active,
            "IsStale": is_stale,
        }

    @staticmethod
    def format_lock_holder_summary(st: Dict[str, Any]) -> str:
        l = st.get("Lock")
        if not l:
            return f"锁文件存在但无法解析: {st['LockPath']}"
        wt = str(l.get("worktreePath") or "(未知工作树)")
        op = str(l.get("action") or "unknown")
        tool = str(l.get("ownerTool") or "mdt-dev.ps1")
        sha = str(l.get("headCommit") or "?")[:7]
        at = str(l.get("acquiredAt") or "?")
        j_pid = int(l.get("serverJavaPid") or 0)
        return (
            f"持有工作树={wt} | tool={tool} | ownerPid={st['OwnerPid']}(alive={st['OwnerAlive']}) | "
            f"serverJavaPid={j_pid}(serverAlive={st['ServerAlive']}) | action={op} | commit={sha} | acquiredAt={at}"
        )

    def enter_server_dir_lock(self, target_server_dir: str, operation: str, wait_sec: int = 0) -> Dict[str, Any]:
        self.assert_safe_server_dir(target_server_dir, operation)
        lock_path = self.get_lock_file_path(target_server_dir)
        git_ctx = get_git_context()
        lock_id = uuid.uuid4().hex
        deadline = time.monotonic() + max(0, wait_sec)
        last_wait_log = 0.0

        while True:
            st = self.get_server_dir_lock_status(target_server_dir)
            if st["IsForeignActive"]:
                if time.monotonic() < deadline:
                    if time.monotonic() - last_wait_log >= 5.0:
                        rem = int(deadline - time.monotonic()) + 1
                        print(f"[Lock] 目标测试服正被其他工作树占用，等待释放（剩余 {rem}s）：{self.format_lock_holder_summary(st)}")
                        last_wait_log = time.monotonic()
                    time.sleep(1.0)
                    continue
                raise RuntimeError(
                    f"测试服目录占用锁冲突（已阻断，未镜像脚本且未触碰进程）：{target_server_dir} | "
                    f"{self.format_lock_holder_summary(st)}。请等待对方完成、在对方工作树停服，或传入 --wait-lock-sec <秒> 排队等待。"
                )

            if st["Exists"] and st["IsSameWorktree"] and st["OwnerAlive"]:
                if time.monotonic() < deadline:
                    if time.monotonic() - last_wait_log >= 5.0:
                        print(f"[Lock] 本工作区已有另一个 mdt-dev 进程正在操作该测试服，等待释放：{self.format_lock_holder_summary(st)}")
                        last_wait_log = time.monotonic()
                    time.sleep(1.0)
                    continue
                raise RuntimeError(
                    f"本工作区已有并发 mdt-dev 进程正在操作该测试服：{target_server_dir} | {self.format_lock_holder_summary(st)}"
                )

            prev_wrap_pid = 0
            prev_java_pid = 0
            if st["IsStale"]:
                print(f"[Lock] 清理已失效陈旧锁：{self.format_lock_holder_summary(st)}")
                try:
                    lock_path.unlink(missing_ok=True)
                except OSError:
                    pass
                try:
                    self.get_pid_file_path(target_server_dir).unlink(missing_ok=True)
                except OSError:
                    pass
            elif st["Exists"] and st["IsSameWorktree"] and not st["OwnerAlive"]:
                if st["Lock"]:
                    prev_wrap_pid = int(st["Lock"].get("serverWrapperPid") or 0)
                    prev_java_pid = int(st["Lock"].get("serverJavaPid") or 0)
                try:
                    lock_path.unlink(missing_ok=True)
                except OSError:
                    pass

            now_iso = now_local_iso()
            payload: Dict[str, Any] = {
                "schemaVersion": 1,
                "lockId": lock_id,
                "ownerPid": os.getpid(),
                "ownerHost": socket.gethostname(),
                "ownerTool": "mdt-dev.py",
                "worktreePath": str(REPO_ROOT),
                "repoLayout": REPO_LAYOUT,
                "branch": git_ctx["branch"],
                "headCommit": git_ctx["headCommit"],
                "action": operation,
                "acquiredAt": now_iso,
                "updatedAt": now_iso,
                "serverDir": target_server_dir,
                "serverWrapperPid": prev_wrap_pid,
                "serverJavaPid": prev_java_pid,
                "keepRunning": False,
            }
            json_bytes = (json.dumps(payload, ensure_ascii=False, indent=2) + "\n").encode("utf-8")

            try:
                fd = os.open(str(lock_path), os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o644)
                try:
                    os.write(fd, json_bytes)
                finally:
                    os.close(fd)
                return {
                    "LockId": lock_id,
                    "LockPath": lock_path,
                    "TargetServerDir": target_server_dir,
                    "Payload": payload,
                }
            except FileExistsError:
                if time.monotonic() < deadline:
                    time.sleep(0.3)
                    continue
                race_st = self.get_server_dir_lock_status(target_server_dir)
                if race_st["IsForeignActive"] or (race_st["Exists"] and race_st["OwnerAlive"]):
                    raise RuntimeError(
                        f"测试服目录占用锁并发竞争失败：{target_server_dir} | {self.format_lock_holder_summary(race_st)}"
                    )
                time.sleep(0.2)
                continue

    @staticmethod
    def update_server_dir_lock(
        lock_handle: Optional[Dict[str, Any]],
        server_wrapper_pid: int = -1,
        server_java_pid: int = -1,
        keep_running: Optional[bool] = None,
    ) -> None:
        if not lock_handle:
            return
        lock_path: Path = lock_handle["LockPath"]
        cur = read_json_file_safe(lock_path)
        if not cur or str(cur.get("lockId")) != str(lock_handle["LockId"]):
            return
        payload = lock_handle["Payload"]
        if server_wrapper_pid >= 0:
            payload["serverWrapperPid"] = server_wrapper_pid
        if server_java_pid >= 0:
            payload["serverJavaPid"] = server_java_pid
        if keep_running is not None:
            payload["keepRunning"] = bool(keep_running)
        payload["updatedAt"] = now_local_iso()
        try:
            lock_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        except OSError:
            pass

    def exit_server_dir_lock(self, lock_handle: Optional[Dict[str, Any]], keep_if_server_running: bool = False) -> None:
        if not lock_handle:
            return
        lock_path: Path = lock_handle["LockPath"]
        cur = read_json_file_safe(lock_path)
        if not cur or str(cur.get("lockId")) != str(lock_handle["LockId"]):
            return
        if keep_if_server_running:
            dir_procs = self.get_server_managed_processes(lock_handle["TargetServerDir"])
            if dir_procs:
                self.update_server_dir_lock(lock_handle, keep_running=True)
                return
        try:
            lock_path.unlink(missing_ok=True)
        except OSError:
            pass

    def assert_server_dir_can_stop(self, target_server_dir: str) -> None:
        self.assert_safe_server_dir(target_server_dir, "stop")
        st = self.get_server_dir_lock_status(target_server_dir)
        if st["IsForeignActive"]:
            raise RuntimeError(
                f"拒绝停服：目标测试服正由另一工作树占用（未触碰对方进程）：{target_server_dir} | {self.format_lock_holder_summary(st)}"
            )
        if st["Exists"] and st["IsSameWorktree"] and st["OwnerAlive"]:
            raise RuntimeError(
                f"拒绝停服：本工作区仍有活动 mdt-dev 进程持有占用锁：{target_server_dir} | {self.format_lock_holder_summary(st)}"
            )

    # ---------- Script mirroring (pure Python, cross-platform) ----------
    def sync_repo_scripts_to_server(self, target_server_dir: str) -> None:
        self.assert_safe_server_dir(target_server_dir, "SyncToServer")
        dst_scripts = Path(target_server_dir) / "config" / "scripts"
        if normalize_path_key(str(SCRIPTS_SOURCE_DIR)) == normalize_path_key(str(dst_scripts)):
            return
        dst_scripts.mkdir(parents=True, exist_ok=True)
        print(f"[Sync] 镜像脚本 {SCRIPTS_SOURCE_DIR} -> {dst_scripts}（保护 data / external-cp / cache）")

        protected_dirs = {"cache", "data", "external-cp"}
        excluded_files = {".gitkeep"}

        # 1. Remove stale files/dirs in destination (never touching protected dirs)
        for root_str, dirnames, filenames in os.walk(dst_scripts, topdown=True):
            root_p = Path(root_str)
            rel_dir = root_p.relative_to(dst_scripts)
            dirnames[:] = [d for d in dirnames if d.lower() not in protected_dirs]

            src_dir = SCRIPTS_SOURCE_DIR / rel_dir
            for fname in filenames:
                if fname in excluded_files:
                    continue
                if not (src_dir / fname).is_file():
                    try:
                        (root_p / fname).unlink()
                    except OSError:
                        pass
            for dname in list(dirnames):
                if not (src_dir / dname).is_dir():
                    shutil.rmtree(root_p / dname, ignore_errors=True)
                    dirnames.remove(dname)

        # 2. Copy new/updated files from source
        for root_str, dirnames, filenames in os.walk(SCRIPTS_SOURCE_DIR, topdown=True):
            root_p = Path(root_str)
            rel_dir = root_p.relative_to(SCRIPTS_SOURCE_DIR)
            dirnames[:] = [d for d in dirnames if d.lower() not in protected_dirs]
            dst_dir = dst_scripts / rel_dir
            dst_dir.mkdir(parents=True, exist_ok=True)
            for fname in filenames:
                if fname in excluded_files:
                    continue
                src_file = root_p / fname
                dst_file = dst_dir / fname
                need_copy = True
                if dst_file.is_file():
                    s_st = src_file.stat()
                    d_st = dst_file.stat()
                    if s_st.st_size == d_st.st_size and src_file.read_bytes() == dst_file.read_bytes():
                        need_copy = False
                if need_copy:
                    shutil.copy2(src_file, dst_file)

        # 3. Sync repo assets/ -> config/assets/ (add/update only)
        src_assets = REPO_ROOT / "assets"
        dst_assets = Path(target_server_dir) / "config" / "assets"
        if src_assets.is_dir() and normalize_path_key(str(src_assets)) != normalize_path_key(str(dst_assets)):
            print(f"[Sync] 同步服务器资源 {src_assets} -> {dst_assets}（只新增/更新）")
            for root_str, _, filenames in os.walk(src_assets):
                root_p = Path(root_str)
                rel_dir = root_p.relative_to(src_assets)
                out_dir = dst_assets / rel_dir
                out_dir.mkdir(parents=True, exist_ok=True)
                for fname in filenames:
                    shutil.copy2(root_p / fname, out_dir / fname)

    # ---------- Verification Summary (schemaVersion: 1, aligned with mdt-dev.ps1) ----------
    def new_verification_summary(
        self,
        action_name: str,
        scope: str,
        passed: bool,
        target_server_dir: str = "",
        core_lib_diff: Optional[Dict[str, Any]] = None,
        metrics: Optional[Dict[str, Any]] = None,
        untested: Optional[List[str]] = None,
        failure: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        finished_at = datetime.datetime.now().astimezone()
        duration_sec = round((finished_at - self.start_time).total_seconds(), 1)
        git_ctx = get_git_context()
        env_info = self.get_environment_summary(target_server_dir)
        plat_caps = get_platform_capabilities()

        core_info: Optional[Dict[str, Any]] = None
        if core_lib_diff is not None:
            core_info = {
                "baseRef": core_lib_diff["baseRef"],
                "mergeBase": core_lib_diff["mergeBase"],
                "detectionMode": core_lib_diff["detectionMode"],
                "hasCoreLibChanges": bool(core_lib_diff["hasCoreLibChanges"]),
                "committedKtFiles": list(core_lib_diff["committedKtFiles"]),
                "uncommittedKtFiles": list(core_lib_diff["uncommittedKtFiles"]),
                "clearCacheRequested": bool(core_lib_diff["clearCacheRequested"]),
                "clearCacheEffective": bool(core_lib_diff["clearCacheEffective"]),
                "clearCacheAutoUpgraded": bool(core_lib_diff["clearCacheAutoUpgraded"]),
                "upgradeReason": str(core_lib_diff["upgradeReason"]),
            }

        untested_list: List[str] = []
        for u in untested or []:
            if u and u.strip() and u not in untested_list:
                untested_list.append(u)

        if env_info["database"] == "H2" and re.match(r"^(cold|hot)", scope):
            pg_note = "PostgreSQL 数据库路径（当前实测环境为 H2）"
            if pg_note not in untested_list:
                untested_list.append(pg_note)

        jar_name = str(env_info.get("serverJar") or "N/A")
        if jar_name != "N/A" and "B513" not in jar_name and re.match(r"^(cold|hot)", scope):
            b513_note = f"MindustryX B513 生产基线版本（当前实测 JAR 为 {jar_name}）"
            if b513_note not in untested_list:
                untested_list.append(b513_note)

        os_fam = env_info["osFamily"]
        if os_fam == "windows":
            os_note = "macOS 平台实机验证（当前运行于 Windows）"
        elif os_fam == "macos":
            os_note = "Windows 生产平台专属能力（smoke-web / smoke-email / updater/*.ps1 / trafficMonitor.kts netstat -e，当前运行于 macOS）"
        else:
            os_note = "Windows 生产平台专属能力与 macOS 平台实机验证（当前运行于 Linux）"
        if os_note not in untested_list:
            untested_list.append(os_note)

        return {
            "schemaVersion": 1,
            "action": action_name,
            "scope": scope,
            "result": "PASS" if passed else "FAIL",
            "startedAt": self.start_time.isoformat(timespec="seconds"),
            "finishedAt": finished_at.isoformat(timespec="seconds"),
            "durationSec": duration_sec,
            "git": git_ctx,
            "environment": env_info,
            "platformCapabilities": plat_caps,
            "coreLibDiff": core_info,
            "metrics": metrics if metrics is not None else {},
            "untested": untested_list,
            "failure": failure,
        }

    @staticmethod
    def write_verification_summary(summary: Dict[str, Any], summary_json_path: str = "") -> None:
        is_pass = summary["result"] == "PASS"
        git = summary["git"]
        env = summary["environment"]
        tree_short = (git.get("treeSha") or "")[:7] or "N/A"

        print()
        print(f"=== 验收摘要 [{summary['result']}] scope={summary['scope']} duration={summary['durationSec']}s ===")
        print(
            f"  目标版本 : branch={git.get('branch') or 'N/A'} | head={git.get('headShort') or 'N/A'} | "
            f"tree={tree_short} | dirty={git.get('dirty')}"
        )
        print(
            f"  运行环境 : OS={env['os']} ({env['osFamily']}) | Runtime={env['runtime']} ({env['tool']}) | "
            f"Java={env['java']} | JAR={env['serverJar']} | DB={env['database']}"
        )
        caps = summary.get("platformCapabilities") or {}
        win_only = caps.get("windowsOnlyCapabilities") or []
        if win_only:
            print(f"  平台标注 : 生产目标={caps.get('productionTargetOs', 'windows')} | Windows专属={len(win_only)}项（smoke-web/smoke-email/updater/*.ps1/trafficMonitor netstat -e）")

        cd = summary.get("coreLibDiff")
        if cd:
            base_label = f"{cd['baseRef']}({(cd.get('mergeBase') or '')[:7]})" if cd.get("baseRef") else "worktree-only"
            if cd.get("hasCoreLibChanges"):
                kt_desc = f"有改动（committed={len(cd['committedKtFiles'])}, uncommitted={len(cd['uncommittedKtFiles'])}）"
            else:
                kt_desc = "无 .kt 核心库改动"
            cache_desc = (
                " | 已自动升级为清缓存"
                if cd.get("clearCacheAutoUpgraded")
                else (" | 清缓存=true" if cd.get("clearCacheEffective") else "")
            )
            print(f"  核心库检 : base={base_label} -> {kt_desc}{cache_desc}")

        m = summary.get("metrics") or {}
        parts: List[str] = []
        if "staticCheckRuns" in m:
            parts.append(f"checkRuns={m['staticCheckRuns']}")
        if m.get("banner"):
            parts.append(f"banner={m['banner']}")
        if m.get("scriptDiagFailed") is not None:
            parts.append(f"scriptdiag=失败{m['scriptDiagFailed']}/根指令{m.get('rootCommands')}")
        if "listFailedVerified" in m:
            lf_str = f"verified(count={m.get('listFailedCount')})" if m["listFailedVerified"] else "UNVERIFIED"
            parts.append(f"listFailed={lf_str}")
        if m.get("reloadedScripts") is not None:
            parts.append(f"reloaded={m['reloadedScripts']}")
        if parts:
            print(f"  实测指标 : {' | '.join(parts)}")

        untested = summary.get("untested") or []
        if untested:
            print(f"  未测项   : {'；'.join(untested)}")

        if not is_pass and summary.get("failure"):
            fail = summary["failure"]
            print(f"  首个错误 : [{fail.get('stage')}] {fail.get('firstError')}")
            logs = fail.get("logs") or {}
            for k, lp in logs.items():
                if lp:
                    print(f"  日志路径 : {k}={lp}")

        if summary_json_path:
            out_p = Path(summary_json_path)
            out_p.parent.mkdir(parents=True, exist_ok=True)
            out_p.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
            print(f"  摘要JSON : {summary_json_path}")

    # ---------- 1. Pure-Python Static Checks (check) ----------
    def invoke_static_checks(self) -> bool:
        self.static_check_run_count += 1
        errors: List[str] = []
        warnings_list: List[str] = []
        skip_doc_lint = bool(getattr(self.args, "skip_doc_lint", False))

        print(f"=== MDT DO 轻量静态预检（布局: {REPO_LAYOUT}；纯 Python 文本/正则检查，不编译 Kotlin）===")

        script_files: List[Path] = []
        for p in sorted(SCRIPTS_SOURCE_DIR.rglob("*")):
            if not p.is_file() or p.suffix.lower() not in (".kts", ".kt"):
                continue
            rel_parts = set(p.relative_to(SCRIPTS_SOURCE_DIR).parts)
            if rel_parts.intersection({"cache", "data", "external-cp"}):
                continue
            script_files.append(p)

        # [1/7] KDoc nested block comment scan
        kdoc_hits: List[str] = []
        for f in script_files:
            text = f.read_text(encoding="utf-8-sig", errors="replace")
            line = 1
            in_block = False
            in_line = False
            in_str = False
            in_char = False
            i = 0
            n = len(text)
            rel = f.relative_to(SCRIPTS_SOURCE_DIR).as_posix()
            while i < n:
                c = text[i]
                nxt = text[i + 1] if i + 1 < n else "\0"
                if c == "\n":
                    line += 1
                    in_line = False
                    i += 1
                    continue
                if in_line:
                    i += 1
                    continue
                if in_str:
                    if c == "\\":
                        i += 2
                        continue
                    if c == '"':
                        in_str = False
                    i += 1
                    continue
                if in_char:
                    if c == "\\":
                        i += 2
                        continue
                    if c == "'":
                        in_char = False
                    i += 1
                    continue
                if in_block:
                    if c == "/" and nxt == "*":
                        kdoc_hits.append(f"{rel}:{line} 块注释内出现 '/*'")
                    if c == "*" and nxt == "/":
                        in_block = False
                        i += 2
                        continue
                    i += 1
                    continue
                if c == "/" and nxt == "/":
                    in_line = True
                    i += 2
                    continue
                if c == "/" and nxt == "*":
                    in_block = True
                    i += 2
                    continue
                if c == '"':
                    in_str = True
                    i += 1
                    continue
                if c == "'":
                    in_char = True
                    i += 1
                    continue
                i += 1

        if not kdoc_hits:
            print(f"[1/7] KDoc 嵌套块注释扫描：PASS（{len(script_files)} 文件，0 命中）")
        else:
            print(f"[1/7] KDoc 嵌套块注释扫描：FAIL（{len(kdoc_hits)} 处命中）")
            for h in kdoc_hits:
                errors.append(f"KDoc 嵌套注释: {h}")

        # [2/7] SA event listener listen<T> scan
        listen_allow = {"TextInputEvent", "WorldLoadBeginEvent", "ResetEvent", "Any"}
        listen_re = re.compile(r"\blisten\s*<\s*([A-Za-z0-9_.]+)\s*>")
        listen_hits: List[str] = []
        for f in script_files:
            rel = f.relative_to(SCRIPTS_SOURCE_DIR).as_posix()
            for idx, raw in enumerate(f.read_text(encoding="utf-8-sig", errors="replace").splitlines(), 1):
                trimmed = raw.lstrip()
                if trimmed.startswith("//") or trimmed.startswith("*"):
                    continue
                for m in listen_re.finditer(raw):
                    t_name = m.group(1)
                    if not t_name.startswith("EventType.") and t_name not in listen_allow:
                        listen_hits.append(f"{rel}:{idx} 非原生 EventType 使用了 listen<{t_name}>（自定义事件必须用 listenTo<T>）")

        if not listen_hits:
            print("[2/7] SA 事件监听 listen<T> 扫描：PASS（0 误用）")
        else:
            print(f"[2/7] SA 事件监听 listen<T> 扫描：FAIL（{len(listen_hits)} 处疑似误用）")
            for h in listen_hits:
                errors.append(f"listen<T> 误用: {h}")

        # [3/7] contextScript<T>() <-> @file:Depends scan
        kts_files = [f for f in script_files if f.suffix.lower() == ".kts"]
        class_to_script_ids: Dict[str, List[str]] = {}
        direct_depends: Dict[str, set[str]] = {}
        file_text_cache: Dict[str, str] = {}
        dep_re = re.compile(r'@file:Depends\(\s*"([^"]+)"')
        ctx_re = re.compile(r"\bcontextScript\s*<\s*([A-Za-z0-9_.]+)\s*>")

        for f in kts_files:
            rel_no_ext = f.relative_to(SCRIPTS_SOURCE_DIR).as_posix()
            script_id = rel_no_ext[:-4]
            parts = [p for p in re.split(r"[^A-Za-z0-9]+", f.stem) if p]
            cls_name = "".join(p[0].upper() + p[1:] for p in parts)
            class_to_script_ids.setdefault(cls_name, []).append(script_id)

            txt = f.read_text(encoding="utf-8-sig", errors="replace")
            file_text_cache[script_id] = txt
            deps = {m.group(1).strip("/").lower() for m in dep_re.finditer(txt)}
            top_mod = script_id.split("/")[0]
            if script_id.lower() != f"{top_mod}/module".lower():
                deps.add(f"{top_mod}/module".lower())
            direct_depends[script_id.lower()] = deps

        dep_miss_hits: List[str] = []
        for script_id in sorted(file_text_cache.keys()):
            txt = file_text_cache[script_id]
            matches = list(ctx_re.finditer(txt))
            if not matches:
                continue
            sid_low = script_id.lower()
            reachable: set[str] = {sid_low}
            queue: List[str] = []
            for d in direct_depends.get(sid_low, set()):
                if d not in reachable:
                    reachable.add(d)
                    queue.append(d)
            while queue:
                cur = queue.pop(0)
                for nx in direct_depends.get(cur, set()):
                    if nx not in reachable:
                        reachable.add(nx)
                        queue.append(nx)
                mod_node = f"{cur}/module"
                if mod_node in direct_depends and mod_node not in reachable:
                    reachable.add(mod_node)
                    queue.append(mod_node)

            checked_classes: set[str] = set()
            for cm in matches:
                raw_type = cm.group(1)
                simple_type = raw_type.split(".")[-1]
                if simple_type in checked_classes or simple_type not in class_to_script_ids:
                    continue
                checked_classes.add(simple_type)
                candidates = class_to_script_ids[simple_type]
                matched = False
                for cand in candidates:
                    clow = cand.lower()
                    if clow in reachable:
                        matched = True
                        break
                    if clow.endswith("/module") and clow[:-7] in reachable:
                        matched = True
                        break
                if not matched:
                    dep_miss_hits.append(
                        f"{script_id}.kts 使用 contextScript<{raw_type}>() 但未通过 @file:Depends 声明依赖（候选: {', '.join(candidates)}）"
                    )

        if not dep_miss_hits:
            print("[3/7] contextScript/@file:Depends 依赖扫描：PASS（0 遗漏）")
        else:
            print(f"[3/7] contextScript/@file:Depends 依赖扫描：FAIL（{len(dep_miss_hits)} 处缺失）")
            for h in dep_miss_hits:
                errors.append(f"缺失 @file:Depends: {h}")

        # [4/7] Script encoding checks (.ps1 UTF-8 BOM + no curly quotes, .bat/.cmd ASCII+CRLF, .sh UTF-8 no-BOM LF)
        bom_miss: List[str] = []
        curly_hits: List[str] = []
        bat_issues: List[str] = []
        sh_issues: List[str] = []
        skip_dirs = {
            ".git", ".tmp-160test", "ScriptAgent4MindustryExt-mdtdo", "logs", "cache",
            "data", "web-data", "backups", "sa-cache-backups", ".scratch", "external-cp",
        }
        checked_scripts = 0
        for root_str, dirnames, filenames in os.walk(REPO_ROOT, topdown=True):
            dirnames[:] = [d for d in dirnames if d not in skip_dirs]
            root_p = Path(root_str)
            for fname in filenames:
                ext = Path(fname).suffix.lower()
                if ext not in (".ps1", ".bat", ".cmd", ".sh"):
                    continue
                checked_scripts += 1
                f = root_p / fname
                rel = f.relative_to(REPO_ROOT).as_posix()
                raw_bytes = f.read_bytes()
                if ext == ".ps1":
                    if len(raw_bytes) < 3 or raw_bytes[:3] != b"\xef\xbb\xbf":
                        bom_miss.append(rel)
                    txt = raw_bytes.decode("utf-8-sig", errors="replace")
                    if any(ch in txt for ch in "\u201c\u201d\u2018\u2019"):
                        curly_hits.append(rel)
                elif ext in (".bat", ".cmd"):
                    non_ascii = any(b > 127 for b in raw_bytes)
                    bare_lf = bool(re.search(rb"(?<!\r)\n", raw_bytes))
                    if non_ascii or bare_lf:
                        bat_issues.append(f"{rel} (nonAscii={non_ascii}, bareLF={bare_lf})")
                elif ext == ".sh":
                    has_bom = raw_bytes[:3] == b"\xef\xbb\xbf"
                    has_cr = b"\r" in raw_bytes
                    if has_bom or has_cr:
                        sh_issues.append(f"{rel} (hasBom={has_bom}, hasCR={has_cr})")

        if not bom_miss and not curly_hits and not bat_issues and not sh_issues:
            print(f"[4/7] 脚本编码检查（.ps1 BOM/引号 / .bat ASCII+CRLF / .sh UTF-8 LF）：PASS（{checked_scripts} 文件）")
        else:
            print(
                f"[4/7] 脚本编码检查：FAIL（缺 BOM={len(bom_miss)}, 弯引号={len(curly_hits)}, "
                f"bat 违规={len(bat_issues)}, sh 违规={len(sh_issues)}）"
            )
            for x in bom_miss:
                errors.append(f"缺少 UTF-8 BOM: {x}")
            for x in curly_hits:
                errors.append(f".ps1 含全角弯引号: {x}")
            for x in bat_issues:
                errors.append(f".bat/.cmd 编码违规: {x}")
            for x in sh_issues:
                errors.append(f".sh 编码/换行违规: {x}")

        # [5/7] Doc hygiene + subserver-diff.py --check-paths
        if skip_doc_lint:
            print("[5/7] 文档卫生检查：SKIPPED（--skip-doc-lint）")
        else:
            doc_errors: List[str] = []
            doc_warns: List[str] = []
            docs_dir = REPO_ROOT / "docs"
            banned_file_re = re.compile(
                r"^(scripts-maintenance|doc-sync-audit|temp-.*|.*-test-plan|.*-audit|.*-report|.*-changelog|.*-draft|session-.*|upstream-review-.*|issue-.*)\.md$",
                re.IGNORECASE,
            )
            if docs_dir.is_dir():
                for p in sorted(docs_dir.glob("*.md")):
                    if banned_file_re.match(p.name):
                        doc_errors.append(f"docs/{p.name} 属于禁止提交的过程性/临时文档名（临时草稿请放入 .scratch/）")

            banned_patterns = [
                ("多Agent角色黑话", re.compile(r"\b(punish-docs|punish-system|ipguard-audit|docs-diag|task-\d+)\b|(由|交给)\s*Lead\b|子\s*Agent\s*(负责|干活|分工)")),
                ("历史批次/会话代号", re.compile(r"第[一二三四五六七八九十百\d]+批|已闭环基线|待[^\s。，]{1,10}回写|本轮实测|\b(N1[-~～]N3|N4/D5|D1[-~～]D4|Q1[-~～]Q\d)\b")),
                ("本机硬编码/归档旧路径", re.compile(r"C:\\Users\\|mdt保留[/\\]mdtdo|\.agents[/\\]|复制插件用|\.\.[/\\]参考项目")),
            ]

            doc_files: List[Path] = []
            for top_md in ("README.md", "AGENTS.md", "CONTRIBUTING.md", "CHANGELOG.md"):
                tp = REPO_ROOT / top_md
                if tp.is_file():
                    doc_files.append(tp)
            for sub_md in ("stats-web/README.md", "updater/README.md", "email-service/README.md", "mdtserver/启动说明.md"):
                sp = REPO_ROOT / sub_md
                if sp.is_file():
                    doc_files.append(sp)
            if docs_dir.is_dir():
                doc_files.extend(sorted(docs_dir.glob("*.md")))

            for df in doc_files:
                rel = df.relative_to(REPO_ROOT).as_posix()
                lines = df.read_text(encoding="utf-8-sig", errors="replace").splitlines()
                lint_disabled = False
                for idx, line in enumerate(lines, 1):
                    if re.search(r"<!--\s*doc-lint-disable\s*-->", line):
                        lint_disabled = True
                        continue
                    if re.search(r"<!--\s*doc-lint-enable\s*-->", line):
                        lint_disabled = False
                        continue
                    if lint_disabled or re.search(r"<!--\s*doc-lint-ignore\s*-->", line):
                        continue
                    for name, pat in banned_patterns:
                        m = pat.search(line)
                        if m:
                            doc_errors.append(f"{rel}:{idx} 命中禁写项[{name}]: {m.group(0)}")
                if rel.lower() == "docs/backlog.md":
                    for idx, line in enumerate(lines, 1):
                        if re.search(r"✅|历史快照|^\s*-\s*\[x\]", line):
                            doc_errors.append(f"docs/backlog.md:{idx} 存在已完成或历史快照项")
                if rel.startswith("docs/") and len(lines) > 450:
                    doc_warns.append(f"{rel} 共 {len(lines)} 行（超过 450 行推荐上限）")

            arch_path = docs_dir / "architecture.md"
            if arch_path.is_file() and docs_dir.is_dir():
                arch_text = arch_path.read_text(encoding="utf-8-sig", errors="replace")
                core_skip = {"architecture.md", "workflow.md", "dev-and-debug.md", "deployment.md", "backlog.md"}
                for p in sorted(docs_dir.glob("*.md")):
                    if p.name not in core_skip and p.name not in arch_text:
                        doc_warns.append(f"docs/{p.name} 未登记在 docs/architecture.md 路由表中")

            # Invoke subserver-diff.py --check-paths for markdown links & explicit repo paths
            subdiff = TOOL_DIR / "subserver-diff.py"
            if subdiff.is_file():
                cp = subprocess.run(
                    [sys.executable, "-X", "utf8", str(subdiff), "--repo", str(REPO_ROOT), "--check-paths"],
                    stdout=subprocess.PIPE,
                    stderr=subprocess.STDOUT,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    check=False,
                )
                if cp.returncode != 0:
                    for ln in cp.stdout.splitlines():
                        if ln.strip():
                            doc_errors.append(f"subserver-diff --check-paths: {ln.strip()}")

            if not doc_errors:
                print(f"[5/7] 文档防退化卫生 Linter + 路径校验：PASS（{len(doc_files)} 篇文档，0 违规，{len(doc_warns)} 告警）")
            else:
                print(f"[5/7] 文档防退化卫生 Linter + 路径校验：FAIL（{len(doc_errors)} 处违规）")
                for de in doc_errors:
                    errors.append(f"文档卫生: {de}")
            for dw in doc_warns:
                warnings_list.append(f"文档建议: {dw}")

        # [6/7] Sensitive files & core-lib diff check
        sensitive_hits: List[str] = []
        core_diff = self.get_core_lib_diff_info(force_refresh=True)
        if (REPO_ROOT / ".git").exists():
            _, st_lines = run_git_capture(["status", "--porcelain", "-uall"])
            for s_line in st_lines:
                if len(s_line) < 4:
                    continue
                path_part = s_line[3:].strip().strip('"').replace("\\", "/")
                if (
                    re.search(
                        r"(^|/)(email-service/config\.json|mdtserver/server\.properties|tools/dev-local\.json|tools/\.dev-server\.pid|\.mdt-dev-lock\.json|\.mdt-dev-server\.pid)$",
                        path_part,
                    )
                    or re.search(r"(^|/)(web-data/|scripts/data/|scripts/cache/|\.scratch/(?!README\.md$))", path_part)
                    or re.search(r"\.(mv\.db|sqlite|sqlite3|pid)$", path_part)
                ):
                    sensitive_hits.append(path_part)

        if not sensitive_hits:
            core_tag = (
                f"发现 {len(core_diff['allKtFiles'])} 个 .kt 核心库改动（committed={len(core_diff['committedKtFiles'])}, uncommitted={len(core_diff['uncommittedKtFiles'])}）"
                if core_diff["hasCoreLibChanges"]
                else "0 敏感泄漏，无 .kt 核心库改动"
            )
            print(f"[6/7] 敏感文件与核心库检查：PASS（{core_tag}）")
        else:
            print(f"[6/7] 敏感文件检查：FAIL（{len(sensitive_hits)} 个敏感/运行文件出现在 git 状态）")
            for sh in sensitive_hits:
                errors.append(f"敏感/运行文件不可入库: {sh}")

        for lw in core_diff["committedKtFiles"]:
            warnings_list.append(
                f"检测到已提交核心库改动 ({lw}，基线 {core_diff['baseRef']}@{core_diff['mergeBaseShort']}..HEAD)：严禁热重载，必须执行 verify --mode cold --clear-cache"
            )
        for lw in core_diff["uncommittedKtFiles"]:
            warnings_list.append(f"检测到未提交核心库改动 ({lw})：严禁热重载，必须执行 verify --mode cold --clear-cache")

        # [7/7] Dual-repo sync status
        sync_script = TOOL_DIR / "sync-repo.ps1"
        if REPO_LAYOUT == "mdtdo-workspace" and sync_script.is_file():
            if get_os_family() == "windows":
                pwsh_exe = shutil.which("pwsh") or shutil.which("powershell.exe")
                if pwsh_exe:
                    print("[7/7] 双仓同步状态：")
                    subprocess.run([pwsh_exe, "-NoProfile", "-File", str(sync_script), "-Action", "status", "-Brief"], check=False)
                else:
                    print("[7/7] 双仓同步状态：SKIPPED（未找到 PowerShell）")
            else:
                print("[7/7] 双仓同步状态：N/A（sync-repo.ps1 仅用于 Windows 主工作区）")
        else:
            print("[7/7] 双仓同步状态：N/A（独立插件仓库布局）")

        if warnings_list:
            print(f"\n--- 告警 ({len(warnings_list)}) ---")
            for w in warnings_list:
                print(f"  [WARN] {w}")

        self.last_static_check_result = {
            "passed": len(errors) == 0,
            "warningCount": len(warnings_list),
            "errorCount": len(errors),
            "firstError": errors[0] if errors else "",
        }

        if errors:
            print(f"\n--- 失败详情 ({len(errors)}) ---")
            for e in errors:
                print(f"  [ERR]  {e}")
            print("\n静态预检结果：FAIL")
            return False

        print("\n静态预检结果：PASS（7/7 静态规则通过；仅轻量文本预检，不编译 Kotlin，不能替代服务端冷启动）")
        if core_diff["hasCoreLibChanges"]:
            print("  [必做下一步] 检测到核心库 .kt 改动 -> 最终交付前必须执行: python tools/mdt-dev.py verify --mode cold --clear-cache")
        elif core_diff["scriptChangeCount"] > 0:
            print(f"  [必做下一步] 检测到 {core_diff['scriptChangeCount']} 个脚本文件改动 -> 最终交付前必须冷启动验收: python tools/mdt-dev.py verify --mode cold")
        return True

    # ---------- 2. Stop dev server ----------
    def stop_dev_server_internal(
        self,
        target_server_dir: str,
        wait_sec: int = 20,
        skip_lock_check: bool = False,
        clear_lock_file: bool = False,
    ) -> bool:
        if target_server_dir:
            if not skip_lock_check:
                self.assert_server_dir_can_stop(target_server_dir)
            else:
                self.assert_safe_server_dir(target_server_dir, "stop")

        dir_pid_path = self.get_pid_file_path(target_server_dir) if target_server_dir else None
        procs = self.get_server_managed_processes(target_server_dir)
        if not procs:
            if dir_pid_path and dir_pid_path.exists():
                dir_pid_path.unlink(missing_ok=True)
            if LEGACY_PID_FILE.exists():
                LEGACY_PID_FILE.unlink(missing_ok=True)
            if clear_lock_file and target_server_dir:
                self.get_lock_file_path(target_server_dir).unlink(missing_ok=True)
            print("[Stop] 未发现运行中的目标测试服进程。")
            return True

        ordered = sorted(procs, key=lambda p: 1 if str(p["Name"]).lower().startswith("java") else 0)
        for p in ordered:
            print(f"[Stop] 结束进程 PID={p['Id']} ({p['Name']}, {p['Source']})")
            terminate_process(int(p["Id"]))

        if dir_pid_path and dir_pid_path.exists():
            dir_pid_path.unlink(missing_ok=True)
        if LEGACY_PID_FILE.exists():
            LEGACY_PID_FILE.unlink(missing_ok=True)
        if clear_lock_file and target_server_dir:
            self.get_lock_file_path(target_server_dir).unlink(missing_ok=True)

        deadline = time.monotonic() + wait_sec
        still_procs: List[Dict[str, Any]] = []
        busy_game = False
        busy_sock = False
        while time.monotonic() < deadline:
            still_procs = self.get_server_managed_processes(target_server_dir)
            busy_game = test_udp_or_tcp_port_listening(self.game_port)
            busy_sock = test_tcp_port_open(self.socket_host, self.socket_port, 200)
            if not still_procs and not busy_game and not busy_sock:
                print(f"[Stop] 开发服已停止，端口 {self.game_port}/{self.socket_port} 已释放。")
                return True
            time.sleep(0.3)

        print(
            f"[WARN] 端口 {self.game_port}/{self.socket_port} 在 {wait_sec}s 后仍未完全释放"
            f"（procs={len(still_procs)}, gameBusy={busy_game}, sockBusy={busy_sock}），请手工检查。",
            file=sys.stderr,
        )
        return False

    # ---------- 3. Cold-start dev server ----------
    def start_dev_server_internal(
        self,
        effective_clear_cache: bool = False,
        effective_timeout_sec: int = 0,
        lock_handle: Optional[Dict[str, Any]] = None,
        run_report: Optional[Dict[str, Any]] = None,
        force_restart_override: bool = False,
    ) -> bool:
        srv_dir = self.get_effective_server_dir()
        self.assert_safe_server_dir(srv_dir, "start")
        self.test_server_port_consistency(srv_dir)

        use_clear_cache = bool(getattr(self.args, "clear_cache", False)) or effective_clear_cache
        cache_dir = Path(srv_dir) / "config" / "scripts" / "cache"
        has_warm_cache = cache_dir.is_dir() and any(cache_dir.rglob("*.ktc"))
        needs_full_compile = use_clear_cache or (not has_warm_cache)

        arg_startup_to = int(getattr(self.args, "startup_timeout_sec", 0) or 0)
        arg_timeout = int(getattr(self.args, "timeout", 0) or 0)
        if effective_timeout_sec > 0:
            start_timeout = effective_timeout_sec
        elif arg_startup_to > 0:
            start_timeout = arg_startup_to
        elif arg_timeout > 0:
            start_timeout = arg_timeout
        elif needs_full_compile:
            start_timeout = 300
        else:
            start_timeout = 180

        wait_lock_sec = int(getattr(self.args, "wait_lock_sec", 0) or 0)
        owned_lock = False
        active_lock = lock_handle
        if active_lock is None:
            active_lock = self.enter_server_dir_lock(srv_dir, "start", wait_lock_sec)
            owned_lock = True

        logs_dir = Path(srv_dir) / "config" / "logs"
        log0 = logs_dir / "log-0.txt"
        script_load_log = logs_dir / "script-load" / "current.log"
        script_error_log = logs_dir / "script-load" / "last-error.log"
        launcher_out = logs_dir / "dev-launcher.out.log"
        launcher_err = logs_dir / "dev-launcher.err.log"
        dir_pid_path = self.get_pid_file_path(srv_dir)
        meta: Optional[Dict[str, Any]] = None
        passed = False

        def set_start_failure(stage: str, message: str, extra_key: str = "", extra_path: str = "") -> None:
            if run_report is None:
                return
            log_map: Dict[str, str] = {}
            if meta and meta.get("consoleLog"):
                log_map["consoleLog"] = str(meta["consoleLog"])
            if script_load_log.is_file():
                log_map["scriptLoadLog"] = str(script_load_log)
            if script_error_log.is_file():
                log_map["scriptErrorLog"] = str(script_error_log)
            if log0.is_file():
                log_map["gameLog"] = str(log0)
            if launcher_err.is_file() and launcher_err.stat().st_size > 0:
                log_map["launcherErr"] = str(launcher_err)
            if extra_key and extra_path:
                log_map[extra_key] = extra_path
            run_report["failure"] = {"stage": stage, "firstError": message, "logs": log_map}

        try:
            if bool(getattr(self.args, "sync_to_server", False)):
                self.sync_repo_scripts_to_server(srv_dir)

            existing = self.get_server_managed_processes(srv_dir)
            port_busy = test_udp_or_tcp_port_listening(self.game_port) or test_tcp_port_open(self.socket_host, self.socket_port, 250)
            force_restart = bool(getattr(self.args, "force_restart", False)) or force_restart_override
            if existing or port_busy:
                if force_restart:
                    stopped = self.stop_dev_server_internal(srv_dir, wait_sec=20, skip_lock_check=True)
                    if not stopped:
                        msg = f"强制停服后端口 {self.game_port}/{self.socket_port} 仍被占用，无法启动。"
                        set_start_failure("pre-start", msg)
                        raise RuntimeError(msg)
                else:
                    msg = f"端口 {self.game_port}/{self.socket_port} 已被占用或已有开发服在运行。可先执行 stop，或传入 --force-restart。"
                    set_start_failure("pre-start", msg)
                    raise RuntimeError(msg)

            if use_clear_cache and cache_dir.is_dir():
                print(f"[Start] 清空编译缓存: {cache_dir}")
                for item in cache_dir.iterdir():
                    if item.is_dir():
                        shutil.rmtree(item, ignore_errors=True)
                    else:
                        item.unlink(missing_ok=True)

            dir_pid_path.unlink(missing_ok=True)
            LEGACY_PID_FILE.unlink(missing_ok=True)
            logs_dir.mkdir(parents=True, exist_ok=True)

            start_wall_epoch = time.time()
            fam = get_os_family()

            if fam == "windows":
                start_ps1 = Path(srv_dir) / "start-server.ps1"
                if not start_ps1.is_file():
                    msg = f"未在测试服目录找到 start-server.ps1: {start_ps1}（可从 tools/server-launchers/start-server.ps1 复制）"
                    set_start_failure("pre-start", msg)
                    raise RuntimeError(msg)
                launcher_txt = start_ps1.read_text(encoding="utf-8-sig", errors="replace")
                if "$Headless" not in launcher_txt or "$PidFile" not in launcher_txt:
                    msg = "测试服的 start-server.ps1 缺少 -Headless / -PidFile 支持，请更新为 tools/server-launchers/start-server.ps1。"
                    set_start_failure("pre-start", msg)
                    raise RuntimeError(msg)
                ps_exe = shutil.which("powershell.exe") or shutil.which("pwsh")
                if not ps_exe:
                    msg = "未找到 powershell.exe 或 pwsh。"
                    set_start_failure("pre-start", msg)
                    raise RuntimeError(msg)
                cmd = [
                    ps_exe,
                    "-NoProfile",
                    "-ExecutionPolicy",
                    "Bypass",
                    "-File",
                    str(start_ps1),
                    "-Once",
                    "-Headless",
                    "-PidFile",
                    str(dir_pid_path),
                ]
                if self.server_jar_override and "$Jar" in launcher_txt:
                    cmd.extend(["-Jar", self.server_jar_override])
                creationflags = 0x08000000  # CREATE_NO_WINDOW
                out_fh = launcher_out.open("wb")
                err_fh = launcher_err.open("wb")
                try:
                    proc = subprocess.Popen(
                        cmd,
                        cwd=srv_dir,
                        stdout=out_fh,
                        stderr=err_fh,
                        creationflags=creationflags,
                    )
                finally:
                    out_fh.close()
                    err_fh.close()
            else:
                start_sh = Path(srv_dir) / "start-server.sh"
                if not start_sh.is_file():
                    msg = f"未在测试服目录找到 start-server.sh: {start_sh}（可从 tools/server-launchers/start-server.sh 复制）"
                    set_start_failure("pre-start", msg)
                    raise RuntimeError(msg)
                launcher_txt = start_sh.read_text(encoding="utf-8-sig", errors="replace")
                if "--headless" not in launcher_txt or "--pid-file" not in launcher_txt:
                    msg = "测试服的 start-server.sh 缺少 --headless / --pid-file 支持，请更新为 tools/server-launchers/start-server.sh。"
                    set_start_failure("pre-start", msg)
                    raise RuntimeError(msg)
                bash_exe = shutil.which("bash") or "/bin/bash"
                cmd = [
                    bash_exe,
                    str(start_sh),
                    "--once",
                    "--headless",
                    "--pid-file",
                    str(dir_pid_path),
                ]
                if self.server_jar_override and "--jar" in launcher_txt:
                    cmd.extend(["--jar", self.server_jar_override])
                out_fh = launcher_out.open("wb")
                err_fh = launcher_err.open("wb")
                try:
                    proc = subprocess.Popen(
                        cmd,
                        cwd=srv_dir,
                        stdout=out_fh,
                        stderr=err_fh,
                        start_new_session=True,
                    )
                finally:
                    out_fh.close()
                    err_fh.close()

            self.update_server_dir_lock(active_lock, server_wrapper_pid=proc.pid)
            print(f"[Start] 已启动后台开发服（wrapper PID={proc.pid}，目录={srv_dir}，clearCache={use_clear_cache}，超时={start_timeout}s）...")

            t0 = time.monotonic()
            banner_line = ""
            banner_total = -1
            banner_loaded = -1
            banner_enabled = -1
            banner_errs = -1
            server_loaded = False
            ready_observed_at: Optional[float] = None
            banner_re = re.compile(r"共找到(\d+)脚本,加载成功(\d+),启用成功(\d+),出错(\d+)")

            while time.monotonic() - t0 < start_timeout:
                if meta is None:
                    cand_meta = read_json_file_safe(dir_pid_path)
                    if cand_meta and int(cand_meta.get("wrapperPid") or 0) == proc.pid:
                        meta = cand_meta
                        if meta.get("javaPid"):
                            self.update_server_dir_lock(
                                active_lock,
                                server_wrapper_pid=proc.pid,
                                server_java_pid=int(meta["javaPid"]),
                            )

                if proc.poll() is not None:
                    first_log_err = get_first_log_error_line([
                        str(meta.get("consoleLog", "")) if meta else "",
                        str(script_error_log),
                        str(launcher_err),
                    ])
                    msg = (
                        f"启动器提前退出（exit={proc.returncode}）：{first_log_err}"
                        if first_log_err
                        else f"启动器提前退出（exit={proc.returncode}）"
                    )
                    print(f"[Start] FAIL: {msg}")
                    set_start_failure("cold-start-process", msg)
                    return False

                candidate_files: List[Path] = []
                if meta and meta.get("consoleLog"):
                    candidate_files.append(Path(str(meta["consoleLog"])))
                if log0.is_file() and log0.stat().st_mtime > start_wall_epoch:
                    candidate_files.append(log0)

                for cf in candidate_files:
                    if not cf.is_file():
                        continue
                    try:
                        content = cf.read_text(encoding="utf-8", errors="replace")
                        if not banner_line:
                            bm = banner_re.search(content)
                            if bm:
                                banner_line = bm.group(0)
                                banner_total = int(bm.group(1))
                                banner_loaded = int(bm.group(2))
                                banner_enabled = int(bm.group(3))
                                banner_errs = int(bm.group(4))
                        if not server_loaded and "Server loaded." in content:
                            server_loaded = True
                    except OSError:
                        pass

                if banner_line and server_loaded:
                    if test_tcp_port_open(self.socket_host, self.socket_port, 300):
                        break
                    if ready_observed_at is None:
                        ready_observed_at = time.monotonic()
                    elif time.monotonic() - ready_observed_at >= 12.0:
                        break
                time.sleep(0.5)

            if not banner_line or not server_loaded:
                first_log_err = get_first_log_error_line([
                    str(script_error_log),
                    str(meta.get("consoleLog", "")) if meta else "",
                    str(launcher_err),
                ])
                msg = f"等待冷启动就绪超时（{start_timeout}s）：banner='{banner_line}', serverLoaded={server_loaded}"
                if first_log_err:
                    msg += f" | 首个日志错误: {first_log_err}"
                print(f"[Start] FAIL: {msg}")
                dump_path = ""
                if meta and meta.get("javaPid"):
                    jstack_exe = shutil.which("jstack")
                    if jstack_exe:
                        dump_file = logs_dir / "dev-timeout-jstack.txt"
                        try:
                            with dump_file.open("wb") as dfh:
                                subprocess.run([jstack_exe, str(meta["javaPid"])], stdout=dfh, stderr=subprocess.STDOUT, timeout=15, check=False)
                            dump_path = str(dump_file)
                            print(f"[Start] 已抓取 jstack 堆栈到: {dump_path}")
                        except Exception:
                            pass
                set_start_failure("cold-start-timeout", msg, "jstackDump", dump_path)
                return False

            # Hard evidence 2: parseable scriptdiag count via console socket
            diag_out = ""
            diag_parsed = False
            diag_total: Optional[int] = None
            diag_loaded: Optional[int] = None
            diag_enabled: Optional[int] = None
            diag_fails: Optional[int] = None
            root_commands: Optional[int] = None
            diag_err = ""

            socket_ok = test_tcp_port_open(self.socket_host, self.socket_port, 500)
            if not socket_ok:
                diag_err = (
                    f"无法连接控制台 Socket（{self.socket_host}:{self.socket_port}），缺失 scriptdiag count 与 sa listFailed 硬证据"
                    "（请检查 server.properties 的 socketInput=true 与 socketInputPort 是否一致）。"
                )
            else:
                for attempt in range(10):
                    if attempt > 0:
                        time.sleep(0.5)
                    try:
                        diag_out = clean_text_no_ansi(
                            invoke_console_socket_command("scriptdiag count", self.socket_host, self.socket_port, 3500, 600)
                        )
                        m_cnt = re.search(r"脚本统计：共(\d+)\s+加载(\d+)\s+启用(\d+)\s+失败(\d+)", diag_out)
                        m_root = re.search(r"根指令注册数=(\d+)", diag_out)
                        if m_cnt and m_root:
                            diag_parsed = True
                            diag_total = int(m_cnt.group(1))
                            diag_loaded = int(m_cnt.group(2))
                            diag_enabled = int(m_cnt.group(3))
                            diag_fails = int(m_cnt.group(4))
                            root_commands = int(m_root.group(1))
                            break
                    except Exception as exc:
                        diag_err = f"调用 scriptdiag count 失败: {exc}"
                if not diag_parsed and not diag_err:
                    preview = re.sub(r"\r?\n", " | ", diag_out).strip()
                    diag_err = f"scriptdiag count 输出不可解析（期望包含 '脚本统计：共N 加载N 启用N 失败N' 与 '根指令注册数=N'，实际: '{preview}'）"

            # Hard evidence 3: sa list + verified sentinel sa listFailed
            lf_res: Optional[Dict[str, Any]] = None
            list_failed_verified = False
            list_failed_items: List[str] = []
            list_failed_err = ""
            if socket_ok:
                lf_res = invoke_console_socket_list_failed_verified(self.socket_host, self.socket_port)
                list_failed_items = list(lf_res["ListFailedItems"])
                list_failed_verified = bool(lf_res["SaListOk"] and lf_res["SentinelReceived"])
                if not list_failed_verified or list_failed_items or lf_res["ScriptDiagFailed"] != 0:
                    list_failed_err = str(lf_res["Error"])
            else:
                list_failed_err = "控制台 Socket 不可达，无法执行 sa listFailed"

            if run_report is not None:
                m = run_report.setdefault("metrics", {})
                m["banner"] = banner_line
                m["scriptsTotal"] = banner_total
                m["scriptsLoaded"] = banner_loaded
                m["scriptsEnabled"] = banner_enabled
                m["scriptsErrors"] = banner_errs
                m["scriptDiagParsed"] = diag_parsed
                m["scriptDiagTotal"] = diag_total
                m["scriptDiagLoaded"] = diag_loaded
                m["scriptDiagEnabled"] = diag_enabled
                m["scriptDiagFailed"] = diag_fails
                m["rootCommands"] = root_commands
                m["saListVerified"] = bool(lf_res["SaListOk"]) if lf_res else False
                m["listFailedVerified"] = list_failed_verified
                m["listFailedCount"] = len(list_failed_items)
                m["listFailedItems"] = list_failed_items
                run_report["consoleLog"] = str(meta.get("consoleLog", "")) if meta else ""
                run_report["javaPid"] = int(meta.get("javaPid") or 0) if meta else 0

            fail_reasons: List[str] = []
            if banner_total <= 0 or banner_errs != 0:
                fail_reasons.append(f"启动汇总异常：{banner_line}（要求 scriptsTotal>0 且 出错0）")
            if not socket_ok:
                fail_reasons.append(diag_err)
            else:
                if not diag_parsed:
                    fail_reasons.append(diag_err)
                elif diag_fails != 0:
                    fail_reasons.append(f"scriptdiag count 报告失败数={diag_fails}（要求为 0）")
                elif (root_commands or 0) <= 0:
                    fail_reasons.append(f"scriptdiag count 报告根指令注册数={root_commands}（要求 > 0）")

                if not list_failed_verified:
                    fail_reasons.append(f"sa listFailed 未确认执行完成：{list_failed_err}")
                elif list_failed_items or (lf_res and lf_res["ScriptDiagFailed"] != 0):
                    fail_reasons.append(f"sa listFailed / scriptdiag failed 报告存在故障脚本：{list_failed_err}")

            elapsed_sec = round(time.monotonic() - t0, 1)
            if fail_reasons:
                first_reason = fail_reasons[0]
                first_log_err = get_first_log_error_line([
                    str(script_error_log),
                    str(meta.get("consoleLog", "")) if meta else "",
                ])
                if banner_errs != 0 and first_log_err:
                    first_reason += f" | 首个日志错误: {first_log_err}"
                print(f"[Start] 冷启动硬证据门禁 FAIL（{elapsed_sec}s）：{first_reason}")
                set_start_failure("cold-start-diagnostics", first_reason)
                return False

            j_pid = int(meta.get("javaPid") or 0) if meta else 0
            print(
                f"[Start] 冷启动三项硬证据全部通过（{elapsed_sec}s | PID={j_pid} | {banner_line} | "
                f"scriptdiag 失败0/根指令={root_commands} | sa listFailed=空(已确认执行)）"
            )
            passed = True
            return True
        finally:
            if owned_lock:
                self.exit_server_dir_lock(active_lock, keep_if_server_running=passed)

    # ---------- 4. Hot reload ----------
    def invoke_hot_reload_internal(self, skip_static_check: bool = False, run_report: Optional[Dict[str, Any]] = None) -> bool:
        srv_dir = self.get_effective_server_dir()
        self.assert_safe_server_dir(srv_dir, "reload")
        self.test_server_port_consistency(srv_dir)

        raw_scripts = list(getattr(self.args, "scripts", []) or [])
        script_list: List[str] = []
        for item in raw_scripts:
            for part in str(item).split(","):
                t = part.strip()
                if t:
                    script_list.append(t)
        if not script_list:
            raise RuntimeError("请通过 --scripts 或位置参数指定至少一个脚本 ID（例如 wayzer/cmds/scriptDiag）。")

        core_diff = self.get_core_lib_diff_info(force_refresh=True)
        if core_diff["hasCoreLibChanges"]:
            kt_list = ", ".join(core_diff["allKtFiles"])
            msg = f"检测到 .kt 核心库改动（committed={len(core_diff['committedKtFiles'])}, uncommitted={len(core_diff['uncommittedKtFiles'])}: {kt_list}），严禁热重载，请执行: verify --mode cold --clear-cache"
            if run_report is not None:
                run_report["failure"] = {"stage": "core-lib-guard", "firstError": msg, "logs": {}}
            raise RuntimeError(msg)

        for sid in script_list:
            if sid.endswith(".kt"):
                msg = f"禁止对 .kt 库文件执行热重载（{sid}），请使用: verify --mode cold --clear-cache"
                if run_report is not None:
                    run_report["failure"] = {"stage": "core-lib-guard", "firstError": msg, "logs": {}}
                raise RuntimeError(msg)

        if not (skip_static_check or bool(getattr(self.args, "skip_check", False))):
            if not self.invoke_static_checks():
                msg = "静态体检未通过，已中止热重载。"
                if run_report is not None:
                    run_report["failure"] = {"stage": "static-check", "firstError": msg, "logs": {}}
                raise RuntimeError(msg)

        wait_lock_sec = int(getattr(self.args, "wait_lock_sec", 0) or 0)
        timeout_sec = int(getattr(self.args, "timeout", 120) or 120)
        lock_handle = self.enter_server_dir_lock(srv_dir, "reload", wait_lock_sec)
        try:
            if bool(getattr(self.args, "sync_to_server", False)):
                self.sync_repo_scripts_to_server(srv_dir)

            if not test_tcp_port_open(self.socket_host, self.socket_port, 500):
                msg = f"开发服控制台 Socket ({self.socket_host}:{self.socket_port}) 未监听，请先运行 start。"
                if run_report is not None:
                    run_report["failure"] = {"stage": "reload-socket", "firstError": msg, "logs": {}}
                raise RuntimeError(msg)

            reload_log = Path(srv_dir) / "config" / "logs" / "script-load" / "current.log"
            if bool(getattr(self.args, "scan", False)):
                print("[Reload] 执行 sa scan...")
                scan_out = clean_text_no_ansi(invoke_console_socket_command("sa scan", self.socket_host, self.socket_port, 3000, 600))
                if scan_out.strip():
                    print(scan_out)

            all_ok = True
            first_err = ""
            for sid in script_list:
                norm_id = sid.strip("/").replace("\\", "/")
                if norm_id.endswith(".kts"):
                    norm_id = norm_id[:-4]
                offset = reload_log.stat().st_size if reload_log.is_file() else 0
                print(f"[Reload] sa load {norm_id}")
                cmd_echo = clean_text_no_ansi(
                    invoke_console_socket_command(f"sa load {norm_id}", self.socket_host, self.socket_port, 3000, 600)
                )
                if cmd_echo.strip():
                    print(f"  echo: {cmd_echo}")

                t0 = time.monotonic()
                saw_activity = False
                done = False
                while time.monotonic() - t0 < timeout_sec:
                    if reload_log.is_file():
                        cur_len = reload_log.stat().st_size
                        if cur_len > offset:
                            saw_activity = True
                            with reload_log.open("rb") as fh:
                                fh.seek(offset)
                                delta = fh.read().decode("utf-8", errors="replace")
                            if re.search(r"加载模块|启用脚本|无法启用|编译.*失败|加载失败", delta):
                                time.sleep(1.2)
                                done = True
                                break
                    if not saw_activity and (time.monotonic() - t0) >= 2.5:
                        done = True
                        break
                    time.sleep(0.25)

                state_out = clean_text_no_ansi(
                    invoke_console_socket_command(f"scriptdiag state {norm_id}", self.socket_host, self.socket_port, 3000, 600)
                )
                print(f"  state: {re.sub(r'\\r?\\n', ' | ', state_out).strip()}")
                if not done or "Enabled" not in state_out or "failReason=无" not in state_out:
                    all_ok = False
                    if not first_err:
                        first_err = f"{norm_id} 未处于健康 Enabled 状态"
                    print(f"  [FAIL] {norm_id} 未处于健康 Enabled 状态")

            diag_out = clean_text_no_ansi(
                invoke_console_socket_command("scriptdiag count", self.socket_host, self.socket_port, 3000, 600)
            )
            m_cnt = re.search(r"脚本统计：共(\d+)\s+加载(\d+)\s+启用(\d+)\s+失败(\d+)", diag_out)
            m_root = re.search(r"根指令注册数=(\d+)", diag_out)
            diag_fails = int(m_cnt.group(4)) if m_cnt else -1
            root_cmds = int(m_root.group(1)) if m_root else -1

            lf_res = invoke_console_socket_list_failed_verified(self.socket_host, self.socket_port)
            lf_ok = bool(lf_res["SaListOk"] and lf_res["SentinelReceived"] and not lf_res["ListFailedItems"] and lf_res["ScriptDiagFailed"] == 0)

            print(f"  scriptdiag : {re.sub(r'\\r?\\n', ' | ', diag_out).strip()}")
            print(f"  listFailed : {'(空，已确认执行)' if lf_ok else lf_res['Error']}")

            if diag_fails != 0 or root_cmds <= 0 or not lf_ok:
                all_ok = False
                if not first_err:
                    first_err = f"scriptdiag count 失败或不可解析（diagFails={diag_fails}）" if diag_fails != 0 else str(lf_res["Error"])

            if run_report is not None:
                m = run_report.setdefault("metrics", {})
                m["reloadedScripts"] = len(script_list)
                m["scriptDiagFailed"] = diag_fails
                m["rootCommands"] = root_cmds
                m["listFailedVerified"] = bool(lf_res["SaListOk"] and lf_res["SentinelReceived"])
                m["listFailedCount"] = len(lf_res["ListFailedItems"])
                if not all_ok:
                    run_report["failure"] = {
                        "stage": "hot-reload",
                        "firstError": first_err,
                        "logs": {"scriptLoadLog": str(reload_log)},
                    }
            return all_ok
        finally:
            self.exit_server_dir_lock(lock_handle, keep_if_server_running=True)

    # ---------- 5. Command Handlers ----------
    def cmd_status(self) -> int:
        print(f"=== MDT DO 本地开发环境状态（布局: {REPO_LAYOUT} | OS={get_os_family()} | mdt-dev.py）===")
        srv_dir = self.get_effective_server_dir(required=False)
        print(f"  测试服目录 : {srv_dir or '(未配置)'}")

        if srv_dir and Path(srv_dir).is_dir():
            lock_st = self.get_server_dir_lock_status(srv_dir)
            if not lock_st["Exists"]:
                lock_desc = "空闲（无锁）"
            elif lock_st["IsForeignActive"]:
                lock_desc = "被其他工作树占用 -> " + self.format_lock_holder_summary(lock_st)
            elif lock_st["IsActive"]:
                lock_desc = "本工作区占用中 -> " + self.format_lock_holder_summary(lock_st)
            else:
                lock_desc = "陈旧死锁（下次操作自动清理） -> " + self.format_lock_holder_summary(lock_st)
            print(f"  目录占用锁 : {lock_desc}")
            self.test_server_port_consistency(srv_dir)

        procs = self.get_server_managed_processes(srv_dir) if srv_dir else []
        proc_desc = ", ".join(f"{p['Name']}#{p['Id']}" for p in procs) if procs else "无"
        print(f"  托管进程   : {proc_desc}")
        print(f"  游戏端口   : {self.game_port} -> {'LISTENING' if test_udp_or_tcp_port_listening(self.game_port) else '空闲'}")
        sock_open = test_tcp_port_open(self.socket_host, self.socket_port, 300)
        print(f"  命令Socket : {self.socket_host}:{self.socket_port} -> {'可达' if sock_open else '未监听'}")
        if get_os_family() == "windows":
            print(f"  Web 门户   : 127.0.0.1:8090 -> {'运行中' if test_tcp_port_open('127.0.0.1', 8090, 200) else '未监听'}")
            print(f"  邮件服务   : 127.0.0.1:40150 -> {'运行中' if test_tcp_port_open('127.0.0.1', 40150, 200) else '未监听'}")
        else:
            print("  Web/邮件   : N/A（Windows 专属 PowerShell HttpListener 服务）")

        if sock_open:
            try:
                diag_out = clean_text_no_ansi(invoke_console_socket_command("scriptdiag count", self.socket_host, self.socket_port, 2500, 500))
                failed_out = filter_list_failed_output(invoke_console_socket_command("sa listFailed", self.socket_host, self.socket_port, 2500, 500))
                print(f"  scriptdiag : {re.sub(r'\\r?\\n', ' | ', diag_out).strip()}")
                print(f"  listFailed : {re.sub(r'\\r?\\n', ' | ', failed_out).strip() if failed_out else '(空)'}")
            except Exception as exc:
                print(f"  Socket诊断 : 读取失败 ({exc})")
        return 0

    def cmd_env_check(self) -> int:
        srv_dir = self.get_effective_server_dir(required=False)
        props = read_server_properties(srv_dir) if srv_dir else {}
        env_info = self.get_environment_summary(srv_dir)
        git_ctx = get_git_context()
        plat_caps = get_platform_capabilities()

        srv_path = Path(srv_dir) if srv_dir else None
        srv_exists = bool(srv_path and srv_path.is_dir())
        has_ps1_launcher = bool(srv_exists and (srv_path / "start-server.ps1").is_file())
        has_sh_launcher = bool(srv_exists and (srv_path / "start-server.sh").is_file())
        has_props = bool(srv_exists and (srv_path / "server.properties").is_file())
        libs_dir = (srv_path / "libs") if srv_path else None
        libs_jar_count = len(list(libs_dir.glob("*.jar"))) if (libs_dir and libs_dir.is_dir()) else 0
        socket_enabled = bool(re.match(r"^(true|1|yes|on)$", get_server_prop_value(props, ["socketInput"], "false"), re.IGNORECASE))

        node_exe = shutil.which("node")
        node_ver = "missing"
        if node_exe:
            try:
                cp = subprocess.run([node_exe, "--version"], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=5, check=False)
                node_ver = cp.stdout.strip() or "available"
            except Exception:
                node_ver = "available"

        pwsh_exe = shutil.which("pwsh")
        winps_exe = shutil.which("powershell.exe") if get_os_family() == "windows" else None

        issues: List[str] = []
        if env_info["java"] == "unknown":
            issues.append("未检测到可用 Java（需 Java 21+）")
        if srv_dir and not srv_exists:
            issues.append(f"配置的测试服目录不存在: {srv_dir}")
        if srv_exists:
            if env_info["serverJar"] == "N/A":
                issues.append("测试服目录未检测到 server-*.jar")
            if env_info["scriptAgentJar"] == "N/A":
                issues.append("测试服 config/mods/ 未检测到 ScriptAgent*.jar")
            if get_os_family() == "windows" and not has_ps1_launcher:
                issues.append("测试服缺少 start-server.ps1（可从 tools/server-launchers/start-server.ps1 复制）")
            if get_os_family() != "windows" and not has_sh_launcher:
                issues.append("测试服缺少 start-server.sh（可从 tools/server-launchers/start-server.sh 复制）")
            if not has_props:
                issues.append("测试服缺少 server.properties（可从 tools/server-launchers/server.properties.example 复制）")
            elif not socket_enabled:
                issues.append("测试服 server.properties 未开启 socketInput=true")

        os_fam = env_info["osFamily"]
        untested: List[str] = []
        if env_info["database"] == "H2":
            untested.append("PostgreSQL 数据库路径（当前配置为 H2）")
        elif env_info["database"] == "PostgreSQL":
            untested.append("H2 文件库路径（当前配置为 PostgreSQL）")
        if env_info["serverJar"] != "N/A" and "B513" not in str(env_info["serverJar"]):
            untested.append(f"MindustryX B513 生产基线版本（当前 JAR 为 {env_info['serverJar']}）")
        if os_fam == "windows":
            untested.append("macOS 平台实机验证（当前运行于 Windows）")
        elif os_fam == "macos":
            untested.append("Windows 生产平台专属能力（smoke-web / smoke-email / updater/*.ps1 / trafficMonitor.kts netstat -e，当前运行于 macOS）")
        else:
            untested.append("Windows 生产平台专属能力与 macOS 平台实机验证（当前运行于 Linux）")

        report: Dict[str, Any] = {
            "schemaVersion": 1,
            "action": "env-check",
            "checkedAt": now_local_iso(),
            "readyForColdVerify": len(issues) == 0 and srv_exists,
            "git": git_ctx,
            "environment": env_info,
            "dependencies": {
                "python": platform.python_version(),
                "java": env_info["java"],
                "node": node_ver,
                "pwsh": bool(pwsh_exe),
                "windowsPowerShell": bool(winps_exe),
                "git": bool(shutil.which("git")),
            },
            "serverDirectoryCheck": {
                "configured": bool(srv_dir),
                "exists": srv_exists,
                "path": srv_dir or None,
                "serverJar": env_info["serverJar"],
                "scriptAgentJar": env_info["scriptAgentJar"],
                "libsJarCount": libs_jar_count,
                "hasStartServerPs1": has_ps1_launcher,
                "hasStartServerSh": has_sh_launcher,
                "hasServerProperties": has_props,
                "socketInputEnabled": socket_enabled,
                "databaseType": env_info["database"],
            },
            "platformCapabilities": plat_caps,
            "issues": issues,
            "untested": untested,
        }

        if bool(getattr(self.args, "json", False)):
            print(json.dumps(report, ensure_ascii=False, indent=2))
        else:
            print("=== MDT DO 跨平台开发环境自检（env-check）===")
            print(f"  宿主机 OS  : {env_info['os']} (osFamily={env_info['osFamily']})")
            print(f"  运行工具   : Python {platform.python_version()} | Node={node_ver} | pwsh={bool(pwsh_exe)} | WinPS={bool(winps_exe)}")
            print(f"  Java       : {env_info['java']}")
            print(f"  仓库布局   : {REPO_LAYOUT} | branch={git_ctx['branch'] or 'N/A'} | head={git_ctx['headShort'] or 'N/A'}")
            print(f"  测试服目录 : {srv_dir or '(未配置)'} (exists={srv_exists})")
            print(f"  核心产物   : JAR={env_info['serverJar']} | ScriptAgent={env_info['scriptAgentJar']} | libs={libs_jar_count} jars")
            print(f"  启动器/配置: start-server.ps1={has_ps1_launcher} | start-server.sh={has_sh_launcher} | server.properties={has_props} | socketInput={socket_enabled}")
            print(f"  数据库类型 : {env_info['database']}（明确区分 H2 与 PostgreSQL）")
            print("  Windows专属: " + " ; ".join(WINDOWS_ONLY_CAPABILITIES))
            print("  跨平台能力 : " + " ; ".join(CROSS_PLATFORM_CAPABILITIES))
            if issues:
                print("  缺失/问题  :")
                for iss in issues:
                    print(f"    - {iss}")
            else:
                print(f"  冷启动就绪 : {report['readyForColdVerify']}")
            if untested:
                print(f"  未覆盖标注 : {'；'.join(untested)}")

        summary_json = getattr(self.args, "summary_json", "") or ""
        if summary_json:
            out_p = Path(summary_json)
            out_p.parent.mkdir(parents=True, exist_ok=True)
            out_p.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        return 0

    def cmd_check(self) -> int:
        ok = self.invoke_static_checks()
        core_diff = self.get_core_lib_diff_info()
        last = self.last_static_check_result or {}
        metrics = {
            "staticCheckRuns": self.static_check_run_count,
            "staticCheckPassed": ok,
            "staticWarnings": last.get("warningCount", 0),
            "staticErrors": last.get("errorCount", 0),
        }
        fail_obj = (
            {"stage": "static-check", "firstError": last.get("firstError") or "静态预检失败", "logs": {}}
            if not ok
            else None
        )
        untested = [
            "服务端冷启动与 Kotlin 脚本编译（check 仅做轻量文本扫描）",
            "Web 门户冒烟（smoke-web）",
            "邮件服务冒烟（smoke-email）",
            "菜单可视化预览（menu-preview）",
        ]
        summary = self.new_verification_summary("check", "check", ok, core_lib_diff=core_diff, metrics=metrics, untested=untested, failure=fail_obj)
        self.write_verification_summary(summary, getattr(self.args, "summary_json", "") or "")
        return 0 if ok else 1

    def cmd_start(self) -> int:
        srv_dir = ""
        core_diff = self.get_core_lib_diff_info(force_refresh=True)
        run_report: Dict[str, Any] = {"metrics": {}, "failure": None}
        clear_cache = bool(getattr(self.args, "clear_cache", False))
        scope = "cold+clearCache" if clear_cache else "cold"
        ok = False
        try:
            srv_dir = self.get_effective_server_dir()
            if core_diff["hasCoreLibChanges"] and not clear_cache:
                print(f"[WARN] 检测到 .kt 核心库改动（{', '.join(core_diff['allKtFiles'])}），建议使用 --clear-cache 或执行 verify --mode cold。", file=sys.stderr)
            ok = self.start_dev_server_internal(effective_clear_cache=clear_cache, run_report=run_report)
        except Exception as exc:
            ok = False
            if run_report["failure"] is None:
                run_report["failure"] = {"stage": "start", "firstError": str(exc), "logs": {}}

        untested = ["静态预检（check）", "Web 门户冒烟（smoke-web）", "邮件服务冒烟（smoke-email）", "菜单可视化预览（menu-preview）", "真实客户端联机交互"]
        summary = self.new_verification_summary("start", scope, ok, srv_dir, core_diff, run_report["metrics"], untested, run_report["failure"])
        self.write_verification_summary(summary, getattr(self.args, "summary_json", "") or "")
        return 0 if ok else 1

    def cmd_stop(self) -> int:
        try:
            srv_dir = self.get_effective_server_dir()
            timeout = min(int(getattr(self.args, "timeout", 30) or 30), 30)
            ok = self.stop_dev_server_internal(srv_dir, wait_sec=timeout, clear_lock_file=True)
            return 0 if ok else 1
        except Exception as exc:
            print(f"[Stop] FAIL: {exc}")
            return 1

    def cmd_send(self) -> int:
        cmd_str = getattr(self.args, "command_text", "") or ""
        if not cmd_str.strip():
            print('请提供要执行的控制台指令，例如: python tools/mdt-dev.py cmd "scriptdiag count"', file=sys.stderr)
            return 1
        wait_ms = int(getattr(self.args, "wait_ms", 2500) or 2500)
        idle_ms = int(getattr(self.args, "idle_ms", 600) or 600)
        resp = invoke_console_socket_command(cmd_str, self.socket_host, self.socket_port, wait_ms, idle_ms)
        cleaned = clean_text_no_ansi(resp)
        if cleaned.strip():
            print(cleaned)
        return 0

    def cmd_reload(self) -> int:
        srv_dir = ""
        core_diff = self.get_core_lib_diff_info(force_refresh=True)
        run_report: Dict[str, Any] = {"metrics": {}, "failure": None}
        ok = False
        try:
            srv_dir = self.get_effective_server_dir()
            ok = self.invoke_hot_reload_internal(run_report=run_report)
        except Exception as exc:
            ok = False
            if run_report["failure"] is None:
                run_report["failure"] = {"stage": "reload", "firstError": str(exc), "logs": {}}

        run_report["metrics"]["staticCheckRuns"] = self.static_check_run_count
        untested = ["全量冷启动验收（verify --mode cold）", "Web 门户冒烟（smoke-web）", "邮件服务冒烟（smoke-email）", "菜单可视化预览（menu-preview）"]
        summary = self.new_verification_summary("reload", "hot", ok, srv_dir, core_diff, run_report["metrics"], untested, run_report["failure"])
        self.write_verification_summary(summary, getattr(self.args, "summary_json", "") or "")
        return 0 if ok else 1

    def cmd_logs(self) -> int:
        srv_dir = self.get_effective_server_dir()
        logs_dir = Path(srv_dir) / "config" / "logs"
        kind = getattr(self.args, "log_type", "console") or "console"
        tail = int(getattr(self.args, "tail", 80) or 80)

        if kind == "game":
            fp = logs_dir / "log-0.txt"
            if not fp.is_file():
                fp = logs_dir / "last.log"
        elif kind == "script":
            fp = logs_dir / "script-load" / "current.log"
            if not fp.is_file():
                fp = logs_dir / "script-load" / "last.log"
        elif kind == "error":
            fp = logs_dir / "script-load" / "last-error.log"
        else:
            consoles = sorted((p for p in logs_dir.glob("console-*.log") if p.is_file()), key=lambda p: p.stat().st_mtime, reverse=True)
            fp = consoles[0] if consoles else (logs_dir / "log-0.txt")

        if not fp.is_file():
            print(f"[WARN] 未找到日志文件: {fp}", file=sys.stderr)
            return 1
        lines = fp.read_text(encoding="utf-8", errors="replace").splitlines()
        print(f"=== {fp} (最后 {tail} 行) ===")
        for ln in lines[-tail:]:
            print(ln)
        return 0

    def cmd_verify(self) -> int:
        mode = getattr(self.args, "mode", "cold") or "cold"
        clear_cache_arg = bool(getattr(self.args, "clear_cache", False))
        keep_running = bool(getattr(self.args, "keep_running", False))
        skip_check = bool(getattr(self.args, "skip_check", False))
        wait_lock_sec = int(getattr(self.args, "wait_lock_sec", 0) or 0)

        srv_dir = ""
        core_diff: Optional[Dict[str, Any]] = None
        run_report: Dict[str, Any] = {"metrics": {}, "failure": None}
        scope = "hot" if mode == "hot" else ("cold+clearCache" if clear_cache_arg else "cold")
        ok_final = False

        try:
            core_diff = self.get_core_lib_diff_info(force_refresh=True)
            if mode == "hot":
                if core_diff["hasCoreLibChanges"]:
                    kt_list = ", ".join(core_diff["allKtFiles"])
                    msg = f"检测到基线..HEAD 或工作区存在 .kt 核心库改动（{kt_list}），verify --mode hot 已直接拒绝；请执行 verify --mode cold --clear-cache。"
                    run_report["failure"] = {"stage": "core-lib-guard", "firstError": msg, "logs": {}}
                    raise RuntimeError(msg)
                if not getattr(self.args, "scripts", None):
                    msg = "verify --mode hot 必须通过 --scripts 指定要热重载的 .kts 脚本 ID。"
                    run_report["failure"] = {"stage": "verify-args", "firstError": msg, "logs": {}}
                    raise RuntimeError(msg)
                srv_dir = self.get_effective_server_dir()
                self.assert_safe_server_dir(srv_dir, "verify")

                ok_check = True if skip_check else self.invoke_static_checks()
                run_report["metrics"]["staticCheckRuns"] = self.static_check_run_count
                run_report["metrics"]["staticCheckPassed"] = ok_check
                if not ok_check:
                    err_txt = (self.last_static_check_result or {}).get("firstError") or "静态预检未通过"
                    run_report["failure"] = {"stage": "static-check", "firstError": err_txt, "logs": {}}
                else:
                    ok_final = self.invoke_hot_reload_internal(skip_static_check=True, run_report=run_report)
            else:
                srv_dir = self.get_effective_server_dir()
                self.assert_safe_server_dir(srv_dir, "verify")

                lock_handle = self.enter_server_dir_lock(srv_dir, "verify", wait_lock_sec)
                started_server = False
                try:
                    effective_clear_cache = clear_cache_arg
                    if core_diff["hasCoreLibChanges"] and not effective_clear_cache:
                        effective_clear_cache = True
                        core_diff["clearCacheEffective"] = True
                        core_diff["clearCacheAutoUpgraded"] = True
                        kt_list = ", ".join(core_diff["allKtFiles"])
                        core_diff["upgradeReason"] = f"检测到 .kt 核心库改动（{kt_list}），自动升级为清缓存冷启动"
                        print(f"[Verify] {core_diff['upgradeReason']}（避免命中旧 .ktc 缓存）")
                    scope = "cold+clearCache" if effective_clear_cache else "cold"

                    ok_check = True if skip_check else self.invoke_static_checks()
                    run_report["metrics"]["staticCheckRuns"] = self.static_check_run_count
                    run_report["metrics"]["staticCheckPassed"] = ok_check
                    if self.last_static_check_result:
                        run_report["metrics"]["staticWarnings"] = self.last_static_check_result["warningCount"]
                        run_report["metrics"]["staticErrors"] = self.last_static_check_result["errorCount"]

                    if not ok_check:
                        err_txt = (self.last_static_check_result or {}).get("firstError") or "静态预检未通过"
                        run_report["failure"] = {"stage": "static-check", "firstError": err_txt, "logs": {}}
                    else:
                        started_server = True
                        ok_final = self.start_dev_server_internal(
                            effective_clear_cache=effective_clear_cache,
                            lock_handle=lock_handle,
                            run_report=run_report,
                            force_restart_override=True,
                        )
                finally:
                    if started_server and not keep_running:
                        self.stop_dev_server_internal(srv_dir, wait_sec=20, skip_lock_check=True)
                    self.exit_server_dir_lock(lock_handle, keep_if_server_running=(keep_running and ok_final))
        except Exception as exc:
            ok_final = False
            if run_report["failure"] is None:
                run_report["failure"] = {"stage": "verify", "firstError": str(exc), "logs": {}}

        if mode == "hot":
            untested = [
                "全量冷启动验证（verify --mode cold）",
                "Web 门户冒烟（smoke-web）",
                "邮件服务冒烟（smoke-email）",
                "菜单可视化预览（menu-preview）",
                "真实客户端联机交互",
            ]
        else:
            untested = [
                "Web 门户冒烟（smoke-web）",
                "邮件服务冒烟（smoke-email）",
                "菜单可视化预览（menu-preview）",
                "真实客户端联机交互",
            ]
        summary = self.new_verification_summary("verify", scope, ok_final, srv_dir, core_diff, run_report["metrics"], untested, run_report["failure"])
        self.write_verification_summary(summary, getattr(self.args, "summary_json", "") or "")
        return 0 if ok_final else 1

    def cmd_subserver(self, action: str) -> int:
        subdiff = TOOL_DIR / "subserver-diff.py"
        if not subdiff.is_file():
            print(f"未找到 {subdiff}", file=sys.stderr)
            return 1
        cmd = [
            sys.executable,
            "-X",
            "utf8",
            str(subdiff),
            "--repo",
            str(REPO_ROOT),
            "--main",
            getattr(self.args, "main_ref", "main"),
            "--sub",
            getattr(self.args, "sub_ref", "mdc-do"),
        ]
        if action == "sync-subserver":
            main_base = getattr(self.args, "main_base", "")
            cand_dir = getattr(self.args, "candidate_dir", "")
            if not main_base or not cand_dir:
                print("请指定 --main-base 和 --candidate-dir。", file=sys.stderr)
                return 1
            cmd.extend(["--main-base", main_base, "--prepare-candidate", cand_dir])
        if bool(getattr(self.args, "json", False)):
            cmd.append("--json")
        return subprocess.run(cmd, check=False).returncode


def add_common_server_args(p: argparse.ArgumentParser) -> None:
    p.add_argument("--server-dir", default="", help="隔离测试服目录（覆盖 MDT_SERVER_DIR 与 tools/dev-local.json）")
    p.add_argument("--socket-host", default="", help="控制台 Socket 主机（默认 127.0.0.1）")
    p.add_argument("--socket-port", type=int, default=0, help="控制台 Socket 端口（默认 6859）")
    p.add_argument("--game-port", type=int, default=0, help="游戏服务端口（默认 6567）")
    p.add_argument("--server-jar", default="", help="可选覆盖服务端 JAR 文件名/路径")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="mdt-dev.py",
        description="MDT DO 跨平台标准化开发调试与验收工具（Windows / macOS / Linux，纯标准库）",
    )
    sub = parser.add_subparsers(dest="action")

    # status
    p_st = sub.add_parser("status", help="查看测试服目录锁、进程、端口与在线诊断状态")
    add_common_server_args(p_st)

    # env-check
    p_env = sub.add_parser("env-check", help="盘点本机运行环境、Java/JAR/ScriptAgent/DB 与平台专属能力")
    add_common_server_args(p_env)
    p_env.add_argument("--json", action="store_true", help="输出标准 JSON 格式")
    p_env.add_argument("--summary-json", default="", help="将自检 JSON 写入指定路径")

    # check
    p_chk = sub.add_parser("check", help="纯 Python 轻量静态预检 + subserver-diff 路径检查 + 核心库差异识别")
    add_common_server_args(p_chk)
    p_chk.add_argument("--base-ref", default="", help="核心库差异比较基线（默认自动取 main/mdc-do merge-base）")
    p_chk.add_argument("--skip-doc-lint", action="store_true", help="跳过文档卫生检查")
    p_chk.add_argument("--summary-json", default="", help="导出 schemaVersion 1 验收摘要 JSON")

    # start
    p_start = sub.add_parser("start", help="非阻塞冷启动测试服并强制校验三项硬证据")
    add_common_server_args(p_start)
    p_start.add_argument("--clear-cache", action="store_true", help="启动前清空 config/scripts/cache")
    p_start.add_argument("--force-restart", action="store_true", help="若已有本工作区运行中测试服则先停服再启")
    p_start.add_argument("--sync-to-server", action="store_true", help="启动前镜像 scripts/ 与同步 assets/ 到测试服")
    p_start.add_argument("--startup-timeout-sec", type=int, default=0, help="冷启动等待超时秒数（默认 180s / 清缓存 300s）")
    p_start.add_argument("--timeout", type=int, default=0, help="兼容超时参数（秒）")
    p_start.add_argument("--wait-lock-sec", type=int, default=0, help="遇跨工作树占用锁时排队等待秒数")
    p_start.add_argument("--base-ref", default="", help="核心库差异比较基线")
    p_start.add_argument("--summary-json", default="", help="导出 schemaVersion 1 验收摘要 JSON")

    # stop
    p_stop = sub.add_parser("stop", help="精准停止本工作区占用的测试服并释放目录锁（拒绝跨工作树误杀）")
    add_common_server_args(p_stop)
    p_stop.add_argument("--timeout", type=int, default=30, help="等待端口释放超时（秒）")

    # cmd
    p_cmd = sub.add_parser("cmd", help="通过控制台 Socket 发送 UTF-8 无 BOM 指令")
    add_common_server_args(p_cmd)
    p_cmd.add_argument("command_text", nargs="?", default="", help="要发送的控制台指令")
    p_cmd.add_argument("--command", dest="command_flag", default="", help="同位置参数")
    p_cmd.add_argument("--wait-ms", type=int, default=2500, help="最大等待回显毫秒数")
    p_cmd.add_argument("--idle-ms", type=int, default=600, help="回显空闲判定毫秒数")

    # reload
    p_rel = sub.add_parser("reload", help="先静态体检与核心库门禁再热重载 .kts 脚本")
    add_common_server_args(p_rel)
    p_rel.add_argument("pos_scripts", nargs="*", help="脚本 ID 列表")
    p_rel.add_argument("--scripts", action="append", default=[], help="脚本 ID（可逗号分隔或重复传入）")
    p_rel.add_argument("--scan", action="store_true", help="重载前执行 sa scan")
    p_rel.add_argument("--sync-to-server", action="store_true", help="重载前镜像脚本到测试服")
    p_rel.add_argument("--base-ref", default="", help="核心库差异比较基线")
    p_rel.add_argument("--wait-lock-sec", type=int, default=0, help="遇锁排队等待秒数")
    p_rel.add_argument("--skip-check", action="store_true", help="跳过静态体检")
    p_rel.add_argument("--skip-doc-lint", action="store_true", help="跳过文档卫生检查")
    p_rel.add_argument("--timeout", type=int, default=120, help="热重载等待超时秒数")
    p_rel.add_argument("--summary-json", default="", help="导出 schemaVersion 1 验收摘要 JSON")

    # verify
    p_ver = sub.add_parser("verify", help="标准交付前一键验收（与 mdt-dev.ps1 同口径锁/硬证据/摘要协议）")
    add_common_server_args(p_ver)
    p_ver.add_argument("--mode", choices=["cold", "hot"], default="cold", help="验收模式（默认 cold）")
    p_ver.add_argument("--clear-cache", action="store_true", help="清缓存全量重编")
    p_ver.add_argument("--sync-to-server", action="store_true", help="镜像仓库 scripts/ 到测试服")
    p_ver.add_argument("--scripts", action="append", default=[], help="hot 模式目标脚本 ID")
    p_ver.add_argument("--scan", action="store_true", help="hot 模式先执行 sa scan")
    p_ver.add_argument("--base-ref", default="", help="核心库差异比较基线")
    p_ver.add_argument("--wait-lock-sec", type=int, default=0, help="遇锁排队等待秒数")
    p_ver.add_argument("--startup-timeout-sec", type=int, default=0, help="冷启动等待超时秒数")
    p_ver.add_argument("--timeout", type=int, default=0, help="兼容超时参数")
    p_ver.add_argument("--summary-json", default="", help="导出 schemaVersion 1 验收摘要 JSON")
    p_ver.add_argument("--keep-running", action="store_true", help="验收通过后保持开发服运行并持有目录锁")
    p_ver.add_argument("--skip-check", action="store_true", help="跳过静态预检")
    p_ver.add_argument("--skip-doc-lint", action="store_true", help="跳过文档卫生检查")

    # logs
    p_logs = sub.add_parser("logs", help="查看最新控制台/游戏/脚本加载/错误日志")
    add_common_server_args(p_logs)
    p_logs.add_argument("--type", dest="log_type", choices=["console", "game", "script", "error"], default="console")
    p_logs.add_argument("--tail", type=int, default=80)

    # diff-subserver / sync-subserver
    p_diff = sub.add_parser("diff-subserver", help="只读比较主/分服提交差异（调用 tools/subserver-diff.py）")
    p_diff.add_argument("--main-ref", default="main")
    p_diff.add_argument("--sub-ref", default="mdc-do")
    p_diff.add_argument("--json", action="store_true")

    p_sync = sub.add_parser("sync-subserver", help="在独立工作树生成分服候选合并（调用 tools/subserver-diff.py）")
    p_sync.add_argument("--main-ref", default="main")
    p_sync.add_argument("--sub-ref", default="mdc-do")
    p_sync.add_argument("--main-base", required=True)
    p_sync.add_argument("--candidate-dir", required=True)
    p_sync.add_argument("--json", action="store_true")

    # Windows-only notice for smoke-web / smoke-email
    for win_act in ("smoke-web", "smoke-email"):
        sub.add_parser(win_act, help=f"Windows 专属冒烟（需在 Windows 使用 tools/mdt-dev.ps1 {win_act}）")

    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    if not args.action:
        parser.print_help()
        return 0

    if args.action == "cmd":
        if getattr(args, "command_flag", "") and not getattr(args, "command_text", ""):
            args.command_text = args.command_flag
    if args.action == "reload":
        merged = list(getattr(args, "scripts", []) or []) + list(getattr(args, "pos_scripts", []) or [])
        args.scripts = merged

    if args.action in ("smoke-web", "smoke-email"):
        print(
            f"[Platform] {args.action} 属于 Windows 专属能力（依赖 PowerShell HttpListener）。"
            f"当前平台: {get_os_family()}；请在 Windows 运行: pwsh -NoProfile -File tools/mdt-dev.ps1 {args.action}",
            file=sys.stderr,
        )
        return 2

    app = MdtDevApp(args)
    if args.action == "status":
        return app.cmd_status()
    if args.action == "env-check":
        return app.cmd_env_check()
    if args.action == "check":
        return app.cmd_check()
    if args.action == "start":
        return app.cmd_start()
    if args.action == "stop":
        return app.cmd_stop()
    if args.action == "cmd":
        return app.cmd_send()
    if args.action == "reload":
        return app.cmd_reload()
    if args.action == "verify":
        return app.cmd_verify()
    if args.action == "logs":
        return app.cmd_logs()
    if args.action in ("diff-subserver", "sync-subserver"):
        return app.cmd_subserver(args.action)

    parser.print_help()
    return 0


if __name__ == "__main__":
    sys.exit(main())
