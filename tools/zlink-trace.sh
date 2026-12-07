#!/usr/bin/env bash
# Everything GlitchTip has for one trace id: issues (tag trace_id) and log lines (app + gateway + Zed calls).
# Usage: tools/zlink-trace.sh <trace_id> [hours=72]
# Token: $GLITCHTIP_TOKEN, or token=… from $GLITCHTIP_TOKEN_FILE (default: the m42 read-only token).
set -euo pipefail
trace=${1:?usage: zlink-trace.sh <trace_id> [hours]}
trace=${trace//-/}
base=${GLITCHTIP_URL:-https://sen.m42.cx}
token=${GLITCHTIP_TOKEN:-$(sed -n 's/^token=//p' "${GLITCHTIP_TOKEN_FILE:-/prj/m42cx-network/keys/glitchtip-api-token-readonly}")}
get() { curl -fsS -H "Authorization: Bearer $token" "$base/api/0/$1"; }

echo "== issues with trace_id:$trace"
get "projects/m42/zed/issues/?query=trace_id:$trace" | python3 -c '
import json, sys
for issue in json.load(sys.stdin):
    print("  %-8s %-7s x%-5s %s  %s" % (issue["shortId"], issue["level"], issue["count"], issue["title"], issue["permalink"]))'

echo "== log lines (oldest first)"
get "organizations/m42/logs/?project=2&query=$trace" | python3 -c '
import json, sys
rows = sorted(json.load(sys.stdin), key=lambda row: row["timestamp"])
for row in rows:
    data = row.get("data") or {}
    print("%s %-8s %-5s %s" % (row["timestamp"][11:23], data.get("component", "?"), row["level"], row["body"]))
    for key in ("request.body", "response.body"):
        if data.get(key):
            print("    %s: %s" % (key, str(data[key])[:600]))'
