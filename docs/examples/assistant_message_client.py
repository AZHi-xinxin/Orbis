#!/usr/bin/env python3
"""Append externally generated text once; never generate, retry or follow redirects.

Required: ORBIS_URL, ORBIS_CONVERSATION_ID, ORBIS_REQUEST_ID and either
ORBIS_ASSISTANT_TEXT or ORBIS_ASSISTANT_TEXT_FILE (UTF-8).
Authentication: ORBIS_WEB_TOKEN or ORBIS_WEB_PASSWORD, as configured in Orbis.
Optional: ORBIS_SOURCE (default external).
Reuse the same conversation/source/request ID/text after an uncertain outcome.
"""
import json
import os
from pathlib import Path
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def main():
    base = os.environ["ORBIS_URL"].rstrip("/")
    parsed = urllib.parse.urlsplit(base)
    if parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment:
        raise ValueError("ORBIS_URL must be an HTTP(S) service URL without credentials, query or fragment")
    conversation = str(uuid.UUID(os.environ["ORBIS_CONVERSATION_ID"]))
    # A stable upstream ID is enough; this example never generates a new ID on retry.
    request_id = os.environ["ORBIS_REQUEST_ID"]
    filename = os.environ.get("ORBIS_ASSISTANT_TEXT_FILE")
    if filename is not None and "ORBIS_ASSISTANT_TEXT" in os.environ:
        raise ValueError("Choose one text input")
    text = Path(filename).read_bytes().decode("utf-8") if filename is not None else os.environ["ORBIS_ASSISTANT_TEXT"]
    if not text.strip() or not request_id.strip():
        raise ValueError("Text and stable request ID must not be blank")
    token = os.environ.get("ORBIS_WEB_TOKEN")
    opener = urllib.request.build_opener(NoRedirect())

    def post(path, payload):
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        request = urllib.request.Request(base + path, data=body, headers=headers, method="POST")
        with opener.open(request, timeout=90) as response:
            return response.status, json.load(response)

    if os.environ.get("ORBIS_WEB_PASSWORD"):
        _, auth = post("/api/auth/token", {"password": os.environ["ORBIS_WEB_PASSWORD"]})
        token = auth["token"]
    status, receipt = post("/api/conversations/" + conversation + "/assistant-message", {
        "request_id": request_id,
        "text": text,
        "source": os.environ.get("ORBIS_SOURCE", "external"),
    })
    if status not in (200, 201) or receipt.get("status") != "committed" or receipt.get("role") != "ASSISTANT":
        raise RuntimeError("Unexpected response; delivery is not confirmed, preserve the same request ID")
    # No message body or authentication value is printed.
    fields = ("request_id", "message_id", "conversation_id", "assistant_id", "created_at",
              "duplicate", "message_present", "message_selected", "status", "role")
    print(json.dumps({key: receipt[key] for key in fields}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    try:
        main()
    except urllib.error.HTTPError as failure:
        try:
            code = json.loads(failure.read(4096)).get("error", "")
        except (ValueError, UnicodeError, AttributeError):
            code = ""
        safe_code = code if isinstance(code, str) and re.fullmatch(r"external_assistant_[a-z_]+", code) else "request_rejected"
        print(f"HTTP {failure.code}: {safe_code}; preserve the original request ID and text", file=sys.stderr)
        sys.exit(1)
    except (OSError, ValueError, KeyError, TypeError, AttributeError, RuntimeError):
        print("Request not confirmed; check local inputs/connectivity and preserve the original request ID and text", file=sys.stderr)
        sys.exit(1)
