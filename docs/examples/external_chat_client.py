#!/usr/bin/env python3
"""One explicit external event, or a read-only conversation/receipt query.

Persist the upstream event ID and exact request before using this example.
There is deliberately no generated ID and no automatic POST retry.
"""
import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request


class NoRedirect(urllib.request.HTTPRedirectHandler):
    """Do not forward Web credentials to a redirected destination."""
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--list-conversations", action="store_true")
    mode.add_argument("--receipt-id", help="Query this receipt; never sends a message")
    mode.add_argument("--request-id", help="Persisted upstream event ID (or ORBIS_REQUEST_ID)")
    args = parser.parse_args(argv)
    base = os.environ.get("ORBIS_URL", "").rstrip("/")
    url = urllib.parse.urlsplit(base)
    if (url.scheme not in ("http", "https") or not url.hostname or url.username
            or url.password or url.query or url.fragment or url.path):
        parser.error("ORBIS_URL must be http(s)://host:port, without credentials or /api")
    token = os.environ.get("ORBIS_WEB_TOKEN")
    password = os.environ.get("ORBIS_WEB_PASSWORD")
    if not token and not password:
        parser.error("Set ORBIS_WEB_TOKEN or ORBIS_WEB_PASSWORD")

    body = None
    if args.list_conversations:
        path = "/api/conversations"
    elif args.receipt_id:
        path = "/api/external-chat/" + urllib.parse.quote(args.receipt_id, safe="") + "?wait_ms=60000"
    else:
        request_id = args.request_id or os.environ.get("ORBIS_REQUEST_ID", "")
        conversation_id = os.environ.get("ORBIS_CONVERSATION_ID", "")
        source = os.environ.get("ORBIS_SOURCE", "Python example")
        message = os.environ.get("ORBIS_MESSAGE", "")
        if not all(v.strip() for v in (request_id, conversation_id, source, message)):
            parser.error("Sending requires persisted request ID, ORBIS_CONVERSATION_ID and ORBIS_MESSAGE; source must not be blank")
        body = {"conversation_id": conversation_id, "source": source,
                "request_id": request_id, "message": message, "generate": True}
        path = "/api/external-chat?wait_ms=60000"

    opener = urllib.request.build_opener(NoRedirect())

    def request(path, payload=None, authenticated=True):
        data = None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers = {"Content-Type": "application/json"}
        if authenticated:
            headers["Authorization"] = "Bearer " + token
        req = urllib.request.Request(base + path, data=data, headers=headers)
        with opener.open(req, timeout=90) as response:
            return json.load(response)

    try:
        if not token:
            token = request("/api/auth/token", {"password": password}, authenticated=False)["token"]
        result = request(path, body)
    except urllib.error.HTTPError as error:
        print("HTTP " + str(error.code) + ": stopped; no automatic retry. Check the original request/receipt.", file=sys.stderr)
        return 1
    except (urllib.error.URLError, TimeoutError, OSError, ValueError, KeyError):
        print("Connection or response failed; delivery outcome may be unknown. Keep the same event ID and payload; no automatic retry.", file=sys.stderr)
        return 1
    print(json.dumps(result, ensure_ascii=False, indent=2))
    if body is not None and isinstance(result, dict) and result.get("receipt_id"):
        print("Save receipt_id; query with --receipt-id " + str(result["receipt_id"]), file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
