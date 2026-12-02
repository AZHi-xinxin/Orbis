#!/usr/bin/env python3
"""Standard-library example: one external delivery, then read the same receipt."""
import json
import os
import urllib.request
import uuid


def main():
    base = os.environ["ORBIS_URL"].rstrip("/")
    token = os.environ.get("ORBIS_WEB_TOKEN")

    def request(path, body=None):
        data = None if body is None else json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        with urllib.request.urlopen(urllib.request.Request(base + path, data=data, headers=headers), timeout=90) as response:
            return json.load(response)

    if os.environ.get("ORBIS_WEB_PASSWORD"):
        token = request("/api/auth/token", {"password": os.environ["ORBIS_WEB_PASSWORD"]})["token"]
    result = request("/api/external-chat?wait_ms=60000", {
        "conversation_id": os.environ["ORBIS_CONVERSATION_ID"],
        "source": "Python example",
        "request_id": str(uuid.uuid4()),
        "message": os.environ.get("ORBIS_MESSAGE", "这是一条外部测试通知，请结合原聊天回应。"),
    })
    # No automatic resubmission. A receipt can be queried later even if the client disconnects.
    print(json.dumps(result, ensure_ascii=False, indent=2))
    if not result["finished"]:
        print("查询地址：" + base + "/api/external-chat/" + result["receipt_id"])


if __name__ == "__main__":
    main()
