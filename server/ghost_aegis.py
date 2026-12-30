"""AegisGraph control for MIYA and GHOST, called through the relay's /tool endpoint.

What the assistants can do: check status, start the AegisGraph stack, list tasks, read one task's
progress and findings, list pending approvals, read a finished report, start a new investigation
and use the kill-switch. Starting an investigation and the kill-switch need a spoken "yes" first
(a second call with confirm=true within 3 minutes).

What they cannot do: approve or reject intents, or confirm a task's scope. Those stay in the
AegisGraph console, so a spoken command can never widen what AegisGraph is allowed to touch. A new
task created here has no operator scope, so AegisGraph holds it in SCOPE_REVIEW until you confirm.

The API key is read from AegisGraph's own .env on the PC for each call and is never returned.
"""
import json
import os
import pathlib
import subprocess
import threading
import time
import urllib.error
import urllib.request

AEGIS_HOME = pathlib.Path(os.environ.get("AEGIS_HOME", str(pathlib.Path.home() / "aegisgraph")))
API = os.environ.get("AEGIS_API", "http://127.0.0.1:8700")
OPERATOR = "miya-voice"
CONFIRM_SECONDS = 180

_pending = {}  # op -> (args, expires)
_lock = threading.Lock()


class NotRunning(Exception):
    pass


def _key():
    try:
        for line in (AEGIS_HOME / ".env").read_text().splitlines():
            if line.startswith("AEGIS_API_KEY="):
                return line.split("=", 1)[1].strip().strip('"').strip("'")
    except OSError:
        pass
    return ""


def _call(method, path, body=None, raw=False, timeout=15):
    key = _key()
    if not key:
        raise NotRunning("AegisGraph's API key isn't set up in its .env.")
    req = urllib.request.Request(API + path, method=method,
                                 data=json.dumps(body).encode() if body is not None else None,
                                 headers={"Authorization": "Bearer " + key, "Content-Type": "application/json",
                                          "X-Aegis-Operator": OPERATOR})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            data = r.read(2_000_000)
    except urllib.error.HTTPError as e:
        detail = e.read(2000).decode("utf-8", "replace")
        try:
            detail = json.loads(detail).get("detail", detail)
        except ValueError:
            pass
        raise RuntimeError("AegisGraph said %s: %s" % (e.code, detail)) from None
    except (urllib.error.URLError, ConnectionError, TimeoutError, OSError):
        raise NotRunning("AegisGraph isn't running. Say \"start AegisGraph\" to bring it up.") from None
    return data.decode("utf-8", "replace") if raw else json.loads(data)


def _short(t):
    return t["id"][:8]


def _find_task(ref):
    tasks = _call("GET", "/api/tasks")
    if not tasks:
        raise RuntimeError("There are no AegisGraph tasks yet.")
    ref = (ref or "latest").strip().lower()
    if ref in ("latest", "last", "newest", "recent", ""):
        return tasks[0]
    for t in tasks:
        if t["id"].lower().startswith(ref):
            return t
    for t in tasks:
        if ref in t["objective"].lower():
            return t
    raise RuntimeError("No task matches %r." % ref)


def _ask_confirm(op, args, question):
    with _lock:
        _pending[op] = (args, time.time() + CONFIRM_SECONDS)
    return ("NOT DONE YET. Ask the user exactly: \"%s\" Only if they clearly say yes, call aegis with "
            "{\"op\": \"%s\", \"confirm\": true}. If they say no, say it's cancelled." % (question, op))


def _take_confirm(op):
    with _lock:
        args, exp = _pending.pop(op, (None, 0))
    if args is None or time.time() > exp:
        return None
    return args


def _start_stack():
    script = AEGIS_HOME / "scripts" / "aegis-ctl.sh"
    if not script.exists():
        return "AegisGraph's control script isn't at %s." % script
    try:
        _call("GET", "/api/health", timeout=3)
        return "AegisGraph is already running."
    except NotRunning:
        pass
    log = open(AEGIS_HOME / ".runtime-start.log", "ab")
    subprocess.Popen([str(script), "start"], cwd=str(AEGIS_HOME), stdout=log, stderr=log,
                     stdin=subprocess.DEVNULL, start_new_session=True)
    return "Starting AegisGraph. It takes about a minute; ask me for its status after that."


def _status():
    h = _call("GET", "/api/health", timeout=5)
    tasks = _call("GET", "/api/tasks")
    appr = _call("GET", "/api/approvals")
    counts = {}
    for t in tasks:
        counts[t["status"]] = counts.get(t["status"], 0) + 1
    parts = ", ".join("%d %s" % (n, s.lower().replace("_", " ")) for s, n in sorted(counts.items())) or "no tasks"
    return ("AegisGraph is running (%s sandbox, %s workers). Tasks: %s. %d action%s waiting for approval in the console."
            % (h.get("sandbox"), h.get("workers"), parts, len(appr), "" if len(appr) == 1 else "s"))


