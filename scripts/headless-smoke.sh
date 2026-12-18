#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
SERVER_JAR="$ROOT/build/target/server-release.jar"
MOD_JAR="$ROOT/build/libs/mlogly-agent-0.3.0.jar"
EXPECTED_SERVER_SHA256="0bd327c6c3d551e7e8fdab7b695517f809baacca3b1f5cb1c1a8dd74836620e0"

[[ -s "$SERVER_JAR" ]] || { echo "Missing verified Mindustry server JAR; run ./gradlew downloadMindustryServer" >&2; exit 1; }
[[ -s "$MOD_JAR" ]] || { echo "Missing Mlogly mod JAR; run ./gradlew jar" >&2; exit 1; }

actual="$(sha256sum "$SERVER_JAR" | awk '{print $1}')"
[[ "$actual" == "$EXPECTED_SERVER_SHA256" ]] || { echo "Headless server JAR checksum mismatch" >&2; exit 1; }

mkdir -p "$ROOT/build"
WORK="$(mktemp -d "$ROOT/build/headless-smoke-XXXXXX")"
PORT="$(python3 - <<'PY'
import socket
with socket.socket() as sock:
    sock.bind(("127.0.0.1", 0))
    print(sock.getsockname()[1])
PY
)"
BASE_URL="http://127.0.0.1:$PORT/api/bootstrap/v0.1"
AGENT_URL="http://127.0.0.1:$PORT/api/v1/agent"
SERVER_PID=""
CONSOLE_FD_OPEN=0

cleanup() {
  local exit_code=$?
  trap - EXIT
  if [[ "$CONSOLE_FD_OPEN" == "1" ]]; then
    exec 3>&-
  fi
  if [[ -n "$SERVER_PID" ]] && kill -0 "$SERVER_PID" 2>/dev/null; then
    kill "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
  if [[ "${KEEP_HEADLESS_LOGS:-0}" == "1" || "$exit_code" -ne 0 ]]; then
    echo "Headless test files retained at $WORK"
    if [[ -s "$WORK/server.log" ]]; then
      cat "$WORK/server.log"
    fi
  else
    rm -rf "$WORK"
  fi
}
trap cleanup EXIT

mkdir -p "$WORK/config/mods"
cp "$MOD_JAR" "$WORK/config/mods/mlogly-agent.jar"
mkfifo "$WORK/server.stdin"

(
  cd "$WORK"
  export TERM=dumb
  export MLOGLY_AGENT_PORT="$PORT"
  export MLOGLY_TEST_FIXTURES=1
  exec java -jar "$SERVER_JAR"
) <"$WORK/server.stdin" >"$WORK/server.log" 2>&1 &
SERVER_PID=$!

exec 3>"$WORK/server.stdin"
CONSOLE_FD_OPEN=1

TOKEN_FILE=""
for _ in $(seq 1 120); do
  TOKEN_FILE="$(find "$WORK/config/mods" -name agent.token -type f -print -quit 2>/dev/null || true)"
  if [[ -n "$TOKEN_FILE" ]] && curl --silent --fail --max-time 1 "$BASE_URL/health" -H "Authorization: Bearer $(cat "$TOKEN_FILE")" >/dev/null; then
    break
  fi
  if ! kill -0 "$SERVER_PID" 2>/dev/null; then
    cat "$WORK/server.log" >&2
    echo "Mindustry headless process exited before provider startup" >&2
    exit 1
  fi
  sleep 0.5
done

[[ -n "$TOKEN_FILE" ]] || { cat "$WORK/server.log" >&2; echo "Agent token was not created" >&2; exit 1; }
TOKEN="$(tr -d '\r\n' < "$TOKEN_FILE")"

# Build a real world fixture before exercising the game-facing API.
printf 'mlogly-agent-test-fixture\n' >&3
FIXTURE_LINE=""
for _ in $(seq 1 50); do
  FIXTURE_LINE="$(grep -F '[MLOGLY_TEST_FIXTURE]' "$WORK/server.log" | tail -n 1 || true)"
  if [[ -n "$FIXTURE_LINE" ]]; then break; fi
  sleep 0.1
