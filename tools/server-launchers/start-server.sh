#!/usr/bin/env bash
set -euo pipefail

# MDT DO Cross-Platform Launcher Template (macOS / Linux, bash 3.2+ compatible)
# Copy this file and server.properties.example (as server.properties) into
# your isolated test server directory. No credentials or local paths included.
#
# Usage:
#   chmod +x ./start-server.sh
#   ./start-server.sh
#   ./start-server.sh --once --headless --pid-file ./.mdt-dev-server.pid
#   ./start-server.sh --jar server-2026.11.28.B513.jar --dry-run

DRY_RUN=false
ONCE=false
HEADLESS=false
PID_FILE=""
JAR_OVERRIDE=""
APPEND_COMMANDS=()

print_usage() {
    cat <<'EOF'
Usage: ./start-server.sh [options] [extra server commands...]

Options:
  --dry-run, -n          Print resolved Java command without starting JVM
  --once                 Run once and exit (disable auto-restart supervisor)
  --headless             Run non-interactively (keep stdin open, redirect to console-*.log)
  --pid-file PATH        Write launcher/Java PID metadata JSON to PATH
  --jar PATH             Override server JAR path (default: server.properties or newest server-*.jar)
  --append, -a CMD       Append a startup server command
  --help, -h             Show help
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --dry-run|-n)
            DRY_RUN=true
            ;;
        --once)
            ONCE=true
            ;;
        --headless)
            HEADLESS=true
            ;;
        --pid-file)
            shift
            if [[ $# -eq 0 ]]; then
                echo "Missing value for --pid-file" >&2
                exit 2
            fi
            PID_FILE="$1"
            ;;
        --pid-file=*)
            PID_FILE="${1#*=}"
            ;;
        --jar)
            shift
            if [[ $# -eq 0 ]]; then
                echo "Missing value for --jar" >&2
                exit 2
            fi
            JAR_OVERRIDE="$1"
            ;;
        --jar=*)
            JAR_OVERRIDE="${1#*=}"
            ;;
        --append|-a)
            shift
            if [[ $# -eq 0 ]]; then
                echo "Missing value for --append" >&2
                exit 2
            fi
            APPEND_COMMANDS+=("$1")
            ;;
        --help|-h)
            print_usage
            exit 0
            ;;
        *)
            APPEND_COMMANDS+=("$1")
            ;;
    esac
    shift
done