def _tasks():
    tasks = _call("GET", "/api/tasks")[:6]
    if not tasks:
        return "There are no AegisGraph tasks yet."
    return "\n".join("%s · %s · %s · %d tool calls" % (_short(t), t["status"], t["objective"][:90], t.get("tool_calls") or 0)
                     for t in tasks)


def _task(ref):
    t = _find_task(ref)
    d = _call("GET", "/api/tasks/" + t["id"])
    task, intents, findings = d["task"], d["intents"], d["findings"]
    by = {}
    for i in intents:
        by[i["status"]] = by.get(i["status"], 0) + 1
    out = ["Task %s: %s" % (_short(task), task["objective"][:200]),
           "Status: %s%s" % (task["status"], " (%s)" % task["halt_reason"] if task.get("halt_reason") else ""),
           "Actions: " + (", ".join("%d %s" % (n, s.lower()) for s, n in by.items()) or "none yet")]
    if task["status"] == "SCOPE_REVIEW":
        out.append("Waiting for you to confirm its scope in the AegisGraph console (127.0.0.1:3000).")
    if findings:
        out.append("Findings:")
        rank = {"critical": 0, "high": 1, "medium": 2, "low": 3, "info": 4}
        for f in sorted(findings, key=lambda f: rank.get(str(f.get("severity")).lower(), 9))[:6]:
            out.append("- [%s, %s] %s%s" % (f.get("severity"), f.get("status"), f.get("title"),
                                            " on " + f["target"] if f.get("target") else ""))
    else:
        out.append("No findings yet.")
    return "\n".join(out)


def _approvals():
    rows = _call("GET", "/api/approvals")
    if not rows:
        return "Nothing is waiting for approval."
    lines = ["%d action%s waiting for approval. Approve or reject them in the AegisGraph console; I can't do that by voice."
             % (len(rows), "" if len(rows) == 1 else "s")]
    for r in rows[:6]:
        lines.append("- %s (%s risk) on %s, task %s" % (r["tool"], r["risk_tier"], ", ".join(r.get("targets") or []) or "no target",
                                                    r["task_id"][:8]))
    return "\n".join(lines)


def _report(ref, limit):
    t = _find_task(ref)
    if not t.get("report"):
        return "Task %s has no report yet (status %s)." % (_short(t), t["status"])
    md = _call("GET", "/api/tasks/%s/report?fmt=md" % t["id"], raw=True)
    return ("Report for task %s (summarise it briefly):\n" % _short(t)) + md[:max(400, limit - 80)]


def run(args, limit):
    op = str(args.get("op", "status")).strip().lower()
    confirm = args.get("confirm") in (True, "true", "yes", 1)
    try:
        if op in ("status", "health", ""):
            return _status()
        if op in ("start", "up", "launch"):
            return _start_stack()
        if op in ("tasks", "list"):
            return _tasks()
        if op in ("task", "progress", "show"):
            return _task(str(args.get("task", "")))
        if op in ("approvals", "pending"):
            return _approvals()
        if op == "report":
            return _report(str(args.get("task", "")), limit)
        if op in ("new", "investigate", "create"):
            if confirm:
                a = _take_confirm("new")
                if a is None:
                    return "There's no new investigation waiting to be confirmed."
                t = _call("POST", "/api/tasks", {"objective": a["objective"]})
                return ("Created task %s. AegisGraph is proposing a scope; nothing runs until you confirm it in the console "
                        "(127.0.0.1:3000)." % t["id"][:8])
            objective = str(args.get("objective", "")).strip()
            if len(objective) < 3:
                return "What should the investigation be about?"
            return _ask_confirm("new", {"objective": objective[:2000]},
                                "Start an AegisGraph investigation: '%s'? You'll still confirm its scope in the console." % objective[:200])
        if op in ("kill", "stop", "abort"):
            if confirm:
                a = _take_confirm("kill")
                if a is None:
                    return "There's no kill-switch request waiting to be confirmed."
                r = _call("POST", "/api/kill", {"task_id": a["task_id"], "reason": "MIYA voice kill-switch"})
                return "Kill-switch engaged for %s. %s" % ("all tasks" if a["task_id"] is None else "task " + a["task_id"][:8],
                                                          json.dumps(r)[:200])
            ref = str(args.get("task", "all")).strip().lower()
            if ref in ("all", "everything", "*", ""):
                return _ask_confirm("kill", {"task_id": None}, "Engage the AegisGraph kill-switch for ALL tasks?")
            t = _find_task(ref)
            return _ask_confirm("kill", {"task_id": t["id"]}, "Kill AegisGraph task %s (%s)?" % (_short(t), t["objective"][:80]))
        if op in ("approve", "reject", "scope", "confirm_scope"):
            return "Approvals and scope confirmation stay in the AegisGraph console, so a spoken command can't widen what it may do."
        return "I can do: status, start, tasks, task, approvals, report, new, kill."
    except NotRunning as e:
        return str(e)
    except RuntimeError as e:
        return str(e)
