#!/usr/bin/env bash
# Start, stop or check the local Relate server. The app (through the Neo4j Java driver), Neo4j Browser and cypher-shell
# all connect to it over Bolt at the same time.
#
#   ./scripts/relate-up.sh              start `relate serve` in the background and write the connection settings to .env
#   ./scripts/relate-up.sh status       say whether it is running
#   ./scripts/relate-up.sh down         stop it
#   ./scripts/relate-up.sh --install    install the relate CLI first (curl installer from relatedb.ai), then start
#
# It runs the same command you could type yourself:
#   relate serve --database ./relate-data --bolt 7687 --http 7474 --bolt-identity Neo4j/<driver version>
# The Neo4j Java driver refuses servers whose Bolt "server" name does not start with Neo4j/, so the server is started
# with --bolt-identity Neo4j/<neo4j-java-driver version in pom.xml> (override with RELATE_IDENTITY).
# Relate keeps its credential in ./relate-data.auth-token as user:password. This script copies it into .env
# (NEO4J_USERNAME, NEO4J_PASSWORD) only when NEO4J_PASSWORD is missing or empty there; values you set yourself are kept.
#   Browser:  bolt://localhost:7687, user and password from .env
#   The app:  mvn -q exec:java -Dexec.args="check"
#
# Run it as ./scripts/relate-up.sh (not `source`), from any folder. Settings you can override in the environment:
#   RELATE_DB=./relate-data  BOLT_PORT=7687  HTTP_PORT=7474  WAIT_SECONDS=30  ENV_FILE=.env
#   RELATE_IDENTITY=Neo4j/6.5.0   (default: Neo4j/ plus the neo4j-java-driver version in pom.xml)

set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT" || exit 1

RELATE_DB="${RELATE_DB:-./relate-data}"
BOLT_PORT="${BOLT_PORT:-7687}"
HTTP_PORT="${HTTP_PORT:-7474}"
WAIT_SECONDS="${WAIT_SECONDS:-30}"
# Bolt server name Relate announces: Neo4j/<neo4j-java-driver version from pom.xml>, unless RELATE_IDENTITY is set
POM_DRIVER_VERSION="$(sed -n '/<artifactId>neo4j-java-driver<\/artifactId>/,/<\/dependency>/s/.*<version>\([^<]*\)<\/version>.*/\1/p' pom.xml | head -1)"
IDENTITY="${RELATE_IDENTITY:-Neo4j/${POM_DRIVER_VERSION:-5.26.0}}"
PID_FILE=".relate.pid"
LOG_FILE=".relate.log"
ENV_FILE="${ENV_FILE:-.env}"

export PATH="$HOME/.local/bin:$PATH"       # where the relate installer puts the binary

port_open() { (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null; }
pid_alive() { [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; }
# Relate keeps its credential in <database>.auth-token as user:password (e.g. ./relate-data.auth-token) and reuses it
# between runs. When it generates a new one it prints "generated token for user relate: <token>" in the log instead.
# Prints user:password, preferring the file.
credential() {
  local f="${RELATE_DB%/}.auth-token" c=""
  if [ -f "$f" ]; then c="$(tr -d '[:space:]' < "$f")"; fi
  if [ -z "$c" ] && [ -f "$LOG_FILE" ]; then
    c="$(sed -n 's/.*generated token for user relate: *\([^[:space:]]*\).*/relate:\1/p' "$LOG_FILE" | tail -1)"
  fi
  printf '%s' "$c"
}

# set_env KEY VALUE: replace the line KEY=... in .env, or add it. awk reads the value from the environment so that
# characters in a password cannot break the command.
set_env() {
  [ -f "$ENV_FILE" ] || : > "$ENV_FILE"
  if grep -q "^$1=" "$ENV_FILE"; then
    K="$1" V="$2" awk 'BEGIN{FS=OFS="="} $1==ENVIRON["K"]{print ENVIRON["K"] "=" ENVIRON["V"]; next} {print}' \
      "$ENV_FILE" > "$ENV_FILE.tmp" && mv "$ENV_FILE.tmp" "$ENV_FILE"
  else
    printf '%s=%s\n' "$1" "$2" >> "$ENV_FILE"
  fi
}

install_relate() {
  echo "Installing the relate CLI (curl -sSfL https://relatedb.ai/install.sh | bash) ..."
  curl -sSfL https://relatedb.ai/install.sh | bash || { echo "Install failed." >&2; exit 1; }
}

stop_server() {
  if pid_alive; then
    kill "$(cat "$PID_FILE")"
    for _ in 1 2 3 4 5 6 7 8 9 10; do pid_alive || break; sleep 1; done
    pid_alive && { echo "Relate did not stop; kill $(cat "$PID_FILE") by hand." >&2; exit 1; }
    echo "Relate stopped."
  else
    echo "Relate is not running (from this script)."
  fi
  rm -f "$PID_FILE"
}

show_status() {
  if pid_alive; then
    echo "Relate is running (pid $(cat "$PID_FILE")): bolt://localhost:$BOLT_PORT, http://localhost:$HTTP_PORT"
    echo "Data folder: $RELATE_DB   Log: $LOG_FILE"
    [ -n "$(credential)" ] && echo "The user and password are in $ENV_FILE (NEO4J_USERNAME, NEO4J_PASSWORD)."
    return 0
  fi
  if port_open "$BOLT_PORT"; then
    echo "Something is listening on port $BOLT_PORT, but not a server started by this script."
    return 2
  fi
  echo "Relate is not running."
  return 1
}

cmd="up"
install=0
for arg in "$@"; do
  case "$arg" in
    up|down|status) cmd="$arg" ;;
    --install) install=1 ;;
    -h|--help) sed -n '2,19p' "$0"; exit 0 ;;
    *) echo "Unknown argument: $arg (use up, down, status or --install)" >&2; exit 1 ;;
  esac