done
[[ -n "$FIXTURE_LINE" ]] || { cat "$WORK/server.log" >&2; echo "Mindustry processor/memory fixture was not created" >&2; exit 1; }
read -r MICRO_ID CELL_ID LOGIC_ID BANK_ID < <(python3 - "$FIXTURE_LINE" <<'FIXTUREPY'
import re, sys
clean_line = re.sub(r'\x1b\[[0-9;]*m', '', sys.argv[1])
fields = dict(re.findall(r'(microProcessorId|memoryCellId|logicProcessorId|memoryBankId)=(\d+)', clean_line))
names = ("microProcessorId", "memoryCellId", "logicProcessorId", "memoryBankId")
if set(fields) != set(names):
    raise SystemExit(f"invalid fixture line: {sys.argv[1]}")
print(*(fields[name] for name in names))
FIXTUREPY
)


unauthorized="$(curl --silent --output /dev/null --write-out '%{http_code}' --max-time 3 "$BASE_URL/health")"
[[ "$unauthorized" == "401" ]] || { echo "Unauthenticated health probe returned HTTP $unauthorized, expected 401" >&2; exit 1; }

health="$(curl --silent --show-error --fail --max-time 3 "$BASE_URL/health" -H "Authorization: Bearer $TOKEN")"
bootstrap_caps="$(curl --silent --show-error --fail --max-time 3 "$BASE_URL/capabilities" -H "Authorization: Bearer $TOKEN")"

agent_post() {
  local request="$1"
  curl --silent --show-error --max-time 15 \
    -X POST "$AGENT_URL" \
    -H "Authorization: Bearer $TOKEN" \
    -H "Content-Type: application/json" \
    --data-binary "$request"
}

MLOGLY_AGENT_URL="$AGENT_URL" MLOGLY_TOKEN="$TOKEN" \
  python3 "$ROOT/scripts/headless-world-smoke.py" "$MICRO_ID" "$CELL_ID" "$LOGIC_ID" "$BANK_ID"

ping="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000001","op":"core.ping","payload":{},"meta":{}}')"
capabilities="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000002","op":"core.getCapabilities","payload":{},"meta":{}}')"
version="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000003","op":"core.getVersion","payload":{},"meta":{}}')"
commands="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000004","op":"commands.listCommands","payload":{},"meta":{"timeoutMs":10000}}')"
command_args="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000005","op":"commands.getCommandArgs","payload":{"commandId":"set"},"meta":{"timeoutMs":10000}}')"
validation="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000006","op":"commands.validateCommand","payload":{"code":"set mlogly_smoke 1"},"meta":{"timeoutMs":10000}}')"
invalid_validation="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000007","op":"commands.validateCommand","payload":{"code":"not-a-real-mlog-command x"},"meta":{"timeoutMs":10000}}')"
processors="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000008","op":"processors.list","payload":{"offset":0,"limit":100},"meta":{"timeoutMs":10000}}')"
schematic_export="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000013","op":"schematics.exportBase64","payload":{"x":0,"y":0,"x2":0,"y2":0},"meta":{"timeoutMs":10000}}')"
schematic_base64="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["payload"]["base64"])' "$schematic_export")"
schematic_inspect="$(python3 -c 'import json,sys; print(json.dumps({"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000014","op":"schematics.inspectBase64","payload":{"base64":sys.argv[1]},"meta":{"timeoutMs":10000}}))' "$schematic_base64")"
schematic_inspect="$(agent_post "$schematic_inspect")"
schematic_import_preview="$(python3 -c 'import json,sys; print(json.dumps({"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000015","op":"schematics.importBase64","payload":{"base64":sys.argv[1],"name":"headless-roundtrip","commit":False},"meta":{"timeoutMs":10000}}))' "$schematic_base64")"
schematic_import_preview="$(agent_post "$schematic_import_preview")"
schematic_import_request="$(python3 -c 'import json,sys; print(json.dumps({"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000016","op":"schematics.importBase64","payload":{"base64":sys.argv[1],"name":"headless-roundtrip","commit":True},"meta":{"timeoutMs":10000,"idempotencyKey":"smoke-schematic-import-1"}}))' "$schematic_base64")"
schematic_import="$(agent_post "$schematic_import_request")"
schematic_import_replay="$(agent_post "$schematic_import_request")"
schematic_library_export="$(python3 -c 'import json,sys; f=json.loads(sys.argv[1])["payload"]["libraryFile"]; print(json.dumps({"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000018","op":"schematics.exportBase64","payload":{"libraryFile":f},"meta":{"timeoutMs":10000}}))' "$schematic_import")"
schematic_library_export="$(agent_post "$schematic_library_export")"
journal_operation_status="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000019","op":"core.getOperationStatus","payload":{"idempotencyKey":"smoke-schematic-import-1"},"meta":{}}')"
journal_capabilities="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000020","op":"core.getCapabilities","payload":{},"meta":{}}')"
schematic_invalid="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000017","op":"schematics.inspectBase64","payload":{"base64":"not-a-schematic"},"meta":{}}')"
debug_session="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000009","op":"debug.createSession","payload":{},"meta":{"timeoutMs":10000}}')"
SESSION_ID="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["payload"]["sessionId"])' "$debug_session")"
WS_URL="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["events"]["websocketEndpoint"])' "$bootstrap_caps")"
MLOGLY_WS_URL="$WS_URL" MLOGLY_TOKEN="$TOKEN" MLOGLY_SESSION="$SESSION_ID" python3 - <<'PY'
import base64
import hashlib
import json
import os
import socket
import struct
from urllib.parse import urlsplit

