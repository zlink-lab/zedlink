#!/usr/bin/env bash
# GlitchTip (Sentry-compatible API) helper for the glitchtip-fix skill.
# Reads use the read-only token, writes the full one. Tokens are never printed.
set -euo pipefail
# Tokens and settings come from .env in the repository root (gitignored; see .env.example).
# Variables already set in the environment win over .env.
ROOT=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
if [ -f "$ROOT/.env" ]; then
  while IFS='=' read -r key value; do
    case "$key" in GLITCHTIP_*) [ -n "${!key:-}" ] || export "$key=${value%$'\r'}" ;; esac
  done < <(grep -E '^GLITCHTIP_[A-Z_]+=' "$ROOT/.env")
fi
BASE=${GLITCHTIP_URL:-https://sen.m42.cx}/api/0
ORG=${GLITCHTIP_ORG:-m42}
PROJECT=${GLITCHTIP_PROJECT:-zed}
PROJECT_ID=${GLITCHTIP_PROJECT_ID:-2}
ro() { echo "${GLITCHTIP_TOKEN_RO:?GLITCHTIP_TOKEN_RO missing: add it to $ROOT/.env (see .env.example)}"; }
rw() { echo "${GLITCHTIP_TOKEN_RW:?GLITCHTIP_TOKEN_RW missing: add it to $ROOT/.env (see .env.example)}"; }
get() { curl -fsS -H "Authorization: Bearer $(ro)" "$BASE/$1"; }
put() { curl -fsS -X PUT -H "Authorization: Bearer $(rw)" -H 'Content-Type: application/json' "$BASE/$1" -d "$2"; }
post() { curl -fsS -X POST -H "Authorization: Bearer $(rw)" -H 'Content-Type: application/json' "$BASE/$1" -d "$2"; }
enc() { python3 -c 'import sys, urllib.parse; print(urllib.parse.quote(sys.argv[1]))' "$1"; }
py() { python3 -c "$1"; }

cmd=${1:-help}; shift || true
case "$cmd" in
  list)   # list [query] [sort] [limit]  — default: unresolved, newest activity first
    q=${1:-is:unresolved}; sort=${2:--last_seen}; limit=${3:-25}
    get "projects/$ORG/$PROJECT/issues/?query=$(enc "$q")&sort=$sort&limit=$limit" | py '
import json, sys
for i in json.load(sys.stdin):
    print("%-6s %-8s %-7s %-10s x%-5s last %s  %s" % (i["id"], i["shortId"], i["level"], i["status"], i["count"], i["lastSeen"][:19], i["title"][:140]))' ;;
  show)   # show <issue_id> — issue + tags summary + latest event (message, tags, extra, exception, last breadcrumbs)
    id=${1:?issue id}
    get "issues/$id/" | py '
import json, sys
i = json.load(sys.stdin)
print("%s %s [%s/%s] x%s first %s last %s\n%s\n%s" % (i["shortId"], i["title"], i["level"], i["status"], i["count"], i["firstSeen"][:19], i["lastSeen"][:19], i["permalink"], i.get("culprit") or ""))'
    echo "-- tags (top values)"
    get "issues/$id/tags/" | py '
import json, sys
for t in json.load(sys.stdin):
    print("  %-16s %s" % (t["key"], ", ".join("%s(%s)" % (v["value"], v["count"]) for v in t["topValues"][:5])))'
    echo "-- latest event"
    get "issues/$id/events/latest/" | py '
import json, sys
e = json.load(sys.stdin)
print("event", e["eventID"], e["dateCreated"][:19], "platform", e["platform"])
print("message:", (e.get("message") or "")[:2000])
print("tags:", ", ".join("%s=%s" % (t["key"], t["value"]) for t in e.get("tags", [])))
for k, v in (e.get("context") or {}).items():
    print("extra %s: %s" % (k, str(v)[:3000]))
trace = (e.get("contexts") or {}).get("trace") or {}
if trace: print("trace_id:", trace.get("trace_id"))
for entry in e.get("entries", []):
    if entry["type"] == "exception":
        for v in entry["data"]["values"]:
            print("exception %s: %s" % (v.get("type"), v.get("value")))
            for f in ((v.get("stacktrace") or {}).get("frames") or [])[-25:][::-1]:
                print("   at %s %s:%s%s" % (f.get("function"), f.get("filename") or f.get("module"), f.get("lineNo") or f.get("lineno"), "  (app)" if f.get("inApp") or f.get("in_app") else ""))
    if entry["type"] == "breadcrumbs":
        for b in entry["data"]["values"][-15:]:
            print("  crumb %s %s %s" % ((b.get("timestamp") or "")[11:19], b.get("category"), (b.get("message") or "")[:300]))' ;;
  events) # events <issue_id> — all events of an issue (time, release, trace)
    get "issues/${1:?issue id}/events/" | py '
import json, sys
for e in json.load(sys.stdin):
    tags = {t["key"]: t["value"] for t in e.get("tags", [])}
    print((e.get("dateCreated") or e.get("date_created") or "")[:19], tags.get("release", "-"), tags.get("trace_id", "-"), tags.get("device.id", "-"), (e.get("title") or "")[:100])' ;;
  logs)   # logs <text|trace_id> [limit] — structured log lines (full-text search on the body)
    get "organizations/$ORG/logs/?project=$PROJECT_ID&query=$(enc "${1:?text}")&limit=${2:-100}" | py '
import json, sys
for r in sorted(json.load(sys.stdin), key=lambda r: r["timestamp"]):
    d = r.get("data") or {}
    print("%s %-8s %-5s %s" % (r["timestamp"][11:23], d.get("component", "?"), r["level"], r["body"]))
    for k in ("request.body", "response.body"):
        if d.get(k): print("    %s: %s" % (k, str(d[k])[:1500]))' ;;
  trace)  # trace <trace_id> — issues + logs of one request across app, gateway and Zed
    t=${1:?trace id}; t=${t//-/}
    echo "== issues"; "$0" list "trace_id:$t" -last_seen 50
    echo "== logs";   "$0" logs "$t" 200 ;;
  resolve|ignore|reopen) # resolve <id...> — status change (bulk endpoint)
    status=$([ "$cmd" = resolve ] && echo resolved || ([ "$cmd" = ignore ] && echo ignored || echo unresolved))
    q=$(printf 'id=%s&' "$@"); put "organizations/$ORG/issues/?${q%&}" "{\"status\":\"$status\"}"; echo ;;
  comment) # comment <id> <text> — note on the issue (e.g. the fix commit)
    id=${1:?issue id}; shift
    post "issues/$id/comments/" "$(python3 -c 'import json, sys; print(json.dumps({"data": {"text": sys.argv[1]}}))' "$*")" >/dev/null && echo "commented $id" ;;
  *) sed -n '2,3p;/^  [a-z|]*)/p' "$0" ;;
esac