done

case "$cmd" in
  down) stop_server; exit 0 ;;
  status) show_status; exit $? ;;
esac

# ---- up ------------------------------------------------------------------------------------------
if ! command -v relate >/dev/null 2>&1; then
  if [ "$install" -eq 1 ]; then
    install_relate
    command -v relate >/dev/null 2>&1 || { echo "relate is still not on PATH. Open a new terminal or add \$HOME/.local/bin to PATH." >&2; exit 1; }
  else
    echo "The relate CLI is not installed. Run:  ./scripts/relate-up.sh --install" >&2
    echo "(or install it yourself:  curl -sSfL https://relatedb.ai/install.sh | bash)" >&2
    exit 1
  fi
fi

if pid_alive; then
  echo "Relate is already running (pid $(cat "$PID_FILE"))."
  echo "Run ./scripts/relate-up.sh down first to restart it."
  exit 0
fi
if port_open "$BOLT_PORT"; then
  echo "Port $BOLT_PORT is already in use by another process. Stop it, or choose another port with BOLT_PORT=<port>." >&2
  exit 1
fi

mkdir -p "$RELATE_DB"
: > "$LOG_FILE"
echo "Starting: relate serve --database $RELATE_DB --bolt $BOLT_PORT --http $HTTP_PORT --bolt-identity $IDENTITY"
nohup relate serve --database "$RELATE_DB" --bolt "$BOLT_PORT" --http "$HTTP_PORT" --bolt-identity "$IDENTITY" >> "$LOG_FILE" 2>&1 &
echo $! > "$PID_FILE"

# Wait for the Bolt port, and for the process to stay alive.
for ((i = 0; i < WAIT_SECONDS; i++)); do
  pid_alive || { echo "Relate exited right after starting. Last lines of $LOG_FILE:" >&2; tail -n 15 "$LOG_FILE" >&2; rm -f "$PID_FILE"; exit 1; }
  port_open "$BOLT_PORT" && break
  sleep 1
done
port_open "$BOLT_PORT" || { echo "Relate did not open port $BOLT_PORT within ${WAIT_SECONDS}s. See $LOG_FILE." >&2; exit 1; }

set_env NEO4J_URI "bolt://localhost:$BOLT_PORT"
set_env NEO4J_DATABASE "default"
# A NEO4J_PASSWORD (and NEO4J_USERNAME) you put in the file yourself is never touched. Only when the password is
# missing or empty does the script fill in the user and password from Relate's user:password credential.
if grep -Eq '^NEO4J_PASSWORD=.+' "$ENV_FILE"; then
  grep -q '^NEO4J_USERNAME=.' "$ENV_FILE" || set_env NEO4J_USERNAME "relate"
  echo "Relate is running (pid $(cat "$PID_FILE")). Kept the NEO4J_PASSWORD already in $ENV_FILE."
else
  CRED="$(credential)"
  case "$CRED" in
    *:*)
      set_env NEO4J_USERNAME "${CRED%%:*}"
      set_env NEO4J_PASSWORD "${CRED#*:}"
      echo "Relate is running (pid $(cat "$PID_FILE")). User and password written to $ENV_FILE."
      ;;
    *)
      echo "Relate is running (pid $(cat "$PID_FILE")), but I could not find a user:password credential." >&2
      echo "Look in ${RELATE_DB%/}.auth-token or $LOG_FILE and set NEO4J_USERNAME and NEO4J_PASSWORD in $ENV_FILE yourself." >&2
      ;;
  esac
fi

echo
echo "Neo4j Browser:  bolt://localhost:$BOLT_PORT   user and password: NEO4J_USERNAME and NEO4J_PASSWORD in $ENV_FILE"
echo "The app:        mvn -q exec:java -Dexec.args=\"check\""
echo "Stop it with:   ./scripts/relate-up.sh down"