url = urlsplit(os.environ["MLOGLY_WS_URL"])
token = os.environ["MLOGLY_TOKEN"]
session_id = os.environ["MLOGLY_SESSION"]
assert url.scheme == "ws" and url.hostname == "127.0.0.1", url

def connect(protocol_token, origin="http://localhost:3000"):
    sock = socket.create_connection((url.hostname, url.port), timeout=5)
    key = base64.b64encode(b"0123456789abcdef").decode("ascii")
    request = (
        f"GET {url.path} HTTP/1.1\r\n"
        f"Host: {url.hostname}:{url.port}\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        f"Sec-WebSocket-Key: {key}\r\n"
        "Sec-WebSocket-Version: 13\r\n"
        f"Origin: {origin}\r\n"
        f"Sec-WebSocket-Protocol: mlogly-agent.v1, mlogly-agent-auth.{protocol_token}\r\n"
        "\r\n"
    )
    sock.sendall(request.encode("ascii"))
    response = bytearray()
    while b"\r\n\r\n" not in response:
        chunk = sock.recv(1)
        if not chunk:
            break
        response.extend(chunk)
        assert len(response) < 16384, "handshake response too large"
    return sock, response.decode("ascii", errors="replace"), key

bad_sock, bad_response, _ = connect("invalid-token")
bad_sock.close()
assert " 401 " in bad_response.splitlines()[0], bad_response

origin_sock, origin_response, _ = connect(token, "https://not-local.example")
origin_sock.close()
assert " 403 " in origin_response.splitlines()[0], origin_response

sock, response, key = connect(token)
assert " 101 " in response.splitlines()[0], response
expected = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode("ascii")).digest()).decode("ascii")
assert f"Sec-WebSocket-Accept: {expected}" in response, response
assert "Sec-WebSocket-Protocol: mlogly-agent.v1" in response, response

def send_json(value):
    payload = json.dumps(value, separators=(",", ":")).encode("utf-8")
    mask = b"\x17\x29\x3b\x4d"
    length = len(payload)
    if length < 126:
        header = bytes([0x81, 0x80 | length])
    elif length <= 0xffff:
        header = bytes([0x81, 0xfe]) + struct.pack("!H", length)
    else:
        raise AssertionError("unexpectedly large test frame")
    masked = bytes(byte ^ mask[index % 4] for index, byte in enumerate(payload))
    sock.sendall(header + mask + masked)

def read_exact(count):
    result = bytearray()
    while len(result) < count:
        chunk = sock.recv(count - len(result))
        if not chunk:
            raise EOFError("WebSocket closed before response")
        result.extend(chunk)
    return bytes(result)

def read_json():
    first, second = read_exact(2)
    assert first & 0x80, "fragmented server frame"
    assert first & 0x0f == 1, f"expected text frame, got opcode {first & 0x0f}"
    assert not (second & 0x80), "server frames must not be masked"
    length = second & 0x7f
    if length == 126:
        length = struct.unpack("!H", read_exact(2))[0]
    elif length == 127:
        length = struct.unpack("!Q", read_exact(8))[0]
    return json.loads(read_exact(length).decode("utf-8"))

send_json({
    "apiVersion": "1.0",
    "requestId": "ws-subscribe",
    "op": "debug.subscribeTrace",
    "payload": {"sessionId": session_id, "afterSequence": 0}
})
ack = read_json()
assert ack["status"] == "ok", ack
subscription_id = ack["payload"]["subscriptionId"]

