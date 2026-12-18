#!/usr/bin/env python3
"""Exercise the Agent API against real Mindustry processors and memory blocks."""
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid

URL = os.environ["MLOGLY_AGENT_URL"]
TOKEN = os.environ["MLOGLY_TOKEN"]
micro_id, cell_id, logic_id, bank_id = map(int, sys.argv[1:5])


def request(op, payload=None, key=None, session=None):
    meta = {"timeoutMs": 10000}
    if key:
        meta["idempotencyKey"] = key
    if session:
        meta["sessionId"] = session
    body = {"apiVersion": "1.0", "requestId": str(uuid.uuid4()),
            "op": op, "payload": payload or {}, "meta": meta}
    req = urllib.request.Request(
        URL, data=json.dumps(body, separators=(",", ":")).encode(),
        headers={"Authorization": f"Bearer {TOKEN}", "Content-Type": "application/json"},
        method="POST")
    try:
        with urllib.request.urlopen(req, timeout=15) as response:
            envelope = json.loads(response.read())
    except urllib.error.HTTPError as error:
        envelope = json.loads(error.read())
    if envelope.get("status") != "ok":
        raise AssertionError(f"{op}: {envelope}")
    return envelope["payload"]


def rejects(op, payload, code, key=None):
    meta = {"timeoutMs": 10000}
    if key:
        meta["idempotencyKey"] = key
    body = {"apiVersion": "1.0", "requestId": str(uuid.uuid4()),
            "op": op, "payload": payload, "meta": meta}
    req = urllib.request.Request(
        URL, data=json.dumps(body, separators=(",", ":")).encode(),
        headers={"Authorization": f"Bearer {TOKEN}", "Content-Type": "application/json"},
        method="POST")
    try:
        with urllib.request.urlopen(req, timeout=15) as response:
            envelope = json.loads(response.read())
    except urllib.error.HTTPError as error:
        envelope = json.loads(error.read())
    assert envelope.get("status") == "error", envelope
    assert envelope.get("error", {}).get("code") == code, envelope


# Live discovery, processor state, topology and variables.
listed = request("processors.list", {"offset": 0, "limit": 100})
assert listed["total"] == 2, listed
ids = {item["processorId"] for item in listed["processors"]}
assert {micro_id, logic_id}.issubset(ids), listed
micro = request("processors.getState", {"processorId": micro_id})
logic = request("processors.getState", {"processorId": logic_id})
assert micro["blockName"] == "micro-processor" and logic["blockName"] == "logic-processor", (micro, logic)
assert not micro["enabled"] and not logic["enabled"], (micro, logic)
assert micro["instructionCount"] >= 1 and logic["instructionCount"] >= 1, (micro, logic)
topology = request("processors.getTopology", {"processorId": micro_id})
assert topology["linkCount"] == 1 and topology["links"][0]["valid"], topology
cell_link_name = topology["links"][0]["name"]
variables = request("processors.getVars", {"processorId": micro_id})
assert any(item["name"] == "mlogly_probe" for item in variables["variables"]), variables

# Processor variable mutation and idempotent replay.
var_payload = {"processorId": micro_id, "name": "mlogly_probe", "value": 99}
var_result = request("processors.setVar", var_payload, "world-smoke-set-var-1")
assert var_result["newValue"] == 99, var_result
assert request("processors.setVar", var_payload, "world-smoke-set-var-1") == var_result
rejects("processors.setVar", {"processorId": micro_id, "name": "@counter", "value": 0},
        "READ_ONLY_SYMBOL", "world-smoke-readonly-symbol-1")

# Native MemoryBuild reads/writes through both memory block capacities.
cell_payload = {"processorId": micro_id, "memoryId": cell_id, "address": 7, "value": 42.5}
cell_write = request("memory.writeCell", cell_payload, "world-smoke-cell-write-1")
assert cell_write["written"] and cell_write["newValue"] == 42.5, cell_write
assert request("memory.writeCell", cell_payload, "world-smoke-cell-write-1") == cell_write
cell_read = request("memory.readCell", {
    "processorId": micro_id, "linkName": cell_link_name, "address": 7
})
assert cell_read["value"] == 42.5 and cell_read["capacity"] == 64, cell_read