SCRIPT_SOURCE="${BASH_SOURCE[0]}"
while [[ -L "$SCRIPT_SOURCE" ]]; do
    SCRIPT_DIR="$(cd -P "$(dirname "$SCRIPT_SOURCE")" >/dev/null 2>&1 && pwd)"
    SCRIPT_SOURCE="$(readlink "$SCRIPT_SOURCE")"
    [[ "$SCRIPT_SOURCE" != /* ]] && SCRIPT_SOURCE="$SCRIPT_DIR/$SCRIPT_SOURCE"
done
ROOT="$(cd -P "$(dirname "$SCRIPT_SOURCE")" >/dev/null 2>&1 && pwd)"
cd "$ROOT"

CONFIG_PATH="$ROOT/server.properties"

trim() {
    local s="${1-}"
    s="${s//$'\r'/}"
    s="${s#"${s%%[![:space:]]*}"}"
    s="${s%"${s##*[![:space:]]}"}"
    printf '%s' "$s"
}

is_blank() {
    [[ -z "$(trim "${1-}")" ]]
}

lower() {
    printf '%s' "${1-}" | tr '[:upper:]' '[:lower:]'
}

is_true() {
    case "$(lower "$(trim "${1-}")")" in
        true|on|yes|1) return 0 ;;
        *) return 1 ;;
    esac
}

json_escape() {
    local s="${1-}"
    s="${s//\\/\\\\}"
    s="${s//\"/\\\"}"
    s="${s//$'\r'/}"
    s="${s//$'\n'/\\n}"
    printf '%s' "$s"
}

format_epoch() {
    local epoch="$1"
    local fmt="$2"
    date -d "@$epoch" "$fmt" 2>/dev/null || date -r "$epoch" "$fmt" 2>/dev/null || date "$fmt"
}

file_mtime() {
    local path="$1"
    stat -c '%Y' "$path" 2>/dev/null || stat -f '%m' "$path" 2>/dev/null || date '+%s'
}

# Store properties in indexed arrays for macOS default bash 3.2 compatibility.
CFG_KEYS=()
CFG_VALS=()

set_config_pair() {
    local k="$1"
    local v="$2"
    local i
    for ((i = 0; i < ${#CFG_KEYS[@]}; i++)); do
        if [[ "${CFG_KEYS[$i]}" == "$k" ]]; then
            CFG_VALS[$i]="$v"
            return 0
        fi
    done
    CFG_KEYS+=("$k")
    CFG_VALS+=("$v")
}

read_server_properties() {
    local path="$1"
    if [[ ! -f "$path" ]]; then
        echo "Config file not found: $path (copy tools/server-launchers/server.properties.example to server.properties)" >&2
        exit 1
    fi

    local raw line key value line_no=0 role_seen=false
    while IFS= read -r raw || [[ -n "$raw" ]]; do
        line_no=$((line_no + 1))
        line="$(trim "$raw")"
        [[ -z "$line" ]] && continue
        [[ "${line:0:1}" == "#" || "${line:0:1}" == ";" ]] && continue

        if [[ "$line" != *"="* ]]; then
            echo "Invalid config line $line_no, missing '=': $raw" >&2
            exit 1
        fi

        key="$(trim "${line%%=*}")"
        value="$(trim "${line#*=}")"
        if [[ -z "$key" ]]; then
            echo "Invalid config line $line_no, empty key: $raw" >&2
            exit 1
        fi
        if [[ "$(lower "$key")" == "mdt.server.role" ]]; then
            if [[ "$key" != "mdt.server.role" || "$role_seen" == true ]]; then
                echo "Duplicate or noncanonical mdt.server.role in server.properties" >&2
                exit 1
            fi
            role_seen=true
        fi
        set_config_pair "$key" "$value"
    done < "$path"
}

get_config_value() {
    local default="$1"
    shift
    local name i
    for name in "$@"; do
        for ((i = 0; i < ${#CFG_KEYS[@]}; i++)); do
            if [[ "${CFG_KEYS[$i]}" == "$name" ]]; then
                printf '%s' "${CFG_VALS[$i]}"
                return 0
            fi
        done
    done
    printf '%s' "$default"
}

COMMANDS=()

add_command() {
    local cmd
    cmd="$(trim "${1-}")"
    [[ -z "$cmd" ]] && return 0

    if [[ "$cmd" == *","* ]]; then
        echo "Startup command cannot contain ASCII comma ',': $cmd" >&2
        echo "Use a non-ASCII comma or remove it from server.properties." >&2
        exit 1
    fi

    COMMANDS+=("$cmd")
}

add_mindustry_config() {
    local config_name="$1"
    local value="${2-}"
    if ! is_blank "$value"; then
        add_command "config $config_name $value"
    fi
}

join_by_comma() {
    local result=""
    local cmd
    for cmd in "$@"; do
        if [[ -z "$result" ]]; then
            result="$cmd"
        else
            result="$result,$cmd"
        fi
    done
    printf '%s' "$result"
}

unique_file_path() {
    local path="$1"
    if [[ ! -e "$path" ]]; then
        printf '%s' "$path"
        return 0
    fi

    local dir base ext name index candidate
    dir="$(dirname "$path")"
    name="$(basename "$path")"
    base="${name%.*}"
    if [[ "$name" == *.* ]]; then
        ext=".${name##*.}"
    else
        ext=""
    fi

    index=1
    while true; do
        candidate="$dir/$base-$index$ext"
        if [[ ! -e "$candidate" ]]; then
            printf '%s' "$candidate"
            return 0
        fi
        index=$((index + 1))
    done
}

save_mindustry_run_log() {
    local logs_dir="$1"
    local label="$2"
    local timestamp_epoch="$3"
    local move_current="${4:-false}"
    local current_log="$logs_dir/log-0.txt"

    [[ -f "$current_log" ]] || return 0

    if [[ ! -s "$current_log" ]]; then
        if [[ "$move_current" == "true" ]]; then
            rm -f -- "$current_log"
        fi
        return 0
    fi

    cp -f -- "$current_log" "$logs_dir/last.log"

    local day stamp history_dir archive_path
    day="$(format_epoch "$timestamp_epoch" '+%Y-%m-%d')"
    stamp="$(format_epoch "$timestamp_epoch" '+%Y-%m-%d_%H-%M-%S')"
    history_dir="$logs_dir/history/$day"
    mkdir -p "$history_dir"
    archive_path="$(unique_file_path "$history_dir/$label-$stamp.log")"

    if [[ "$move_current" == "true" ]]; then
        mv -f -- "$current_log" "$archive_path"
    else
        cp -f -- "$current_log" "$archive_path"
    fi

    printf '%s' "$archive_path"
}

write_warning_error_log() {
    local source_path="$1"
    local destination_path="$2"
    local tmp_path

    mkdir -p "$(dirname "$destination_path")"
    tmp_path="$(mktemp "${destination_path}.tmp.XXXXXX")"

    if [[ ! -f "$source_path" ]]; then
        : > "$tmp_path"
    else
        awk '
            BEGIN {
                issue = "(^[[:space:]]*(error|severe|warn|warning)([^[:alnum:]_]|$)|\\[(e|w)\\]|错误|严重|警告|unresolved reference|exception|加载失败|无法启用|编译失败|failed([^[:alnum:]_]|$)|failure([^[:alnum:]_]|$))"
                err_only = "(error|severe|错误|严重|exception|unresolved reference|加载失败|无法启用|编译失败|failed([^[:alnum:]_]|$)|failure([^[:alnum:]_]|$))"
                stack = "^[[:space:]]*(at[[:space:]]+|caused by:|suppressed:|\\.\\.\\.[[:space:]]+[0-9]+[[:space:]]+more)"
            }
            {
                low = tolower($0)
                if (low ~ issue) {
                    print $0
                    in_stack = (low ~ err_only)
                    next
                }
                if (in_stack && low ~ stack) {
                    print $0
                    next
                }
                if ($0 ~ /^[[:space:]]*$/ || $0 ~ /^[^[:space:]]/) {
                    in_stack = 0
                }
            }
        ' "$source_path" > "$tmp_path"
    fi

    mv -f -- "$tmp_path" "$destination_path"
}

script_load_logs_dir() {
    local logs_dir="$1"
    printf '%s' "$logs_dir/script-load"
}

write_java_logging_config() {
    local logs_dir="$1"
    local script_logs_dir current_log config_path
    script_logs_dir="$(script_load_logs_dir "$logs_dir")"
    mkdir -p "$script_logs_dir"
    current_log="config/logs/script-load/current.log"
    config_path="$script_logs_dir/java-logging.properties"

    cat > "$config_path" <<EOF
handlers=java.util.logging.ConsoleHandler,java.util.logging.FileHandler
.level=INFO
java.util.logging.ConsoleHandler.level=INFO
java.util.logging.ConsoleHandler.formatter=java.util.logging.SimpleFormatter
java.util.logging.ConsoleHandler.encoding=UTF-8
java.util.logging.FileHandler.level=ALL
java.util.logging.FileHandler.pattern=$current_log
java.util.logging.FileHandler.append=false
java.util.logging.FileHandler.formatter=java.util.logging.SimpleFormatter
java.util.logging.FileHandler.encoding=UTF-8
java.util.logging.SimpleFormatter.format=[%1\$tF | %1\$tT | %4\$s] [%3\$s] %5\$s%6\$s%n
EOF

    printf '%s' "$config_path"
}

save_script_archive_path=""
save_error_archive_path=""

save_script_load_run_log() {
    local logs_dir="$1"
    local label="$2"
    local timestamp_epoch="$3"
    local move_current="${4:-false}"
    local script_logs_dir current_log
    script_logs_dir="$(script_load_logs_dir "$logs_dir")"
    mkdir -p "$script_logs_dir"
    rm -f -- "$script_logs_dir/current.log.lck"
    current_log="$script_logs_dir/current.log"

    save_script_archive_path=""
    save_error_archive_path=""

    [[ -f "$current_log" ]] || return 0

    if [[ ! -s "$current_log" ]]; then
        : > "$script_logs_dir/last.log"
        : > "$script_logs_dir/last-error.log"
        if [[ "$move_current" == "true" ]]; then
            rm -f -- "$current_log"
        fi
        return 0
    fi

    cp -f -- "$current_log" "$script_logs_dir/last.log"

    local day stamp history_dir archive_path
    day="$(format_epoch "$timestamp_epoch" '+%Y-%m-%d')"
    stamp="$(format_epoch "$timestamp_epoch" '+%Y-%m-%d_%H-%M-%S')"
    history_dir="$script_logs_dir/history/$day"
    mkdir -p "$history_dir"
    archive_path="$(unique_file_path "$history_dir/script-load-$label-$stamp.log")"

    if [[ "$move_current" == "true" ]]; then
        mv -f -- "$current_log" "$archive_path"
    else
        cp -f -- "$current_log" "$archive_path"
    fi
    save_script_archive_path="$archive_path"

    write_warning_error_log "$script_logs_dir/last.log" "$script_logs_dir/last-error.log"
    if [[ -s "$script_logs_dir/last-error.log" ]]; then
        local error_archive_path
        error_archive_path="$(unique_file_path "$history_dir/script-error-$label-$stamp.log")"
        cp -f -- "$script_logs_dir/last-error.log" "$error_archive_path"
        save_error_archive_path="$error_archive_path"
    fi
}

write_pid_file() {
    local pid_path="$1"
    local java_pid="$2"
    local console_log="$3"
    local started_str="$4"

    [[ -z "$pid_path" ]] && return 0
    mkdir -p "$(dirname "$pid_path")"
    printf '{"wrapperPid":%s,"javaPid":%s,"serverDir":"%s","consoleLog":"%s","startedAt":"%s"}\n' \
        "$$" \
        "$java_pid" \
        "$(json_escape "$ROOT")" \
        "$(json_escape "$console_log")" \
        "$(json_escape "$started_str")" \
        > "$pid_path"
}

find_newest_server_jar() {
    local best="" best_mtime=-1 f mt
    shopt -s nullglob
    for f in "$ROOT"/server-*.jar; do
        [[ -f "$f" ]] || continue
        mt="$(file_mtime "$f")"
        if (( mt > best_mtime )); then
            best_mtime="$mt"
            best="$f"
        fi
    done
    shopt -u nullglob
    printf '%s' "$best"
}

read_server_properties "$CONFIG_PATH"
deployment_role="$(get_config_value "main" "mdt.server.role")"
case "$deployment_role" in
    main|sub) ;;
    *) echo "Invalid mdt.server.role in server.properties: expected main or sub" >&2; exit 1 ;;
esac
role_option_sources="$(get_config_value "" "javaOptions") $(get_config_value "" "javaOpts") ${JAVA_TOOL_OPTIONS-} ${JDK_JAVA_OPTIONS-} ${_JAVA_OPTIONS-}"
if [[ "$(lower "$role_option_sources")" =~ -dmdt\.server\.role(=|[[:space:]]|$) ]]; then
    echo "mdt.server.role must be set only in server.properties" >&2
    exit 1
fi

if ! is_blank "$JAR_OVERRIDE"; then
    jar_name="$(trim "$JAR_OVERRIDE")"
else
    jar_name="$(get_config_value "" "jar" "serverJar")"
fi

if is_blank "$jar_name"; then
    jar_path="$(find_newest_server_jar)"
    if is_blank "$jar_path"; then
        echo "No server-*.jar found in $ROOT. Put the server jar there, pass --jar, or set jar=... in server.properties." >&2
        exit 1
    fi
else
    if [[ "$jar_name" == /* ]]; then
        jar_path="$jar_name"
    else
        jar_path="$ROOT/$jar_name"
    fi
    if [[ ! -f "$jar_path" ]]; then
        echo "Configured server jar does not exist: $jar_path" >&2
        exit 1
    fi
fi

java_exe="$(get_config_value "java" "java" "javaExe")"
if [[ "$java_exe" == "java" ]]; then
    if ! command -v java >/dev/null 2>&1; then
        echo "java command not found. Install Java 21+ or set java=/path/to/java in server.properties." >&2
        exit 1
    fi
else
    if [[ ! -x "$java_exe" ]] && ! command -v "$java_exe" >/dev/null 2>&1; then
        echo "java set in server.properties was not found or is not executable: $java_exe" >&2
        exit 1
    fi
fi

mkdir -p \
    "$ROOT/config" \
    "$ROOT/config/maps" \
    "$ROOT/config/mods" \
    "$ROOT/config/logs" \
    "$ROOT/config/assets" \
    "$ROOT/config/assets/patches" \
    "$ROOT/config/assets/content" \
    "$ROOT/config/assets/bundles" \
    "$ROOT/config/assets/sprites" \
    "$ROOT/config/assets/sounds" \
    "$ROOT/config/assets/music"
logs_dir="$ROOT/config/logs"

add_mindustry_config "name" "$(get_config_value "MDT Dev Server" "serverName" "name")"
add_mindustry_config "desc" "$(get_config_value "Started by mdtserver launcher" "description" "desc")"
add_mindustry_config "port" "$(get_config_value "6567" "port")"
add_mindustry_config "locale" "$(get_config_value "default" "locale")"
add_mindustry_config "motd" "$(get_config_value "Welcome to MDT Dev Server" "motd")"
add_mindustry_config "allowCustomClients" "$(get_config_value "true" "allowCustomClients")"
add_mindustry_config "showConnectMessages" "$(get_config_value "true" "showConnectMessages")"
add_mindustry_config "enableVotekick" "$(get_config_value "true" "enableVotekick")"
add_mindustry_config "whitelist" "$(get_config_value "false" "whitelist")"
add_mindustry_config "logging" "$(get_config_value "true" "logging")"
add_mindustry_config "strict" "$(get_config_value "true" "strict")"
add_mindustry_config "antiSpam" "$(get_config_value "true" "antiSpam")"
add_mindustry_config "autosave" "$(get_config_value "true" "autosave")"
add_mindustry_config "autosaveAmount" "$(get_config_value "10" "autosaveAmount")"
add_mindustry_config "autosaveSpacing" "$(get_config_value "300" "autosaveSpacing")"
add_mindustry_config "autoPause" "$(get_config_value "false" "autoPause")"
add_mindustry_config "debug" "$(get_config_value "false" "debug")"

# Disable socketInput before setting port and address to avoid ServerControl BindException race.
socket_input_raw="$(get_config_value "false" "socketInput")"
add_mindustry_config "socketInput" "false"
add_mindustry_config "socketInputPort" "$(get_config_value "6859" "socketInputPort")"
add_mindustry_config "socketInputAddress" "$(get_config_value "localhost" "socketInputAddress")"
if is_true "$socket_input_raw"; then
    add_mindustry_config "socketInput" "true"
fi

player_limit="$(get_config_value "16" "playerLimit")"
if ! is_blank "$player_limit"; then
    add_command "playerlimit $player_limit"
fi

shuffle_mode="$(get_config_value "all" "shuffleMode" "shuffle")"
if ! is_blank "$shuffle_mode"; then
    add_command "shuffle $shuffle_mode"
fi

host_on_start="$(get_config_value "true" "hostOnStart")"
if is_true "$host_on_start"; then
    load_save_slot="$(get_config_value "" "loadSaveSlot")"
    if ! is_blank "$load_save_slot"; then
        add_command "load $load_save_slot"
    else
        host_map="$(get_config_value "" "hostMap" "map")"
        game_mode="$(get_config_value "survival" "gameMode" "mode")"
        if is_blank "$host_map"; then
            if [[ "$(lower "$(trim "$game_mode")")" != "survival" ]]; then
                echo "Warning: hostMap is empty; Mindustry cannot set gameMode without a map. Starting random survival map." >&2
            fi
            add_command "host"
        else
            add_command "host $host_map $game_mode"
        fi
    fi
fi

extra_commands_raw="$(get_config_value "" "extraCommands")"
if ! is_blank "$extra_commands_raw"; then
    IFS='|' read -r -a extra_commands <<< "$extra_commands_raw" || true
    for cmd in "${extra_commands[@]}"; do
        add_command "$cmd"
    done
fi

if (( ${#APPEND_COMMANDS[@]} > 0 )); then
    for cmd in "${APPEND_COMMANDS[@]}"; do
        add_command "$cmd"
    done
fi

server_startup_arg="$(join_by_comma "${COMMANDS[@]}")"

java_options_raw="$(get_config_value "-Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -Xms256m -Xmx1024m" "javaOptions" "javaOpts")"
java_options=()
if ! is_blank "$java_options_raw"; then
    read -r -a java_options <<< "$java_options_raw" || true
fi

java_logging_config="$(write_java_logging_config "$logs_dir")"
auto_restart_on_crash="$(get_config_value "true" "autoRestartOnCrash" "autoRestart")"
crash_restart_delay_seconds="$(get_config_value "5" "crashRestartDelaySeconds" "restartDelaySeconds")"
crash_restart_max_delay_seconds="$(get_config_value "60" "crashRestartMaxDelaySeconds" "restartMaxDelaySeconds")"
crash_restart_stable_seconds="$(get_config_value "300" "crashRestartStableSeconds" "restartStableSeconds")"
auto_restart_ignore_exit_codes="$(get_config_value "0,130,143,-1073741510" "autoRestartIgnoreExitCodes")"

for numeric_value in "$crash_restart_delay_seconds" "$crash_restart_max_delay_seconds" "$crash_restart_stable_seconds"; do
    if [[ ! "$numeric_value" =~ ^[0-9]+$ ]]; then
        echo "Invalid non-negative restart supervisor integer: $numeric_value" >&2
        exit 1
    fi
done

has_java_logging_config=false
if (( ${#java_options[@]} > 0 )); then
    for opt in "${java_options[@]}"; do
        case "$opt" in
            -Djava.util.logging.config.file=*|-Djava.util.logging.config.class=*)
                has_java_logging_config=true
                ;;
        esac
    done
fi

java_args=()
if (( ${#java_options[@]} > 0 )); then
    java_args+=("${java_options[@]}")
fi
if [[ "$has_java_logging_config" == "false" ]]; then
    java_args+=("-Djava.util.logging.config.file=$java_logging_config")
fi
java_args+=("-Dmdt.server.role=$deployment_role" "-jar" "$jar_path")
if ! is_blank "$server_startup_arg"; then
    java_args+=("$server_startup_arg")
fi

echo "Server dir:  $ROOT"
echo "Config file: $CONFIG_PATH"
echo "Jar file:    $jar_path"
echo "Java:        $java_exe"
echo "Data dir:    $ROOT/config"
echo "Mode:        once=$ONCE headless=$HEADLESS"
echo "Auto restart on crash: $auto_restart_on_crash (delay ${crash_restart_delay_seconds}s, max ${crash_restart_max_delay_seconds}s)"
echo
echo "Startup server commands:"
for cmd in "${COMMANDS[@]}"; do
    echo "  - $cmd"
done
echo

if [[ "$DRY_RUN" == "true" ]]; then
    echo "[DryRun] Java was not started."
    echo "Java command:"
    printf '  %q' "$java_exe" "${java_args[@]}"
    echo
    exit 0
fi

existing_log="$logs_dir/log-0.txt"
if [[ -f "$existing_log" ]]; then
    previous_timestamp="$(file_mtime "$existing_log")"
    previous_archive="$(save_mindustry_run_log "$logs_dir" "previous" "$previous_timestamp" true || true)"
    if [[ -n "$previous_archive" ]]; then
        echo "Archived previous Mindustry log: $previous_archive"
        echo "Last log snapshot: $logs_dir/last.log"
    fi
fi

script_logs_dir="$(script_load_logs_dir "$logs_dir")"
legacy_top_level_dir="$script_logs_dir/legacy-top-level"
for legacy_name in console-0.log last-console.log last-error.log; do
    legacy_path="$logs_dir/$legacy_name"
    if [[ -f "$legacy_path" ]]; then
        mkdir -p "$legacy_top_level_dir"
        mv -f -- "$legacy_path" "$(unique_file_path "$legacy_top_level_dir/$legacy_name")"
    fi
done

existing_script_load_log="$script_logs_dir/current.log"
if [[ -f "$existing_script_load_log" ]]; then
    previous_script_timestamp="$(file_mtime "$existing_script_load_log")"
    save_script_load_run_log "$logs_dir" "previous" "$previous_script_timestamp" true || true
    if [[ -n "$save_script_archive_path" ]]; then
        echo "Archived previous script-load log: $save_script_archive_path"
        echo "Last script-load snapshot: $script_logs_dir/last.log"
        echo "Last script warning/error snapshot: $script_logs_dir/last-error.log"
        if [[ -n "$save_error_archive_path" ]]; then
            echo "Archived previous script warning/error log: $save_error_archive_path"
        fi
    fi
fi

ACTIVE_JAVA_PID=""
cleanup_child() {
    if [[ -n "$ACTIVE_JAVA_PID" ]] && kill -0 "$ACTIVE_JAVA_PID" 2>/dev/null; then
        kill "$ACTIVE_JAVA_PID" 2>/dev/null || true
    fi
}
trap cleanup_child INT TERM

run_index=0
consecutive_crash_count=0
exit_code=0
while true; do
    run_index=$((run_index + 1))
    session_started_at="$(date '+%s')"
    session_stamp="$(format_epoch "$session_started_at" '+%Y%m%d-%H%M%S')"
    session_human="$(format_epoch "$session_started_at" '+%Y-%m-%d %H:%M:%S')"
    current_script_load_log="$script_logs_dir/current.log"
    current_console_log="$logs_dir/console-${session_stamp}.log"
    : > "$current_console_log"

    echo "Current Mindustry log: $logs_dir/log-0.txt"
    echo "Current script-load log: $current_script_load_log"
    echo "Current console log: $current_console_log"
    echo "Starting server..."
    echo

    set +e
    if [[ "$HEADLESS" == "true" ]]; then
        # Direct file output avoids pipe buffering/deadlock; open FIFO on fd 3 keeps stdin alive for JLine.
        stdin_fifo="$(mktemp -u "${TMPDIR:-/tmp}/mdt-stdin-$$-XXXXXX")"
        if mkfifo "$stdin_fifo" 2>/dev/null; then
            exec 3<>"$stdin_fifo"
            rm -f -- "$stdin_fifo"
            "$java_exe" "${java_args[@]}" <&3 >>"$current_console_log" 2>&1 &
            ACTIVE_JAVA_PID=$!
            write_pid_file "$PID_FILE" "$ACTIVE_JAVA_PID" "$current_console_log" "$session_human"
            wait "$ACTIVE_JAVA_PID"
            exit_code=$?
            exec 3>&- 3<&-
        else
            ( while true; do sleep 3600; done ) | "$java_exe" "${java_args[@]}" >>"$current_console_log" 2>&1 &
            ACTIVE_JAVA_PID=$!
            write_pid_file "$PID_FILE" "$ACTIVE_JAVA_PID" "$current_console_log" "$session_human"
            wait "$ACTIVE_JAVA_PID"
            exit_code=$?
        fi
    else
        log_fifo="$(mktemp -u "${TMPDIR:-/tmp}/mdt-log-$$-XXXXXX")"
        if mkfifo "$log_fifo" 2>/dev/null; then
            tee -a "$current_console_log" < "$log_fifo" &
            tee_pid=$!
            "$java_exe" "${java_args[@]}" >"$log_fifo" 2>&1 &
            ACTIVE_JAVA_PID=$!
            write_pid_file "$PID_FILE" "$ACTIVE_JAVA_PID" "$current_console_log" "$session_human"
            wait "$ACTIVE_JAVA_PID"
            exit_code=$?
            wait "$tee_pid" 2>/dev/null || true
            rm -f -- "$log_fifo"
        else
            "$java_exe" "${java_args[@]}" >>"$current_console_log" 2>&1 &
            ACTIVE_JAVA_PID=$!
            write_pid_file "$PID_FILE" "$ACTIVE_JAVA_PID" "$current_console_log" "$session_human"
            wait "$ACTIVE_JAVA_PID"
            exit_code=$?
        fi
    fi
    ACTIVE_JAVA_PID=""
    set -e

    session_runtime_seconds=$(( $(date '+%s') - session_started_at ))
    (( session_runtime_seconds < 0 )) && session_runtime_seconds=0

    if [[ "$run_index" -eq 1 ]]; then
        archive_label="startup"
    else
        archive_label="restart"
    fi
    current_archive="$(save_mindustry_run_log "$logs_dir" "$archive_label" "$session_started_at" true || true)"
    if [[ -n "$current_archive" ]]; then
        echo "Archived this Mindustry log: $current_archive"
        echo "Last log snapshot: $logs_dir/last.log"
    fi
    save_script_load_run_log "$logs_dir" "$archive_label" "$session_started_at" true || true
    if [[ -n "$save_script_archive_path" ]]; then
        echo "Archived this script-load log: $save_script_archive_path"
        echo "Last script-load snapshot: $script_logs_dir/last.log"
        echo "Last script warning/error snapshot: $script_logs_dir/last-error.log"
        if [[ -n "$save_error_archive_path" ]]; then
            echo "Archived this script warning/error log: $save_error_archive_path"
        fi
    fi

    if [[ "$ONCE" == "true" ]]; then
        break
    fi

    if [[ "$exit_code" -eq 2 ]]; then
        consecutive_crash_count=0
        echo "Server requested restart with exit code 2. Restarting in 2 seconds..."
        sleep 2
        continue
    fi

    ignored_exit=false
    IFS=',' read -r -a ignored_codes <<< "$auto_restart_ignore_exit_codes" || true
    for ignored_code in "${ignored_codes[@]}"; do
        ignored_code="$(trim "$ignored_code")"
        if [[ "$ignored_code" == "$exit_code" ]]; then
            ignored_exit=true
            break
        fi
    done

    if is_true "$auto_restart_on_crash" && [[ "$ignored_exit" == "false" ]]; then
        if (( crash_restart_stable_seconds > 0 && session_runtime_seconds >= crash_restart_stable_seconds )); then
            consecutive_crash_count=0
        fi
        consecutive_crash_count=$((consecutive_crash_count + 1))
        restart_delay=$crash_restart_delay_seconds
        for ((i = 1; i < consecutive_crash_count && i <= 10; i++)); do
            restart_delay=$((restart_delay * 2))
            (( restart_delay >= crash_restart_max_delay_seconds )) && break
        done
        (( restart_delay > crash_restart_max_delay_seconds )) && restart_delay=$crash_restart_max_delay_seconds
        printf '%s crash exit=%s runtime=%ss consecutive=%s restartIn=%ss\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$exit_code" "$session_runtime_seconds" "$consecutive_crash_count" "$restart_delay" >> "$logs_dir/restart-supervisor.log"
        echo "Warning: server exited abnormally with code $exit_code after ${session_runtime_seconds}s. Auto-restarting in ${restart_delay}s (crash #${consecutive_crash_count})..." >&2
        (( restart_delay > 0 )) && sleep "$restart_delay"
        continue
    fi
    break
done

exit "$exit_code"