send_json({
    "apiVersion": "1.0",
    "requestId": "ws-unsubscribe",
    "op": "debug.unsubscribeTrace",
    "payload": {"subscriptionId": subscription_id}
})
unsubscribed = read_json()
assert unsubscribed["payload"]["removed"] is True, unsubscribed

send_json({
    "apiVersion": "1.0",
    "requestId": "ws-subscribe-state",
    "op": "debug.subscribeState",
    "payload": {"sessionId": session_id, "afterSequence": 0}
})
state_ack = read_json()
assert state_ack["status"] == "ok", state_ack
state_subscription_id = state_ack["payload"]["subscriptionId"]

send_json({
    "apiVersion": "1.0",
    "requestId": "ws-unsubscribe-state",
    "op": "debug.unsubscribeState",
    "payload": {"subscriptionId": state_subscription_id}
})
state_unsubscribed = read_json()
assert state_unsubscribed["payload"]["removed"] is True, state_unsubscribed

sock.close()
print("Mindustry Agent WebSocket: token/origin handshake, trace/state subscribe and unsubscribe OK")
PY
trace="$(agent_post "{\"apiVersion\":\"1.0\",\"requestId\":\"00000000-0000-4000-8000-000000000010\",\"op\":\"debug.getTrace\",\"payload\":{\"afterSequence\":0,\"limit\":100},\"meta\":{\"timeoutMs\":10000,\"sessionId\":\"$SESSION_ID\"}}")"
missing_session="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000011","op":"debug.getTrace","payload":{"afterSequence":0,"limit":100},"meta":{"timeoutMs":10000,"sessionId":"missing"}}')"
missing_idempotency="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000012","op":"processors.pause","payload":{"processorId":999999},"meta":{}}')"

python3 - "$health" "$bootstrap_caps" "$ping" "$capabilities" "$version" "$commands" "$command_args" "$validation" "$invalid_validation" "$processors" "$debug_session" "$trace" "$missing_session" "$missing_idempotency" "$schematic_export" "$schematic_inspect" \
    "$schematic_import_preview" "$schematic_import" "$schematic_import_replay" "$schematic_library_export" "$schematic_invalid" "$journal_operation_status" "$journal_capabilities" <<'PY'
import json
import sys

(
    health, bootstrap, ping, caps, version, commands, command_args,
    validation, invalid_validation, processors, debug_session, trace,
    missing_session, missing_idempotency, schematic_export, schematic_inspect,
    schematic_import_preview, schematic_import, schematic_import_replay, schematic_library_export, schematic_invalid, journal_operation_status, journal_capabilities
) = map(json.loads, sys.argv[1:])

assert health["status"] == "ok", health
assert health["providerId"] == "com.cogrift.mlogly.agent", health
assert health["gameVersion"] == "Mindustry v8 build 160.5", health
assert bootstrap["apiVersion"] == "bootstrap/0.1", bootstrap
assert bootstrap["game"]["build"] == 160, bootstrap
assert bootstrap["game"]["revision"] == 5, bootstrap
assert set(bootstrap["capabilities"]) == {"core.ping", "core.getCapabilities"}, bootstrap
assert bootstrap["security"]["bindAddress"] == "127.0.0.1", bootstrap
assert bootstrap["security"]["externalBinding"] is False, bootstrap
assert "websocket" in bootstrap["transports"], bootstrap
assert bootstrap["events"]["websocketEndpoint"].startswith("ws://127.0.0.1:"), bootstrap