bank_payload = {"processorId": logic_id, "memoryId": bank_id, "address": 17, "value": 512.25}
bank_write = request("memory.writeBank", bank_payload, "world-smoke-bank-write-1")
assert bank_write["written"] and bank_write["newValue"] == 512.25, bank_write
bank_read = request("memory.readBank", {k: v for k, v in bank_payload.items() if k != "value"})
assert bank_read["value"] == 512.25 and bank_read["capacity"] == 512, bank_read

rejects("memory.readCell", {"processorId": micro_id, "memoryId": cell_id, "address": 64}, "OUT_OF_BOUNDS")
rejects("memory.readCell", {"processorId": logic_id, "memoryId": bank_id, "address": 0}, "MEMORY_KIND_MISMATCH")
rejects("memory.readCell", {"processorId": micro_id, "memoryId": bank_id, "address": 0}, "LINK_NOT_AVAILABLE")

# Building schema and optimistic revision-checked mutation.
object_id = f"building:{micro_id}"
schema = request("objects.getSchema", {"objectType": "building"})
assert any(p["name"] == "enabled" and p["writable"] for p in schema["properties"]), schema
state = request("objects.getState", {"objectId": object_id})
updated = request("objects.setState", {
    "objectId": object_id, "property": "enabled", "value": True,
    "expectedRevision": state["revision"],
}, "world-smoke-object-enabled-1")
assert updated["value"] is True, updated
rejects("objects.setState", {
    "objectId": object_id, "property": "enabled", "value": False,
    "expectedRevision": state["revision"],
}, "STALE_OBJECT_REVISION", "world-smoke-stale-object-1")

# Pause/resume/stop/restart exercise native processor lifecycle.
assert request("processors.pause", {"processorId": logic_id}, "world-smoke-pause-1")["enabled"] is False
assert request("processors.resume", {"processorId": logic_id}, "world-smoke-resume-1")["enabled"] is True
assert request("processors.stop", {"processorId": logic_id}, "world-smoke-stop-1")["enabled"] is False
assert request("processors.restart", {"processorId": logic_id}, "world-smoke-restart-1")["enabled"] is True

# Native assembler preview/commit and revision-checked source patch.
micro = request("processors.getState", {"processorId": micro_id})
preview = request("build.buildBlock", {
    "processorId": micro_id, "code": "set mlogly_probe 13", "commit": False})
assert preview["accepted"] and not preview["committed"], preview
built = request("build.buildBlock", {
    "processorId": micro_id, "code": "set mlogly_probe 13", "commit": True,
    "expectedProgramRevision": micro["programRevision"],
}, "world-smoke-build-1")
assert built["committed"], built
rejects("build.buildBlock", {
    "processorId": micro_id, "code": "set mlogly_probe 12", "commit": True,
    "expectedProgramRevision": micro["programRevision"],
}, "STALE_PROGRAM_REVISION", "world-smoke-stale-build-1")

patch = {"processorId": micro_id, "expectedProgramRevision": built["programRevision"],
         "edits": [{"startLine": 0, "deleteLineCount": 1, "insertText": "set mlogly_probe 14"}]}
patch_preview = request("build.patchProgram", {**patch, "commit": False})
assert not patch_preview["committed"] and "set mlogly_probe 14" in patch_preview["previewSource"], patch_preview
patched = request("build.patchProgram", {**patch, "commit": True}, "world-smoke-patch-1")
assert patched["committed"], patched
rejects("build.patchProgram", {**patch, "commit": True},
        "STALE_PROGRAM_REVISION", "world-smoke-stale-patch-1")

# Live debug session and sampled trace.
session = request("debug.createSession")
session_id = session["sessionId"]
debug_state = request("debug.getState", {"processorId": micro_id}, session=session_id)
assert debug_state["processorId"] == micro_id, debug_state
time.sleep(0.5)
trace = request("debug.getTrace", {"afterSequence": 0, "limit": 100}, session=session_id)
assert trace["coverage"] == "sampled" and trace["samplingMode"] == "application-update", trace

print("Mindustry live-world conformance: processors, linked cell/bank memory, variables, lifecycle, object schema, native build/patch and debug trace OK")
print("Durable mutation keys: world-smoke-set-var-1, world-smoke-cell-write-1, world-smoke-bank-write-1")