assert ping["apiVersion"] == "1.0" and ping["status"] == "ok", ping
assert ping["payload"]["alive"] is True, ping
assert ping["payload"]["gameVersion"] == "Mindustry v8 build 160.5", ping
assert caps["status"] == "ok" and "processors" in caps["payload"]["namespaces"], caps
assert "build.patchProgram" in caps["payload"]["namespaces"]["build"], caps
assert "objects.getSchema" in caps["payload"]["namespaces"]["objects"], caps
assert caps["payload"]["objectSchemaRevisions"]["building"].startswith("mindustry-160.5"), caps
assert caps["payload"]["modCommandSchemaApiVersion"] == 2, caps
assert caps["payload"]["effectSchemaVersion"] == 1, caps
assert caps["payload"]["operationJournal"]["durable"] is True, caps
assert caps["payload"]["operationJournal"]["healthy"] is True, caps
assert caps["payload"]["traceHistory"]["durable"] is True, caps
assert caps["payload"]["traceHistory"]["healthy"] is True, caps
assert caps["payload"]["traceHistory"]["maxEvents"] == 5000, caps
assert caps["payload"]["traceHistory"]["persistedThroughSequence"] <= caps["payload"]["traceHistory"]["latestSequence"], caps
assert "commands.listCommands" in caps["payload"]["namespaces"]["commands"], caps
assert "processors.getTopology" in caps["payload"]["namespaces"]["processors"], caps
assert "debug.subscribeTrace" in caps["payload"]["namespaces"]["debug"], caps
assert "debug.unsubscribeTrace" in caps["payload"]["namespaces"]["debug"], caps
assert caps["payload"]["runtimeClock"]["symbol"] == "@second", caps
assert caps["payload"]["runtimeClock"]["pausesWithSimulation"] is True, caps
assert caps["payload"]["limits"]["maxProgramPatchEdits"] == 256, caps
assert caps["payload"]["limits"]["maxSchematicDecompressedBytes"] == 16 * 1024 * 1024, caps
assert caps["payload"]["events"]["supported"] is True, caps
assert caps["payload"]["events"]["websocketEndpoint"].startswith("ws://127.0.0.1:"), caps
assert version["payload"]["apiVersion"] == "1.0", version
assert version["payload"]["game"]["revision"] == 5, version

command_list = commands["payload"]["commands"]
ids = {item["commandId"] for item in command_list}
assert len(command_list) >= 10, commands
assert {"set", "op", "read", "write"}.issubset(ids), sorted(ids)
assert command_args["payload"]["command"]["commandId"] == "set", command_args
assert debug_session["payload"]["sessionId"], debug_session
assert debug_session["payload"]["expiresAt"] > debug_session["payload"]["createdAt"], debug_session
assert missing_session["error"]["code"] == "SESSION_NOT_FOUND", missing_session
assert validation["payload"]["valid"] is True, validation
assert validation["payload"]["instructionCount"] == 1, validation
assert validation["payload"]["effectClass"] == "unclassified", validation
assert invalid_validation["payload"]["valid"] is False, invalid_validation
assert isinstance(processors["payload"]["processors"], list), processors
assert processors["payload"]["total"] == 2, processors
assert trace["payload"]["coverage"] == "sampled", trace
assert trace["payload"]["samplingMode"] == "application-update", trace
assert missing_idempotency["error"]["code"] == "MISSING_IDEMPOTENCY_KEY", missing_idempotency
assert "schematics" in caps["payload"]["namespaces"], caps
assert set(caps["payload"]["namespaces"]["schematics"]) == {"schematics.inspectBase64", "schematics.importBase64", "schematics.exportBase64"}, caps
assert schematic_export["status"] == "ok", schematic_export
assert schematic_export["payload"]["format"] == "mindustry-msch-base64", schematic_export
assert schematic_export["payload"]["base64"].startswith("bXNjaA"), schematic_export
assert schematic_export["payload"]["width"] == 1 and schematic_export["payload"]["height"] == 1, schematic_export
assert schematic_inspect["status"] == "ok" and schematic_inspect["payload"]["valid"] is True, schematic_inspect
assert schematic_inspect["payload"]["tileCount"] == schematic_export["payload"]["tileCount"], schematic_inspect
assert schematic_import_preview["status"] == "ok" and schematic_import_preview["payload"]["committed"] is False, schematic_import_preview
assert schematic_import["status"] == "ok" and schematic_import["payload"]["committed"] is True, schematic_import
assert schematic_import["payload"]["libraryFile"].endswith(".msch"), schematic_import
assert schematic_import_replay["status"] == "ok", schematic_import_replay
assert schematic_import_replay["payload"]["libraryFile"] == schematic_import["payload"]["libraryFile"], schematic_import_replay
assert schematic_library_export["status"] == "ok" and schematic_library_export["payload"]["source"] == "library", schematic_library_export
assert schematic_library_export["payload"]["width"] == schematic_export["payload"]["width"], schematic_library_export
assert schematic_library_export["payload"]["height"] == schematic_export["payload"]["height"], schematic_library_export
assert schematic_invalid["status"] == "error" and schematic_invalid["error"]["code"] == "INVALID_SCHEMATIC_BASE64", schematic_invalid
assert journal_operation_status["status"] == "ok", journal_operation_status
assert journal_operation_status["payload"]["operation"]["state"] == "COMPLETED", journal_operation_status
assert journal_capabilities["payload"]["operationJournal"]["durable"] is True, journal_capabilities
assert journal_capabilities["payload"]["operationJournal"]["healthy"] is True, journal_capabilities
assert journal_capabilities["payload"]["operationJournal"]["activeOperations"] >= 1, journal_capabilities

print("Mindustry Agent API v1: ping/capabilities/commands/processors/debug and schematic Base64 round-trip OK")
print(f"Discovered {len(command_list)} live LML commands; processors in headless world: {processors['payload']['total']}")
PY

printf 'mlogly-agent-status\nexit\n' >&3
exec 3>&-
CONSOLE_FD_OPEN=0

for _ in $(seq 1 50); do
  process_state="$(ps -o stat= -p "$SERVER_PID" 2>/dev/null | tr -d '[:space:]' || true)"
  if [[ -z "$process_state" || "$process_state" == Z* ]]; then
    break
  fi
  sleep 0.2
done

process_state="$(ps -o stat= -p "$SERVER_PID" 2>/dev/null | tr -d '[:space:]' || true)"
if [[ -n "$process_state" && "$process_state" != Z* ]]; then
  echo "Mindustry server did not stop after the exit command (process state: $process_state)" >&2
  kill "$SERVER_PID" 2>/dev/null || true
  wait "$SERVER_PID" 2>/dev/null || true
  SERVER_PID=""
  exit 1
fi

server_status=0
wait "$SERVER_PID" || server_status=$?
SERVER_PID=""
if [[ "$server_status" -ne 0 ]]; then
  echo "Mindustry server exited with status $server_status" >&2
  exit "$server_status"
fi

# Relaunch the real game process against the same config directory. The operation
# journal must restore the committed import result and replay the same idempotency key.
mkfifo "$WORK/server-restart.stdin"
(
  cd "$WORK"
  export TERM=dumb
  export MLOGLY_AGENT_PORT="$PORT"
  export MLOGLY_TEST_FIXTURES=1
  exec java -jar "$SERVER_JAR"
) <"$WORK/server-restart.stdin" >"$WORK/server-restart.log" 2>&1 &
SERVER_PID=$!
exec 3>"$WORK/server-restart.stdin"
CONSOLE_FD_OPEN=1

for _ in $(seq 1 120); do
  if curl --silent --fail --max-time 1 "$BASE_URL/health" \
      -H "Authorization: Bearer $TOKEN" >/dev/null; then
    break
  fi
  if ! kill -0 "$SERVER_PID" 2>/dev/null; then
    cat "$WORK/server-restart.log" >&2
    echo "Mindustry restart exited before provider startup" >&2
    exit 1
  fi
  sleep 0.5
done

restart_replay="$(agent_post "$schematic_import_request")"
restart_operation_status="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000021","op":"core.getOperationStatus","payload":{"idempotencyKey":"smoke-schematic-import-1"},"meta":{}}')"
memory_write_replay_request="$(python3 -c 'import json,sys; print(json.dumps({"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000023","op":"memory.writeCell","payload":{"processorId":int(sys.argv[1]),"memoryId":int(sys.argv[2]),"address":7,"value":42.5},"meta":{"idempotencyKey":"world-smoke-cell-write-1"}}))' "$MICRO_ID" "$CELL_ID")"
memory_write_replay="$(agent_post "$memory_write_replay_request")"
memory_write_operation_status="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000024","op":"core.getOperationStatus","payload":{"idempotencyKey":"world-smoke-cell-write-1"},"meta":{}}')"
restart_capabilities="$(agent_post '{"apiVersion":"1.0","requestId":"00000000-0000-4000-8000-000000000022","op":"core.getCapabilities","payload":{},"meta":{}}')"
python3 - "$restart_replay" "$restart_operation_status" "$restart_capabilities" "$memory_write_replay" "$memory_write_operation_status" <<'PY'
import json
import sys
replay, operation_status, capabilities, memory_replay, memory_operation_status = map(json.loads, sys.argv[1:])
assert replay["status"] == "ok", replay
assert replay["payload"]["committed"] is True, replay
assert replay["payload"]["libraryFile"].endswith(".msch"), replay
assert operation_status["status"] == "ok", operation_status
assert operation_status["payload"]["operation"]["state"] == "COMPLETED", operation_status
assert operation_status["payload"]["operation"]["payload"]["libraryFile"] == replay["payload"]["libraryFile"], operation_status
assert capabilities["status"] == "ok", capabilities
assert capabilities["payload"]["operationJournal"]["durable"] is True, capabilities
assert capabilities["payload"]["operationJournal"]["healthy"] is True, capabilities
assert capabilities["payload"]["traceHistory"]["durable"] is True, capabilities
assert capabilities["payload"]["traceHistory"]["healthy"] is True, capabilities
assert memory_replay["status"] == "ok" and memory_replay["payload"]["newValue"] == 42.5, memory_replay
assert memory_operation_status["status"] == "ok", memory_operation_status
assert memory_operation_status["payload"]["operation"]["state"] == "COMPLETED", memory_operation_status
assert memory_operation_status["payload"]["operation"]["payload"]["newValue"] == 42.5, memory_operation_status
print("Mindustry restart: durable schematic and memory mutation replay plus trace-history bootstrap OK")
PY

printf 'mlogly-agent-status\nexit\n' >&3
exec 3>&-
CONSOLE_FD_OPEN=0

for _ in $(seq 1 50); do
  process_state="$(ps -o stat= -p "$SERVER_PID" 2>/dev/null | tr -d '[:space:]' || true)"
  if [[ -z "$process_state" || "$process_state" == Z* ]]; then break; fi
  sleep 0.2
done
process_state="$(ps -o stat= -p "$SERVER_PID" 2>/dev/null | tr -d '[:space:]' || true)"
if [[ -n "$process_state" && "$process_state" != Z* ]]; then
  echo "Mindustry restarted server did not stop after exit (state: $process_state)" >&2
  kill "$SERVER_PID" 2>/dev/null || true
  wait "$SERVER_PID" 2>/dev/null || true
  SERVER_PID=""
  exit 1
fi
restart_status=0
wait "$SERVER_PID" || restart_status=$?
SERVER_PID=""
if [[ "$restart_status" -ne 0 ]]; then
  echo "Mindustry restarted server exited with status $restart_status" >&2
  exit "$restart_status"
fi

python3 - "$WORK/server-restart.log" <<'PY'
from pathlib import Path
import sys
raw = Path(sys.argv[1]).read_text(errors="replace")
clean = []
index = 0
while index < len(raw):
    if ord(raw[index]) == 27:
        index += 1
        if index < len(raw) and raw[index] == "[":
            index += 1
            while index < len(raw) and not ("@" <= raw[index] <= "~"):
                index += 1
            if index < len(raw):
                index += 1
        elif index < len(raw):
            index += 1
        continue
    clean.append(raw[index])
    index += 1
log = "".join(clean)
assert "Agent API ready:" in log, log
assert "provider=com.cogrift.mlogly.agent" in log, log
assert "state=ready" in log, log
PY

python3 - "$WORK/server.log" <<'PY'
from pathlib import Path
import sys

log_path = Path(sys.argv[1])
raw = log_path.read_text(errors="replace")

# Remove ANSI CSI control sequences without relying on regex escape parsing.
clean_chars = []
index = 0
while index < len(raw):
    if ord(raw[index]) == 27:
        index += 1
        if index < len(raw) and raw[index] == "[":
            index += 1
            while index < len(raw) and not ("@" <= raw[index] <= "~"):
                index += 1
            if index < len(raw):
                index += 1
        elif index < len(raw):
            index += 1
        continue
    clean_chars.append(raw[index])
    index += 1

clean = "".join(clean_chars)
log_path.with_suffix(".clean.log").write_text(clean)

required = {
    "provider startup": "Agent API ready:",
    "status command identity": "provider=com.cogrift.mlogly.agent",
    "status command state": "state=ready",
}
missing = [label for label, fragment in required.items() if fragment not in clean]
if missing:
    print("Headless server log is missing expected records: " + ", ".join(missing), file=sys.stderr)
    print(clean, file=sys.stderr)
    raise SystemExit(1)

print(clean)
PY
echo "Mindustry v8 build 160.5 loaded mlogly-agent and passed the Agent API v1 integration smoke test."
